package org.polyfrost.polyplus.client.map

//? if > 1.8.9 {
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.core.BlockPos
import net.minecraft.tags.BlockTags
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraft.world.level.levelgen.Heightmap
import net.minecraft.world.level.material.MapColor
import org.apache.logging.log4j.LogManager
import org.polyfrost.compose.render.PolyBitmap
//? if < 1.21.4
//import org.polyfrost.polyplus.client.lobby.minY
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Caches explored 16x16 surface chunks (persisted per world/dimension) and live underground cave slices.
 * Does zero work unless [FrostMapConfig.enabled] is true.
 */
object FrostMapTiles {
    private val LOGGER = LogManager.getLogger("PolyPlus/FrostMapTiles")
    private const val CHUNK_SIZE = 16
    private const val CHUNK_PIXELS = CHUNK_SIZE * CHUNK_SIZE
    private const val MAX_MEMORY_CHUNKS = 4096
    private const val MAX_SAMPLES_PER_TICK = 5
    private const val FILE_MAGIC = 0x464D4150 // 'FMAP'
    private const val FILE_VERSION = 1
    private const val ROCK_WALL_HEIGHT: Short = Short.MIN_VALUE
    private const val CAVE_RESLICE_Y_DELTA = 4
    private const val CAVE_CLEAR_Y_DELTA = 14
    private const val SOLID_ROCK_WALL_ARGB = 0xFF0C1524.toInt()
    private const val CAVE_SCAN_UP_CAP = 12
    private const val CHUNK_RADIUS = 5

    data class MinimapAtlas(
        val bitmap: PolyBitmap,
        val originX: Int,
        val originZ: Int,
        val spanBlocks: Int,
        val isCave: Boolean,
    )

    private data class ChunkKey(val cx: Int, val cz: Int)

    private class CachedChunk(
        val colors: IntArray,
        val heights: ShortArray,
        var sampledAtMs: Long,
        var dirtyDisk: Boolean = false,
    )

    private val surfaceChunks = ConcurrentHashMap<ChunkKey, CachedChunk>()
    private val caveChunks = ConcurrentHashMap<ChunkKey, CachedChunk>()
    private var activeScopeKey: String? = null
    private var activeWorldId: String? = null
    private var activeDimension: String? = null
    private var dirtyCount = 0
    private var lastSaveMs = 0L
    private var cachedAtlas: MinimapAtlas? = null
    private var atlasTileRev = -1
    private var atlasRadius = -1
    private var atlasChunkGrid = false
    private var atlasAwtImage: BufferedImage? = null
    private var rotatedLastBuildMs = 0L
    private var rotatedLastKey: String = ""
    private var rotatedCacheBitmap: PolyBitmap? = null
    private var rotatedAwtImage: BufferedImage? = null

    @Volatile
    private var autoUnderground = false

    @Volatile
    private var lastCaveSliceY = Int.MIN_VALUE

    @Volatile
    private var lastUsedCaveLayer = false

    @Volatile
    var tileRevision: Int = 0
        private set

    fun isCaveActive(overrideMode: Int = FrostMapConfig.caveMode): Boolean = when (overrideMode) {
        1 -> true
        2 -> false
        else -> autoUnderground
    }

    fun clear() {
        flushPendingSave()
        surfaceChunks.clear()
        caveChunks.clear()
        activeScopeKey = null
        activeWorldId = null
        activeDimension = null
        dirtyCount = 0
        cachedAtlas = null
        atlasTileRev = -1
        rotatedCacheBitmap = null
        rotatedLastKey = ""
        autoUnderground = false
        lastCaveSliceY = Int.MIN_VALUE
        lastUsedCaveLayer = false
        tileRevision++
    }

    fun onTick(mc: Minecraft) {
        if (!FrostMapConfig.enabled) return
        val level = mc.level ?: return clearIfNeeded()
        val player = mc.player ?: return clearIfNeeded()
        val world = FrostWorldIdentity.current(mc) ?: return clearIfNeeded()

        ensureScope(world)

        val px = player.blockX
        val py = player.blockY
        val pz = player.blockZ
        autoUnderground = detectUnderground(level, px, py, pz)
        val useCave = isCaveActive()

        if (useCave) {
            handleCaveSliceShift(py)
        } else if (lastUsedCaveLayer) {
            lastUsedCaveLayer = false
            tileRevision++
        }

        val now = System.currentTimeMillis()
        val sampled = sampleNearbyChunks(level, px, py, pz, useCave, now)
        if (sampled > 0) {
            tileRevision++
            trimMemoryCacheIfNeeded(Math.floorDiv(px, CHUNK_SIZE), Math.floorDiv(pz, CHUNK_SIZE), useCave)
        }

        if (dirtyCount > 0 && now - lastSaveMs > 15_000L) {
            flushPendingSave()
        }
    }

