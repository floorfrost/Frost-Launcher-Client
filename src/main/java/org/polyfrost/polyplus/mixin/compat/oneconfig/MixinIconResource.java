package org.polyfrost.polyplus.mixin.compat.oneconfig;

import org.polyfrost.polyplus.client.FrostBranding;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "org.polyfrost.design.ui.internal.components.IconResource", remap = false)
public class MixinIconResource {
    @Inject(method = "load", at = @At("HEAD"), cancellable = true, remap = false, require = 0)
    private void polyplus$remapBrandIcon(String path, CallbackInfoReturnable<byte[]> cir) {
        byte[] replacement = FrostBranding.loadRemappedIcon(path);
        if (replacement != null) {
            cir.setReturnValue(replacement);
        }
    }
}
