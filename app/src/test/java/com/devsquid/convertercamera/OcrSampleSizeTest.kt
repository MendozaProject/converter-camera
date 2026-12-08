package com.devsquid.convertercamera

import com.devsquid.convertercamera.business.MLKitTextScanner.Companion.sampleSizeFor
import org.junit.Assert.assertEquals
import org.junit.Test

class OcrSampleSizeTest {

    @Test
    fun smallFramesAreDecodedAtFullSize() {
        assertEquals(1, sampleSizeFor(1920))
        assertEquals(1, sampleSizeFor(2048))
        assertEquals(1, sampleSizeFor(3000))
    }

    @Test
    fun typicalPhoneFramesAreHalved() {
        // 12 MP (4032x3024) -> 2016px, just under the 2048px OCR cap.
        assertEquals(2, sampleSizeFor(4032))
        assertEquals(2, sampleSizeFor(4000))
    }

    @Test
    fun largeFramesNeverDropBelowTheFloor() {
        // 50 MP (8160x6120) -> 2040px.
        assertEquals(4, sampleSizeFor(8160))
        // 200 MP (16320px) -> 2040px.
        assertEquals(8, sampleSizeFor(16320))
        for (longSide in 1536..20000 step 7) {
            assert(longSide / sampleSizeFor(longSide) >= 1536) { "longSide=$longSide" }
        }
    }
}
