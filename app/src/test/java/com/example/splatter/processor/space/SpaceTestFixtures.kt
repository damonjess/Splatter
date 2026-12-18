package com.example.splatter.processor.space

import com.example.splatter.processor.CameraPose
import com.example.splatter.processor.mesh.TriangleMesh
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin

/** Synthetic room geometry shared by the Space JVM tests. */
object SpaceTestFixtures {

    /**
     * ARCore-compatible pipeline camera pose (x right, y down, z forward) with
     * the camera at [x],[y],[z]. [yawDeg] turns around world +Y from -Z
     * toward +X; [pitchDeg] is positive looking up.
     */
    fun pipelinePose(x: Float, y: Float, z: Float, yawDeg: Float, pitchDeg: Float): FloatArray {
        val yaw = Math.toRadians(yawDeg.toDouble())
        val pitch = Math.toRadians(pitchDeg.toDouble())
        val sy = sin(yaw).toFloat(); val cy = cos(yaw).toFloat()
        val sp = sin(pitch).toFloat(); val cp = cos(pitch).toFloat()
        // ARCore camera forward (where -Z points).
        val fx = sy * cp
        val fy = sp
        val fz = -cy * cp
        // Right = forward x worldUp, normalised.
        var rx = cy
        var ry = 0f
        var rz = sy
        // Up = right x forward.
        val ux = ry * fz - rz * fy
        val uy = rz * fx - rx * fz
        val uz = rx * fy - ry * fx
        val raw = floatArrayOf(
            rx, ry, rz, 0f,
            ux, uy, uz, 0f,
            -fx, -fy, -fz, 0f,
            x, y, z, 1f
        )
        return CameraPose.toPipelineSpace(raw)
    }

    private interface RayWorld {
        /** Returns camera-space z depth (t) for a ray, or null. */
        fun hit(ox: Float, oy: Float, oz: Float, dx: Float, dy: Float, dz: Float, maxDepth: Float): Float?
    }

    private class PlaneHit(val axis: Int, val value: Float, val valid: (Float, Float, Float) -> Boolean)

    private class PlaneWorld(private val planes: List<PlaneHit>) : RayWorld {
        override fun hit(
            ox: Float, oy: Float, oz: Float,
            dx: Float, dy: Float, dz: Float,
            maxDepth: Float
        ): Float? {
            var best = Float.MAX_VALUE
            for (p in planes) {
                val o = when (p.axis) { 0 -> ox; 1 -> oy; else -> oz }
                val d = when (p.axis) { 0 -> dx; 1 -> dy; else -> dz }
                if (abs(d) < 1e-7f) continue
                val t = (p.value - o) / d
                if (t <= 0.02f || t >= best || t > maxDepth) continue
                val hx = ox + dx * t
                val hy = oy + dy * t
                val hz = oz + dz * t
                if (p.valid(hx, hy, hz)) best = t
            }
            return if (best == Float.MAX_VALUE) null else best
        }
    }

    private fun boxWorld(
        xMin: Float, xMax: Float, zMin: Float, zMax: Float, yMin: Float, yMax: Float
    ): RayWorld = PlaneWorld(
        listOf(
            PlaneHit(1, yMin) { x, _, z -> x in xMin..xMax && z in zMin..zMax },
            PlaneHit(1, yMax) { x, _, z -> x in xMin..xMax && z in zMin..zMax },
            PlaneHit(0, xMin) { _, y, z -> y in yMin..yMax && z in zMin..zMax },
            PlaneHit(0, xMax) { _, y, z -> y in yMin..yMax && z in zMin..zMax },
            PlaneHit(2, zMin) { x, y, _ -> y in yMin..yMax && x in xMin..xMax },
            PlaneHit(2, zMax) { x, y, _ -> y in yMin..yMax && x in xMin..xMax }
        )
    )

    private fun twoRoomWorld(
        xMin: Float, xMax: Float, zMin: Float, zMax: Float,
        yMin: Float, yMax: Float, doorCenterZ: Float, doorWidth: Float, doorHeight: Float
    ): RayWorld {
        val half = doorWidth * 0.5f
        val inDoor = { z: Float -> abs(z - doorCenterZ) <= half }
        return PlaneWorld(
            listOf(
                PlaneHit(1, yMin) { x, _, z -> x in xMin..xMax && z in zMin..zMax },
                PlaneHit(1, yMax) { x, _, z -> x in xMin..xMax && z in zMin..zMax },
                PlaneHit(0, xMin) { _, y, z -> y in yMin..yMax && z in zMin..zMax },
                PlaneHit(0, xMax) { _, y, z -> y in yMin..yMax && z in zMin..zMax },
                PlaneHit(2, zMin) { x, y, _ -> y in yMin..yMax && x in xMin..xMax },
                PlaneHit(2, zMax) { x, y, _ -> y in yMin..yMax && x in xMin..xMax },
                // Shared wall at x = 0: solid outside the door, solid above the door.
                PlaneHit(0, 0f) { _, y, z -> !inDoor(z) || y > doorHeight }
            )
        )
    }

