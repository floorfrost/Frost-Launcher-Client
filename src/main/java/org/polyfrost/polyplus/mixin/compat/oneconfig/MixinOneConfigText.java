package org.polyfrost.polyplus.mixin.compat.oneconfig;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import org.polyfrost.polyplus.client.FrostBranding;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "org.polyfrost.oneconfig.internal.ui.components.TextKt", remap = false)
public class MixinOneConfigText {
    @ModifyReturnValue(method = "asRenderText", at = @At("RETURN"), remap = false, require = 0)
    private static String polyplus$rebrandRenderText(String original) {
        return FrostBranding.rebrandText(original);
    }
}
