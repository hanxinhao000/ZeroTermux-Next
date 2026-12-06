package io.zerotermux.next.settings.ui

import androidx.core.net.toUri
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.zerotermux.next.BuildConfig
import io.zerotermux.next.R
import io.zerotermux.next.common.CenteredList
import io.zerotermux.next.common.AppIcon
import io.zerotermux.next.common.SectionHeading
import io.zerotermux.next.common.actionRow
import io.zerotermux.next.common.facts
import io.zerotermux.next.common.stringResource

/** One piece of work the app is built on or ships, with its license and where to read it. */
private class Credit(val name: String, val purpose: Int, val license: String, val url: String)

private val Credits = listOf(
    Credit("Termux", R.string.credit_termux, "GPL-3.0", "https://github.com/termux/termux-app"),
    Credit("ZeroTermux", R.string.credit_zerotermux, "GPL-3.0", "https://github.com/hanxinhao000/ZeroTermux"),
    Credit("AndroidX · Jetpack Compose", R.string.credit_androidx, "Apache-2.0", "https://developer.android.com/jetpack/androidx"),
    Credit("Material Symbols", R.string.credit_material_icons, "Apache-2.0", "https://github.com/google/material-design-icons"),
    Credit("Debian Open Use Logo", R.string.credit_debian, "CC BY-SA 3.0", "https://www.debian.org/logos/"),
    Credit("Ubuntu Circle of Friends", R.string.credit_ubuntu, "© Canonical", "https://ubuntu.com/legal/trademarks"),
)

private fun Context.openLink(url: String) = startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))

@Composable
internal fun AboutPage(onLicenses: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val build = when (BuildConfig.BUILD_TYPE) {
        "release" -> null
        "demo" -> stringResource(R.string.build_demo)
        else -> stringResource(R.string.build_debug)
    }
    CenteredList(modifier) {
        item(key = "identity") {
            Row(
                Modifier.padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // The launcher icon's foreground, enlarged past the box so its artwork fills 56 dp.
                Box(Modifier.size(56.dp), contentAlignment = Alignment.Center) {
                    androidx.compose.foundation.Image(
                        androidx.compose.ui.res.painterResource(R.drawable.ic_launcher_foreground),
                        contentDescription = null,
                        modifier = Modifier.requiredSize(108.dp),
                    )
                }
                Column {
                    SectionHeading(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineSmall)
                    Text(
                        facts(stringResource(R.string.version_name, BuildConfig.VERSION_NAME), build),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        item(key = "summary") {
            Text(
                stringResource(R.string.about_summary),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        item(key = "links") {
            Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Column {
                    LinkRow(
                        stringResource(R.string.about_original),
                        "github.com/hanxinhao000/ZeroTermux",
                        R.drawable.ic_open_in_new,
                    ) { context.openLink("https://github.com/hanxinhao000/ZeroTermux") }
                    LinkRow(stringResource(R.string.open_source_licenses), null, R.drawable.ic_chevron, onLicenses)
                }
            }
        }
    }
}

/** A card row; the trailing icon says whether it leaves the app (open in new) or opens a page (chevron). */
@Composable
private fun LinkRow(title: String, detail: String?, trailing: Int, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp).actionRow(onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (detail != null) {
                Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        AppIcon(trailing, modifier = Modifier.size(20.dp))
    }
}

@Composable
internal fun LicensesPage(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    CenteredList(modifier) {
        item {
            Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Column {
                    Credits.forEach { credit ->
                        LinkRow(
                            credit.name,
                            facts(stringResource(credit.purpose), credit.license),
                            R.drawable.ic_open_in_new,
                        ) { context.openLink(credit.url) }
                    }
                }
            }
        }
    }
}
