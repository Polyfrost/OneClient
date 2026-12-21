package org.polyfrost.oneclient.ui

//? if ornithe {
/*import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screen.Screen
import net.minecraft.client.gui.widget.ButtonWidget
import net.minecraft.client.render.platform.GlStateManager
import net.minecraft.resource.Identifier

private const val BUTTON_ID = 0x4F4342
private const val BUTTON_SIZE = 20
private const val BUTTON_MARGIN = 4
private const val ICON_SIZE = 16
private val PACKAGE_ICON = Identifier("oneclient", "textures/gui/sprites/package.png")

class BundlesButton : ButtonWidget(BUTTON_ID, BUTTON_MARGIN, BUTTON_MARGIN, BUTTON_SIZE, BUTTON_SIZE, "") {
    fun open(parent: Screen) = openScreen(BundleManagerScreen(parent))

    override fun render(minecraft: Minecraft, mouseX: Int, mouseY: Int) {
        super.render(minecraft, mouseX, mouseY)
        val inset = (BUTTON_SIZE - ICON_SIZE) / 2
        minecraft.textureManager.bind(PACKAGE_ICON)
        GlStateManager.color4f(1f, 1f, 1f, 1f)
        drawTexture(x + inset, y + inset, 0f, 0f, ICON_SIZE, ICON_SIZE, ICON_SIZE.toFloat(), ICON_SIZE.toFloat())
    }
}
*///?}
