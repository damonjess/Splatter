package com.example.splatter.processor.space

import com.example.splatter.processor.mesh.DepthFrame
import com.example.splatter.processor.sfm.SfmMath
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Aligns one shifted camera-coordinate segment to the already aligned part of
 * a Space scan with a validated rigid transform.
 *
 * The alignment uses:
 *  1. an initial rigid guess from the camera-pose jump;
 *  2. depth point-cloud ICP with robust nearest-neighbour trimming;
 *  3. symmetric depth-overlap validation in both directions on the first
 *     depth frames after the boundary.
 *
 * The returned transform maps points in the new segment's raw world frame
 * into the main reconstruction frame. If the validation fails, [Result.aligned]
 * is false, [Result.transform] is null and the caller must not fuse that
 * segment. A single moving frame is accepted only when it passes the same
 * symmetric overlap validation with at least 60 samples in each direction;
 * this preserves very short valid segments without weakening the gate.
 * Pure Kotlin, no Android dependencies.
 */
object SpaceSegmentAligner {
    data class Result(
        val aligned: Boolean,
        val transform: FloatArray?,
        val framesChecked: Int,
        val framesPassed: Int,
        val medianResidualM: Float,
        val inlierFraction: Float,
        val correctionTranslationM: Float,
        val correctionRotationDeg: Float,
        val reason: String
    )

    private const val MAX_VALIDATION_FRAMES = 2
    private const val MAX_CORRESPONDENCE_M = 0.30f
    private const val MIN_CORRESPONDENCES = 48
    private const val TRIM_FRACTION = 0.80f
    private const val MAX_CORRECTION_TRANSLATION_M = 0.40f
    private const val MAX_CORRECTION_ROTATION_DEG = 20f
    private const val MAX_STEP_TRANSLATION_M = 0.40f
    private const val MAX_STEP_ROTATION_DEG = 25f
    private const val VALIDATION_MAX_MEDIAN_M = 0.06f
    private const val VALIDATION_MIN_INLIERS = 0.50f
    private const val VALIDATION_MIN_SAMPLES = 60