    fun sampleAreaImmediate(mc: Minecraft, preferCave: Boolean) {
        if (!FrostMapConfig.enabled) return
        val level = mc.level ?: return
        val player = mc.player ?: return
        val world = FrostWorldIdentity.current(mc) ?: return
        ensureScope(world)
        val now = System.currentTimeMillis()
        val pcx = Math.floorDiv(player.blockX, CHUNK_SIZE)
        val pcz = Math.floorDiv(player.blockZ, CHUNK_SIZE)
        val targetMap = if (preferCave) caveChunks else surfaceChunks
        var sampled = 0
        for (ring in 0..3) {
            for (dz in -ring..ring) {
                for (dx in -ring..ring) {
                    if (abs(dx) != ring && abs(dz) != ring) continue
                    val key = ChunkKey(pcx + dx, pcz + dz)
                    val existing = targetMap[key]
                    if (existing != null && !preferCave) continue
                    if (preferCave && existing != null && abs(player.blockY - lastCaveSliceY) < CAVE_RESLICE_Y_DELTA) continue
                    val chunk = level.chunkSource.getChunkNow(key.cx, key.cz) ?: continue
                    if (sampleChunk(level, chunk, key, player.blockY, now, preferCave)) {
                        sampled++
                        if (sampled >= 16) break
                    }
                }
            }
        }
        if (preferCave) lastCaveSliceY = player.blockY
        if (sampled > 0) tileRevision++
    }

    private fun handleCaveSliceShift(playerY: Int) {
        if (!lastUsedCaveLayer) {
            lastUsedCaveLayer = true
            lastCaveSliceY = playerY
            caveChunks.clear()
            tileRevision++
            return
        }
        val delta = abs(playerY - lastCaveSliceY)
        if (delta >= CAVE_CLEAR_Y_DELTA) {
            caveChunks.clear()
            lastCaveSliceY = playerY
            tileRevision++
        } else if (delta >= CAVE_RESLICE_Y_DELTA) {
            lastCaveSliceY = playerY
            caveChunks.values.forEach { it.sampledAtMs = 0L }
        }
    }

    private fun sampleNearbyChunks(
        level: ClientLevel,
        px: Int,
        py: Int,
        pz: Int,
        caveLayer: Boolean,
        now: Long,
    ): Int {
        val playerChunkX = Math.floorDiv(px, CHUNK_SIZE)
        val playerChunkZ = Math.floorDiv(pz, CHUNK_SIZE)
        val targetMap = if (caveLayer) caveChunks else surfaceChunks
        var sampled = 0
        outer@ for (ring in 0..CHUNK_RADIUS) {
            for (dz in -ring..ring) {
                for (dx in -ring..ring) {
                    if (abs(dx) != ring && abs(dz) != ring) continue
                    val cx = playerChunkX + dx
                    val cz = playerChunkZ + dz
                    val key = ChunkKey(cx, cz)
                    val existing = targetMap[key]
                    val staleMs = when {
                        caveLayer && ring <= 1 -> 800L
                        caveLayer -> 4_500L
                        ring <= 1 -> 1_500L
                        else -> 12_000L
                    }
                    if (existing != null && now - existing.sampledAtMs < staleMs) continue
                    val chunk = level.chunkSource.getChunkNow(cx, cz) ?: continue
                    if (sampleChunk(level, chunk, key, py, now, caveLayer)) {
                        sampled++
                        if (sampled >= MAX_SAMPLES_PER_TICK) break@outer
                    }
                }
            }
        }
        return sampled
    }

    private fun detectUnderground(level: ClientLevel, px: Int, py: Int, pz: Int): Boolean {
        if (level.dimension() == Level.NETHER) return true
        val minY = level.minY
        val maxY = minY + level.height - 1
        val pos = BlockPos.MutableBlockPos()
        var roofedCols = 0
        var centerRoofed = false

        for (oz in -1..1) {
            for (ox in -1..1) {
                val wx = px + ox
                val wz = pz + oz
                val chunk = level.chunkSource.getChunkNow(Math.floorDiv(wx, CHUNK_SIZE), Math.floorDiv(wz, CHUNK_SIZE)) ?: continue
                val lx = Math.floorMod(wx, CHUNK_SIZE)
                val lz = Math.floorMod(wz, CHUNK_SIZE)
                val surfaceY = chunk.getHeight(Heightmap.Types.WORLD_SURFACE, lx, lz).coerceIn(minY, maxY)
                if (hasSolidRoofAbove(level, chunk, pos, wx, wz, py + 2, surfaceY)) {
                    roofedCols++
                    if (ox == 0 && oz == 0) centerRoofed = true
                }
            }
        }

        val playerAbove = pos.set(px, py + 1, pz)
        return (centerRoofed && roofedCols >= 4) || (!level.canSeeSky(playerAbove) && roofedCols >= 6)
    }

