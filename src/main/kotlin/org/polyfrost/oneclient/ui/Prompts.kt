@file:OptIn(ExperimentalOneConfigUiApi::class, ExperimentalDesignUiApi::class)

package org.polyfrost.oneclient.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.net.URI
//? if fabric {
import net.minecraft.client.gui.screens.ConfirmLinkScreen
//?} else {
/*import org.polyfrost.oneconfig.api.platform.v1.DesktopHelper
import org.polyfrost.oneconfig.utils.v1.Multithreading
*///?}
import net.minecraft.client.gui.screens.Screen
import org.polyfrost.design.ui.ExperimentalDesignUiApi
import org.polyfrost.design.ui.components.Checkbox
import org.polyfrost.design.ui.components.ControlStyle
import org.polyfrost.design.ui.components.EmptyState
import org.polyfrost.design.ui.components.IconButton
import org.polyfrost.design.ui.components.Select
import org.polyfrost.design.ui.components.Switch
import org.polyfrost.design.ui.components.TextButton
import org.polyfrost.design.ui.theme.PolyTheme
import org.polyfrost.oneclient.api.BundleService.BundleView
import org.polyfrost.oneclient.api.BundleService.Choice
import org.polyfrost.oneclient.api.BundleService.FileRef
import org.polyfrost.oneclient.api.BundleService.FileView
import org.polyfrost.oneclient.api.BundleService.Snapshot
import org.polyfrost.oneclient.api.BundleService.UpdateMode
import org.polyfrost.oneclient.api.BundleService.UserUpdate
import org.polyfrost.oneconfig.api.ui.v1.ExperimentalOneConfigUiApi
import org.polyfrost.oneconfig.api.ui.v1.platform.OneConfigComposeScreen

internal fun FileView.ref() = FileRef(bundle(), key())

internal class BundleOfferScreen(parent: Screen?) : OneConfigComposeScreen(previous = parent, renderMode = RenderMode.Continuous) {
    @Composable
    override fun Content() {
        val snapshot = BundleState.snapshot.value ?: return CloseNow()
        val offered = remember { snapshot.bundles().filter { it.name() in snapshot.bundleOffers() } }
        val take = remember { mutableStateMapOf<String, Boolean>().apply { offered.forEach { put(it.name(), it.enabled()) } } }
        Dialog(::dismiss, tr("oneclient.ui.bundle_offer.title"), 460.dp, {
            TextButton(tr("oneclient.ui.later"), ::dismiss)
            TextButton(tr("oneclient.ui.confirm"), {
                BundleState.service()?.let { service -> offered.forEach { service.answerBundleOffer(it.name(), take[it.name()] == true) } }
                dismiss()
            }, style = ControlStyle.Primary)
        }) {
            Secondary(tr("oneclient.ui.bundle_offer.description"))
            ScrollList(306.dp) {
                offered.forEach { bundle ->
                    ListRow {
                        Line(bundle.title(), Modifier.weight(1f))
                        Switch(take[bundle.name()] == true, { take[bundle.name()] = it }, label = bundle.title())
                    }
                }
            }
        }
    }
}

internal class OptionalOffersScreen(parent: Screen?) : OneConfigComposeScreen(previous = parent, renderMode = RenderMode.Continuous) {
    @Composable
    override fun Content() {
        val snapshot = BundleState.snapshot.value ?: return CloseNow()
        val offered = remember { snapshot.optionalOffers().filter { !it.hidden() } }
        val take = remember { mutableStateMapOf<FileRef, Boolean>() }
        val shown = remember { offered.distinctBy { it.key() } }
        val count = take.values.count { it }
        Dialog(::dismiss, tr("oneclient.ui.optional.title"), 720.dp, {
            TextButton(tr("oneclient.ui.later"), ::dismiss)
            TextButton(if (count > 0) tr("oneclient.ui.optional.install", count) else tr("oneclient.ui.continue"), {
                BundleState.service()?.answerOptionalOffers(offered.map { it.ref() }, shown.map { it.ref() }.filter { take[it] == true })
                dismiss()
            }, style = ControlStyle.Primary)
        }) {
            val description = tr(if (shown.size == 1) "oneclient.ui.optional.description.one" else "oneclient.ui.optional.description.other", shown.size)
            Secondary(description + " " + tr("oneclient.ui.optional.skip_note"))
            ScrollList(330.dp) { ModCards(shown, take) }
        }
    }
}

