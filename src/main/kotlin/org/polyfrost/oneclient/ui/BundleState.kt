package org.polyfrost.oneclient.ui

import androidx.compose.runtime.mutableStateOf
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component
import org.polyfrost.oneclient.api.BundleService
import org.polyfrost.oneclient.api.BundleService.Snapshot

internal object BundleState {
    private var listening: BundleService? = null

    val snapshot = mutableStateOf<Snapshot?>(null)

    val shown = HashSet<String>()

    fun service(): BundleService? {
        val service = BundleService.get() ?: return null
        if (listening !== service) {
            listening = service
            service.addListener { onMainThread(::refresh) }
            refresh()
        }
        return service
    }

    fun refresh() {
        snapshot.value = BundleService.get()?.snapshot()
    }

    fun current(): Snapshot? = service()?.let { snapshot.value }

    val onboarded: Boolean
        get() = snapshot.value?.onboarded() ?: true

    fun markOnboarded() {
        BundleService.get()?.markOnboarded()
    }
}

internal fun tr(key: String, vararg args: Any): String = Component.translatable(key, *args).string

internal fun onMainThread(action: () -> Unit) {
    //? if fabric {
    Minecraft.getInstance().execute(action)
    //?} else {
    /*Minecraft.getInstance().executeTask(action)
    *///?}
}

internal fun openScreen(screen: Screen?) {
    val mc = Minecraft.getInstance()
    //? if >= 26.2 {
    mc.gui.setScreen(screen)
    //?} elif fabric {
    /*mc.setScreen(screen)
    *///?} else {
    /*mc.openScreen(screen)
    *///?}
}

internal fun currentScreen(): Screen? {
    val mc = Minecraft.getInstance()
    //? if >= 26.2 {
    return mc.gui.screen()
    //?} else {
    /*return mc.screen
    *///?}
}
