package com.melonhu.indexrecord.ui.components

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import android.widget.Toast
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import com.melonhu.indexrecord.data.PlatformCatalog
import com.melonhu.indexrecord.presentation.ResolvedSourceLink
import com.melonhu.indexrecord.presentation.SourceLinkMode

@Composable
internal fun SourceLinkAction(
    link: ResolvedSourceLink?,
    platform: String
) {
    if (link == null) return
    val context = LocalContext.current
    val isAppScheme = link.mode == SourceLinkMode.APP_SCHEME
    val description = if (isAppScheme) {
        "在${PlatformCatalog.displayName(platform)}中打开"
    } else {
        "在默认浏览器中打开原帖"
    }
    IconButton(onClick = {
        if (!openSourceLink(context, link)) {
            Toast.makeText(context, "无法打开来源链接", Toast.LENGTH_SHORT).show()
        }
    }) {
        Icon(
            imageVector = if (isAppScheme) Icons.AutoMirrored.Filled.OpenInNew else Icons.Default.OpenInBrowser,
            contentDescription = description
        )
    }
}

internal fun openSourceLink(context: Context, link: ResolvedSourceLink): Boolean {
    if (link.mode == SourceLinkMode.APP_SCHEME) {
        val targetPkg = link.targetPackage?.takeIf { it.isNotBlank() }
        if (targetPkg != null && startViewIntent(context, link.url, targetPackage = targetPkg)) {
            return true
        }
        if (startViewIntent(context, link.url)) {
            return true
        }
        val fallback = link.fallbackBrowserUrl?.takeIf { it.isNotBlank() } ?: return false
        return startBrowserIntent(context, fallback)
    }
    return startBrowserIntent(context, link.url)
}

private const val TAG = "SourceLinkAction"

private fun startViewIntent(context: Context, url: String, targetPackage: String? = null): Boolean = runCatching {
    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (!targetPackage.isNullOrBlank()) setPackage(targetPackage)
    })
    true
}.onFailure {
    Log.w(TAG, "Failed to start view intent for $url (pkg=$targetPackage)", it)
}.getOrDefault(false)

private fun startBrowserIntent(context: Context, url: String): Boolean = runCatching {
    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        // Resolve a generic web URL so Android uses the default browser, not an app link.
        selector = Intent(Intent.ACTION_VIEW, Uri.parse("https://")).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }
    })
    true
}.onFailure {
    Log.w(TAG, "Failed to start browser selector intent for $url", it)
}.getOrElse {
    startViewIntent(context, url)
}