    private fun hasSolidRoofAbove(
        level: ClientLevel,
        chunk: LevelChunk,
        pos: BlockPos.MutableBlockPos,
        wx: Int,
        wz: Int,
        fromY: Int,
        surfaceY: Int,
    ): Boolean {
        if (surfaceY <= fromY) return false
        val limit = surfaceY.coerceAtMost(fromY + 48)
        for (y in fromY..limit) {
            pos.set(wx, y, wz)
            val state = chunk.getBlockState(pos)
            if (isRoofBlock(state)) return true
        }
        return false
    }

    private fun isRoofBlock(state: BlockState): Boolean =
        !state.isAir && !state.`is`(BlockTags.LEAVES) && Heightmap.Types.MOTION_BLOCKING.isOpaque().test(state)

    private fun clearIfNeeded() {
        if (activeScopeKey != null) clear()
    }

    private fun ensureScope(world: FrostWorldKey) {
        val scope = "${world.id}::${world.dimension}"
        if (scope == activeScopeKey) return
        flushPendingSave()
        surfaceChunks.clear()
        caveChunks.clear()
        activeScopeKey = scope
        activeWorldId = world.id
        activeDimension = world.dimension
        dirtyCount = 0
        cachedAtlas = null
        atlasTileRev = -1
        rotatedCacheBitmap = null
        rotatedLastKey = ""
        lastCaveSliceY = Int.MIN_VALUE
        lastUsedCaveLayer = false
        loadFromDisk(world.id, world.dimension)
        tileRevision++
    }

    private fun sampleChunk(
        level: ClientLevel,
        chunk: LevelChunk,
        key: ChunkKey,
        playerY: Int,
        now: Long,
        caveLayer: Boolean,
    ): Boolean {
        val isNether = level.dimension() == Level.NETHER
        val minY = level.minY
        val maxY = minY + level.height - 1
        val baseX = key.cx shl 4
        val baseZ = key.cz shl 4
        val colors = IntArray(CHUNK_PIXELS)
        val heights = ShortArray(CHUNK_PIXELS)
        val pos = BlockPos.MutableBlockPos()
        val scanDepth = FrostMapConfig.caveScanDepth.roundToInt().coerceIn(8, 48)

        for (lz in 0 until CHUNK_SIZE) {
            for (lx in 0 until CHUNK_SIZE) {
                val wx = baseX + lx
                val wz = baseZ + lz
                val idx = (lz shl 4) or lx
                if (caveLayer) {
                    sampleCavePixel(level, chunk, pos, wx, wz, lx, lz, playerY, minY, maxY, scanDepth, isNether, colors, heights, idx)
                } else {
                    sampleSurfacePixel(level, chunk, pos, wx, wz, lx, lz, minY, maxY, colors, heights, idx)
                }
            }
        }

        val targetMap = if (caveLayer) caveChunks else surfaceChunks
        val shaded = shadeChunkPixels(key, colors, heights, playerY, caveLayer, targetMap)
        val previous = targetMap[key]
        val changed = previous == null || !previous.colors.contentEquals(shaded)
        if (caveLayer) {
            targetMap[key] = CachedChunk(shaded, heights, now, dirtyDisk = false)
        } else {
            targetMap[key] = CachedChunk(shaded, heights, now, dirtyDisk = changed || previous.dirtyDisk)
            if (changed) dirtyCount++
        }
        return changed
    }

    private fun sampleSurfacePixel(
        level: ClientLevel,
        chunk: LevelChunk,
        pos: BlockPos.MutableBlockPos,
        wx: Int,
        wz: Int,
        lx: Int,
        lz: Int,
        minY: Int,
        maxY: Int,
        colors: IntArray,
        heights: ShortArray,
        idx: Int,
    ) {
        val topY = chunk.getHeight(Heightmap.Types.WORLD_SURFACE, lx, lz).coerceIn(minY, maxY)
        val (rgb, hitY) = scanDownToSolidOrLiquid(level, chunk, pos, wx, wz, topY, minY)
        heights[idx] = hitY.toShort()
        colors[idx] = if (rgb == 0) 0x0F172A else rgb
    }

