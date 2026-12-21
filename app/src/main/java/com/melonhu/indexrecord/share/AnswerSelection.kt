package com.melonhu.indexrecord.share

import com.google.gson.JsonParser
import com.melonhu.indexrecord.data.model.RecordContent
import com.melonhu.indexrecord.data.model.UniversalRecord
import com.melonhu.indexrecord.data.model.UniversalRecord_
import com.melonhu.indexrecord.data.model.ZhihuBody
import com.melonhu.indexrecord.data.model.bodyPlainText
import com.melonhu.indexrecord.data.model.zhihuBody
import io.objectbox.BoxStore
import io.objectbox.query.QueryBuilder.StringOrder.CASE_SENSITIVE
import java.net.URI
import java.util.concurrent.Callable

internal val questionKey = Regex("zhihu_question_[1-9][0-9]{0,24}")
private val answerKey = Regex("zhihu_answer_([1-9][0-9]{0,24})")
private val canonicalPath = Regex("/question/([1-9][0-9]{0,24})/answer/([1-9][0-9]{0,24})/?")

internal fun zhihuPath(source: String): String? {
    val uri = runCatching { URI(source) }.getOrNull() ?: return null
    if (uri.scheme !in setOf("https", "http") || uri.rawUserInfo != null ||
        uri.host?.lowercase() !in setOf("www.zhihu.com", "zhihu.com", "api.zhihu.com")) return null
    return uri.rawPath
}

internal fun questionFromSource(source: String): String? =
    zhihuPath(source)?.let(canonicalPath::matchEntire)?.let { "zhihu_question_" + it.groupValues[1] }

internal fun RecordContent.zhihuAnswerId(): String? {
    if (platform != "zhihu" || recordType != "answer") return null
    return answerKey.matchEntire(platformId)?.groupValues?.get(1)
}

/** Require an exact relationship. A shared title, author or metadata substring is insufficient. */
internal fun RecordContent.verifiedQuestion(): String? {
    val answer = zhihuAnswerId() ?: return null
    val parent = parentId.takeIf(String::isNotBlank)
    val meta = runCatching { JsonParser.parseString(extraMetadata).asJsonObject }.getOrNull()
    val viaMetadata = meta?.get("question_id")?.takeIf { it.isJsonPrimitive }?.asString
        ?.takeIf { it.isNotBlank() && it != "0" }?.let { "zhihu_question_$it" }
    val route = zhihuPath(sourceUrl)?.let(canonicalPath::matchEntire)
    if (route != null && route.groupValues[2] != answer) return null
    val viaSource = route?.let { "zhihu_question_" + it.groupValues[1] }
    return listOfNotNull(parent, viaMetadata, viaSource).distinct().singleOrNull()?.takeIf(questionKey::matches)
}

internal fun AnswerClip.selectParts(indices: Set<Int>): AnswerClip {
    require(!isBook && !isSelection && bodyState.canShareAsAnswer && indices.isNotEmpty())
    require(indices.all { it in blocks.indices && blocks[it] != AnswerClip.Rule })
    if (indices.size == blocks.count { it != AnswerClip.Rule }) return this
    val parts = buildList {
        // PDF and Markdown share this part stream, so even those files identify a selection.
        add(AnswerClip.Paragraph(listOf(AnswerClip.Run("〔回答节选〕")), AnswerClip.Kind.NOTE))
        var previous = -1
        for (index in indices.sorted()) {
            if (previous >= 0 && index > previous + 1) {
                val omitted = (previous + 1 until index).any { blocks[it] != AnswerClip.Rule }
                if (omitted) add(AnswerClip.Paragraph(listOf(AnswerClip.Run("……")), AnswerClip.Kind.NOTE))
                else add(AnswerClip.Rule)
            }
            add(blocks[index])
            previous = index
        }
    }
    return copy(blocks = parts, selected = indices.toSet())
}

/** Keep one image budget and one offline document. Chapter metadata never becomes executable markup. */
internal fun bindAnswers(answers: List<AnswerClip>): AnswerClip {
    require(answers.size >= 2)
    val first = answers.first()
    require(first.question?.matches(questionKey) == true)
    val seen = hashSetOf<String>()
    val parts = arrayListOf<AnswerClip.Part>()
    val chapters = arrayListOf<AnswerClip.Chapter>()
    for (answer in answers) {
        require(answer.bodyState.canShareAsAnswer && !answer.isBook && !answer.isSelection)
        require(answer.question == first.question && seen.add(requireNotNull(answer.answerId)))
        require(answer.blocks.any { it is AnswerClip.Photo || it is AnswerClip.Paragraph })
        if (parts.size + answer.blocks.size > AnswerClip.MAX_PARTS) throw AnswerBookTooLarge()
        chapters.add(AnswerClip.Chapter(parts.size, answer.author, answer.source, answer.bodyState))
        parts.addAll(answer.blocks)
    }
    return AnswerClip(first.title, "", "", parts, first.question, chapters = chapters)
}

