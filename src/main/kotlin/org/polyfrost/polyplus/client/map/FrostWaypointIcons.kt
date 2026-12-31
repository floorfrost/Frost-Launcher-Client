package org.polyfrost.polyplus.client.map

//? if > 1.8.9 {
import java.util.Locale

data class FrostWaypointIconSpec(
    val id: String,
    val label: String,
    val pattern: Array<String>,
)

class FrostWaypointGlyphRects(
    val ink: IntArray,
    val fill: IntArray,
)

object FrostWaypointIcons {
    const val GLYPH_GRID = 9
    const val PADDED_GRID = GLYPH_GRID + 2
    const val DEFAULT_ID = "pin"

    val PRESETS: List<FrostWaypointIconSpec> = listOf(
        FrostWaypointIconSpec(
            id = "pin",
            label = "Pin",
            pattern = arrayOf(
                "....#....",
                "...###...",
                "..#####..",
                ".#######.",
                "#########",
                ".#######.",
                "..#####..",
                "...###...",
                "....#....",
            ),
        ),
        FrostWaypointIconSpec(
            id = "home",
            label = "Home",
            pattern = arrayOf(
                "....#....",
                "...###...",
                "..#####..",
                ".#######.",
                "#########",
                ".#######.",
                ".##...##.",
                ".##...##.",
                ".##...##.",
            ),
        ),
        FrostWaypointIconSpec(
            id = "star",
            label = "Star",
            pattern = arrayOf(
                "....#....",
                "....#....",
                "...###...",
                "#########",
                ".#######.",
                "..#####..",
                ".###.###.",
                ".##...##.",
                "#.......#",
            ),
        ),
        FrostWaypointIconSpec(
            id = "mine",
            label = "Mine",
            pattern = arrayOf(
                ".######..",
                "########.",
                "##...###.",
                "....###..",
                "...###...",
                "..###....",
                ".###.....",
                "###......",
                "##.......",
            ),
        ),
        FrostWaypointIconSpec(
            id = "chest",
            label = "Loot",
            pattern = arrayOf(
                ".........",
                ".#######.",
                "#########",
                "###.#.###",
                "#########",
                "#########",
                "#########",
                ".#######.",
                ".........",
            ),
        ),
        FrostWaypointIconSpec(
            id = "flag",
            label = "Flag",
            pattern = arrayOf(
                ".##......",
                ".#######.",
                ".########",
                ".#######.",
                ".######..",
                ".##......",
                ".##......",
                ".##......",
                ".##......",
            ),
        ),
        FrostWaypointIconSpec(
            id = "sword",
            label = "Sword",
            pattern = arrayOf(
                ".......##",
                "......###",
                ".....###.",
                ".##.###..",
                "..####...",
                "..####...",
                ".##.###..",
                "##....##.",
                ".........",
            ),
        ),
        FrostWaypointIconSpec(
            id = "skull",
            label = "Danger",
            pattern = arrayOf(
                "..#####..",
                ".#######.",
                "#########",
                "###.#.###",
                "#########",
                ".#######.",
                "..#####..",
                "..#.#.#..",
                ".........",
            ),
        ),
        FrostWaypointIconSpec(
            id = "portal",
            label = "Portal",
            pattern = arrayOf(
                ".#######.",
                "#########",
                "##.....##",
                "##..#..##",
                "##.###.##",
                "##..#..##",
                "##.....##",
                "#########",
                ".#######.",
            ),
        ),
        FrostWaypointIconSpec(
            id = "heart",
            label = "Safe",
            pattern = arrayOf(
                ".........",
                ".##...##.",
                "####.####",
                "#########",
                "#########",
                ".#######.",
                "..#####..",
                "...###...",
                "....#....",
            ),
        ),
    )

    private val rectCache: Map<String, FrostWaypointGlyphRects> by lazy {
        PRESETS.associate { it.id to buildGlyphRects(it.pattern) }
    }

    fun normalize(raw: String?): String {
        val id = raw?.trim()?.lowercase(Locale.ROOT) ?: return DEFAULT_ID
        return if (rectCache.containsKey(id)) id else DEFAULT_ID
    }

    fun specFor(raw: String?): FrostWaypointIconSpec {
        val norm = normalize(raw)
        return PRESETS.firstOrNull { it.id == norm } ?: PRESETS.first()
    }

    fun glyphRects(raw: String?): FrostWaypointGlyphRects =
        rectCache[normalize(raw)] ?: rectCache.getValue(DEFAULT_ID)

    private fun buildGlyphRects(rows: Array<String>): FrostWaypointGlyphRects {
        val n = PADDED_GRID
        fun filled(x: Int, y: Int): Boolean {
            if (x < 1 || y < 1 || x > n - 2 || y > n - 2) return false
            return rows[y - 1][x - 1] == '#'
        }
        fun outlined(x: Int, y: Int): Boolean {
            if (filled(x, y)) return false
            for (dy in -1..1) {
                for (dx in -1..1) {
                    if (filled(x + dx, y + dy)) return true
                }
            }
            return false
        }
        return FrostWaypointGlyphRects(mergeRects(n, ::outlined), mergeRects(n, ::filled))
    }

    private fun mergeRects(n: Int, inside: (Int, Int) -> Boolean): IntArray {
        val out = ArrayList<IntArray>()
        var open = HashMap<Long, IntArray>()
        for (y in 0 until n) {
            val next = HashMap<Long, IntArray>()
            var x = 0
            while (x < n) {
                if (!inside(x, y)) {
                    x++
                    continue
                }
                val start = x
                while (x < n && inside(x, y)) x++
                val key = (start.toLong() shl 32) or x.toLong()
                next[key] = open[key]?.also { it[3] = y + 1 } ?: intArrayOf(start, y, x, y + 1).also(out::add)
            }
            open = next
        }
        val flat = IntArray(out.size * 4)
        for (i in out.indices) {
            val r = out[i]
            val base = i * 4
            flat[base] = r[0]
            flat[base + 1] = r[1]
            flat[base + 2] = r[2]
            flat[base + 3] = r[3]
        }
        return flat
    }
}
//?}
