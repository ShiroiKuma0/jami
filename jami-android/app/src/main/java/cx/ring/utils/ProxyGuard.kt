/*
 *  shiroikuma.jami fork — no account stays stranded on a DHT proxy that does not serve it.
 *
 *  The daemon draws ONE proxy at random from the list, caches it for two weeks, and returns to it
 *  at every re-registration. Measured 2026-12-05 on a hotel network: `dhtproxy1.jami.net` answered
 *  every TCP port with a reset to that hotel's address (and served everybody else), two of four
 *  accounts had drawn it, and they stayed offline through every recovery the watchdog knows —
 *  each of which re-registers on the cached proxy. The only way out was switching the proxy off
 *  and on by hand, one chance in five at a time.
 *
 *  This guard asks the proxy itself, from the network the phone is on, and moves the account:
 *
 *   · an enabled proxy account that is not registered gets its proxy probed (one HTTP request);
 *   · refused, reset, timed out, name not resolved, HTTP 5xx — twice, 20 s apart — and the account
 *     is moved to another HOST from the list that has just answered a probe (so the move is to a
 *     proxy known to work from here, never a blind re-draw), through the daemon call
 *     `switchProxyServer` (patch SK-PROXYSWITCH) and a re-registration;
 *   · a proxy that answers HTTP while the account still does not register for three minutes is
 *     left the same way — the account's registration is the verdict, the probe only the witness;
 *   · a proxy that registers the account and then delivers nothing is the watchdog's finding
 *     (verified wedge); it calls [switchNow] instead of cycling the proxy off and on.
 *
 *  A failed host is avoided for this NETWORK only: every mark is dropped when the network changes
 *  (a proxy that bans one address serves the next one) and after two hours. When no proxy answers
 *  at all nothing is switched — the fault is then not the proxy — and the guard backs off, one
 *  minute doubling to thirty. At most three switches per account in fifteen minutes.
 *
 *  Nothing here depends on a diagnostics switch, and nothing is sent that a contact could see.
 */
package cx.ring.utils

import android.content.Context
import android.net.ConnectivityManager
import net.jami.model.Account
import net.jami.model.ConfigKey
import net.jami.services.AccountService
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap

object ProxyGuard {
    private const val UNREG_GRACE_MS = 40_000L        // a registration may take this long
    private const val PROBE_GAP_MS = 20_000L          // between the two probes that condemn a proxy
    private const val UP_BUT_UNREG_MS = 180_000L      // proxy answers, account still not registered
    private const val SWITCH_SETTLE_MS = 60_000L      // leave an account alone after a switch
    private const val BAD_TTL_MS = 2 * 3_600_000L     // a failed host is tried again after this
    private const val BACKOFF_MIN_MS = 60_000L
    private const val BACKOFF_MAX_MS = 30 * 60_000L
    private const val SPIN_WINDOW_MS = 15 * 60_000L
    private const val SPIN_MAX = 3
    private const val LIST_TTL_MS = 6 * 3_600_000L
    private const val TIMEOUT_MS = 5000
    private const val DNS_REPORT_EVERY_MS = 3_600_000L

    /** What upstream's list held on 2026-12-05 — used only when the list was never fetched. */
    private const val BUILT_IN_LIST =
        "dhtproxy1.jami.net:[81-95]\ndhtproxy2.jami.net:[81-95]\ndhtproxy3.jami.net:[81-95]\n" +
        "dhtproxy4.jami.net:[81-95]\ndhtproxy5.jami.net:[81-95]"
    private const val UPSTREAM_LIST_HOST = "config.jami.net"

    enum class Kind { OK, REFUSED, RESET, TIMEOUT, DNS, HTTP_ERROR, OTHER, REGISTERED, NONE }

    /** One probe of one endpoint. [code] is the HTTP status when there was one. */
    data class Probe(val kind: Kind, val code: Int = 0, val detail: String = "") {
        /** For the recovery log (English, like every line there). */
        val note: String get() = when (kind) {
            Kind.OK -> "HTTP $code"
            Kind.REFUSED -> "refused"
            Kind.RESET -> "reset"
            Kind.TIMEOUT -> "no reply in ${TIMEOUT_MS / 1000}s"
            Kind.DNS -> "name not resolved"
            Kind.HTTP_ERROR -> "HTTP $code"
            Kind.REGISTERED -> "registered"
            Kind.NONE -> "not checked"
            Kind.OTHER -> detail.ifEmpty { "failed" }
        }
    }

