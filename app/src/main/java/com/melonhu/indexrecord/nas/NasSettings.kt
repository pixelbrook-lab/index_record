package com.melonhu.indexrecord.nas

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.JsonParser
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.URI
import java.net.URLDecoder

enum class NasImageProxyMode {
    OFF,
    FALLBACK_ON_404,
    PREFER_NAS_THUMB;

    companion object {
        fun fromStored(value: String?): NasImageProxyMode =
            entries.firstOrNull { it.name == value } ?: FALLBACK_ON_404
    }
}

internal data class NasConfigSnapshot(
    val enabled: Boolean = false,
    val lanBaseUrl: String = "",
    val wanBaseUrl: String = "",
    val bearerToken: String = "",
    val remoteSearchEnabled: Boolean = true,
    val autoSyncEnabled: Boolean = true,
    val syncWifiOnly: Boolean = false,
    val syncChargingOnly: Boolean = false,
    val detailFallbackEnabled: Boolean = true,
    val imageProxyMode: NasImageProxyMode = NasImageProxyMode.FALLBACK_ON_404,
    val mediaRelayEnabled: Boolean = false,
    val mediaRelayWifiOnly: Boolean = true,
    val pruneRetentionDays: Int = 30,
    val autoPruneEnabled: Boolean = false,
    val lastAutoPruneAt: Long = 0L
) {
    val isConfigured: Boolean
        get() = enabled && bearerToken.isNotBlank() && (lanBaseUrl.isNotBlank() || wanBaseUrl.isNotBlank())

    val usesRemoteSearch: Boolean get() = isConfigured && remoteSearchEnabled

    fun showLocalIndexProgress(localOnly: Boolean, showWithNas: Boolean): Boolean =
        !usesRemoteSearch || localOnly || showWithNas

    val webReaderUrl: String
        get() = wanBaseUrl.ifBlank { lanBaseUrl }.trim().trimEnd('/')
}

internal data class NasPairingPayload(
    val lanBaseUrl: String,
    val wanBaseUrl: String,
    val bearerToken: String
) {
    fun applyTo(current: NasConfigSnapshot) = current.copy(
        enabled = true,
        lanBaseUrl = lanBaseUrl.ifBlank { current.lanBaseUrl },
        wanBaseUrl = wanBaseUrl.ifBlank { current.wanBaseUrl },
        bearerToken = bearerToken.ifBlank { current.bearerToken }
    )
}

/** Only effects that require explicit work. Search and reading already observe the settings flow. */
internal data class NasConfigChanges(
    val connection: Boolean,
    val sync: Boolean,
    val media: Boolean,
    val startPruning: Boolean
)

internal fun NasConfigSnapshot.sameRelayConfig(other: NasConfigSnapshot) =
    sameArchiveConfig(other) && mediaRelayEnabled == other.mediaRelayEnabled &&
        mediaRelayWifiOnly == other.mediaRelayWifiOnly

internal fun NasConfigSnapshot.changesTo(next: NasConfigSnapshot): NasConfigChanges {
    val connection = !sameArchiveConfig(next)
    return NasConfigChanges(
        connection = connection,
        sync = connection || autoSyncEnabled != next.autoSyncEnabled ||
            syncWifiOnly != next.syncWifiOnly || syncChargingOnly != next.syncChargingOnly,
        media = !sameRelayConfig(next),
        startPruning = !autoPruneEnabled && next.autoPruneEnabled
    )
}

/**
 * Isolated preferences store for NAS companion settings so RecordSettings remains untouched on upstream merges.
 */
