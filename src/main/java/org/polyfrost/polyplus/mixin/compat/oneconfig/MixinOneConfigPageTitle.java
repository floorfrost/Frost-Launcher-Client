package org.polyfrost.polyplus.mixin.compat.oneconfig;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import org.polyfrost.oneconfig.api.ui.v1.page.OneConfigPage;
import org.polyfrost.oneconfig.api.ui.v1.page.PageText;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Renames the default Mods page in the FrostConfig sidebar to Installed Mods
 * so it sits cleanly alongside the built-in Frost Mods page.
 */
@Pseudo
@Mixin(value = OneConfigPage.class, remap = false)
public abstract class MixinOneConfigPageTitle {
    @ModifyReturnValue(method = "getTitle", at = @At("RETURN"), remap = false, require = 0)
    private PageText polyplus$renameModsPageToInstalledMods(PageText original) {
        OneConfigPage self = (OneConfigPage) (Object) this;
        if ("oneconfig:mods".equals(self.getId())) {
            return PageText.literal("Installed Mods");
        }
        return original;
    }
}
