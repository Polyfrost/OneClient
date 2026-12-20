package org.polyfrost.oneclient.ui

import net.fabricmc.api.ClientModInitializer
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.gui.screens.TitleScreen
//? if fabric {
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents
import net.fabricmc.fabric.api.client.screen.v1.Screens
import net.minecraft.client.gui.components.SpriteIconButton
import net.minecraft.client.gui.components.Tooltip
import net.minecraft.network.chat.Component
import net.minecraft.resources.Identifier
//?} else {
/*import org.polyfrost.oneconfig.api.event.v1.eventHandler
import org.polyfrost.oneconfig.api.event.v1.events.TickEvent
*///?}

object OneClientUi : ClientModInitializer {
    private val POLYPLUS_MENUS = setOf(
        "org.polyfrost.polyplus.client.gui.PolyPlusLobbyScreen",
        "org.polyfrost.polyplus.client.gui.PolyPlusMainMenuScreen",
    )

    //? if fabric {
    private const val SIZE = 20
    private const val MARGIN = 4
    private val ICON: Identifier = Identifier.fromNamespaceAndPath("oneclient", "package")
    private var promptMenu: Screen? = null

    override fun onInitializeClient() {
        if (polyPlusDrawsEntries()) return
        ScreenEvents.AFTER_INIT.register { _, screen, _, _ ->
            if (screen is TitleScreen) {
                //? if >= 26.1 {
                Screens.getWidgets(screen).add(button(screen))
                //?} else {
                /*Screens.getButtons(screen).add(button(screen))
                *///?}
            } else if (screen.javaClass.name !in POLYPLUS_MENUS) {
                return@register
            }
            if (currentScreen() === screen) promptMenu = screen
        }
        ClientTickEvents.END_CLIENT_TICK.register {
            val menu = promptMenu ?: return@register
            promptMenu = null
            if (currentScreen() !== menu) return@register
            prompt(menu)
        }
    }
    //?} else {
    /*private var lastScreen: Screen? = null

    override fun onInitializeClient() {
        if (polyPlusDrawsEntries()) return
        eventHandler { _: TickEvent.End ->
            val screen = currentScreen()
            if (screen === lastScreen) return@eventHandler
            lastScreen = screen
            if (screen is TitleScreen || screen?.javaClass?.name in POLYPLUS_MENUS) prompt(screen)
        }.register()
    }
    *///?}

    private fun prompt(menu: Screen?) {
        (runCatching { MenuPrompts().apply(menu) }.getOrNull() as? Screen)?.let(::openScreen)
    }

    private fun polyPlusDrawsEntries(): Boolean = FabricLoader.getInstance().getModContainer("polyplus")
        .map { it.metadata.containsCustomValue("polyplus:menu_api") }
        .orElse(false)

    //? if fabric {
    private fun button(screen: Screen): SpriteIconButton {
        val count = BundlesBadge().asInt
        val label = Component.translatable("oneclient.ui.menu.tooltip").let {
            if (count > 0) it.copy().append(" ($count)") else it
        }
        return SpriteIconButton.builder(label, { openScreen(BundleManagerScreen(screen)) }, true)
            .sprite(ICON, 16, 16)
            .size(SIZE, SIZE)
            .build()
            .also {
                it.setPosition(MARGIN, MARGIN)
                it.setTooltip(Tooltip.create(label))
            }
    }
    //?}
}