    private fun sampleCavePixel(
        level: ClientLevel,
        chunk: LevelChunk,
        pos: BlockPos.MutableBlockPos,
        wx: Int,
        wz: Int,
        lx: Int,
        lz: Int,
        playerY: Int,
        minY: Int,
        maxY: Int,
        scanDepth: Int,
        isNether: Boolean,
        colors: IntArray,
        heights: ShortArray,
        idx: Int,
    ) {
        val surfaceY = chunk.getHeight(Heightmap.Types.WORLD_SURFACE, lx, lz).coerceIn(minY, maxY)
        val maxRoof = if (isNether) (maxY - 3).coerceAtLeast(minY) else surfaceY
        val scanTopLimit = (playerY + CAVE_SCAN_UP_CAP).coerceAtMost(maxRoof)
        val scanBottom = (playerY - scanDepth).coerceAtLeast(minY)

        // Columns already open to the sky at or below the player render as regular surface (e.g. cave exits)
        if (!isNether && surfaceY <= playerY + 2) {
            val (rgb, hitY) = scanDownToSolidOrLiquid(level, chunk, pos, wx, wz, surfaceY, minY)
            heights[idx] = hitY.toShort()
            colors[idx] = if (rgb == 0) 0x0F172A else rgb
            return
        }

        // Shallow shaft directly open to the sky with no ceiling overhead
        if (!isNether && surfaceY <= scanTopLimit && !hasSolidRoofAbove(level, chunk, pos, wx, wz, playerY + 2, surfaceY)) {
            val (rgb, hitY) = scanDownToSolidOrLiquid(level, chunk, pos, wx, wz, surfaceY, minY)
            heights[idx] = hitY.toShort()
            colors[idx] = if (rgb == 0) 0x0F172A else rgb
            return
        }

        // Find the cavern cavity closest to playerY (so multi-story caves show your current level cleanly)
        val cavityStartY = findNearestCavityY(level, chunk, pos, wx, wz, playerY, scanBottom, scanTopLimit)
        if (cavityStartY == Int.MIN_VALUE) {
            pos.set(wx, playerY.coerceIn(minY, maxY), wz)
            val wallRgb = mapColorRgb(level, pos, chunk.getBlockState(pos))
            heights[idx] = ROCK_WALL_HEIGHT
            colors[idx] = if (wallRgb != 0) blendRgb(SOLID_ROCK_WALL_ARGB and 0xFFFFFF, scaleRgb(wallRgb, 0.28f), 0.45f) else (SOLID_ROCK_WALL_ARGB and 0xFFFFFF)
            return
        }

        val (rgb, hitY) = scanDownToSolidOrLiquid(level, chunk, pos, wx, wz, cavityStartY, minY)
        heights[idx] = hitY.toShort()
        colors[idx] = when {
            rgb != 0 -> rgb
            isNether -> 0x261010
            else -> 0x0F172A
        }
    }

    private fun findNearestCavityY(
        level: ClientLevel,
        chunk: LevelChunk,
        pos: BlockPos.MutableBlockPos,
        wx: Int,
        wz: Int,
        playerY: Int,
        scanBottom: Int,
        scanTopLimit: Int,
    ): Int {
        if (scanBottom > scanTopLimit) return Int.MIN_VALUE
        val refY = (playerY + 1).coerceIn(scanBottom, scanTopLimit)
        pos.set(wx, refY, wz)
        if (isCaveOpenBlock(chunk.getBlockState(pos))) {
            var y = refY
            while (y < scanTopLimit) {
                pos.set(wx, y + 1, wz)
                if (!isCaveOpenBlock(chunk.getBlockState(pos))) break
                y++
            }
            return y
        }

        val maxDelta = maxOf(scanTopLimit - refY, refY - scanBottom)
        for (delta in 1..maxDelta) {
            val downY = refY - delta
            if (downY >= scanBottom) {
                pos.set(wx, downY, wz)
                if (isCaveOpenBlock(chunk.getBlockState(pos))) return downY
            }
            val upY = refY + delta
            if (upY <= scanTopLimit) {
                pos.set(wx, upY, wz)
                if (isCaveOpenBlock(chunk.getBlockState(pos))) {
                    var y = upY
                    while (y < scanTopLimit) {
                        pos.set(wx, y + 1, wz)
                        if (!isCaveOpenBlock(chunk.getBlockState(pos))) break
                        y++
                    }
                    return y
                }
            }
        }
        return Int.MIN_VALUE
    }

