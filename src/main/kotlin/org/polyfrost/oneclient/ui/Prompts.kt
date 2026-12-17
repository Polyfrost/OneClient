@file:OptIn(ExperimentalOneConfigUiApi::class, ExperimentalDesignUiApi::class)

package org.polyfrost.oneclient.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import net.minecraft.client.gui.screens.Screen
import org.polyfrost.design.ui.ExperimentalDesignUiApi
import org.polyfrost.design.ui.components.Checkbox
import org.polyfrost.design.ui.components.ControlStyle
import org.polyfrost.design.ui.components.DialogTitle
import org.polyfrost.design.ui.components.Select
import org.polyfrost.design.ui.components.Switch
import org.polyfrost.design.ui.components.TextButton
import org.polyfrost.oneclient.api.BundleService.BundleView
import org.polyfrost.oneclient.api.BundleService.FileRef
import org.polyfrost.oneclient.api.BundleService.FileView
import org.polyfrost.oneclient.api.BundleService.Snapshot
import org.polyfrost.oneclient.api.BundleService.UpdateMode
import org.polyfrost.oneclient.api.BundleService.UserUpdate
import org.polyfrost.oneconfig.api.ui.v1.ExperimentalOneConfigUiApi
import org.polyfrost.oneconfig.api.ui.v1.platform.OneConfigComposeScreen

internal fun FileView.ref() = FileRef(bundle(), key())

@Composable
private fun BundleChoiceRow(bundle: BundleView, checked: Boolean, onChange: (Boolean) -> Unit) {
    Panel {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Heading(bundle.name())
                val visible = bundle.files().count { !it.hidden() }
                Secondary(listOfNotNull(bundle.category()?.takeIf { it.isNotBlank() }, tr("oneclient.ui.bundle.files", visible)).joinToString(" · "))
            }
            Switch(checked, onChange, stateLabel = false)
        }
    }
}

@Composable
private fun OptionalFileRow(file: FileView, checked: Boolean, onChange: (Boolean) -> Unit) {
    Panel {
        FileRow(file) { Checkbox(checked, onChange) }
    }
}

