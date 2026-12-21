@file:OptIn(ExperimentalDesignUiApi::class)

package org.polyfrost.oneclient.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.polyfrost.design.ui.ExperimentalDesignUiApi
import org.polyfrost.design.ui.components.Icon
import org.polyfrost.design.ui.components.Switch
import org.polyfrost.design.ui.components.Text
import org.polyfrost.design.ui.components.control
import org.polyfrost.design.ui.theme.PolyTheme
import org.polyfrost.oneclient.api.BundleService.BundleView
import org.polyfrost.oneclient.api.BundleService.FileView

internal fun BundleView.title(): String = category().takeUnless { it.isNullOrBlank() } ?: name()

internal fun BundleView.defaultMods(): List<FileView> = files().filter { !it.hidden() && !it.optional() }

private fun BundleView.isSkyBlock() = name().contains("skyblock", ignoreCase = true)

private fun BundleView.icon(): String = when {
    isSkyBlock() -> "hypixel"
    title().contains("performance", true) -> "lightning-01"
    title().contains("hud", true) -> "hud"
    title().contains("qol", true) -> "qol"
    title().contains("utility", true) -> "settings"
    else -> "group"
}

@Composable
internal fun ColumnScope.BundleList(bundles: List<BundleView>, picked: (BundleView) -> Boolean, onToggle: (BundleView) -> Unit, onOpen: (BundleView) -> Unit) {
    Secondary(tr("oneclient.ui.bundle.hint"), Modifier.padding(horizontal = PageGutter), style = PolyTheme.typography.body)
    PageList {
        items(bundles, { it.name() }) { bundle ->
            val theme = PolyTheme.current
            val mods = bundle.defaultMods().size
            ListRow(Modifier.control(bundle.title(), { onOpen(bundle) }, shape = theme.shapes.medium)) {
                Icon(bundle.icon(), null, Modifier.padding(6.dp).size(24.dp), theme.textColor)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Line(bundle.title())
                    Secondary(tr(if (mods == 1) "oneclient.ui.bundle.packages.one" else "oneclient.ui.bundle.packages.other", mods), maxLines = 1)
                }
                Switch(picked(bundle), { onToggle(bundle) }, label = bundle.title(), stateLabel = false)
                Icon("right-arrow", null, Modifier.size(16.dp), theme.textColorSecondary)
            }
        }
        if (bundles.any { it.isSkyBlock() && picked(it) }) item("warning") { FpsWarning() }
    }
}

@Composable
internal fun ColumnScope.BundleMods(bundle: BundleView, on: (FileView) -> Boolean, enabled: Boolean = true, onToggle: (FileView) -> Unit) {
    PageList {
        items(bundle.defaultMods(), { it.key() }) { file -> ModRow(file, on(file), { onToggle(file) }, enabled) }
    }
}

@Composable
private fun FpsWarning() {
    val theme = PolyTheme.current
    Row(
        Modifier.fillMaxWidth().background(theme.warning.copy(alpha = 0.1f), theme.shapes.medium).border(1.dp, theme.warning.copy(alpha = 0.5f), theme.shapes.medium).padding(12.dp, 8.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon("warning", null, Modifier.size(16.dp), theme.warning)
        Text(tr("oneclient.ui.fps_warning"), color = theme.warning, style = theme.typography.label)
    }
}
