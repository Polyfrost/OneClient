package org.polyfrost.oneclient.ui

import net.minecraft.client.gui.screens.Screen
import org.polyfrost.oneclient.api.BundleService.Notice
import org.polyfrost.oneclient.api.BundleService.UpdateMode
import org.polyfrost.oneconfig.api.notifications.v1.Notifications
import java.util.function.Function
import java.util.function.IntSupplier

private const val NOTICE_TITLE = "OneClient"
private const val MAX_LISTED_FILES = 5

class BundlesScreenFactory : Function<Any?, Any?> {
    override fun apply(parent: Any?): Any = BundleManagerScreen(parent as? Screen)
}

class BundlesBadge : IntSupplier {
    override fun getAsInt(): Int {
        val snapshot = BundleState.current() ?: return 0
        return snapshot.bundleOffers().size + snapshot.optionalOffers().size + snapshot.userUpdates().size
    }
}

class MenuPrompts : Function<Any?, Any?> {
    override fun apply(menu: Any?): Any? {
        val service = BundleState.service() ?: return null
        service.drainNotices().forEach(::notify)
        val parent = menu as? Screen
        val snapshot = BundleState.snapshot.value ?: return null
        val shown = BundleState.shown
        if (!BundleState.onboarded) {
            if (!shown.add("onboarding")) return null
            if (OnboardingScreen.hasChoices(snapshot)) return OnboardingScreen(parent)
            BundleState.markOnboarded()
        }
        return when {
            snapshot.bundleOffers().isNotEmpty() && shown.add("bundles") -> BundleOfferScreen(parent)
            snapshot.optionalOffers().isNotEmpty() && shown.add("optional") -> OptionalOffersScreen(parent)
            snapshot.updateMode() == UpdateMode.PROMPT &&
                snapshot.userUpdates().isNotEmpty() && shown.add("updates") -> UserUpdatesScreen(parent)
            else -> null
        }
    }

    private fun notify(notice: Notice) {
        val body = notice.message().takeUnless { it.isNullOrBlank() } ?: listFiles(notice.files())
        val title = tr("oneclient.ui.notice.${notice.kind().name.lowercase()}")
        val message = if (body.isBlank()) title else "$title: $body"
        when (notice.kind()) {
            Notice.Kind.FAILED -> Notifications.error(NOTICE_TITLE, message)
            Notice.Kind.RESTART_NEEDED, Notice.Kind.KEPT_CONFIG_EDITS -> Notifications.warning(NOTICE_TITLE, message)
            else -> Notifications.success(NOTICE_TITLE, message)
        }
    }

    private fun listFiles(files: List<String>?): String {
        if (files.isNullOrEmpty()) return ""
        val names = files.take(MAX_LISTED_FILES).joinToString(", ") { it.substringAfterLast('/') }
        val extra = files.size - MAX_LISTED_FILES
        return if (extra > 0) names + tr("oneclient.ui.notice.more", extra) else names
    }
}
