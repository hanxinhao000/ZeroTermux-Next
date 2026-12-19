package dev.zerotermux.plugins.data

import android.util.Log
import dev.zerotermux.plugins.PageRules
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.PageContribution
import dev.zerotermux.plugins.PluginPage
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Reads an installed plugin's page files; installation already validated them once. */
internal object PluginPageFiles {
    private const val TAG = "PluginPageFiles"

    /**
     * [page]'s component tree from the installed copy under [pluginsRoot]. Null when the file
     * is gone, unreadable or no longer valid — the installed copy was changed after the
     * install check — and the reason is logged for the problem report.
     */
    suspend fun read(pluginsRoot: File, plugin: InstalledPlugin, page: PageContribution): PluginPage? =
        withContext(Dispatchers.IO) {
            val versionDir = File(pluginsRoot, plugin.id).resolve(plugin.manifest.version)
            val file = File(versionDir, page.file)
            if (!file.toPath().normalize().startsWith(versionDir.toPath())) {
                Log.w(TAG, "plugin=${plugin.id} page=${page.id} file escapes the package")
                return@withContext null
            }
            val text = try {
                file.readText()
            } catch (e: IOException) {
                Log.w(TAG, "plugin=${plugin.id} page=${page.id} unreadable", e)
                return@withContext null
            }
            val contributions = plugin.manifest.contributions
            val targets = contributions.pages.map { it.id }.toSet() + contributions.panels.map { it.id }
            when (val parsed = PluginPages.parse(text, targets, PageRules.forSchema(plugin.manifest.schema))) {
                is PluginPages.PageResult.Success -> parsed.page
                is PluginPages.PageResult.Failure -> {
                    Log.w(TAG, "plugin=${plugin.id} page=${page.id} invalid: ${parsed.problems.first()}")
                    null
                }
            }
        }
}