    private fun isCaveOpenBlock(state: BlockState): Boolean =
        state.isAir ||
            state.`is`(Blocks.WATER) ||
            state.`is`(Blocks.LAVA) ||
            !Heightmap.Types.MOTION_BLOCKING.isOpaque().test(state)

    private fun scanDownToSolidOrLiquid(
        level: ClientLevel,
        chunk: LevelChunk,
        pos: BlockPos.MutableBlockPos,
        wx: Int,
        wz: Int,
        startY: Int,
        minY: Int,
    ): Pair<Int, Int> {
        var y = startY
        var rgb = 0
        var waterDepth = 0
        while (y >= minY) {
            pos.set(wx, y, wz)
            val state = chunk.getBlockState(pos)
            if (!state.isAir) {
                if (state.`is`(Blocks.WATER)) {
                    waterDepth++
                    if (waterDepth == 1) {
                        rgb = mapColorRgb(level, pos, state)
                    }
                    y--
                    continue
                }
                if (waterDepth > 0) break
                if (state.`is`(Blocks.LAVA)) {
                    val col = mapColorRgb(level, pos, state)
                    return (if (col != 0) col else 0xF97316) to y
                }
                val col = mapColorRgb(level, pos, state)
                if (col != 0) {
                    return col to y
                }
            }
            y--
        }
        val finalRgb = if (waterDepth > 0 && rgb != 0) darkenWater(rgb, waterDepth) else rgb
        return finalRgb to y.coerceAtLeast(minY)
    }

    private fun shadeChunkPixels(
        key: ChunkKey,
        colors: IntArray,
        heights: ShortArray,
        playerY: Int,
        caveLayer: Boolean,
        targetMap: ConcurrentHashMap<ChunkKey, CachedChunk>,
    ): IntArray {
        val shaded = IntArray(CHUNK_PIXELS)
        val northChunk = targetMap[ChunkKey(key.cx, key.cz - 1)]
        for (lz in 0 until CHUNK_SIZE) {
            for (lx in 0 until CHUNK_SIZE) {
                val idx = (lz shl 4) or lx
                val baseRgb = colors[idx]
                val h = heights[idx].toInt()
                if (h == ROCK_WALL_HEIGHT.toInt()) {
                    shaded[idx] = baseRgb or (0xFF shl 24)
                    continue
                }
                val northH = if (lz > 0) {
                    heights[((lz - 1) shl 4) or lx].toInt()
                } else {
                    northChunk?.heights?.get((15 shl 4) or lx)?.toInt() ?: h
                }
                val factor = when {
                    northH == ROCK_WALL_HEIGHT.toInt() -> 1.07f
                    h > northH -> 1.12f
                    h < northH -> 0.88f
                    else -> 1.0f
                }
                val depthFactor = if (caveLayer) {
                    val dy = (h - playerY).coerceIn(-16, 12)
                    (1.0f + dy * 0.012f).coerceIn(0.80f, 1.14f)
                } else {
                    1.0f
                }
                shaded[idx] = scaleRgb(baseRgb, factor * depthFactor) or (0xFF shl 24)
            }
        }
        return shaded
    }

    private fun mapColorRgb(level: ClientLevel, pos: BlockPos, state: BlockState): Int {
        val mapColor = state.getMapColor(level, pos)
        if (mapColor == MapColor.NONE) return 0
        return mapColor.col and 0xFFFFFF
    }

    private fun darkenWater(rgb: Int, depth: Int): Int {
        val factor = when {
            depth <= 2 -> 0.94f
            depth <= 5 -> 0.82f
            depth <= 10 -> 0.72f
            else -> 0.62f
        }
        return scaleRgb(rgb, factor)
    }

    private fun scaleRgb(rgb: Int, factor: Float): Int {
        val r = (((rgb ushr 16) and 0xFF) * factor).roundToInt().coerceIn(0, 255)
        val g = (((rgb ushr 8) and 0xFF) * factor).roundToInt().coerceIn(0, 255)
        val b = ((rgb and 0xFF) * factor).roundToInt().coerceIn(0, 255)
        return (r shl 16) or (g shl 8) or b
    }