    /** 3.6 x 3.6 m room with a 2.25 m tall wardrobe attached to the left wall. */
    private fun furnishedRoomWorld(): RayWorld {
        val x0 = -1.8f; val x1 = 1.8f
        val z0 = -1.8f; val z1 = 1.8f
        val y0 = 0f; val y1 = 2.4f
        val wx0 = -1.8f; val wx1 = 0.8f
        val wz0 = -0.3f; val wz1 = 0.3f
        val wy1 = 2.25f
        return PlaneWorld(
            listOf(
                PlaneHit(1, y0) { x, _, z -> x in x0..x1 && z in z0..z1 },
                PlaneHit(1, y1) { x, _, z -> x in x0..x1 && z in z0..z1 },
                PlaneHit(0, x0) { _, y, z -> y in y0..y1 && z in z0..z1 },
                PlaneHit(0, x1) { _, y, z -> y in y0..y1 && z in z0..z1 },
                PlaneHit(2, z0) { x, y, _ -> y in y0..y1 && x in x0..x1 },
                PlaneHit(2, z1) { x, y, _ -> y in y0..y1 && x in x0..x1 },
                // Solid wardrobe: top and three exposed sides.
                PlaneHit(1, wy1) { x, _, z -> x in wx0..wx1 && z in wz0..wz1 },
                PlaneHit(0, wx1) { _, y, z -> y in y0..wy1 && z in wz0..wz1 },
                PlaneHit(2, wz0) { x, y, _ -> y in y0..wy1 && x in wx0..wx1 },
                PlaneHit(2, wz1) { x, y, _ -> y in y0..wy1 && x in wx0..wx1 }
            )
        )
    }

    private fun sampleForWorld(
        world: RayWorld,
        camX: Float, camY: Float, camZ: Float,
        yawDeg: Float, pitchDeg: Float,
        timestampMs: Long,
        floorYHint: Float?,
        ceilingYHint: Float?,
        width: Int = 80,
        height: Int = 60,
        fx: Float = 52f,
        fy: Float = 52f,
        step: Int = 2
    ): SpaceDepthSample {
        val pose = pipelinePose(camX, camY, camZ, yawDeg, pitchDeg)
        val cx = (width - 1) * 0.5f
        val cy = (height - 1) * 0.5f
        val depth = ShortArray(width * height)
        var valid = 0
        for (v in 0 until height) {
            for (u in 0 until width) {
                val rx = (u - cx) / fx
                val ry = (v - cy) / fy
                // Pipeline ray (rx, ry, 1) rotated into world space.
                val dx = pose[0] * rx + pose[4] * ry + pose[8]
                val dy = pose[1] * rx + pose[5] * ry + pose[9]
                val dz = pose[2] * rx + pose[6] * ry + pose[10]
                val t = world.hit(camX, camY, camZ, dx, dy, dz, 9f)
                if (t != null && t in 0.2f..8.5f) {
                    depth[v * width + u] = (t * 1000f).roundToInt().coerceIn(1, 65535).toShort()
                    valid++
                }
            }
        }
        val validPct = if (depth.isEmpty()) 0 else valid * 100 / depth.size
        return SpaceDepthSample(
            timestampMs = timestampMs,
            depthMm = depth,
            width = width,
            height = height,
            posePipeline = pose,
            fx = fx, fy = fy, cx = cx, cy = cy,
            cameraX = camX, cameraY = camY, cameraZ = camZ,
            floorYHint = floorYHint,
            ceilingYHint = ceilingYHint,
            depthConfidencePercent = 86,
            validDepthPercent = validPct,
            sampleStep = step
        )
    }

    /** One 4 x 3 x 2.4 m room with floor at y=0. */
    fun boxRoomSample(
        camX: Float, camY: Float, camZ: Float,
        yawDeg: Float, pitchDeg: Float,
        timestampMs: Long,
        floorYHint: Float? = 0f,
        ceilingYHint: Float? = 2.4f
    ): SpaceDepthSample {
        val world = boxWorld(-2f, 2f, -1.5f, 1.5f, 0f, 2.4f)
        return sampleForWorld(world, camX, camY, camZ, yawDeg, pitchDeg, timestampMs, floorYHint, ceilingYHint)
    }

    /** One 3.6 x 3.6 x 2.4 m room with a near-spanning 2.25 m tall wardrobe. */
    fun furnishedRoomSample(
        camX: Float, camY: Float, camZ: Float,
        yawDeg: Float, pitchDeg: Float,
        timestampMs: Long,
        floorYHint: Float? = 0f,
        ceilingYHint: Float? = 2.4f
    ): SpaceDepthSample {
        val world = furnishedRoomWorld()
        return sampleForWorld(world, camX, camY, camZ, yawDeg, pitchDeg, timestampMs, floorYHint, ceilingYHint)
    }

