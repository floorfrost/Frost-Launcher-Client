package org.polyfrost.polyplus.client.gui.wardrobe

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.polyfrost.polyplus.client.cosmetics.BundleCatalog
import org.polyfrost.polyplus.client.cosmetics.CosmeticCatalog
import org.polyfrost.polyplus.client.cosmetics.CosmeticStore
import org.polyfrost.polyplus.client.cosmetics.FeaturedItems
import org.polyfrost.polyplus.client.cosmetics.MojangCapeState
import org.polyfrost.polyplus.client.cosmetics.capes.PolyPlusCapeSource
import org.polyfrost.polyplus.client.cosmetics.outfits.LibraryState
import org.polyfrost.polyplus.client.cosmetics.outfits.OutfitLibrary
import org.polyfrost.polyplus.client.cosmetics.outfits.SkinLibrary
import org.polyfrost.polyplus.client.network.http.responses.BodySlot
import org.polyfrost.polyplus.client.network.http.responses.BundleInfo
import org.polyfrost.polyplus.client.network.http.responses.CosmeticDefinition
import org.polyfrost.polyplus.client.network.http.responses.CosmeticStoreInfo
import org.polyfrost.polyplus.client.network.http.responses.CosmeticType
import org.polyfrost.polyplus.client.network.http.responses.DiscoveredBonus

internal class WardrobeStoreData {
    var byType by mutableStateOf<Map<CosmeticType, List<CosmeticStoreInfo>>>(emptyMap())
    var popular by mutableStateOf<List<CosmeticStoreInfo>>(emptyList())
    var featured by mutableStateOf<List<CosmeticStoreInfo>>(emptyList())
    var newest by mutableStateOf<List<CosmeticStoreInfo>>(emptyList())
    var bundles by mutableStateOf<List<BundleInfo>>(emptyList())
    var loading by mutableStateOf(true)
    var featuredLoading by mutableStateOf(true)
    var failedTypes by mutableStateOf<Set<CosmeticType>>(emptySet())
    var featuredFailed by mutableStateOf(false)

    val all: List<CosmeticStoreInfo> get() = byType.values.flatten() + featured + popular + newest

    fun coversByVariant(): Map<Int, Int> {
        val covers = HashMap<Int, Int>()
        for (info in all) {
            val cover = info.coverAssetId ?: continue
            for (variant in info.variantList) covers.putIfAbsent(variant.id, cover)
        }
        return covers
    }

    suspend fun load() {
        featuredLoading = false
        loading = false
    }

    private class StoreResults(val items: List<CosmeticStoreInfo>, val partial: Boolean)

    private suspend fun searchAll(type: CosmeticType): StoreResults? {
        val results = LinkedHashMap<Int, CosmeticStoreInfo>()
        var page = 1
        do {
            val response = CosmeticStore.search(
                page = page,
                perPage = CosmeticStore.MAX_PAGE_SIZE,
                sort = CosmeticStore.Sort.Popularity,
                types = listOf(type.serializedName),
                reportFailures = false,
            ).getOrNull() ?: return if (page == 1) null else StoreResults(results.values.toList(), partial = true)
            response.results.forEach { results.putIfAbsent(it.id, it) }
            page++
        } while (page <= response.pagination.totalPages && page <= MAX_STORE_PAGES)
        return StoreResults(results.values.toList(), partial = false)
    }
}

private const val FEATURED_ROW_SIZE = 6

private const val MAX_STORE_PAGES = 10

private const val STORE_LOADING = "Loading Frost Wardrobe..."

private const val STORE_FAILED = "Could not load Frost Wardrobe."

internal const val CONSENT_NOTE_ID = "polyplus-consent"

