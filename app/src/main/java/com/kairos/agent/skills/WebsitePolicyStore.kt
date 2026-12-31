package com.kairos.agent.skills

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

enum class WebsiteCategory(val label: String) {
    EDUCATIONAL("Educational"),
    SOCIAL_MEDIA("Social Media"),
    SHORT_FORM("Short-Form Entertainment"),
    GENERAL_DISTRACTION("General Distraction"),
    COMMUNICATION("Essential Comms"),
    CUSTOM("Custom")
}

enum class FirewallMode(val label: String, val summary: String) {
    BLOCKLIST("Blocklist Mode", "Blocks distraction domains & categories; allows everything else"),
    ALLOWLIST_STRICT("Strict Study Allowlist", "Allows ONLY your allowlist, essential comms & active movie grant")
}

data class WebsiteRule(
    val domain: String,
    val label: String = "",
    val category: WebsiteCategory = WebsiteCategory.CUSTOM,
    val enabled: Boolean = true,
    val isAllowlist: Boolean = false
)

data class WebsitePolicySnapshot(
    val mode: FirewallMode = FirewallMode.BLOCKLIST,
    val allowlist: List<WebsiteRule> = WebsitePolicyStore.DEFAULT_ALLOWLIST_RULES,
    val blocklist: List<WebsiteRule> = WebsitePolicyStore.DEFAULT_BLOCKLIST_RULES,
    val enabledCategories: Set<WebsiteCategory> = setOf(
        WebsiteCategory.SOCIAL_MEDIA,
        WebsiteCategory.SHORT_FORM,
        WebsiteCategory.GENERAL_DISTRACTION
    )
) {
    fun effectiveAllowDomains(extraTempAllow: Set<String> = emptySet()): Set<String> = buildSet {
        allowlist.filter { it.enabled }.forEach { add(StudyDomainFilter.normalize(it.domain)) }
        StudyDomainFilter.EXEMPT_DOMAINS.forEach { add(it) }
        extraTempAllow.forEach { d ->
            val norm = StudyDomainFilter.normalize(d)
            if (norm.isNotEmpty()) add(norm)
        }
    }

    fun effectiveBlockDomains(): Set<String> = blocklist
        .filter { it.enabled && it.category in enabledCategories || (it.enabled && it.category == WebsiteCategory.CUSTOM) }
        .map { StudyDomainFilter.normalize(it.domain) }
        .filter { it.isNotEmpty() }
        .toSet()
}

sealed interface DomainAddResult {
    data class Added(val rule: WebsiteRule) : DomainAddResult
    data class Invalid(val reason: String) : DomainAddResult
    data class Duplicate(val domain: String) : DomainAddResult
}

/**
 * Persistent editable website allowlist/blocklist store with domain validation, duplicate checks,
 * subdomain matching, starter distraction categories, educational presets, and JSON import/export.
 */
object WebsitePolicyStore {
    private const val PREFS_NAME = "kairos_website_policy"
    private const val KEY_POLICY_JSON = "policy_v1"

    const val DOH_DOT_QUIC_LIMITATION_NOTE =
        "Note: On-device DNS firewall filters standard DNS (UDP/53). Browsers or apps using encrypted DoH/DoT, Private DNS, or QUIC/HTTP3 bypass local DNS unless disabled in browser/system settings."

    private val DOMAIN_REGEX = Regex("""^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,24}$""")