    /**
     * Two 4 x 4 x 2.4 m rooms joined by a 1.0 m wide open doorway at x=0,
     * z from -0.5 to 0.5.
     */
    fun twoRoomSample(
        camX: Float, camY: Float, camZ: Float,
        yawDeg: Float, pitchDeg: Float,
        timestampMs: Long,
        floorYHint: Float? = 0f,
        ceilingYHint: Float? = 2.4f
    ): SpaceDepthSample {
        val world = twoRoomWorld(-4f, 4f, -2f, 2f, 0f, 2.4f, 0f, 1.0f, 2.1f)
        return sampleForWorld(world, camX, camY, camZ, yawDeg, pitchDeg, timestampMs, floorYHint, ceilingYHint)
    }

    // ---- synthetic meshes for the layout builder ----

    private class MeshAcc {
        val pos = ArrayList<Float>()
        val col = ArrayList<Float>()
        val tri = ArrayList<Int>()

        fun vertex(x: Float, y: Float, z: Float): Int {
            val index = pos.size / 3
            pos.add(x); pos.add(y); pos.add(z)
            col.add(0.7f); col.add(0.7f); col.add(0.7f)
            return index
        }

        fun quad(a: Int, b: Int, c: Int, d: Int) {
            tri.add(a); tri.add(b); tri.add(c)
            tri.add(a); tri.add(c); tri.add(d)
        }

        /** Upward-facing floor quad over [x0,x1] x [z0,z1]. */
        fun floorQuad(x0: Float, x1: Float, z0: Float, z1: Float, y: Float) {
            val a = vertex(x0, y, z0)
            val b = vertex(x0, y, z1)
            val c = vertex(x1, y, z1)
            val d = vertex(x1, y, z0)
            quad(a, b, c, d)
        }

        /** Downward-facing ceiling quad. */
        fun ceilingQuad(x0: Float, x1: Float, z0: Float, z1: Float, y: Float) {
            val a = vertex(x0, y, z0)
            val b = vertex(x1, y, z0)
            val c = vertex(x1, y, z1)
            val d = vertex(x0, y, z1)
            quad(a, b, c, d)
        }

        /** Vertical wall between two ground points, split into height steps. */
        fun wall(
            x0: Float, z0: Float, x1: Float, z1: Float,
            y0: Float, y1: Float, step: Float = 0.3f
        ) {
            val len = kotlin.math.hypot((x1 - x0).toDouble(), (z1 - z0).toDouble()).toFloat()
            val along = maxOf(1, ceil(len / 0.25f).toInt())
            val up = maxOf(1, ceil((y1 - y0) / step).toInt())
            for (i in 0 until along) {
                val t0 = i.toFloat() / along
                val t1 = (i + 1).toFloat() / along
                val ax = x0 + (x1 - x0) * t0; val az = z0 + (z1 - z0) * t0
                val bx = x0 + (x1 - x0) * t1; val bz = z0 + (z1 - z0) * t1
                for (j in 0 until up) {
                    val ya = y0 + (y1 - y0) * j / up
                    val yb = y0 + (y1 - y0) * (j + 1) / up
                    val a = vertex(ax, ya, az)
                    val b = vertex(bx, ya, bz)
                    val c = vertex(bx, yb, bz)
                    val d = vertex(ax, yb, az)
                    quad(a, b, c, d)
                }
            }
        }

        fun build(): TriangleMesh {
            val mesh = TriangleMesh(pos.toFloatArray(), col.toFloatArray(), tri.toIntArray())
            mesh.computeNormals()
            return mesh
        }
    }

    private fun addFloorGrid(acc: MeshAcc, x0: Float, x1: Float, z0: Float, z1: Float, y: Float, step: Float = 0.2f) {
        val nx = maxOf(1, ceil((x1 - x0) / step).toInt())
        val nz = maxOf(1, ceil((z1 - z0) / step).toInt())
        for (ix in 0 until nx) {
            val ax = x0 + (x1 - x0) * ix / nx
            val bx = x0 + (x1 - x0) * (ix + 1) / nx
            for (iz in 0 until nz) {
                val az = z0 + (z1 - z0) * iz / nz
                val bz = z0 + (z1 - z0) * (iz + 1) / nz
                acc.floorQuad(ax, bx, az, bz, y)
            }
        }
    }

    private fun addCeilingGrid(acc: MeshAcc, x0: Float, x1: Float, z0: Float, z1: Float, y: Float, step: Float = 0.25f) {
        val nx = maxOf(1, ceil((x1 - x0) / step).toInt())
        val nz = maxOf(1, ceil((z1 - z0) / step).toInt())
        for (ix in 0 until nx) {
            val ax = x0 + (x1 - x0) * ix / nx
            val bx = x0 + (x1 - x0) * (ix + 1) / nx
            for (iz in 0 until nz) {
                val az = z0 + (z1 - z0) * iz / nz
                val bz = z0 + (z1 - z0) * (iz + 1) / nz
                acc.ceilingQuad(ax, bx, az, bz, y)
            }
        }
    }

    private fun addBoxWalls(acc: MeshAcc, xMin: Float, xMax: Float, zMin: Float, zMax: Float, y0: Float, y1: Float) {
        acc.wall(xMin, zMin, xMin, zMax, y0, y1)
        acc.wall(xMax, zMin, xMax, zMax, y0, y1)
        acc.wall(xMin, zMin, xMax, zMin, y0, y1)
        acc.wall(xMin, zMax, xMax, zMax, y0, y1)
    }

