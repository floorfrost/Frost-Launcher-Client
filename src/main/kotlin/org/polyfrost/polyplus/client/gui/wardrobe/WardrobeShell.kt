@file:OptIn(ExperimentalOneConfigUiApi::class, ExperimentalDesignUiApi::class)

package org.polyfrost.polyplus.client.gui.wardrobe

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.polyfrost.oneconfig.api.ui.v1.ExperimentalOneConfigUiApi
import org.polyfrost.design.ui.ExperimentalDesignUiApi
import org.polyfrost.design.ui.a11y.Motion
import org.polyfrost.oneconfig.api.ui.v1.page.currentPageSearchQuery
import org.polyfrost.polyplus.client.PolyPlusClient
import org.polyfrost.polyplus.client.cosmetics.MojangCapeService
import org.polyfrost.polyplus.client.cosmetics.MojangCapeState
import org.polyfrost.polyplus.client.cosmetics.capes.CapeOrder
import org.polyfrost.polyplus.client.cosmetics.capes.CapeProvider
import org.polyfrost.polyplus.client.cosmetics.outfits.OutfitLibrary
import org.polyfrost.polyplus.client.cosmetics.outfits.SkinLibrary
import org.polyfrost.polyplus.client.cosmetics.sets.DiscoveredBonuses
import org.polyfrost.polyplus.client.frost.FrostAuthService
import org.polyfrost.polyplus.client.frost.FrostCosmeticsService
import org.polyfrost.polyplus.client.gui.FrostAccountBanner
import org.polyfrost.polyplus.client.gui.FrostAccountSignInCard
import org.polyfrost.polyplus.client.gui.preview.PreviewRotation
import org.polyfrost.polyplus.client.network.http.responses.CosmeticGroupKey
import org.polyfrost.polyplus.client.network.http.responses.CosmeticType

