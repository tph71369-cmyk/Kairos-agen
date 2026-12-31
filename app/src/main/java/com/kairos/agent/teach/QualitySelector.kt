package com.kairos.agent.teach

import java.util.Locale
import kotlin.math.roundToInt

/**
 * Candidate file/button item extracted from Telegram search or bot results.
 */
data class QualityCandidate(
    val id: String,
    val text: String = "",
    val contentDesc: String = "",
    val caption: String = "",
    val buttonLabel: String = "",
    val nodeId: Int? = null
) {
    val combinedText: String
        get() = listOf(text, contentDesc, caption, buttonLabel)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(" | ")
}

/**
 * Result returned by [QualitySelector.selectBest] with score breakdown and a concise reason string
 * suitable for logs and `.jsonl` traces.
 */
data class QualitySelectionResult(
    val candidate: QualityCandidate,
    val score: Int,
    val reason: String,
    val parsedSizeMb: Double? = null,
    val resolutionTag: String = "",
    val isCamOrLowQuality: Boolean = false
)

/**
 * Deterministic scorer for selecting the best movie/video file candidate in Telegram bot results.
 *
 * Scoring weights:
 * - Resolution: `2160p`/`4K` (+400) > `1080p`/`FHD` (+300) > `720p`/`HD` (+200) > `480p` (+100)
 * - Low-quality release penalty: `CAM`/`TS`/`HDCAM`/`SCR` (-500 unless no non-CAM alternative exists)
 * - Source bonus: `REMUX`/`BluRay`/`WEB-DL` (+60)
 * - Codec bonus: `HEVC`/`x265`/`AV1` (+30)
 * - Dynamic range / bit depth bonus: `10bit`/`HDR`/`DV` (+20)
 * - Audio bonus: `AAC`/`DDP`/`DTS` (+15)
 * - Size tie-breaker: parse `MB`/`GB`, penalize tiny fake/sample files (`< 250 MB` for a movie: -250),
 *   add capped size bonus (or invert bonus when [preferSmaller] is `true`).
 */
object QualitySelector {

    const val MIN_MOVIE_SIZE_MB = 250.0
    const val FAKE_SMALL_FILE_PENALTY = -250
    const val CAM_PENALTY = -500
    const val MAX_SIZE_TIEBREAKER_BONUS = 50

    private val res2160Regex = Regex("""\b(?:2160p|4k|uhd)\b""", RegexOption.IGNORE_CASE)
    private val res1080Regex = Regex("""\b(?:1080p|1080i|fhd)\b""", RegexOption.IGNORE_CASE)
    private val res720Regex = Regex("""\b(?:720p|hdrip|hd)\b""", RegexOption.IGNORE_CASE)
    private val res480Regex = Regex("""\b(?:480p|sd)\b""", RegexOption.IGNORE_CASE)

    private val camRegex = Regex("""\b(?:hdcam|camrip|cam|hdts|telesync|ts|dvdscr|hdscr|scr|pre-?dvd)\b""", RegexOption.IGNORE_CASE)
    private val sourceRegex = Regex("""\b(?:remux|blu-?ray|bdrip|brrip|web-?dl)\b""", RegexOption.IGNORE_CASE)
    private val codecRegex = Regex("""\b(?:hevc|x265|h\.?265|av1)\b""", RegexOption.IGNORE_CASE)
    private val hdrRegex = Regex("""\b(?:10-?bit|hdr10\+?|hdr|dolby\s*vision|\bdv\b)\b""", RegexOption.IGNORE_CASE)
    private val audioRegex = Regex("""\b(?:aac|ddp\s*5\.1|ddp|eac3|dts-?hd|dts)\b""", RegexOption.IGNORE_CASE)
    private val sampleHintRegex = Regex("""\b(?:sample|trailer|teaser|promo|clip)\b""", RegexOption.IGNORE_CASE)

    private val sizeRegex = Regex("""(\d+(?:[.,]\d+)?)\s*(tb|gb|mb|gib|mib)\b""", RegexOption.IGNORE_CASE)