    fun align(
        reference: DepthFrame,
        movingFrames: List<DepthFrame>,
        initialTransform: FloatArray,
        minDepthM: Float,
        maxDepthM: Float,
        maxIterations: Int = 20
    ): Result {
        val start = initialTransform.copyOf()
        val frames = movingFrames.take(MAX_VALIDATION_FRAMES)
        if (frames.isEmpty()) {
            return failure(0, 0, "no_moving_depth_frames")
        }
        val refCloud = buildWorldCloud(reference, minDepthM, maxDepthM)
        if (refCloud.count < MIN_CORRESPONDENCES) {
            return failure(frames.size, 0, "reference_too_few_points")
        }
        val grid = PointGrid(refCloud)

        var transform = start.copyOf()
        for (frame in frames) {
            val moving = buildLocalCloud(frame, minDepthM, maxDepthM)
            if (moving.count < MIN_CORRESPONDENCES) {
                return failure(frames.size, 0, "moving_frame_too_few_points")
            }
            val outcome = refineIcp(
                referenceGrid = grid,
                moving = moving,
                movingPose = frame.pose,
                initial = transform,
                iterations = maxIterations
            )
            if (outcome == null) {
                return failure(frames.size, 0, "insufficient_overlap_correspondences")
            }
            transform = outcome
        }
        if (!isFinite(transform)) {
            return failure(frames.size, 0, "non_finite_transform")
        }

        // The geometric refinement must stay near the pose-jump hypothesis.
        // A wild correction means the depth pair did not really register.
        val correction = SpaceRigidTransform.multiply(
            transform,
            SpaceRigidTransform.invertRigid(start)
        )
        val correctionT = SpaceRigidTransform.translationDistance(correction)
        val correctionR = SpaceRigidTransform.rotationAngleDegrees(correction)
        if (correctionT > MAX_CORRECTION_TRANSLATION_M || correctionR > MAX_CORRECTION_ROTATION_DEG) {
            return Result(
                aligned = false,
                transform = null,
                framesChecked = frames.size,
                framesPassed = 0,
                medianResidualM = Float.POSITIVE_INFINITY,
                inlierFraction = 0f,
                correctionTranslationM = correctionT,
                correctionRotationDeg = correctionR,
                reason = "transform_correction_too_large"
            )
        }

        var passed = 0
        var worstMedian = 0f
        var worstInlier = 1f
        for (frame in frames) {
            val alignedFrame = withPose(frame, SpaceRigidTransform.transformPose(transform, frame.pose))
            val step = max(1, min(alignedFrame.depthWidth, alignedFrame.depthHeight) / 24)
            val forward = SpaceDepthOverlap.evaluate(
                alignedFrame, reference, minDepthM, maxDepthM, sampleStep = step
            )
            val reverse = SpaceDepthOverlap.evaluate(
                reference, alignedFrame, minDepthM, maxDepthM, sampleStep = step
            )
            val fm = forward?.medianAbsErrorM ?: Float.POSITIVE_INFINITY
            val rm = reverse?.medianAbsErrorM ?: Float.POSITIVE_INFINITY
            val fi = forward?.inlierFraction ?: 0f
            val ri = reverse?.inlierFraction ?: 0f
            val samplesOk = forward != null && reverse != null &&
                forward.samples >= VALIDATION_MIN_SAMPLES &&
                reverse.samples >= VALIDATION_MIN_SAMPLES
            val medianOk = fm <= VALIDATION_MAX_MEDIAN_M && rm <= VALIDATION_MAX_MEDIAN_M
            val inliersOk = fi >= VALIDATION_MIN_INLIERS && ri >= VALIDATION_MIN_INLIERS
            if (samplesOk && medianOk && inliersOk) passed++
            worstMedian = max(worstMedian, max(fm, rm))
            worstInlier = min(worstInlier, min(fi, ri))
        }
        val valid = passed == frames.size
        return Result(
            aligned = valid,
            transform = if (valid) transform else null,
            framesChecked = frames.size,
            framesPassed = passed,
            medianResidualM = if (worstMedian.isFinite()) worstMedian else Float.POSITIVE_INFINITY,
            inlierFraction = worstInlier,
            correctionTranslationM = correctionT,
            correctionRotationDeg = correctionR,
            reason = if (valid) "aligned" else "overlap_validation_failed"
        )
    }

    private fun failure(
        checked: Int,
        passed: Int,
        reason: String
    ): Result = Result(
        aligned = false,
        transform = null,
        framesChecked = checked,
        framesPassed = passed,
        medianResidualM = Float.POSITIVE_INFINITY,
        inlierFraction = 0f,
        correctionTranslationM = 0f,
        correctionRotationDeg = 0f,
        reason = reason
    )

    private fun withPose(frame: DepthFrame, pose: FloatArray): DepthFrame =
        DepthFrame(frame.depthMm, frame.depthWidth, frame.depthHeight, pose, frame.fx, frame.fy, frame.cx, frame.cy)

    private fun isFinite(m: FloatArray): Boolean {
        for (v in m) if (!v.isFinite()) return false
        return true
    }

    // ---- depth clouds ----

    private class Cloud(val count: Int, val x: FloatArray, val y: FloatArray, val z: FloatArray)

    private fun sampleStep(width: Int, height: Int): Int {
        val shorter = min(width, height)
        return max(1, (shorter + 44) / 45)
    }