    private fun blendRgb(rgbA: Int, rgbB: Int, t: Float): Int {
        val clamped = t.coerceIn(0f, 1f)
        val rA = (rgbA ushr 16) and 0xFF
        val gA = (rgbA ushr 8) and 0xFF
        val bA = rgbA and 0xFF
        val rB = (rgbB ushr 16) and 0xFF
        val gB = (rgbB ushr 8) and 0xFF
        val bB = rgbB and 0xFF
        val r = (rA + (rB - rA) * clamped).roundToInt().coerceIn(0, 255)
        val g = (gA + (gB - gA) * clamped).roundToInt().coerceIn(0, 255)
        val b = (bA + (bB - bA) * clamped).roundToInt().coerceIn(0, 255)
        return (r shl 16) or (g shl 8) or b
    }

    fun getMinimapAtlas(
        playerX: Double,
        playerZ: Double,
        radiusBlocks: Int,
        showChunkGrid: Boolean,
    ): MinimapAtlas? {
        if (!FrostMapConfig.enabled) return null
        val useCave = isCaveActive()
        val existing = cachedAtlas
        val marginBlocks = 24
        if (existing != null &&
            existing.isCave == useCave &&
            atlasTileRev == tileRevision &&
            atlasRadius == radiusBlocks &&
            atlasChunkGrid == showChunkGrid &&
            playerX - radiusBlocks >= existing.originX + 4 &&
            playerX + radiusBlocks <= existing.originX + existing.spanBlocks - 4 &&
            playerZ - radiusBlocks >= existing.originZ + 4 &&
            playerZ + radiusBlocks <= existing.originZ + existing.spanBlocks - 4
        ) {
            return existing
        }

        val spanBlocks = (radiusBlocks * 2 + marginBlocks * 2).coerceIn(112, 432)
        val originX = Math.floorDiv(floor(playerX).toInt(), 8) * 8 - spanBlocks / 2
        val originZ = Math.floorDiv(floor(playerZ).toInt(), 8) * 8 - spanBlocks / 2
        val texelsPerBlock = if (spanBlocks <= 192) 2 else 1
        val texSize = spanBlocks * texelsPerBlock
        val img = atlasAwtImage?.takeIf { it.width == texSize && it.height == texSize }
            ?: BufferedImage(texSize, texSize, BufferedImage.TYPE_INT_ARGB).also { atlasAwtImage = it }

        val pixels = (img.raster.dataBuffer as DataBufferInt).data
        val sourceMap = if (useCave) caveChunks else surfaceChunks
        for (bz in 0 until spanBlocks) {
            val wz = originZ + bz
            val cz = Math.floorDiv(wz, CHUNK_SIZE)
            val lz = Math.floorMod(wz, CHUNK_SIZE)
            val rowOffset = lz shl 4
            val isChunkBorderZ = showChunkGrid && lz == 0
            for (bx in 0 until spanBlocks) {
                val wx = originX + bx
                val cx = Math.floorDiv(wx, CHUNK_SIZE)
                val lx = Math.floorMod(wx, CHUNK_SIZE)
                val cached = sourceMap[ChunkKey(cx, cz)]
                var argb = cached?.colors?.get(rowOffset or lx) ?: unexploredGridColor(wx, wz)
                if (showChunkGrid && (isChunkBorderZ || lx == 0)) {
                    argb = blendRgb(argb and 0xFFFFFF, 0x38BDF8, 0.22f) or (0xFF shl 24)
                }
                val rgb = argb or (0xFF shl 24)
                if (texelsPerBlock == 2) {
                    val py0 = (bz shl 1) * texSize + (bx shl 1)
                    val py1 = py0 + texSize
                    pixels[py0] = rgb
                    pixels[py0 + 1] = rgb
                    pixels[py1] = rgb
                    pixels[py1 + 1] = rgb
                } else {
                    pixels[bz * texSize + bx] = rgb
                }
            }
        }

        val built = MinimapAtlas(
            bitmap = PolyBitmap.fromAwt(img),
            originX = originX,
            originZ = originZ,
            spanBlocks = spanBlocks,
            isCave = useCave,
        )
        cachedAtlas = built
        atlasTileRev = tileRevision
        atlasRadius = radiusBlocks
        atlasChunkGrid = showChunkGrid
        return built
    }

