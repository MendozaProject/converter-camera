package com.devsquid.convertercamera.business

import com.devsquid.convertercamera.business.MLKitTextScanner.GrayMode

// Constants used by MLKitTextScanner: image preprocessing, OCR sizing, and the character and
// word lists behind cleanPriceText, leadingSign and isLikelyNotPrice.

// ---- Image preprocessing ----

/**
 * Fraction of pixels allowed to clip at each end of the percentile contrast stretch. Ignores a few
 * specular highlights or deep shadows that would otherwise pin the range open. Kept small, since
 * the text itself can be well under 1% of a frame.
 */
internal const val STRETCH_CLIP_FRACTION = 0.005f

/**
 * Largest contrast gain the percentile stretch may apply (output range / input range). Stops an
 * almost flat image (blank wall, out-of-focus frame) from turning sensor noise into speckle.
 */
internal const val MAX_STRETCH_GAIN = 4f

/** Strength of the Laplacian sharpening (0 = none). Too high amplifies sensor noise. */
internal const val SHARPEN_AMOUNT = 0.6f

/** Luma first: it is the reference, and wins when both passes read the same spot differently. */
internal val PASSES = listOf(GrayMode.LUMA, GrayMode.DARKEST_CHANNEL)

// ---- OCR sizing and confidence ----

/**
 * Elements ML Kit is no more sure of than this are kept but flagged as likely not a price (hidden
 * by default), and lose to a confident reading of the same spot in another pass.
 */
internal const val MIN_ELEMENT_CONFIDENCE = 0.5f

/**
 * Longest side, in pixels, of the image passed to ML Kit. Full camera frames (~4000px) are
 * far more than text recognition needs; 2048 keeps small price digits well above ML Kit's
 * recommended minimum character height while cutting pixel count roughly 4x.
 */
internal const val MAX_OCR_DIMENSION = 2048

/**
 * JPEG decode sampling stops before the longer side drops below this, so a ~4000px frame
 * decodes at half size (~2000px) rather than a quarter (~1000px, too small for small text).
 */
internal const val MIN_SAMPLED_DIMENSION = MAX_OCR_DIMENSION * 3 / 4

// ---- Price text cleaning ----

/**
 * Prefix/suffix to drop: everything except ASCII digits and the decimal/grouping separators.
 * Removes 円, 元, 원, ¥, €, $, (税込), currency words ("yen", "USD") and any other attached text
 * ("g", "A"), so "1000yen", "500g" and "A4" all parse; isLikelyNotPrice then flags attached
 * text that isn't a currency word. Separators are kept so ".99" stays malformed instead of
 * turning into 99.
 */
internal val leadingAffix = Regex("""^[^0-9.,·]+""")
internal val trailingAffix = Regex("""[^0-9.,·]+$""")

/**
 * Currency names and codes that may be written against or next to the number ("1000yen",
 * "USD5", "NT$300", "5 euros"), lowercase. Attached to a number, they mark it as a price rather
 * than flagging it as text mixed with a number.
 */
internal val CURRENCY_WORDS = setOf(
    "yen", "en", "jpy", "usd", "us", "dollar", "dollars", "eur", "euro", "euros", "gbp",
    "won", "krw", "yuan", "rmb", "cny", "hkd", "hk", "twd", "ntd", "nt", "sgd", "aud",
    "cad", "nzd", "chf", "thb", "baht", "inr", "rs", "php", "peso", "pesos", "vnd", "dong",
    "idr", "rp", "myr", "mxn",
)

/**
 * One whole [CURRENCY_WORDS] entry, case-insensitive, longest first ("dollars" before "dollar").
 * Whole word only: the "en" in "len" or "end" doesn't match.
 */
internal val CURRENCY_WORD = Regex(
    "(?<![A-Za-z])(?i:" + CURRENCY_WORDS.sortedByDescending { it.length }.joinToString("|") + ")(?![A-Za-z])"
)

/** CJK currency markers that are not Unicode currency symbols (¥, ₩, $ etc. are). */
internal val CJK_CURRENCY_CHARS = setOf('円', '元', '圆', '塊', '块', '원')

// ---- Signs ----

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
internal val MINUS_CHARS = setOf('-', '−', '‐', '‑', '‒', '–', '▲', '△')

/**
 * Characters that mean an added amount (add-on, surcharge) before a price. NFKC already
 * maps "＋", "﹢" and "⁺" to "+".
 */
internal val PLUS_CHARS = setOf('+')

// ---- Not-a-price heuristics ----

/** Last separator followed by exactly one digit: "5.3", "4,5", "1.234,5". */
internal val singleDecimal = Regex("""[.,·]\d$""")

/** Four or more digits after the last separator: "0.1234". */
internal val manyDecimals = Regex("""[.,·]\d{4,}$""")

/** Whole numbers starting with 0 ("007"); "0.50" is not matched. */
internal val leadingZero = Regex("""^0\d""")

/** Digit runs at least this long with no separators are treated as codes, not prices. */
internal const val LONG_DIGIT_RUN = 8

internal val PERCENT_CHARS = setOf('%', '‰')

/** Units that may follow a number as a separate word (lowercase). */
internal val UNIT_WORDS = setOf(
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
internal val COUNTER_CHARS = setOf(
    // Japanese / Chinese counters
    '個', '个', '本', '枚', '杯', '名', '人', '点', '件', '回', '次', '皿', '貫', '品', '玉', '冊', '台',
    '匹', '頭', '羽', '足', '着', '組', '箱', '袋', '缶', '瓶', '粒', '切', '歳', '才', '位', '份',
    // time, order, ratio, temperature, weight
    '時', '分', '秒', '日', '月', '年', '週', '号', '番', '階', '楼', '度', '倍', '割', '斤', '克',
    // Korean counters and units
    '개', '명', '병', '잔', '인', '분', '시', '년', '월', '일', '회', '층', '번',
)

/** Characters before a number that mark it as a reference or quantity ("#12", "×2", "第3"). */
internal val REFERENCE_PREFIX_CHARS = setOf('#', '×', '第')

/** Words before a number that mark it as a reference or quantity (lowercase). */
internal val REFERENCE_WORDS = setOf(
    "#", "x", "×", "no", "nr", "tel", "phone", "fax", "qty", "table", "page", "p", "vol",
    "room", "rm", "gate", "seat", "order", "id", "ref", "invoice", "receipt", "item",
    "数量", "電話", "番号", "卓", "席", "第", "訂單", "수량", "전화",
)