    /** Full box room: floor, ceiling and four walls. */
    fun boxRoomMesh(
        xMin: Float = -2f, xMax: Float = 2f,
        zMin: Float = -1.5f, zMax: Float = 1.5f,
        floorY: Float = 0f, ceilingY: Float = 2.4f,
        includeCeiling: Boolean = true
    ): TriangleMesh {
        val acc = MeshAcc()
        addFloorGrid(acc, xMin, xMax, zMin, zMax, floorY)
        if (includeCeiling) addCeilingGrid(acc, xMin, xMax, zMin, zMax, ceilingY)
        addBoxWalls(acc, xMin, xMax, zMin, zMax, floorY, ceilingY)
        return acc.build()
    }

    /** L-shaped open room made from two joined rectangles, no divider wall. */
    fun lShapedRoomMesh(): TriangleMesh {
        val acc = MeshAcc()
        val floorY = 0f; val ceilY = 2.4f
        // Rectangle A: x 0..3, z -2..0.5. Rectangle B: x 0..1.5, z 0.5..2.
        addFloorGrid(acc, 0f, 3f, -2f, 0.5f, floorY)
        addFloorGrid(acc, 0f, 1.5f, 0.5f, 2f, floorY)
        addCeilingGrid(acc, 0f, 3f, -2f, 0.5f, ceilY)
        addCeilingGrid(acc, 0f, 1.5f, 0.5f, 2f, ceilY)
        // Outer perimeter of the L.
        acc.wall(0f, -2f, 3f, -2f, floorY, ceilY)
        acc.wall(3f, -2f, 3f, 0.5f, floorY, ceilY)
        acc.wall(3f, 0.5f, 1.5f, 0.5f, floorY, ceilY)
        acc.wall(1.5f, 0.5f, 1.5f, 2f, floorY, ceilY)
        acc.wall(1.5f, 2f, 0f, 2f, floorY, ceilY)
        acc.wall(0f, 2f, 0f, -2f, floorY, ceilY)
        return acc.build()
    }

    /**
     * Two 4 x 4 x 2.4 m rooms with a 1.0 m doorway at x=0, z -0.5..0.5.
     * Floor and ceiling are missing under the shared wall except in the
     * doorway, like real depth captures.
     */
    fun twoRoomMesh(): TriangleMesh {
        val acc = MeshAcc()
        val floorY = 0f; val ceilY = 2.4f
        // Room floors, leaving a 0.2 m strip for the shared wall.
        addFloorGrid(acc, -4f, -0.1f, -2f, 2f, floorY)
        addFloorGrid(acc, 0.1f, 4f, -2f, 2f, floorY)
        // Doorway floor strip.
        addFloorGrid(acc, -0.1f, 0.1f, -0.5f, 0.5f, floorY, step = 0.1f)
        // Ceilings (same footprint as the floor so ceiling height is detected).
        addCeilingGrid(acc, -4f, -0.1f, -2f, 2f, ceilY)
        addCeilingGrid(acc, 0.1f, 4f, -2f, 2f, ceilY)
        addCeilingGrid(acc, -0.1f, 0.1f, -0.5f, 0.5f, ceilY, step = 0.1f)
        // Exterior walls.
        addBoxWalls(acc, -4f, 4f, -2f, 2f, floorY, ceilY)
        // Shared wall x = 0 with a 1.0 m open doorway, plus a header above it.
        acc.wall(0f, -2f, 0f, -0.5f, floorY, ceilY)
        acc.wall(0f, 0.5f, 0f, 2f, floorY, ceilY)
        acc.wall(0f, -0.5f, 0f, 0.5f, 2.1f, ceilY)
        return acc.build()
    }

    /**
     * Two rooms with a 1.0 m doorway, but the wall header above the doorway
     * was not captured. The remaining tall wall on both sides still proves
     * that the rooms are separate.
     */
    fun twoRoomWithoutHeaderMesh(): TriangleMesh {
        val acc = MeshAcc()
        val floorY = 0f; val ceilY = 2.4f
        addFloorGrid(acc, -4f, -0.1f, -2f, 2f, floorY)
        addFloorGrid(acc, 0.1f, 4f, -2f, 2f, floorY)
        addFloorGrid(acc, -0.1f, 0.1f, -0.5f, 0.5f, floorY, step = 0.1f)
        addCeilingGrid(acc, -4f, -0.1f, -2f, 2f, ceilY)
        addCeilingGrid(acc, 0.1f, 4f, -2f, 2f, ceilY)
        addCeilingGrid(acc, -0.1f, 0.1f, -0.5f, 0.5f, ceilY, step = 0.1f)
        addBoxWalls(acc, -4f, 4f, -2f, 2f, floorY, ceilY)
        acc.wall(0f, -2f, 0f, -0.5f, floorY, ceilY)
        acc.wall(0f, 0.5f, 0f, 2f, floorY, ceilY)
        return acc.build()
    }

