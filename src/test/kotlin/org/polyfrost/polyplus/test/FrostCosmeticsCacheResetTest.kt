package org.polyfrost.polyplus.test

import net.minecraft.resources.Identifier
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.polyfrost.polyplus.client.frost.DecodedCapeAnimation
import org.polyfrost.polyplus.client.frost.FrostCosmeticsService
import org.polyfrost.polyplus.client.gui.preview.PreviewSkin
import java.util.concurrent.ConcurrentHashMap

class FrostCosmeticsCacheResetTest {
    @Test
    fun `cached skin is evicted when its remote texture was released`() {
        val hash = "abc123def456"
        val pathId = FrostCosmeticsService.skinTexturePath(hash)
        val registered = mutableSetOf(pathId)
        val cache = ConcurrentHashMap<String, PreviewSkin>().apply {
            put(hash, PreviewSkin(FrostCosmeticsService.skinTextureLocation(hash), slim = false))
        }

        val live = FrostCosmeticsService.cachedSkinIfRegistered(cache, hash, slim = true, registered::contains)
        assertEquals(PreviewSkin(FrostCosmeticsService.skinTextureLocation(hash), slim = true), live)

        registered.remove(pathId)
        assertNull(FrostCosmeticsService.cachedSkinIfRegistered(cache, hash, slim = true, registered::contains))
        assertFalse(cache.containsKey(hash))
    }

    @Test
    fun `cached cape is kept while all frames remain registered and evicted when any frame is released`() {
        val hash = "cape987654"
        val frame0 = FrostCosmeticsService.capeTextureLocation(hash, 0)
        val frame1 = FrostCosmeticsService.capeTextureLocation(hash, 1)
        val registered = mutableSetOf(frame0, frame1)
        val cache = ConcurrentHashMap<String, DecodedCapeAnimation>().apply {
            put(hash, DecodedCapeAnimation(listOf(frame0, frame1), longArrayOf(100L, 100L)))
        }

        assertTrue(
            FrostCosmeticsService.cachedCapeIfRegistered(cache, hash, registered::contains) in setOf(frame0, frame1),
        )

        registered.remove(frame1)
        assertNull(FrostCosmeticsService.cachedCapeIfRegistered(cache, hash, registered::contains))
        assertFalse(cache.containsKey(hash))
    }

    @Test
    fun `prune removes only released entries and preserves persistent textures`() {
        val keptHash = "keptskin"
        val releasedHash = "releasedskin"
        val registered = setOf(FrostCosmeticsService.skinTexturePath(keptHash))
        val cache = ConcurrentHashMap<String, PreviewSkin>().apply {
            put(keptHash, PreviewSkin(FrostCosmeticsService.skinTextureLocation(keptHash), slim = false))
            put(releasedHash, PreviewSkin(FrostCosmeticsService.skinTextureLocation(releasedHash), slim = true))
        }

        assertTrue(
            FrostCosmeticsService.pruneStaleCacheEntries(cache) { hash, _ ->
                FrostCosmeticsService.skinTexturePath(hash) in registered
            },
        )
        assertTrue(cache.containsKey(keptHash))
        assertFalse(cache.containsKey(releasedHash))
        assertFalse(
            FrostCosmeticsService.pruneStaleCacheEntries(cache) { hash, _ ->
                FrostCosmeticsService.skinTexturePath(hash) in registered
            },
        )
    }

    @Test
    fun `cape with empty frames counts as unregistered`() {
        val empty = DecodedCapeAnimation(emptyList(), LongArray(0))
        val alwaysRegistered: (Identifier) -> Boolean = { true }
        assertFalse(FrostCosmeticsService.isCapeRegistered(empty, alwaysRegistered))
    }
}