internal fun buildWardrobeEntries(
    section: WardrobeSection,
    items: List<CosmeticUiItem>,
    ownedIds: Set<Int>,
    store: WardrobeStoreData,
    mojangState: MojangCapeState,
    query: String,
    sort: WardrobeSort,
    polyPlusAvailable: Boolean,
    emoteKeybindWarning: String? = null,
    discovered: List<DiscoveredBonus> = emptyList(),
    otherCape: Boolean = false,
): List<WardrobeEntry> {
    val needle = query.trim()
    fun matches(name: String) = needle.isEmpty() || name.contains(needle, ignoreCase = true)
    fun owned(type: CosmeticType) = items.filter { it.owned && it.type == type && matches(it.name) }

    val entries = mutableListOf<WardrobeEntry>()
    when (section) {
        WardrobeSection.Capes -> {
            val frostCapes = PolyPlusCapeSource.owned().filter { matches(it.name) }
            entries += WardrobeEntry.LibraryHeader(
                WardrobeSection.Capes,
                "Add custom PNG or animated GIF capes, or equip Mojang capes.",
                action = "Add cape",
            )
            val activeName = frostCapes.firstOrNull { it.equipped }?.name
                ?: items.firstOrNull { it.type == CosmeticType.Cape && it.equipped }?.let { capeName(it) }
            entries += capeEntries(
                polyPlus = frostCapes.map { WardrobeEntry.SourceCape(it) } + owned(CosmeticType.Cape).map { WardrobeEntry.Owned(it) },
                polyPlusEmpty = "No Frost custom capes yet. Click Add cape to upload a PNG or GIF cape.",
                polyPlusCape = activeName,
                mojangState = mojangState,
                matches = ::matches,
                online = polyPlusAvailable,
                otherCape = otherCape,
            )
        }

        WardrobeSection.Outfits -> {
            val library = OutfitLibrary.outfits
            entries += WardrobeEntry.LibraryHeader(
                WardrobeSection.Outfits,
                "${library.size} of ${OutfitLibrary.limit} saved. Save your look and switch between outfits.",
            )
            when (val state = OutfitLibrary.state) {
                LibraryState.Idle, LibraryState.Loading ->
                    entries += WardrobeEntry.Note("outfits", "Loading your outfits...")
                is LibraryState.Unavailable ->
                    entries += WardrobeEntry.Note("outfits", state.reason)
                LibraryState.Loaded -> {
                    val activeId = OutfitLibrary.activeOutfitId
                    val outfits = library.filter { matches(it.name) }.favoritesFirst()
                    when {
                        library.isEmpty() -> entries += WardrobeEntry.Note(
                            "outfits",
                            "You have no saved outfits yet. Use + above the preview to save your current look.",
                        )
                        outfits.isEmpty() -> entries += WardrobeEntry.Note("outfits", "No outfits match your search.")
                        else -> outfits.mapTo(entries) { WardrobeEntry.Outfit(it, it.id == activeId) }
                    }
                }
            }
            val found = discovered.filter { matches(it.name) }
            if (found.isNotEmpty()) {
                entries += WardrobeEntry.Divider("Discovered bonuses", anchor = false)
                for (bonus in found) {
                    entries += WardrobeEntry.Group("bonus-${bonus.bonusId}", bonus.name, "Wear these together to turn it on.")
                    entries += WardrobeEntry.Note("bonus-${bonus.bonusId}", bonusItems(bonus))
                }
            }
        }

        WardrobeSection.Skins -> {
            val library = SkinLibrary.skins
            entries += WardrobeEntry.LibraryHeader(
                WardrobeSection.Skins,
                "Frost Community and custom skins (${library.size} available).",
                action = "Add skin",
            )
            when (val state = SkinLibrary.state) {
                LibraryState.Idle, LibraryState.Loading ->
                    entries += WardrobeEntry.Note("skins", "Loading your skins...")
                is LibraryState.Unavailable ->
                    entries += WardrobeEntry.Note("skins", state.reason)
                LibraryState.Loaded -> {
                    val wornId = SkinLibrary.wornSkinId()
                    val skins = library.filter { matches(it.name) }.favoriteSkinsFirst()
                    when {
                        library.isEmpty() -> entries += WardrobeEntry.Note(
                            "skins",
                            "You have no saved skins yet. Use Add skin to save one.",
                        )
                        skins.isEmpty() -> entries += WardrobeEntry.Note("skins", "No skins match your search.")
                        else -> skins.mapTo(entries) { WardrobeEntry.Skin(it, it.id == wornId) }
                    }
                }
            }
        }

        WardrobeSection.Emotes -> {
            if (emoteKeybindWarning != null) {
                entries += WardrobeEntry.Banner("emote-keybind", emoteKeybindWarning, "View keybinds")
            }
            val ownedEmotes = owned(CosmeticType.Emote)
            if (ownedEmotes.isNotEmpty()) {
                entries += WardrobeEntry.Divider("Your emotes", anchor = true)
                ownedEmotes.mapTo(entries) { WardrobeEntry.Owned(it) }
            } else {
                entries += WardrobeEntry.Note("emotes", "No unlocked emotes in this profile.")
            }
        }

        WardrobeSection.Cosmetics -> {
            for (type in WARDROBE_COSMETIC_TYPES) {
                if (type == CosmeticType.Cape) continue
                val ownedItems = owned(type)
                if (ownedItems.isEmpty()) continue
                entries += WardrobeEntry.Divider(type.displayName, anchor = true)
                ownedItems.mapTo(entries) { WardrobeEntry.Owned(it) }
            }
            if (entries.isEmpty()) {
                entries += WardrobeEntry.Note("cosmetics", "Switch to Skins or Capes to customize your player appearance.")
            }
        }
    }
    return entries
}

