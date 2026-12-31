package com.kairos.agent.security

import java.security.SecureRandom
import kotlin.math.log2
import kotlin.math.pow

enum class PasswordTier(val label: String) {
    VERY_WEAK("Very Weak"),
    WEAK("Weak"),
    FAIR("Fair"),
    STRONG("Strong"),
    FORTRESS("Fortress")
}

data class PasswordAuditResult(
    val score: Int,               // 0..100
    val entropyBits: Double,
    val tier: PasswordTier,
    val estimatedCrackTime: String,
    val warnings: List<String>,
    val suggestions: List<String>
)

/**
 * 100% offline password strength analyzer & generator.
 * Never logs, persists, or transmits any inspected password.
 */
object PasswordStrengthLab {
    private val rng = SecureRandom()

    private val COMMON_WORDS = setOf(
        "password", "pass", "admin", "qwerty", "letmein", "welcome", "dragon",
        "monkey", "master", "login", "secret", "india", "wifi", "home",
        "kairos", "iloveyou", "sunshine", "football", "princess", "123456",
        "12345678", "123456789", "111111", "000000", "abcdef", "asdfgh", "zxcvbn"
    )

    private val KEYBOARD_WALKS = listOf(
        "qwerty", "asdfgh", "zxcvbn", "12345", "23456", "34567", "45678", "56789",
        "09876", "98765", "abcde", "poiuyt", "lkjhgf", "mnbvcx"
    )

    private const val LOWER = "abcdefghijklmnopqrstuvwxyz"
    private const val UPPER = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
    private const val DIGITS = "0123456789"
    private const val SYMBOLS = "!@#$%^&*()-_=+[]{}|;:,.<>?"

    fun analyze(password: String): PasswordAuditResult {
        if (password.isEmpty()) {
            return PasswordAuditResult(
                score = 0,
                entropyBits = 0.0,
                tier = PasswordTier.VERY_WEAK,
                estimatedCrackTime = "Instant",
                warnings = listOf("Password is empty."),
                suggestions = listOf("Use at least 14 characters mixing words or random symbols.")
            )
        }

        val hasLower = password.any { it.isLowerCase() }
        val hasUpper = password.any { it.isUpperCase() }
        val hasDigit = password.any { it.isDigit() }
        val hasSymbol = password.any { !it.isLetterOrDigit() }

        var charsetSize = 0
        if (hasLower) charsetSize += 26
        if (hasUpper) charsetSize += 26
        if (hasDigit) charsetSize += 10
        if (hasSymbol) charsetSize += 32
        if (charsetSize == 0) charsetSize = 26

        val lower = password.lowercase()
        val warnings = mutableListOf<String>()
        val suggestions = mutableListOf<String>()

        var penaltyBits = 0.0

        if (password.length < 8) {
            warnings.add("Too short (${password.length} characters).")
            suggestions.add("Aim for 14+ characters.")
            penaltyBits += 12.0
        } else if (password.length < 12) {
            suggestions.add("Adding a few more characters dramatically boosts resistance.")
        }

        if (lower in COMMON_WORDS || COMMON_WORDS.any { it.length >= 5 && lower.contains(it) }) {
            warnings.add("Contains a commonly guessed word or sequence.")
            suggestions.add("Avoid dictionary words, names, or common phrases.")
            penaltyBits += 24.0
        }

        if (KEYBOARD_WALKS.any { lower.contains(it) }) {
            warnings.add("Contains a keyboard or numeric sequence.")
            penaltyBits += 16.0
        }

        val repeatedRuns = Regex("(.)\\1{2,}").findAll(password).count()
        if (repeatedRuns > 0) {
            warnings.add("Contains repeated characters.")
            penaltyBits += repeatedRuns * 8.0
        }

        val uniqueRatio = password.toSet().size.toDouble() / password.length.toDouble()
        if (uniqueRatio < 0.55) {
            warnings.add("Low character variety.")
            penaltyBits += 10.0
        }

        val rawEntropy = password.length * log2(charsetSize.toDouble())
        val effectiveEntropy = (rawEntropy - penaltyBits).coerceAtLeast(0.0)

        val score = ((effectiveEntropy / 96.0) * 100.0).toInt().coerceIn(0, 100)
        val tier = when {
            score < 22 -> PasswordTier.VERY_WEAK
            score < 42 -> PasswordTier.WEAK
            score < 64 -> PasswordTier.FAIR
            score < 84 -> PasswordTier.STRONG
            else -> PasswordTier.FORTRESS
        }

        if (!hasUpper) suggestions.add("Add uppercase letters.")
        if (!hasDigit) suggestions.add("Add numbers.")
        if (!hasSymbol) suggestions.add("Add symbols like ! # $ %.")
        if (suggestions.isEmpty() && tier != PasswordTier.FORTRESS) {
            suggestions.add("Length is your strongest lever — try 16+ characters.")
        }

        return PasswordAuditResult(
            score = score,
            entropyBits = (effectiveEntropy * 10).toInt() / 10.0,
            tier = tier,
            estimatedCrackTime = formatCrackTime(effectiveEntropy),
            warnings = warnings.distinct(),
            suggestions = suggestions.distinct().take(3)
        )
    }

    /** Generates a cryptographically strong password guaranteed to include enabled classes. */
    fun generate(
        length: Int = 18,
        includeSymbols: Boolean = true,
        includeDigits: Boolean = true,
        includeUpper: Boolean = true
    ): String {
        val len = length.coerceIn(10, 48)
        val pools = mutableListOf(LOWER)
        if (includeUpper) pools.add(UPPER)
        if (includeDigits) pools.add(DIGITS)
        if (includeSymbols) pools.add(SYMBOLS)

        val allChars = pools.joinToString("")
        val chars = mutableListOf<Char>()
        // Guarantee at least one character from each selected pool
        pools.forEach { pool -> chars.add(pool[rng.nextInt(pool.length)]) }
        while (chars.size < len) {
            chars.add(allChars[rng.nextInt(allChars.length)])
        }
        // Fisher-Yates shuffle with SecureRandom
        for (i in chars.lastIndex downTo 1) {
            val j = rng.nextInt(i + 1)
            val tmp = chars[i]
            chars[i] = chars[j]
            chars[j] = tmp
        }
        return chars.joinToString("")
    }

    /** Estimates offline cracking time assuming 10 billion guesses/sec (modern GPU cluster). */
    private fun formatCrackTime(entropyBits: Double): String {
        if (entropyBits <= 18.0) return "Instant"
        val guesses = 2.0.pow((entropyBits - 1.0).coerceAtMost(200.0))
        val seconds = guesses / 1e10
        return when {
            seconds < 1 -> "Under 1 second"
            seconds < 60 -> "${seconds.toInt()} seconds"
            seconds < 3_600 -> "${(seconds / 60).toInt()} minutes"
            seconds < 86_400 -> "${(seconds / 3_600).toInt()} hours"
            seconds < 31_536_000 -> "${(seconds / 86_400).toInt()} days"
            seconds < 31_536_000.0 * 1_000 -> "${(seconds / 31_536_000.0).toInt()} years"
            seconds < 31_536_000.0 * 1_000_000 -> "${(seconds / (31_536_000.0 * 1_000)).toInt()}K years"
            seconds < 31_536_000.0 * 1_000_000_000 -> "${(seconds / (31_536_000.0 * 1_000_000)).toInt()}M years"
            else -> "Centuries+"
        }
    }
}
