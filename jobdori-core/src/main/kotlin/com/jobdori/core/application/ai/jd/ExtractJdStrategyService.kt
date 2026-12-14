package com.jobdori.core.application.ai.jd

import com.jobdori.core.application.ai.client.AiChatClient
import com.jobdori.core.domain.ai.error.AiErrorCode
import com.jobdori.core.domain.ai.error.AiException
import com.jobdori.core.domain.jd.Jd
import com.jobdori.core.domain.jd.JdPromptText
import com.jobdori.core.domain.profile.ProfileDetail
import com.jobdori.core.domain.profile.ProfileSummaryText
import com.jobdori.core.domain.prompt.PromptType
import com.jobdori.core.domain.prompt.repository.PromptTemplateRepository
import org.springframework.stereotype.Service
import java.time.LocalDate

@Service
class ExtractJdStrategyService(
    private val promptTemplateRepository: PromptTemplateRepository,
    private val aiChatClient: AiChatClient,
) {
    fun generate(jd: Jd, profile: ProfileDetail): String {
        val template = promptTemplateRepository.findByType(PromptType.JD_APPLICATION_STRATEGY)
            ?: throw AiException("프롬프트 없음: JD_APPLICATION_STRATEGY", AiErrorCode.E500_AI_GENERATION_FAILED)
        // 모델에 따라 문장마다 줄을 바꿔 답해 화면 모양이 달라지지 않게 한 문단으로 합친다
        return aiChatClient.generateText(template.build(userPrompt = buildUserPrompt(jd, profile)))
            .trim().replace(Regex("\\s*\\n\\s*"), " ")
    }

    private fun buildUserPrompt(jd: Jd, profile: ProfileDetail): String = buildString {
        appendLine("[JD 정보]")
        appendLine(JdPromptText.of(jd))
        appendLine()
        // 종료일이 빈 경력의 연차를 계산할 기준. 없으면 AI가 5년 미만도 5년으로 본다
        appendLine("[오늘 날짜] ${LocalDate.now()}")
        appendLine()
        appendLine("[지원자 정보]")
        // 빈 칸으로 보내면 AI가 없는 경험을 지어낸다
        append(ProfileSummaryText.of(profile).ifBlank { "(등록된 정보 없음)" })
    }
}