private enum class UpdateChoice { UPDATE, SKIP, SKIP_VERSION }

internal class UserUpdatesScreen(parent: Screen?) : OneConfigComposeScreen(previous = parent, renderMode = RenderMode.Continuous) {
    @Composable
    override fun Content() {
        val snapshot = BundleState.snapshot.value ?: return CloseNow()
        val updates = remember { snapshot.userUpdates() }
        val choices = remember { mutableStateMapOf<String, UpdateChoice>() }
        var dontShowAgain by remember { mutableStateOf(false) }
        Dialog(::dismiss, tr("oneclient.ui.updates_prompt.title"), 560.dp, {
            val label = tr("oneclient.ui.updates_prompt.dont_show_again")
            Checkbox(dontShowAgain, { dontShowAgain = it }, label = label)
            Secondary(label, Modifier.weight(1f), 1)
            TextButton(tr("oneclient.ui.cancel"), ::dismiss)
            TextButton(tr("oneclient.ui.updates_prompt.proceed"), {
                BundleState.service()?.let { service ->
                    fun picked(choice: UpdateChoice) = updates.filter { (choices[it.hash()] ?: UpdateChoice.UPDATE) == choice }.map { it.hash() }
                    picked(UpdateChoice.UPDATE).takeIf { it.isNotEmpty() }?.let(service::applyUserUpdates)
                    picked(UpdateChoice.SKIP_VERSION).takeIf { it.isNotEmpty() }?.let(service::declineUserUpdates)
                    if (dontShowAgain) service.setUpdateMode(UpdateMode.SKIP)
                }
                dismiss()
            }, style = ControlStyle.Primary)
        }) {
            Secondary(tr(if (updates.size == 1) "oneclient.ui.updates_prompt.description.one" else "oneclient.ui.updates_prompt.description.other", updates.size))
            ScrollList(306.dp) {
                updates.forEach { update ->
                    ListRow {
                        UpdateSummary(update, Modifier.weight(1f))
                        Changelog(update, this@UserUpdatesScreen)
                        Select(
                            choices[update.hash()] ?: UpdateChoice.UPDATE,
                            UpdateChoice.entries,
                            { choices[update.hash()] = it },
                            Modifier.width(170.dp),
                            { tr("oneclient.ui.updates_prompt.choice.${it.name.lowercase()}") },
                            contentDescription = update.displayName(),
                        )
                    }
                }
            }
        }
    }
}

internal fun UserUpdate.displayName(): String = name().takeUnless { it.isNullOrBlank() } ?: path().substringAfterLast('/')

@Composable
internal fun UpdateSummary(update: UserUpdate, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Line(update.displayName())
        val change = if (update.fromVersion().isNullOrBlank()) tr("oneclient.ui.updates.new_version", update.toVersion())
        else tr("oneclient.ui.updates.version_change", update.fromVersion(), update.toVersion())
        Secondary(change, maxLines = 1)
    }
}

private fun openLink(screen: Screen, url: URI) {
    //? if fabric {
    ConfirmLinkScreen.confirmLinkNow(screen, url)
    //?} else {
    /*Multithreading.submit { DesktopHelper.browse(url) }
    *///?}
}

@Composable
internal fun Changelog(update: UserUpdate, screen: Screen) {
    if (update.provider() != "modrinth") return
    val url = URI.create("https://modrinth.com/project/${update.projectId()}/version/${update.toVersionId()}")
    IconButton("external-link", tr("oneclient.ui.updates.view_changelog"), { openLink(screen, url) })
}

internal class OnboardingScreen(parent: Screen?) : OneConfigComposeScreen(previous = parent, renderMode = RenderMode.Continuous) {
    companion object {
        fun visibleBundles(snapshot: Snapshot) = snapshot.bundles().filter { !it.hidden() }

        fun hasChoices(snapshot: Snapshot) = visibleBundles(snapshot).isNotEmpty()
    }