    /**
     * Scores a single candidate and returns a [QualitySelectionResult].
     * When [hasCleanAlternative] is `true`, CAM/TS/HDCAM/SCR receives [CAM_PENALTY].
     */
    fun scoreCandidate(
        candidate: QualityCandidate,
        preferSmaller: Boolean = false,
        hasCleanAlternative: Boolean = true
    ): QualitySelectionResult {
        val blob = candidate.combinedText
        val reasons = mutableListOf<String>()
        var score = 0

        val resolutionTag: String
        when {
            res2160Regex.containsMatchIn(blob) -> {
                score += 400
                resolutionTag = "2160p"
                reasons.add("2160p(+400)")
            }
            res1080Regex.containsMatchIn(blob) -> {
                score += 300
                resolutionTag = "1080p"
                reasons.add("1080p(+300)")
            }
            res720Regex.containsMatchIn(blob) -> {
                score += 200
                resolutionTag = "720p"
                reasons.add("720p(+200)")
            }
            res480Regex.containsMatchIn(blob) -> {
                score += 100
                resolutionTag = "480p"
                reasons.add("480p(+100)")
            }
            else -> {
                resolutionTag = "unknown"
            }
        }

        val isCam = camRegex.containsMatchIn(blob)
        if (isCam) {
            if (hasCleanAlternative) {
                score += CAM_PENALTY
                reasons.add("CAM/TS($CAM_PENALTY)")
            } else {
                reasons.add("CAM/TS(only-opt)")
            }
        }

        val sourceMatch = sourceRegex.find(blob)?.value
        if (sourceMatch != null) {
            score += 60
            reasons.add("${sourceMatch.uppercase(Locale.US)}(+60)")
        }

        val codecMatch = codecRegex.find(blob)?.value
        if (codecMatch != null) {
            score += 30
            reasons.add("${codecMatch.uppercase(Locale.US)}(+30)")
        }

        val hdrMatch = hdrRegex.find(blob)?.value
        if (hdrMatch != null) {
            score += 20
            reasons.add("${hdrMatch.uppercase(Locale.US)}(+20)")
        }

        val audioMatch = audioRegex.find(blob)?.value
        if (audioMatch != null) {
            score += 15
            reasons.add("${audioMatch.uppercase(Locale.US)}(+15)")
        }

        val sizeMb = parseSizeMb(blob)
        if (sizeMb != null) {
            val formattedSize = formatSize(sizeMb)
            if (sizeMb < MIN_MOVIE_SIZE_MB) {
                score += FAKE_SMALL_FILE_PENALTY
                reasons.add("tiny:$formattedSize($FAKE_SMALL_FILE_PENALTY)")
            } else {
                val gb = sizeMb / 1024.0
                val sizeBonus = if (preferSmaller) {
                    // Reward compact genuine movie encodes (e.g. ~0.8GB..3GB) while keeping cap at +50.
                    ((MAX_SIZE_TIEBREAKER_BONUS - (gb * 6.0)).roundToInt()).coerceIn(0, MAX_SIZE_TIEBREAKER_BONUS)
                } else {
                    // Reward fuller bitrate files smoothly up to +50 (saturates around ~10GB).
                    (gb * 5.0).roundToInt().coerceIn(0, MAX_SIZE_TIEBREAKER_BONUS)
                }
                score += sizeBonus
                val mode = if (preferSmaller) "small" else "size"
                reasons.add("$mode:$formattedSize(+$sizeBonus)")
            }
        }

        if (sampleHintRegex.containsMatchIn(blob)) {
            score += FAKE_SMALL_FILE_PENALTY
            reasons.add("sample($FAKE_SMALL_FILE_PENALTY)")
        }

        val reason = buildString {
            append("score=").append(score)
            if (reasons.isNotEmpty()) {
                append(" [").append(reasons.joinToString(", ")).append("]")
            } else {
                append(" [fallback]")
            }
        }
        return QualitySelectionResult(
            candidate = candidate,
            score = score,
            reason = reason,
            parsedSizeMb = sizeMb,
            resolutionTag = resolutionTag,
            isCamOrLowQuality = isCam
        )
    }

    /**
     * Ranks all non-empty candidates and returns the winning [QualitySelectionResult], or `null`
     * if [candidates] is empty.
     */
    fun selectBest(
        candidates: List<QualityCandidate>,
        preferSmaller: Boolean = false
    ): QualitySelectionResult? {
        val valid = candidates.filter { it.combinedText.isNotBlank() }
        if (valid.isEmpty()) return null
        val hasCleanAlt = valid.any { !camRegex.containsMatchIn(it.combinedText) }
        return valid
            .map { scoreCandidate(it, preferSmaller = preferSmaller, hasCleanAlternative = hasCleanAlt) }
            .sortedWith(
                compareByDescending<QualitySelectionResult> { it.score }
                    .thenBy {
                        if (preferSmaller) {
                            it.parsedSizeMb ?: Double.MAX_VALUE
                        } else {
                            -(it.parsedSizeMb ?: 0.0)
                        }
                    }
            )
            .firstOrNull()
    }

    /** Parses the largest plausible file size token (`MB`, `GB`, `MiB`, `GiB`, `TB`) into megabytes. */
    fun parseSizeMb(raw: String): Double? {
        val matches = sizeRegex.findAll(raw).toList()
        if (matches.isEmpty()) return null
        val values = matches.mapNotNull { m ->
            val num = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return@mapNotNull null
            if (num <= 0.0) return@mapNotNull null
            when (m.groupValues[2].lowercase(Locale.US)) {
                "tb" -> num * 1024.0 * 1024.0
                "gb", "gib" -> num * 1024.0
                "mb", "mib" -> num
                else -> null
            }
        }
        return values.maxOrNull()
    }

    private fun formatSize(sizeMb: Double): String = if (sizeMb >= 1024.0) {
        String.format(Locale.US, "%.2fGB", sizeMb / 1024.0)
    } else {
        String.format(Locale.US, "%.0fMB", sizeMb)
    }
}