object NasSettings {
    private const val PREF_NAME = "nas_companion_settings"
    private const val KEY_ENABLED = "nas_enabled"
    private const val KEY_LAN_URL = "nas_lan_url"
    private const val KEY_WAN_URL = "nas_wan_url"
    private const val KEY_TOKEN = "nas_bearer_token"
    private const val KEY_REMOTE_SEARCH = "nas_remote_search"
    private const val KEY_SHOW_LOCAL_INDEX = "show_local_index_with_nas"
    private const val KEY_AUTO_SYNC = "nas_auto_sync"
    private const val KEY_WIFI_ONLY = "nas_sync_wifi_only"
    private const val KEY_CHARGING_ONLY = "nas_sync_charging_only"
    private const val KEY_DETAIL_FALLBACK = "nas_detail_fallback"
    private const val KEY_IMAGE_PROXY_MODE = "nas_image_proxy_mode"
    private const val KEY_MEDIA_RELAY_ENABLED = "nas_media_relay_enabled"
    private const val KEY_MEDIA_RELAY_WIFI_ONLY = "nas_media_relay_wifi_only"
    private const val KEY_PRUNE_DAYS = "nas_prune_retention_days"
    private const val KEY_AUTO_PRUNE = "nas_auto_prune_enabled"
    private const val KEY_LAST_AUTO_PRUNE_AT = "nas_last_auto_prune_at"

    private val lock = Any()

    @Volatile
    private var prefs: SharedPreferences? = null

    private val _config = MutableStateFlow(NasConfigSnapshot())
    internal val config: StateFlow<NasConfigSnapshot> = _config.asStateFlow()
    // View preference only. Toggling it must not restart transport, sync or indexing.
    private val _showLocalIndex = MutableStateFlow(false)
    internal val showLocalIndex = _showLocalIndex.asStateFlow()

    internal fun setShowLocalIndex(value: Boolean) {
        synchronized(lock) {
            prefs?.edit()?.putBoolean(KEY_SHOW_LOCAL_INDEX, value)?.apply()
            _showLocalIndex.value = value
        }
    }

    fun init(context: Context) {
        synchronized(lock) {
            if (prefs != null) return
            val appCtx = context.applicationContext ?: context
            val sp = appCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            prefs = sp
            _showLocalIndex.value = sp.getBoolean(KEY_SHOW_LOCAL_INDEX, false)
            _config.value = NasConfigSnapshot(
                enabled = sp.getBoolean(KEY_ENABLED, false),
                lanBaseUrl = sp.getString(KEY_LAN_URL, "").orEmpty(),
                wanBaseUrl = sp.getString(KEY_WAN_URL, "").orEmpty(),
                bearerToken = sp.getString(KEY_TOKEN, "").orEmpty(),
                remoteSearchEnabled = sp.getBoolean(KEY_REMOTE_SEARCH, true),
                autoSyncEnabled = sp.getBoolean(KEY_AUTO_SYNC, true),
                syncWifiOnly = sp.getBoolean(KEY_WIFI_ONLY, false),
                syncChargingOnly = sp.getBoolean(KEY_CHARGING_ONLY, false),
                detailFallbackEnabled = sp.getBoolean(KEY_DETAIL_FALLBACK, true),
                imageProxyMode = NasImageProxyMode.fromStored(sp.getString(KEY_IMAGE_PROXY_MODE, null)),
                mediaRelayEnabled = sp.getBoolean(KEY_MEDIA_RELAY_ENABLED, false),
                mediaRelayWifiOnly = sp.getBoolean(KEY_MEDIA_RELAY_WIFI_ONLY, true),
                pruneRetentionDays = sp.getInt(KEY_PRUNE_DAYS, 30).coerceIn(7, 365),
                autoPruneEnabled = sp.getBoolean(KEY_AUTO_PRUNE, false),
                lastAutoPruneAt = sp.getLong(KEY_LAST_AUTO_PRUNE_AT, 0L)
            )
        }
    }

    internal fun current(): NasConfigSnapshot = _config.value

