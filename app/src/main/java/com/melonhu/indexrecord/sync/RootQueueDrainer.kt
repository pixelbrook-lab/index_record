package com.melonhu.indexrecord.sync

import android.content.Context
import android.os.Process
import android.util.Log
import com.melonhu.indexrecord.data.model.RawData
import com.melonhu.indexrecord.diagnostics.DiagnosticProtocol
import com.melonhu.indexrecord.logic.DiagnosticsRecorder
import com.melonhu.indexrecord.parser.reddit.RedditCaptureFilter
import io.objectbox.Box
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

/**
 * Root-assisted fallback drainer for offline or frozen host capture queues.
 *
 * When ROM wake-path controls (e.g. HyperOS/MIUI WakePathChecker) block a host process from
 * cold-starting HookDataProvider and the host process is later killed or frozen before
 * IndexRecord sends ACTION_SYNC, captured files remain stranded in
 * /data/user/<uId>/<pkg>/cache/index_record_queue. This drainer copies published (.meta + .bin)
 * pairs under the same .sync.lock used by CaptureQueue, persists them to RawData in batches,
 * and deletes source pairs only after persistence succeeds.
 *
 * On non-root devices or when su is denied, all operations return 0 silently without throwing.
 */
class RootQueueDrainer(
    private val stagingRoot: File,
    private val appUid: Int,
    private val persistBatch: (List<RawData>) -> Unit,
    private val shell: ShellRunner = ProcessShellRunner,
    private val recordDiagnostic: (url: String, json: String) -> Unit = { u, j ->
        DiagnosticsRecorder.recordFrame(u, j)
    },
    private val recordReceived: (hostApp: String) -> Unit = { h ->
        DiagnosticsRecorder.recordReceived(h)
    },
    private val log: (String, Throwable?) -> Unit = { msg, err ->
        if (err != null) Log.w(TAG, msg, err) else Log.i(TAG, msg)
    },
    private val batchSize: Int = BATCH_SIZE
) {
    constructor(context: Context, rawBox: Box<RawData>) : this(
        stagingRoot = File(context.cacheDir, "root_drain"),
        appUid = Process.myUid(),
        persistBatch = { batch -> rawBox.put(batch) }
    )

    data class ShellResult(val exitCode: Int, val stdout: String, val stderr: String)

    fun interface ShellRunner {
        fun execRoot(script: String, timeoutMs: Long): ShellResult
    }

    object ProcessShellRunner : ShellRunner {
        // Android 11+ App Data Isolation mounts an empty tmpfs at /data/user inside each app's
        // mount namespace (only bind-mounting that app's own data dir). Under KernelSU/Magisk
        // default "inherited" mount namespace, plain `su` cannot see other host packages' queues.
        // Prefer `su --mount-master` (global mount namespace) and fall back to plain `su` only
        // if an older su binary rejects `--mount-master`.
        @Volatile
        private var useMountMaster: Boolean = true

        override fun execRoot(script: String, timeoutMs: Long): ShellResult {
            if (useMountMaster) {
                val res = runCommand(listOf("su", "--mount-master", "-c", "sh -s"), script, timeoutMs)
                if (res.exitCode == 0) return res
                val errLower = res.stderr.lowercase()
                if (errLower.contains("unrecognized") ||
                    errLower.contains("unknown option") ||
                    errLower.contains("invalid option") ||
                    errLower.contains("usage:")
                ) {
                    useMountMaster = false
                    return runCommand(listOf("su", "-c", "sh -s"), script, timeoutMs)
                }
                return res
            }
            return runCommand(listOf("su", "-c", "sh -s"), script, timeoutMs)
        }

        private fun runCommand(cmd: List<String>, script: String, timeoutMs: Long): ShellResult {
            return try {
                val proc = ProcessBuilder(cmd).start()
                proc.outputStream.use { out ->
                    out.write(script.toByteArray(StandardCharsets.UTF_8))
                    if (!script.endsWith("\n")) out.write('\n'.code)
                    out.flush()
                }
                val stdoutBuilder = StringBuilder()
                val stderrBuilder = StringBuilder()
                val outThread = Thread {
                    try {
                        stdoutBuilder.append(proc.inputStream.bufferedReader(StandardCharsets.UTF_8).readText())
                    } catch (_: Exception) {
                    }
                }
                val errThread = Thread {
                    try {
                        stderrBuilder.append(proc.errorStream.bufferedReader(StandardCharsets.UTF_8).readText())
                    } catch (_: Exception) {
                    }
                }
                outThread.start()
                errThread.start()
                val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
                if (!finished) {
                    proc.destroyForcibly()
                    outThread.join(500)
                    errThread.join(500)
                    return ShellResult(-1, stdoutBuilder.toString(), "timeout")
                }
                outThread.join(1000)
                errThread.join(1000)
                ShellResult(proc.exitValue(), stdoutBuilder.toString(), stderrBuilder.toString())
            } catch (e: Exception) {
                ShellResult(-1, "", e.message.orEmpty())
            }
        }
    }

    @Volatile
    private var rootAvailability: Boolean? = null

    private val userId: Int get() = (appUid / 100_000).coerceAtLeast(0)

    /**
     * Scans and drains offline queues for the given host packages.
     *
     * @param hostPackages Host packages to inspect.
     * @param forceRecheck Re-probe su availability even if a previous probe failed.
     * @param maxEntriesPerRun Upper bound on drained entries in a single invocation.
     * @param onBatchPersisted Invoked after each batch is committed to RawData so callers can
     *                         trigger incremental parsing without spiking memory.
     * @return Total number of entries consumed (persisted to RawData, recorded as diagnostic,
     *         or dropped by Reddit ad filtering).
     */
    suspend fun drainOfflineQueues(
        hostPackages: List<String>,
        forceRecheck: Boolean = false,
        maxEntriesPerRun: Int = DEFAULT_MAX_ENTRIES_PER_RUN,
        onBatchPersisted: suspend () -> Unit = {}
    ): Int {
        if (hostPackages.isEmpty() || maxEntriesPerRun <= 0) return 0
        if (!draining.compareAndSet(false, true)) return 0
        try {
            if (!isRootAvailable(forceRecheck)) return 0
            val safePackages = hostPackages.filter { SAFE_PACKAGE_REGEX.matches(it) }.distinct()
            if (safePackages.isEmpty()) return 0

            val pendingPackages = findPackagesWithQueuedMeta(safePackages)
            if (pendingPackages.isEmpty()) return 0

            var totalDrained = 0
            for (pkg in pendingPackages) {
                if (totalDrained >= maxEntriesPerRun) break
                val remaining = maxEntriesPerRun - totalDrained
                totalDrained += drainPackage(pkg, remaining, onBatchPersisted)
            }
            if (totalDrained > 0) {
                log("Root fallback drained $totalDrained capture(s) from ${pendingPackages.size} host(s)", null)
            }
            return totalDrained
        } catch (e: Exception) {
            log("Root fallback drain aborted", e)
            return 0
        } finally {
            draining.set(false)
        }
    }

    internal fun isRootAvailable(forceRecheck: Boolean): Boolean {
        val cached = rootAvailability
        if (cached != null && !forceRecheck) return cached
        val res = shell.execRoot("id -u", PROBE_TIMEOUT_MS)
        val ok = res.exitCode == 0 && res.stdout.trim() == "0"
        rootAvailability = ok
        return ok
    }

    private fun findPackagesWithQueuedMeta(packages: List<String>): List<String> {
        val pkgList = packages.joinToString(" ")
        val script = """
            u=$userId
            for pkg in $pkgList; do
              q="/data/user/${'$'}u/${'$'}pkg/cache/${HookCaptureClient.QUEUE_DIR}"
              if [ -d "${'$'}q" ]; then
                hit=${'$'}(ls -1 "${'$'}q" 2>/dev/null | grep -m1 '\.meta${'$'}')
                if [ -n "${'$'}hit" ]; then
                  printf '%s\n' "${'$'}pkg"
                fi
              fi
            done
        """.trimIndent()
        val res = shell.execRoot(script, SCAN_TIMEOUT_MS)
        if (res.exitCode != 0) return emptyList()
        return res.stdout.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && SAFE_PACKAGE_REGEX.matches(it) }
            .toList()
    }

    private suspend fun drainPackage(
        pkg: String,
        maxForPkg: Int,
        onBatchPersisted: suspend () -> Unit
    ): Int {
        var pkgDrained = 0
        val pkgStage = File(stagingRoot, pkg)
        while (pkgDrained < maxForPkg) {
            val batchLimit = minOf(batchSize, maxForPkg - pkgDrained)
            val stagedTokens = stageBatch(pkg, pkgStage, batchLimit)
            if (stagedTokens.isEmpty()) break

            val confirmedTokens = mutableListOf<String>()
            val pendingEntities = mutableListOf<RawData>()
            val pendingEntityTokens = mutableListOf<String>()
            val redditAdIds = if (pkg == REDDIT_PACKAGE) loadRedditAdIds(pkgStage) else emptySet()

            for (token in stagedTokens) {
                val metaFile = File(pkgStage, "$token.meta")
                val binFile = File(pkgStage, "$token.bin")
                if (!metaFile.isFile || !binFile.isFile) continue
                val entry = try {
                    CaptureQueue.readMeta(metaFile)
                } catch (e: Exception) {
                    log("Skipping corrupt meta $pkg/$token", e)
                    continue
                }
                val bytes = try {
                    Files.readAllBytes(binFile.toPath())
                } catch (e: Exception) {
                    log("Cannot read staged payload $pkg/$token", e)
                    continue
                }

                val payloadText = if (pkg == REDDIT_PACKAGE) {
                    val filtered = filterRedditPayload(bytes, redditAdIds)
                    if (filtered == null) {
                        confirmedTokens.add(token)
                        continue
                    }
                    filtered
                } else {
                    RawPayloadCodec.encode(bytes, entry.hostApp.ifBlank { pkg })
                }

                if (DiagnosticProtocol.isDiagnosticUrl(entry.url)) {
                    try {
                        recordDiagnostic(entry.url, payloadText)
                    } catch (e: Exception) {
                        log("Cannot record diagnostic frame $pkg/$token", e)
                    }
                    confirmedTokens.add(token)
                    continue
                }

                if (payloadText.isBlank()) {
                    log("Skipping blank payload $pkg/$token", null)
                    continue
                }

                val hostApp = entry.hostApp.ifBlank { pkg }
                val ts = if (entry.timestamp > 0) entry.timestamp else System.currentTimeMillis()
                pendingEntities.add(
                    RawData(
                        url = entry.url,
                        json = payloadText,
                        hostApp = hostApp,
                        timestamp = ts
                    )
                )
                pendingEntityTokens.add(token)
            }

            if (pendingEntities.isNotEmpty()) {
                try {
                    persistBatch(pendingEntities)
                    for (entity in pendingEntities) {
                        try {
                            recordReceived(entity.hostApp)
                        } catch (_: Exception) {
                        }
                    }
                    confirmedTokens.addAll(pendingEntityTokens)
                } catch (e: Exception) {
                    log("Failed to persist staged batch for $pkg", e)
                    clearDir(pkgStage)
                    break
                }
            }

            clearDir(pkgStage)

            if (confirmedTokens.isEmpty()) break
            if (!deleteSourcePairs(pkg, confirmedTokens)) {
                log("Failed to delete confirmed source pairs for $pkg; stopping package drain", null)
                break
            }

            pkgDrained += confirmedTokens.size
            if (pendingEntities.isNotEmpty()) {
                try {
                    onBatchPersisted()
                } catch (e: Exception) {
                    log("onBatchPersisted callback failed", e)
                }
            }
            if (stagedTokens.size < batchLimit) break
        }
        return pkgDrained
    }

    private fun stageBatch(pkg: String, stageDir: File, limit: Int): List<String> {
        // Ensure stagingRoot exists under our own app process so it carries our exact
        // SELinux MLS context (e.g. s0:c144,c257,c512,c768) for chcon below.
        stagingRoot.mkdirs()
        val stageParentPath = stagingRoot.absolutePath
        val stagePath = stageDir.absolutePath
        val copyAdIds = if (pkg == REDDIT_PACKAGE) {
            """
                adfile="/data/user/${'$'}u/$pkg/cache/$REDDIT_AD_IDS_FILE"
                if [ -f "${'$'}adfile" ]; then
                  cp "${'$'}adfile" "${'$'}stage/$REDDIT_AD_IDS_FILE" 2>/dev/null || true
                fi
            """.trimIndent()
        } else {
            ""
        }
        // Use subshell redirection `(...) 9>>"$q/.sync.lock"` so Android mksh passes fd 9
        // without FD_CLOEXEC to toybox `/system/bin/flock -n 9`.
        val script = """
            u=$userId
            q="/data/user/${'$'}u/$pkg/cache/${HookCaptureClient.QUEUE_DIR}"
            stage_parent="$stageParentPath"
            stage="$stagePath"
            uid=$appUid
            [ -d "${'$'}q" ] || exit 0
            rm -rf "${'$'}stage"
            mkdir -p "${'$'}stage"
            do_copy() {
              $copyAdIds
              ls -1 "${'$'}q" 2>/dev/null | grep '\.meta${'$'}' | sort | {
                count=0
                while IFS= read -r name; do
                  token=${'$'}{name%.meta}
                  if [ -f "${'$'}q/${'$'}token.bin" ]; then
                    cp "${'$'}q/${'$'}token.meta" "${'$'}q/${'$'}token.bin" "${'$'}stage/" 2>/dev/null || continue
                    printf '%s\n' "${'$'}token"
                    count=${'$'}((count + 1))
                    [ "${'$'}count" -ge $limit ] && break
                  fi
                done
              }
              chown -R "${'$'}uid:${'$'}uid" "${'$'}stage" 2>/dev/null || true
              chmod 700 "${'$'}stage" 2>/dev/null || true
              chmod 600 "${'$'}stage"/* 2>/dev/null || true
              if command -v chcon >/dev/null 2>&1; then
                set -- ${'$'}(ls -Zd "${'$'}stage_parent" 2>/dev/null)
                case "${'$'}1" in
                  *:*) chcon -R "${'$'}1" "${'$'}stage" 2>/dev/null || true ;;
                esac
              fi
            }
            if command -v flock >/dev/null 2>&1; then
              (
                if flock -n 9; then
                  do_copy
                else
                  printf '__LOCKED__\n'
                fi
              ) 9>>"${'$'}q/.sync.lock"
            else
              do_copy
            fi
        """.trimIndent()
        val res = shell.execRoot(script, BATCH_TIMEOUT_MS)
        if (res.exitCode != 0) return emptyList()
        val lines = res.stdout.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.any { it == "__LOCKED__" }) {
            return emptyList()
        }
        return lines.filter { SAFE_TOKEN_REGEX.matches(it) }
    }

    private fun deleteSourcePairs(pkg: String, tokens: List<String>): Boolean {
        val safeTokens = tokens.filter { SAFE_TOKEN_REGEX.matches(it) }
        if (safeTokens.isEmpty()) return true
        val tokenLines = safeTokens.joinToString("\n") + "\n"
        val inlineScript = buildString {
            appendLine("u=$userId")
            appendLine("q=\"/data/user/\$u/$pkg/cache/${HookCaptureClient.QUEUE_DIR}\"")
            appendLine("[ -d \"\$q\" ] || exit 0")
            appendLine("do_del() {")
            appendLine("  while IFS= read -r token; do")
            appendLine("    [ -z \"\$token\" ] && continue")
            appendLine("    rm -f \"\$q/\$token.meta\"")
            appendLine("    rm -f \"\$q/\$token.bin\"")
            appendLine("  done <<'__IDX_TOKENS__'")
            append(tokenLines)
            appendLine("__IDX_TOKENS__")
            appendLine("}")
            appendLine("if command -v flock >/dev/null 2>&1; then")
            appendLine("  (")
            appendLine("    if flock -n 9; then")
            appendLine("      do_del")
            appendLine("    else")
            appendLine("      exit 2")
            appendLine("    fi")
            appendLine("  ) 9>>\"\$q/.sync.lock\"")
            appendLine("else")
            appendLine("  do_del")
            appendLine("fi")
        }
        val res = shell.execRoot(inlineScript, BATCH_TIMEOUT_MS)
        return res.exitCode == 0
    }

    private fun loadRedditAdIds(stageDir: File): Set<String> {
        val file = File(stageDir, REDDIT_AD_IDS_FILE)
        if (!file.isFile) return emptySet()
        return try {
            file.readLines(StandardCharsets.UTF_8)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toSet()
        } catch (_: Exception) {
            emptySet()
        }
    }

    private fun filterRedditPayload(bytes: ByteArray, adIds: Set<String>): String? {
        return try {
            val rawText = String(bytes, StandardCharsets.UTF_8)
            val old = JSONObject(rawText)
            val filtered = RedditCaptureFilter.envelope(
                old.opt("response"),
                old.opt("request"),
                adIds
            ) ?: return null
            filtered.toString()
        } catch (_: Exception) {
            String(bytes, StandardCharsets.UTF_8)
        }
    }

    private fun clearDir(dir: File) {
        try {
            dir.listFiles()?.forEach { it.delete() }
            dir.delete()
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val TAG = "RootQueueDrainer"
        private const val BATCH_SIZE = 200
        private const val DEFAULT_MAX_ENTRIES_PER_RUN = 10_000
        private const val PROBE_TIMEOUT_MS = 5_000L
        private const val SCAN_TIMEOUT_MS = 10_000L
        private const val BATCH_TIMEOUT_MS = 30_000L
        private const val REDDIT_PACKAGE = "com.reddit.frontpage"
        private const val REDDIT_AD_IDS_FILE = "index_record_reddit_ad_ids"

        private val SAFE_PACKAGE_REGEX = Regex("^[A-Za-z0-9._]+$")
        private val SAFE_TOKEN_REGEX = Regex("^[A-Za-z0-9._-]+$")
        private val draining = AtomicBoolean(false)
    }
}