    private data class Cutout(val x0: Float, val x1: Float, val z0: Float, val z1: Float)

    private fun addFloorWithCutouts(
        acc: MeshAcc,
        x0: Float, x1: Float, z0: Float, z1: Float, y: Float,
        cutouts: List<Cutout> = emptyList(),
        step: Float = 0.2f
    ) {
        val nx = maxOf(1, ceil((x1 - x0) / step).toInt())
        val nz = maxOf(1, ceil((z1 - z0) / step).toInt())
        for (ix in 0 until nx) {
            val ax = x0 + (x1 - x0) * ix / nx
            val bx = x0 + (x1 - x0) * (ix + 1) / nx
            for (iz in 0 until nz) {
                val az = z0 + (z1 - z0) * iz / nz
                val bz = z0 + (z1 - z0) * (iz + 1) / nz
                val mx = (ax + bx) * 0.5f
                val mz = (az + bz) * 0.5f
                if (cutouts.any { mx in it.x0..it.x1 && mz in it.z0..it.z1 }) continue
                acc.floorQuad(ax, bx, az, bz, y)
            }
        }
    }

    /** Closed furniture box: four vertical sides plus a top, with no floor underneath. */
    private fun addFurnitureBox(
        acc: MeshAcc,
        x0: Float, x1: Float, z0: Float, z1: Float, y0: Float, y1: Float
    ) {
        acc.wall(x0, z0, x0, z1, y0, y1)
        acc.wall(x1, z0, x1, z1, y0, y1)
        acc.wall(x0, z0, x1, z0, y0, y1)
        acc.wall(x0, z1, x1, z1, y0, y1)
        acc.floorQuad(x0, x1, z0, z1, y1)
    }

    private fun addWallWithGaps(
        acc: MeshAcc,
        x0: Float, z0: Float, x1: Float, z1: Float,
        y0: Float, y1: Float,
        gaps: List<ClosedFloatingPointRange<Float>> = emptyList(),
        headerY: Float? = null
    ) {
        val len = kotlin.math.hypot((x1 - x0).toDouble(), (z1 - z0).toDouble()).toFloat()
        if (len <= 1e-5f) return
        val dx = (x1 - x0) / len
        val dz = (z1 - z0) / len
        var cursor = 0f
        val sorted = gaps.sortedBy { it.start }
        for (gap in sorted) {
            val start = gap.start.coerceIn(0f, len)
            val end = gap.endInclusive.coerceIn(0f, len)
            if (start > cursor + 1e-4f) {
                acc.wall(
                    x0 + dx * cursor, z0 + dz * cursor,
                    x0 + dx * start, z0 + dz * start,
                    y0, y1
                )
            }
            if (headerY != null && end > start) {
                acc.wall(
                    x0 + dx * start, z0 + dz * start,
                    x0 + dx * end, z0 + dz * end,
                    headerY, y1
                )
            }
            cursor = maxOf(cursor, end)
        }
        if (cursor < len - 1e-4f) {
            acc.wall(
                x0 + dx * cursor, z0 + dz * cursor,
                x1, z1, y0, y1
            )
        }
    }

    /**
     * One open rectangular room with several pieces of furniture, including a
     * large wardrobe, a sofa, a table and a bed. Floor tiles under the solid
     * furniture are missing, as they are in a real depth capture.
     */
    fun furnishedRoomMesh(): TriangleMesh {
        val acc = MeshAcc()
        val x0 = -2.6f; val x1 = 2.6f
        val z0 = -2.2f; val z1 = 2.2f
        val floorY = 0f; val ceilY = 2.4f
        val furniture = listOf(
            // Wardrobe along the left wall, leaving a narrow gap to the right wall.
            Cutout(-2.6f, 0.7f, -0.35f, 0.35f),
            // Bed against the right wall in the upper half.
            Cutout(0.6f, 2.6f, 0.65f, 2.15f),
            // Sofa against the lower wall.
            Cutout(-1.9f, 0.7f, -2.2f, -1.4f),
            // Dining table in the lower half.
            Cutout(-0.7f, 0.5f, -1.1f, -0.2f)
        )
        addFloorWithCutouts(acc, x0, x1, z0, z1, floorY, cutouts = furniture)
        addCeilingGrid(acc, x0, x1, z0, z1, ceilY)
        addBoxWalls(acc, x0, x1, z0, z1, floorY, ceilY)
        // Wardrobe (tall, solid).
        addFurnitureBox(acc, -2.6f, 0.7f, -0.35f, 0.35f, floorY, 2.05f)
        // Bed (low horizontal top).
        addFurnitureBox(acc, 0.6f, 2.6f, 0.65f, 2.15f, floorY, 0.55f)
        // Sofa.
        addFurnitureBox(acc, -1.9f, 0.7f, -2.2f, -1.4f, floorY, 0.85f)
        // Dining table with a top below the object height band.
        addFurnitureBox(acc, -0.7f, 0.5f, -1.1f, -0.2f, floorY, 0.76f)
        return acc.build()
    }

