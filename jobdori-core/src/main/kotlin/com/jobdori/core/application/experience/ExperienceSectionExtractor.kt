package com.jobdori.core.application.experience

import com.jobdori.common.logger.LoggerExtension.log
import com.jobdori.core.application.ai.client.AiChatClient
import com.jobdori.core.domain.prompt.PromptTemplate
import com.jobdori.core.domain.prompt.PromptType
import com.jobdori.core.domain.prompt.repository.PromptTemplateRepository
import com.jobdori.core.support.concurrent.mapParallel
import kotlin.math.abs
import kotlin.reflect.KClass

/** 여러 경험을 한 번에 추출하면 빠지거나 출력 한도에서 잘리므로, 회사와 프로젝트마다 따로 추출해 합친다. */
internal class ExperienceSectionExtractor(
    private val aiChatClient: AiChatClient,
    private val promptTemplateRepository: PromptTemplateRepository,
) {

    /** 나눌 수 없으면 null을 반환한다. 추출 도중의 실패는 일부만 저장되지 않도록 그대로 던진다. */
    fun extract(text: String, buildUserPrompt: (String) -> String): ExperienceStarExtractionResult? {
        val pieces = runCatching { split(text) }
            .onFailure { e -> log.warn(e) { "이력서 구간 나누기 실패, 전체를 한 번에 추출" } }
            .getOrNull() ?: return null
        val template = promptTemplateRepository.findByType(PromptType.EXPERIENCE_STAR_EXTRACTION) ?: return null

        val results = pieces.mapParallel(PARALLELISM) { piece ->
            aiChatClient.generateStructured(
                template.buildStructured(buildUserPrompt(piece.text), ExperienceStarExtractionResult::class),
            )
        }
        return merge(pieces.zip(results))
    }

    private fun split(text: String): List<Piece>? {
        val template = promptTemplateRepository.findByType(PromptType.EXPERIENCE_SECTION_SPLIT) ?: return null
        val lines = text.trim().lines()
        val sections = ask(template, lines, ResumeSectionResult::class).sections
            .filter { it.startLine in 1..lines.size }
            .distinctBy { it.startLine }
            .sortedBy { it.startLine }
        val bodies = sections.mapIndexed { i, section ->
            val endLine = sections.getOrNull(i + 1)?.startLine ?: (lines.size + 1)
            section to lines.subList(section.startLine - 1, endLine - 1)
        }

        val (units, others) = bodies.partition { (section, body) -> section.isUnit(body.joinToString("\n").length) }
        if (units.isEmpty()) {
            log.warn { "이력서에서 회사나 프로젝트 구간을 찾지 못해 전체를 한 번에 추출" }
            return null
        }

        val (companyHeaders, etc) = others.partition { (section, _) -> section.type == SectionType.COMPANY }
        val rest = listOf(
            Piece(null, (lines.take(sections.first().startLine - 1) + etc.flatMap { it.second }).joinToString("\n")),
            Piece(null, companyHeaders.flatMap { it.second }.joinToString("\n"), isCompanyHeader = true),
        ).filter { it.text.isNotBlank() }
        return units.mapParallel(PARALLELISM) { (section, body) -> cut(body).map { Piece(section, it) } }.flatten() + rest
    }

    private fun cut(body: List<String>): List<String> {
        val text = body.joinToString("\n")
        val count = (text.length + MAX_PIECE_LENGTH - 1) / MAX_PIECE_LENGTH
        val template = promptTemplateRepository.findByType(PromptType.EXPERIENCE_LINE_SPLIT)
        if (count <= 1 || template == null) return listOf(text)

        val starts = ask(template, body, ExperienceLineResult::class).experienceStartLines
            .filter { it in 2..body.size }
            .map { it - 1 }
            .sorted()
        if (starts.isEmpty()) return listOf(text)

        val offsets = body.runningFold(0) { offset, line -> offset + line.length + 1 }
        val cuts = (1 until count)
            .map { k -> starts.minBy { abs(offsets[it] - text.length * k / count) } }
            .distinct()
        // 뒤 조각만 보면 무슨 프로젝트인지 알 수 없으므로 제목 부분을 붙인다
        val head = body.take(if (offsets[starts.first()] < MAX_HEAD_LENGTH) starts.first() else 1)
        return (listOf(0) + cuts + body.size).zipWithNext { from, to ->
            ((if (from == 0) emptyList() else head) + body.subList(from, to)).joinToString("\n")
        }
    }

    private fun <T : Any> ask(template: PromptTemplate, lines: List<String>, responseType: KClass<T>): T {
        // 모델이 본문을 재출력하지 않도록 줄 번호를 붙여 보내고 시작 줄만 받는다(레이턴시는 출력 토큰에 비례)
        val numbered = lines.mapIndexed { i, line -> "${i + 1}| $line" }.joinToString("\n")
        return aiChatClient.generateStructured(template.buildStructured(numbered, responseType))
    }

    private fun merge(extracted: List<Pair<Piece, ExperienceStarExtractionResult>>): ExperienceStarExtractionResult {
        val projects = extracted
            .filterNot { (piece, _) -> piece.isCompanyHeader }
            .flatMap { (piece, result) ->
                val unitName = piece.section?.name?.trim().orEmpty()
                // 경험이 여럿인 프로젝트가 여러 개면 한 회사 안에 실제 프로젝트가 있는 것이므로 추출한 이름을 살린다.
                // 경험이 하나씩이면 경험을 프로젝트로 잘게 쪼갠 것이라 구간 이름으로 모은다.
                val hasOwnProjects = result.projects.size > 1 && result.projects.any { it.experiences.size > 1 }
                result.projects.map { project ->
                    val name = if (hasOwnProjects || unitName.isEmpty()) project.name else unitName
                    project.copy(name = name, experiences = project.experiences.map { it.inheritFrom(project) })
                }
            }
            .groupBy { it.name.toKey() }
            .values
            .map { same -> same.first().copy(experiences = same.flatMap { it.experiences }) }

        val (etc, units) = extracted.partition { (piece, _) -> piece.section == null }
        val companies = units.filter { (piece, _) -> piece.section?.type == SectionType.COMPANY }
        val profiles = (etc + units).map { it.second }
        // 구간을 잘못 나눠 학력 등이 회사나 프로젝트 조각에 섞일 수 있으므로, 기타 조각에 없으면 나머지에서 찾는다
        fun <T> pick(select: (ExperienceStarExtractionResult) -> List<T>): List<T> =
            etc.flatMap { select(it.second) }.ifEmpty { units.flatMap { select(it.second) } }.distinct()

        fun pickInfo(select: (ExperienceStarExtractionResult.PersonalInfo) -> String): String =
            profiles.map { select(it.personalInfo) }.firstOrNull { it.isNotBlank() }.orEmpty()

        return ExperienceStarExtractionResult(
            personalInfo = ExperienceStarExtractionResult.PersonalInfo(
                name = pickInfo { it.name },
                phone = pickInfo { it.phone },
                email = pickInfo { it.email },
            ),
            education = pick { it.education },
            careers = (etc + companies).flatMap { it.second.careers }.distinctBy { it.company.toKey() },
            languageTests = pick { it.languageTests },
            awards = pick { it.awards },
            certifications = pick { it.certifications },
            skills = pick { it.skills },
            projects = projects,
        )
    }

    /** 여러 프로젝트를 하나로 합치면 첫 프로젝트의 기간과 역할만 남으므로 경험에 미리 옮긴다. */
    private fun ExtractedExperience.inheritFrom(project: ExtractedExperienceProject): ExtractedExperience = copy(
        period = if (period.toPeriod() == null && periodText.isBlank()) project.period else period,
        periodText = periodText.ifBlank { project.periodText },
        role = role.ifBlank { project.role },
    )

    private fun String.toKey(): String = filterNot(Char::isWhitespace).lowercase()

    /**
     * section이 null이면 회사나 프로젝트가 아닌 나머지를 모은 조각이다.
     * isCompanyHeader는 업무 설명 없이 회사명과 기간만 있는 조각이다. 경험을 물으면 지어내므로 경력만 쓴다.
     */
    private data class Piece(
        val section: ResumeSectionResult.Section?,
        val text: String,
        val isCompanyHeader: Boolean = false,
    )

    private companion object {
        const val PARALLELISM = 8
        const val MAX_PIECE_LENGTH = 4_000
        const val MAX_HEAD_LENGTH = 400
    }

}

internal data class ResumeSectionResult(val sections: List<Section> = emptyList()) {

    data class Section(
        val startLine: Int = 0,
        val type: SectionType = SectionType.ETC,
        val name: String = "",
    ) {

        fun isUnit(length: Int): Boolean = length >= type.minLength

    }

}

/** 이보다 짧은 구간은 한 일 없이 이름만 적힌 것으로 본다. */
internal enum class SectionType(val minLength: Int) {
    COMPANY(80),
    PROJECT(50),
    ETC(Int.MAX_VALUE),
}

internal data class ExperienceLineResult(val experienceStartLines: List<Int> = emptyList())