    @Composable
    override fun Content() {
        val snapshot = BundleState.snapshot.value ?: return CloseNow()
        val bundles = remember { visibleBundles(snapshot).sortedWith(compareBy({ it.category().orEmpty() }, { it.name() })) }
        val picked = remember { mutableStateMapOf<String, Boolean>().apply { bundles.forEach { put(it.name(), it.enabled()) } } }
        val ticked = remember { mutableStateMapOf<FileRef, Boolean>() }
        val edits = remember { mutableStateMapOf<String, Edit>() }
        var extrasStep by remember { mutableStateOf(false) }
        var editing by remember { mutableStateOf<BundleView?>(null) }
        var asking by remember { mutableStateOf<TurnOff?>(null) }
        val offerRefs = remember { snapshot.optionalOffers().map { it.ref() }.toSet() }
        val taken = bundles.filter { picked[it.name()] == true }
        val extras = taken.flatMap { bundle ->
            bundle.files().filter { it.optional() && !it.hidden() && (!bundle.enabled() || it.ref() in offerRefs) }
        }
        val isOn = { file: FileView -> edits[file.key()]?.on ?: (file.choice() == Choice.ENABLED) }
        val edited = editing
        val back = when {
            extrasStep -> ({ extrasStep = false })
            edited != null -> ({ editing = null })
            else -> null
        }

        Window(
            ::dismiss,
            {
                val title = when {
                    extrasStep -> tr("oneclient.ui.onboarding.mods.title")
                    edited != null -> edited.title()
                    else -> tr("oneclient.ui.onboarding.bundles.title")
                }
                Title(title, back)
            },
            {
                Secondary(tr("oneclient.ui.onboarding.step", if (extrasStep) 2 else 1, 2), Modifier.weight(1f), 1)
                TextButton(tr("oneclient.ui.later"), ::dismiss)
                if (extrasStep) {
                    TextButton(tr("oneclient.ui.finish"), {
                        finish(snapshot, bundles, picked, extras, ticked, edits)
                        dismiss()
                    }, style = ControlStyle.Primary)
                } else {
                    TextButton(tr("oneclient.ui.next"), {
                        editing = null
                        extrasStep = true
                    }, style = ControlStyle.Primary)
                }
            },
        ) {
            when {
                extrasStep -> Extras(extras.distinctBy { it.key() }, ticked)
                edited != null -> BundleMods(edited, isOn, picked[edited.name()] == true) { file -> toggle(file, isOn(file), edits) { asking = it } }
                else -> BundleList(bundles, { picked[it.name()] == true }, { picked[it.name()] = picked[it.name()] != true }) { editing = it }
            }
        }
        asking?.let { DependentsDialog(it) { asking = null } }
    }

    private class Edit(val on: Boolean, val alsoDisable: List<String>)

    private fun toggle(file: FileView, on: Boolean, edits: MutableMap<String, Edit>, ask: (TurnOff) -> Unit) {
        val service = BundleState.service()
        if (!on || !file.installed() || service == null) {
            edits[file.key()] = Edit(!on, emptyList())
            return
        }
        turnOff(service, file.bundle(), file.key(), Choice.DISABLED, file.displayName(), ask) { edits[file.key()] = Edit(false, it) }
    }

    private fun finish(
        snapshot: Snapshot,
        bundles: List<BundleView>,
        picked: Map<String, Boolean>,
        extras: List<FileView>,
        ticked: Map<FileRef, Boolean>,
        edits: Map<String, Edit>,
    ) {
        val service = BundleState.service() ?: return
        for (bundle in bundles) {
            val take = picked[bundle.name()] == true
            if (bundle.name() in snapshot.bundleOffers()) service.answerBundleOffer(bundle.name(), take)
            if (bundle.enabled() != take) service.setBundleEnabled(bundle.name(), take)
            if (!take) continue
            for (file in bundle.defaultMods()) {
                val edit = edits[file.key()] ?: continue
                if (edit.on == (file.choice() == Choice.ENABLED)) continue
                service.setFileChoice(file.bundle(), file.key(), if (edit.on) Choice.ENABLED else Choice.DISABLED, edit.alsoDisable)
            }
        }
        if (extras.isNotEmpty()) service.answerOptionalOffers(extras.map { it.ref() }, extras.map { it.ref() }.filter { ticked[it] == true })
        BundleState.markOnboarded()
        BundleState.shown += listOf("bundles", "optional")
    }
}

@Composable
private fun ColumnScope.Extras(extras: List<FileView>, ticked: MutableMap<FileRef, Boolean>) {
    if (extras.isEmpty()) {
        Centered { EmptyState(tr("oneclient.ui.onboarding.mods.empty"), icon = "tick") }
        return
    }
    Secondary(tr("oneclient.ui.onboarding.mods.subtitle"), Modifier.padding(horizontal = PageGutter), style = PolyTheme.typography.body)
    PageList { item("mods") { ModCards(extras, ticked) } }
}
