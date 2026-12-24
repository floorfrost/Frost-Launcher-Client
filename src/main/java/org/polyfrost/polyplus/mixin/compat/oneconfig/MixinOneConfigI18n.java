package org.polyfrost.polyplus.mixin.compat.oneconfig;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import org.polyfrost.polyplus.client.FrostBranding;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "org.polyfrost.oneconfig.internal.ui.components.I18nKt", remap = false)
public class MixinOneConfigI18n {
    @ModifyReturnValue(
            method = {
                    "translated(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
                    "translated(Ljava/lang/String;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/String;",
                    "localizedString",
                    "localizedLabel",
                    "resolve"
            },
            at = @At("RETURN"),
            remap = false,
            require = 0
    )
    private static String polyplus$rebrandString(String original) {
        return FrostBranding.rebrandText(original);
    }

    @ModifyReturnValue(method = "localizedText", at = @At("RETURN"), remap = false, require = 0)
    private static Object polyplus$rebrandLocalizedText(Object original) {
        return original instanceof String s ? FrostBranding.rebrandText(s) : original;
    }
}
