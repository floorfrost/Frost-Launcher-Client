package org.polyfrost.polyplus.client.map

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Pure math transforms for Frost Client's top-down world map and minimap.
 *
 * World axes in Minecraft: +X = East, -X = West, +Z = South, -Z = North.
 * Minecraft yaw (deg): 0 = South (+Z), 90 = West (-X), +-180 = North (-Z), -90 = East (+X).
 * Screen axes: +x = Right, +y = Down (-y is Up / forward when rotated).
 */
object FrostMapProjection {
    data class Vec2d(val x: Double, val y: Double)
    data class Vec2f(val x: Float, val y: Float)

    /** Orthonormal basis mapping rotated screen (+right, +down) into world (X, Z). */
    data class Basis(
        val rightX: Double,
        val rightZ: Double,
        val downX: Double,
        val downZ: Double,
    )

    fun playerForwardWorld(yawDeg: Float): Vec2d {
        val rad = Math.toRadians(yawDeg.toDouble())
        return Vec2d(-sin(rad), cos(rad))
    }

    fun playerRightWorld(yawDeg: Float): Vec2d {
        val rad = Math.toRadians(yawDeg.toDouble())
        return Vec2d(-cos(rad), -sin(rad))
    }

    fun rotatedBasis(yawDeg: Float): Basis {
        val rad = Math.toRadians(yawDeg.toDouble())
        val cosY = cos(rad)
        val sinY = sin(rad)
        // Right = (-cos(yaw), -sin(yaw)), ScreenDown (-Forward) = (+sin(yaw), -cos(yaw))
        return Basis(
            rightX = -cosY,
            rightZ = -sinY,
            downX = sinY,
            downZ = -cosY,
        )
    }

    fun rotatedScreenDeltaToWorldDelta(
        screenDxBlocks: Double,
        screenDyBlocks: Double,
        yawDeg: Float,
    ): Vec2d {
        val basis = rotatedBasis(yawDeg)
        return Vec2d(
            x = screenDxBlocks * basis.rightX + screenDyBlocks * basis.downX,
            y = screenDxBlocks * basis.rightZ + screenDyBlocks * basis.downZ,
        )
    }

    fun worldDeltaToMinimapDelta(
        worldDx: Double,
        worldDz: Double,
        yawDeg: Float,
        rotateWithPlayer: Boolean,
    ): Vec2d {
        if (!rotateWithPlayer) {
            return Vec2d(worldDx, worldDz)
        }
        val basis = rotatedBasis(yawDeg)
        return Vec2d(
            x = worldDx * basis.rightX + worldDz * basis.rightZ,
            y = worldDx * basis.downX + worldDz * basis.downZ,
        )
    }

    fun compassNorthAngleRad(yawDeg: Float, rotateWithPlayer: Boolean): Double {
        if (!rotateWithPlayer) return -PI / 2.0
        val northOnScreen = worldDeltaToMinimapDelta(0.0, -1.0, yawDeg, rotateWithPlayer = true)
        return atan2(northOnScreen.y, northOnScreen.x)
    }

    fun playerArrowAngleRad(yawDeg: Float, rotateWithPlayer: Boolean): Double {
        if (rotateWithPlayer) return -PI / 2.0
        val forward = playerForwardWorld(yawDeg)
        return atan2(forward.y, forward.x)
    }

    fun clampMinimapMarkerOffset(
        screenOffset: Vec2d,
        radiusBlocks: Float,
        halfMapPx: Float,
        maxEdgePx: Float,
        circular: Boolean,
    ): Vec2f {
        val pxPerBlock = halfMapPx / radiusBlocks.coerceAtLeast(1f)
        var ox = (screenOffset.x * pxPerBlock).toFloat()
        var oy = (screenOffset.y * pxPerBlock).toFloat()
        val limit = maxEdgePx.coerceAtLeast(4f)
        if (circular) {
            val dist = hypot(ox, oy)
            if (dist > limit) {
                val scale = limit / dist
                ox *= scale
                oy *= scale
            }
        } else {
            val maxAxis = maxOf(abs(ox), abs(oy))
            if (maxAxis > limit) {
                val scale = limit / maxAxis
                ox *= scale
                oy *= scale
            }
        }
        return Vec2f(ox, oy)
    }
}
