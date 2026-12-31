package com.kairos.agent.skills

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import com.kairos.agent.core.DebugLog
import com.kairos.agent.core.KairosServiceId
import com.kairos.agent.core.KairosServiceRegistry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.Collections
import java.util.LinkedHashMap
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

data class StudyFirewallState(
    val active: Boolean = false,
    val mode: FirewallMode = FirewallMode.BLOCKLIST,
    val blockedCount: Int = 0,
    val forwardedCount: Int = 0,
    val cacheHits: Int = 0,
    val lastBlockedDomain: String = "",
    val lastError: String = "",
    val blockedDomains: Set<String> = StudyDomainFilter.DEFAULT_DISTRACTION_DOMAINS,
    val allowedDomains: Set<String> = StudyDomainFilter.EXEMPT_DOMAINS,
    val tempMovieDomain: String = ""
)

data class FirewallRuleSnapshot(
    val mode: FirewallMode = FirewallMode.BLOCKLIST,
    val blockedDomains: Set<String> = StudyDomainFilter.DEFAULT_DISTRACTION_DOMAINS,
    val allowedDomains: Set<String> = StudyDomainFilter.EXEMPT_DOMAINS,
    val tempMovieDomain: String = ""
) {
    fun shouldBlockDomain(domain: String): Boolean {
        val d = StudyDomainFilter.normalize(domain)
        if (d.isEmpty()) return false
        val inEssentialOrAllow = StudyDomainFilter.matchesAny(d, allowedDomains) ||
            StudyDomainFilter.matchesAny(d, StudyDomainFilter.EXEMPT_DOMAINS) ||
            (tempMovieDomain.isNotBlank() && StudyDomainFilter.matchesAny(d, setOf(tempMovieDomain)))
        return when (mode) {
            FirewallMode.ALLOWLIST_STRICT -> !inEssentialOrAllow
            FirewallMode.BLOCKLIST -> {
                if (inEssentialOrAllow) false
                else StudyDomainFilter.matchesAny(d, blockedDomains)
            }
        }
    }
}

/**
 * Pure-Kotlin domain matcher & DNS packet helper used by [StudyDnsFirewallService]
 * (unit-testable with zero Android dependencies).
 */
object StudyDomainFilter {
    val DEFAULT_DISTRACTION_DOMAINS = setOf(
        "instagram.com",
        "tiktok.com",
        "facebook.com",
        "twitter.com",
        "x.com",
        "reddit.com",
        "netflix.com",
        "twitch.tv",
        "youtube.com"
    )

    // Essential communication & study domains are never blocked by the firewall.
    val EXEMPT_DOMAINS = setOf(
        "whatsapp.com",
        "whatsapp.net",
        "wikipedia.org",
        "khanacademy.org",
        "ncert.nic.in",
        "googleapis.com"
    )

    fun normalize(raw: String): String =
        raw.trim().lowercase(Locale.US)
            .removePrefix("https://")
            .removePrefix("http://")
            .substringBefore("/")
            .substringBefore("?")
            .substringBefore("#")
            .substringBefore(":")
            .removePrefix("www.")
            .trimEnd('.')

    fun matchesAny(domain: String, patterns: Set<String>): Boolean {
        val d = normalize(domain)
        if (d.isEmpty()) return false
        return patterns.any { raw ->
            val p = normalize(raw)
            p.isNotEmpty() && (d == p || d.endsWith(".$p"))
        }
    }

    fun shouldBlock(domain: String, blocklist: Set<String>): Boolean {
        val d = normalize(domain)
        if (d.isEmpty()) return false
        if (matchesAny(d, EXEMPT_DOMAINS)) return false
        return matchesAny(d, blocklist)
    }

    /** Extracts DNS query domain name from a raw UDP DNS payload (starting at offset 12). */
    fun extractDnsQueryName(payload: ByteArray, length: Int = payload.size): String? {
        if (length < 13) return null
        val sb = StringBuilder()
        var idx = 12
        var guard = 0
        while (idx < length && guard < 64) {
            val labelLen = payload[idx].toInt() and 0xFF
            if (labelLen == 0) break
            // Reject compression pointers in query section for safety
            if ((labelLen and 0xC0) != 0 || labelLen > 63 || idx + 1 + labelLen > length) return null
            if (sb.isNotEmpty()) sb.append('.')
            for (i in 0 until labelLen) {
                sb.append((payload[idx + 1 + i].toInt() and 0xFF).toChar())
            }
            idx += 1 + labelLen
            guard++
        }
        return sb.toString().lowercase(Locale.US).takeIf { it.isNotEmpty() }
    }