    val EDUCATIONAL_PRESETS: List<WebsiteRule> = listOf(
        WebsiteRule("ncert.nic.in", "NCERT", WebsiteCategory.EDUCATIONAL, true, true),
        WebsiteRule("khanacademy.org", "Khan Academy", WebsiteCategory.EDUCATIONAL, true, true),
        WebsiteRule("wikipedia.org", "Wikipedia", WebsiteCategory.EDUCATIONAL, true, true),
        WebsiteRule("nta.ac.in", "NTA Exams", WebsiteCategory.EDUCATIONAL, true, true),
        WebsiteRule("nptel.ac.in", "NPTEL", WebsiteCategory.EDUCATIONAL, true, true),
        WebsiteRule("swayam.gov.in", "SWAYAM", WebsiteCategory.EDUCATIONAL, true, true),
        WebsiteRule("stackoverflow.com", "Stack Overflow", WebsiteCategory.EDUCATIONAL, true, true),
        WebsiteRule("github.com", "GitHub", WebsiteCategory.EDUCATIONAL, true, true),
        WebsiteRule("developer.android.com", "Android Docs", WebsiteCategory.EDUCATIONAL, true, true),
        WebsiteRule("mit.edu", "MIT OCW", WebsiteCategory.EDUCATIONAL, true, true)
    )

    val DEFAULT_ALLOWLIST_RULES: List<WebsiteRule> = listOf(
        WebsiteRule("whatsapp.com", "WhatsApp", WebsiteCategory.COMMUNICATION, true, true),
        WebsiteRule("whatsapp.net", "WhatsApp Media", WebsiteCategory.COMMUNICATION, true, true),
        WebsiteRule("ncert.nic.in", "NCERT", WebsiteCategory.EDUCATIONAL, true, true),
        WebsiteRule("khanacademy.org", "Khan Academy", WebsiteCategory.EDUCATIONAL, true, true),
        WebsiteRule("wikipedia.org", "Wikipedia", WebsiteCategory.EDUCATIONAL, true, true),
        WebsiteRule("googleapis.com", "Google APIs", WebsiteCategory.COMMUNICATION, true, true)
    )

    val DEFAULT_BLOCKLIST_RULES: List<WebsiteRule> = listOf(
        WebsiteRule("instagram.com", "Instagram", WebsiteCategory.SOCIAL_MEDIA, true, false),
        WebsiteRule("facebook.com", "Facebook", WebsiteCategory.SOCIAL_MEDIA, true, false),
        WebsiteRule("twitter.com", "Twitter", WebsiteCategory.SOCIAL_MEDIA, true, false),
        WebsiteRule("x.com", "X", WebsiteCategory.SOCIAL_MEDIA, true, false),
        WebsiteRule("reddit.com", "Reddit", WebsiteCategory.SOCIAL_MEDIA, true, false),
        WebsiteRule("tiktok.com", "TikTok", WebsiteCategory.SHORT_FORM, true, false),
        WebsiteRule("youtube.com", "YouTube", WebsiteCategory.SHORT_FORM, true, false),
        WebsiteRule("snapchat.com", "Snapchat", WebsiteCategory.SHORT_FORM, true, false),
        WebsiteRule("twitch.tv", "Twitch", WebsiteCategory.GENERAL_DISTRACTION, true, false),
        WebsiteRule("netflix.com", "Netflix", WebsiteCategory.GENERAL_DISTRACTION, true, false),
        WebsiteRule("primevideo.com", "Prime Video", WebsiteCategory.GENERAL_DISTRACTION, true, false),
        WebsiteRule("hotstar.com", "Hotstar", WebsiteCategory.GENERAL_DISTRACTION, true, false),
        WebsiteRule("disneyplus.com", "Disney+", WebsiteCategory.GENERAL_DISTRACTION, true, false)
    )

    @Volatile
    private var cached: WebsitePolicySnapshot? = null

    fun validateDomain(raw: String): String? {
        val norm = StudyDomainFilter.normalize(raw)
        if (norm.isEmpty() || norm.length > 253) return null
        if (norm.contains(" ") || norm.contains("..")) return null
        return if (DOMAIN_REGEX.matches(norm)) norm else null
    }

