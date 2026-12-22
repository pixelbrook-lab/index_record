package com.melonhu.indexrecord.logic

import com.google.gson.JsonParser
import com.melonhu.indexrecord.data.model.RawData
import com.melonhu.indexrecord.hook.Stage1stHook
import com.melonhu.indexrecord.hook.Stage1stVisits
import com.melonhu.indexrecord.parser.ParseResult
import com.melonhu.indexrecord.reading.FocusLibrary
import java.util.UUID

/** Independent visit-only queue item. Replaying a raw after interruption uses the same UUID.
 * A transport retry cannot create a fake article, history snapshot or additional visit. */
internal class HostVisitPolicy(
    private val accept: (String, String, Long) -> Unit = FocusLibrary::hostOpened
) : CapturePolicy {
    override fun canHandle(raw: RawData, cleanUrl: String) =
        raw.hostApp == Stage1stHook.HOST_APP && raw.url == Stage1stVisits.EVENT

    override fun parse(raw: RawData, cleanUrl: String): ParsedCapture {
        val frame = runCatching {
            require(raw.timestamp > 0 && raw.json.length <= 500)
            val data = JsonParser.parseString(raw.json).asJsonObject
            val tid = data["tid"].asString
            val id = data["eventId"].asString
            require(Stage1stVisits.validId(tid) && id.length == 36 && UUID.fromString(id).toString() == id)
            tid to id
        }.getOrNull()
        if (frame != null) accept(frame.first, frame.second, raw.timestamp)
        return ParsedCapture(raw.id, emptyList(), this, result = ParseResult.Ignored("Visit only"))
    }
}
