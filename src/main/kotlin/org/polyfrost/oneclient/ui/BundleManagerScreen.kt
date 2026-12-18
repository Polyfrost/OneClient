@file:OptIn(ExperimentalOneConfigUiApi::class, ExperimentalDesignUiApi::class)

package org.polyfrost.oneclient.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.Screen
import org.polyfrost.design.ui.ExperimentalDesignUiApi
import org.polyfrost.design.ui.components.Checkbox
import org.polyfrost.design.ui.components.ControlSize
import org.polyfrost.design.ui.components.ControlStyle
import org.polyfrost.design.ui.components.DialogTitle
import org.polyfrost.design.ui.components.EmptyState
import org.polyfrost.design.ui.components.ProgressBar
import org.polyfrost.design.ui.components.SegmentedChips
import org.polyfrost.design.ui.components.Select
import org.polyfrost.design.ui.components.StatusTone
import org.polyfrost.design.ui.components.Switch
import org.polyfrost.design.ui.components.Text
import org.polyfrost.design.ui.components.TextButton
import org.polyfrost.design.ui.components.ToastHost
import org.polyfrost.design.ui.components.Toasts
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
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

private enum class ManagerTab { BUNDLES, YOUR_MODS }

private val TIME_FORMAT = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withZone(ZoneId.systemDefault())

private class TurnOff(val name: String, val leaving: Leaving, val apply: (List<String>) -> Unit)

internal class BundleManagerScreen(parent: Screen?) : OneConfigComposeScreen(previous = parent, renderMode = RenderMode.Continuous) {
    @Composable
    override fun Content() {
        val service = BundleState.service()
        val snapshot = BundleState.snapshot.value
        var asking by remember { mutableStateOf<TurnOff?>(null) }
        Dialog(onDismiss = ::dismiss, width = 720.dp) {
            DialogTitle(tr("oneclient.ui.manager.title"))
            if (service == null || snapshot == null) {
                EmptyState(tr("oneclient.ui.unavailable.title"), text = tr("oneclient.ui.unavailable.text"))
            } else {
                Manager(service, snapshot) { asking = it }
            }
            Buttons { TextButton(tr("oneclient.ui.done"), ::dismiss, style = ControlStyle.Primary) }
        }
        asking?.let { DependentsDialog(it) { asking = null } }
        ToastHost()
    }
}

@Composable
private fun DependentsDialog(off: TurnOff, close: () -> Unit) {
    val dependents = off.leaving.dependents()
    Dialog(onDismiss = close) {
        DialogTitle(tr("oneclient.ui.disable.title", off.name))
        Secondary(tr(if (dependents.size == 1) "oneclient.ui.disable.description.one" else "oneclient.ui.disable.description.other", dependents.size, off.name))
        ScrollBody {
            dependents.forEach { Panel { Heading(it.name()) } }
        }
        Buttons {
            TextButton(tr("oneclient.ui.cancel"), close)
            TextButton(tr("oneclient.ui.disable.anyway"), {
                off.apply(emptyList())
                close()
            })
            TextButton(tr("oneclient.ui.disable.all", off.leaving.mods() + dependents.size), {
                off.apply(dependents.map { it.path() })
                close()
            }, style = ControlStyle.Primary)
        }
    }
}

private fun turnOff(service: BundleService, bundle: String, key: String?, choice: Choice, name: String, ask: (TurnOff) -> Unit, apply: (List<String>) -> Unit) {
    service.leaving(bundle, key, choice).whenComplete { leaving, error ->
        Minecraft.getInstance().execute {
            when {
                error != null -> Toasts.show(tr("oneclient.ui.disable.failed", error.cause?.message ?: error.message ?: ""), StatusTone.Danger)
                leaving.dependents().isEmpty() -> apply(emptyList())
                else -> ask(TurnOff(name, leaving, apply))
            }
        }
    }
}

@Composable
private fun ColumnScope.Manager(service: BundleService, snapshot: Snapshot, ask: (TurnOff) -> Unit) {
    var checking by remember { mutableStateOf(false) }
    val busy = snapshot.busy() || checking
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Secondary(
            if (snapshot.lastCheck() > 0) tr("oneclient.ui.manager.last_check", TIME_FORMAT.format(Instant.ofEpochMilli(snapshot.lastCheck())))
            else tr("oneclient.ui.manager.never_checked"),
            Modifier.weight(1f),
        )
        TextButton(tr("oneclient.ui.manager.check_now"), {
            checking = true
            service.checkNow().whenComplete { _, error ->
                Minecraft.getInstance().execute {
                    checking = false
                    BundleState.refresh()
                    if (error != null) Toasts.show(tr("oneclient.ui.manager.check_failed", error.cause?.message ?: error.message ?: ""), StatusTone.Danger)
                }
            }
        }, enabled = !busy, size = ControlSize.Compact)
    }
    if (busy) ProgressBar(null, Modifier.fillMaxWidth())
    if (snapshot.restartNeeded()) {
        Panel {
            Text(tr("oneclient.ui.manager.restart"), color = PolyTheme.current.warning)
        }
    }
    var tab by remember { mutableStateOf(ManagerTab.BUNDLES) }
    SegmentedChips(ManagerTab.entries, tab, { tab = it }, label = {
        when (it) {
            ManagerTab.BUNDLES -> tr("oneclient.ui.manager.tab.bundles")
            ManagerTab.YOUR_MODS -> tr("oneclient.ui.manager.tab.your_mods", snapshot.userUpdates().size)
        }
    })
    when (tab) {
        ManagerTab.BUNDLES -> BundlesTab(service, snapshot, ask)
        ManagerTab.YOUR_MODS -> UserModsTab(service, snapshot)
    }
}

