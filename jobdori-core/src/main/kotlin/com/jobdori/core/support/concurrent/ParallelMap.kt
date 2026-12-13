package com.jobdori.core.support.concurrent

import org.slf4j.MDC
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors

/** 하나라도 실패하면 아직 시작하지 않은 작업을 취소하고, 실행 중인 작업이 끝난 뒤 원래 예외를 던진다. */
internal fun <T, R> List<T>.mapParallel(parallelism: Int, transform: (T) -> R): List<R> {
    if (size <= 1) return map(transform)

    // MDC는 스레드를 넘어가지 않는데 LLM Obs 태그(usr.id)를 MDC에서 읽는다
    val context = MDC.getCopyOfContextMap().orEmpty()
    return Executors.newFixedThreadPool(minOf(parallelism, size)).use { executor ->
        val futures = map { value ->
            executor.submit(
                Callable {
                    MDC.setContextMap(context)
                    transform(value)
                },
            )
        }
        try {
            futures.map { it.get() }
        } catch (e: ExecutionException) {
            // 실행 중인 호출을 인터럽트하면 OpenAI 클라이언트가 504로 잘못 기록한다
            futures.forEach { it.cancel(false) }
            throw e.cause ?: e
        }
    }
}
