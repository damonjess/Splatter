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
}