internal class BonusPiece(
    val group: String,
    val variant: String,
    val side: BodySlot?,
    val groupVariants: Set<String> = setOf(variant),
    val groupSides: Set<BodySlot?> = setOf(side),
)

private fun bonusItems(bonus: DiscoveredBonus): String {
    val pieces = bonus.cosmeticIds.distinct().mapNotNull { id ->
        CosmeticCatalog.getCosmeticDefinition(id)?.let { definition ->
            val members = CosmeticCatalog.groupContaining(id)?.variants.orEmpty().ifEmpty { listOf(definition) }
            BonusPiece(
                definition.groupName,
                definition.variantName,
                pieceSide(definition),
                members.mapTo(HashSet()) { it.variantName },
                members.mapTo(HashSet(), ::pieceSide),
            )
        }
    }
    return joinBonusNames(bonusPieceLabels(pieces))
}

private fun pieceSide(definition: CosmeticDefinition): BodySlot? {
    val left = definition.allowsSlot(BodySlot.LeftHand)
    val right = definition.allowsSlot(BodySlot.RightHand)
    return when {
        left == right -> null
        left -> BodySlot.LeftHand
        else -> BodySlot.RightHand
    }
}

internal fun bonusPieceLabels(pieces: List<BonusPiece>): List<String> {
    val byGroup = pieces.groupBy { it.group }
    return pieces.map { piece ->
        val same = byGroup.getValue(piece.group)
        val sided = piece.side != null && (piece.groupSides.size > 1 || same.mapTo(HashSet()) { it.side }.size > 1)
        val varied = piece.variant != piece.group &&
            (piece.groupVariants.size > 1 || same.mapTo(HashSet()) { it.variant }.size > 1)
        val name = when {
            sided && piece.side == BodySlot.LeftHand -> "Left ${piece.group}"
            sided -> "Right ${piece.group}"
            else -> piece.group
        }
        if (varied) "$name (${piece.variant})" else name
    }.distinct()
}

internal fun joinBonusNames(names: List<String>): String = when (names.size) {
    0 -> "Its items aren't in the shop right now."
    1 -> names[0]
    else -> names.dropLast(1).joinToString(", ") + " and " + names.last()
}