    /**
     * One open room with missing floor strips and damaged or noisy walls.
     * The gaps and noise are capture artefacts, not room dividers.
     */
    fun noisyMissingDataRoomMesh(): TriangleMesh {
        val acc = MeshAcc()
        val x0 = -2.5f; val x1 = 2.5f
        val z0 = -2.0f; val z1 = 2.0f
        val floorY = 0f; val ceilY = 2.4f
        // Missing floor strips run across the room, like low-texture or
        // reflective floor patches with no depth return.
        val holes = listOf(
            Cutout(0.75f, 1.25f, z0 - 0.1f, z1 + 0.1f),
            Cutout(x0 - 0.1f, x1 + 0.1f, -0.25f, 0.25f)
        )
        addFloorWithCutouts(acc, x0, x1, z0, z1, floorY, cutouts = holes)
        addCeilingGrid(acc, x0, x1, z0, z1, ceilY)
        // Outer walls with a few missing panels and noise gaps.
        addWallWithGaps(
            acc, x0, z0, x0, z1, floorY, ceilY,
            gaps = listOf(0.8f..1.15f, 2.7f..3.1f)
        )
        addWallWithGaps(
            acc, x1, z0, x1, z1, floorY, ceilY,
            gaps = listOf(1.6f..1.95f)
        )
        addWallWithGaps(
            acc, x0, z0, x1, z0, floorY, ceilY,
            gaps = listOf(1.2f..1.6f)
        )
        addWallWithGaps(
            acc, x0, z1, x1, z1, floorY, ceilY,
            gaps = listOf(2.0f..2.35f, 3.6f..3.9f)
        )
        // Noisy depth spikes: short vertical faces in the middle of the room
        // at heights that look like walls to a simple height filter.
        acc.wall(0.4f, -1.4f, 0.4f, -0.9f, floorY + 0.15f, 0.62f)
        acc.wall(0.4f, -1.4f, 0.4f, -0.9f, 1.3f, 1.55f)
        acc.wall(-1.6f, 0.8f, -1.1f, 0.8f, 0.95f, 1.25f)
        acc.wall(1.5f, 0.8f, 1.5f, 1.2f, 0.15f, 0.5f)
        acc.wall(1.5f, 1.05f, 1.5f, 1.35f, 1.2f, 1.5f)
        // A short hanging depth island high above the floor (not a wall).
        addFurnitureBox(acc, 1.4f, 1.75f, -1.4f, -1.05f, 1.55f, 1.75f)
        return acc.build()
    }

    /** One open L-shaped room with a 1.0 m neck, no doorway header. */
    fun narrowWingRoomMesh(): TriangleMesh {
        val acc = MeshAcc()
        val floorY = 0f; val ceilY = 2.4f
        // Main rectangle x -2.2..2.2, z -2.0..0.6; wing x -1.6..-0.6, z 0.6..2.8.
        addFloorGrid(acc, -2.2f, 2.2f, -2.0f, 0.6f, floorY)
        addFloorGrid(acc, -1.6f, -0.6f, 0.6f, 2.8f, floorY)
        addCeilingGrid(acc, -2.2f, 2.2f, -2.0f, 0.6f, ceilY)
        addCeilingGrid(acc, -1.6f, -0.6f, 0.6f, 2.8f, ceilY)
        // Outline of the L polygon.
        acc.wall(-2.2f, -2.0f, 2.2f, -2.0f, floorY, ceilY)
        acc.wall(2.2f, -2.0f, 2.2f, 0.6f, floorY, ceilY)
        acc.wall(2.2f, 0.6f, -0.6f, 0.6f, floorY, ceilY)
        acc.wall(-0.6f, 0.6f, -0.6f, 2.8f, floorY, ceilY)
        acc.wall(-0.6f, 2.8f, -1.6f, 2.8f, floorY, ceilY)
        acc.wall(-1.6f, 2.8f, -1.6f, 0.6f, floorY, ceilY)
        acc.wall(-1.6f, 0.6f, -2.2f, 0.6f, floorY, ceilY)
        acc.wall(-2.2f, 0.6f, -2.2f, -2.0f, floorY, ceilY)
        return acc.build()
    }

