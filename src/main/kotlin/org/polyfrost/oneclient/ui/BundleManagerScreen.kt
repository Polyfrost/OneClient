@file:OptIn(ExperimentalOneConfigUiApi::class, ExperimentalDesignUiApi::class)

package org.polyfrost.oneclient.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import net.minecraft.client.gui.screens.Screen
import org.polyfrost.design.ui.ExperimentalDesignUiApi
import org.polyfrost.design.ui.components.Badge
import org.polyfrost.design.ui.components.BadgeTone
import org.polyfrost.design.ui.components.Checkbox
import org.polyfrost.design.ui.components.ControlSize
import org.polyfrost.design.ui.components.ControlStyle
import org.polyfrost.design.ui.components.EmptyState
import org.polyfrost.design.ui.components.Icon
import org.polyfrost.design.ui.components.IconButton
import org.polyfrost.design.ui.components.MenuAction
import org.polyfrost.design.ui.components.MoreButton
import org.polyfrost.design.ui.components.SearchField
import org.polyfrost.design.ui.components.SectionHeader
import org.polyfrost.design.ui.components.Select
import org.polyfrost.design.ui.components.StatusTone
import org.polyfrost.design.ui.components.TabItem
import org.polyfrost.design.ui.components.TabRow
import org.polyfrost.design.ui.components.TextButton
import org.polyfrost.design.ui.components.Toasts
import org.polyfrost.design.ui.components.TooltipPlacement
import org.polyfrost.design.ui.theme.PolyTheme
import org.polyfrost.oneclient.api.BundleService
import org.polyfrost.oneclient.api.BundleService.BundleView
import org.polyfrost.oneclient.api.BundleService.Choice
import org.polyfrost.oneclient.api.BundleService.FileView
import org.polyfrost.oneclient.api.BundleService.Leaving
import org.polyfrost.oneclient.api.BundleService.Snapshot
import org.polyfrost.oneclient.api.BundleService.UpdateMode
import org.polyfrost.oneconfig.api.ui.v1.ExperimentalOneConfigUiApi
import org.polyfrost.oneconfig.api.ui.v1.platform.OneConfigComposeScreen

private enum class ManagerTab { BUNDLES, MODS, YOUR_MODS }

private val TIME_FORMAT = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withZone(ZoneId.systemDefault())

internal class TurnOff(val name: String, val leaving: Leaving, val apply: (List<String>) -> Unit)

internal class BundleManagerScreen(parent: Screen?) : OneConfigComposeScreen(previous = parent, renderMode = RenderMode.Continuous) {
    @Composable
    override fun Content() {
        val service = BundleState.service()
        val snapshot = BundleState.snapshot.value
        if (service == null || snapshot == null) {
            Window(::dismiss, { Title(tr("oneclient.ui.manager.title")) }) {
                Centered { EmptyState(tr("oneclient.ui.unavailable.title"), icon = "cloud", text = tr("oneclient.ui.unavailable.text")) }
            }
            return
        }
        var tab by remember { mutableStateOf(ManagerTab.BUNDLES) }
        var opened by remember { mutableStateOf<String?>(null) }
        var query by remember { mutableStateOf("") }
        var asking by remember { mutableStateOf<TurnOff?>(null) }
        val ask = { off: TurnOff -> asking = off }
        val bundles = snapshot.bundles().filter { !it.hidden() }.sortedWith(compareBy({ it.category().orEmpty() }, { it.name() }))
        val entries = modEntries(bundles)
        val bundle = bundles.firstOrNull { tab == ManagerTab.BUNDLES && it.name() == opened }

        Window(
            ::dismiss,
            {
                if (bundle != null) {
                    Title(bundle.title()) { opened = null }
                } else {
                    Logo()
                    TabRow(
                        ManagerTab.entries.map {
                            val updates = if (it == ManagerTab.YOUR_MODS) snapshot.userUpdates().size else 0
                            val label = tr("oneclient.ui.manager.tab.${it.name.lowercase()}")
                            TabItem(it, if (updates > 0) "$label ($updates)" else label)
                        },
                        tab,
                        { tab = it },
                        Modifier.padding(start = 12.dp),
                        fill = false,
                    )
                    Spacer(Modifier.weight(1f))
                }
            },
            { CheckFooter(service, snapshot) },
        ) {
            when {
                tab == ManagerTab.YOUR_MODS -> UserMods(service, snapshot, this@BundleManagerScreen)
                bundles.isEmpty() -> Centered { EmptyState(tr("oneclient.ui.manager.no_bundles"), icon = "group") }
                tab == ManagerTab.MODS -> Mods(service, entries, query, { query = it }, ask)
                bundle != null -> {
                    val byKey = entries.associateBy { it.file.key() }
                    BundleMods(bundle, { byKey[it.key()]?.on == true }, bundle.enabled()) { file -> byKey[file.key()]?.let { toggle(service, it, ask) } }
                }
                else -> BundleList(bundles, { it.enabled() }, { picked ->
                    if (picked.enabled()) turnOff(service, picked.name(), null, Choice.DISABLED, picked.title(), ask) { service.setBundleEnabled(picked.name(), false, it) }
                    else service.setBundleEnabled(picked.name(), true)
                }) { opened = it.name() }
            }
        }
        asking?.let { DependentsDialog(it) { asking = null } }
    }
}