    private fun buildLocalCloud(frame: DepthFrame, minDepthM: Float, maxDepthM: Float): Cloud {
        val w = frame.depthWidth
        val h = frame.depthHeight
        val d = frame.depthMm
        val step = sampleStep(w, h)
        val cap = ((w + step - 1) / step) * ((h + step - 1) / step)
        val xs = FloatArray(cap)
        val ys = FloatArray(cap)
        val zs = FloatArray(cap)
        var count = 0
        val fx = frame.fx
        val fy = frame.fy
        val cx = frame.cx
        val cy = frame.cy
        if (w <= 0 || h <= 0 || d.size < w * h || !(fx > 0f) || !(fy > 0f)) {
            return Cloud(0, FloatArray(0), FloatArray(0), FloatArray(0))
        }
        var v = 0
        while (v < h) {
            val rowBase = v * w
            var u = 0
            while (u < w) {
                val raw = d[rowBase + u].toInt() and 0xFFFF
                if (raw != 0) {
                    val z = raw / 1000f
                    if (z >= minDepthM && z <= maxDepthM) {
                        xs[count] = (u - cx) * z / fx
                        ys[count] = (v - cy) * z / fy
                        zs[count] = z
                        count++
                    }
                }
                u += step
            }
            v += step
        }
        return Cloud(count, xs.copyOf(count), ys.copyOf(count), zs.copyOf(count))
    }

    private fun buildWorldCloud(frame: DepthFrame, minDepthM: Float, maxDepthM: Float): Cloud {
        val local = buildLocalCloud(frame, minDepthM, maxDepthM)
        if (local.count == 0) return local
        val m = frame.pose
        val xs = FloatArray(local.count)
        val ys = FloatArray(local.count)
        val zs = FloatArray(local.count)
        for (i in 0 until local.count) {
            val x = local.x[i]
            val y = local.y[i]
            val z = local.z[i]
            xs[i] = m[0] * x + m[4] * y + m[8] * z + m[12]
            ys[i] = m[1] * x + m[5] * y + m[9] * z + m[13]
            zs[i] = m[2] * x + m[6] * y + m[10] * z + m[14]
        }
        return Cloud(local.count, xs, ys, zs)
    }

    // ---- spatial hash for nearest reference point ----

    private class PointGrid(private val cloud: Cloud, private val cellSize: Float = MAX_CORRESPONDENCE_M) {
        private val buckets: HashMap<Long, IntArray>

        init {
            val lists = HashMap<Long, ArrayList<Int>>(cloud.count)
            for (i in 0 until cloud.count) {
                val k = key(cell(cloud.x[i]), cell(cloud.y[i]), cell(cloud.z[i]))
                lists.getOrPut(k) { ArrayList(4) }.add(i)
            }
            buckets = HashMap(lists.size * 2)
            for ((k, v) in lists) {
                val arr = IntArray(v.size)
                for (i in v.indices) arr[i] = v[i]
                buckets[k] = arr
            }
        }

        private fun cell(v: Float): Int = floor(v / cellSize).toInt()

        private fun key(cx: Int, cy: Int, cz: Int): Long {
            val bx = (cx + KEY_BIAS).toLong()
            val by = (cy + KEY_BIAS).toLong()
            val bz = (cz + KEY_BIAS).toLong()
            return (bx shl 42) or (by shl 21) or bz
        }

        /** Index of the nearest point within [maxDistSq], or -1. */
        fun nearest(x: Float, y: Float, z: Float, maxDistSq: Float): Int {
            val cx = cell(x)
            val cy = cell(y)
            val cz = cell(z)
            var best = -1
            var bestD = maxDistSq
            for (dx in -1..1) {
                val bx = (cx + dx)
                for (dy in -1..1) {
                    val by = (cy + dy)
                    for (dz in -1..1) {
                        val arr = buckets[key(bx, by, cz + dz)] ?: continue
                        for (j in arr) {
                            val ddx = cloud.x[j] - x
                            val ddy = cloud.y[j] - y
                            val ddz = cloud.z[j] - z
                            val d = ddx * ddx + ddy * ddy + ddz * ddz
                            if (d < bestD) {
                                bestD = d
                                best = j
                            }
                        }
                    }
                }
            }
            return best
        }

        fun x(index: Int): Float = cloud.x[index]
        fun y(index: Int): Float = cloud.y[index]
        fun z(index: Int): Float = cloud.z[index]

        companion object {
            private const val KEY_BIAS = 1 shl 20
        }
    }

    // ---- ICP ----