internal class AnswerBookTooLarge : IllegalArgumentException()
internal class AnswerBookImageLimit : IllegalArgumentException()

internal data class AnswerCandidate(
    val key: String, val author: String, val preview: String, val state: ZhihuBody,
    val rowId: Long? = null, val captureTime: Long? = null
) {
    val available get() = state.canShareAsAnswer
}

internal data class AnswerChoices(val base: AnswerClip, val rows: List<AnswerCandidate>)

/** Only stored answers are offered. Do not promote question feed summaries or fetch another answer.
 * Keep only short previews in the picker. Re-read and validate each chosen row before publication. */
internal class AnswerBookStore(private val store: BoxStore) {
    private val box get() = store.boxFor(UniversalRecord::class.java)

    fun choices(clip: AnswerClip): AnswerChoices? = store.callInReadTx(Callable {
        require(!clip.isBook && !clip.isSelection && clip.bodyState.canShareAsAnswer)
        val id = clip.answerId ?: return@Callable null
        val stored = box.query().equal(UniversalRecord_.platformId, "zhihu_answer_$id", CASE_SENSITIVE)
            .build().use { it.findFirst() }
        val local = stored?.verifiedQuestion()
        if (local != null && clip.question != null && clip.question != local) return@Callable null
        val question = clip.question ?: local ?: return@Callable null
        if (!questionKey.matches(question)) return@Callable null
        val number = question.substringAfterLast('_')
        fun rows() = box.query().equal(UniversalRecord_.platform, "zhihu", CASE_SENSITIVE)
            .equal(UniversalRecord_.recordType, "answer", CASE_SENSITIVE)
        fun historic() = rows().equal(UniversalRecord_.parentId, "", CASE_SENSITIVE)
        val direct = rows().equal(UniversalRecord_.parentId, question, CASE_SENSITIVE).build().use { it.findIds() }
        val legacy = historic().contains(UniversalRecord_.extraMetadata, number, CASE_SENSITIVE).build().use { it.findIds() }
        val viaUrl = historic().contains(UniversalRecord_.sourceUrl, "/question/$number/answer/", CASE_SENSITIVE)
            .build().use { it.findIds() }
        val choices = arrayListOf<AnswerCandidate>()
        for (batch in (direct + legacy + viaUrl).distinct().chunked(20)) {
            for (record in box.get(batch)) {
                val key = record.zhihuAnswerId() ?: continue
                if (key == id || record.verifiedQuestion() != question) continue
                val state = if (record.content.isBlank()) ZhihuBody.EXCERPT else record.zhihuBody()
                val preview = runCatching { record.copy(content = record.content.take(768)).bodyPlainText() }
                    .getOrDefault("").take(130)
                choices.add(AnswerCandidate(key, record.authorName.take(64), preview, state, record.id, record.captureTime))
            }
        }
        val seed = AnswerCandidate(id, clip.author, clip.blocks.filterIsInstance<AnswerClip.Paragraph>().firstOrNull()
            ?.runs?.joinToString("") { it.value }?.take(130).orEmpty(), clip.bodyState)
        AnswerChoices(clip.copy(question = question), listOf(seed) + choices.sortedByDescending { it.captureTime })
    })

    fun compile(choices: AnswerChoices, selection: List<String>): AnswerClip {
        require(selection.size >= 2 && selection.distinct().size == selection.size)
        val question = requireNotNull(choices.base.question)
        val rows = choices.rows.associateBy { it.key }
        val answers = store.callInReadTx(Callable {
            var bytes = 0L
            selection.map { key ->
                val item = requireNotNull(rows[key])
                require(item.available)
                val json = if (item.rowId == null) {
                    require(key == choices.base.answerId)
                    null
                } else {
                    val record = requireNotNull(box.get(item.rowId))
                    require(record.zhihuAnswerId() == key && record.verifiedQuestion() == question)
                    require(record.captureTime == item.captureTime && item.state == record.zhihuBody())
                    if (record.content.length > AnswerClip.MAX_BYTES) throw AnswerBookTooLarge()
                    AnswerClip.bodyFromRecord(record)
                }
                bytes += json?.toByteArray()?.size ?: choices.base.inputBytes
                if (bytes > AnswerClip.MAX_BYTES) throw AnswerBookTooLarge()
                json
            }
        })
        val book = bindAnswers(answers.map { if (it == null) choices.base else AnswerClip.parseJson(it, false) })
        return if (choices.base.title.startsWith("知乎回答")) book else book.copy(title = choices.base.title)
    }
}
