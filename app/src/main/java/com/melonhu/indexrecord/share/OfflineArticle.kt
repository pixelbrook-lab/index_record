package com.melonhu.indexrecord.share

import android.content.Intent
import android.view.ContextThemeWrapper
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import com.melonhu.indexrecord.ui.theme.LocalIsDarkTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import java.io.ByteArrayInputStream
import java.io.File

internal enum class OfflineSource(val path: String, val host: String, val app: String) {
    ARCHIVE("archive", "", ""),
    ZHIHU("answer", "www.zhihu.com", "com.zhihu.android"),
    XHS("note", "www.xiaohongshu.com", "com.xingin.xhs")
}

/** Display the exact document, without page scripts, local file access or remote resources. */
@Composable
internal fun OfflineArticle(file: File, modifier: Modifier, source: OfflineSource) {
    // WebView derives prefers-color-scheme from its Android theme, independent of Compose.
    val dark = LocalIsDarkTheme.current
    val theme = if (dark) android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar
    key(theme) {
        PreviewWebView(file, modifier, source, theme)
    }
}

@Composable
private fun PreviewWebView(file: File, modifier: Modifier, source: OfflineSource, theme: Int) {
    AndroidView(
        modifier = modifier,
        factory = { context ->
            WebView(ContextThemeWrapper(context, theme)).apply {
                // WRAP_CONTENT can make the initial CSS viewport height zero in AndroidView.
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                )
                val local = "https://appassets.androidplatform.net/${source.path}/index.html"
                settings.javaScriptEnabled = false
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.domStorageEnabled = false
                settings.setSupportZoom(true)
                settings.builtInZoomControls = true
                settings.displayZoomControls = false
                settings.cacheMode = WebSettings.LOAD_NO_CACHE
                webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                        if (request.isForMainFrame && request.url.toString().substringBefore('#') == local) {
                            return WebResourceResponse(
                                "text/html", "utf-8", 200, "OK",
                                mapOf("Cache-Control" to "no-store"), file.inputStream().buffered()
                            )
                        }
                        return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(byteArrayOf()))
                    }

                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                        val url = request.url
                        if (request.isForMainFrame && url.toString().substringBefore('#') == local) return false
                        if (source != OfflineSource.ARCHIVE && request.hasGesture() && url.scheme == "https" && url.host == source.host) {
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, url).setPackage(source.app))
                            }
                        }
                        return true
                    }
                }
                loadUrl(local)
            }
        },
        onRelease = { it.stopLoading(); it.destroy() }
    )
}
