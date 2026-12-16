package com.devsquid.convertercamera.business

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.RectF
import androidx.camera.core.ImageProxy
import androidx.core.graphics.scale
import com.devsquid.convertercamera.business.MLKitTextScanner.Companion.toToken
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
import kotlin.math.roundToInt

/**
 * Price scanner backed by on-device ML Kit text recognition.
 *
 * The Latin recognizer has no glyphs for CJK currency markers such as 円/元/원 and tends to read
 * them as a similar-looking digit or letter (e.g. "1000円" -> "10007"). To avoid that, the
 * recognizer is chosen from the source currency's script ([OcrScript.forCurrency]); every
 * non-Latin model also recognizes Latin text. Any prefix or suffix left on a price is then
 * removed by [cleanPriceText] before parsing; if it contained letters ("1000yen", "500g"), the
 * price is flagged by [isLikelyNotPrice].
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
        /** Result of the [isLikelyNotPrice] heuristics, or true if not [confident]. */
        val likelyNotPrice: Boolean,
        /** "-" or "+" printed before the number (see [leadingSign]), else "". */
        val sign: String = "",
        /**
         * False if ML Kit's confidence was at or below [MIN_ELEMENT_CONFIDENCE]. Such candidates
         * are flagged [likelyNotPrice] and lose to a confident reading of the same spot.
         */
        val confident: Boolean = true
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
     * @return one list with every candidate any pass found, duplicates removed. A confident
     *   reading of a spot beats any low-confidence one.
     */
    private fun mergeCandidatePasses(passes: List<List<PriceCandidate>>): List<PriceCandidate> =
        mergePasses(
            passes,
            box = { FrameVoter.Box(it.rect.left, it.rect.top, it.rect.right, it.rect.bottom) },
            value = { it.value },
            trusted = { it.confident }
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
     * 2. Stretches contrast to this image's own grey range ([stretchLut]), so text separates from
     *    the background whether the frame is dark, washed out or mid-grey.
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

        // Pass 1: grayscale, plus a histogram for the contrast stretch. Bytes instead of ints:
        // a quarter of the memory.
        val gray = ByteArray(w * h)
        val histogram = IntArray(256)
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
            gray[i] = level.toByte()
            histogram[level]++
        }

        // Pass 2: contrast stretch to this image's percentile range.
        val lut = stretchLut(histogram)
        for (i in gray.indices) gray[i] = lut[gray[i].toInt() and 0xFF]

        // Pass 3: sharpen. Kernel = identity + amount * Laplacian:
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
     * Lines without a box are skipped. Elements at or below [MIN_ELEMENT_CONFIDENCE] are kept but
     * flagged [PriceCandidate.likelyNotPrice]: faint or low-contrast prices often land there.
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
                    val confident = element.confidence > MIN_ELEMENT_CONFIDENCE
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
                            likelyNotPrice = !confident || isLikelyNotPrice(
                                raw = element.text,
                                previous = elements.getOrNull(index - 1)?.text,
                                next = elements.getOrNull(index + 1)?.text
                            ),
                            sign = leadingSign(element.text),
                            confident = confident,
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

    /** Helpers exposed for tests and [HybridScanner]. Constants live in ScannerConstants.kt. */
    companion object {
        /**
         * Merges OCR passes over the *same* frame into one list: a price found by any pass is kept,
         * and one found by several passes at the same spot is kept once. When passes read the same
         * spot as different values, a [trusted] reading beats untrusted ones; otherwise the
         * earliest pass wins, so put the most reliable pass first.
         *
         * Reuses [FrameVoter]'s position matching with `minVotes = 1`. Its frame alignment is a
         * no-op here: the passes come from the same image, so matching boxes don't move.
         *
         * @param passes each pass's detections, most reliable pass first.
         * @param box returns a detection's box, used to match detections across passes.
         * @param value returns a detection's value, used to prefer same-value matches.
         * @param trusted returns false for a low-confidence detection, which loses to any trusted
         *   detection of a different value at the same spot.
         * @return the merged detections.
         */
        internal fun <T> mergePasses(
            passes: List<List<T>>,
            box: (T) -> FrameVoter.Box,
            value: (T) -> BigDecimal,
            trusted: (T) -> Boolean = { true }
        ): List<T> =
            FrameVoter(minVotes = 1)
                .vote(passes.map { pass ->
                    pass.map { FrameVoter.Detection(box(it), value(it), it, trusted(it)) }
                })
                .map { it.payload }

        /**
         * Builds a contrast-stretch lookup table from an image's grey-level histogram: the
         * [STRETCH_CLIP_FRACTION] percentile maps to 0, the 1 - [STRETCH_CLIP_FRACTION] percentile
         * to 255, linearly in between. Unlike a fixed curve around mid-grey, faint text in a light
         * (or dark) image is spread out instead of being clipped along with its background.
         *
         * The gain is capped at [MAX_STRETCH_GAIN]: a narrower range is widened around its middle,
         * so a nearly flat image isn't blown up into noise.
         *
         * @param histogram pixel count per grey level; 256 entries.
         * @return grey level (0..255) -> stretched grey level; identity for an empty histogram.
         */
        internal fun stretchLut(histogram: IntArray): ByteArray {
            val total = histogram.sum()
            if (total == 0) return ByteArray(256) { it.toByte() }
            val clip = (total * STRETCH_CLIP_FRACTION).toLong()

            // Lowest level with more than `clip` pixels at or below it, and the mirror at the top.
            var low = 0
            var count = 0L
            while (low < 255) {
                count += histogram[low]
                if (count > clip) break
                low++
            }
            var high = 255
            count = 0L
            while (high > 0) {
                count += histogram[high]
                if (count > clip) break
                high--
            }

            var lo = minOf(low, high).toFloat()
            var hi = maxOf(low, high).toFloat()
            val minRange = 255f / MAX_STRETCH_GAIN
            if (hi - lo < minRange) {
                val mid = (lo + hi) / 2
                lo = mid - minRange / 2
                hi = mid + minRange / 2
            }
            val gain = 255f / (hi - lo)
            return ByteArray(256) { level ->
                ((level - lo) * gain).roundToInt().coerceIn(0, 255).toByte()
            }
        }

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
         * separators (e.g. "１，０００") become ASCII, then strips any prefix or suffix around
         * the number: currency symbols and attached text alike.
         *
         * @param raw the OCR element's text, e.g. "￥1,200", "980円(税込)" or "1000yen".
         * @return the number part, e.g. "1,200", "980" or "1000". Separators are kept, so ".99"
         *   still fails to parse.
         */
        internal fun cleanPriceText(raw: String): String =
            Normalizer.normalize(raw, Normalizer.Form.NFKC)
                .trim()
                .replace(leadingAffix, "")
                .replace(trailingAffix, "")

        /**
         * Heuristics for a number that parsed fine but is probably not a price. [raw] is the
         * element's text; [previous] and [next] are the neighboring elements on the same line,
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
         * - letters attached to the number, other than a currency word: "500g", "A4", "2x",
         *   "1000yenx" ([cleanPriceText] strips them so the number still parses). Currency words
         *   ("1000yen", "USD5", "US$12.99") count as a currency marker instead.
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

            // Letters left after removing currency words are text mixed in with the number.
            val hasAttachedText = listOf(prefix, suffix).any { affix ->
                affix.replace(CURRENCY_WORD, "").any { it.isAlphabetLetter() }
            }

            val hasCurrencyMarker = (prefix + suffix).any { it.isCurrencyMarker() } ||
                CURRENCY_WORD.containsMatchIn(prefix) || CURRENCY_WORD.containsMatchIn(suffix) ||
                prevToken?.isCurrencyToken() == true || nextToken?.isCurrencyToken() == true

            val isPercent = suffix.firstOrNull() in PERCENT_CHARS ||
                nextToken?.firstOrNull() in PERCENT_CHARS

            val hasUnitAfter = suffix.firstOrNull()?.let { it in COUNTER_CHARS || it == '°' } == true ||
                nextToken != null && (nextToken in UNIT_WORDS || nextToken.firstOrNull() in COUNTER_CHARS)

            val hasReferenceBefore = prefix.any { it in REFERENCE_PREFIX_CHARS } ||
                prevToken != null && (prevToken in REFERENCE_WORDS || prevToken.lastOrNull() == '#')

            return hasAttachedText ||
                isPercent ||
                hasUnitAfter ||
                hasReferenceBefore ||
                (!hasCurrencyMarker && singleDecimal.containsMatchIn(core)) ||
                manyDecimals.containsMatchIn(core) ||
                leadingZero.containsMatchIn(core) ||
                (core.length >= LONG_DIGIT_RUN && core.all { it in '0'..'9' })
        }

        /**
         * Checks whether a character marks a currency.
         *
         * @receiver the character to check.
         * @return true for Unicode currency symbols (¥, $, €, ₩ ...) and [CJK_CURRENCY_CHARS].
         */
        private fun Char.isCurrencyMarker() =
            this in CJK_CURRENCY_CHARS || Character.getType(this) == Character.CURRENCY_SYMBOL.toInt()

        /**
         * Checks whether a character is a letter of an alphabetic script (Latin, Greek, Cyrillic),
         * i.e. part of a word or unit such as "yen", "g" or "pcs". CJK characters are excluded:
         * currency markers (円, 원) and counters (個) are handled separately, and annotations like
         * "(税込)" don't make a price doubtful.
         *
         * @receiver the character to check.
         * @return true for letters below U+0530.
         */
        private fun Char.isAlphabetLetter() = isLetter() && code < 0x0530

        /**
         * Checks whether a whole OCR element is a currency marker, e.g. "¥", "円" or "yen" written
         * apart from the number.
         *
         * @receiver a token from [toToken].
         * @return true if it is one of [CURRENCY_WORDS], or non-empty and every character is a
         *   currency marker.
         */
        private fun String.isCurrencyToken() =
            this in CURRENCY_WORDS || isNotEmpty() && all { it.isCurrencyMarker() }

        /**
         * Normalizes a neighboring OCR element for comparison with the word and character lists.
         *
         * @receiver the element's raw text, e.g. "(Tel:".
         * @return the text NFKC-normalized, trimmed and lowercased, with leading brackets and
         *   trailing punctuation removed, e.g. "tel".
         */
        private fun String.toToken(): String =
            Normalizer.normalize(this, Normalizer.Form.NFKC).trim().lowercase()
                .trimStart('(', '[')
                .trimEnd('.', ':', ';', ',', ')', ']')
    }
}
