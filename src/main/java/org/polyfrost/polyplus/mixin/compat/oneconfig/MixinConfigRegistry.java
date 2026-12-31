package org.polyfrost.polyplus.mixin.compat.oneconfig;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import org.polyfrost.oneconfig.internal.ui.api.ConfigData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Locale;

/**
 * Keeps Frost Client's own built-in configs and minimap HUD inside the dedicated Frost Mods page
 * so the Installed Mods page only displays user-installed and external mods.
 */
@Pseudo
@Mixin(targets = "org.polyfrost.oneconfig.internal.ui.api.ConfigRegistry", remap = false)
public class MixinConfigRegistry {
    @ModifyReturnValue(method = "shouldShowModCard", at = @At("RETURN"), remap = false, require = 0)
    private boolean polyplus$hideBuiltinsFromInstalledMods(boolean original, ConfigData config) {
        if (!original || config == null) {
            return original;
        }
        String id = config.getId().toLowerCase(Locale.ROOT);
        if (id.equals("polyplus-map.json")
                || id.equals("oneconfig.hud:frost_minimap.json")
                || id.equals("polyplus.json")
                || id.equals("polyplus-lobby.json")
                || id.equals("polyplus-mainmenu.json")
                || id.equals("polyplus-pause.json")
                || id.equals("polyplus-screens.json")
                || id.equals("polyplus-cosmetics.json")) {
            return false;
        }
        return true;
    }
}
