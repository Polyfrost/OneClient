package org.polyfrost.oneclient.mixin;

//? if ornithe {
/*import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.menu.TitleScreen;
import net.minecraft.client.gui.widget.ButtonWidget;
import org.polyfrost.oneclient.api.BundleService;
import org.polyfrost.oneclient.ui.BundlesButton;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(TitleScreen.class)
public class MixinTitleScreen extends Screen {
    @Inject(method = "init", at = @At("TAIL"))
    private void oneclient$addBundlesButton(CallbackInfo ci) {
        if (BundleService.get() == null) return;
        buttons.add(new BundlesButton());
    }

    @Inject(method = "buttonClicked", at = @At("HEAD"), cancellable = true)
    private void oneclient$openBundles(ButtonWidget button, CallbackInfo ci) {
        if (!(button instanceof BundlesButton bundles)) return;
        bundles.open(this);
        ci.cancel();
    }
}
*///?}
