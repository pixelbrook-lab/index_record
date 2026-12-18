package com.melonhu.indexrecord.ui.settings

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.melonhu.indexrecord.R

private data class OpenSourceLibrary(
    val name: String,
    val license: String,
    val author: String,
    val url: String,
    val description: String
)

private val openSourceLibraries = listOf(
    OpenSourceLibrary(
        name = "Kotlin & Coroutines",
        license = "Apache-2.0",
        author = "JetBrains",
        url = "https://github.com/JetBrains/kotlin",
        description = "Modern programming language and asynchronous coroutine support"
    ),
    OpenSourceLibrary(
        name = "AndroidX & Jetpack Compose",
        license = "Apache-2.0",
        author = "Google",
        url = "https://developer.android.com/jetpack/compose",
        description = "Modern declarative UI toolkit and Android architecture components"
    ),
    OpenSourceLibrary(
        name = "ObjectBox",
        license = "Apache-2.0 / ObjectBox License",
        author = "ObjectBox Ltd.",
        url = "https://objectbox.io",
        description = "High-performance embedded object database for Android"
    ),
    OpenSourceLibrary(
        name = "LibXposed",
        license = "Apache-2.0",
        author = "LibXposed",
        url = "https://github.com/libxposed/api",
        description = "Next-generation modern Xposed framework API standard"
    ),
    OpenSourceLibrary(
        name = "Jsoup",
        license = "MIT",
        author = "Jonathan Hedley",
        url = "https://jsoup.org",
        description = "Java HTML parser that extracts and manipulates web data"
    ),
    OpenSourceLibrary(
        name = "Brotli",
        license = "MIT",
        author = "Google",
        url = "https://github.com/google/brotli",
        description = "Generic-purpose lossless compression algorithm decoder"
    ),
    OpenSourceLibrary(
        name = "CommonMark Java",
        license = "BSD-2-Clause",
        author = "Atlassian & Contributors",
        url = "https://github.com/commonmark/commonmark-java",
        description = "Java parser and renderer for Markdown text"
    ),
    OpenSourceLibrary(
        name = "Coil Compose",
        license = "Apache-2.0",
        author = "Coil Contributors",
        url = "https://github.com/coil-kt/coil",
        description = "Image loading library for Android backed by Kotlin Coroutines"
    ),
    OpenSourceLibrary(
        name = "Media3 ExoPlayer",
        license = "Apache-2.0",
        author = "Google",
        url = "https://github.com/androidx/media",
        description = "Application-level media player for Android"
    ),
    OpenSourceLibrary(
        name = "Gson",
        license = "Apache-2.0",
        author = "Google",
        url = "https://github.com/google/gson",
        description = "Java serialization and deserialization library for JSON"
    ),
    OpenSourceLibrary(
        name = "Ratex Android",
        license = "Apache-2.0",
        author = "erweixin",
        url = "https://github.com/erweixin/ratex-android",
        description = "Lightweight math rendering library based on KaTeX"
    ),
    OpenSourceLibrary(
        name = "Snipme Highlights",
        license = "Apache-2.0",
        author = "SnipMe",
        url = "https://github.com/SnipMe/highlights",
        description = "Syntax highlighting library for code snippets"
    ),
    OpenSourceLibrary(
        name = "AndroidX Palette",
        license = "Apache-2.0",
        author = "Google",
        url = "https://developer.android.com/jetpack/androidx/releases/palette",
        description = "Palette library to extract prominent colors from images"
    )
)

@Composable
internal fun OpenSourceLicensesScreen(
    onBack: () -> Unit,
    onOpenUrl: (String) -> Unit,
    onCopyUrl: (String) -> Unit
) {
    SettingsSubPageScaffold(
        title = stringResource(R.string.about_licenses),
        onBack = onBack
    ) {
        Spacer(modifier = Modifier.height(8.dp))

        // App License
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = stringResource(R.string.about_app_license_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Surface(
                        shape = RoundedCornerShape(4.dp),
                        color = MaterialTheme.colorScheme.primary
                    ) {
                        Text(
                            text = "GPL-3.0",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = stringResource(R.string.about_app_license_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Spacer(modifier = Modifier.height(20.dp))

        Text(
            text = stringResource(R.string.about_third_party_licenses_title),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 4.dp)
        )

        Spacer(modifier = Modifier.height(8.dp))

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
            )
        ) {
            Column(modifier = Modifier.padding(vertical = 4.dp)) {
                openSourceLibraries.forEachIndexed { index, lib ->
                    if (index > 0) {
                        HorizontalDivider(
                            modifier = Modifier.padding(horizontal = 16.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                        )
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .combinedClickable(
                                role = Role.Button,
                                onClick = { onOpenUrl(lib.url) },
                                onLongClick = { onCopyUrl(lib.url) }
                            )
                            .padding(horizontal = 16.dp, vertical = 14.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = lib.name,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier
                                    .weight(1f, fill = false)
                                    .padding(end = 8.dp)
                            )
                            Surface(
                                shape = RoundedCornerShape(4.dp),
                                color = MaterialTheme.colorScheme.secondaryContainer
                            ) {
                                Text(
                                    text = lib.license,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                        Text(
                            text = lib.description,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(top = 6.dp)
                        ) {
                            Text(
                                text = lib.url,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(12.dp)
                            )
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(24.dp))
    }
}
