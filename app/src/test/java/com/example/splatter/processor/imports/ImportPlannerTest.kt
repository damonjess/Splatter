package com.example.splatter.processor.imports

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class ImportPlannerTest {

    @Test
    fun videoTimestampsCoverWholeClipWithinLimit() {
        val short = ImportPlanner.planVideoTimestamps(1_000L)
        assertTrue(short.size in 6..8)
        assertEquals(0L, short.first())
        assertEquals(970L, short.last())
        assertTrue(short.zipWithNext().all { (a, b) -> b > a })

        val long = ImportPlanner.planVideoTimestamps(120_000L)
        assertEquals(ImportPlanner.MAX_VIDEO_FRAMES, long.size)
        assertEquals(0L, long.first())
        assertTrue(long.last() > 119_000L)
        assertTrue(long.zipWithNext().all { (a, b) -> b > a && b - a > 1_000L })
    }

    @Test
    fun intrinsicsUseLongSensorSideForPortraitAndLandscape() {
        val landscape = ImportPlanner.intrinsicsFor(1600, 1200, 24.0)
        val portrait = ImportPlanner.intrinsicsFor(1200, 1600, 24.0)
        assertEquals(1600f * 24f / 36f, landscape.fx, 0.01f)
        assertEquals(landscape.fx, portrait.fx, 0.01f)
        assertEquals(800f, landscape.cx, 0.01f)
        assertEquals(800f, portrait.cy, 0.01f)
        // Missing / nonsensical EXIF focal falls back to the phone default.
        val fallback = ImportPlanner.intrinsicsFor(1000, 750, null)
        assertEquals(1000f * ImportPlanner.DEFAULT_FOCAL_35MM.toFloat() / 36f, fallback.fx, 0.01f)
        val bad = ImportPlanner.intrinsicsFor(1000, 750, 0.0)
        assertEquals(fallback.fx, bad.fx, 0.01f)
    }

    @Test
    fun sharpnessSeparatesDetailedFrameFromFlatFrame() {
        val w = 64
        val h = 48
        val flat = IntArray(w * h) { 0xFF808080.toInt() }
        val checker = IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            if (((x / 2) + (y / 2)) % 2 == 0) 0xFFF0F0F0.toInt() else 0xFF101010.toInt()
        }
        val soft = IntArray(w * h) { i ->
            val x = i % w
            val v = 128 + (x * 40 / w)
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        val sharpScore = ImportPlanner.sharpness(checker, w, h)
        val softScore = ImportPlanner.sharpness(soft, w, h)
        val flatScore = ImportPlanner.sharpness(flat, w, h)
        assertEquals(0f, flatScore, 1e-6f)
        assertTrue("sharp=$sharpScore soft=$softScore", sharpScore > softScore * 5f)
    }

    @Test
    fun selectSharpFramesDropsOnlyTheBlurryTail() {
        val scores = listOf(100f, 90f, 5f, 110f, 3f, 95f, 88f, 4f, 105f)
        val kept = ImportPlanner.selectSharpFrameIndices(scores)
        assertEquals(listOf(0, 1, 3, 5, 6, 8), kept)

        // If almost everything is low, never return fewer than minKeep.
        val mostlyBlur = listOf(1f, 0.5f, 0.2f, 0.1f, 0.05f, 0.01f, 0.0f)
        val kept2 = ImportPlanner.selectSharpFrameIndices(mostlyBlur, minKeep = 5)
        assertTrue(kept2.size >= 5)
    }

    @Test
    fun photoSelectionIsCappedButEvenlySpreads() {
        assertEquals((0 until 10).toList(), ImportPlanner.selectPhotoIndices(10, maxPhotos = 60))
        val chosen = ImportPlanner.selectPhotoIndices(200, maxPhotos = 60)
        assertEquals(60, chosen.size)
        assertEquals(0, chosen.first())
        assertEquals(199, chosen.last())
        assertTrue(chosen.zipWithNext().all { (a, b) -> b > a })
        assertTrue(abs((chosen[30] - chosen[0]) - 100) <= 3)
    }

    @Test
    fun spaceMinimumFitsInsidePickerLimit() {
        assertTrue(ImportPlanner.SPACE_MIN_PHOTOS >= 20)
        assertTrue(ImportPlanner.SPACE_MIN_PHOTOS <= ImportPlanner.MAX_PHOTOS)
    }
}
