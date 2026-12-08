package dev.zerotermux.settings.ui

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
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.zerotermux.BuildConfig
import dev.zerotermux.R
import dev.zerotermux.common.CenteredList
import dev.zerotermux.common.AppIcon
import dev.zerotermux.common.SectionHeading
import dev.zerotermux.common.actionRow
import dev.zerotermux.common.facts
import dev.zerotermux.common.stringResource
import dev.zerotermux.settings.LicenseComponent
import dev.zerotermux.settings.LicenseText

private fun Context.openLink(url: String) = startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))

/** Manifest text resolves to Chinese only when the app runs in a Chinese locale. */
@Composable
private fun LicenseText.resolved(): String {
    val isZh = LocalConfiguration.current.locales[0]?.language?.startsWith("zh") == true
    return resolve(isZh)
}

private fun linkDetail(url: String): String = url.removePrefix("https://").removePrefix("http://")

@Composable
internal fun AboutPage(onLicenses: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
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
                        stringResource(R.string.version_name, BuildConfig.VERSION_NAME),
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
                        stringResource(R.string.source_code),
                        "github.com/hanxinhao000/ZeroTermux-Next",
                        R.drawable.ic_open_in_new,
                    ) { context.openLink("https://github.com/hanxinhao000/ZeroTermux-Next") }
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
internal fun LicensesPage(
    components: List<LicenseComponent>,
    onOpen: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    CenteredList(modifier) {
        item {
            Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Column {
                    components.forEach { component ->
                        val purpose = component.purpose?.let { it.resolved() }
                        LinkRow(
                            component.name,
                            facts(purpose, component.license.resolved(), component.version),
                            R.drawable.ic_chevron,
                            onClick = { onOpen(component.id) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun LicenseDetailPage(
    component: LicenseComponent,
    releasePage: String?,
    licenseText: String?,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    CenteredList(modifier) {
        item(key = "summary") {
            Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(component.name, style = MaterialTheme.typography.titleLarge)
                    Text(
                        facts(component.version, component.license.resolved()),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    component.purpose?.let {
                        Text(it.resolved(), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
        component.source?.let { url ->
            item(key = "source") {
                Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                    LinkRow(
                        stringResource(R.string.source_code),
                        linkDetail(url),
                        R.drawable.ic_open_in_new,
                    ) { context.openLink(url) }
                }
            }
        }
        if (component.modified) {
            item(key = "modifications") {
                Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        SectionHeading(stringResource(R.string.license_modifications), style = MaterialTheme.typography.titleMedium)
                        component.modifications?.let {
                            Text(it.resolved(), style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
            releasePage?.let { url ->
                item(key = "corresponding-source") {
                    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                        LinkRow(
                            stringResource(R.string.license_corresponding_source),
                            linkDetail(url),
                            R.drawable.ic_open_in_new,
                        ) { context.openLink(url) }
                    }
                }
            }
        }
        item(key = "text") {
            Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionHeading(stringResource(R.string.license_full_text), style = MaterialTheme.typography.titleMedium)
                    SelectionContainer {
                        Text(licenseText.orEmpty(), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
    }
}