@Composable
internal fun ColumnScope.Centered(content: @Composable () -> Unit) {
    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { content() }
}

@Composable
private fun RowScope.CheckFooter(service: BundleService, snapshot: Snapshot) {
    var checking by remember { mutableStateOf(false) }
    val busy = snapshot.busy() || checking
    val status = when {
        busy -> tr("oneclient.ui.manager.checking")
        snapshot.lastCheck() > 0 -> tr("oneclient.ui.manager.last_check", TIME_FORMAT.format(Instant.ofEpochMilli(snapshot.lastCheck())))
        else -> tr("oneclient.ui.manager.never_checked")
    }
    IconButton("refresh", tr("oneclient.ui.manager.check_now"), {
        checking = true
        service.checkNow().whenComplete { _, error ->
            onMainThread {
                checking = false
                BundleState.refresh()
                if (error != null) Toasts.show(tr("oneclient.ui.manager.check_failed", error.cause?.message ?: error.message ?: ""), StatusTone.Danger)
            }
        }
    }, enabled = !busy, tooltipPlacement = TooltipPlacement.AboveCenter)
    Secondary(status, Modifier.weight(1f), 1)
    if (snapshot.restartNeeded()) {
        Icon("info", null, Modifier.size(16.dp), PolyTheme.accent)
        Secondary(tr("oneclient.ui.manager.restart"), maxLines = 1)
    }
}

@Composable
internal fun DependentsDialog(off: TurnOff, close: () -> Unit) {
    val dependents = off.leaving.dependents()
    Dialog(close, tr("oneclient.ui.disable.title", off.name), 520.dp, {
        TextButton(tr("oneclient.ui.cancel"), close)
        TextButton(tr("oneclient.ui.disable.anyway"), {
            close()
            off.apply(emptyList())
        })
        TextButton(tr("oneclient.ui.disable.all", off.leaving.mods() + dependents.size), {
            close()
            off.apply(dependents.map { it.path() })
        }, style = ControlStyle.DangerFilled)
    }) {
        Secondary(tr(if (dependents.size == 1) "oneclient.ui.disable.description.one" else "oneclient.ui.disable.description.other", dependents.size, off.name))
        ScrollList(260.dp) { dependents.forEach { ListRow { Line(it.name()) } } }
    }
}

