package org.polyfrost.polyplus.client.cosmetics.capes

import org.polyfrost.polyplus.client.cosmetics.CapeResolver
import org.polyfrost.polyplus.client.cosmetics.CosmeticAssetCache
import org.polyfrost.polyplus.client.cosmetics.CosmeticCatalog
import org.polyfrost.polyplus.client.cosmetics.CosmeticService
import org.polyfrost.polyplus.client.frost.FrostCosmeticsService
import org.polyfrost.polyplus.client.network.http.responses.BodySlot
import org.polyfrost.polyplus.client.network.http.responses.CosmeticType
import org.polyfrost.polyplus.client.utils.ClientPlatform

internal object PolyPlusCapeSource : ManagedCapeSource {
    private const val FROST_PREFIX = "frost:"

    override val provider = CapeProvider.POLYPLUS
    override val tier = CapeTier.MANAGE

    override fun available(): Boolean = true

    override fun capeFor(target: CapeTarget): CapeLook {
        val playerName = target.name ?: if (target.local) runCatching { ClientPlatform.localPlayerName() }.getOrNull() else null
        val frostTex = FrostCosmeticsService.capeTextureFor(playerName)
        if (frostTex != null) return CapeLook.Texture(frostTex, raw = true)
        val texture = CosmeticAssetCache.getCapeTexture(target.id)
        if (texture != null) return CapeLook.Texture(texture)
        return if (CosmeticAssetCache.hasEngineCape(target.id)) CapeLook.Drawn else CapeLook.None
    }

    override fun owned(): List<OwnedCape> {
        val equippedFrost = FrostCosmeticsService.equippedCapeId
        val frostCapes = FrostCosmeticsService.capes.map { cape ->
            OwnedCape(
                provider = provider,
                id = "$FROST_PREFIX${cape.id}",
                name = cape.name,
                equipped = cape.id == equippedFrost,
                texture = FrostCosmeticsService.capePreviewTexture(cape.url),
            )
        }
        val equippedGroup = CosmeticCatalog.localEquipped().cape?.let { CosmeticCatalog.getCosmeticDefinition(it)?.groupId }
        val legacyCapes = CosmeticCatalog.ownedCosmeticIds()
            .mapNotNull(CosmeticCatalog::getCosmeticDefinition)
            .filter { it.type == CosmeticType.Cape }
            .map { OwnedCape(provider, it.id.toString(), it.name, it.groupId == equippedGroup, CosmeticAssetCache.getCapeResource(it.id)) }
        return frostCapes + legacyCapes
    }

    override suspend fun equip(id: String): Result<Unit> {
        if (id.startsWith(FROST_PREFIX)) {
            val rawId = id.removePrefix(FROST_PREFIX)
            val cape = FrostCosmeticsService.capes.firstOrNull { it.id == rawId }
                ?: return Result.failure(IllegalArgumentException("Unknown Frost cape $rawId"))
            return FrostCosmeticsService.equipCape(cape).also { CapeResolver.invalidate() }
        }
        val cosmeticId = id.toIntOrNull() ?: return Result.failure(IllegalArgumentException("Unknown Frost cape $id"))
        return CosmeticService.equip(cosmeticId).also { CapeResolver.invalidate() }
    }

    override suspend fun unequip(): Result<Unit> {
        if (FrostCosmeticsService.equippedCapeId != null) {
            return FrostCosmeticsService.equipCape(null).also { CapeResolver.invalidate() }
        }
        return CosmeticService.clearSlot(BodySlot.Cape).also { CapeResolver.invalidate() }
    }
}
