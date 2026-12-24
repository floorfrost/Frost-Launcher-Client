package org.polyfrost.polyplus.mixin.compat.oneconfig;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import org.polyfrost.polyplus.client.FrostBranding;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

@Pseudo
@Mixin(targets = "org.polyfrost.oneconfig.api.platform.v1.internal.I18nPlatformImpl", remap = false)
public class MixinI18nPlatform {
    @ModifyReturnValue(method = "translateString", at = @At("RETURN"), remap = false, require = 0)
    private String polyplus$rebrandTranslatedString(String original) {
        return FrostBranding.rebrandText(original);
    }

    @ModifyVariable(method = "translate", at = @At("HEAD"), argsOnly = true, ordinal = 1, remap = false, require = 0)
    private String polyplus$rebrandFallback(String fallback) {
        return FrostBranding.rebrandText(fallback);
    }
}