internal fun turnOff(service: BundleService, bundle: String?, key: String?, choice: Choice, name: String, ask: (TurnOff) -> Unit, apply: (List<String>) -> Unit) {
    service.leaving(bundle, key, choice).whenComplete { leaving, error ->
        onMainThread {
            when {
                error != null -> Toasts.show(tr("oneclient.ui.disable.failed", error.cause?.message ?: error.message ?: ""), StatusTone.Danger)
                leaving.dependents().isEmpty() -> apply(emptyList())
                else -> ask(TurnOff(name, leaving, apply))
            }
        }
    }
}

private fun turnOffEverywhere(service: BundleService, copies: List<FileView>, ask: (TurnOff) -> Unit) {
    val file = copies.firstOrNull() ?: return
    val bundle = if (copies.size == 1) file.bundle() else null
    turnOff(service, bundle, file.key(), Choice.DISABLED, file.displayName(), ask) { alsoDisable ->
        copies.forEachIndexed { i, copy -> service.setFileChoice(copy.bundle(), copy.key(), Choice.DISABLED, if (i == 0) alsoDisable else emptyList()) }
    }
}

private class ModEntry(val copies: List<FileView>, val categories: Set<String>, val taken: Boolean) {
    val file = copies.first()
    val removed = file.choice() == Choice.REMOVED
    val on = taken && copies.any { it.choice() == Choice.ENABLED }
}

private fun modEntries(bundles: List<BundleView>): List<ModEntry> =
    bundles.flatMap { bundle -> bundle.files().filter { !it.hidden() }.map { bundle to it } }
        .groupBy { (_, file) -> file.key() }.values
        .map { all ->
            val live = all.filter { (bundle, file) -> bundle.enabled() || file.installed() && file.choice() == Choice.ENABLED }
            val files = live.ifEmpty { all }.map { (_, file) -> file }
            ModEntry(files, all.mapNotNull { (bundle, _) -> bundle.category()?.takeIf(String::isNotBlank) }.toSet(), live.isNotEmpty())
        }.sortedBy { it.file.displayName().lowercase() }

private fun toggle(service: BundleService, entry: ModEntry, ask: (TurnOff) -> Unit) {
    if (entry.on) turnOffEverywhere(service, entry.copies, ask)
    else service.setFileChoice(entry.file.bundle(), entry.file.key(), Choice.ENABLED)
}

@Composable
private fun ColumnScope.Mods(service: BundleService, entries: List<ModEntry>, query: String, search: (String) -> Unit, ask: (TurnOff) -> Unit) {
    var filter by remember { mutableStateOf(ALL) }
    var advancedOpen by remember { mutableStateOf(false) }
    val categories = entries.flatMap { it.categories }.distinct().sorted()
    val tabs = (listOf(ALL) + categories + DELETED).associateWith { id ->
        entries.filter { entry ->
            when (id) {
                DELETED -> entry.removed
                ALL -> entry.taken && !entry.removed
                else -> id in entry.categories && !entry.removed
            }
        }
    }.filter { (id, mods) -> id != DELETED || mods.isNotEmpty() }
    val current = filter.takeIf { it in tabs } ?: ALL
    val shown = tabs.getValue(current).filter { entry ->
        entry.file.displayName().contains(query, true) || entry.file.authors().orEmpty().any { it.contains(query, true) }
    }
    val (advanced, normal) = shown.partition { it.file.advanced() }
    val expanded = advancedOpen || query.isNotBlank()

    Row(Modifier.fillMaxWidth().padding(horizontal = PageGutter), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        SearchField(query, search, Modifier.weight(1f), tr("oneclient.ui.mods.search"), size = ControlSize.Regular)
        Select(
            current,
            tabs.keys.toList(),
            { filter = it },
            Modifier.width(190.dp),
            {
                val label = when (it) {
                    ALL -> tr("oneclient.ui.mods.all")
                    DELETED -> tr("oneclient.ui.file.removed")
                    else -> it
                }
                "$label (${tabs[it]?.size ?: 0})"
            },
            contentDescription = tr("oneclient.ui.mods.filter"),
        )
    }
    if (shown.isEmpty()) {
        Centered {
            if (query.isBlank()) EmptyState(tr("oneclient.ui.mods.empty"), icon = "grid")
            else EmptyState(tr("oneclient.ui.mods.no_match"), icon = "search", text = tr("oneclient.ui.mods.no_match.hint"))
        }
        return
    }
    PageList(current to query) {
        items(normal, { it.file.key() }) { ManagedMod(service, it, ask) }
        if (advanced.isNotEmpty()) item(ADVANCED) {
            SectionHeader(tr("oneclient.ui.file.advanced"), count = advanced.size, expanded = expanded, onToggle = { advancedOpen = !advancedOpen })
        }
        if (expanded) items(advanced, { it.file.key() }) { ManagedMod(service, it, ask) }
    }
}