    /**
     * One irregular open room made of two wide lobes joined by a 1.0 m neck.
     * There is no dividing wall or doorway header across the neck.
     */
    fun dumbbellRoomMesh(): TriangleMesh {
        val acc = MeshAcc()
        val floorY = 0f; val ceilY = 2.4f
        addFloorGrid(acc, -3.5f, -0.5f, -2f, 2f, floorY)
        addFloorGrid(acc, 0.5f, 3.5f, -2f, 2f, floorY)
        addFloorGrid(acc, -0.5f, 0.5f, -0.5f, 0.5f, floorY, step = 0.1f)
        addCeilingGrid(acc, -3.5f, -0.5f, -2f, 2f, ceilY)
        addCeilingGrid(acc, 0.5f, 3.5f, -2f, 2f, ceilY)
        addCeilingGrid(acc, -0.5f, 0.5f, -0.5f, 0.5f, ceilY, step = 0.1f)
        acc.wall(-3.5f, -2f, -0.5f, -2f, floorY, ceilY)
        acc.wall(-0.5f, -2f, -0.5f, -0.5f, floorY, ceilY)
        acc.wall(-0.5f, -0.5f, 0.5f, -0.5f, floorY, ceilY)
        acc.wall(0.5f, -0.5f, 0.5f, -2f, floorY, ceilY)
        acc.wall(0.5f, -2f, 3.5f, -2f, floorY, ceilY)
        acc.wall(3.5f, -2f, 3.5f, 2f, floorY, ceilY)
        acc.wall(3.5f, 2f, 0.5f, 2f, floorY, ceilY)
        acc.wall(0.5f, 2f, 0.5f, 0.5f, floorY, ceilY)
        acc.wall(0.5f, 0.5f, -0.5f, 0.5f, floorY, ceilY)
        acc.wall(-0.5f, 0.5f, -0.5f, 2f, floorY, ceilY)
        acc.wall(-0.5f, 2f, -3.5f, 2f, floorY, ceilY)
        acc.wall(-3.5f, 2f, -3.5f, -2f, floorY, ceilY)
        return acc.build()
    }

    /**
     * One room with a tall (2.25 m) wardrobe attached to the left wall. It
     * leaves a 1.0 m gap to the right wall, but it is furniture, not a wall.
     */
    fun nearSpanningWardrobeRoomMesh(): TriangleMesh {
        val acc = MeshAcc()
        val floorY = 0f; val ceilY = 2.4f
        val x0 = -1.8f; val x1 = 1.8f
        val z0 = -1.8f; val z1 = 1.8f
        addFloorWithCutouts(
            acc, x0, x1, z0, z1, floorY,
            cutouts = listOf(Cutout(x0, 0.8f, -0.3f, 0.3f))
        )
        addCeilingGrid(acc, x0, x1, z0, z1, ceilY)
        addBoxWalls(acc, x0, x1, z0, z1, floorY, ceilY)
        addFurnitureBox(acc, x0, 0.8f, -0.3f, 0.3f, floorY, 2.25f)
        return acc.build()
    }

    /** One room whose outer walls have three open doorways (no adjoining floors). */
    fun oneRoomMultipleDoorwaysMesh(): TriangleMesh {
        val acc = MeshAcc()
        val x0 = -2.5f; val x1 = 2.5f
        val z0 = -2.0f; val z1 = 2.0f
        val floorY = 0f; val ceilY = 2.4f
        addFloorGrid(acc, x0, x1, z0, z1, floorY)
        addCeilingGrid(acc, x0, x1, z0, z1, ceilY)
        // Three 0.9 m doorways on different walls, each with a header above.
        addWallWithGaps(acc, x0, z0, x1, z0, floorY, ceilY, gaps = listOf(2.0f..2.9f), headerY = 2.05f)
        addWallWithGaps(acc, x1, z0, x1, z1, floorY, ceilY, gaps = listOf(1.5f..2.4f), headerY = 2.05f)
        addWallWithGaps(acc, x0, z1, x1, z1, floorY, ceilY, gaps = listOf(1.1f..2.0f), headerY = 2.05f)
        acc.wall(x0, z0, x0, z1, floorY, ceilY)
        return acc.build()
    }

    /**
     * Two 4 x 4 m rooms joined by a 1.0 m doorway. The shared wall was only
     * captured to 1.85 m height (the top 0.55 m is missing), so the remaining
     * wall must still separate the rooms.
     */
    fun twoRoomLowSharedWallMesh(): TriangleMesh {
        val acc = MeshAcc()
        val floorY = 0f; val ceilY = 2.4f
        val sharedTop = 1.85f
        addFloorGrid(acc, -4f, -0.1f, -2f, 2f, floorY)
        addFloorGrid(acc, 0.1f, 4f, -2f, 2f, floorY)
        addFloorGrid(acc, -0.1f, 0.1f, -0.5f, 0.5f, floorY, step = 0.1f)
        addCeilingGrid(acc, -4f, -0.1f, -2f, 2f, ceilY)
        addCeilingGrid(acc, 0.1f, 4f, -2f, 2f, ceilY)
        addCeilingGrid(acc, -0.1f, 0.1f, -0.5f, 0.5f, ceilY, step = 0.1f)
        addBoxWalls(acc, -4f, 4f, -2f, 2f, floorY, ceilY)
        acc.wall(0f, -2f, 0f, -0.5f, floorY, sharedTop)
        acc.wall(0f, 0.5f, 0f, 2f, floorY, sharedTop)
        return acc.build()
    }

