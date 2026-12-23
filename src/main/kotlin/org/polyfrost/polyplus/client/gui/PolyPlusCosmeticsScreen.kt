package org.polyfrost.polyplus.client.gui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.polyfrost.polyplus.client.PolyPlusClient
import org.polyfrost.polyplus.client.cosmetics.CosmeticCatalog
import org.polyfrost.polyplus.client.cosmetics.CosmeticLoadProgress
import org.polyfrost.polyplus.client.cosmetics.MojangCapeService
import org.polyfrost.polyplus.client.cosmetics.colors.ColourSaves
import org.polyfrost.polyplus.client.gui.wardrobe.CosmeticsLoadingScreen
import org.polyfrost.polyplus.client.gui.lobbyshell.rememberOnlineConsent
import org.polyfrost.polyplus.client.gui.wardrobe.MinecraftCapesOnlyScreen
import org.polyfrost.polyplus.client.gui.wardrobe.WardrobeShell
import org.polyfrost.polyplus.client.gui.wardrobe.coloursSaving
import org.polyfrost.polyplus.client.gui.wardrobe.equip
import org.polyfrost.polyplus.client.gui.wardrobe.rememberCosmeticItems
import org.polyfrost.polyplus.client.gui.wardrobe.selectAuraColor
import org.polyfrost.polyplus.client.gui.wardrobe.selectedVariantId
import org.polyfrost.polyplus.client.gui.wardrobe.unequip
import org.polyfrost.polyplus.client.network.http.responses.CosmeticGroupKey
import org.polyfrost.polyplus.client.utils.ClientPlatform

@Composable
internal fun PolyPlusCosmeticsScreen() {
    var consent by rememberOnlineConsent()
    if (!consent) {
        MinecraftCapesOnlyScreen { consent = true }
        return
    }
    var loadState by remember { mutableStateOf(CosmeticLoadProgress.snapshot()) }
    LaunchedEffect(Unit) {
        PolyPlusClient.refreshCosmeticsIfNeeded()
        while (true) {
            loadState = CosmeticLoadProgress.snapshot()
            if (loadState.ready) break
            delay(100L)
        }
    }
    if (!loadState.ready) {
        CosmeticsLoadingScreen(
            state = loadState,
            onRetry = {
                PolyPlusClient.refreshCosmetics()
                loadState = CosmeticLoadProgress.snapshot()
            },
        )
        return
    }
    var refreshKey by remember { mutableIntStateOf(0) }
    var status by remember { mutableStateOf<String?>(null) }
    val allItems = rememberCosmeticItems(refreshKey)
    val ownedIds = remember(refreshKey) { CosmeticCatalog.ownedIds() }
    val variantPicks = remember { mutableStateMapOf<CosmeticGroupKey, Int>() }
    var auraColor by remember { mutableStateOf(CosmeticCatalog.getParticleColor(ClientPlatform.localPlayerUuid())) }
    LaunchedEffect(refreshKey) {
        auraColor = CosmeticCatalog.getParticleColor(ClientPlatform.localPlayerUuid())
    }

    LaunchedEffect(Unit) {
        PolyPlusClient.refreshCosmeticsIfNeeded()
        while (true) {
            delay(1_500L)
            refreshKey++
        }
    }

    WardrobeShell(
        items = allItems,
        ownedIds = ownedIds,
        status = status,
        variantPicks = variantPicks,
        auraColor = auraColor,
        onStatus = { status = it },
        onRefresh = {
            PolyPlusClient.refreshCosmetics()
            PolyPlusClient.SCOPE.launch { MojangCapeService.refresh() }
            refreshKey++
            status = "Refreshing wardrobe..."
        },
        onPreviewAuraColor = { color ->
            auraColor = color
            CosmeticCatalog.previewParticleColor(ClientPlatform.localPlayerUuid(), color)
        },
        onSelectAuraColor = { color ->
            if (selectAuraColor(color) { status = it }) auraColor = color
        },
        onSelectVariant = { key, variantId ->
            val item = allItems.firstOrNull { it.key == key && it.variants.any { variant -> variant.id == variantId } }
            if (item != null && coloursSaving(item)) {
                status = ColourSaves.STILL_SAVING
            } else {
                variantPicks[key] = variantId
                if (item != null && item.equipped && item.equippedVariantId != variantId) {
                    status = "Equipping ${item.name}..."
                    equip(item, variantId) {
                        refreshKey++
                        status = it
                    }
                }
            }
        },
        onEquip = { item ->
            val variantId = selectedVariantId(item, variantPicks)
            if (item.equipped && variantId == item.equippedVariantId) {
                status = "Unequipping ${item.name}..."
                unequip(item, variantId) {
                    refreshKey++
                    status = it
                }
            } else if (variantId == null) {
                status = "${item.name} has no variant to equip."
            } else {
                status = "Equipping ${item.name}..."
                equip(item, variantId) {
                    refreshKey++
                    status = it
                }
            }
        },
    )
}