internal class BundleOfferScreen(parent: Screen?) : OneConfigComposeScreen(previous = parent, renderMode = RenderMode.Continuous) {
    @Composable
    override fun Content() {
        val snapshot = BundleState.snapshot.value ?: return CloseNow()
        val offered = remember { snapshot.bundles().filter { it.name() in snapshot.bundleOffers() } }
        val take = remember { mutableStateMapOf<String, Boolean>() }
        Dialog(onDismiss = ::dismiss) {
            DialogTitle(tr("oneclient.ui.bundle_offer.title"))
            Secondary(tr("oneclient.ui.bundle_offer.description"))
            ScrollBody {
                offered.forEach { bundle -> BundleChoiceRow(bundle, take[bundle.name()] == true) { take[bundle.name()] = it } }
            }
            Buttons {
                TextButton(tr("oneclient.ui.later"), ::dismiss)
                TextButton(tr("oneclient.ui.confirm"), {
                    BundleState.service()?.let { service -> offered.forEach { service.answerBundleOffer(it.name(), take[it.name()] == true) } }
                    dismiss()
                }, style = ControlStyle.Primary)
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
        Dialog(onDismiss = ::dismiss) {
            DialogTitle(tr("oneclient.ui.optional.title"))
            Secondary(tr(if (offered.size == 1) "oneclient.ui.optional.description.one" else "oneclient.ui.optional.description.other", offered.size))
            ScrollBody {
                offered.forEach { file -> OptionalFileRow(file, take[file.ref()] == true) { take[file.ref()] = it } }
            }
            Secondary(tr("oneclient.ui.optional.skip_note"))
            Buttons {
                TextButton(tr("oneclient.ui.later"), ::dismiss)
                val count = take.values.count { it }
                TextButton(if (count > 0) tr("oneclient.ui.optional.install", count) else tr("oneclient.ui.continue"), {
                    BundleState.service()?.answerOptionalOffers(offered.map { it.ref() }, offered.map { it.ref() }.filter { take[it] == true })
                    dismiss()
                }, style = ControlStyle.Primary)
            }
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
        Dialog(onDismiss = ::dismiss) {
            DialogTitle(tr("oneclient.ui.updates_prompt.title"))
            Secondary(tr(if (updates.size == 1) "oneclient.ui.updates_prompt.description.one" else "oneclient.ui.updates_prompt.description.other", updates.size))
            ScrollBody {
                updates.forEach { update ->
                    Panel {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            UpdateSummary(update, Modifier.weight(1f))
                            Select(
                                choices[update.hash()] ?: UpdateChoice.UPDATE,
                                UpdateChoice.entries,
                                { choices[update.hash()] = it },
                                Modifier.width(160.dp),
                                label = { tr("oneclient.ui.updates_prompt.choice.${it.name.lowercase()}") },
                            )
                        }
                    }
                }
            }
            Checkbox(dontShowAgain, { dontShowAgain = it }, label = tr("oneclient.ui.updates_prompt.dont_show_again"))
            Buttons {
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
            }
        }
    }
}

@Composable
internal fun UpdateSummary(update: UserUpdate, modifier: Modifier = Modifier) {
    Column(modifier) {
        Heading(update.name().takeUnless { it.isNullOrBlank() } ?: update.path().substringAfterLast('/'))
        val change = if (update.fromVersion().isNullOrBlank()) tr("oneclient.ui.updates.new_version", update.toVersion())
        else tr("oneclient.ui.updates.version_change", update.fromVersion(), update.toVersion())
        Secondary(change, maxLines = 1)
    }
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
        val picked = remember { mutableStateMapOf<String, Boolean>().apply { bundles.forEach { put(it.name(), it.enabled() && it.name() !in snapshot.bundleOffers()) } } }
        val ticked = remember { mutableStateMapOf<FileRef, Boolean>() }
        var step by remember { mutableStateOf(0) }
        val offerRefs = remember { snapshot.optionalOffers().map { it.ref() }.toSet() }
        val extras = bundles.filter { picked[it.name()] == true }.flatMap { bundle ->
            bundle.files().filter { it.optional() && !it.hidden() && (!bundle.enabled() || it.ref() in offerRefs) }
        }

        Dialog(onDismiss = ::dismiss, width = 600.dp) {
            if (step == 0) {
                DialogTitle(tr("oneclient.ui.onboarding.bundles.title"))
                Secondary(tr("oneclient.ui.onboarding.bundles.subtitle"))
                ScrollBody {
                    bundles.forEach { bundle -> BundleChoiceRow(bundle, picked[bundle.name()] == true) { picked[bundle.name()] = it } }
                }
            } else {
                DialogTitle(tr("oneclient.ui.onboarding.mods.title"))
                Secondary(tr(if (extras.isEmpty()) "oneclient.ui.onboarding.mods.empty" else "oneclient.ui.onboarding.mods.subtitle"))
                ScrollBody {
                    extras.forEach { file -> OptionalFileRow(file, ticked[file.ref()] == true) { ticked[file.ref()] = it } }
                }
            }
            Buttons {
                if (step == 0) TextButton(tr("oneclient.ui.later"), ::dismiss) else TextButton(tr("oneclient.ui.back"), { step = 0 })
                if (step == 0) {
                    TextButton(tr("oneclient.ui.next"), { step = 1 }, style = ControlStyle.Primary)
                } else {
                    TextButton(tr("oneclient.ui.finish"), {
                        finish(snapshot, bundles, picked, extras, ticked)
                        dismiss()
                    }, style = ControlStyle.Primary)
                }
            }
        }
    }

    private fun finish(snapshot: Snapshot, bundles: List<BundleView>, picked: Map<String, Boolean>, extras: List<FileView>, ticked: Map<FileRef, Boolean>) {
        val service = BundleState.service() ?: return
        for (bundle in bundles) {
            val take = picked[bundle.name()] == true
            when {
                bundle.name() in snapshot.bundleOffers() -> service.answerBundleOffer(bundle.name(), take)
                bundle.enabled() != take -> service.setBundleEnabled(bundle.name(), take)
            }
        }
        if (extras.isNotEmpty()) service.answerOptionalOffers(extras.map { it.ref() }, extras.map { it.ref() }.filter { ticked[it] == true })
        BundleState.markOnboarded()
        BundleState.shown += listOf("bundles", "optional")
    }
}
