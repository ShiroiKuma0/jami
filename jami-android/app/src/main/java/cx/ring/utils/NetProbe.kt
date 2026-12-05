/*
 *  shiroikuma.jami fork — raw transport egress tests.
 *
 *  Answers one question in ~2 s: can this network carry the UDP that ICE
 *  needs, and the TCP that proxy/TURN-relay mode needs? Used by the
 *  watchdog's restricted-network (hostile WiFi) classifier. Speaks only to
 *  Jami's own TURN server — one 20-byte STUN Binding Request over plain UDP
 *  and one bare TCP connect. No Jami traffic, nothing any contact can see.
 */
package cx.ring.utils

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom

object NetProbe {
    private const val HOST = "turn.jami.net"
    private const val PORT = 3478
    private const val TIMEOUT_MS = 4000
    private const val UDP_ATTEMPTS = 2

    /** True iff a STUN Binding Response arrives over plain UDP — i.e. UDP egress works.
     *  Blocking (network I/O + DNS): call from a background thread only. */
    fun udpWorks(): Boolean {
        repeat(UDP_ATTEMPTS) {
            try {
                DatagramSocket().use { s ->
                    s.soTimeout = TIMEOUT_MS
                    val req = ByteArray(20)
                    req[0] = 0x00; req[1] = 0x01                                  // Binding Request
                    req[4] = 0x21; req[5] = 0x12; req[6] = 0xA4.toByte(); req[7] = 0x42  // magic cookie
                    val txid = ByteArray(12)
                    SecureRandom().nextBytes(txid)
                    System.arraycopy(txid, 0, req, 8, 12)
                    val addr = address() ?: return@repeat
                    s.send(DatagramPacket(req, req.size, addr, PORT))
                    val buf = ByteArray(256)
                    val resp = DatagramPacket(buf, buf.size)
                    s.receive(resp)
                    // Any STUN response with our cookie+transaction id proves UDP egress.
                    if (resp.length >= 20 && buf[0].toInt() == 0x01 &&
                        (8 until 20).all { i -> buf[i] == req[i] })
                        return true
                }
            } catch (_: Exception) {
                // fall through to retry / false
            }
        }
        return false
    }

    /** True iff a bare TCP connection to the TURN server succeeds — the relay/proxy path.
     *  Blocking: call from a background thread only. */
    fun tcpWorks(): Boolean = try {
        val addr = address()
        if (addr == null) false
        else Socket().use { it.connect(InetSocketAddress(addr, PORT), TIMEOUT_MS); true }
    } catch (_: Exception) {
        forgetAddress()
        false
    }

    // ---- The server's address (2026-12-05) ----
    //
    // Each probe used to resolve the name afresh through the system: three look-ups per check, each
    // an IPv4 and an IPv6 question, and on a network without IPv6 the second has no answer. Huawei's
    // Wi-Fi watcher counts every such question as a failed DNS query of this app
    // (hw.wifipro.uid_dns_fail_count rose by one to five at every network check). So: ask for the
    // IPv4 address only, and keep the answer for a while. A failed TCP probe or a network change
    // drops it, so that a moved server or a new network is looked up again.
    private const val ADDR_TTL_MS = 30 * 60_000L
    @Volatile private var addr: InetAddress? = null
    @Volatile private var addrAtMs = 0L

    /** Forget the cached address — at a network change, and after a probe that failed. */
    fun forgetAddress() { addr = null }

    private fun address(): InetAddress? {
        val t = System.currentTimeMillis()
        addr?.let { if (t - addrAtMs < ADDR_TTL_MS) return it }
        val a = resolveV4(HOST) ?: return null
        addr = a; addrAtMs = t
        return a
    }

    /** One A question, no AAAA. BLOCKING. Null when the name does not resolve in time. */
    private fun resolveV4(host: String): InetAddress? {
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            try {
                val latch = java.util.concurrent.CountDownLatch(1)
                var out: InetAddress? = null
                android.net.DnsResolver.getInstance().query(
                    null, host, android.net.DnsResolver.TYPE_A, android.net.DnsResolver.FLAG_EMPTY,
                    java.util.concurrent.Executor { it.run() }, null,
                    object : android.net.DnsResolver.Callback<List<InetAddress>> {
                        override fun onAnswer(answer: List<InetAddress>, rcode: Int) {
                            out = answer.firstOrNull(); latch.countDown()
                        }
                        override fun onError(error: android.net.DnsResolver.DnsException) { latch.countDown() }
                    })
                if (latch.await(TIMEOUT_MS.toLong(), java.util.concurrent.TimeUnit.MILLISECONDS) && out != null)
                    return out
            } catch (_: Throwable) {
                // fall through to the system look-up
            }
        }
        return try {
            InetAddress.getAllByName(host).firstOrNull { it is java.net.Inet4Address }
        } catch (_: Exception) {
            null
        }
    }

    // ---- Cached verdict (2026-07-26) ----
    //
    // Until now the probe ran only reactively, after a recovery had already failed, and its answer
    // went nowhere but the recovery log — so you could sit on a UDP-blocking network and see nothing
    // until something broke. The verdict is now cached and readable, so the connection monitor can
    // show it and a network change can refresh it.

    enum class Transport { UNKNOWN, OK, HOSTILE, DEAD }

    data class Verdict(val udp: Boolean, val tcp: Boolean, val atMs: Long) {
        val transport: Transport get() = when {
            udp -> Transport.OK           // full DHT viable (TCP state is then not decisive)
            tcp -> Transport.HOSTILE      // the trap: UDP blocked, TCP alive → DHT proxy is the answer
            else -> Transport.DEAD        // no egress at all
        }
    }

    @Volatile private var cached: Verdict? = null

    /** Last verdict, or null if never probed. Cheap and non-blocking. */
    fun lastVerdict(): Verdict? = cached

    /** Record a verdict measured elsewhere (the watchdog already probes during diagnosis — its
     *  result should feed the same cache rather than being thrown away). */
    fun record(udp: Boolean, tcp: Boolean): Verdict =
        Verdict(udp, tcp, System.currentTimeMillis()).also { cached = it }

    /** Run both probes and cache the result. BLOCKING (up to ~2 x TIMEOUT_MS + a TCP connect) —
     *  background thread only. */
    fun refresh(): Verdict = record(udpWorks(), tcpWorks())

    /** Refresh off the caller's thread; [done] runs on the caller's Looper via [post] if given. */
    fun refreshAsync(post: ((Runnable) -> Unit)? = null, done: ((Verdict) -> Unit)? = null) {
        Thread({
            val v = refresh()
            if (done != null) {
                if (post != null) post(Runnable { done(v) }) else done(v)
            }
        }, "net-probe").start()
    }
}
