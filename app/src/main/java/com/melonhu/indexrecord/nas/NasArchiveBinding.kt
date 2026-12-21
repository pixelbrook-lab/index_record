package com.melonhu.indexrecord.nas

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID

internal class NasArchiveHoldException(reason: String) : IOException(reason)

/** A database can have two routes. An address can point at an entirely different database. */
internal data class NasArchiveIdentity(
    val id: String, val generation: Long, val records: Long, val snapshots: Long
) {
    val legacy get() = id.startsWith("legacy-")
    fun canFollow(before: NasArchiveIdentity) = id == before.id &&
        generation >= before.generation && records >= before.records && snapshots >= before.snapshots

    companion object {
        fun parse(json: JsonObject): NasArchiveIdentity? {
            if (!json.has("archiveId") && !json.has("archiveGeneration")) return null
            val id = json.get("archiveId")?.asString.orEmpty()
            require(id.length == 36 && UUID.fromString(id).toString() == id) { "资料库标识无效" }
            fun count(key: String): Long {
                val field = json.get(key)
                return field?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
                    ?.asString?.toLongOrNull()?.takeIf { it >= 0 } ?: error("资料库计数不完整")
            }
            return NasArchiveIdentity(id, count("archiveGeneration"), count("recordsCount"), count("snapshotsCount"))
        }

        // Pre-1.4 servers cannot prove identity. Pin the original pair of routes, prohibit pruning,
        // and never treat a different legacy destination as the same archive.
        fun legacy(c: NasConfigSnapshot, records: Long, snapshots: Long): NasArchiveIdentity {
            val key = listOf(c.lanBaseUrl, c.wanBaseUrl, c.bearerToken).joinToString("\u0000")
            val hex = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
                .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
            return NasArchiveIdentity("legacy-$hex", 0, records, snapshots)
        }
    }
}

internal fun NasConfigSnapshot.sameArchiveConfig(other: NasConfigSnapshot?) =
    other != null && enabled == other.enabled && lanBaseUrl == other.lanBaseUrl &&
        wanBaseUrl == other.wanBaseUrl && bearerToken == other.bearerToken

internal enum class ArchiveCondition(val message: String) {
    UNKNOWN("等待核对资料库"),
    READY("资料库已连接"),
    LEGACY("旧版 NAS，无法核对资料库身份"),
    MIGRATING("首次升级，需核对原来的同步记录"),
    CHANGED("资料库已更换，已暂停上传与清理"),
    ROLLED_BACK("资料库进度回退，需核对缺失内容"),
    INTERRUPTED("上次核对未完成，请重新核对"),
    LEGACY_BLOCKED("当前服务不能确认资料库身份，请恢复原连接或升级 NAS"),
    RECHECK("资料库已变化，等待重新核对"),
    CHECKING("正在核对资料库")
}

internal data class NasArchiveState(
    val condition: ArchiveCondition = ArchiveCondition.UNKNOWN,
    val bound: NasArchiveIdentity? = null,
    val remote: NasArchiveIdentity? = null
) {
    val canWrite get() = condition == ArchiveCondition.READY || condition == ArchiveCondition.LEGACY
    val needsReview get() = condition in setOf(
        ArchiveCondition.CHANGED, ArchiveCondition.ROLLED_BACK, ArchiveCondition.INTERRUPTED,
        ArchiveCondition.MIGRATING, ArchiveCondition.LEGACY_BLOCKED, ArchiveCondition.RECHECK
    )
}

private data class ArchiveAnchor(val identity: NasArchiveIdentity?, val interrupted: Boolean = false)

/** The small, crash-safe high water mark is independent of the large legacy ACK journal.
 * A prepared-but-uncommitted handover blocks both archives until a fresh comparison.
 */
