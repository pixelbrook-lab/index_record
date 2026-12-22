package com.melonhu.indexrecord.nas

import com.google.gson.JsonParser
import com.melonhu.indexrecord.search.*
import com.melonhu.indexrecord.viewmodel.SearchQuerySignal
import com.melonhu.indexrecord.viewmodel.SearchRequest
import com.melonhu.indexrecord.viewmodel.SearchViewModel
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class SearchTransportTest {
    private val filter = SearchFilter(sources = setOf(SearchMatchSource.TEXT_EXACT))

    @Test fun localProgressIsOptionalOnlyWhileUsingThePairedArchive() {
        val paired = NasConfigSnapshot(enabled = true, lanBaseUrl = "http://127.0.0.1:8787", bearerToken = "fixture")
        assertFalse(paired.showLocalIndexProgress(localOnly = false, showWithNas = false))
        assertTrue(paired.showLocalIndexProgress(localOnly = true, showWithNas = false))
        assertTrue(paired.showLocalIndexProgress(localOnly = false, showWithNas = true))
        for (local in listOf(NasConfigSnapshot(), paired.copy(enabled = false),
            paired.copy(remoteSearchEnabled = false), paired.copy(bearerToken = ""), paired.copy(lanBaseUrl = ""))) {
            assertTrue(local.showLocalIndexProgress(localOnly = false, showWithNas = false))
        }
    }

    @Test fun onlyModelSearchGetsTheColdStartBudget() = runBlocking {
        val requests = CopyOnWriteArrayList<Triple<Int, Int, Long>>()
        val client = OkHttpClient.Builder()
            .connectTimeout(3500, TimeUnit.MILLISECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                requests += Triple(chain.connectTimeoutMillis(), chain.readTimeoutMillis(), chain.call().timeout().timeoutNanos())
                Response.Builder().protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                    .request(chain.request()).body("""{"query":"test","results":[],"used_vector_search":false}""".toResponseBody()).build()
            }.build()
        try {
            val cfg = NasConfigSnapshot(enabled=true,wanBaseUrl="https://archive.example.org",bearerToken="fixture")
            val api = NasApiClient(searchClient = client)
            for (source in listOf(SearchMatchSource.TEXT_EXACT, SearchMatchSource.TEXT_SEMANTIC,
                SearchMatchSource.IMAGE_VISUAL, SearchMatchSource.OCR_EXACT)) {
                api.searchDetailed(cfg, "test", filter.copy(sources = setOf(source)), 5)
            }
            val normal = Triple(3500, 15000, TimeUnit.SECONDS.toNanos(15))
            val cold = Triple(3500, 45000, TimeUnit.SECONDS.toNanos(45))
            assertEquals(listOf(normal, cold, cold, normal), requests.toList())
        } finally {
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test fun delayedSearchIsCancelledAtSocketAndNewRequestDoesNotWaitSevenSeconds() = runBlocking {
        val cancelled = AtomicInteger()
        val starts = CopyOnWriteArrayList<String>()
        val sent = CopyOnWriteArrayList<Long>()
        val firstSeen = CompletableDeferred<Unit>()
        val nextSeen = CompletableDeferred<Unit>()
        val gotNew = CompletableDeferred<Unit>()
        val completions = CopyOnWriteArrayList<String>()
        val release = CountDownLatch(1)
        val client = OkHttpClient.Builder()
            .eventListener(object : EventListener() { override fun canceled(call: Call) { cancelled.incrementAndGet() } })
            .build()
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 8000
            val cfg = NasConfigSnapshot(enabled=true,wanBaseUrl="http://127.0.0.1:${server.localPort}",bearerToken="fixture")
            val transport = NasApiClient(searchClient = client)
            val acceptor = thread(isDaemon=true) {
                try {
                    repeat(2) {
                        val socket = server.accept()
                        thread(isDaemon=true) {
                            socket.use { connection ->
                                connection.soTimeout = 3000
                                val input = connection.getInputStream().bufferedReader()
                                var size = 0
                                while (true) {
                                    val header = input.readLine() ?: return@use
                                    if (header.isBlank()) break
                                    if (header.startsWith("Content-Length", true)) size = header.substringAfter(':').trim().toInt()
                                }
                                val request = CharArray(size)
                                var offset=0
                                while(offset<size) {
                                    val n=input.read(request,offset,size-offset)
                                    if(n<=0) return@use
                                    offset+=n
                                }
                                val term = JsonParser.parseString(String(request)).asJsonObject.get("query").asString
                                starts.add(term)
                                sent.add(System.nanoTime())
                                if (term == "old") {
                                    firstSeen.complete(Unit)
                                    release.await(7,TimeUnit.SECONDS)
                                } else nextSeen.complete(Unit)
                                val body = """{"query":"$term","results":[],"used_vector_search":false}"""
                                val wire = "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\n\r\n$body"
                                runCatching { connection.getOutputStream().apply { write(wire.toByteArray()); flush() } }
                            }
                        }
                    }
                } catch (_: java.io.IOException) { /* the fixture closes the socket in finally */ }
            }
            fun request(query:String) = SearchRequest(SearchQuerySignal(query,immediate=true),filter,20,cfg,0L)
            val queries=MutableStateFlow(request("old"))
            val subscription = launch {
                SearchViewModel.buildSearchUiFlow(queries) { req ->
                    NasSearchGateway.searchWithProviders(
                        req.signal.text,filter,20,cfg,
                        remoteSearch = { q,f,lim -> transport.searchDetailed(cfg,q,f,lim).output },
                        localSearch = { q,_,_-> HybridSearchOutput(q, emptyList(), emptyList(),false) }
                    )
                }.collect {
                    if (!it.isSearching) {
                        completions.add(it.query)
                        if (it.query == "new") gotNew.complete(Unit)
                    }
                }
            }
            try {
                withTimeout(4000) { firstSeen.await() }
                val submitted = System.nanoTime()
                queries.value = request("new")
                withTimeout(2000) { nextSeen.await(); gotNew.await() }
                val elapsed = TimeUnit.NANOSECONDS.toMillis(sent[1] - submitted)
                println("old call cancelled, new request entered loopback after $elapsed ms")
                assertTrue("query took $elapsed ms",elapsed < 500)
                assertEquals(listOf("old","new"),starts.toList())
                assertTrue(cancelled.get() >= 1)
                release.countDown()
                delay(80)
                assertEquals(listOf("new"),completions.toList())
            } finally {
                release.countDown()
                subscription.cancelAndJoin()
                server.close()
                acceptor.join(500)
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
            }
        }
    }

    @Test fun headersFacetsAndBindingApplyToEveryRemoteRoute() = runBlocking {
        val calls = CopyOnWriteArrayList<String>()
        val expected = "mock-archive"
        val allow = NasSearchAccess.allowed
        val header = NasSearchAccess.header
        val config = NasConfigSnapshot(enabled=true,wanBaseUrl="https://archive.example.org",bearerToken="fixture")
        val headers = CopyOnWriteArrayList<Pair<String?, String?>>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req=chain.request()
            headers.add(req.header("X-Archive-Id") to req.header("Authorization"))
            calls.add(req.url.encodedPath)
            val (code, json) = when (req.url.encodedPath) {
                "/api/v1/search/facets" -> 404 to "{}"
                "/api/v1/platforms" -> 200 to """{"platforms":[{"platform":"bilibili"}],"types":[{"key":"bilibili:video"}]}"""
                else -> 200 to """{"archiveId":"wrong","query":"example","results":[]}"""
            }
            Response.Builder().protocol(Protocol.HTTP_1_1).code(code).message("fixture")
                .request(req).body(json.toResponseBody()).build()
        }.build()
        try {
            NasSearchAccess.header = { expected }
            val api = NasApiClient(searchClient = client)
            assertEquals(setOf("bilibili:video"),api.searchFacets(config).types)
            val error = runCatching { api.searchDetailed(config,"example",filter,20) }.exceptionOrNull()
            assertEquals(409, (error as? NasHttpFailure)?.code)
            NasSearchAccess.allowed = { false }
            val blocked = runCatching { api.searchFacets(config) }.exceptionOrNull()
            assertEquals(409,(blocked as? NasHttpFailure)?.code)
            assertEquals(listOf("/api/v1/search/facets","/api/v1/platforms","/api/v1/search"), calls.toList())
            assertEquals(List(3) { expected to "Bearer fixture" }, headers.toList())
        } finally {
            NasSearchAccess.allowed=allow
            NasSearchAccess.header=header
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test fun imeCompositionDoesNotSubmitAndClearingDropsInFlightResults() = runBlocking {
        val requests = MutableStateFlow(SearchRequest(SearchQuerySignal("shou",composing=true),filter,10,NasConfigSnapshot(),0L))
        val outgoing = CopyOnWriteArrayList<String>()
        val emissions = CopyOnWriteArrayList<String>()
        val sent = CompletableDeferred<Unit>()
        val job=launch {
            SearchViewModel.buildSearchUiFlow(requests) { req ->
                outgoing.add(req.signal.text)
                sent.complete(Unit)
                kotlinx.coroutines.flow.flow {
                    withContext(NonCancellable) { delay(100) }
                    emit(SearchProgress(HybridSearchOutput(req.signal.text, emptyList(), emptyList(),false),false))
                }
            }.collect { emissions.add(it.query) }
        }
        try {
            delay(80)
            assertTrue(outgoing.isEmpty())
            requests.value=requests.value.copy(signal=SearchQuerySignal("收",immediate=true))
            withTimeout(1000){sent.await()}
            requests.value=requests.value.copy(signal=SearchQuerySignal("",immediate=true))
            delay(150)
            assertEquals(listOf("收"),outgoing.toList())
            assertEquals("",emissions.last())
        } finally { job.cancelAndJoin() }
    }
}
