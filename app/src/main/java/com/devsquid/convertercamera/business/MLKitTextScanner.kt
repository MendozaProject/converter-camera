package com.devsquid.convertercamera.business

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.RectF
import androidx.camera.core.ImageProxy
import androidx.core.graphics.scale
import com.devsquid.convertercamera.business.TextScanner.ScannedTextData
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.math.BigDecimal
import java.text.Normalizer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Price scanner backed by on-device ML Kit text recognition.
 *
 * The Latin recognizer has no glyphs for CJK currency markers such as 円/元/원 and tends to read
 * them as a similar-looking digit or letter (e.g. "1000円" -> "10007"). To avoid that, the
 * recognizer is chosen from the source currency's script ([OcrScript.forCurrency]); every
 * non-Latin model also recognizes Latin text. Any non-ASCII prefix or suffix left on a price
 * is then removed by [cleanPriceText] before parsing.
 *
 * Every image is read twice, as [GrayMode.LUMA] and as [GrayMode.DARKEST_CHANNEL], and the
 * results merged ([mergePasses]): luma reads dark text and text on colored tags; darkest channel
 * reads colored text (e.g. orange) on white, which luma turns into a pale grey.
 *
 * @param recognizerFactory creates the ML Kit [TextRecognizer] for a script; called at most once
 *   per [OcrScript], the result is cached and closed in [close].
 * @param textParser parses cleaned OCR text into a numeric value.
 * @param priceConverter supplies the source/target currencies and converts recognized values.
 */