    fun getRotatedMinimapBitmap(
        playerX: Double,
        playerZ: Double,
        yawDeg: Float,
        radiusBlocks: Int,
        sizePx: Int,
        showChunkGrid: Boolean,
    ): PolyBitmap? {
        if (!FrostMapConfig.enabled) return null
        val useCave = isCaveActive()
        val now = System.currentTimeMillis()
        val subX = (playerX * 8.0).roundToInt()
        val subZ = (playerZ * 8.0).roundToInt()
        val subYaw = (yawDeg * 4f).roundToInt()
        val key = "$subX:$subZ:$subYaw:$radiusBlocks:$sizePx:$showChunkGrid:$useCave:$tileRevision"
        if (key == rotatedLastKey && rotatedCacheBitmap != null) {
            return rotatedCacheBitmap
        }
        if (rotatedCacheBitmap != null && now - rotatedLastBuildMs < 8L) {
            return rotatedCacheBitmap
        }

        val img = rotatedAwtImage?.takeIf { it.width == sizePx && it.height == sizePx }
            ?: BufferedImage(sizePx, sizePx, BufferedImage.TYPE_INT_ARGB).also { rotatedAwtImage = it }
        val pixels = (img.raster.dataBuffer as DataBufferInt).data
        val sourceMap = if (useCave) caveChunks else surfaceChunks
        val half = sizePx / 2.0
        val blocksPerPx = (radiusBlocks * 2.0) / sizePx
        val basis = FrostMapProjection.rotatedBasis(yawDeg)
        val rightX = basis.rightX * blocksPerPx
        val rightZ = basis.rightZ * blocksPerPx
        val downX = basis.downX * blocksPerPx
        val downZ = basis.downZ * blocksPerPx

        for (py in 0 until sizePx) {
            val dy = (py + 0.5) - half
            val dyX = dy * downX
            val dyZ = dy * downZ
            val rowIdx = py * sizePx
            for (px in 0 until sizePx) {
                val dx = (px + 0.5) - half
                val worldX = playerX + dx * rightX + dyX
                val worldZ = playerZ + dx * rightZ + dyZ
                var rgb = sampleBilinearRgb(worldX, worldZ, sourceMap)
                if (showChunkGrid) {
                    val wx = floor(worldX).toInt()
                    val wz = floor(worldZ).toInt()
                    if (Math.floorMod(wx, CHUNK_SIZE) == 0 || Math.floorMod(wz, CHUNK_SIZE) == 0) {
                        rgb = blendRgb(rgb, 0x38BDF8, 0.22f)
                    }
                }
                pixels[rowIdx + px] = (0xFF shl 24) or (rgb and 0xFFFFFF)
            }
        }

        val bmp = PolyBitmap.fromAwt(img)
        rotatedCacheBitmap = bmp
        rotatedLastKey = key
        rotatedLastBuildMs = now
        return bmp
    }

    private fun sampleBilinearRgb(
        worldX: Double,
        worldZ: Double,
        sourceMap: ConcurrentHashMap<ChunkKey, CachedChunk>,
    ): Int {
        val shiftedX = worldX - 0.5
        val shiftedZ = worldZ - 0.5
        val x0 = floor(shiftedX).toInt()
        val z0 = floor(shiftedZ).toInt()
        val tx = (shiftedX - x0).toFloat()
        val tz = (shiftedZ - z0).toFloat()
        val c00 = sampleBlockArgb(x0, z0, sourceMap)
        val c10 = sampleBlockArgb(x0 + 1, z0, sourceMap)
        val c01 = sampleBlockArgb(x0, z0 + 1, sourceMap)
        val c11 = sampleBlockArgb(x0 + 1, z0 + 1, sourceMap)
        val top = blendRgb(c00 and 0xFFFFFF, c10 and 0xFFFFFF, tx)
        val bot = blendRgb(c01 and 0xFFFFFF, c11 and 0xFFFFFF, tx)
        return blendRgb(top, bot, tz)
    }

    fun renderFullMapTo(
        img: BufferedImage,
        centerX: Double,
        centerZ: Double,
        blocksPerPixel: Double,
        overrideLayerMode: Int = FrostMapConfig.caveMode,
        blocksPerPixelZ: Double = blocksPerPixel,
    ) {
        val sourceMap = if (isCaveActive(overrideLayerMode)) caveChunks else surfaceChunks
        val w = img.width
        val h = img.height
        val halfW = w / 2.0
        val halfH = h / 2.0
        for (py in 0 until h) {
            val wz = floor(centerZ + (py - halfH) * blocksPerPixelZ).toInt()
            val cz = Math.floorDiv(wz, CHUNK_SIZE)
            val lz = Math.floorMod(wz, CHUNK_SIZE)
            val rowOffset = lz shl 4
            for (px in 0 until w) {
                val wx = floor(centerX + (px - halfW) * blocksPerPixel).toInt()
                val cx = Math.floorDiv(wx, CHUNK_SIZE)
                val cached = sourceMap[ChunkKey(cx, cz)]
                val argb = if (cached != null) {
                    cached.colors[rowOffset or Math.floorMod(wx, CHUNK_SIZE)]
                } else {
                    unexploredGridColor(wx, wz)
                }
                img.setRGB(px, py, argb)
            }
        }
    }