    private fun refineIcp(
        referenceGrid: PointGrid,
        moving: Cloud,
        movingPose: FloatArray,
        initial: FloatArray,
        iterations: Int
    ): FloatArray? {
        var g = initial.copyOf()
        val maxSq = MAX_CORRESPONDENCE_M * MAX_CORRESPONDENCE_M
        val movingWorldX = FloatArray(moving.count)
        val movingWorldY = FloatArray(moving.count)
        val movingWorldZ = FloatArray(moving.count)
        val matchMoving = IntArray(moving.count)
        val matchRef = IntArray(moving.count)
        val matchDist = FloatArray(moving.count)
        var lastDelta: FloatArray? = null

        for (iteration in 0 until max(1, iterations)) {
            val m = SpaceRigidTransform.multiply(g, movingPose)
            val m0 = m[0]; val m1 = m[1]; val m2 = m[2]
            val m4 = m[4]; val m5 = m[5]; val m6 = m[6]
            val m8 = m[8]; val m9 = m[9]; val m10 = m[10]
            val m12 = m[12]; val m13 = m[13]; val m14 = m[14]
            for (i in 0 until moving.count) {
                val x = moving.x[i]
                val y = moving.y[i]
                val z = moving.z[i]
                movingWorldX[i] = m0 * x + m4 * y + m8 * z + m12
                movingWorldY[i] = m1 * x + m5 * y + m9 * z + m13
                movingWorldZ[i] = m2 * x + m6 * y + m10 * z + m14
            }

            var matched = 0
            for (i in 0 until moving.count) {
                val wx = movingWorldX[i]
                val wy = movingWorldY[i]
                val wz = movingWorldZ[i]
                val j = referenceGrid.nearest(wx, wy, wz, maxSq)
                if (j >= 0) {
                    matchMoving[matched] = i
                    matchRef[matched] = j
                    val dx = referenceGrid.x(j) - wx
                    val dy = referenceGrid.y(j) - wy
                    val dz = referenceGrid.z(j) - wz
                    matchDist[matched] = sqrt(dx * dx + dy * dy + dz * dz)
                    matched++
                }
            }
            if (matched < MIN_CORRESPONDENCES) return null

            // Sort packed (positive float bits, index) pairs ascending.
            val keys = LongArray(matched) { idx ->
                (java.lang.Float.floatToIntBits(matchDist[idx]).toLong() shl 32) or idx.toLong()
            }
            java.util.Arrays.sort(keys)
            val medianDist = matchDist[(keys[matched / 2] and 0xFFFFFFFFL).toInt()]
            val adaptiveLimit = min(MAX_CORRESPONDENCE_M, max(0.05f, 3f * medianDist))
            var okCount = 0
            while (okCount < matched) {
                val idx = (keys[okCount] and 0xFFFFFFFFL).toInt()
                if (matchDist[idx] > adaptiveLimit) break
                okCount++
            }
            if (okCount < MIN_CORRESPONDENCES) return null
            val keep = min(okCount, max(MIN_CORRESPONDENCES, (okCount * TRIM_FRACTION).toInt()))

            val src = FloatArray(keep * 3)
            val dst = FloatArray(keep * 3)
            for (k in 0 until keep) {
                val slot = (keys[k] and 0xFFFFFFFFL).toInt()
                val mi = matchMoving[slot]
                val ri = matchRef[slot]
                src[k * 3] = movingWorldX[mi]
                src[k * 3 + 1] = movingWorldY[mi]
                src[k * 3 + 2] = movingWorldZ[mi]
                dst[k * 3] = referenceGrid.x(ri)
                dst[k * 3 + 1] = referenceGrid.y(ri)
                dst[k * 3 + 2] = referenceGrid.z(ri)
            }
            val delta = rigidFromCorrespondences(src, dst, keep) ?: return null
            val stepT = SpaceRigidTransform.translationDistance(delta)
            val stepR = SpaceRigidTransform.rotationAngleDegrees(delta)
            if (!stepT.isFinite() || !stepR.isFinite() ||
                stepT > MAX_STEP_TRANSLATION_M || stepR > MAX_STEP_ROTATION_DEG
            ) return null
            g = SpaceRigidTransform.multiply(delta, g)
            lastDelta = delta
            if (stepT < 0.0005f && stepR < 0.02f) break
        }
        if (lastDelta == null) return null
        return g
    }