    /** What the dashboard shows for one account. */
    data class View(
        val proxy: String,
        val result: Probe,
        val resultAtMs: Long,
        val lastSwitch: String,
        val lastSwitchAtMs: Long,
    )

    private class St {
        @Volatile var proxy = ""
        @Volatile var unregSince = 0L
        @Volatile var result = Probe(Kind.NONE)
        @Volatile var resultAtMs = 0L
        @Volatile var lastSwitch = ""
        @Volatile var lastSwitchAtMs = 0L
        @Volatile var backoffMs = 0L
        @Volatile var nextTryMs = 0L
        @Volatile var inFlight = false
        val switches = ArrayList<Long>()
    }

    private val states = ConcurrentHashMap<String, St>()
    private val badHosts = ConcurrentHashMap<String, Long>()       // host → when it failed, this network
    @Volatile private var netKey = ""
    @Volatile private var lastDnsReportMs = 0L
    @Volatile private var listText = ""
    @Volatile private var listUrl = ""
    @Volatile private var listAtMs = 0L

    private fun now() = System.currentTimeMillis()
    private fun st(id: String) = states.getOrPut(id) { St() }

    fun view(accountId: String): View? = states[accountId]?.let {
        if (it.proxy.isEmpty() && it.result.kind == Kind.NONE) null
        else View(it.proxy, it.result, it.resultAtMs, it.lastSwitch, it.lastSwitchAtMs)
    }

    // ---- the tick -------------------------------------------------------------------------------

    /** Called from the watchdog's tick (about once a minute). Cheap unless an account is offline. */
    fun tick(c: Context, accounts: AccountService, log: (String) -> Unit) {
        val app = c.applicationContext
        val t = now()
        val key = networkKey(app)
        if (key.isEmpty()) {                       // no network: nothing can be learnt about a proxy
            states.values.forEach { it.unregSince = 0L }
            return
        }
        if (key != netKey) networkChanged(app, key, log)
        else if (t - lastDnsReportMs > DNS_REPORT_EVERY_MS) dnsReportAsync(app, log)
        for (acc in accounts.getAccounts()) {
            if (!acc.isJami) continue
            val id = acc.accountId
            val s = st(id)
            if (!acc.isEnabled || !acc.isDhtProxyEnabled || accounts.isBackgroundDeactivated(id)) {
                s.unregSince = 0L
                if (!acc.isDhtProxyEnabled) { s.proxy = ""; s.result = Probe(Kind.NONE) }
                continue
            }
            s.proxy = runCatching { acc.dhtProxyUsed }.getOrNull().orEmpty()
            if (acc.isRegistered) {
                if (s.result.kind != Kind.REGISTERED) { s.result = Probe(Kind.REGISTERED); s.resultAtMs = t }
                s.unregSince = 0L; s.backoffMs = 0L; s.nextTryMs = 0L
                continue
            }
            if (s.unregSince == 0L) s.unregSince = t
            if (s.inFlight || t - s.unregSince < UNREG_GRACE_MS ||
                t - s.lastSwitchAtMs < SWITCH_SETTLE_MS || t < s.nextTryMs) continue
            s.inFlight = true
            Thread({
                try { examine(app, accounts, acc, s, log) }
                catch (e: Throwable) { log("proxy guard acct ${id.take(6)}: check FAILED (${e.javaClass.simpleName}: ${e.message})") }
                finally { s.inFlight = false }
            }, "proxy-guard").start()
        }
    }

    /**
     * The watchdog has VERIFIED that this registered account receives nothing through its proxy.
     * Move it to another host that answers; [fallback] runs when none does (or the account is not
     * on a proxy), so that the caller's old remedy still applies.
     */
    fun switchNow(c: Context, accounts: AccountService, accountId: String, reason: String,
                  log: (String) -> Unit, fallback: () -> Unit) {
        val app = c.applicationContext
        val acc = accounts.getAccount(accountId)
        val s = st(accountId)
        if (acc == null || !acc.isJami || !acc.isEnabled || !acc.isDhtProxyEnabled || s.inFlight) { fallback(); return }
        s.inFlight = true
        Thread({
            try {
                val cur = runCatching { acc.dhtProxyUsed }.getOrNull().orEmpty()
                if (!switchAway(app, accounts, acc, s, cur, reason, markCurrentBad = true, log = log)) fallback()
            } catch (e: Throwable) {
                log("proxy guard acct ${accountId.take(6)}: switch FAILED (${e.javaClass.simpleName}: ${e.message})")
                fallback()
            } finally { s.inFlight = false }
        }, "proxy-guard").start()
    }