class MLKitTextScanner(
    private val recognizerFactory: (OcrScript) -> TextRecognizer,
    private val textParser: TextParser,
    private val priceConverter: PriceConverter
) : TextScanner {

    /** Recognizers are created lazily per script and reused; all are closed in [close]. */
    private val recognizers = ConcurrentHashMap<OcrScript, TextRecognizer>()

    /**
     * Returns the recognizer for the script prices in [isoCode] are written in, creating it on
     * first use.
     *
     * @param isoCode ISO 4217 code of the source currency, e.g. "JPY".
     * @return the cached [TextRecognizer] for that currency's [OcrScript].
     */
    private fun recognizerFor(isoCode: String): TextRecognizer =
        recognizers.computeIfAbsent(OcrScript.forCurrency(isoCode), recognizerFactory)

    /** A number found by OCR, with its context, before deciding whether it is a price. */
    data class PriceCandidate(
        /** Line box in the source bitmap's pixel space. */
        val rect: RectF,
        /** The OCR element the number was parsed from, e.g. "474)". */
        val elementText: String,
        /** The whole OCR line containing the element, for context. */
        val lineText: String,
        /** The value of the price*/
        val value: BigDecimal,
        /** Result of the [isLikelyNotPrice] heuristics. */
        val likelyNotPrice: Boolean,
        /** "-" or "+" printed before the number (see [leadingSign]), else "". */
        val sign: String = ""
    )

    /**
     * Recognizes prices in a captured camera frame, reading it in both [PASSES].
     *
     * @param imageProxy the captured frame, not yet rotated; its rotation is applied by ML Kit.
     *   Closed by this function as soon as it has been decoded.
     * @return the prices found, converted to the target currency, with boxes in the pixel space
     *   of the full-size upright frame. Includes numbers flagged as likely not prices.
     */
    override suspend fun recognizePrices(imageProxy: ImageProxy): List<ScannedTextData> {
        // Decode off the main thread, already reduced towards OCR size, and release the camera
        // buffer as early as possible.
        val (frame, rotationDegrees) = withContext(Dispatchers.Default) {
            imageProxy.use { it.decodeForOcr() to it.imageInfo.rotationDegrees }
        }
        return detectCandidates(frame.bitmap, rotationDegrees, frame.sourceWidth, recycleSource = true)
            .map { it.toScannedTextData() }
    }

    /**
     * Recognizes prices in an already upright image, reading it in both [PASSES].
     *
     * @param bitmap the upright image. Not recycled; the caller keeps ownership.
     * @return the prices found, converted to the target currency, with boxes in [bitmap]'s pixel
     *   space. Includes numbers flagged as likely not prices.
     */
    override suspend fun recognizePrices(bitmap: Bitmap): List<ScannedTextData> =
        detectCandidates(bitmap).map { it.toScannedTextData() }

    /**
     * Merges the candidates of each OCR pass over the same frame, matching them by line box and
     * value (see [mergePasses]).
     *
     * @param passes each pass's candidates, most reliable pass first.
     * @return one list with every candidate any pass found, duplicates removed.
     */
    private fun mergeCandidatePasses(passes: List<List<PriceCandidate>>): List<PriceCandidate> =
        mergePasses(
            passes,
            box = { FrameVoter.Box(it.rect.left, it.rect.top, it.rect.right, it.rect.bottom) },
            value = { it.value }
        )

    /**
     * Runs OCR on an upright image, in both [PASSES], and returns every number that parses,
     * before any currency conversion.
     *
     * @param bitmap the upright image. Not recycled; the caller keeps ownership.
     * @return every number found, including ones the heuristics flag as
     *   [PriceCandidate.likelyNotPrice], with boxes in [bitmap]'s pixel space.
     */
    suspend fun detectCandidates(bitmap: Bitmap): List<PriceCandidate> =
        detectCandidates(bitmap, rotationDegrees = 0, sourceWidth = bitmap.width, recycleSource = false)

    /**
     * Runs OCR in both [PASSES] and merges the results.
     *
     * @param bitmap the image to read, possibly not yet rotated (see [rotationDegrees]).
     * @param rotationDegrees clockwise rotation that makes [bitmap] upright; 0 if it already is.
     * @param sourceWidth width of the full-size image the returned boxes must match; larger than
     *   [bitmap]'s width when the bitmap was decoded at reduced size.
     * @param recycleSource whether this function may recycle [bitmap] once it's no longer needed.
     * @return every number found, duplicates across passes removed, with boxes in the pixel space
     *   of the full-size upright image.
     */
    private suspend fun detectCandidates(
        bitmap: Bitmap,
        rotationDegrees: Int,
        sourceWidth: Int,
        recycleSource: Boolean
    ): List<PriceCandidate> =
        mergeCandidatePasses(detectPasses(bitmap, rotationDegrees, sourceWidth, recycleSource))

    /**
     * Converts a candidate into the scanner's public result type, converting its value into the
     * target currency.
     *
     * @receiver the candidate to convert.
     * @return the result with a new unique id and the converted, signed replacement text.
     */
    private fun PriceCandidate.toScannedTextData(): ScannedTextData = ScannedTextData(
        id = UUID.randomUUID().toString(),
        rect = rect,
        originalValue = value,
        originalText = elementText,
        replacementText = sign + priceConverter.convertPrice(value).format(priceConverter.toIsoCode()),
        likelyNotPrice = likelyNotPrice,
        sign = sign,
    )

    /**
     * Runs one OCR pass per [GrayMode] in [PASSES] on the same frame, in parallel. The frame is
     * downscaled once (see [downscaleForOcr]) and each pass enhances its own copy.
     *
     * @param bitmap the image to read, possibly not yet rotated (see [rotationDegrees]).
     * @param rotationDegrees clockwise rotation that makes [bitmap] upright; 0 if it already is.
     * @param sourceWidth width of the full-size image the returned boxes must match; larger than
     *   [bitmap]'s width when the bitmap was already decoded at reduced size.
     * @param recycleSource whether this function may recycle [bitmap] once it's no longer needed.
     * @return each pass's candidates, in [PASSES] order, with boxes in the pixel space of the
     *   full-size upright image.
     */
    private suspend fun detectPasses(
        bitmap: Bitmap,
        rotationDegrees: Int,
        sourceWidth: Int,
        recycleSource: Boolean
    ): List<List<PriceCandidate>> = coroutineScope {
        // Downscale once, before the per-pixel enhancement and OCR; both scale with pixel count.
        // Boxes are scaled back up by the same factor so they match the full-size image.
        val (scaled, scaleBack) = withContext(Dispatchers.Default) {
            val scaled = bitmap.downscaleForOcr()
            if (recycleSource && scaled !== bitmap) bitmap.recycle()
            scaled to sourceWidth.toFloat() / scaled.width
        }
        val recognizer = recognizerFor(priceConverter.fromIsoCode())
        val passes = PASSES.map { mode ->
            async {
                val enhanced = withContext(Dispatchers.Default) { scaled.enhanceForOcr(mode) }
                // Bounding boxes returned by ML Kit are relative to the rotation-corrected image,
                // same as with InputImage.fromMediaImage, so downstream mapping is unchanged.
                val result = recognizer.recognizeSuspend(InputImage.fromBitmap(enhanced, rotationDegrees))
                // Only once ML Kit is done with it: if this coroutine is canceled mid-recognition,
                // ML Kit may still be reading the bitmap, so it is left to the GC instead.
                enhanced.recycle()
                result.extractCandidates(scaleBack)
            }
        }.awaitAll()
        // Every pass has finished enhancing, so the scaled copy is no longer read.
        if (scaled !== bitmap || recycleSource) scaled.recycle()
        passes
    }

    /** A frame decoded for OCR, plus the width of the full-size frame it came from. */
    private class OcrFrame(val bitmap: Bitmap, val sourceWidth: Int)

    /**
     * Decodes a captured frame for OCR. JPEG frames (the [androidx.camera.core.ImageCapture]
     * default) are decoded with a power-of-two `inSampleSize`, so the full ~12 MP image is never
     * built just to be thrown away: this is faster, uses a fraction of the memory, and the
     * decoder's own downsampling averages pixels instead of skipping them. Not rotated, matching
     * [ImageProxy.toBitmap]; the rotation is passed to ML Kit separately. Other formats, or a JPEG
     * that fails to decode, fall back to [ImageProxy.toBitmap] at full size.
     *
     * @receiver the captured frame. Read but not closed; the caller closes it.
     * @return the decoded bitmap, and the width of the full-size frame it came from.
     */
    private fun ImageProxy.decodeForOcr(): OcrFrame {
        if (format == ImageFormat.JPEG) {
            val buffer = planes[0].buffer.duplicate().apply { rewind() }
            val bytes = ByteArray(buffer.remaining()).also { buffer.get(it) }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                val options = BitmapFactory.Options().apply {
                    inSampleSize = sampleSizeFor(maxOf(bounds.outWidth, bounds.outHeight))
                }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.let {
                    return OcrFrame(it, bounds.outWidth)
                }
            }
        }
        val bitmap = toBitmap()
        return OcrFrame(bitmap, bitmap.width)
    }

    /**
     * Shrinks an image to the size OCR needs, keeping its aspect ratio.
     *
     * @receiver the image to shrink. Never recycled.
     * @return a new bitmap whose longer side is [MAX_OCR_DIMENSION], or the receiver itself if it
     *   is already that small.
     */
    private fun Bitmap.downscaleForOcr(): Bitmap {
        val longSide = maxOf(width, height)
        if (longSide <= MAX_OCR_DIMENSION) return this
        val ratio = MAX_OCR_DIMENSION.toFloat() / longSide
        return scale(
            (width * ratio).toInt().coerceAtLeast(1),
            (height * ratio).toInt().coerceAtLeast(1)
        )
    }

    /** How color is turned into grey before OCR. */
    enum class GrayMode {
        /** Perceived brightness (Rec. 601). Keeps dark text on colored tags; pales colored text. */
        LUMA,

        /**
         * The darkest of R, G and B. Turns any saturated color dark while white stays white, so
         * colored text on white gets full contrast (orange: luma 158, darkest channel 0). Also
         * darkens colored backgrounds, so it loses dark text on e.g. yellow tags.
         */
        DARKEST_CHANNEL,
    }

    /**
     * Prepares a camera frame for text recognition:
     * 1. Converts to grayscale ([mode]) – color carries no information for OCR and adds noise.
     * 2. Applies a linear contrast stretch around mid-grey so text separates from the background.
     * 3. Sharpens with a 3x3 Laplacian kernel to crisp up glyph edges blurred by focus/motion.
     *
     * @receiver the image to enhance. Not modified or recycled.
     * @param mode how color is turned into grey.
     * @return a new, grey, same-size ARGB_8888 bitmap, owned by the caller.
     */
    private fun Bitmap.enhanceForOcr(mode: GrayMode): Bitmap {
        val w = width
        val h = height
        val pixels = IntArray(w * h)
        getPixels(pixels, 0, w, 0, 0, w, h)

        // Pass 1: grayscale + contrast. Bytes instead of ints: a quarter of the memory.
        val gray = ByteArray(w * h)
        for (i in pixels.indices) {
            val p = pixels[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            val level = when (mode) {
                // Rec. 601 luma in fixed point.
                GrayMode.LUMA -> (r * 299 + g * 587 + b * 114) / 1000
                GrayMode.DARKEST_CHANNEL -> minOf(r, g, b)
            }
            gray[i] = CONTRAST_LUT[level]
        }

        // Pass 2: sharpen. Kernel = identity + amount * Laplacian:
        //  [ 0, -a,  0 ]
        //  [-a, 1+4a, -a]
        //  [ 0, -a,  0 ]
        // Border pixels are kept as-is.
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val i = row + x
                val center = gray[i].toInt() and 0xFF
                val v = if (x == 0 || y == 0 || x == w - 1 || y == h - 1) {
                    center
                } else {
                    val neighbours = (gray[i - 1].toInt() and 0xFF) + (gray[i + 1].toInt() and 0xFF) +
                        (gray[i - w].toInt() and 0xFF) + (gray[i + w].toInt() and 0xFF)
                    clamp((center + SHARPEN_AMOUNT * (4 * center - neighbours)).toInt())
                }
                pixels[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
        }

        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }

    /**
     * Limits a channel value to the valid range.
     *
     * @param v a channel value that may be out of range after arithmetic.
     * @return [v] clamped to 0..255.
     */
    private fun clamp(v: Int): Int = if (v < 0) 0 else if (v > 255) 255 else v

    /**
     * Runs text recognition, suspending until ML Kit's task completes. Cancelling the coroutine
     * stops waiting, but ML Kit can't abort a running task, so it still finishes in the background.
     *
     * @receiver the recognizer to run.
     * @param inputImage the image to read.
     * @return the recognized text, in the rotation-corrected image's coordinates.
     * @throws Exception whatever ML Kit's task fails with.
     */
    private suspend fun TextRecognizer.recognizeSuspend(inputImage: InputImage): Text =
        suspendCancellableCoroutine { cont ->
            process(inputImage)
                .addOnSuccessListener { text -> if (cont.isActive) cont.resume(text) }
                .addOnFailureListener { e -> if (cont.isActive) cont.resumeWithException(e) }
        }

    /**
     * Finds every number in ML Kit's result that parses as an amount in the source currency.
     * Elements below [MIN_ELEMENT_CONFIDENCE] and lines without a box are skipped.
     *
     * @receiver ML Kit's recognition result.
     * @param scaleBack factor mapping ML Kit's (downscaled) coordinates to the source image.
     * @return one candidate per parsed element, each with its line's box, scaled to the source image.
     */
    private fun Text.extractCandidates(scaleBack: Float): List<PriceCandidate> = buildList {
        val convertFromIsoCode = priceConverter.fromIsoCode()
        for (block in textBlocks) {
            for (line in block.lines) {
                // A line without a box can't be placed on the image.
                val box = line.boundingBox ?: continue
                val lineRect = RectF(
                    box.left * scaleBack,
                    box.top * scaleBack,
                    box.right * scaleBack,
                    box.bottom * scaleBack
                )
                val elements = line.elements
                elements.forEachIndexed { index, element ->
                    if (element.confidence <= MIN_ELEMENT_CONFIDENCE)
                        return@forEachIndexed
                    val parsed = textParser.parsePriceText(cleanPriceText(element.text), convertFromIsoCode)
                    val value = parsed.value
                    if (parsed.status == TextParser.Status.MALFORMED || value == null)
                        return@forEachIndexed
                    add(
                        PriceCandidate(
                            // Each candidate gets its own copy; RectF is mutable.
                            rect = RectF(lineRect),
                            elementText = element.text,
                            lineText = line.text,
                            value = value,
                            likelyNotPrice = isLikelyNotPrice(
                                raw = element.text,
                                previous = elements.getOrNull(index - 1)?.text,
                                next = elements.getOrNull(index + 1)?.text
                            ),
                            sign = leadingSign(element.text),
                        )
                    )
                }
            }
        }
    }

    /** Closes every recognizer created so far. The scanner must not be used afterwards. */
    override fun close() {
        recognizers.values.forEach { it.close() }
        recognizers.clear()
    }

    companion object {
        /** Contrast multiplier around mid-grey (1.0 = unchanged). */
        private const val CONTRAST = 1.5f

        /** Luma (0..255) -> contrast-stretched grey, precomputed so the per-pixel loop is a lookup. */
        private val CONTRAST_LUT = ByteArray(256) { luma ->
            ((luma - 128) * CONTRAST + 128).toInt().coerceIn(0, 255).toByte()
        }

        /** Luma first: it is the reference, and wins when both passes read the same spot differently. */
        private val PASSES = listOf(GrayMode.LUMA, GrayMode.DARKEST_CHANNEL)

        /**
         * Merges OCR passes over the *same* frame into one list: a price found by any pass is kept,
         * and one found by several passes at the same spot is kept once. When passes read the same
         * spot as different values, the earliest pass wins, so put the most reliable pass first.
         *
         * Reuses [FrameVoter]'s position matching with `minVotes = 1`. Its frame alignment is a
         * no-op here: the passes come from the same image, so matching boxes don't move.
         *
         * @param passes each pass's detections, most reliable pass first.
         * @param box returns a detection's box, used to match detections across passes.
         * @param value returns a detection's value, used to prefer same-value matches.
         * @return the merged detections.
         */
        internal fun <T> mergePasses(
            passes: List<List<T>>,
            box: (T) -> FrameVoter.Box,
            value: (T) -> BigDecimal
        ): List<T> =
            FrameVoter(minVotes = 1)
                .vote(passes.map { pass -> pass.map { FrameVoter.Detection(box(it), value(it), it) } })
                .map { it.payload }

        /** Elements ML Kit is less sure of than this are ignored. */
        private const val MIN_ELEMENT_CONFIDENCE = 0.6f

        /** Strength of the Laplacian sharpening (0 = none). Too high amplifies sensor noise. */
        private const val SHARPEN_AMOUNT = 0.6f

        /**
         * Longest side, in pixels, of the image passed to ML Kit. Full camera frames (~4000px) are
         * far more than text recognition needs; 2048 keeps small price digits well above ML Kit's
         * recommended minimum character height while cutting pixel count roughly 4x.
         */
        private const val MAX_OCR_DIMENSION = 2048

        /**
         * JPEG decode sampling stops before the longer side drops below this, so a ~4000px frame
         * decodes at half size (~2000px) rather than a quarter (~1000px, too small for small text).
         */
        private const val MIN_SAMPLED_DIMENSION = MAX_OCR_DIMENSION * 3 / 4

        /**
         * Picks how much to shrink a JPEG while decoding it.
         *
         * @param longSide the longer side of the full-size image, in pixels.
         * @return the largest power-of-two `inSampleSize` that keeps the decoded longer side at
         *   least [MIN_SAMPLED_DIMENSION]; 1 (full size) for images already near that size.
         */
        internal fun sampleSizeFor(longSide: Int): Int {
            var sample = 1
            while (longSide / (sample * 2) >= MIN_SAMPLED_DIMENSION) sample *= 2
            return sample
        }

        /**
         * Prefix/suffix characters to drop: everything except ASCII letters, ASCII digits and the
         * decimal/grouping separators. Removes 円, 元, 원, ¥, €, $, (税込) and similar, but keeps
         * ASCII letters so non-prices like "A4" stay malformed, and keeps separators so ".99"
         * stays malformed instead of turning into 99.
         */
        private val leadingAffix = Regex("""^[^0-9A-Za-z.,·]+""")
        private val trailingAffix = Regex("""[^0-9A-Za-z.,·]+$""")

        /**
         * Characters that mean a negative amount (discount, refund) before a price. Checked after
         * NFKC, which already maps the full-width "－" and small "﹣" to "-".
         * - "-" hyphen-minus and "−" minus sign
         * - "‐" hyphen, "‑" non-breaking hyphen, "‒" figure dash, "–" en dash: typeset or
         *   OCR'd stand-ins for a minus
         * - "▲" and "△": the Japanese convention for a negative amount ("▲500円" = 500 yen off)
         *
         * Not included: "—" em dash (used as a decorative separator, "— 500") and "▼"/"▽",
         * which mark a decrease on some tags but a highlight or bullet on others.
         */
        private val MINUS_CHARS = setOf('-', '−', '‐', '‑', '‒', '–', '▲', '△')

        /**
         * Characters that mean an added amount (add-on, surcharge) before a price. NFKC already
         * maps "＋", "﹢" and "⁺" to "+".
         */
        private val PLUS_CHARS = setOf('+')

        /**
         * Finds the sign printed before a price. Looks in the prefix [cleanPriceText] strips, so a
         * sign before or after a currency symbol counts: "-500", "-¥500", "¥-500", "＋100円",
         * "(−€2.50)", "▲500円". See [MINUS_CHARS] and [PLUS_CHARS].
         *
         * @param raw the OCR element's text, e.g. "-¥500".
         * @return "-" or "+"; "" if there is no sign, or if the prefix has both (ambiguous).
         */
        internal fun leadingSign(raw: String): String {
            val text = Normalizer.normalize(raw, Normalizer.Form.NFKC).trim()
            val prefix = leadingAffix.find(text)?.value ?: return ""
            val minus = prefix.any { it in MINUS_CHARS }
            val plus = prefix.any { it in PLUS_CHARS }
            return when {
                minus && !plus -> "-"
                plus && !minus -> "+"
                else -> ""
            }
        }

        /**
         * Prepares OCR text for [TextParser]: NFKC-normalizes it so full-width digits and
         * separators (e.g. "１，０００") become ASCII, then strips the currency prefix or suffix.
         *
         * @param raw the OCR element's text, e.g. "￥1,200" or "980円(税込)".
         * @return the number part, e.g. "1,200" or "980". ASCII letters and separators are kept,
         *   so non-prices like "A4" or ".99" still fail to parse.
         */
        internal fun cleanPriceText(raw: String): String =
            Normalizer.normalize(raw, Normalizer.Form.NFKC)
                .trim()
                .replace(leadingAffix, "")
                .replace(trailingAffix, "")

        /**
         * Heuristics for a number that parsed fine but is probably not a price. [raw] is the
         * element's text; [previous] and [next] are the neighbouring elements on the same line,
         * since ML Kit splits on whitespace ("20 %" arrives as two elements).
         *
         * Flags:
         * - percentages: "5.3%", "20 %", "8‰"
         * - a single decimal place: "5.3", "4,5" (ratings, measurements), unless a currency
         *   marker is attached ("$5.5", "5.5元")
         * - four or more decimal places: "0.1234" (coordinates, measurements)
         * - a unit or counter after the number: "500 g", "3 pcs", "25 °", "3個", "10分", "2개"
         * - a reference/quantity marker before it: "#12", "×2", "x 2", "Tel 0312", "Table 5", "第3"
         * - a leading zero on a whole number: "007", "0123" (IDs, codes)
         * - eight or more digits with no separators: barcodes, phone and order numbers
         *
         * Attached ASCII units ("500g", "2x") never get here: [cleanPriceText] keeps ASCII letters,
         * so the parser already rejects them.
         *
         * @param raw the element's text.
         * @param previous the element before it on the same line, or null if it's the first.
         * @param next the element after it on the same line, or null if it's the last.
         * @return true if any of the flags above applies.
         */
        internal fun isLikelyNotPrice(raw: String, previous: String?, next: String?): Boolean {
            val text = Normalizer.normalize(raw, Normalizer.Form.NFKC).trim()
            val prefix = leadingAffix.find(text)?.value.orEmpty()
            val suffix = trailingAffix.find(text)?.value.orEmpty()
            val core = text.removePrefix(prefix).removeSuffix(suffix)
                .filterNot { it.isWhitespace() || it == '\'' || it == '’' }
            val prevToken = previous?.toToken()
            val nextToken = next?.toToken()

            val hasCurrencyMarker = (prefix + suffix).any { it.isCurrencyMarker() } ||
                prevToken?.isCurrencyToken() == true || nextToken?.isCurrencyToken() == true

            val isPercent = suffix.firstOrNull() in PERCENT_CHARS ||
                nextToken?.firstOrNull() in PERCENT_CHARS

            val hasUnitAfter = suffix.firstOrNull()?.let { it in COUNTER_CHARS || it == '°' } == true ||
                nextToken != null && (nextToken in UNIT_WORDS || nextToken.firstOrNull() in COUNTER_CHARS)

            val hasReferenceBefore = prefix.any { it in REFERENCE_PREFIX_CHARS } ||
                prevToken != null && (prevToken in REFERENCE_WORDS || prevToken.lastOrNull() == '#')

            return isPercent ||
                hasUnitAfter ||
                hasReferenceBefore ||
                (!hasCurrencyMarker && singleDecimal.containsMatchIn(core)) ||
                manyDecimals.containsMatchIn(core) ||
                leadingZero.containsMatchIn(core) ||
                (core.length >= LONG_DIGIT_RUN && core.all { it in '0'..'9' })
        }

        /** Last separator followed by exactly one digit: "5.3", "4,5", "1.234,5". */
        private val singleDecimal = Regex("""[.,·]\d$""")
        private val manyDecimals = Regex("""[.,·]\d{4,}$""")
        /** Whole numbers starting with 0 ("007"); "0.50" is not matched. */
        private val leadingZero = Regex("""^0\d""")
        private const val LONG_DIGIT_RUN = 8

        private val PERCENT_CHARS = setOf('%', '‰')

        /** CJK currency markers that are not Unicode currency symbols (¥, ₩, $ etc. are). */
        private val CJK_CURRENCY_CHARS = setOf('円', '元', '圆', '塊', '块', '원')

        /**
         * Checks whether a character marks a currency.
         *
         * @receiver the character to check.
         * @return true for Unicode currency symbols (¥, $, €, ₩ ...) and [CJK_CURRENCY_CHARS].
         */
        private fun Char.isCurrencyMarker() =
            this in CJK_CURRENCY_CHARS || Character.getType(this) == Character.CURRENCY_SYMBOL.toInt()

        /**
         * Checks whether a whole OCR element is a currency marker, e.g. "¥" or "円" written apart
         * from the number.
         *
         * @receiver a token from [toToken].
         * @return true if it is non-empty and every character is a currency marker.
         */
        private fun String.isCurrencyToken() = isNotEmpty() && all { it.isCurrencyMarker() }

        /**
         * Normalizes a neighbouring OCR element for comparison with the word and character lists.
         *
         * @receiver the element's raw text, e.g. "(Tel:".
         * @return the text NFKC-normalized, trimmed and lowercased, with leading brackets and
         *   trailing punctuation removed, e.g. "tel".
         */
        private fun String.toToken(): String =
            Normalizer.normalize(this, Normalizer.Form.NFKC).trim().lowercase()
                .trimStart('(', '[')
                .trimEnd('.', ':', ';', ',', ')', ']')

        /** Units that may follow a number as a separate word (lowercase). */
        private val UNIT_WORDS = setOf(
            // weight / volume / length
            "g", "kg", "mg", "lb", "lbs", "oz", "ml", "cl", "dl", "l", "ltr", "gal",
            "mm", "cm", "m", "km", "in", "ft", "yd", "mi", "sqm", "sqft",
            // energy / electrical / data
            "cal", "kcal", "kj", "w", "kw", "kwh", "v", "mah", "hz", "ghz", "kb", "mb", "gb", "tb", "mp",
            // speed / time / temperature
            "mph", "kmh", "km/h", "rpm", "fps", "s", "sec", "min", "mins", "h", "hr", "hrs",
            "day", "days", "yr", "yrs", "°", "°c", "°f",
            // counts
            "x", "pc", "pcs", "pk", "ct", "pt", "pts", "ppm",
        )

        /** Japanese/Chinese/Korean counters and units that follow a number ("3個", "10分", "2개"). */
        private val COUNTER_CHARS = setOf(
            // Japanese / Chinese counters
            '個', '个', '本', '枚', '杯', '名', '人', '点', '件', '回', '次', '皿', '貫', '品', '玉', '冊', '台',
            '匹', '頭', '羽', '足', '着', '組', '箱', '袋', '缶', '瓶', '粒', '切', '歳', '才', '位', '份',
            // time, order, ratio, temperature, weight
            '時', '分', '秒', '日', '月', '年', '週', '号', '番', '階', '楼', '度', '倍', '割', '斤', '克',
            // Korean counters and units
            '개', '명', '병', '잔', '인', '분', '시', '년', '월', '일', '회', '층', '번',
        )

        /** Characters before a number that mark it as a reference or quantity ("#12", "×2", "第3"). */
        private val REFERENCE_PREFIX_CHARS = setOf('#', '×', '第')

        /** Words before a number that mark it as a reference or quantity (lowercase). */
        private val REFERENCE_WORDS = setOf(
            "#", "x", "×", "no", "nr", "tel", "phone", "fax", "qty", "table", "page", "p", "vol",
            "room", "rm", "gate", "seat", "order", "id", "ref", "invoice", "receipt", "item",
            "数量", "電話", "番号", "卓", "席", "第", "訂單", "수량", "전화",
        )
    }
}
