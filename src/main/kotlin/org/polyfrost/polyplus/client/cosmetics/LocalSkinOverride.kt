package org.polyfrost.polyplus.client.cosmetics

import org.polyfrost.polyplus.client.frost.FrostCosmeticsService
import org.polyfrost.polyplus.client.gui.preview.PreviewSkin
import org.polyfrost.polyplus.client.utils.ClientPlatform
import java.util.UUID

//? if >= 1.21.10 {
import net.minecraft.core.ClientAsset
import net.minecraft.world.entity.player.PlayerModelType
import net.minecraft.world.entity.player.PlayerSkin
//?} elif > 1.8.9 {
/*import net.minecraft.client.resources.PlayerSkin
*///?}

object LocalSkinOverride {
    @JvmStatic
    fun forPlayer(playerId: UUID): PreviewSkin? {
        val localUuid = runCatching { ClientPlatform.localPlayerUuid() }.getOrNull()
        val name = if (playerId == localUuid) runCatching { ClientPlatform.localPlayerName() }.getOrNull() else null
        return forPlayer(playerId, name)
    }

    @JvmStatic
    fun forPlayer(playerId: UUID, playerName: String?): PreviewSkin? =
        FrostCosmeticsService.skinForPlayer(playerId, playerName) ?: MojangSkinService.localPreviewSkin(playerId)

    //? if >= 1.21.10 {
    @JvmStatic
    fun apply(playerId: UUID, original: PlayerSkin): PlayerSkin = forPlayer(playerId)?.let { withSkin(original, it) } ?: original

    fun withSkin(original: PlayerSkin, skin: PreviewSkin): PlayerSkin = PlayerSkin(
        ClientAsset.ResourceTexture(skin.texture),
        original.cape(),
        original.elytra(),
        if (skin.slim) PlayerModelType.SLIM else PlayerModelType.WIDE,
        original.secure(),
    )
    //?} elif > 1.8.9 {
    /*@JvmStatic
    fun apply(playerId: UUID, original: PlayerSkin): PlayerSkin = forPlayer(playerId)?.let { withSkin(original, it) } ?: original

    fun withSkin(original: PlayerSkin, skin: PreviewSkin): PlayerSkin = PlayerSkin(
        skin.texture,
        null,
        original.capeTexture(),
        original.elytraTexture(),
        if (skin.slim) PlayerSkin.Model.SLIM else PlayerSkin.Model.WIDE,
        original.secure(),
    )
    *///?}
}
