package org.polyfrost.polyplus.mixin.compat.oneconfig;

import org.polyfrost.polyplus.client.FrostBranding;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

@Pseudo
@Mixin(targets = "org.polyfrost.oneconfig.internal.ui.screens.ThemesKt", remap = false)
public class MixinThemesScreen {
    @ModifyVariable(method = "ThemeCardShell", at = @At("HEAD"), argsOnly = true, ordinal = 0, remap = false, require = 0)
    private static String polyplus$rebrandThemeTitle(String title) {
        return FrostBranding.rebrandText(title);
    }
}