private const val ALL = "oneclient:all"
private const val DELETED = "oneclient:deleted"
private const val ADVANCED = "oneclient:advanced"

@Composable
private fun ManagedMod(service: BundleService, entry: ModEntry, ask: (TurnOff) -> Unit) {
    val file = entry.file
    val restore = { service.setFileChoice(file.bundle(), file.key(), Choice.ENABLED) }
    val badge = when {
        entry.on && !file.installed() -> tr("oneclient.ui.file.pending") to BadgeTone.Warning
        file.optional() -> tr("oneclient.ui.file.optional") to BadgeTone.Neutral
        else -> null
    }
    ModRow(file, entry.on, { if (entry.removed) restore() else toggle(service, entry, ask) }, entry.taken || entry.removed, badge?.let { { Badge(it.first, tone = it.second) } }) {
        if (!entry.taken && !entry.removed) return@ModRow
        val action = if (entry.removed) MenuAction(tr("oneclient.ui.file.restore"), { restore() }, "undo")
        else MenuAction(tr("oneclient.ui.file.delete"), {
            turnOff(service, file.bundle(), file.key(), Choice.REMOVED, file.displayName(), ask) { service.setFileChoice(file.bundle(), file.key(), Choice.REMOVED, it) }
        }, "trash", danger = true)
        MoreButton(listOf(action), contentDescription = tr("oneclient.ui.file.options"))
    }
}

@Composable
private fun ColumnScope.UserMods(service: BundleService, snapshot: Snapshot, screen: Screen) {
    val updates = snapshot.userUpdates()
    val selected = remember { mutableStateListOf<String>() }
    val chosen = updates.map { it.hash() }.filter { it in selected }
    Row(Modifier.fillMaxWidth().padding(horizontal = PageGutter), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        Secondary(tr("oneclient.ui.update_mode.title"), maxLines = 1, style = PolyTheme.typography.body)
        Select(snapshot.updateMode(), UpdateMode.entries, service::setUpdateMode, Modifier.width(230.dp), { it.label() }, contentDescription = tr("oneclient.ui.update_mode.title"))
        Spacer(Modifier.weight(1f))
        if (updates.isEmpty()) return@Row
        if (chosen.isNotEmpty()) {
            TextButton(tr("oneclient.ui.updates.decline"), { service.declineUserUpdates(chosen); selected.clear() })
            TextButton(tr("oneclient.ui.updates.update_selected"), { service.applyUserUpdates(chosen); selected.clear() })
        }
        TextButton(tr("oneclient.ui.updates.update_all"), { service.applyUserUpdates(updates.map { it.hash() }) }, style = ControlStyle.Primary)
    }
    if (updates.isEmpty()) {
        Centered { EmptyState(tr("oneclient.ui.updates.none"), icon = "check-circle") }
        return
    }
    PageList {
        items(updates, { it.hash() }) { update ->
            ListRow {
                Checkbox(update.hash() in selected, { if (it) selected += update.hash() else selected -= update.hash() }, label = update.displayName())
                UpdateSummary(update, Modifier.weight(1f))
                Changelog(update, screen)
            }
        }
    }
}
