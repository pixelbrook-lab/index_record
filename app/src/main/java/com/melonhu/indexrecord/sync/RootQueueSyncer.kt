package com.melonhu.indexrecord.sync

import android.content.Context
import android.util.Log
import com.melonhu.indexrecord.data.PlatformCatalog
import com.melonhu.indexrecord.data.model.RawData
import com.melonhu.indexrecord.logic.DiagnosticsRecorder
import io.objectbox.BoxStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pulls host capture queues directly through a single interactive `su` session,
 * bypassing broadcast wake-up and ContentProvider/Binder IPC.
 */
object RootQueueSyncer {
    private const val TAG = "RootQueueSyncer"
    private const val QUEUE_DIR = HookCaptureClient.QUEUE_DIR
    private const val PROBE_TIMEOUT_MS = 30_000L
    private const val SESSION_TIMEOUT_MS = 30_000L
    private const val BATCH_SIZE = 25
    private const val BATCH_FLUSH_BYTES = 1024 * 1024
    private const val DELETE_CHUNK_SIZE = 100
    private const val MAX_META_BYTES = 64 * 1024
    private const val MAX_STDERR_BYTES = 4096
    private const val MAX_LINE_BYTES = 64 * 1024

    private val SAFE_PACKAGE_REGEX = Regex("^[A-Za-z0-9._]+$")
    private val syncMutex = Mutex()
    private val watchdog = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "root-queue-watchdog").apply { isDaemon = true }
    }

    sealed interface SyncResult {
        data class Success(
            val pulled: Int,
            val deleted: Int,
            val skippedLocked: Int
        ) : SyncResult

        data class RootUnavailable(val reason: String) : SyncResult
    }

    internal data class QueueEntryRef(val pkg: String, val token: String)
    internal data class ParsedQueuePath(val pkg: String, val token: String, val isMeta: Boolean)
    internal data class CapturedItem(
        val pkg: String,
        val token: String,
        val meta: CaptureQueue.Metadata,
        val payloadBytes: ByteArray
    )

    private data class PendingMeta(val pkg: String, val token: String, val bytes: ByteArray)

    fun probeRoot(): Boolean {
        val process = try {
            ProcessBuilder("su", "-M", "-c", "id").start()
        } catch (e: Exception) {
            Log.w(TAG, "Root probe failed to start su", e)
            return false
        }
        val timedOut = AtomicBoolean(false)
        val timer = watchdog.schedule({
            timedOut.set(true)
            process.destroyForcibly()
        }, PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        val stderr = startStderrDrain(process)
        return try {
            val output = process.inputStream.use { it.readBytes().toString(StandardCharsets.UTF_8) }
            val finished = process.waitFor(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            val exitCode = if (finished) process.exitValue() else -1
            val granted = finished && !timedOut.get() && exitCode == 0 && output.contains("uid=0")
            if (!granted) {
                Log.w(TAG, "Root probe denied (exit=$exitCode, timedOut=${timedOut.get()}, stderr=${stderr.text()})")
            }
            granted
        } catch (e: Exception) {
            Log.w(TAG, "Root probe failed", e)
            false
        } finally {
            timer.cancel(false)
            process.destroyForcibly()
        }
    }

    suspend fun syncAll(context: Context, store: BoxStore): SyncResult {
        val dataRoot = File(context.applicationInfo.dataDir).parentFile
            ?: return SyncResult.RootUnavailable("Missing app data parent directory")
        val rawBox = store.boxFor(RawData::class.java)
        return syncFromDataRoot(
            dataRootPath = dataRoot.absolutePath,
            packages = PlatformCatalog.hostPackages,
            suCommand = listOf("su", "-M"),
            onCommitBatch = { items ->
                val entities = items.mapNotNull { item ->
                    val hostApp = item.meta.hostApp.ifBlank { item.pkg }
                    val encoded = RawPayloadCodec.encode(item.payloadBytes, hostApp)
                    if (encoded.isBlank()) {
                        null
                    } else {
                        RawData(
                            url = item.meta.url,
                            json = encoded,
                            hostApp = hostApp,
                            timestamp = item.meta.timestamp
                        ) to QueueEntryRef(item.pkg, item.token)
                    }
                }
                if (entities.isEmpty()) {
                    emptyList()
                } else {
                    rawBox.put(entities.map { it.first })
                    entities.forEach { (raw, _) -> DiagnosticsRecorder.recordReceived(raw.hostApp) }
                    entities.map { it.second }
                }
            }
        )
    }

    internal suspend fun syncFromDataRoot(
        dataRootPath: String,
        packages: List<String>,
        suCommand: List<String>,
        timeoutMs: Long = SESSION_TIMEOUT_MS,
        logger: (String, Throwable?) -> Unit = ::defaultLog,
        onCommitBatch: (List<CapturedItem>) -> List<QueueEntryRef>
    ): SyncResult = syncMutex.withLock {
        runSingleSession(dataRootPath, packages, suCommand, timeoutMs, logger, onCommitBatch)
    }

    private fun runSingleSession(
        dataRootPath: String,
        packages: List<String>,
        suCommand: List<String>,
        timeoutMs: Long,
        logger: (String, Throwable?) -> Unit,
        onCommitBatch: (List<CapturedItem>) -> List<QueueEntryRef>
    ): SyncResult {
        val validPackages = packages.filter { SAFE_PACKAGE_REGEX.matches(it) }
        val allowedSet = validPackages.toSet()
        if (validPackages.isEmpty()) {
            return SyncResult.Success(pulled = 0, deleted = 0, skippedLocked = 0)
        }

        val process = try {
            ProcessBuilder(suCommand).start()
        } catch (e: Exception) {
            return SyncResult.RootUnavailable(e.message ?: "Cannot start su")
        }
        val timedOut = AtomicBoolean(false)
        val timer = watchdog.schedule({
            timedOut.set(true)
            process.destroyForcibly()
        }, timeoutMs, TimeUnit.MILLISECONDS)
        val stderr = startStderrDrain(process)

        val input = BufferedInputStream(process.inputStream, 64 * 1024)
        val output = BufferedOutputStream(process.outputStream, 16 * 1024)
        val normalizedRoot = dataRootPath.trimEnd('/')
        val quotedRoot = shellQuote(normalizedRoot)
        val pkgList = validPackages.joinToString(" ")

        val startMs = System.nanoTime() / 1_000_000L
        var pulled = 0
        var deleted = 0
        var skippedLocked = 0

        try {
            // Phase 1: single scan across all hostPackages queue dirs + batched stat & /proc/locks.
            writeCommand(
                output,
                """
                LC_ALL=C
                DATA_ROOT=$quotedRoot
                QDIR='$QUEUE_DIR'
                PKGS='$pkgList'
                echo IR_PHASE1
                NON_EMPTY=""
                for pkg in ${'$'}PKGS; do
                  d="${'$'}DATA_ROOT/${'$'}pkg/cache/${'$'}QDIR"
                  [ -d "${'$'}d" ] || continue
                  set -- "${'$'}d"/*.meta
                  [ -e "${'$'}1" ] || continue
                  NON_EMPTY="${'$'}NON_EMPTY ${'$'}pkg"
                done
                if [ -z "${'$'}NON_EMPTY" ]; then
                  echo IR_EMPTY
                else
                  echo IR_STAT_BEGIN
                  set --
                  for pkg in ${'$'}NON_EMPTY; do
                    l="${'$'}DATA_ROOT/${'$'}pkg/cache/${'$'}QDIR/.sync.lock"
                    [ -f "${'$'}l" ] && set -- "${'$'}@" "${'$'}l"
                  done
                  [ "${'$'}#" -gt 0 ] && stat -c '%d %i %n' "${'$'}@" 2>/dev/null || true
                  echo IR_STAT_END
                  echo IR_LOCKS_BEGIN
                  cat /proc/locks 2>/dev/null || true
                  echo IR_LOCKS_END
                  echo "IR_NON_EMPTY${'$'}NON_EMPTY"
                fi
                """.trimIndent()
            )

            val firstLine = readAsciiLine(input)
            if (firstLine != "IR_PHASE1") {
                val exit = waitForExit(process)
                val reason = stderr.text().ifBlank { "su exited with code $exit" }
                return SyncResult.RootUnavailable(reason)
            }

            val phase1Line = readAsciiLine(input)
            if (phase1Line == "IR_EMPTY") {
                sendExit(output)
                waitForExit(process)
                val elapsedMs = System.nanoTime() / 1_000_000L - startMs
                logger("Root sync complete: pulled=0 deleted=0 skippedLocked=0 elapsedMs=$elapsedMs", null)
                return SyncResult.Success(pulled = 0, deleted = 0, skippedLocked = 0)
            }
            if (phase1Line != "IR_STAT_BEGIN") {
                throw IOException("Unexpected phase 1 response: $phase1Line")
            }

            val lockKeys = parseStatLines(input, "IR_STAT_END", normalizedRoot, allowedSet)
            expectLine(input, "IR_LOCKS_BEGIN")
            val lockedKeys = parseLockedKeys(input, "IR_LOCKS_END")
            val nonEmptyLine = readAsciiLine(input).orEmpty()
            if (!nonEmptyLine.startsWith("IR_NON_EMPTY")) {
                throw IOException("Unexpected non-empty marker: $nonEmptyLine")
            }
            val nonEmptyPkgs = nonEmptyLine
                .removePrefix("IR_NON_EMPTY")
                .trim()
                .split(' ')
                .filter { it in allowedSet }

            val eligiblePkgs = nonEmptyPkgs.filter { pkg ->
                val lockKey = lockKeys[pkg]
                lockKey == null || lockKey !in lockedKeys
            }
            skippedLocked = nonEmptyPkgs.size - eligiblePkgs.size
            if (eligiblePkgs.isEmpty()) {
                sendExit(output)
                waitForExit(process)
                return SyncResult.Success(pulled = 0, deleted = 0, skippedLocked = skippedLocked)
            }

            // Phase 2: stream matching .meta + .bin pairs through a single tar stream.
            val eligibleList = eligiblePkgs.joinToString(" ")
            writeCommand(
                output,
                """
                for pkg in $eligibleList; do
                  d="${'$'}DATA_ROOT/${'$'}pkg/cache/${'$'}QDIR"
                  for m in "${'$'}d"/*.meta; do
                    [ -f "${'$'}m" ] || continue
                    b="${'$'}{m%.meta}.bin"
                    [ -f "${'$'}b" ] || continue
                    echo "${'$'}pkg/cache/${'$'}QDIR/${'$'}{m##*/}"
                    echo "${'$'}pkg/cache/${'$'}QDIR/${'$'}{b##*/}"
                  done
                done | {
                  if IFS= read -r first; then
                    echo IR_TAR
                    { echo "${'$'}first"; cat; } | tar -cf - -C "${'$'}DATA_ROOT" -T - 2>/dev/null
                    rc=${'$'}?
                    dd if=/dev/zero bs=512 count=2 2>/dev/null
                    echo "IR_DONE ${'$'}rc"
                  else
                    echo IR_NO_FILES
                  fi
                }
                """.trimIndent()
            )

            val committed = ArrayList<QueueEntryRef>()
            val transferMarker = readAsciiLine(input)
            if (transferMarker == "IR_TAR") {
                val (batchPulled, committedRefs) = consumeTarStream(
                    input = input,
                    allowedPackages = allowedSet,
                    logger = logger,
                    onCommitBatch = onCommitBatch
                )
                pulled = batchPulled
                committed.addAll(committedRefs)
            } else if (transferMarker != "IR_NO_FILES") {
                throw IOException("Unexpected phase 2 marker: $transferMarker")
            }

            // Phase 3: re-check host POSIX locks and batch-delete .meta markers first, then .bin payloads.
            if (committed.isNotEmpty()) {
                val committedPkgs = committed.mapTo(LinkedHashSet()) { it.pkg }.joinToString(" ")
                writeCommand(
                    output,
                    """
                    echo IR_DEL_STAT_BEGIN
                    set --
                    for pkg in $committedPkgs; do
                      l="${'$'}DATA_ROOT/${'$'}pkg/cache/${'$'}QDIR/.sync.lock"
                      [ -f "${'$'}l" ] && set -- "${'$'}@" "${'$'}l"
                    done
                    [ "${'$'}#" -gt 0 ] && stat -c '%d %i %n' "${'$'}@" 2>/dev/null || true
                    echo IR_DEL_STAT_END
                    echo IR_DEL_LOCKS_BEGIN
                    cat /proc/locks 2>/dev/null || true
                    echo IR_DEL_LOCKS_END
                    """.trimIndent()
                )
                expectLine(input, "IR_DEL_STAT_BEGIN")
                val delLockKeys = parseStatLines(input, "IR_DEL_STAT_END", normalizedRoot, allowedSet)
                expectLine(input, "IR_DEL_LOCKS_BEGIN")
                val delLockedKeys = parseLockedKeys(input, "IR_DEL_LOCKS_END")

                val unlockedToDelete = committed.filter { ref ->
                    val lockKey = delLockKeys[ref.pkg]
                    lockKey == null || lockKey !in delLockedKeys
                }
                if (unlockedToDelete.isNotEmpty()) {
                    val script = buildString {
                        // Delete commit markers (.meta) before payloads (.bin) to match CaptureQueue.deletePair.
                        for (suffix in listOf(".meta", ".bin")) {
                            unlockedToDelete.chunked(DELETE_CHUNK_SIZE).forEach { chunk ->
                                append("rm -f --")
                                chunk.forEach { ref ->
                                    val fullPath = "$normalizedRoot/${ref.pkg}/cache/$QUEUE_DIR/${ref.token}$suffix"
                                    append(' ')
                                    append(shellQuote(fullPath))
                                }
                                append(" 2>/dev/null || true\n")
                            }
                        }
                        append("echo IR_DELETED\n")
                    }
                    writeCommand(output, script)
                    expectLine(input, "IR_DELETED")
                    deleted = unlockedToDelete.size
                }
            }

            sendExit(output)
            waitForExit(process)
            val elapsedMs = System.nanoTime() / 1_000_000L - startMs
            logger("Root sync complete: pulled=$pulled deleted=$deleted skippedLocked=$skippedLocked elapsedMs=$elapsedMs", null)
            return SyncResult.Success(pulled = pulled, deleted = deleted, skippedLocked = skippedLocked)
        } catch (e: Exception) {
            logger("Root queue sync aborted (timedOut=${timedOut.get()}, stderr=${stderr.text()})", e)
            return if (pulled > 0) {
                SyncResult.Success(pulled = pulled, deleted = deleted, skippedLocked = skippedLocked)
            } else {
                SyncResult.RootUnavailable(e.message ?: "Root queue sync failed")
            }
        } finally {
            timer.cancel(false)
            try { output.close() } catch (_: Exception) {}
            try { input.close() } catch (_: Exception) {}
            process.destroyForcibly()
        }
    }

    internal fun consumeTarStream(
        input: BufferedInputStream,
        allowedPackages: Set<String>,
        logger: (String, Throwable?) -> Unit = ::defaultLog,
        onCommitBatch: (List<CapturedItem>) -> List<QueueEntryRef>
    ): Pair<Int, List<QueueEntryRef>> {
        val reader = TarStreamReader(input)
        val committed = ArrayList<QueueEntryRef>()
        val pendingBatch = ArrayList<CapturedItem>(BATCH_SIZE)
        var pendingPayloadBytes = 0
        var pendingMeta: PendingMeta? = null
        var pulled = 0
        var commitFailed = false

        fun flushBatch() {
            if (pendingBatch.isEmpty()) return
            try {
                val refs = onCommitBatch(pendingBatch)
                committed.addAll(refs)
                pulled += refs.size
            } catch (e: Exception) {
                logger("Failed to commit pulled RawData batch; host files retained", e)
                commitFailed = true
            } finally {
                pendingBatch.clear()
                pendingPayloadBytes = 0
            }
        }

        while (true) {
            val tarEntry = reader.nextEntry() ?: break
            if (commitFailed) continue
            val parsedPath = parseQueuePath(tarEntry.name, allowedPackages) ?: continue
            if (parsedPath.isMeta) {
                pendingMeta = if (tarEntry.bytes.size <= MAX_META_BYTES) {
                    PendingMeta(parsedPath.pkg, parsedPath.token, tarEntry.bytes)
                } else {
                    null
                }
                continue
            }

            val meta = pendingMeta ?: continue
            if (meta.pkg != parsedPath.pkg || meta.token != parsedPath.token) continue
            pendingMeta = null

            val metadata = try {
                CaptureQueue.parseMeta(meta.token, meta.bytes)
            } catch (e: IOException) {
                logger("Cannot read capture metadata; retained ${meta.pkg}/${meta.token}", e)
                continue
            }

            pendingBatch.add(CapturedItem(meta.pkg, meta.token, metadata, tarEntry.bytes))
            pendingPayloadBytes += tarEntry.bytes.size
            if (pendingBatch.size >= BATCH_SIZE || pendingPayloadBytes >= BATCH_FLUSH_BYTES) {
                flushBatch()
            }
        }
        if (!commitFailed) {
            flushBatch()
        }

        val doneLine = reader.readSentinelLine()
        if (doneLine == null || !doneLine.startsWith("IR_DONE ")) {
            throw IOException("Missing tar completion marker: $doneLine")
        }
        val tarRc = doneLine.removePrefix("IR_DONE ").trim().toIntOrNull()
        if (tarRc != null && tarRc != 0) {
            logger("tar reported concurrent changes (rc=$tarRc); committed=${committed.size}", null)
        }
        return pulled to committed
    }

    internal fun parseQueuePath(path: String, allowedPackages: Set<String>): ParsedQueuePath? {
        val parts = path.split('/')
        if (parts.size != 4) return null
        val pkg = parts[0]
        if (pkg !in allowedPackages || parts[1] != "cache" || parts[2] != QUEUE_DIR) return null
        val name = parts[3]
        if (name.isEmpty() || name.contains('\\') || name.contains('\u0000')) {
            return null
        }
        return when {
            name.endsWith(".meta") -> {
                val token = name.removeSuffix(".meta")
                if (token.isEmpty() || token == "." || token == "..") null else ParsedQueuePath(pkg, token, isMeta = true)
            }
            name.endsWith(".bin") -> {
                val token = name.removeSuffix(".bin")
                if (token.isEmpty() || token == "." || token == "..") null else ParsedQueuePath(pkg, token, isMeta = false)
            }
            else -> null
        }
    }

    private fun defaultLog(message: String, error: Throwable?) {
        if (error != null) {
            Log.w(TAG, message, error)
        } else {
            Log.i(TAG, message)
        }
    }

    internal fun formatLockKey(deviceId: Long, inode: Long): String {
        val major = ((deviceId ushr 8) and 0xfffL) or ((deviceId ushr 32) and 0xfffL.inv())
        val minor = (deviceId and 0xffL) or ((deviceId ushr 12) and 0xfff00L)
        return String.format(Locale.ROOT, "%02x:%02x:%d", major, minor, inode)
    }

    internal fun parseLockedKeys(lines: List<String>): Set<String> {
        val locked = HashSet<String>()
        for (line in lines) {
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size < 6) continue
            val kind = parts[1]
            if (kind == "POSIX" || kind == "OFDLCK") {
                locked.add(parts[5])
            }
        }
        return locked
    }

    private fun parseLockedKeys(input: BufferedInputStream, endMarker: String): Set<String> {
        val lines = ArrayList<String>()
        while (true) {
            val line = readAsciiLine(input) ?: throw IOException("Unexpected EOF before $endMarker")
            if (line == endMarker) break
            lines.add(line)
        }
        return parseLockedKeys(lines)
    }

    private fun parseStatLines(
        input: BufferedInputStream,
        endMarker: String,
        normalizedRoot: String,
        allowedPackages: Set<String>
    ): Map<String, String> {
        val result = HashMap<String, String>()
        val prefix = "$normalizedRoot/"
        val suffix = "/cache/$QUEUE_DIR/.sync.lock"
        while (true) {
            val line = readAsciiLine(input) ?: throw IOException("Unexpected EOF before $endMarker")
            if (line == endMarker) break
            val s1 = line.indexOf(' ')
            if (s1 <= 0) continue
            val s2 = line.indexOf(' ', s1 + 1)
            if (s2 <= s1 + 1) continue
            val dev = line.substring(0, s1).toLongOrNull() ?: continue
            val inode = line.substring(s1 + 1, s2).toLongOrNull() ?: continue
            val path = line.substring(s2 + 1)
            if (!path.startsWith(prefix) || !path.endsWith(suffix)) continue
            val pkg = path.substring(prefix.length, path.length - suffix.length)
            if (pkg in allowedPackages) {
                result[pkg] = formatLockKey(dev, inode)
            }
        }
        return result
    }

    private fun expectLine(input: BufferedInputStream, expected: String) {
        val actual = readAsciiLine(input)
        if (actual != expected) {
            throw IOException("Expected '$expected', got '$actual'")
        }
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val out = ByteArrayOutputStream(64)
        while (true) {
            val b = input.read()
            if (b == -1) return if (out.size() == 0) null else out.toString(StandardCharsets.UTF_8.name()).trimEnd('\r')
            if (b == '\n'.code) return out.toString(StandardCharsets.UTF_8.name()).trimEnd('\r')
            out.write(b)
            if (out.size() > MAX_LINE_BYTES) throw IOException("Protocol line too long")
        }
    }

    private fun writeCommand(output: BufferedOutputStream, script: String) {
        output.write(script.toByteArray(StandardCharsets.UTF_8))
        if (!script.endsWith('\n')) output.write('\n'.code)
        output.flush()
    }

    private fun sendExit(output: BufferedOutputStream) {
        try {
            writeCommand(output, "exit\n")
        } catch (_: IOException) {
            // Process may have already exited.
        }
    }

    private fun waitForExit(process: Process): Int = try {
        if (process.waitFor(2, TimeUnit.SECONDS)) process.exitValue() else -1
    } catch (_: Exception) {
        -1
    }

    private fun shellQuote(value: String): String = "'${value.replace("'", "'\\''")}'"

    private class StderrBuffer {
        private val out = ByteArrayOutputStream()
        @Synchronized
        fun append(bytes: ByteArray, length: Int) {
            val remaining = MAX_STDERR_BYTES - out.size()
            if (remaining > 0) out.write(bytes, 0, minOf(length, remaining))
        }
        @Synchronized
        fun text(): String = out.toString(StandardCharsets.UTF_8.name()).trim()
    }

    private fun startStderrDrain(process: Process): StderrBuffer {
        val buffer = StderrBuffer()
        Thread({
            try {
                process.errorStream.use { err ->
                    val chunk = ByteArray(1024)
                    while (true) {
                        val n = err.read(chunk)
                        if (n == -1) break
                        buffer.append(chunk, n)
                    }
                }
            } catch (_: Exception) {}
        }, "root-queue-stderr").apply {
            isDaemon = true
            start()
        }
        return buffer
    }
}
