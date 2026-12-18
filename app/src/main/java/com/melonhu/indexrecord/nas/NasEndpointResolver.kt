package com.melonhu.indexrecord.nas

import android.os.Looper
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal data class NasResolvedEndpoint(
    val baseUrl: String,
    val route: Route,
    val latencyMs: Long
) {
    enum class Route { LAN, WAN }
}

/**
 * Network-layer transport guard attached to all NAS OkHttp clients.
 * Blocks cleartext HTTP (including 301/302 downgrade redirects) to any non-RFC1918 / non-local host
 * so the 256-bit Bearer Token can never leak over public plaintext HTTP even when Android's
 * network_security_config permits dynamic RFC1918 LAN IPs.
 */
internal object NasTransportSecurityInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val urlStr = request.url.toString()
        if (!NasEndpointResolver.isEndpointUrlPermitted(urlStr)) {
            throw IOException("已拦截发往非私有公网地址的明文 HTTP 请求：${request.url.host}")
        }
        return chain.proceed(request)
    }
}

/**
 * Dual-endpoint selector with strict transport hygiene & singleflight probe coalescing:
 * - On Wi-Fi, probes LAN URL first so home traffic stays local.
 * - Coalesces concurrent probes for the same (lan, wan, isWifi) key into a single `/healthz` call
 *   so N concurrent image requests never trigger N parallel 1.2s LAN timeout storms.
 * - Seamlessly falls back to WAN HTTPS URL when away from home or when LAN is unreachable.
 * - Blocks cleartext HTTP to public Internet hosts (HTTP is allowed strictly for RFC1918 / loopback / .local / .lan / .home).
 */