    /** Three 3.5 x 4.0 m rooms in a row, joined by two 1.0 m doorways. */
    fun threeRoomMesh(): TriangleMesh {
        val acc = MeshAcc()
        val floorY = 0f; val ceilY = 2.4f
        val zMin = -2f; val zMax = 2f
        val wallsX = listOf(-5.25f, -1.75f, 1.75f, 5.25f)
        for (i in 0 until 3) {
            val rx0 = wallsX[i] + 0.1f
            val rx1 = wallsX[i + 1] - 0.1f
            addFloorGrid(acc, rx0, rx1, zMin, zMax, floorY)
            addCeilingGrid(acc, rx0, rx1, zMin, zMax, ceilY)
        }
        for (wallX in listOf(-1.75f, 1.75f)) {
            addFloorGrid(acc, wallX - 0.1f, wallX + 0.1f, -0.5f, 0.5f, floorY, step = 0.1f)
            addCeilingGrid(acc, wallX - 0.1f, wallX + 0.1f, -0.5f, 0.5f, ceilY, step = 0.1f)
        }
        addBoxWalls(acc, -5.25f, 5.25f, zMin, zMax, floorY, ceilY)
        for (wallX in listOf(-1.75f, 1.75f)) {
            addWallWithGaps(
                acc, wallX, zMin, wallX, zMax, floorY, ceilY,
                gaps = listOf(1.5f..2.5f), headerY = 2.1f
            )
        }
        return acc.build()
    }

    /** A small 0.8 x 0.8 m captured island away from the main room. */
    fun roomWithSmallDetachedFragmentMesh(): TriangleMesh {
        val acc = MeshAcc()
        val floorY = 0f; val ceilY = 2.4f
        addFloorGrid(acc, -2.5f, 2.5f, -2.0f, 2.0f, floorY)
        addCeilingGrid(acc, -2.5f, 2.5f, -2.0f, 2.0f, ceilY)
        addBoxWalls(acc, -2.5f, 2.5f, -2.0f, 2.0f, floorY, ceilY)
        // Detached fragment: 0.8 x 0.8 m floor with a low wall, 4 m away.
        addFloorGrid(acc, 6.0f, 6.8f, 0.0f, 0.8f, floorY)
        acc.wall(6.0f, 0.0f, 6.8f, 0.0f, floorY, 0.9f)
        return acc.build()
    }

    /**
     * Two connected rooms. The second room has furniture and a missing floor
     * strip, so capture noise must not change the room count.
     */
    fun furnishedTwoRoomMesh(): TriangleMesh {
        val acc = MeshAcc()
        val floorY = 0f; val ceilY = 2.4f
        val zMin = -2f; val zMax = 2f
        // Room 1: x -4..-0.1. Room 2: x 0.1..4, with a floor gap strip.
        addFloorGrid(acc, -4f, -0.1f, zMin, zMax, floorY)
        addFloorWithCutouts(
            acc, 0.1f, 4f, zMin, zMax, floorY,
            cutouts = listOf(Cutout(1.35f, 1.85f, zMin - 0.1f, zMax + 0.1f))
        )
        addFloorGrid(acc, -0.1f, 0.1f, -0.5f, 0.5f, floorY, step = 0.1f)
        addCeilingGrid(acc, -4f, -0.1f, zMin, zMax, ceilY)
        addCeilingGrid(acc, 0.1f, 4f, zMin, zMax, ceilY)
        addCeilingGrid(acc, -0.1f, 0.1f, -0.5f, 0.5f, ceilY, step = 0.1f)
        addBoxWalls(acc, -4f, 4f, zMin, zMax, floorY, ceilY)
        addWallWithGaps(
            acc, 0f, zMin, 0f, zMax, floorY, ceilY,
            gaps = listOf(1.5f..2.5f), headerY = 2.1f
        )
        // Wardrobe and sofa in room 2 must not split it into extra rooms.
        addFurnitureBox(acc, 0.6f, 1.25f, 0.7f, 1.9f, floorY, 2.0f)
        addFurnitureBox(acc, 2.2f, 3.6f, -1.9f, -1.0f, floorY, 0.8f)
        return acc.build()
    }

    /**
     * One room whose floor and walls are captured in two passes with a small
     * 0.25 m tracking shift, creating an overlap seam in the mesh.
     */
    fun driftSeamRoomMesh(): TriangleMesh {
        val acc = MeshAcc()
        val floorY = 0f; val ceilY = 2.4f
        val x0 = -2.5f; val x1 = 2.5f
        val z0 = -2f; val z1 = 2f
        // Main floor up to x = 0.6.
        addFloorGrid(acc, x0, 0.6f, z0, z1, floorY)
        addCeilingGrid(acc, x0, x1, z0, z1, ceilY)
        addBoxWalls(acc, x0, x1, z0, z1, floorY, ceilY)
        // Later pass shifted 0.25 m in x and duplicated, plus a small gap.
        addFloorGrid(acc, 0.95f, x1, z0, z1, floorY)
        addFloorGrid(acc, 0.6f, 0.95f, z0, z1, floorY + 0.03f)
        // Drifted wall piece inside the room (artefact of the shift). It is
        // almost room-wide, leaving only 0.55 m gaps at the top and bottom
        // walls, so a floor-erosion-only segmenter splits the room in two.
        acc.wall(0.72f, -1.45f, 0.72f, 1.45f, floorY, ceilY)
        return acc.build()
    }
}
