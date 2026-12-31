package com.kairos.agent.core

import com.kairos.agent.device.UiSnapshot
import java.util.Locale

/**
 * Privacy guard ensuring Kairos NEVER reads, sends to an LLM, or logs:
 * - Banking, UPI, wallet, and payment app screens
 * - Password fields (`isPassword = true`)
 * - OTP / verification codes, PINs, CVVs, and payment card numbers
 */
object PrivacyScreenGuard {

    const val REDACTED_PASSWORD = "[REDACTED_PASSWORD]"
    const val REDACTED_OTP = "[REDACTED_OTP]"
    const val REDACTED_CARD = "[REDACTED_CARD]"
    const val REDACTED_SENSITIVE_SCREEN = "[REDACTED: Sensitive banking/payment screen — not read or logged]"

    private val sensitivePackageTokens = listOf(
        "bank", "banking", "upi", "wallet", "paytm", "phonepe", "gpay",
        "nbu.paisa", "bhim", "yono", "sbi", "hdfc", "icici", "axis",
        "kotak", "federal", "canara", "bob", "pnb", "unionbank", "idfc",
        "indusind", "yesbank", "rbl", "cred", "mobikwik", "freecharge",
        "amazonpay", "slice", "jupiter", "fi.money", "groww", "zerodha",
        "kite", "upstox", "angelone", "paypal", "stripe", "venmo", "cashapp",
        "revolut", "wise", "chase", "wellsfargo", "bofa", "citibank",
        "passwordmanager", "bitwarden", "1password", "keepass", "lastpass",
        "authenticator", "authy"
    )

    private val otpContextRegex = Regex(
        """\b(?:otp|one[\s-]?time[\s-]?(?:password|passcode|pin|code)|verification\s+code|security\s+code|auth\s+code|cvv|cvc|atm\s+pin|upi\s+pin|mpin|tpin|passcode)\b""",
        RegexOption.IGNORE_CASE
    )

    private val otpCodeRegex = Regex(
        """\b\d{4,8}\b"""
    )

    private val cardNumberRegex = Regex(
        """\b(?:\d[ -]*?){13,19}\b"""
    )

    private val passwordAssignmentRegex = Regex(
        """\b(password|passwd|pwd|pin|mpin|upi\s*pin|cvv|cvc|otp|secret|api[_\s-]?key|token)\s*[:=]\s*\S+""",
        RegexOption.IGNORE_CASE
    )

    /** Returns true if [packageName] belongs to a banking, UPI, wallet, password manager, or authenticator app. */
    fun isSensitivePackage(packageName: String): Boolean {
        val pkg = packageName.trim().lowercase(Locale.US)
        if (pkg.isEmpty()) return false
        return sensitivePackageTokens.any { token -> pkg.contains(token) }
    }

    /** Returns true when reading/logging the screen should be blocked completely. */
    fun shouldBlockScreenRead(packageName: String): Boolean = isSensitivePackage(packageName)

    /** Returns true if [text] looks like it contains an OTP/PIN/CVV/password secret or card number. */
    fun containsSensitiveSecret(text: String): Boolean {
        if (text.isBlank()) return false
        if (passwordAssignmentRegex.containsMatchIn(text)) return true
        if (cardNumberRegex.containsMatchIn(text)) return true
        if (otpContextRegex.containsMatchIn(text) && otpCodeRegex.containsMatchIn(text)) return true
        return false
    }

    /**
     * Redacts passwords, OTP codes, CVV/PIN values, and card numbers before text leaves the device
     * or hits any log file/buffer.
     */
    fun redactText(raw: String, isPassword: Boolean = false): String {
        if (isPassword) return REDACTED_PASSWORD
        if (raw.isEmpty()) return raw

        var out = passwordAssignmentRegex.replace(raw) { m ->
            val key = m.groupValues[1]
            "$key=$REDACTED_PASSWORD"
        }
        out = cardNumberRegex.replace(out, REDACTED_CARD)
        if (otpContextRegex.containsMatchIn(out)) {
            out = otpCodeRegex.replace(out, REDACTED_OTP)
        }
        return out
    }

    /**
     * Produces a privacy-safe screen snapshot:
     * - Banking/UPI/authenticator screens return an empty node list with a single redacted placeholder notice.
     * - Nodes containing OTP/card/password text are redacted in place.
     */
    fun sanitizeSnapshot(snapshot: UiSnapshot): UiSnapshot {
        if (shouldBlockScreenRead(snapshot.packageName)) {
            return UiSnapshot(
                packageName = snapshot.packageName,
                windowTitle = REDACTED_SENSITIVE_SCREEN,
                scrollSignature = "",
                nodes = emptyList(),
                updatedAtMs = snapshot.updatedAtMs
            )
        }
        val cleanNodes = snapshot.nodes.map { node ->
            val safeText = redactText(node.text, isPassword = false)
            val safeDesc = redactText(node.contentDescription, isPassword = false)
            if (safeText == node.text && safeDesc == node.contentDescription) node
            else node.copy(text = safeText, contentDescription = safeDesc)
        }
        val safeTitle = redactText(snapshot.windowTitle, isPassword = false)
        return snapshot.copy(windowTitle = safeTitle, nodes = cleanNodes)
    }

    /** Redacts a log message string before storing in memory or disk logs. */
    fun redactForLog(message: String): String = redactText(message, isPassword = false)
}