    fun exploredChunkCount(cave: Boolean = false): Int = if (cave) caveChunks.size else surfaceChunks.size

    private fun sampleBlockArgb(
        wx: Int,
        wz: Int,
        sourceMap: ConcurrentHashMap<ChunkKey, CachedChunk>,
    ): Int {
        val cx = Math.floorDiv(wx, CHUNK_SIZE)
        val cz = Math.floorDiv(wz, CHUNK_SIZE)
        val cached = sourceMap[ChunkKey(cx, cz)] ?: return unexploredGridColor(wx, wz)
        val lx = Math.floorMod(wx, CHUNK_SIZE)
        val lz = Math.floorMod(wz, CHUNK_SIZE)
        return cached.colors[(lz shl 4) or lx]
    }

    private fun unexploredGridColor(wx: Int, wz: Int): Int {
        val isChunkBorder = Math.floorMod(wx, CHUNK_SIZE) == 0 || Math.floorMod(wz, CHUNK_SIZE) == 0
        return if (isChunkBorder) 0xFF0D1728.toInt() else 0xFF080F1D.toInt()
    }

    private fun trimMemoryCacheIfNeeded(playerCx: Int, playerCz: Int, caveLayer: Boolean) {
        val map = if (caveLayer) caveChunks else surfaceChunks
        if (map.size <= MAX_MEMORY_CHUNKS) return
        val entries = map.entries.sortedByDescending { (k, _) ->
            val dx = k.cx - playerCx
            val dz = k.cz - playerCz
            dx * dx + dz * dz
        }
        val toRemove = map.size - (MAX_MEMORY_CHUNKS * 3 / 4)
        for (i in 0 until toRemove.coerceAtMost(entries.size)) {
            map.remove(entries[i].key)
        }
    }

    fun flushPendingSave() {
        val worldId = activeWorldId ?: return
        val dim = activeDimension ?: return
        if (dirtyCount == 0 || surfaceChunks.isEmpty()) return
        val file = mapCacheFile(worldId, dim)
        val snapshot = surfaceChunks.entries.toList()
        runCatching {
            Files.createDirectories(file.parent)
            val tmp = file.resolveSibling("${file.fileName}.tmp")
            DataOutputStream(BufferedOutputStream(Files.newOutputStream(tmp))).use { out ->
                out.writeInt(FILE_MAGIC)
                out.writeInt(FILE_VERSION)
                out.writeInt(snapshot.size)
                for ((key, chunk) in snapshot) {
                    out.writeInt(key.cx)
                    out.writeInt(key.cz)
                    for (c in chunk.colors) out.writeInt(c)
                    for (h in chunk.heights) out.writeShort(h.toInt())
                    chunk.dirtyDisk = false
                }
            }
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
            dirtyCount = 0
            lastSaveMs = System.currentTimeMillis()
        }.onFailure { err ->
            LOGGER.warn("Failed to save Frost map cache to {}", file, err)
        }
    }

    private fun loadFromDisk(worldId: String, dim: String) {
        val file = mapCacheFile(worldId, dim)
        if (!Files.isRegularFile(file)) return
        runCatching {
            DataInputStream(BufferedInputStream(Files.newInputStream(file))).use { inp ->
                if (inp.readInt() != FILE_MAGIC) return
                if (inp.readInt() != FILE_VERSION) return
                val count = inp.readInt().coerceIn(0, MAX_MEMORY_CHUNKS)
                val now = System.currentTimeMillis() - 60_000L
                for (i in 0 until count) {
                    val cx = inp.readInt()
                    val cz = inp.readInt()
                    val colors = IntArray(CHUNK_PIXELS) { inp.readInt() }
                    val heights = ShortArray(CHUNK_PIXELS) { inp.readShort() }
                    surfaceChunks[ChunkKey(cx, cz)] = CachedChunk(colors, heights, now, dirtyDisk = false)
                }
            }
        }.onFailure { err ->
            LOGGER.warn("Failed to read Frost map cache from {}", file, err)
        }
    }

    private fun mapCacheFile(worldId: String, dim: String): Path {
        val safeDim = FrostWorldIdentity.sanitize(dim)
        return FrostWaypointStore.baseDirectory().resolve("maps").resolve(worldId).resolve("$safeDim.fmap")
    }
}
//?}