internal class NasEndpointResolver(
    private val probeClient: OkHttpClient = OkHttpClient.Builder()
        .addNetworkInterceptor(NasTransportSecurityInterceptor)
        .connectTimeout(600, TimeUnit.MILLISECONDS)
        .readTimeout(900, TimeUnit.MILLISECONDS)
        .callTimeout(1200, TimeUnit.MILLISECONDS)
        .build(),
    private val isWifiProvider: () -> Boolean = { true },
    private val nowProvider: () -> Long = { System.currentTimeMillis() }
) {
    private class InFlightProbe {
        val latch = CountDownLatch(1)
        @Volatile
        var result: NasResolvedEndpoint? = null
    }

    private val cacheLock = Any()
    private var cacheGeneration: Long = 0L
    private var cachedEndpoint: NasResolvedEndpoint? = null
    private var cachedKey: String = ""
    private var cachedAtMs: Long = 0L
    private val inFlight = HashMap<String, InFlightProbe>()

    fun invalidateCache() = synchronized(cacheLock) {
        cacheGeneration++
        cachedEndpoint = null
        cachedKey = ""
        cachedAtMs = 0L
        inFlight.clear()
    }

    fun resolve(config: NasConfigSnapshot, forceRefresh: Boolean = false): NasResolvedEndpoint? {
        val lan = config.lanBaseUrl.trim().trimEnd('/')
        val wan = config.wanBaseUrl.trim().trimEnd('/')
        val isWifi = isWifiProvider()
        val cacheKey = "$lan|$wan|$isWifi"
        val now = nowProvider()

        var existingProbe: InFlightProbe? = null
        var leaderProbe: InFlightProbe? = null
        var startedGen = 0L

        synchronized(cacheLock) {
            if (!forceRefresh && cachedEndpoint != null && cachedKey == cacheKey && now - cachedAtMs < CACHE_TTL_MS) {
                return cachedEndpoint
            }
            val ongoing = inFlight[cacheKey]
            if (ongoing != null) {
                existingProbe = ongoing
            } else {
                startedGen = cacheGeneration
                val created = InFlightProbe()
                inFlight[cacheKey] = created
                leaderProbe = created
            }
        }

        if (existingProbe != null) {
            try {
                existingProbe!!.latch.await()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            return existingProbe!!.result
        }

        val probe = leaderProbe!!
        var chosen: NasResolvedEndpoint? = null
        try {
            chosen = resolveUncached(lan = lan, wan = wan, isWifi = isWifi)
            probe.result = chosen
            return chosen
        } finally {
            synchronized(cacheLock) {
                if (inFlight[cacheKey] === probe) {
                    inFlight.remove(cacheKey)
                }
                if (chosen != null && cacheGeneration == startedGen) {
                    cachedEndpoint = chosen
                    cachedKey = cacheKey
                    cachedAtMs = nowProvider()
                }
            }
            probe.latch.countDown()
        }
    }

    private fun resolveUncached(lan: String, wan: String, isWifi: Boolean): NasResolvedEndpoint? {
        val lanAllowed = lan.isNotBlank() && isEndpointUrlPermitted(lan)
        val wanAllowed = wan.isNotBlank() && isEndpointUrlPermitted(wan)
        val sameUnifiedEndpoint = lanAllowed && wanAllowed && lan.equals(wan, ignoreCase = true)

        return when {
            sameUnifiedEndpoint -> {
                val route = if (isWifi) NasResolvedEndpoint.Route.LAN else NasResolvedEndpoint.Route.WAN
                val latency = probeHealthz(lan)
                NasResolvedEndpoint(lan, route, latency)
            }
            lanAllowed && isWifi -> {
                val lanLatency = probeHealthz(lan)
                if (lanLatency >= 0L) {
                    NasResolvedEndpoint(lan, NasResolvedEndpoint.Route.LAN, lanLatency)
                } else if (wanAllowed) {
                    NasResolvedEndpoint(wan, NasResolvedEndpoint.Route.WAN, -1L)
                } else {
                    NasResolvedEndpoint(lan, NasResolvedEndpoint.Route.LAN, -1L)
                }
            }
            wanAllowed -> NasResolvedEndpoint(wan, NasResolvedEndpoint.Route.WAN, -1L)
            lanAllowed -> NasResolvedEndpoint(lan, NasResolvedEndpoint.Route.LAN, -1L)
            else -> null
        }
    }

    private fun probeHealthz(baseUrl: String): Long {
        val started = System.nanoTime()
        return try {
            val req = Request.Builder().url("$baseUrl/healthz").get().build()
            probeClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started).coerceAtLeast(1L)
                } else {
                    -1L
                }
            }
        } catch (_: Throwable) {
            -1L
        }
    }

    companion object {
        private const val CACHE_TTL_MS = 30_000L
        private val IPV4_REGEX = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$")
        private val IPV6_CHARS_REGEX = Regex("^[0-9a-f:.%]+$")

        /**
         * Security invariant: public hosts MUST use HTTPS to protect the 256-bit Bearer Token.
         * Plain HTTP is permitted strictly for RFC1918 LAN IPs, loopback, CGNAT, link-local,
         * or local mDNS/LAN hostnames.
         */
        internal fun isEndpointUrlPermitted(rawUrl: String): Boolean {
            val uri = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return false
            val scheme = uri.scheme?.lowercase() ?: return false
            val host = uri.host?.lowercase()?.trim() ?: return false
            if (host.isEmpty()) return false
            if (scheme == "https") return true
            if (scheme != "http") return false
            return isPrivateOrLocalHost(host)
        }

        internal fun isPrivateOrLocalHost(host: String): Boolean =
            isPrivateOrLocalHost(host, allowDnsLookup = !isMainThread())

        internal fun isPrivateOrLocalHost(host: String, allowDnsLookup: Boolean): Boolean {
            val clean = host.trim().lowercase().removePrefix("[").removeSuffix("]").removeSuffix(".")
            if (clean.isEmpty()) return false

            if (clean == "localhost" ||
                clean.endsWith(".local") ||
                clean.endsWith(".lan") ||
                clean.endsWith(".home") ||
                clean.endsWith(".home.arpa") ||
                clean.endsWith(".localdomain")
            ) {
                return true
            }

            // Pure IPv4 literal check — never falls through to blocking DNS.
            val ipv4 = IPV4_REGEX.matchEntire(clean)
            if (ipv4 != null) {
                return isPrivateIpv4(
                    ipv4.groupValues[1].toIntOrNull(),
                    ipv4.groupValues[2].toIntOrNull(),
                    ipv4.groupValues[3].toIntOrNull(),
                    ipv4.groupValues[4].toIntOrNull()
                )
            }

            // Strict IPv6 literal check (must contain ':' and only hex/colon/dot/% chars) so public domains
            // like fc2.com / fdic.gov are NEVER treated as ULA, and public IPv6 literals never fall through to DNS.
            if (clean.contains(':') && IPV6_CHARS_REGEX.matches(clean)) {
                val baseIpv6 = clean.substringBefore('%')
                if (baseIpv6 == "::1" || baseIpv6 == "0:0:0:0:0:0:0:1") {
                    return true
                }
                if (baseIpv6.startsWith("::ffff:")) {
                    val mapped = baseIpv6.removePrefix("::ffff:")
                    val mappedIpv4 = IPV4_REGEX.matchEntire(mapped)
                    if (mappedIpv4 != null) {
                        return isPrivateIpv4(
                            mappedIpv4.groupValues[1].toIntOrNull(),
                            mappedIpv4.groupValues[2].toIntOrNull(),
                            mappedIpv4.groupValues[3].toIntOrNull(),
                            mappedIpv4.groupValues[4].toIntOrNull()
                        )
                    }
                }
                val firstGroup = baseIpv6.substringBefore(':')
                if (firstGroup.length == 4) {
                    val firstWord = firstGroup.toIntOrNull(16)
                    if (firstWord != null) {
                        // ULA fc00::/7 or Link-local fe80::/10
                        if ((firstWord and 0xFE00) == 0xFC00 || (firstWord and 0xFFC0) == 0xFE80) {
                            return true
                        }
                    }
                }
                return false
            }

            // Multi-label public domain names (e.g. nas.example.com) must NEVER be permitted over HTTP
            // and must NEVER trigger blocking DNS on the main thread.
            if (clean.contains('.') || !allowDnsLookup) {
                return false
            }

            // Single-label local hostname (e.g. "fnos") resolved strictly off the main thread.
            return runCatching {
                val addr = InetAddress.getByName(clean)
                addr.isSiteLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress
            }.getOrDefault(false)
        }

        private fun isPrivateIpv4(a: Int?, b: Int?, c: Int?, d: Int?): Boolean {
            if (a == null || b == null || c == null || d == null) return false
            if (a !in 0..255 || b !in 0..255 || c !in 0..255 || d !in 0..255) return false
            return a == 10 ||
                a == 127 ||
                (a == 192 && b == 168) ||
                (a == 172 && b in 16..31) ||
                (a == 100 && b in 64..127) ||
                (a == 169 && b == 254)
        }

        private fun isMainThread(): Boolean = runCatching {
            val mainLooper = Looper.getMainLooper()
            mainLooper != null && mainLooper.thread === Thread.currentThread()
        }.getOrDefault(false)
    }
}
