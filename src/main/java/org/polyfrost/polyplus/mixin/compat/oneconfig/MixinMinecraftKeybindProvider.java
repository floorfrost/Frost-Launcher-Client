package org.polyfrost.polyplus.mixin.compat.oneconfig;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import org.polyfrost.polyplus.client.FrostBranding;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Rebrands keybind group titles shown inside FrostConfig's Keybinds screen.
 */
@Pseudo
@Mixin(targets = "org.polyfrost.oneconfig.internal.ui.keybind.MinecraftKeybindProvider", remap = false)
public class MixinMinecraftKeybindProvider {
    @ModifyReturnValue(method = "groupTitle", at = @At("RETURN"), remap = false, require = 0)
    private String polyplus$rebrandGroupTitle(String original) {
        return FrostBranding.rebrandKeybindCategory(original);
    }
}