@Composable
internal fun WardrobeShell(
    items: List<CosmeticUiItem>,
    ownedIds: Set<Int>,
    status: String?,
    variantPicks: Map<CosmeticGroupKey, Int>,
    auraColor: Int?,
    onStatus: (String) -> Unit,
    onRefresh: () -> Unit,
    onPreviewAuraColor: (Int) -> Unit,
    onSelectAuraColor: (Int?) -> Unit,
    onSelectVariant: (CosmeticGroupKey, Int) -> Unit,
    onEquip: (CosmeticUiItem) -> Unit,
    polyPlusAvailable: Boolean = true,
    onConsent: () -> Unit = {},
) {
    val store = remember { WardrobeStoreData() }
    LaunchedEffect(Unit) {
        store.loading = false
        store.featuredLoading = false
        MojangCapeService.refreshIfNeeded()
    }

    val sections = listOf(WardrobeSection.Skins, WardrobeSection.Capes)
    var section by remember { mutableStateOf(sections.first()) }
    val query = currentPageSearchQuery
    var sort by remember { mutableStateOf(WardrobeSort.Popular) }
    var selection by remember { mutableStateOf<WardrobeSelection?>(null) }
    var previewRequest by remember { mutableIntStateOf(0) }
    var addingSkin by remember { mutableStateOf(false) }
    var addingCape by remember { mutableStateOf(false) }
    var showingFrostAuth by remember { mutableStateOf(false) }
    var wheelMode by remember { mutableStateOf(false) }
    var wheelSlot by remember { mutableStateOf<Int?>(null) }
    var returnPoint by remember { mutableStateOf<WardrobeReturnPoint?>(null) }
    var pendingScroll by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    val gridState = rememberLazyGridState()
    val scope = rememberCoroutineScope()
    val mojangState = MojangCapeService.state
    val frostSession = FrostAuthService.session

    val emoteKeybindWarning = remember(section) {
        if (section == WardrobeSection.Emotes && polyPlusAvailable) emoteKeybindWarning() else null
    }
    LaunchedEffect(section) {
        when (section) {
            WardrobeSection.Skins -> SkinLibrary.refreshIfNeeded()
            WardrobeSection.Capes -> {
                scope.launch { FrostCosmeticsService.refreshAll() }
            }
            else -> Unit
        }
    }
    LaunchedEffect(frostSession?.uid) {
        if (frostSession != null) showingFrostAuth = false
    }
    val outfitKey = listOf(OutfitLibrary.outfits, OutfitLibrary.activeOutfitId, OutfitLibrary.state, OutfitLibrary.limit)
    val skinKey = listOf(SkinLibrary.skins, SkinLibrary.state, SkinLibrary.wornSkinId(), SkinLibrary.limit, FrostCosmeticsService.skinVersion, FrostCosmeticsService.activeSkinUrl)
    val discovered by DiscoveredBonuses.bonuses.collectAsState()
    val capeOrder = CapeOrder.revision
    val capeVer = listOf(FrostCosmeticsService.capeVersion, FrostCosmeticsService.equippedCapeId)
    val otherCape = rememberLocalModCape(CapeProvider.OTHER) != null
    val entries = remember(section, items, ownedIds, store.byType, store.featured, store.popular, store.newest, store.bundles, store.loading, store.featuredLoading, store.failedTypes, store.featuredFailed, mojangState, query, sort, emoteKeybindWarning, outfitKey, skinKey, discovered, capeOrder, capeVer, otherCape, polyPlusAvailable) {
        buildWardrobeEntries(section, items, ownedIds, store, mojangState, query, sort, polyPlusAvailable, emoteKeybindWarning, discovered, otherCape)
    }
    val coverByVariant = remember(store.byType, store.featured, store.popular, store.newest) { store.coversByVariant() }
    val anchors = remember(entries) {
        entries.mapIndexedNotNull { index, entry ->
            (entry as? WardrobeEntry.Divider)?.takeIf { it.anchor }?.let { it.label to index }
        }
    }
    val activeAnchor by remember(anchors) {
        derivedStateOf { anchors.lastOrNull { it.second <= gridState.firstVisibleItemIndex }?.second ?: anchors.firstOrNull()?.second }
    }
    LaunchedEffect(section) {
        val target = pendingScroll
        pendingScroll = null
        if (target != null) gridState.scrollToItem(target.first, target.second) else gridState.scrollToItem(0)
    }

    val selectedOwned = (selection as? WardrobeSelection.Owned)?.let { sel -> items.firstOrNull { it.key == sel.key && it.type == sel.type } }
    val selectedMojang = (selection as? WardrobeSelection.Mojang)?.let { sel ->
        (mojangState as? MojangCapeState.Loaded)?.capes?.firstOrNull { it.id == sel.capeId }
    }
    val selectedOutfit = (selection as? WardrobeSelection.Outfit)?.let { sel -> OutfitLibrary.outfits.firstOrNull { it.id == sel.outfitId } }
    val selectedSkin = (selection as? WardrobeSelection.Skin)?.let { sel -> SkinLibrary.skins.firstOrNull { it.id == sel.skinId } }
    val previewHeading = selectedMojang?.let { it.name to CapeProvider.MOJANG.displayName }
        ?: selectedOutfit?.let { it.name to "Outfit" }
        ?: selectedSkin?.let { it.name to "${it.model.label} skin" }
    val itemPreview = rememberSelectionPreview(
        owned = selectedOwned,
        variantId = selectedOwned?.let { selectedVariantId(it, variantPicks) },
        mojang = selectedMojang,
        previewRequest = previewRequest,
    )
    val outfitPreview = rememberOutfitPreview(selectedOutfit)
    val skinPreview = rememberSkinPreview(selectedSkin)
    val emotePreview = rememberEmotePreview(
        selectedOwned?.takeIf { it.type == CosmeticType.Emote }?.let { selectedVariantId(it, variantPicks) },
        previewRequest,
    )
    val selectionPreview = outfitPreview ?: skinPreview ?: itemPreview ?: emotePreview
    val previewRotation = remember { PreviewRotation(FRONT_YAW_DEG) }
    val selectionShowsBack = if (selection == null) {
        null
    } else {
        selectedMojang != null || selectedOwned?.type?.let { it in BACK_VIEW_TYPES } == true
    }
    val scrollShowsBack = section == WardrobeSection.Capes
    var showBack by remember { mutableStateOf(false) }
    LaunchedEffect(scrollShowsBack) { showBack = scrollShowsBack }
    LaunchedEffect(selection) { selectionShowsBack?.let { showBack = it } }
    var rotationResets by remember { mutableIntStateOf(0) }
    LaunchedEffect(showBack, rotationResets) {
        if (previewRotation.userRotated) return@LaunchedEffect
        val target = if (showBack) BACK_YAW_DEG else FRONT_YAW_DEG
        val startYaw = previewRotation.yaw
        val startPitch = previewRotation.pitch
        val delta = ((target - startYaw) % 360f + 540f) % 360f - 180f
        animate(0f, 1f, animationSpec = Motion.spec(tween(300))) { progress, _ ->
            if (!previewRotation.userRotated) {
                previewRotation.yaw = startYaw + delta * progress
                previewRotation.pitch = startPitch * (1f - progress)
            }
        }
    }
    val resetRotation: () -> Unit = {
        previewRotation.userRotated = false
        rotationResets++
    }
    val addToWheel = { item: CosmeticUiItem ->
        addEmoteToWheel(item, wheelSlot, onStatus)
        wheelSlot = null
    }

    Row(modifier = Modifier.fillMaxSize().padding(horizontal = 25.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(modifier = Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            WardrobeHeader(
                sections = sections,
                selected = section,
                anchors = anchors,
                activeAnchor = activeAnchor,
                onSelectSection = {
                    section = it
                    addingSkin = false
                    addingCape = false
                    showingFrostAuth = false
                },
                onAnchor = { index -> scope.launch { gridState.scrollToItem(index) } },
                sort = sort,
                storeEnabled = false,
                onCycleSort = { sort = WardrobeSort.entries[(sort.ordinal + 1) % WardrobeSort.entries.size] },
                onRefresh = {
                    onRefresh()
                    scope.launch {
                        FrostCosmeticsService.refreshAll()
                        SkinLibrary.refresh()
                    }
                },
            )
            WardrobeGrid(
                entries = entries,
                state = gridState,
                ownedIds = ownedIds,
                cartKeys = emptySet(),
                selection = selection,
                variantPicks = variantPicks,
                storeVariantPicks = emptyMap(),
                mojangBusy = MojangCapeService.busy,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                onConsent = onConsent,
                coverFor = { item -> item.variants.firstNotNullOfOrNull { coverByVariant[it.id] } },
                onOwned = { item ->
                    if (wheelMode && item.type == CosmeticType.Emote) {
                        addToWheel(item)
                    } else {
                        selection = WardrobeSelection.Owned(item.key, item.type)
                        onEquip(item)
                    }
                },
                onClickOwned = { item ->
                    if (wheelMode && item.type == CosmeticType.Emote) {
                        addToWheel(item)
                    } else {
                        selection = WardrobeSelection.Owned(item.key, item.type)
                        previewRequest++
                    }
                },
                onPreviewOwned = { item ->
                    selection = WardrobeSelection.Owned(item.key, item.type)
                    previewRequest++
                },
                onSelectVariant = onSelectVariant,
                onShop = {},
                onPickStoreVariant = { _, _ -> },
                onAddToCart = { _, _ -> },
                onBuyNow = { _, _ -> },
                onMojang = { cape ->
                    selection = WardrobeSelection.Mojang(cape.id)
                    toggleMojangCape(cape, onStatus)
                },
                onPreviewMojang = { cape -> selection = WardrobeSelection.Mojang(cape.id) },
                onBundle = {},
                onBuyBundle = {},
                onLibraryAction = { target ->
                    when (target) {
                        WardrobeSection.Skins -> {
                            addingSkin = true
                            addingCape = false
                            showingFrostAuth = false
                        }
                        WardrobeSection.Capes -> {
                            addingCape = true
                            addingSkin = false
                            showingFrostAuth = false
                        }
                        else -> Unit
                    }
                },
                onSelectOutfit = { outfit -> selection = WardrobeSelection.Outfit(outfit.id) },
                onSelectSkin = { skin -> selection = WardrobeSelection.Skin(skin.id) },
                onStatus = onStatus,
            )
        }

        Column(modifier = Modifier.width(320.dp).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            FrostAccountBanner(
                onOpenSignIn = {
                    showingFrostAuth = !showingFrostAuth
                    addingSkin = false
                    addingCape = false
                },
            )
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when {
                    showingFrostAuth -> FrostAccountSignInCard(
                        title = "Sign in to Frost Launcher",
                        subtitle = "Sign in to sync your Frost skins and capes with your account.",
                        onBack = { showingFrostAuth = false },
                    )
                    addingCape -> FrostAddCapePanel(
                        onClose = { addingCape = false },
                        onStatus = onStatus,
                        modifier = Modifier.fillMaxSize(),
                    )
                    addingSkin -> AddSkinPanel(
                        onClose = { addingSkin = false },
                        onStatus = onStatus,
                        modifier = Modifier.fillMaxSize(),
                    )
                    else -> {
                        PreviewPanel(
                            selected = selectedOwned?.takeIf { previewHeading == null },
                            heading = previewHeading,
                            status = status,
                            selectedVariantId = selectedOwned?.let { selectedVariantId(it, variantPicks) },
                            onSelectVariant = { variantId -> selectedOwned?.let { onSelectVariant(it.key, variantId) } },
                            rotation = previewRotation,
                            onResetRotation = resetRotation,
                            selectionPreview = selectionPreview,
                            showAuraColor = selectedOwned?.type == CosmeticType.Aura,
                            auraColor = auraColor,
                            onPreviewAuraColor = onPreviewAuraColor,
                            onSelectAuraColor = onSelectAuraColor,
                            onStatus = onStatus,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun MinecraftCapesOnlyScreen(onConsent: () -> Unit = {}) {
    var status by remember { mutableStateOf<String?>(null) }
    WardrobeShell(
        items = emptyList(),
        ownedIds = emptySet(),
        status = status,
        variantPicks = emptyMap(),
        auraColor = null,
        onStatus = { status = it },
        onRefresh = { PolyPlusClient.SCOPE.launch { MojangCapeService.refresh() } },
        onPreviewAuraColor = {},
        onSelectAuraColor = {},
        onSelectVariant = { _, _ -> },
        onEquip = {},
        polyPlusAvailable = false,
        onConsent = onConsent,
    )
}

private data class WardrobeReturnPoint(
    val section: WardrobeSection,
    val scrollIndex: Int,
    val scrollOffset: Int,
)
