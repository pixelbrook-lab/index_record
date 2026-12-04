package com.melonhu.indexrecord.diagnostics

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * 日志行的编解码。一行一个 JSON 对象，追加写不会破坏已有行。
 *
 * 解码刻意做成「烂行返回 null」而不是抛异常：日志是诊断工具，
 * 它自己半行损坏不应该让整个报告生成失败。
 */
internal object DiagnosticsCodec {

    const val VERSION = 1

    private const val KIND_RECEIVED = "recv"
    private const val KIND_CAPTURE = "cap"
    private const val KIND_FRAME = "frame"
    private const val KIND_WRITTEN = "wr"

    private const val MAX_NOTES = 8
    private const val MAX_NOTE_STAGE = 48
    private const val MAX_NOTE_MESSAGE = 200

    fun encodeReceived(timestamp: Long, hostApp: String, hostVersion: String): String =
        base(KIND_RECEIVED, timestamp, hostApp).apply {
            addProperty("hv", DiagnosticsRedaction.hostVersion(hostVersion))
        }.toString()

    fun encodeCapture(event: CaptureEvent): String = base(KIND_CAPTURE, event.timestamp, event.hostApp).apply {
        addProperty("hv", DiagnosticsRedaction.hostVersion(event.hostVersion))
        addProperty("o", event.outcome.wireValue)
        addProperty("n", event.records.coerceAtLeast(0))
        if (event.notes.isNotEmpty()) {
            val notes = JsonArray()
            event.notes.take(MAX_NOTES).forEach { note ->
                notes.add(JsonArray().apply {
                    add(DiagnosticsRedaction.truncate(note.stage, MAX_NOTE_STAGE))
                    add(DiagnosticsRedaction.message(note.message, MAX_NOTE_MESSAGE))
                })
            }
            add("d", notes)
        }
        if (event.sampleUrl.isNotBlank()) {
            addProperty("u", DiagnosticsRedaction.url(event.sampleUrl))
        }
    }.toString()

    fun encodeFrame(frame: HookFrame): String = base(KIND_FRAME, frame.timestamp, frame.hostApp).apply {
        add("c", JsonObject().apply {
            addProperty("hit", frame.hits)
            addProperty("enq", frame.enqueued)
            addProperty("ct", frame.rejectedContentType)
            addProperty("emp", frame.rejectedEmptyBody)
            addProperty("fail", frame.enqueueFailures)
        })
    }.toString()

    fun encodeWritten(timestamp: Long, hostApp: String, platform: String, records: Int): String =
        base(KIND_WRITTEN, timestamp, hostApp).apply {
            addProperty("p", platform)
            addProperty("n", records)
        }.toString()

    private fun base(kind: String, timestamp: Long, hostApp: String): JsonObject = JsonObject().apply {
        addProperty("v", VERSION)
        addProperty("k", kind)
        addProperty("t", timestamp)
        addProperty("h", hostApp)
    }

    fun decode(line: String): JournalEntry? {
        if (line.isBlank()) return null
        val root = runCatching { JsonParser.parseString(line) }.getOrNull() as? JsonObject ?: return null
        if (root.intOr("v", 0) != VERSION) return null
        val kind = root.stringOr("k") ?: return null
        val hostApp = root.stringOr("h") ?: return null
        val timestamp = root.longOr("t", 0L)
        if (timestamp <= 0L) return null
        return when (kind) {
            KIND_RECEIVED -> JournalEntry.Received(
                timestamp = timestamp,
                hostApp = hostApp,
                hostVersion = DiagnosticsRedaction.hostVersion(root.stringOr("hv"))
            )
            KIND_CAPTURE -> {
                val outcome = CaptureOutcome.fromWire(root.stringOr("o")) ?: return null
                JournalEntry.Capture(
                    CaptureEvent(
                        timestamp = timestamp,
                        hostApp = hostApp,
                        hostVersion = DiagnosticsRedaction.hostVersion(root.stringOr("hv")),
                        outcome = outcome,
                        records = root.intOr("n", 0).coerceAtLeast(0),
                        notes = decodeNotes(root.arrayOrNull("d")),
                        sampleUrl = root.stringOr("u") ?: ""
                    )
                )
            }
            KIND_FRAME -> {
                val counts = root.objectOrNull("c") ?: return null
                JournalEntry.Frame(
                    HookFrame(
                        timestamp = timestamp,
                        hostApp = hostApp,
                        hits = counts.longOr("hit", 0L).coerceAtLeast(0L),
                        enqueued = counts.longOr("enq", 0L).coerceAtLeast(0L),
                        rejectedContentType = counts.longOr("ct", 0L).coerceAtLeast(0L),
                        rejectedEmptyBody = counts.longOr("emp", 0L).coerceAtLeast(0L),
                        enqueueFailures = counts.longOr("fail", 0L).coerceAtLeast(0L)
                    )
                )
            }
            KIND_WRITTEN -> {
                val platform = root.stringOr("p") ?: return null
                JournalEntry.Written(
                    timestamp = timestamp,
                    hostApp = hostApp,
                    platform = platform,
                    records = root.intOr("n", 0).coerceAtLeast(0)
                )
            }
            else -> null
        }
    }

    private fun decodeNotes(array: JsonArray?): List<DiagnosticNote> {
        if (array == null) return emptyList()
        val notes = ArrayList<DiagnosticNote>(array.size())
        for (index in 0 until minOf(array.size(), MAX_NOTES)) {
            val item = array.get(index) as? JsonArray ?: continue
            if (item.size() < 2) continue
            val stage = runCatching { item.get(0).asString }.getOrNull() ?: continue
            val message = runCatching { item.get(1).asString }.getOrNull() ?: continue
            notes.add(DiagnosticNote(stage, message))
        }
        return notes
    }

    private fun JsonObject.stringOr(key: String): String? {
        val element = get(key) ?: return null
        if (!element.isJsonPrimitive) return null
        return runCatching { element.asString }.getOrNull()
    }

    private fun JsonObject.arrayOrNull(key: String): JsonArray? {
        val element = get(key) ?: return null
        return element as? JsonArray
    }

    private fun JsonObject.objectOrNull(key: String): JsonObject? {
        val element = get(key) ?: return null
        return element as? JsonObject
    }

    private fun JsonObject.intOr(key: String, fallback: Int): Int {
        val element = get(key) ?: return fallback
        if (!element.isJsonPrimitive) return fallback
        return runCatching { element.asInt }.getOrDefault(fallback)
    }

    private fun JsonObject.longOr(key: String, fallback: Long): Long {
        val element = get(key) ?: return fallback
        if (!element.isJsonPrimitive) return fallback
        return runCatching { element.asLong }.getOrDefault(fallback)
    }
}