    // ---- Horn quaternion rigid fit ----

    private fun rigidFromCorrespondences(src: FloatArray, dst: FloatArray, n: Int): FloatArray? {
        if (n < 3) return null
        var sxx = 0.0; var sxy = 0.0; var sxz = 0.0
        var syx = 0.0; var syy = 0.0; var syz = 0.0
        var szx = 0.0; var szy = 0.0; var szz = 0.0
        var smx = 0.0; var smy = 0.0; var smz = 0.0
        var dmx = 0.0; var dmy = 0.0; var dmz = 0.0
        for (i in 0 until n) {
            smx += src[i * 3]; smy += src[i * 3 + 1]; smz += src[i * 3 + 2]
            dmx += dst[i * 3]; dmy += dst[i * 3 + 1]; dmz += dst[i * 3 + 2]
        }
        smx /= n; smy /= n; smz /= n
        dmx /= n; dmy /= n; dmz /= n
        for (i in 0 until n) {
            val px = src[i * 3] - smx; val py = src[i * 3 + 1] - smy; val pz = src[i * 3 + 2] - smz
            val qx = dst[i * 3] - dmx; val qy = dst[i * 3 + 1] - dmy; val qz = dst[i * 3 + 2] - dmz
            sxx += px * qx; sxy += px * qy; sxz += px * qz
            syx += py * qx; syy += py * qy; syz += py * qz
            szx += pz * qx; szy += pz * qy; szz += pz * qz
        }
        val spread = abs(sxx) + abs(syy) + abs(szz) + abs(sxy) + abs(sxz) +
            abs(syx) + abs(syz) + abs(szx) + abs(szy)
        if (!spread.isFinite() || spread < 1e-9) return null
        val nm = doubleArrayOf(
            sxx + syy + szz, syz - szy, szx - sxz, sxy - syx,
            syz - szy, sxx - syy - szz, sxy + syx, szx + sxz,
            szx - sxz, sxy + syx, -sxx + syy - szz, syz + szy,
            sxy - syx, szx + sxz, syz + szy, -sxx - syy + szz
        )
        val (_, eigenvectors) = SfmMath.jacobiEigen(nm, 4)
        var w = eigenvectors[0]; var x = eigenvectors[1]; var y = eigenvectors[2]; var z = eigenvectors[3]
        val norm = sqrt(w * w + x * x + y * y + z * z)
        if (!norm.isFinite() || norm < 1e-12) return null
        w /= norm; x /= norm; y /= norm; z /= norm

        val r00 = 1.0 - 2.0 * (y * y + z * z)
        val r01 = 2.0 * (x * y - z * w)
        val r02 = 2.0 * (x * z + y * w)
        val r10 = 2.0 * (x * y + z * w)
        val r11 = 1.0 - 2.0 * (x * x + z * z)
        val r12 = 2.0 * (y * z - x * w)
        val r20 = 2.0 * (x * z - y * w)
        val r21 = 2.0 * (y * z + x * w)
        val r22 = 1.0 - 2.0 * (x * x + y * y)
        val out = SpaceRigidTransform.identity()
        out[0] = r00.toFloat(); out[1] = r10.toFloat(); out[2] = r20.toFloat()
        out[4] = r01.toFloat(); out[5] = r11.toFloat(); out[6] = r21.toFloat()
        out[8] = r02.toFloat(); out[9] = r12.toFloat(); out[10] = r22.toFloat()
        out[12] = (dmx - (r00 * smx + r01 * smy + r02 * smz)).toFloat()
        out[13] = (dmy - (r10 * smx + r11 * smy + r12 * smz)).toFloat()
        out[14] = (dmz - (r20 * smx + r21 * smy + r22 * smz)).toFloat()
        return out
    }

}