    /** The network changed: a proxy that refused the last one may serve this one. */
    fun onNetworkChanged(c: Context, log: (String) -> Unit) {
        val app = c.applicationContext
        val key = networkKey(app)
        if (key.isNotEmpty() && key != netKey) networkChanged(app, key, log)
    }

    private fun networkChanged(app: Context, key: String, log: (String) -> Unit) {
        val first = netKey.isEmpty()
        netKey = key
        val dropped = badHosts.keys.sorted()
        badHosts.clear()
        states.values.forEach { it.unregSince = 0L; it.backoffMs = 0L; it.nextTryMs = 0L }
        if (!first) log("proxy guard: network changed ($key)" +
            (if (dropped.isNotEmpty()) " — proxies avoided on the last one are eligible again: ${dropped.joinToString(", ")}" else ""))
        dnsReportAsync(app, log)
    }

    // ---- examining one offline account -------------------------------------------------------------

    private fun examine(app: Context, accounts: AccountService, acc: Account, s: St, log: (String) -> Unit) {
        val id = acc.accountId
        val cur = s.proxy
        var p = if (cur.isEmpty()) Probe(Kind.OTHER, detail = "no proxy drawn") else probeOne(cur)
        if (p.kind != Kind.OK && cur.isNotEmpty()) {
            Thread.sleep(PROBE_GAP_MS)
            if (acc.isRegistered) return                       // it came up by itself meanwhile
            val again = probeOne(cur)
            if (again.kind == Kind.OK) p = again
        }
        s.result = p; s.resultAtMs = now()
        if (acc.isRegistered || !acc.isEnabled || !acc.isDhtProxyEnabled) return
        val unregFor = now() - s.unregSince
        if (p.kind == Kind.OK && unregFor < UP_BUT_UNREG_MS) return   // it answers: give the registration its time
        if (p.kind == Kind.DNS) dnsReportAsync(app, log)
        val reason = if (p.kind == Kind.OK) "answers ${p.note} but the account has not registered for ${unregFor / 1000}s"
            else if (cur.isEmpty()) "no proxy drawn after ${unregFor / 1000}s"
            else "${p.note} twice"
        if (!switchAway(app, accounts, acc, s, cur, reason, markCurrentBad = true, log = log)) {
            s.backoffMs = (if (s.backoffMs == 0L) BACKOFF_MIN_MS else s.backoffMs * 2).coerceAtMost(BACKOFF_MAX_MS)
            s.nextTryMs = now() + s.backoffMs
            log("proxy guard acct ${id.take(6)}: staying on ${cur.ifEmpty { "(none)" }} — next check in ${s.backoffMs / 60_000}m")
        }
    }

    /** Find a host that answers and move the account there. False when none answers. */
    private fun switchAway(app: Context, accounts: AccountService, acc: Account, s: St, cur: String,
                           reason: String, markCurrentBad: Boolean, log: (String) -> Unit): Boolean {
        val id = acc.accountId
        val t = now()
        synchronized(s.switches) {
            s.switches.removeAll { t - it > SPIN_WINDOW_MS }
            if (s.switches.size >= SPIN_MAX) {
                s.nextTryMs = t + SPIN_WINDOW_MS
                log("proxy guard acct ${id.take(6)}: ${s.switches.size} switches in ${SPIN_WINDOW_MS / 60_000}m and still not well ($reason) — pausing ${SPIN_WINDOW_MS / 60_000}m")
                return true          // handled: deliberately nothing more for now
            }
        }
        val curHost = hostOf(cur)
        if (markCurrentBad && curHost.isNotEmpty()) badHosts[curHost] = t
        badHosts.entries.removeAll { t - it.value > BAD_TTL_MS }
        val byHost = endpoints(app, acc).groupBy { hostOf(it) }
        val tried = ArrayList<String>()
        var chosen: String? = null
        for (h in byHost.keys.filter { it != curHost && !badHosts.containsKey(it) }.shuffled()) {
            val ep = byHost.getValue(h).random()
            val r = probeOne(ep)
            tried += "$ep ${r.note}"
            if (r.kind == Kind.OK) { chosen = ep; break }
            badHosts[h] = now()
        }
        if (chosen == null && byHost.keys.none { it != curHost }) {
            // A list with one host only (a proxy of the user's own): another port of it is all there is.
            for (ep in byHost[curHost].orEmpty().filter { it != cur }.shuffled().take(3)) {
                val r = probeOne(ep)
                tried += "$ep ${r.note}"
                if (r.kind == Kind.OK) { chosen = ep; break }
            }
        }
        if (chosen == null) {
            // Nothing answers. Either every proxy is down or the network carries none of them — not
            // a reason to move anything. Forget the marks, so that the next round asks them all again.
            badHosts.clear()
            log("proxy guard acct ${id.take(6)}: ${cur.ifEmpty { "(none)" }} $reason, and no other proxy answers " +
                "[${tried.joinToString("; ").ifEmpty { "nothing left to try" }}] — not switching")
            return false
        }
        synchronized(s.switches) { s.switches += now() }
        s.lastSwitch = "${cur.ifEmpty { "—" }} → $chosen"
        s.lastSwitchAtMs = now()
        s.unregSince = now()                        // the registration clock starts again
        s.backoffMs = 0L; s.nextTryMs = 0L
        log("proxy switch acct ${id.take(6)}: ${cur.ifEmpty { "(none)" }} → $chosen — $reason [${tried.joinToString("; ")}]")
        accounts.switchProxyServer(id, chosen)
        return true
    }