    fun load(context: Context): WebsitePolicySnapshot {
        cached?.let { return it }
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_POLICY_JSON, null)
        val snap = if (raw.isNullOrBlank()) WebsitePolicySnapshot()
        else runCatching { fromJson(JSONObject(raw)) }.getOrDefault(WebsitePolicySnapshot())
        cached = snap
        return snap
    }

    fun save(context: Context, snapshot: WebsitePolicySnapshot) {
        cached = snapshot
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_POLICY_JSON, toJson(snapshot).toString())
            .apply()
        // Live update running VPN firewall snapshot without restarting the tunnel.
        val tempAllow = PersonalMovieProtocol.activeAllowedDownloadDomain(context)
            ?.let { setOf(it) } ?: emptySet()
        StudyDnsFirewallService.applyPolicySnapshot(snapshot, tempAllow)
    }

    fun invalidateCache() {
        cached = null
    }

    fun setMode(context: Context, mode: FirewallMode): WebsitePolicySnapshot {
        val updated = load(context).copy(mode = mode)
        save(context, updated)
        return updated
    }

    fun toggleCategory(context: Context, category: WebsiteCategory, enabled: Boolean): WebsitePolicySnapshot {
        val cur = load(context)
        val nextCats = cur.enabledCategories.toMutableSet().apply {
            if (enabled) add(category) else remove(category)
        }
        val updated = cur.copy(enabledCategories = nextCats)
        save(context, updated)
        return updated
    }

    fun addDomain(
        context: Context,
        rawDomain: String,
        isAllowlist: Boolean,
        label: String = "",
        category: WebsiteCategory = if (isAllowlist) WebsiteCategory.EDUCATIONAL else WebsiteCategory.CUSTOM
    ): DomainAddResult {
        val valid = validateDomain(rawDomain)
            ?: return DomainAddResult.Invalid("Enter a valid domain (e.g., ncert.nic.in or example.com).")
        val cur = load(context)
        val list = if (isAllowlist) cur.allowlist else cur.blocklist
        if (list.any { StudyDomainFilter.normalize(it.domain) == valid }) {
            return DomainAddResult.Duplicate(valid)
        }
        val rule = WebsiteRule(
            domain = valid,
            label = label.trim().ifBlank { valid },
            category = category,
            enabled = true,
            isAllowlist = isAllowlist
        )
        val updated = if (isAllowlist) {
            cur.copy(allowlist = cur.allowlist + rule)
        } else {
            cur.copy(blocklist = cur.blocklist + rule)
        }
        save(context, updated)
        return DomainAddResult.Added(rule)
    }

    fun updateRule(
        context: Context,
        oldDomain: String,
        newDomain: String,
        newLabel: String,
        newCategory: WebsiteCategory,
        isAllowlist: Boolean
    ): DomainAddResult {
        val valid = validateDomain(newDomain)
            ?: return DomainAddResult.Invalid("Enter a valid domain.")
        val normOld = StudyDomainFilter.normalize(oldDomain)
        val cur = load(context)
        val list = if (isAllowlist) cur.allowlist else cur.blocklist
        if (valid != normOld && list.any { StudyDomainFilter.normalize(it.domain) == valid }) {
            return DomainAddResult.Duplicate(valid)
        }
        val rule = WebsiteRule(valid, newLabel.trim().ifBlank { valid }, newCategory, true, isAllowlist)
        val nextList = list.map { if (StudyDomainFilter.normalize(it.domain) == normOld) rule else it }
        val updated = if (isAllowlist) cur.copy(allowlist = nextList) else cur.copy(blocklist = nextList)
        save(context, updated)
        return DomainAddResult.Added(rule)
    }

    fun toggleRule(context: Context, domain: String, isAllowlist: Boolean, enabled: Boolean): WebsitePolicySnapshot {
        val norm = StudyDomainFilter.normalize(domain)
        val cur = load(context)
        val nextList = (if (isAllowlist) cur.allowlist else cur.blocklist).map {
            if (StudyDomainFilter.normalize(it.domain) == norm) it.copy(enabled = enabled) else it
        }
        val updated = if (isAllowlist) cur.copy(allowlist = nextList) else cur.copy(blocklist = nextList)
        save(context, updated)
        return updated
    }

    fun removeDomain(context: Context, domain: String, isAllowlist: Boolean): WebsitePolicySnapshot {
        val norm = StudyDomainFilter.normalize(domain)
        val cur = load(context)
        val nextList = (if (isAllowlist) cur.allowlist else cur.blocklist)
            .filterNot { StudyDomainFilter.normalize(it.domain) == norm }
        val updated = if (isAllowlist) cur.copy(allowlist = nextList) else cur.copy(blocklist = nextList)
        save(context, updated)
        return updated
    }

    fun applyEducationalPresets(context: Context): Int {
        val cur = load(context)
        val existing = cur.allowlist.map { StudyDomainFilter.normalize(it.domain) }.toSet()
        val additions = EDUCATIONAL_PRESETS.filter { StudyDomainFilter.normalize(it.domain) !in existing }
        if (additions.isNotEmpty()) {
            save(context, cur.copy(allowlist = cur.allowlist + additions))
        }
        return additions.size
    }

    fun exportJson(context: Context): String = toJson(load(context)).toString(2)

    fun importJson(context: Context, rawJson: String): Result<Int> = runCatching {
        val parsed = fromJson(JSONObject(rawJson))
        save(context, parsed)
        parsed.allowlist.size + parsed.blocklist.size
    }

    fun toJson(snap: WebsitePolicySnapshot): JSONObject = JSONObject().apply {
        put("mode", snap.mode.name)
        put("enabledCategories", JSONArray(snap.enabledCategories.map { it.name }))
        put("allowlist", encodeRules(snap.allowlist))
        put("blocklist", encodeRules(snap.blocklist))
    }

    fun fromJson(obj: JSONObject): WebsitePolicySnapshot {
        val mode = runCatching { FirewallMode.valueOf(obj.optString("mode", FirewallMode.BLOCKLIST.name)) }
            .getOrDefault(FirewallMode.BLOCKLIST)
        val catArr = obj.optJSONArray("enabledCategories")
        val cats = if (catArr != null) {
            buildSet {
                for (i in 0 until catArr.length()) {
                    runCatching { add(WebsiteCategory.valueOf(catArr.optString(i))) }
                }
            }
        } else {
            setOf(WebsiteCategory.SOCIAL_MEDIA, WebsiteCategory.SHORT_FORM, WebsiteCategory.GENERAL_DISTRACTION)
        }
        val allow = obj.optJSONArray("allowlist")?.let { decodeRules(it, true) } ?: DEFAULT_ALLOWLIST_RULES
        val block = obj.optJSONArray("blocklist")?.let { decodeRules(it, false) } ?: DEFAULT_BLOCKLIST_RULES
        return WebsitePolicySnapshot(mode = mode, allowlist = allow, blocklist = block, enabledCategories = cats)
    }

    private fun encodeRules(rules: List<WebsiteRule>): JSONArray = JSONArray().apply {
        rules.forEach { r ->
            put(
                JSONObject()
                    .put("domain", StudyDomainFilter.normalize(r.domain))
                    .put("label", r.label)
                    .put("category", r.category.name)
                    .put("enabled", r.enabled)
                    .put("isAllowlist", r.isAllowlist)
            )
        }
    }

    private fun decodeRules(arr: JSONArray, defaultAllow: Boolean): List<WebsiteRule> {
        val seen = mutableSetOf<String>()
        val out = mutableListOf<WebsiteRule>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val d = validateDomain(o.optString("domain", "")) ?: continue
            if (!seen.add(d)) continue
            val cat = runCatching { WebsiteCategory.valueOf(o.optString("category", WebsiteCategory.CUSTOM.name)) }
                .getOrDefault(if (defaultAllow) WebsiteCategory.EDUCATIONAL else WebsiteCategory.CUSTOM)
            out.add(
                WebsiteRule(
                    domain = d,
                    label = o.optString("label", d).ifBlank { d },
                    category = cat,
                    enabled = o.optBoolean("enabled", true),
                    isAllowlist = defaultAllow
                )
            )
        }
        return out
    }
}