@Composable
private fun ColumnScope.BundlesTab(service: BundleService, snapshot: Snapshot, ask: (TurnOff) -> Unit) {
    val bundles = snapshot.bundles().filter { !it.hidden() }.sortedWith(compareBy({ it.category().orEmpty() }, { it.name() }))
    if (bundles.isEmpty()) {
        EmptyState(tr("oneclient.ui.manager.no_bundles"))
        return
    }
    ScrollBody {
        bundles.forEach { BundleCard(service, it, ask) }
    }
}

@Composable
private fun BundleCard(service: BundleService, bundle: BundleView, ask: (TurnOff) -> Unit) {
    var expanded by remember(bundle.name()) { mutableStateOf(false) }
    val files = bundle.files().filter { !it.hidden() }
    Panel {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Heading(bundle.name())
                Secondary(
                    listOfNotNull(
                        bundle.category()?.takeIf { it.isNotBlank() },
                        tr("oneclient.ui.bundle.files", files.size),
                        tr(if (bundle.enabled()) "oneclient.ui.bundle.taken" else "oneclient.ui.bundle.turned_down"),
                    ).joinToString(" · "),
                )
            }
            if (files.isNotEmpty()) {
                TextButton(tr(if (expanded) "oneclient.ui.bundle.hide_files" else "oneclient.ui.bundle.show_files"), { expanded = !expanded }, size = ControlSize.Compact)
            }
            Switch(bundle.enabled(), { on ->
                if (on) service.setBundleEnabled(bundle.name(), true)
                else turnOff(service, bundle.name(), null, Choice.DISABLED, bundle.name(), ask) { service.setBundleEnabled(bundle.name(), false, it) }
            }, stateLabel = false)
        }
        if (expanded) files.forEach { FileControls(service, it, bundle.enabled(), ask) }
    }
}

@Composable
private fun FileControls(service: BundleService, file: FileView, bundleEnabled: Boolean, ask: (TurnOff) -> Unit) {
    FileRow(file) {
        val turnOn = { service.setFileChoice(file.bundle(), file.key(), Choice.ENABLED) }
        val leave = { choice: Choice ->
            turnOff(service, file.bundle(), file.key(), choice, file.displayName(), ask) { service.setFileChoice(file.bundle(), file.key(), choice, it) }
        }
        if (file.choice() == Choice.REMOVED) {
            Secondary(tr("oneclient.ui.file.removed"))
            TextButton(tr("oneclient.ui.file.restore"), turnOn, enabled = bundleEnabled, size = ControlSize.Compact)
        } else {
            if (!file.installed() && file.choice() == Choice.ENABLED) Secondary(tr("oneclient.ui.file.pending"))
            Switch(file.choice() == Choice.ENABLED, { if (it) turnOn() else leave(Choice.DISABLED) }, enabled = bundleEnabled, stateLabel = false)
            TextButton(tr("oneclient.ui.file.delete"), { leave(Choice.REMOVED) }, enabled = bundleEnabled, style = ControlStyle.Danger, size = ControlSize.Compact)
        }
    }
}

@Composable
private fun ColumnScope.UserModsTab(service: BundleService, snapshot: Snapshot) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(tr("oneclient.ui.update_mode.title"), Modifier.weight(1f))
        Select(snapshot.updateMode(), UpdateMode.entries, service::setUpdateMode, Modifier.width(240.dp), label = { it.label() })
    }
    val updates = snapshot.userUpdates()
    if (updates.isEmpty()) {
        EmptyState(tr("oneclient.ui.updates.none"))
        return
    }
    val selected = remember { mutableStateListOf<String>() }
    val hashes = updates.map { it.hash() }.toSet()
    val chosen = selected.filter { it in hashes }
    ScrollBody {
        updates.forEach { update ->
            Panel {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(update.hash() in selected, { if (it) selected += update.hash() else selected -= update.hash() })
                    UpdateSummary(update, Modifier.weight(1f))
                }
            }
        }
    }
    Buttons {
        TextButton(tr("oneclient.ui.updates.decline"), { service.declineUserUpdates(chosen); selected.clear() }, enabled = chosen.isNotEmpty())
        TextButton(tr("oneclient.ui.updates.update_selected"), { service.applyUserUpdates(chosen); selected.clear() }, enabled = chosen.isNotEmpty())
        TextButton(tr("oneclient.ui.updates.update_all"), { service.applyUserUpdates(updates.map { it.hash() }) }, style = ControlStyle.Primary)
    }
}
