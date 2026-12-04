package com.melonhu.indexrecord.logic

import android.content.Context
import android.os.Build
import com.melonhu.indexrecord.BuildConfig
import com.melonhu.indexrecord.data.PlatformCatalog
import com.melonhu.indexrecord.diagnostics.CaptureEvent
import com.melonhu.indexrecord.diagnostics.CaptureOutcome
import com.melonhu.indexrecord.diagnostics.DiagnosticNote
import com.melonhu.indexrecord.diagnostics.DiagnosticProtocol
import com.melonhu.indexrecord.diagnostics.DiagnosticsCodec
import com.melonhu.indexrecord.diagnostics.DiagnosticsEnvironment
import com.melonhu.indexrecord.diagnostics.DiagnosticsJournal
import com.melonhu.indexrecord.diagnostics.DiagnosticsReport
import com.melonhu.indexrecord.diagnostics.FunnelAggregator
import com.melonhu.indexrecord.diagnostics.FunnelSnapshot
import com.melonhu.indexrecord.diagnostics.PlatformHealth
import com.melonhu.indexrecord.diagnostics.PlatformHealthEvaluator
import java.io.File
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 采集诊断的唯一写入口。
 *
 * 两条硬约束：
 * 1. 记录不能影响采集。写盘在独立单线程上跑，异常全部吞掉。
 * 2. 落盘内容必须已经脱敏。链接在写之前就砍掉查询串与数字 ID。
 *
 * 只记录「计数与结局」，不保存 payload：诊断要能安全地发出去，
 * 就不该把用户看过的内容一起打包。
 */
internal object DiagnosticsRecorder {

    private const val PREFS_NAME = "capture_diagnostics"
    private const val KEY_ENABLED = "journal_enabled"
    private const val BUNDLE_DIR = "diagnostics"
    private const val MAX_TAIL_LINES = 400

