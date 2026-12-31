package org.polyfrost.polyplus.mixin.compat.oneconfig;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import org.polyfrost.polyplus.client.FrostBranding;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * Rebrands keybind category headers bridged into Minecraft's Controls -> Keybinds screen
 * ("FrostConfig (Config)", "Frost Launcher (Config)", and "Map & Waypoints (FrostConfig)").
 */
@Pseudo
@Mixin(targets = "org.polyfrost.oneconfig.api.ui.v1.keybind.internal.MinecraftKeybindBridgeImpl", remap = false)
public class MixinMinecraftKeybindBridge {
    @ModifyVariable(method = "categoryFor", at = @At("HEAD"), argsOnly = true, remap = false, require = 0)
    private String polyplus$rebrandCategoryInput(String category) {
        return FrostBranding.rebrandKeybindCategory(category);
    }

    @ModifyReturnValue(method = "categoryLabel", at = @At("RETURN"), remap = false, require = 0)
    private static String polyplus$rebrandCategoryLabel(String original) {
        return FrostBranding.rebrandKeybindCategory(original);
    }
}