    // ---- the proxy list -----------------------------------------------------------------------------

    /** Every `host:port` this account may use, from its own configuration. */
    private fun endpoints(app: Context, acc: Account): List<String> {
        val cfg = acc.config
        val listOn = runCatching { cfg[ConfigKey.PROXY_LIST_ENABLED] }.getOrNull() != "false"
        val url = runCatching { cfg[ConfigKey.PROXY_SERVER_LIST] }.getOrNull().orEmpty().trim()
        val own = runCatching { cfg[ConfigKey.PROXY_SERVER] }.getOrNull().orEmpty()
        if (!listOn || url.isEmpty()) return parse(own)
        val fetched = fetchList(app, url)
        val out = LinkedHashSet<String>()
        out += parse(fetched)
        if (out.isEmpty()) {
            out += parse(own)
            if (url.contains(UPSTREAM_LIST_HOST)) out += parse(BUILT_IN_LIST)
        }
        return out.toList()
    }

    private fun fetchList(app: Context, url: String): String {
        val t = now()
        if (listUrl == url && listText.isNotEmpty() && t - listAtMs < LIST_TTL_MS) return listText
        val prefs = app.getSharedPreferences("proxy_guard", Context.MODE_PRIVATE)
        val body = runCatching {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = TIMEOUT_MS; readTimeout = TIMEOUT_MS; useCaches = false
            }
            try { if (conn.responseCode == 200) conn.inputStream.bufferedReader().use { it.readText().take(8192) } else "" }
            finally { runCatching { conn.disconnect() } }
        }.getOrDefault("")
        if (parse(body).isNotEmpty()) {
            listText = body; listUrl = url; listAtMs = t
            prefs.edit().putString("list:$url", body).apply()
            return body
        }
        // Not fetched now: the copy from the last time it was.
        return prefs.getString("list:$url", "").orEmpty().also { if (it.isNotEmpty()) { listText = it; listUrl = url; listAtMs = t - LIST_TTL_MS + 10 * 60_000L } }
    }

    private val ENTRY = Regex("""^(?:https?://)?([A-Za-z0-9.\-]+)(?::(?:\[(\d+)-(\d+)]|(\d+)))?/?$""")

    internal fun parse(text: String): List<String> {
        val out = ArrayList<String>()
        for (raw in text.split('\n', ';', ',', ' ', '\t', '\r')) {
            val m = ENTRY.matchEntire(raw.trim()) ?: continue
            val host = m.groupValues[1]
            if (!host.contains('.')) continue
            val a = m.groupValues[2].toIntOrNull(); val b = m.groupValues[3].toIntOrNull()
            val one = m.groupValues[4].toIntOrNull()
            when {
                a != null && b != null && b >= a && b - a <= 512 -> for (p in a..b) out += "$host:$p"
                one != null -> out += "$host:$one"
                else -> out += "$host:80"
            }
        }
        return out
    }

    private fun hostOf(endpoint: String): String {
        val bare = endpoint.removePrefix("http://").removePrefix("https://").substringBefore('/')
        return bare.substringBeforeLast(':', bare).lowercase()
    }

    // ---- one probe ----------------------------------------------------------------------------------

    /** One HTTP request to the proxy's node-info page. BLOCKING, up to about 2 × [TIMEOUT_MS]. */
    fun probeOne(endpoint: String): Probe {
        val bare = endpoint.removePrefix("http://").removePrefix("https://").substringBefore('/')
        val host = bare.substringBeforeLast(':', bare)
        val port = if (bare.contains(':')) bare.substringAfterLast(':').toIntOrNull() ?: 80 else 80
        val addr = try { InetAddress.getByName(host) }
            catch (e: UnknownHostException) { return Probe(Kind.DNS) }
            catch (e: Exception) { return Probe(Kind.OTHER, detail = e.javaClass.simpleName) }
        return try {
            Socket().use { sock ->
                sock.connect(InetSocketAddress(addr, port), TIMEOUT_MS)
                sock.soTimeout = TIMEOUT_MS
                sock.getOutputStream().apply {
                    write("GET /node/info HTTP/1.1\r\nHost: $host:$port\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    flush()
                }
                val line = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.ISO_8859_1)).readLine()
                    ?: return Probe(Kind.RESET)                     // closed on us without a word
                val code = line.split(' ').getOrNull(1)?.toIntOrNull()
                    ?: return Probe(Kind.OTHER, detail = "not HTTP")
                if (code in 100..499) Probe(Kind.OK, code) else Probe(Kind.HTTP_ERROR, code)
            }
        } catch (e: SocketTimeoutException) {
            Probe(Kind.TIMEOUT)
        } catch (e: ConnectException) {
            val m = e.message.orEmpty()
            if (m.contains("ETIMEDOUT", true) || m.contains("timed out", true)) Probe(Kind.TIMEOUT)
            else if (m.contains("REFUSED", true)) Probe(Kind.REFUSED)
            else Probe(Kind.OTHER, detail = m.take(60).ifEmpty { "connect failed" })
        } catch (e: SocketException) {
            if (e.message.orEmpty().contains("reset", true)) Probe(Kind.RESET)
            else Probe(Kind.OTHER, detail = e.message.orEmpty().take(60).ifEmpty { "socket error" })
        } catch (e: Exception) {
            Probe(Kind.OTHER, detail = e.javaClass.simpleName)
        }
    }

    // ---- network identity and name resolution -------------------------------------------------------

    /** Changes when the phone moves to another network; empty when there is none. */
    private fun networkKey(app: Context): String = runCatching {
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return ""
        val n = cm.activeNetwork ?: return ""
        val lp = cm.getLinkProperties(n)
        val gw = lp?.routes?.firstOrNull { it.isDefaultRoute && it.gateway != null }?.gateway?.hostAddress.orEmpty()
        val own = lp?.linkAddresses?.firstOrNull()?.address?.hostAddress.orEmpty()
        "${lp?.interfaceName ?: "?"} $own via $gw"
    }.getOrDefault("")

    private val DNS_NAMES = listOf("dhtproxy1.jami.net", "dhtproxy2.jami.net", "turn.jami.net",
        "bootstrap.jami.net", "ns.jami.net", "config.jami.net")

    /**
     * Which name servers the system hands THIS app, and whether Jami's own names resolve through
     * them, with the time each took — into the recovery log. Written for a real question
     * (2026-12-05): the system counted thousands of failed look-ups for this app on a network whose
     * resolver answered every one of these names, and nothing inside the app could say which
     * resolver it was asking. On a network change, on a probe that fails to resolve, and hourly.
     */
    private fun dnsReportAsync(app: Context, log: (String) -> Unit) {
        lastDnsReportMs = now()
        Thread({
            runCatching {
                val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                val lp = cm?.activeNetwork?.let { cm.getLinkProperties(it) }
                val servers = lp?.dnsServers?.joinToString(",") { it.hostAddress.orEmpty() }.orEmpty()
                val priv = if (lp?.isPrivateDnsActive == true) (lp.privateDnsServerName ?: "on") else "off"
                val sb = StringBuilder("dns: if=${lp?.interfaceName ?: "?"} servers=[$servers] private=$priv")
                for (name in DNS_NAMES) {
                    val t0 = System.nanoTime()
                    val r = try { InetAddress.getAllByName(name).joinToString(",") { it.hostAddress.orEmpty() } }
                        catch (e: UnknownHostException) { "FAILED" }
                        catch (e: Exception) { "FAILED(${e.javaClass.simpleName})" }
                    sb.append(" · ").append(name.removeSuffix(".jami.net")).append('=').append(r)
                        .append(' ').append((System.nanoTime() - t0) / 1_000_000).append("ms")
                }
                log(sb.toString())
            }
        }, "proxy-guard-dns").start()
    }
}
