package com.devsquid.convertercamera

import com.devsquid.convertercamera.business.MLKitTextScanner.Companion.cleanPriceText
import com.devsquid.convertercamera.business.MLKitTextScanner.Companion.leadingSign
import org.junit.Assert.assertEquals
import org.junit.Test

class LeadingSignTest {

    @Test
    fun minus() {
        assertEquals("-", leadingSign("-500"))
        assertEquals("-", leadingSign("-¥500"))
        assertEquals("-", leadingSign("¥-500"))
        assertEquals("-", leadingSign("−€2.50")) // U+2212 minus sign
        assertEquals("-", leadingSign("－500円")) // full-width hyphen-minus
        assertEquals("-", leadingSign("(-$3.00)"))
        assertEquals("-", leadingSign("﹣500")) // small hyphen-minus
    }

    @Test
    fun dashVariants() {
        assertEquals("-", leadingSign("‐500")) // hyphen
        assertEquals("-", leadingSign("‑500")) // non-breaking hyphen
        assertEquals("-", leadingSign("‒500")) // figure dash
        assertEquals("-", leadingSign("–€5")) // en dash
    }

    @Test
    fun japaneseTriangles() {
        assertEquals("-", leadingSign("▲500円"))
        assertEquals("-", leadingSign("▲¥500"))
        assertEquals("-", leadingSign("△1,000"))
        assertEquals("500", cleanPriceText("▲500円"))
    }

    @Test
    fun ambiguousMarkersAreUnsigned() {
        assertEquals("", leadingSign("— 500")) // em dash separator
        assertEquals("", leadingSign("▼500"))
        assertEquals("", leadingSign("▽500"))
        assertEquals("", leadingSign("▲+500")) // both signs
    }

    @Test
    fun plus() {
        assertEquals("+", leadingSign("+100"))
        assertEquals("+", leadingSign("+¥100"))
        assertEquals("+", leadingSign("＋100円")) // full-width plus
        assertEquals("+", leadingSign("﹢100")) // small plus
    }

    @Test
    fun unsigned() {
        assertEquals("", leadingSign("500"))
        assertEquals("", leadingSign("¥500"))
        assertEquals("", leadingSign("500-")) // trailing sign is not a leading sign
        assertEquals("", leadingSign("1,000円"))
        assertEquals("", leadingSign("+-500")) // ambiguous
    }

    @Test
    fun signedTextStillParsesToTheUnsignedAmount() {
        assertEquals("500", cleanPriceText("-500"))
        assertEquals("500", cleanPriceText("-¥500"))
        assertEquals("100", cleanPriceText("+100円"))
    }
}