    /** Computes IPv4 header checksum (RFC 1071) so rebuilt reply packets are accepted cleanly. */
    fun ipv4Checksum(header: ByteArray, length: Int): Int {
        var sum = 0L
        var i = 0
        while (i < length) {
            if (i == 10) {
                i += 2
                continue
            }
            val hi = header[i].toInt() and 0xFF
            val lo = if (i + 1 < length) header[i + 1].toInt() and 0xFF else 0
            sum += ((hi shl 8) or lo).toLong()
            i += 2
        }
        while ((sum shr 16) != 0L) {
            sum = (sum and 0xFFFFL) + (sum shr 16)
        }
        return sum.inv().toInt() and 0xFFFF
    }
}

/**
 * Repaired on-device local DNS Study Firewall (`VpnService`).
 *
 * Key upgrades over the original stub:
 * - Actually forwards allowed DNS queries via `protect(DatagramSocket)` to upstream DNS
 *   (`1.1.1.1` / `8.8.8.8`) with bounded TTL cache and timeouts — so allowed sites load properly!
 * - Atomic immutable [FirewallRuleSnapshot] updated live without restarting the VPN tunnel.
 * - IPv4 and IPv6 UDP DNS packet parsing & valid reply framing (checksum + lengths).
 * - Bounded worker pool so upstream timeouts never block the TUN reader loop.
 * - Clean `onRevoke()`, socket/fd cleanup, and honest error reporting.
 */
class StudyDnsFirewallService : VpnService() {

    private var vpnInterface: ParcelFileDescriptor? = null
    private val running = AtomicBoolean(false)
    private var readerThread: Thread? = null
    private var dnsPool: ExecutorService? = null
    private val writeLock = Any()

    private data class CachedDnsEntry(val response: ByteArray, val expiresAtMs: Long)

