package com.devsquid.convertercamera

import com.devsquid.convertercamera.business.FrameVoter
import com.devsquid.convertercamera.business.MLKitTextScanner.Companion.mergePasses
import org.junit.Assert.assertEquals
import org.junit.Test
import java.math.BigDecimal

class MergePassesTest {

    /** A detection: [label] identifies which pass it came from. */
    private data class Hit(val label: String, val x: Float, val y: Float, val value: Int)

    private fun hit(label: String, x: Float, y: Float, value: Int) = Hit(label, x, y, value)

    private fun merge(vararg passes: List<Hit>) = mergePasses(
        passes.toList(),
        box = { FrameVoter.Box(it.x, it.y, it.x + 60f, it.y + 20f) },
        value = { BigDecimal(it.value) }
    )

    @Test
    fun sameSpotSameValueIsKeptOnce() {
        val result = merge(
            listOf(hit("luma", 0f, 0f, 980)),
            listOf(hit("dark", 2f, 1f, 980)),
        )
        assertEquals(listOf(hit("luma", 0f, 0f, 980)), result)
    }

    @Test
    fun pricesFoundByOnlyOnePassAreKept() {
        val result = merge(
            listOf(hit("luma", 0f, 0f, 980)),
            listOf(hit("dark", 0f, 0f, 980), hit("dark", 0f, 300f, 450)), // e.g. orange text
        )
        assertEquals(listOf(980, 450), result.map { it.value })
    }

    @Test
    fun pricesFoundOnlyByTheFirstPassAreKept() {
        val result = merge(
            listOf(hit("luma", 0f, 0f, 980), hit("luma", 0f, 300f, 1200)), // e.g. black on yellow
            listOf(hit("dark", 0f, 0f, 980)),
        )
        assertEquals(listOf(980, 1200), result.map { it.value })
    }

    @Test
    fun firstPassWinsWhenTheyDisagree() {
        val result = merge(
            listOf(hit("luma", 0f, 0f, 980)),
            listOf(hit("dark", 0f, 0f, 380)),
        )
        assertEquals(listOf(hit("luma", 0f, 0f, 980)), result)
    }

    private fun mergeTrusted(vararg passes: List<Hit>) = mergePasses(
        passes.toList(),
        box = { FrameVoter.Box(it.x, it.y, it.x + 60f, it.y + 20f) },
        value = { BigDecimal(it.value) },
        trusted = { !it.label.endsWith("?") }
    )

    @Test
    fun confidentReadingBeatsEarlierLowConfidenceOne() {
        val result = mergeTrusted(
            listOf(hit("luma?", 0f, 0f, 380)),
            listOf(hit("dark", 0f, 0f, 980)),
        )
        assertEquals(listOf(hit("dark", 0f, 0f, 980)), result)
    }

    @Test
    fun confidentReadingBeatsSeveralLowConfidenceOnes() {
        val result = mergeTrusted(
            listOf(hit("luma?", 0f, 0f, 380)),
            listOf(hit("dark", 0f, 0f, 980)),
            listOf(hit("clahe?", 0f, 0f, 380)),
        )
        assertEquals(listOf(980), result.map { it.value })
    }

    @Test
    fun confidentPayloadIsPreferredForTheSameValue() {
        val result = mergeTrusted(
            listOf(hit("luma?", 0f, 0f, 980)),
            listOf(hit("dark", 1f, 0f, 980)),
        )
        assertEquals(listOf(hit("dark", 1f, 0f, 980)), result)
    }

    @Test
    fun lowConfidenceOnlySpotsAreKept() {
        val result = mergeTrusted(
            listOf(hit("luma", 0f, 0f, 980)),
            listOf(hit("dark?", 0f, 300f, 450)),
        )
        assertEquals(listOf(980, 450), result.map { it.value })
    }

    @Test
    fun emptyPasses() {
        assertEquals(emptyList<Hit>(), merge(emptyList(), emptyList()))
        assertEquals(listOf(450), merge(emptyList(), listOf(hit("dark", 0f, 0f, 450))).map { it.value })
    }
}
