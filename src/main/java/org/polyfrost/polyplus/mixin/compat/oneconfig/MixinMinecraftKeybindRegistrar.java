package org.polyfrost.polyplus.mixin.compat.oneconfig;

import org.polyfrost.polyplus.client.FrostBranding;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * Normalizes OneConfig keybind category strings before registration into Minecraft's keybinds list.
 */
@Pseudo
@Mixin(targets = "org.polyfrost.oneconfig.internal.ui.keybind.MinecraftKeybindRegistrar", remap = false)
public class MixinMinecraftKeybindRegistrar {
    @ModifyVariable(method = "walk", at = @At("HEAD"), argsOnly = true, remap = false, require = 0)
    private String polyplus$rebrandRegisteredCategory(String category) {
        return FrostBranding.rebrandKeybindCategory(category);
    }
}