    private val dnsCache: MutableMap<String, CachedDnsEntry> = Collections.synchronizedMap(
        object : LinkedHashMap<String, CachedDnsEntry>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedDnsEntry>?): Boolean =
                size > MAX_CACHE_ENTRIES
        }
    )

    @Volatile private var lastHeartbeatReportMs = 0L

    override fun onCreate() {
        super.onCreate()
        KairosServiceRegistry.reportCreated(KairosServiceId.DNS_FIREWALL, event = "onCreate")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopFirewall()
                KairosServiceRegistry.reportStopped(KairosServiceId.DNS_FIREWALL, event = "ACTION_STOP")
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RELOAD -> {
                reloadPolicyFromDisk(this)
                if (!running.get()) {
                    KairosServiceRegistry.reportRestarting(
                        KairosServiceId.DNS_FIREWALL,
                        event = "ACTION_RELOAD"
                    )
                    startFirewall()
                } else {
                    KairosServiceRegistry.reportOperationSuccess(
                        KairosServiceId.DNS_FIREWALL,
                        operation = "Firewall policy reloaded"
                    )
                }
                return START_STICKY
            }
            else -> {
                reloadPolicyFromDisk(this)
                startFirewall()
                return START_STICKY
            }
        }
    }

    override fun onRevoke() {
        DebugLog.warn("StudyFirewall", "VPN permission revoked by system")
        _state.value = _state.value.copy(active = false, lastError = "VPN permission revoked by system")
        KairosServiceRegistry.reportPermissionRequired(
            KairosServiceId.DNS_FIREWALL,
            reason = "VPN permission revoked by system",
            event = "onRevoke"
        )
        stopFirewall()
        super.onRevoke()
    }

    private fun startFirewall() {
        if (!running.compareAndSet(false, true)) return
        blockedCounter.set(_state.value.blockedCount)
        forwardedCounter.set(_state.value.forwardedCount)
        cacheHitCounter.set(_state.value.cacheHits)

        val pfd = runCatching {
            Builder()
                .setSession("Kairos Study Firewall")
                .addAddress(VIRTUAL_CLIENT_V4, 32)
                .addDnsServer(VIRTUAL_DNS_V4)
                .addRoute(VIRTUAL_DNS_V4, 32)
                .addAddress(VIRTUAL_CLIENT_V6, 128)
                .addDnsServer(VIRTUAL_DNS_V6)
                .addRoute(VIRTUAL_DNS_V6, 128)
                .setMtu(1500)
                .setBlocking(true)
                .establish()
        }.onFailure { err ->
            DebugLog.error("StudyFirewall", "VPN establish failed: ${err.message}")
            _state.value = _state.value.copy(active = false, lastError = err.message ?: "VPN establish failed")
            KairosServiceRegistry.reportFailure(
                KairosServiceId.DNS_FIREWALL,
                reason = err.message ?: "VPN establish failed",
                event = "Builder.establish",
                keepCurrentState = false
            )
        }.getOrNull()

        if (pfd == null) {
            running.set(false)
            val errMsg = _state.value.lastError.ifBlank { "VPN interface unavailable (check permission)" }
            _state.value = _state.value.copy(active = false, lastError = errMsg)
            KairosServiceRegistry.reportPermissionRequired(
                KairosServiceId.DNS_FIREWALL,
                reason = errMsg,
                event = "Builder.establish(null)"
            )
            stopSelf()
            return
        }

        vpnInterface = pfd
        _state.value = _state.value.copy(active = true, lastError = "")
        KairosServiceRegistry.reportStarted(
            KairosServiceId.DNS_FIREWALL,
            event = "tunnel_established",
            operation = "Local DNS VPN tunnel active"
        )
        val pool = Executors.newFixedThreadPool(UPSTREAM_WORKERS) { r ->
            Thread(r, "KairosDnsUpstream").apply { isDaemon = true }
        }
        dnsPool = pool

        readerThread = Thread {
            val buf = ByteArray(4096)
            val input = FileInputStream(pfd.fileDescriptor)
            val output = FileOutputStream(pfd.fileDescriptor)
            try {
                while (running.get() && !Thread.currentThread().isInterrupted) {
                    val len = input.read(buf)
                    if (len <= 0) continue
                    val now = System.currentTimeMillis()
                    if (now - lastHeartbeatReportMs >= 15_000L) {
                        lastHeartbeatReportMs = now
                        KairosServiceRegistry.reportHeartbeat(
                            KairosServiceId.DNS_FIREWALL,
                            operation = "DNS tunnel active (blocked=${blockedCounter.get()}, fwd=${forwardedCounter.get()})"
                        )
                    }
                    val version = (buf[0].toInt() shr 4) and 0x0F
                    when (version) {
                        4 -> handleIpv4Packet(buf.copyOf(len), output, pool)
                        6 -> handleIpv6Packet(buf.copyOf(len), output, pool)
                    }
                }
            } catch (_: Throwable) {
                // Expected when VPN fd closes on stop/revoke.
            } finally {
                running.set(false)
                _state.value = _state.value.copy(active = false)
                KairosServiceRegistry.reportStopped(KairosServiceId.DNS_FIREWALL, event = "tunnel_closed")
            }
        }.apply {
            isDaemon = true
            name = "KairosStudyFirewall"
            start()
        }
    }

    private fun handleIpv4Packet(packet: ByteArray, output: FileOutputStream, pool: ExecutorService) {
        if (packet.size < 28) return
        val protocol = packet[9].toInt() and 0xFF
        if (protocol != 17) return // UDP only
        val ipHeaderLen = (packet[0].toInt() and 0x0F) * 4
        val dnsOffset = ipHeaderLen + 8
        if (ipHeaderLen < 20 || packet.size <= dnsOffset + 12) return

        val dstPort = ((packet[ipHeaderLen + 2].toInt() and 0xFF) shl 8) or (packet[ipHeaderLen + 3].toInt() and 0xFF)
        if (dstPort != 53) return

        val dnsPayload = packet.copyOfRange(dnsOffset, packet.size)
        val domain = StudyDomainFilter.extractDnsQueryName(dnsPayload, dnsPayload.size) ?: return
        val snap = ruleSnapshotRef.get()

        if (snap.shouldBlockDomain(domain)) {
            val bCount = blockedCounter.incrementAndGet()
            _state.value = _state.value.copy(
                blockedCount = bCount,
                lastBlockedDomain = domain
            )
            val nxPayload = buildNxDomainPayload(dnsPayload)
            val reply = buildIpv4UdpReply(packet, ipHeaderLen, nxPayload)
            if (reply != null) safeWrite(output, reply)
            return
        }

        val cacheKey = buildCacheKey(domain, dnsPayload)
        val cached = dnsCache[cacheKey]
        if (cached != null && cached.expiresAtMs > System.currentTimeMillis()) {
            val hits = cacheHitCounter.incrementAndGet()
            val response = cached.response.copyOf()
            // Restore request transaction ID
            response[0] = dnsPayload[0]
            response[1] = dnsPayload[1]
            buildIpv4UdpReply(packet, ipHeaderLen, response)?.let { safeWrite(output, it) }
            _state.value = _state.value.copy(cacheHits = hits)
            return
        }

        pool.execute {
            if (!running.get()) return@execute
            val upstreamResp = forwardDnsUpstream(dnsPayload)
            if (upstreamResp != null) {
                dnsCache[cacheKey] = CachedDnsEntry(
                    response = upstreamResp.copyOf(),
                    expiresAtMs = System.currentTimeMillis() + DNS_CACHE_TTL_MS
                )
                val fwd = forwardedCounter.incrementAndGet()
                _state.value = _state.value.copy(forwardedCount = fwd)
                buildIpv4UdpReply(packet, ipHeaderLen, upstreamResp)?.let { safeWrite(output, it) }
            }
        }
    }

    private fun handleIpv6Packet(packet: ByteArray, output: FileOutputStream, pool: ExecutorService) {
        if (packet.size < 48) return
        val nextHeader = packet[6].toInt() and 0xFF
        if (nextHeader != 17) return // UDP only
        val ipHeaderLen = 40
        val dnsOffset = ipHeaderLen + 8
        if (packet.size <= dnsOffset + 12) return

        val dstPort = ((packet[ipHeaderLen + 2].toInt() and 0xFF) shl 8) or (packet[ipHeaderLen + 3].toInt() and 0xFF)
        if (dstPort != 53) return

        val dnsPayload = packet.copyOfRange(dnsOffset, packet.size)
        val domain = StudyDomainFilter.extractDnsQueryName(dnsPayload, dnsPayload.size) ?: return
        val snap = ruleSnapshotRef.get()

        if (snap.shouldBlockDomain(domain)) {
            val bCount = blockedCounter.incrementAndGet()
            _state.value = _state.value.copy(blockedCount = bCount, lastBlockedDomain = domain)
            val nxPayload = buildNxDomainPayload(dnsPayload)
            buildIpv6UdpReply(packet, nxPayload)?.let { safeWrite(output, it) }
            return
        }

        val cacheKey = buildCacheKey(domain, dnsPayload)
        val cached = dnsCache[cacheKey]
        if (cached != null && cached.expiresAtMs > System.currentTimeMillis()) {
            val hits = cacheHitCounter.incrementAndGet()
            val response = cached.response.copyOf()
            response[0] = dnsPayload[0]
            response[1] = dnsPayload[1]
            buildIpv6UdpReply(packet, response)?.let { safeWrite(output, it) }
            _state.value = _state.value.copy(cacheHits = hits)
            return
        }

        pool.execute {
            if (!running.get()) return@execute
            val upstreamResp = forwardDnsUpstream(dnsPayload)
            if (upstreamResp != null) {
                dnsCache[cacheKey] = CachedDnsEntry(
                    response = upstreamResp.copyOf(),
                    expiresAtMs = System.currentTimeMillis() + DNS_CACHE_TTL_MS
                )
                val fwd = forwardedCounter.incrementAndGet()
                _state.value = _state.value.copy(forwardedCount = fwd)
                buildIpv6UdpReply(packet, upstreamResp)?.let { safeWrite(output, it) }
            }
        }
    }

    private fun forwardDnsUpstream(dnsQuery: ByteArray): ByteArray? {
        for (upstreamIp in UPSTREAM_DNS_SERVERS) {
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket()
                if (!protect(socket)) {
                    DebugLog.warn("StudyFirewall", "protect(socket) returned false for $upstreamIp")
                    continue
                }
                socket.soTimeout = UPSTREAM_TIMEOUT_MS
                val addr = InetAddress.getByName(upstreamIp)
                val sendPacket = DatagramPacket(dnsQuery, dnsQuery.size, addr, 53)
                socket.send(sendPacket)
                val recvBuf = ByteArray(2048)
                val recvPacket = DatagramPacket(recvBuf, recvBuf.size)
                socket.receive(recvPacket)
                if (recvPacket.length >= 12) {
                    return recvBuf.copyOf(recvPacket.length)
                }
            } catch (t: Throwable) {
                DebugLog.warn("StudyFirewall", "Upstream $upstreamIp lookup failed: ${t.message}")
            } finally {
                runCatching { socket?.close() }
            }
        }
        return null
    }

    private fun buildNxDomainPayload(query: ByteArray): ByteArray {
        val resp = query.copyOf()
        if (resp.size >= 4) {
            resp[2] = 0x81.toByte() // QR=1, RD=1
            resp[3] = 0x83.toByte() // RA=1, RCODE=3 (NXDOMAIN)
        }
        return resp
    }

    private fun buildIpv4UdpReply(req: ByteArray, ipHeaderLen: Int, dnsPayload: ByteArray): ByteArray? {
        if (req.size < ipHeaderLen + 8) return null
        val udpLen = 8 + dnsPayload.size
        val totalLen = ipHeaderLen + udpLen
        val out = ByteArray(totalLen)
        System.arraycopy(req, 0, out, 0, ipHeaderLen)
        // Swap src/dst IPv4 addresses
        System.arraycopy(req, 16, out, 12, 4)
        System.arraycopy(req, 12, out, 16, 4)
        // Total length
        out[2] = ((totalLen shr 8) and 0xFF).toByte()
        out[3] = (totalLen and 0xFF).toByte()
        // Zero checksum and compute RFC 1071 IPv4 header checksum
        out[10] = 0
        out[11] = 0
        val csum = StudyDomainFilter.ipv4Checksum(out, ipHeaderLen)
        out[10] = ((csum shr 8) and 0xFF).toByte()
        out[11] = (csum and 0xFF).toByte()
        // Swap UDP ports
        out[ipHeaderLen] = req[ipHeaderLen + 2]
        out[ipHeaderLen + 1] = req[ipHeaderLen + 3]
        out[ipHeaderLen + 2] = req[ipHeaderLen]
        out[ipHeaderLen + 3] = req[ipHeaderLen + 1]
        // UDP length & zero checksum (valid in IPv4)
        out[ipHeaderLen + 4] = ((udpLen shr 8) and 0xFF).toByte()
        out[ipHeaderLen + 5] = (udpLen and 0xFF).toByte()
        out[ipHeaderLen + 6] = 0
        out[ipHeaderLen + 7] = 0
        System.arraycopy(dnsPayload, 0, out, ipHeaderLen + 8, dnsPayload.size)
        return out
    }

    private fun buildIpv6UdpReply(req: ByteArray, dnsPayload: ByteArray): ByteArray? {
        if (req.size < 48) return null
        val udpLen = 8 + dnsPayload.size
        val out = ByteArray(40 + udpLen)
        System.arraycopy(req, 0, out, 0, 40)
        // Payload length
        out[4] = ((udpLen shr 8) and 0xFF).toByte()
        out[5] = (udpLen and 0xFF).toByte()
        // Swap src/dst IPv6 addresses
        System.arraycopy(req, 24, out, 8, 16)
        System.arraycopy(req, 8, out, 24, 16)
        // Swap UDP ports
        out[40] = req[42]
        out[41] = req[43]
        out[42] = req[40]
        out[43] = req[41]
        out[44] = ((udpLen shr 8) and 0xFF).toByte()
        out[45] = (udpLen and 0xFF).toByte()
        out[46] = 0
        out[47] = 0
        System.arraycopy(dnsPayload, 0, out, 48, dnsPayload.size)
        return out
    }

    private fun buildCacheKey(domain: String, dnsQuery: ByteArray): String {
        val qtype = if (dnsQuery.size >= 4) {
            var idx = 12
            while (idx < dnsQuery.size && dnsQuery[idx].toInt() != 0) {
                idx += (dnsQuery[idx].toInt() and 0xFF) + 1
            }
            if (idx + 2 < dnsQuery.size) {
                ((dnsQuery[idx + 1].toInt() and 0xFF) shl 8) or (dnsQuery[idx + 2].toInt() and 0xFF)
            } else 1
        } else 1
        return "$domain|$qtype"
    }

    private fun safeWrite(output: FileOutputStream, bytes: ByteArray) {
        synchronized(writeLock) {
            if (!running.get()) return
            runCatching { output.write(bytes) }
        }
    }

    private fun stopFirewall() {
        running.set(false)
        readerThread?.interrupt()
        readerThread = null
        dnsPool?.shutdownNow()
        dnsPool = null
        runCatching { vpnInterface?.close() }
        vpnInterface = null
        dnsCache.clear()
        _state.value = _state.value.copy(active = false)
    }

    override fun onDestroy() {
        stopFirewall()
        KairosServiceRegistry.reportStopped(KairosServiceId.DNS_FIREWALL, event = "onDestroy")
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.kairos.agent.firewall.START"
        const val ACTION_STOP = "com.kairos.agent.firewall.STOP"
        const val ACTION_RELOAD = "com.kairos.agent.firewall.RELOAD"

        private const val VIRTUAL_CLIENT_V4 = "10.88.0.1"
        private const val VIRTUAL_DNS_V4 = "10.88.0.2"
        private const val VIRTUAL_CLIENT_V6 = "fd88::1"
        private const val VIRTUAL_DNS_V6 = "fd88::2"
        private const val UPSTREAM_WORKERS = 4
        private const val UPSTREAM_TIMEOUT_MS = 2_500
        private const val MAX_CACHE_ENTRIES = 256
        private const val DNS_CACHE_TTL_MS = 120_000L

        private val UPSTREAM_DNS_SERVERS = listOf("1.1.1.1", "8.8.8.8")

        private val ruleSnapshotRef = AtomicReference(FirewallRuleSnapshot())
        private val blockedCounter = AtomicInteger(0)
        private val forwardedCounter = AtomicInteger(0)
        private val cacheHitCounter = AtomicInteger(0)

        private val _state = MutableStateFlow(StudyFirewallState())
        val state: StateFlow<StudyFirewallState> = _state.asStateFlow()

        fun prepareIntent(context: Context): Intent? = runCatching { VpnService.prepare(context) }.getOrNull()

        fun start(context: Context) {
            reloadPolicyFromDisk(context)
            runCatching {
                context.startService(Intent(context, StudyDnsFirewallService::class.java).apply { action = ACTION_START })
            }
        }

        fun stop(context: Context) {
            runCatching {
                context.startService(Intent(context, StudyDnsFirewallService::class.java).apply { action = ACTION_STOP })
            }
        }

        fun reloadPolicyFromDisk(context: Context) {
            val policy = WebsitePolicyStore.load(context)
            val tempMovie = PersonalMovieProtocol.activeAllowedDownloadDomain(context).orEmpty()
            applyPolicySnapshot(policy, if (tempMovie.isNotBlank()) setOf(tempMovie) else emptySet())
        }

        fun applyPolicySnapshot(policy: WebsitePolicySnapshot, extraTempAllow: Set<String> = emptySet()) {
            val tempDom = extraTempAllow.firstOrNull()?.let(StudyDomainFilter::normalize).orEmpty()
            val blocked = policy.effectiveBlockDomains()
            val allowed = policy.effectiveAllowDomains(extraTempAllow)
            val snap = FirewallRuleSnapshot(
                mode = policy.mode,
                blockedDomains = blocked,
                allowedDomains = allowed,
                tempMovieDomain = tempDom
            )
            ruleSnapshotRef.set(snap)
            _state.value = _state.value.copy(
                mode = snap.mode,
                blockedDomains = snap.blockedDomains,
                allowedDomains = snap.allowedDomains,
                tempMovieDomain = snap.tempMovieDomain
            )
        }

        fun updateBlockedDomains(domains: Set<String>) {
            val cleaned = domains.map(StudyDomainFilter::normalize).filter { it.isNotEmpty() }.toSet()
            val cur = ruleSnapshotRef.get()
            ruleSnapshotRef.set(cur.copy(blockedDomains = cleaned))
            _state.value = _state.value.copy(blockedDomains = cleaned)
        }

        fun currentRuleSnapshot(): FirewallRuleSnapshot = ruleSnapshotRef.get()
    }
}