internal class NasArchiveBinding(
    file: File,
    private val onBoundary: () -> Unit = {}
) {
    private val anchorFile = file
    private var anchor: ArchiveAnchor? = null
    @Volatile private var checked: NasConfigSnapshot? = null
    @Volatile private var serial = 0L
    private val _state = MutableStateFlow(NasArchiveState())
    val state = _state.asStateFlow()
    val revision get() = serial

    /** Local bookshelf partition only. Never use the saved id to authorize a request. */
    @Synchronized
    fun offlineId(): String? = current().identity?.id

    @Synchronized
    fun invalidate() {
        checked = null
        publish(NasArchiveState(bound = anchor?.identity))
    }

    private fun current(): ArchiveAnchor {
        anchor?.let { return it }
        val stored = if (!anchorFile.exists()) ArchiveAnchor(null) else try {
            val obj = JsonParser.parseString(anchorFile.readText()).asJsonObject
            require(obj.get("version").asInt == 1)
            val id = obj.get("archiveId").asString
            val mark = if (id.matches(Regex("legacy-[0-9a-f]{64}"))) {
                NasArchiveIdentity(id, 0, obj.get("recordsCount").asLong, obj.get("snapshotsCount").asLong)
            } else requireNotNull(NasArchiveIdentity.parse(obj))
            require(mark.records >= 0 && mark.snapshots >= 0)
            ArchiveAnchor(mark, obj.get("handover").asBoolean)
        } catch (_: Exception) {
            ArchiveAnchor(null, interrupted = true)
        }
        anchor = stored
        return stored
    }

    private fun persist(mark: NasArchiveIdentity, interrupted: Boolean = false) {
        val next = ArchiveAnchor(mark, interrupted)
        if (anchor == next) return
        val body = JsonObject().apply {
            addProperty("version", 1)
            addProperty("archiveId", mark.id)
            addProperty("archiveGeneration", mark.generation)
            addProperty("recordsCount", mark.records)
            addProperty("snapshotsCount", mark.snapshots)
            addProperty("handover", interrupted)
        }.toString()
        val tmp = File(anchorFile.parentFile, anchorFile.name + ".part")
        FileOutputStream(tmp).use { it.write(body.toByteArray()); it.fd.sync() }
        Files.move(tmp.toPath(), anchorFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        anchor = next
    }

    private fun publish(next: NasArchiveState) {
        val old = _state.value
        _state.value = next
        serial++
        if (old.bound?.id != next.bound?.id || old.remote?.id != next.remote?.id ||
            old.canWrite != next.canWrite || old.needsReview != next.needsReview) onBoundary()
    }

    @Synchronized
    fun observe(
        cfg: NasConfigSnapshot, remote: NasArchiveIdentity, ackedRecords: Long, ackedSnapshots: Long,
        expectedRevision: Long = serial, forceReview: Boolean = false
    ): ArchiveCondition {
        if (serial != expectedRevision || _state.value.condition == ArchiveCondition.CHECKING) return state.value.condition
        val saved = current()
        val old = saved.identity
        val hasReceipts = ackedRecords > 0L || ackedSnapshots > 0L
        val regressed = remote.records < ackedRecords || remote.snapshots < ackedSnapshots
        val mode = when {
            remote.legacy && (saved.interrupted || forceReview || regressed || (old != null && !remote.canFollow(old))) ->
                ArchiveCondition.LEGACY_BLOCKED
            saved.interrupted || forceReview -> ArchiveCondition.INTERRUPTED
            old != null && !old.legacy && old.id != remote.id -> ArchiveCondition.CHANGED
            regressed || (old != null && !old.legacy && !remote.canFollow(old)) -> ArchiveCondition.ROLLED_BACK
            remote.legacy -> ArchiveCondition.LEGACY
            hasReceipts && (old == null || old.legacy) -> ArchiveCondition.MIGRATING
            else -> ArchiveCondition.READY
        }
        if (mode == ArchiveCondition.READY || mode == ArchiveCondition.LEGACY) persist(remote)
        checked = cfg
        publish(NasArchiveState(mode, current().identity, remote))
        return mode
    }

    fun requireWrite(cfg: NasConfigSnapshot): NasArchiveIdentity {
        val s = state.value
        if (!cfg.isConfigured || !cfg.sameArchiveConfig(checked) || !s.canWrite || s.bound == null)
            throw NasArchiveHoldException(s.condition.message)
        return s.bound
    }

    fun isFor(cfg: NasConfigSnapshot): Boolean = cfg.sameArchiveConfig(checked)

    fun canPrune(cfg: NasConfigSnapshot): Boolean =
        cfg.isConfigured && cfg.sameArchiveConfig(checked) && state.value.condition == ArchiveCondition.READY

    fun allowsRead(cfg: NasConfigSnapshot): Boolean {
        val s = state.value
        return cfg.isConfigured && cfg.sameArchiveConfig(checked) &&
            (s.canWrite || s.condition == ArchiveCondition.MIGRATING)
    }

    fun requireRead(cfg: NasConfigSnapshot): NasArchiveIdentity =
        state.value.remote?.takeIf { allowsRead(cfg) }
            ?: throw NasArchiveHoldException(state.value.condition.message)

    fun readId(cfg: NasConfigSnapshot): String? =
        state.value.remote?.takeIf { !it.legacy && allowsRead(cfg) }?.id

    @Synchronized
    fun rejected(cfg: NasConfigSnapshot) {
        if (cfg.sameArchiveConfig(checked) && state.value.condition != ArchiveCondition.CHECKING)
            publish(NasArchiveState(ArchiveCondition.RECHECK, current().identity))
    }

    @Synchronized
    fun acceptPush(cfg: NasConfigSnapshot, sent: NasArchiveIdentity, returned: NasArchiveIdentity?) {
        val now = requireWrite(cfg)
        if (sent.id != now.id || (!sent.legacy && (returned == null || !returned.canFollow(sent))) ||
            (sent.legacy && returned != null)) {
            rejected(cfg)
            throw NasArchiveHoldException(ArchiveCondition.RECHECK.message)
        }
        // A newer status reply can win the race while an older push response is in flight.
        if (returned != null && returned.canFollow(now)) {
            persist(returned)
            publish(NasArchiveState(ArchiveCondition.READY, returned, returned))
        }
    }

    /** Call on IO under the sync mutex. The data swap is local only. Never hold this
     * monitor across a network operation or expose an old cursor to a newly accepted target. */
    fun rebind(cfg: NasConfigSnapshot, mark: NasArchiveIdentity, swap: () -> Unit) {
        val ref = synchronized(this) {
            check(!mark.legacy && cfg.sameArchiveConfig(checked) && state.value.remote == mark &&
                state.value.condition != ArchiveCondition.CHECKING) {
                "核对结果已过期，请重新检查"
            }
            persist(mark, interrupted = true)
            publish(NasArchiveState(ArchiveCondition.CHECKING, current().identity, mark))
            serial
        }
        try {
            // Encoding a large ledger must not hold the monitor used by the settings UI.
            swap()
            synchronized(this) {
                check(ref == serial && cfg.sameArchiveConfig(checked)) { "配对信息已经变化，请重新核对" }
                persist(mark)
                publish(NasArchiveState(ArchiveCondition.READY, mark, mark))
            }
        } catch (failure: Throwable) {
            synchronized(this) {
                if (ref == serial) publish(NasArchiveState(ArchiveCondition.INTERRUPTED, current().identity, mark))
            }
            throw failure
        }
    }
}

internal fun NasRemoteStatus.asLegacy(config: NasConfigSnapshot): NasArchiveIdentity {
    val versionParts = version.split('.')
    if (versionParts.firstOrNull() != "1" || versionParts.getOrNull(1)?.toIntOrNull() !in 0..3 ||
        recordsCount < 0 || snapshotsCount < 0) throw IOException("NAS 未返回有效的资料库标识")
    return NasArchiveIdentity.legacy(config, recordsCount.toLong(), snapshotsCount.toLong())
}
