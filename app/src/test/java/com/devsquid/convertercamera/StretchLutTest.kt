package com.devsquid.convertercamera

import com.devsquid.convertercamera.business.MLKitTextScanner.Companion.stretchLut
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StretchLutTest {

    private fun ByteArray.at(level: Int) = this[level].toInt() and 0xFF

    /** Histogram with [count] pixels at each of [levels]. */
    private fun histogramOf(vararg levels: Pair<Int, Int>) =
        IntArray(256).also { h -> levels.forEach { (level, count) -> h[level] += count } }

    @Test
    fun emptyHistogramIsIdentity() {
        val lut = stretchLut(IntArray(256))
        for (level in 0..255) assertEquals(level, lut.at(level))
    }

    @Test
    fun fullRangeImageIsLeftAlmostUnchanged() {
        val lut = stretchLut(IntArray(256) { 100 })
        assertTrue(lut.at(0) == 0 && lut.at(255) == 255)
        assertTrue(kotlin.math.abs(lut.at(128) - 128) <= 2)
    }

    @Test
    fun faintTextOnWhiteIsSpreadNotClipped() {
        // Light grey print (225) on white paper (245): the old fixed curve made both 255.
        // Range 20 is under the gain cap, so it is widened to 4x = 80 levels apart.
        val lut = stretchLut(histogramOf(225 to 5_000, 245 to 95_000))
        assertTrue(lut.at(245) - lut.at(225) >= 75)
        assertTrue(lut.at(245) < 255)
    }

    @Test
    fun darkTextOnShadowedTagIsSpreadNotClipped() {
        // Dark print (25) on a shadowed tag (40): the old fixed curve made both 0.
        val lut = stretchLut(histogramOf(25 to 5_000, 40 to 95_000))
        assertTrue(lut.at(40) - lut.at(25) > 50)
    }

    @Test
    fun gainIsCappedOnNearlyFlatImages() {
        val lut = stretchLut(histogramOf(127 to 50_000, 129 to 50_000))
        // Range 2 would be a gain of ~127; capped at MAX_STRETCH_GAIN (4).
        assertTrue(lut.at(129) - lut.at(127) <= 9)
    }

    @Test
    fun isolatedOutliersDoNotHoldTheRangeOpen() {
        // A few specular highlights (255) and shadows (0) under the clip fraction.
        val lut = stretchLut(histogramOf(0 to 10, 90 to 50_000, 170 to 50_000, 255 to 10))
        assertEquals(0, lut.at(90))
        assertEquals(255, lut.at(170))
    }

    @Test
    fun lutIsMonotonic() {
        val lut = stretchLut(histogramOf(30 to 1_000, 90 to 40_000, 200 to 20_000))
        for (level in 1..255) assertTrue(lut.at(level) >= lut.at(level - 1))
    }
}