    internal fun update(transform: (NasConfigSnapshot) -> NasConfigSnapshot): NasConfigChanges =
        synchronized(lock) {
            val previous = _config.value
            val next = transform(previous).let { cfg ->
                cfg.copy(
                    lanBaseUrl = normalizeBaseUrl(cfg.lanBaseUrl),
                    wanBaseUrl = normalizeBaseUrl(cfg.wanBaseUrl),
                    bearerToken = cfg.bearerToken.trim(),
                    pruneRetentionDays = cfg.pruneRetentionDays.coerceIn(7, 365)
                )
            }
            val changes = previous.changesTo(next)
            if (previous == next) return@synchronized changes
            _config.value = next
            prefs?.edit()
                ?.putBoolean(KEY_ENABLED, next.enabled)
                ?.putString(KEY_LAN_URL, next.lanBaseUrl)
                ?.putString(KEY_WAN_URL, next.wanBaseUrl)
                ?.putString(KEY_TOKEN, next.bearerToken)
                ?.putBoolean(KEY_REMOTE_SEARCH, next.remoteSearchEnabled)
                ?.putBoolean(KEY_AUTO_SYNC, next.autoSyncEnabled)
                ?.putBoolean(KEY_WIFI_ONLY, next.syncWifiOnly)
                ?.putBoolean(KEY_CHARGING_ONLY, next.syncChargingOnly)
                ?.putBoolean(KEY_DETAIL_FALLBACK, next.detailFallbackEnabled)
                ?.putString(KEY_IMAGE_PROXY_MODE, next.imageProxyMode.name)
                ?.putBoolean(KEY_MEDIA_RELAY_ENABLED, next.mediaRelayEnabled)
                ?.putBoolean(KEY_MEDIA_RELAY_WIFI_ONLY, next.mediaRelayWifiOnly)
                ?.putInt(KEY_PRUNE_DAYS, next.pruneRetentionDays)
                ?.putBoolean(KEY_AUTO_PRUNE, next.autoPruneEnabled)
                ?.putLong(KEY_LAST_AUTO_PRUNE_AT, next.lastAutoPruneAt)
                ?.apply()
            changes
        }

    internal fun normalizeBaseUrl(raw: String): String =
        raw.trim().trimEnd('/')

    /**
     * Validates a user-entered NAS endpoint URL (blank is allowed for clearing).
     * Rejects cleartext HTTP to public hosts to protect the Bearer Token.
     */
    internal fun validateEndpointInput(raw: String): String? {
        val normalized = normalizeBaseUrl(raw)
        if (normalized.isEmpty()) return null
        if (!NasEndpointResolver.isEndpointUrlPermitted(normalized)) {
            return "公网地址必须使用 HTTPS；仅局域网私有 IP（如 192.168.x.x / 10.x.x.x）或 .local 允许 HTTP"
        }
        return null
    }

    /**
     * Parses pairing URI (`indexrecord-nas://pair?lan=...&wan=...&token=...`) or JSON object
     * copied from the NAS Web Control Center.
     */
    internal fun parsePairingString(raw: String): NasPairingPayload? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("indexrecord-nas://", ignoreCase = true)) {
            return runCatching {
                val uri = URI(trimmed)
                val query = uri.rawQuery.orEmpty()
                val params = LinkedHashMap<String, String>()
                for (pair in query.split('&')) {
                    if (pair.isBlank()) continue
                    val idx = pair.indexOf('=')
                    if (idx > 0) {
                        val key = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
                        val value = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                        params[key] = value
                    }
                }
                val token = params["token"].orEmpty().trim()
                val lan = normalizeBaseUrl(params["lan"].orEmpty())
                val wan = normalizeBaseUrl(params["wan"].orEmpty())
                if (token.isBlank() && lan.isBlank() && wan.isBlank()) null
                else NasPairingPayload(lanBaseUrl = lan, wanBaseUrl = wan, bearerToken = token)
            }.getOrNull()
        }
        if (trimmed.startsWith("{")) {
            return runCatching {
                val obj = JsonParser.parseString(trimmed).asJsonObject
                val token = obj.get("token")?.asString.orEmpty().trim()
                val lan = normalizeBaseUrl(obj.get("lan")?.asString.orEmpty())
                val wan = normalizeBaseUrl(obj.get("wan")?.asString.orEmpty())
                if (token.isBlank() && lan.isBlank() && wan.isBlank()) null
                else NasPairingPayload(lanBaseUrl = lan, wanBaseUrl = wan, bearerToken = token)
            }.getOrNull()
        }
        return null
    }
}