    private val started = AtomicBoolean(false)
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "capture-diagnostics").apply { isDaemon = true }
    }
    private val versionCache = ConcurrentHashMap<String, String>()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var journal: DiagnosticsJournal? = null

    @Volatile
    private var enabled = true

    fun init(context: Context) {
        if (!started.compareAndSet(false, true)) return
        val app = context.applicationContext
        appContext = app
        enabled = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, true)
        journal = DiagnosticsJournal(
            File(File(app.filesDir, BUNDLE_DIR), DiagnosticsJournal.FILE_NAME)
        )
    }

    fun isEnabled(context: Context): Boolean {
        init(context)
        return enabled
    }

    fun setEnabled(context: Context, value: Boolean) {
        init(context)
        enabled = value
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, value)
            .apply()
    }

    private fun session(): Pair<Context, DiagnosticsJournal>? {
        val context = appContext ?: return null
        val target = journal ?: return null
        if (!enabled) return null
        return context to target
    }

    /** 入口处记一笔：payload 已经进了数据库，后面解析成什么样是另一回事。 */
    fun recordReceived(hostApp: String) {
        val (context, target) = session() ?: return
        append(
            target,
            DiagnosticsCodec.encodeReceived(
                timestamp = System.currentTimeMillis(),
                hostApp = hostApp,
                hostVersion = hostVersion(context, hostApp)
            )
        )
    }

    /**
     * hook 进程回传的计数帧。返回 true 表示这条 URL 属于诊断通道，
     * 调用方不要再把它当成 RawData 入库。
     */
    fun recordFrame(url: String, payload: String): Boolean {
        if (!DiagnosticProtocol.isDiagnosticUrl(url)) return false
        val active = session() ?: return true
        // 坏帧直接丢弃，不能污染漏斗。
        if (DiagnosticsCodec.decode(payload) == null) return true
        append(active.second, payload)
        return true
    }

    fun recordCapture(
        hostApp: String,
        outcome: CaptureOutcome,
        records: Int,
        notes: List<DiagnosticNote>,
        sampleUrl: String
    ) {
        val (context, target) = session() ?: return
        val event = CaptureEvent(
            timestamp = System.currentTimeMillis(),
            hostApp = hostApp,
            hostVersion = hostVersion(context, hostApp),
            outcome = outcome,
            records = records,
            notes = notes.take(8),
            sampleUrl = sampleUrl
        )
        append(target, DiagnosticsCodec.encodeCapture(event))
    }

    /** 写库的真实记录数按平台汇总成一行，比每条记录写一行日志便宜得多。 */
    fun recordWritten(platform: String, records: Int) {
        val active = session() ?: return
        if (platform.isBlank() || records <= 0) return
        append(
            active.second,
            DiagnosticsCodec.encodeWritten(
                timestamp = System.currentTimeMillis(),
                hostApp = "",
                platform = platform,
                records = records
            )
        )
    }

    fun snapshot(context: Context): FunnelSnapshot {
        init(context)
        val entries = journal?.readEntries().orEmpty()
        return FunnelAggregator(platformResolver = { hostApp ->
            PlatformCatalog.platformForPackage(hostApp) ?: hostApp
        }).aggregate(entries)
    }

    fun healthMap(
        snapshot: FunnelSnapshot,
        now: Long = System.currentTimeMillis()
    ): Map<String, PlatformHealth> = snapshot.platforms.associate { platform ->
        platform.platform to PlatformHealthEvaluator.evaluate(platform, now)
    }

    fun buildMarkdown(
        context: Context,
        snapshot: FunnelSnapshot,
        health: Map<String, PlatformHealth>
    ): String = DiagnosticsReport.renderMarkdown(snapshot, health, environment(context))

    fun buildJson(
        context: Context,
        snapshot: FunnelSnapshot,
        health: Map<String, PlatformHealth>
    ): String = DiagnosticsReport.renderJson(snapshot, health, environment(context))

    fun writeBundle(
        context: Context,
        target: OutputStream,
        snapshot: FunnelSnapshot,
        health: Map<String, PlatformHealth>
    ) {
        init(context)
        val markdown = buildMarkdown(context, snapshot, health)
        val json = buildJson(context, snapshot, health)
        val tail = journal?.rawLines()?.takeLast(MAX_TAIL_LINES).orEmpty()
        // 先写临时文件再整体拷贝，避免 SAF 流写一半失败留下半个 zip。
        val temp = File(context.cacheDir, "diagnostics_bundle.zip")
        DiagnosticsReport.writeBundle(temp, markdown, json, tail)
        try {
            temp.inputStream().use { input ->
                input.copyTo(target)
                target.flush()
            }
        } finally {
            temp.delete()
        }
    }

    fun clear(context: Context) {
        init(context)
        journal?.clear()
    }

    fun journalSizeBytes(context: Context): Long {
        init(context)
        return journal?.sizeBytes() ?: 0L
    }

    fun defaultBundleName(now: Long = System.currentTimeMillis()): String =
        DiagnosticsReport.bundleFileName(now)

    private fun environment(context: Context): DiagnosticsEnvironment = DiagnosticsEnvironment(
        appVersion = BuildConfig.VERSION_NAME,
        androidRelease = Build.VERSION.RELEASE ?: "",
        deviceModel = "${Build.MANUFACTURER ?: ""} ${Build.MODEL ?: ""}".trim(),
        generatedAt = System.currentTimeMillis()
    )

    private fun append(target: DiagnosticsJournal, line: String) {
        executor.execute {
            runCatching { target.append(line) }
        }
    }

    /**
     * 宿主版本是判断「升级后失效」的唯一依据，按包名缓存，
     * 避免每条 payload 都去查一次 PackageManager。
     */
    private fun hostVersion(context: Context, hostApp: String): String {
        if (hostApp.isBlank()) return ""
        versionCache[hostApp]?.let { return it }
        val version = runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(hostApp, 0).versionName.orEmpty()
        }.getOrDefault("")
        versionCache[hostApp] = version
        return version
    }
}
