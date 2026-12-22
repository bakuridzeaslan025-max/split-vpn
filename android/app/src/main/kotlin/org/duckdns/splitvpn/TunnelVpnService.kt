package org.duckdns.splitvpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.os.SystemClock
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Base64
import androidx.core.content.ContextCompat
import com.google.android.gms.tasks.Tasks
import com.google.android.play.core.integrity.IntegrityManagerFactory
import com.google.android.play.core.integrity.IntegrityTokenRequest
import com.google.firebase.FirebaseApp
import com.google.firebase.remoteconfig.CustomSignals
import com.google.firebase.remoteconfig.FirebaseRemoteConfig
import com.google.firebase.remoteconfig.FirebaseRemoteConfigSettings
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Everything that needs a real TUN, the Go AAR or the network; swapped in unit tests. */
internal interface Backend {
    fun establish(service: VpnService, enabled: List<Service>, extra: List<Route>): ParcelFileDescriptor?
    /** On success takes ownership of [fd]; on failure the caller closes it. */
    fun start(fd: ParcelFileDescriptor, ep: TunnelVpnService.Endpoint, cred: ByteArray, domains: String, routes: String, cacheFile: String, desyncFile: String, host: tunnel.Host, logger: tunnel.Logger)
    fun stop()
    /**
     * New relay sessions go to [ep], open ones stay; Go then reports RelayDown for it afresh.
     * [suspect]: moving on from a dead one, apps are refused until a probe gets through.
     */
    fun setEndpoint(ep: TunnelVpnService.Endpoint, suspect: Boolean)
    /** The running endpoint's label only, its sessions and health untouched. */
    fun setEndpointId(id: String)
    /** Remote Config's dial_event_bp: the share of relay handshakes Go reports (Host.DialEvent). */
    fun setDialEvents(bp: Int)
    /** Remote Config's yt_race_ms for direct YouTube's relay leg; -1: Go's built-in value. */
    fun setRaceMs(ms: Int)
    fun networkChanged()
    fun networkLost()
    /** Drops Go's DNS cache only; the relay's health is networkChanged's business. */
    fun dnsChanged()
    fun probe(url: String)
    /**
     * TCP connects to :443 of every host on [network], past the tunnel, all
     * at once and within one deadline, DNS included. How many of [allowed]
     * and of [blocked] answered. Blocking.
     */
    fun whitelistProbe(network: Network, allowed: List<String>, blocked: List<String>): Pair<Int, Int>
    /** Play Integrity token for [nonce]; null when unavailable (no project number, no Google services). */
    fun integrityToken(ctx: Context, nonce: ByteArray): ByteArray?
    fun register(addr: String, sni: String, path: String, kind: Int, proof: ByteArray): ByteArray
    fun credExpires(cred: ByteArray): Long
    /** Debug test relay: verify its TLS against this PEM CA; empty restores the system roots. */
    fun trustCA(pem: String)
    /** Relays to try, in order; decrypting the baked-in list takes Go. */
    fun endpoints(): List<TunnelVpnService.Endpoint>
    fun decryptEndpoints(blob: String): String
    /** Fetches and activates Remote Config, blocking; throws when it cannot. */
    fun fetchConfig(): RcValues
    /** Relay bytes used today and the limit (0: none); over it Go refuses the relay and tells the host. */
    fun setQuota(used: Long, limit: Long)
    fun usage(): Long
    /** NXDOMAIN for ad domains; set before start. */
    fun setAdBlock(on: Boolean)
    /** YouTube direct, past the relay, with DPI bypass; set before start. */
    fun setDirect(on: Boolean)
    /** Remote Config's yt_strategies; set before every start. Returns what Go dropped as broken, "" if nothing. */
    fun setStrategies(json: String): String
    /** How many of setStrategies' entries Go kept. */
    fun strategyCount(): Int
    /** The default network for direct YouTube, see [TunnelVpnService.netKey]; the same key again is a no-op. */
    fun setNetKey(key: String)
    /** Unix seconds of the last session the relay let in (101); 0: none in this process. */
    fun lastRelayOk(): Long
    /** Firebase Analytics. Names and values in latin, never a site, an address or an error's text. */
    fun event(ctx: Context, name: String, params: Map<String, Any> = emptyMap())
    fun userProperty(ctx: Context, name: String, value: String)
    fun setAnalytics(ctx: Context, on: Boolean)
}

internal object GoBackend : Backend {
    override fun establish(service: VpnService, enabled: List<Service>, extra: List<Route>): ParcelFileDescriptor? {
        val b = service.Builder()
            .setSession("SplitVPN")
            .addAddress("10.255.0.1", 32)
            // Fake resolver served by the Go stack (DoH through the relay).
            .addDnsServer("10.255.0.2")
            .addRoute("10.255.0.2", 32)
            .setMtu(1500)
        for (r in enabled.flatMap { it.allRoutes } + extra) b.addRoute(r.address, r.prefix)
        return b.establish()
    }
    override fun start(fd: ParcelFileDescriptor, ep: TunnelVpnService.Endpoint, cred: ByteArray, domains: String, routes: String, cacheFile: String, desyncFile: String, host: tunnel.Host, logger: tunnel.Logger) {
        tunnel.Tunnel.setVerbose(BuildConfig.DEBUG)
        tunnel.Tunnel.start(fd.fd.toLong(), ep.addr, ep.host, ep.path, ep.id, cred, domains, routes, cacheFile, desyncFile, host, logger)
        fd.detachFd() // Go owns it now; Tunnel.stop() closes it
    }
    override fun trustCA(pem: String) = tunnel.Tunnel.trustCA(pem)
    override fun endpoints() = Endpoints.defaults
    override fun decryptEndpoints(blob: String): String = tunnel.Tunnel.decryptEndpoints(blob)
    // Goes past the relay: Go sends the RC and Installations hosts direct
    // (alwaysDirect in sni.go), though googleapis.com is a YouTube domain.
    override fun fetchConfig(): RcValues {
        val rc = FirebaseRemoteConfig.getInstance()
        Tasks.await(
            rc.setConfigSettingsAsync(
                FirebaseRemoteConfigSettings.Builder()
                    // RC throttles at about 5 fetches an hour; below the
                    // interval fetch answers from its own cache.
                    // A minute under the retry: equal ones would race, and
                    // every other retry would get RC's cache back.
                    .setMinimumFetchIntervalInSeconds(if (BuildConfig.DEBUG) 0 else 14 * 60)
                    .build(),
            ),
            10, TimeUnit.SECONDS,
        )
        // Always set, never only for debug: custom signals persist, and a
        // release installed over a debug build would keep "debug".
        // uid is the Analytics user_id: RC conditions can't see it, so a
        // per-device value (one device's quota) keys on this signal.
        val signals = CustomSignals.Builder()
            .put("build", if (BuildConfig.DEBUG) "debug" else "release")
            .put("uid", Crash.userId(FirebaseApp.getInstance().applicationContext))
            .build()
        Tasks.await(rc.setCustomSignals(signals), 10, TimeUnit.SECONDS)
        Tasks.await(rc.fetchAndActivate(), 60, TimeUnit.SECONDS)
        // Not asLong(): a typo in the console would throw and cost the endpoints too.
        val quota = rc.getValue("daily_quota_mb").takeIf { it.source == FirebaseRemoteConfig.VALUE_SOURCE_REMOTE }?.asString()?.trim()?.toLongOrNull()
        val yt = rc.getValue("yt_strategies").takeIf { it.source == FirebaseRemoteConfig.VALUE_SOURCE_REMOTE }?.asString()
        val bp = RemoteConfig.parseDialEventBp(rc.getValue("dial_event_bp").takeIf { it.source == FirebaseRemoteConfig.VALUE_SOURCE_REMOTE }?.asString())
        val race = RemoteConfig.parseYtRaceMs(rc.getValue("yt_race_ms").takeIf { it.source == FirebaseRemoteConfig.VALUE_SOURCE_REMOTE }?.asString())
        val whitelist = rc.getValue("whitelist_hosts").takeIf { it.source == FirebaseRemoteConfig.VALUE_SOURCE_REMOTE }?.asString()
        return RcValues(
            rc.getString("endpoints"), rc.getLong("min_version"), rc.getLong("latest_version"), rc.getString("update_url"), quota, yt,
            rc.getString("apk_url"), bp, rc.getString("apk_urls"), rc.getString("latest_name"), race, whitelist,
        )
    }
    override fun setQuota(used: Long, limit: Long) = tunnel.Tunnel.setQuota(used, limit)
    override fun usage() = tunnel.Tunnel.usage()
    override fun setAdBlock(on: Boolean) = tunnel.Tunnel.setAdBlock(on)
    override fun setDirect(on: Boolean) = tunnel.Tunnel.setDirect(on)
    override fun setStrategies(json: String): String = tunnel.Tunnel.setStrategies(json)
    override fun strategyCount() = tunnel.Tunnel.strategyCount().toInt()
    override fun setNetKey(key: String) = tunnel.Tunnel.setNetKey(key)
    override fun lastRelayOk() = tunnel.Tunnel.lastRelayOK()
    override fun event(ctx: Context, name: String, params: Map<String, Any>) = Analytics.event(ctx, name, params)
    override fun userProperty(ctx: Context, name: String, value: String) = Analytics.userProperty(ctx, name, value)
    override fun setAnalytics(ctx: Context, on: Boolean) = Analytics.setCollection(ctx, on)
    override fun integrityToken(ctx: Context, nonce: ByteArray): ByteArray? {
        val project = BuildConfig.INTEGRITY_PROJECT
        if (project == 0L) return null
        val request = IntegrityTokenRequest.builder()
            .setNonce(Base64.encodeToString(nonce, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING))
            .setCloudProjectNumber(project)
            .build()
        return try {
            Tasks.await(IntegrityManagerFactory.create(ctx).requestIntegrityToken(request), 30, TimeUnit.SECONDS)
                .token().toByteArray()
        } catch (e: Exception) {
            AppLog.e("integrity token", e, expected = true) // no GMS, no network, timeout
            null
        }
    }
    override fun register(addr: String, sni: String, path: String, kind: Int, proof: ByteArray): ByteArray =
        tunnel.Tunnel.register(addr, sni, path, kind.toLong(), proof)
    override fun credExpires(cred: ByteArray) = tunnel.Tunnel.credExpires(cred)
    override fun stop() = tunnel.Tunnel.stop()
    override fun setEndpoint(ep: TunnelVpnService.Endpoint, suspect: Boolean) = tunnel.Tunnel.setEndpoint(ep.addr, ep.host, ep.path, ep.id, suspect)
    override fun setEndpointId(id: String) = tunnel.Tunnel.setEndpointID(id)
    override fun setDialEvents(bp: Int) = tunnel.Tunnel.setDialEvents(bp.toLong())
    override fun setRaceMs(ms: Int) = tunnel.Tunnel.setRaceMs(ms.toLong())
    override fun networkChanged() = tunnel.Tunnel.networkChanged()
    override fun networkLost() = tunnel.Tunnel.networkLost()
    override fun dnsChanged() = tunnel.Tunnel.dnsChanged()
    override fun probe(url: String) {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = "HEAD"
        c.connectTimeout = 5000
        c.readTimeout = 5000
        c.instanceFollowRedirects = false
        c.responseCode
        c.disconnect()
    }
    // A host answers if any of its addresses does: a broken v6 must not
    // silence ya.ru. getAllByName has no timeout of its own, hence the one
    // deadline for all; a socket still connecting by then is closed.
    override fun whitelistProbe(network: Network, allowed: List<String>, blocked: List<String>): Pair<Int, Int> {
        val hosts = allowed + blocked
        val deadline = System.nanoTime() + TunnelVpnService.WHITELIST_PROBE_MS * 1_000_000
        val answered = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
        val decided = List(hosts.size) { AtomicBoolean() }
        val done = java.util.concurrent.CountDownLatch(hosts.size)
        val sockets = java.util.concurrent.ConcurrentLinkedQueue<Socket>()
        val pool = Executors.newCachedThreadPool { Thread(it, "WhitelistConnect").apply { isDaemon = true } }
        fun decide(i: Int) { if (decided[i].compareAndSet(false, true)) done.countDown() }
        try {
            hosts.forEachIndexed { i, host ->
                pool.execute {
                    try {
                        val addrs = network.getAllByName(host)
                        if (addrs.isEmpty()) decide(i)
                        val failed = AtomicInteger()
                        for (a in addrs) pool.execute {
                            try {
                                Socket().use { s ->
                                    sockets += s
                                    network.bindSocket(s)
                                    s.connect(InetSocketAddress(a, 443), ((deadline - System.nanoTime()) / 1_000_000).toInt().coerceAtLeast(1))
                                }
                                answered += i
                                decide(i)
                            } catch (_: Exception) {
                                if (failed.incrementAndGet() == addrs.size) decide(i)
                            }
                        }
                    } catch (_: Exception) {
                        decide(i)
                    }
                }
            }
            done.await(TunnelVpnService.WHITELIST_PROBE_MS, TimeUnit.MILLISECONDS)
            val got = answered.toSet()
            return got.count { it < allowed.size } to got.count { it >= allowed.size }
        } finally {
            sockets.forEach { runCatching { it.close() } }
            pool.shutdownNow()
        }
    }
}

internal enum class Outage { WHITELIST, SERVER_DOWN, UNCLEAR }

class TunnelVpnService : VpnService() {

    internal var backend: Backend = GoBackend

    companion object {
        const val ACTION_START = "org.duckdns.splitvpn.START"
        const val ACTION_STOP = "org.duckdns.splitvpn.STOP"
        const val ACTION_CRASH = "org.duckdns.splitvpn.CRASH" // debug smoke test, see MainActivity
        const val ACTION_BIND = "org.duckdns.splitvpn.BIND"
        const val EXTRA_SERVICES = "services"
        const val EXTRA_INVITE = "invite"
        const val EXTRA_ADBLOCK = "adblock"
        const val EXTRA_DIRECT = "yt_direct"
        // Debug builds only, for the instrumented tests against a relay on
        // the host: "id|host|ip|port|path", the PEM CA its TLS chains to, and
        // whether to forget the test credential first (renewal cases).
        const val EXTRA_ENDPOINT = "endpoint"
        // Instead of EXTRA_ENDPOINT: a list as Remote Config would bring it,
        // the blob's decrypted JSON. Taken like a fetched one (switching and
        // all), kept apart from the real cache; Firebase is not asked.
        const val EXTRA_RC_ENDPOINTS = "rc_endpoints"
        const val EXTRA_CA = "ca"
        const val EXTRA_FORGET_CRED = "forget_cred"
        // Debug builds: the daily limit in MB, as if Remote Config had sent
        // it, and today's count back to zero.
        const val EXTRA_QUOTA_MB = "quota_mb"
        const val EXTRA_QUOTA_RESET = "quota_reset"
        // Debug builds: Analytics collection on (DebugView). The SDK's flag
        // sticks across runs and overrides the manifest, so every START
        // without this extra turns it off again.
        const val EXTRA_ANALYTICS = "analytics"
        // Debug builds: whitelist_hosts as RC would bring it; the only way
        // the white-list probe runs against the test stand.
        const val EXTRA_WHITELIST_HOSTS = "whitelist_hosts"
        // Debug builds: the resolver to use instead of the network's own.
        const val EXTRA_DNS = "dns"
        const val ERR_NEED_CODE = "Нужен код доступа"
        const val ERR_NO_SERVER = "Не удалось обновить доступ: нет связи с сервером. Повторите позже"
        const val ERR_OFFLINE = "Нет сети. Доступ обновится сам, когда сеть появится"
        const val ERR_UPDATE_REQUIRED = "Эта версия больше не поддерживается — обновите приложение"
        const val ERR_QUOTA = "Дневной лимит трафика исчерпан"
        const val ERR_ESTABLISH = "Не удалось включить VPN"
        const val ERR_CRED_LOOP = "Сервер отклоняет подключение. Повторите позже"
        const val ERR_VPN_TAKEN = "Разрешение VPN занято другим приложением — откройте Split VPN и включите снова"

        // Failures of normal life: no network, VDS down, access denied, no VPN
        // permission. Anything else on the way up is a bug and gets a report.
        internal fun expected(e: Throwable) = e.message.orEmpty().let { m ->
            listOf("relay unreachable", "relay reply", "register reply", "rejected", "stopped", ERR_ESTABLISH, ERR_VPN_TAKEN, ERR_NEED_CODE, ERR_NO_SERVER, ERR_UPDATE_REQUIRED).any(m::contains)
        }
        // vpn_failed's reason. Our own messages only: any other text may carry an address.
        internal fun reasonOf(msg: String) = when (msg) {
            ERR_NEED_CODE -> "need_code"
            ERR_NO_SERVER -> "no_server"
            ERR_OFFLINE -> "offline"
            ERR_UPDATE_REQUIRED -> "update_required"
            ERR_QUOTA -> "quota"
            ERR_CRED_LOOP -> "cred_loop"
            ERR_ESTABLISH, ERR_VPN_TAKEN -> "establish"
            else -> "other"
        }
        // vpn_failed's src: who started. Only the UI sends the services; boot,
        // the resume on create and the offline retry rely on what ran last.
        internal fun srcOf(intent: Intent?) = when {
            intent == null -> "sticky"
            intent.action == SERVICE_INTERFACE -> "always_on"
            intent.hasExtra(EXTRA_SERVICES) -> "ui"
            else -> "resume"
        }
        // Renew this long before expiry so a week offline still ends connected.
        private const val RENEW_BEFORE_S = 24 * 3600L
        // Process-local prefs (:vpn only). Services.PREFS belongs to the UI
        // process; SharedPreferences are not safe across processes.
        const val PREFS = "vpn"
        const val KEY_WANTED = "wanted"
        // Wanted was dropped only for min_version: the update brings it back (BootReceiver).
        const val KEY_RESUME_AFTER_UPDATE = "resume_after_update"
        const val KEY_SERVICES = "services"
        const val KEY_ADBLOCK = "adblock"
        const val KEY_DIRECT = "yt_direct"
        const val DESYNC_FILE = "desync.json"
        const val KEY_FAILED_AT = "failed_at"
        // The last day relay_day went for.
        private const val KEY_RELAY_DAY = "analytics.relay_day"
        // A fresh process (bind, sticky restart) does not retry a failed
        // connect sooner than this; explicit START and boot always try.
        const val RESUME_BACKOFF_MS = 60_000L
        // After a registration refusal: retrying every resume only collects
        // more refusals, yet a refusal can be the issuer's own outage or a
        // late GMS after boot, so wanted stays and the retry is just rarer.
        const val KEY_NEED_CODE = "need_code"
        const val NEED_CODE_BACKOFF_MS = 3600_000L
        // When a running tunnel last restarted for the relay's 404. Another
        // 404 sooner than CRED_RESTART_GAP_MS gives up with ERR_CRED_LOOP: a relay
        // that lets the probe in and refuses the sessions would loop forever.
        const val KEY_CRED_RESTART_AT = "cred_restart_at"
        const val CRED_RESTART_GAP_MS = 10 * 60_000L
        // A listed site resolved outside the routes: the TUN is rebuilt with
        // the cached subnets, at most this often (rebuilds cut sessions).
        const val REBUILD_MIN_GAP_MS = 10 * 60_000L
        // And on a timer, in case the stale flag was swallowed by the gap.
        const val REBUILD_PERIOD_MS = 12 * 3600_000L
        const val CONFIG_PERIOD_MS = 6 * 3600_000L
        // While the server is unavailable: a new list may be published any
        // moment. Release stays just above RC's minimumFetchInterval, a retry
        // sooner would only get RC's own cache back.
        val CONFIG_RETRY_MS = if (BuildConfig.DEBUG) 90_000L else 15 * 60_000L
        // Every endpoint failed its verdict: the next round waits at least
        // this long instead of handshaking the whole list every few seconds.
        // As long as the fetch retry: a new list is the other way out.
        val ROUND_PAUSE_MS = CONFIG_RETRY_MS
        // Both double while the servers stay down, up to this many times the
        // base (15 min → 3 h in release): a phone in a drawer must not wake
        // four times an hour for a whole day. Anything new starts them short again.
        private const val BACKOFF_MAX = 12L
        internal fun backoff(base: Long, level: Int) = minOf(base shl minOf(level, 4), base * BACKOFF_MAX)
        // Start blocked by the cached min_version: how long it waits for a
        // fresh one before refusing on the cache.
        internal var VERSION_FETCH_WAIT_MS = 10_000L
        // A switch between networks is a moment without any: not worth a warning.
        private const val NO_NETWORK_AFTER_MS = 5_000L
        private const val NEW_NETWORK_GRACE_MS = 10_000L
        // Go retries the current relay on a new network at once: up to 10 s
        // of dial and 10 s of upgrade. Only then is "still down" news about it.
        internal const val NEW_NETWORK_SWITCH_MS = NEW_NETWORK_GRACE_MS + 20_000L
        private const val REPROBE_DELAY_MS = 5_000L
        // A probe started right after establish() may still go out on the old
        // network: Android moves its socket to the VPN half a second later and
        // the connection breaks. One more try is enough.
        internal var PROBE_RETRY_MS = 1_000L
        internal const val WHITELIST_PROBE_MS = 8_000L

        /**
         * The white-list probe's verdict. Every allowed one, not any: with the
         * package used up a carrier often keeps social networks free, and
         * vk.com answers alone.
         */
        internal fun whitelistVerdict(allowed: Int, allowedOf: Int, blocked: Int) = when {
            allowed < allowedOf -> Outage.UNCLEAR
            blocked == 0 -> Outage.WHITELIST
            else -> Outage.SERVER_DOWN
        }
        private const val WHY_NEW_LIST = "new list"
        private const val WHY_NETWORK = "network"
        // vpn_failed's detail for a TUN refused for want of the VPN permission.
        private const val PERM = "perm"
        internal const val CHANNEL_ID = "vpn_channel"
        private const val NOTIFICATION_ID = 1

        // The UI opens this channel's system page: it must exist before the
        // service ever posted on it.
        internal fun createChannel(ctx: Context) {
            ctx.getSystemService(NotificationManager::class.java)
                .createNotificationChannel(NotificationChannel(CHANNEL_ID, "Состояние VPN", NotificationManager.IMPORTANCE_LOW))
        }
        private const val QUOTA_NOTIFICATION_ID = 2
        internal const val PERM_NOTIFICATION_ID = 3
        internal const val CRED_NOTIFICATION_ID = 4
        // Both "the VPN went off in the background" notices. The id is the
        // old quota channel's, so a user's settings for it carry over.
        private const val OFF_CHANNEL_ID = "quota_channel"

        /**
         * Direct YouTube's name for the default network (Tunnel.setNetKey):
         * a carrier by its MCC-MNC, a Wi-Fi by an id Go turns into its
         * provider's ASN, anything else none. A Wi-Fi gets its id only once
         * its resolvers are known: Go asks them for the service's address.
         */
        internal fun netKey(cell: Boolean, wifi: Boolean, operator: String?, wifiId: String?) = when {
            cell -> "cell:" + operator.orEmpty().filter(Char::isDigit)
            wifi && wifiId != null -> "wifi@$wifiId"
            else -> ""
        }

        // What Go's picker last heard, and on which network. Per process,
        // as the picker: a stop, a rebuild or a new service instance must
        // not make it start over on the same network.
        @Volatile private var sentNetKey: String? = null
        @Volatile private var sentNet: Long? = null

        internal fun forgetNetKeyForTests() {
            sentNetKey = null
            sentNet = null
        }
    }

    // host is for SNI/cert only; the client never resolves it (would loop
    // through our own resolver). The relay lives behind the cover site at a
    // secret path. The list is the last one from Remote Config, else the
    // baked-in one. An unreachable relay does not fail start: the running
    // tunnel moves on by itself, see onNoServer.
    // id: Remote Config's label, for relay_dial; "" in lists from before it.
    // Not part of equality: a list that only brought labels is the same
    // list, or the first fetch after an update would switch servers.
    data class Endpoint(val host: String, val ip: String, val port: Int, val path: String) {
        var id = ""
            private set

        constructor(host: String, ip: String, port: Int, path: String, id: String) : this(host, ip, port, path) {
            this.id = id
        }

        val addr get() = "$ip:$port"
    }

    @Volatile private var testEndpoint: Endpoint? = null
    @Volatile private var testRc = false
    @Volatile private var testWhitelistHosts: Pair<List<String>, List<String>>? = null
    @Volatile private var testDns: String? = null
    // Never the real defaults under a test list: the emulator must not dial the VDS.
    // A pinned debug build (-PpinEndpoints) talks only to its baked list.
    private val endpoints get() = testEndpoint?.let { listOf(it) }
        ?: backend.endpoints().takeIf { BuildConfig.PINNED_ENDPOINTS && !testRc }
        ?: Endpoints.cached(this, testRc) ?: if (testRc) emptyList() else backend.endpoints()
    // What the running tunnel talks to; null while none runs.
    @Volatile private var current: Endpoint? = null
    // netName() when current was set or confirmed for the network: a
    // RelayDown(false) still on its way from the network before must not vouch for it.
    @Volatile private var currentNet: String? = null

    // The running one (a rebuild keeps it), else the last that worked on
    // this carrier, then the rest in order. The list's own entry: it has the label.
    private fun ordered(): List<Endpoint> {
        val list = endpoints
        // The test relay's list would drop every real record.
        val first = (current ?: netName()?.takeIf { testEndpoint == null }?.let { Endpoints.forNet(this, it, list, testRc) })
            ?.let { list.getOrNull(list.indexOf(it)) } ?: return list
        return listOf(first) + (list - first)
    }
    private val testStand get() = testEndpoint != null || testRc

    /**
     * Runs [op] against each endpoint until one succeeds. A relay that answered (rejected) is final,
     * unless [tryAll]: a registration 404 also means "not an issuer", so the rest still get asked
     * and the refusal wins over network errors only once none issued.
     */
    private fun <T> anyEndpoint(what: String, tryAll: Boolean = false, op: (Endpoint) -> T): T {
        var last: Exception = IllegalStateException("no endpoints: ${Endpoints.failure ?: "empty list"}")
        var refusal: Exception? = null
        for (ep in ordered()) {
            try {
                return op(ep)
            } catch (e: Exception) {
                if (e.message?.contains("rejected") == true) {
                    if (!tryAll) throw e
                    refusal = e
                }
                // The stack goes with the last failure, from whoever catches it.
                AppLog.e("$what via ${ep.host} failed: $e", expected = true)
                last = e
            }
        }
        throw refusal ?: last
    }

    // The UI's switch and the start thread both set Go: the saved value read and set
    // in one go, so a switch during the start is not undone by the START's value.
    private val adBlockLock = Any()

    private fun applyAdBlock() = synchronized(adBlockLock) { backend.setAdBlock(vpnPrefs.getBoolean(KEY_ADBLOCK, false)) }

    private val clients = mutableSetOf<Messenger>()
    private val messenger = Messenger(Handler(Looper.getMainLooper()) { msg ->
        when (msg.what) {
            VpnClient.MSG_REGISTER -> msg.replyTo?.let {
                clients += it; push(it); resetBackoff()
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) repostNotification()
                // The UI keeps the toggle off while min_version turns this version
                // away: only a fetch can tell it was lowered meanwhile.
                if (RemoteConfig.versions(this).required) fetchConfig("required")
            }
            VpnClient.MSG_UNREGISTER -> msg.replyTo?.let { clients -= it }
            VpnClient.MSG_LOG -> msg.data.getString(VpnClient.KEY_LINE)?.let { AppLog.i("ui: $it") }
            // Go checks the flag on every DNS query: no restart.
            VpnClient.MSG_ADBLOCK -> {
                val on = msg.data.getBoolean(VpnClient.KEY_ADBLOCK)
                synchronized(adBlockLock) {
                    vpnPrefs.edit().putBoolean(KEY_ADBLOCK, on).apply()
                    backend.setAdBlock(on)
                }
                backend.userProperty(this, "adblock", if (on) "on" else "off")
                AppLog.i("adblock: $on")
            }
        }
        true
    })

    private val stateListener: (VpnState, String?) -> Unit = { _, _ -> pushAll() }
    private val logListener: (List<String>) -> Unit = { pushAll() }

    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var defaultCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var tunnelThread: Thread? = null
    @Volatile private var probeThread: Thread? = null
    // Guards the stopping flag against the CONNECTED transition, so a STOP
    // that lands while Tunnel.start is running never sees CONNECTED after it.
    // An Object for its monitor: the start's wait for the fetch wakes on the fetch or a STOP.
    private val lock = Object()
    private var stopping = false

    private val vpnPrefs get() = getSharedPreferences(PREFS, MODE_PRIVATE)
    private val goLogger get() = AppLog.goLogger

    override fun onCreate() {
        super.onCreate()
        // Before anything logs them; the UI process masks by this list too.
        Endpoints.attach(this)
        Endpoints.remember(Endpoints.defaults + Endpoints.cached(this).orEmpty())
        AppLog.init(this)
        Crash.init(this, "vpn")
        TunnelState.subscribe(stateListener)
        TunnelState.subscribeLog(logListener)
        // The user hid the notification by blocking its channel or the app
        // (the menu sends them there); unblocking does not bring the posted
        // one back. API 28+: before that, repostNotification on UI bind.
        ContextCompat.registerReceiver(
            this, channelReceiver,
            IntentFilter(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED).apply {
                addAction(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        // Process came back (UI bind, boot, sticky restart) while the user
        // still wants the tunnel — bring it up without a tap.
        val failedAgo = System.currentTimeMillis() - vpnPrefs.getLong(KEY_FAILED_AT, 0)
        if (vpnPrefs.getBoolean(KEY_WANTED, false) && TunnelState.state == VpnState.DISCONNECTED &&
            failedAgo > if (vpnPrefs.getBoolean(KEY_NEED_CODE, false)) NEED_CODE_BACKOFF_MS else RESUME_BACKOFF_MS
        ) {
            AppLog.i("wanted=true on create, resuming")
            startForegroundService(Intent(this, TunnelVpnService::class.java).setAction(ACTION_START))
        }
    }

    override fun onBind(intent: Intent?): IBinder? {
        // The system binds with SERVICE_INTERFACE to control the VPN; the UI
        // binds with ACTION_BIND for state updates.
        if (intent?.action == SERVICE_INTERFACE) return super.onBind(intent)
        return messenger.binder
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        AppLog.i("onStartCommand action=${intent?.action}")
        when (intent?.action) {
            ACTION_CRASH -> if (BuildConfig.DEBUG) Crash.smokeTest(intent.getStringExtra("kind") ?: "vpn")
            ACTION_STOP -> {
                vpnPrefs.edit().putBoolean(KEY_WANTED, false).putBoolean(KEY_RESUME_AFTER_UPDATE, false).apply()
                cancelRetry()
                stopTunnel(stopSelfWhenDone = true)
            }
            // null: START_STICKY restart after the process was killed.
            // SERVICE_INTERFACE: always-on VPN from system settings.
            ACTION_START, SERVICE_INTERFACE, null -> {
                val services = intent?.getStringArrayListExtra(EXTRA_SERVICES)?.toSet()
                    ?: vpnPrefs.getStringSet(KEY_SERVICES, null)
                    ?: Services.ALL.filter { it.defaultEnabled }.map { it.id }.toSet()
                val adBlock = if (intent?.hasExtra(EXTRA_ADBLOCK) == true) intent.getBooleanExtra(EXTRA_ADBLOCK, false)
                    else vpnPrefs.getBoolean(KEY_ADBLOCK, false)
                val direct = if (intent?.hasExtra(EXTRA_DIRECT) == true) intent.getBooleanExtra(EXTRA_DIRECT, true)
                    else vpnPrefs.getBoolean(KEY_DIRECT, true)
                // A version still turned away sets resume_after_update again in startTunnel.
                vpnPrefs.edit().putBoolean(KEY_WANTED, true).putBoolean(KEY_RESUME_AFTER_UPDATE, false).apply()
                cancelRetry()
                if (BuildConfig.DEBUG) testHooks(intent)
                startForegroundCompat()
                startTunnel(services, adBlock, direct, intent?.getStringExtra(EXTRA_INVITE), srcOf(intent))
            }
        }
        return START_STICKY
    }

    // A START without the extras restores the real endpoints and CA: the
    // :vpn process, and Go's root pool with it, outlive a test run.
    private fun testHooks(intent: Intent?) = runCatching {
        collecting = intent?.getBooleanExtra(EXTRA_ANALYTICS, false) == true
        backend.setAnalytics(this, collecting)
        val ep = intent?.getStringExtra(EXTRA_ENDPOINT)?.split("|")?.takeIf { it.size == 5 }
        val rcList = intent?.getStringExtra(EXTRA_RC_ENDPOINTS)
        testEndpoint = ep?.let { (id, host, ip, port, path) -> Endpoint(host, ip, port.toInt(), path, id) }
        testRc = ep == null && rcList != null
        testWhitelistHosts = intent?.getStringExtra(EXTRA_WHITELIST_HOSTS)?.let(RemoteConfig::parseWhitelistHosts)
        testDns = intent?.getStringExtra(EXTRA_DNS)
        backend.trustCA(if (testStand) intent?.getStringExtra(EXTRA_CA).orEmpty() else "")
        if (ep != null) AppLog.i("test endpoint ${ep[1]} ${ep[2]}:${ep[3]}")
        if (testStand && intent?.getBooleanExtra(EXTRA_FORGET_CRED, false) == true) {
            Credentials.clear(this, test = true)
            // The last test's restart must not count against this one's.
            vpnPrefs.edit().remove(KEY_CRED_RESTART_AT).apply()
        }
        if (intent?.hasExtra(EXTRA_QUOTA_MB) == true) Quota.setLimitMb(this, intent.getLongExtra(EXTRA_QUOTA_MB, Quota.DEFAULT_MB))
        if (intent?.getBooleanExtra(EXTRA_QUOTA_RESET, false) == true) Quota.save(this, 0, Quota.today())
        if (testRc) {
            // Each test starts from its list's first, whatever worked in the last one.
            Endpoints.clearByNet(this, test = true)
            // A running tunnel takes it like a fetch; a stopped one starts on it.
            applyConfig(RcValues(rcList.orEmpty(), 0, 0, ""), decrypt = { it })
        }
    }.onFailure { AppLog.e("test hooks", it) }

    private fun pushAll() {
        for (c in clients.toList()) push(c)
    }

    private fun push(to: Messenger) {
        try {
            to.send(VpnClient.snapshot(TunnelState.state, TunnelState.lastError, TunnelState.logLines(), TunnelState.connectedAt, shownWaiting(), RemoteConfig.versions(this), Usage(usedNow(), Quota.limit(this), Quota.today()), directVerdict))
        } catch (_: RemoteException) {
            clients -= to
        }
    }

    private fun startForegroundCompat() {
        val notification = createNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private class NeedCode : Exception(ERR_NEED_CODE)
    // The TUN did not come up. [detail] for vpn_failed: "perm" when the VPN
    // permission is gone (another VPN took it), else the builder's exception
    // class, never its text (it may name an address); [cause] is that exception.
    private class NoTun(val detail: String?, cause: Throwable? = null) : Exception(if (detail == PERM) ERR_VPN_TAKEN else ERR_ESTABLISH, cause)
    // offline: no network with internet at all, so the retry is the network's
    // to trigger, not the user's.
    private class NoServer(val offline: Boolean) : Exception(ERR_NO_SERVER)

    /**
     * Credential to connect with: the stored one while it has more than a
     * day left, otherwise a fresh one from the issuer (Play Integrity first,
     * invite code second). A still-valid one survives a failed renewal.
     * Runs on the GoTunnel thread.
     */
    private fun ensureCredential(invite: String?): ByteArray {
        val now = System.currentTimeMillis() / 1000
        val cur = Credentials.load(this, testStand)
        val exp = cur?.let { backend.credExpires(it) } ?: 0L
        if (cur != null && exp > now + RENEW_BEFORE_S) return cur
        if (cur != null && exp <= now) Credentials.clear(this, testStand)

        val proofs = mutableListOf<Pair<Int, ByteArray>>()
        val nonce = ByteArray(32).also { SecureRandom().nextBytes(it) }
        backend.integrityToken(this, nonce)?.let { proofs += tunnel.Tunnel.KindIntegrity.toInt() to (nonce + it) }
        invite?.trim()?.takeIf { it.isNotEmpty() }?.let { proofs += tunnel.Tunnel.KindInvite.toInt() to it.toByteArray() }
        var refused = false
        for ((kind, proof) in proofs) {
            try {
                val cred = anyEndpoint("register", tryAll = true) { backend.register(it.addr, it.host, it.path, kind, proof) }
                Credentials.save(this, cred, testStand)
                AppLog.i("credential: registered kind=$kind, expires=${backend.credExpires(cred)}")
                TunnelState.log("Доступ получен")
                return cred
            } catch (e: Exception) {
                if (e.message?.contains("rejected") == true) refused = true
                AppLog.e("register kind=$kind failed", e, expected = expected(e))
            }
        }
        if (cur != null && exp > now) return cur
        // Offline, no proof reaches the issuer (Integrity itself needs the
        // network): asking for a code would send the user after the wrong fix.
        // Only an outright refusal is a code's business: an http error or an
        // odd status is the relay or nginx being broken, not the device.
        if (!refused) {
            val online = hasInternet()
            if (proofs.isNotEmpty() || !online) throw NoServer(offline = !online)
        }
        throw NeedCode()
    }

    private fun hasInternet() = getSystemService(ConnectivityManager::class.java).let { cm ->
        cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    }

    // Direct sockets must bypass the TUN, or a dial into a routed subnet
    // would come back into our own stack. RoutesStale: a listed site now
    // lives outside the routes, rebuild with the cache (rate-limited).
    private val host = object : tunnel.Host {
        override fun protect(fd: Long) = this@TunnelVpnService.protect(fd.toInt())
        override fun routesStale() { mainHandler.post { rebuildTunnel("routes stale") } }
        override fun dnsServers() = testDns ?: defaultDns?.second?.joinToString("\n") ?: ""
        override fun relayDown(down: Boolean) {
            relayDown = down
            mainHandler.post {
                if (down) freshDown = true else relayUp()
                updateWaiting()
            }
        }
        override fun quotaExceeded() { mainHandler.post { onQuotaExceeded() } }
        override fun quotaProgress() { mainHandler.post { onQuotaProgress() } }
        // Each Start gets its own Host for this: startHost.
        override fun credRejected(cred: ByteArray) {}
        override fun directVerdict(state: String) {
            directVerdict = state
            // Go tells unknown with direct off as well. On every Start too,
            // so the start itself does not set it: this would undo it.
            // testing goes as is: a pick still running is an answer too.
            backend.userProperty(this@TunnelVpnService, "yt_direct", if (directOff) "off" else state)
            mainHandler.post { pushAll() }
        }
        override fun dialEvent(id: String, result: String, ms: Long, asn: String) {
            if (!collecting) return
            // Before CONNECTED (Start's own probe, the most telling one) there is no default callback yet.
            val (network, caps) = defaultCaps ?: runCatching {
                getSystemService(ConnectivityManager::class.java).let { it.activeNetwork to it.getNetworkCapabilities(it.activeNetwork) }
            }.getOrDefault(null to null)
            val net = when {
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "wifi"
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "cell"
                else -> "other"
            }
            val op = if (net == "cell") carrier()?.filter(Char::isDigit)?.takeIf { it.isNotEmpty() } else null
            // Go's ASN is of the Wi-Fi it last heard of: a start on another one probes before its key comes.
            val wifiAsn = asn.takeIf { net == "wifi" && it.isNotEmpty() && network?.networkHandle == sentNet }
            // Failures only: at dial_event_bp 10000 the successes would push the rest out of the rotated log.
            if (BuildConfig.DEBUG && result != "ok") AppLog.i("relay_dial $id $result $ms ms $net${(op ?: wifiAsn)?.let { " $it" }.orEmpty()}")
            backend.event(
                this@TunnelVpnService, "relay_dial",
                buildMap<String, Any> {
                    put("ep", id)
                    put("net", net)
                    op?.let { put("op", it) }
                    wifiAsn?.let { put("asn", it) }
                    put("result", result)
                    put("ms", ms)
                },
            )
        }
    }
    // Direct YouTube off by the switch or with no strategy left: yt_direct
    // says "off" whatever Go's verdict.
    @Volatile private var directOff = false
    // The switch as the running tunnel was started with; a rebuild keeps it.
    @Volatile private var directOn = true
    @Volatile private var relayDown = false
    // Go's word on direct YouTube on this network, for the YouTube card.
    @Volatile private var directVerdict = "unknown"
    // Underlying networks with internet, to tell "no network" from "the
    // network blocks the server"; guarded by itself. Not VALIDATED: a
    // network that blocks the VDS often fails Android's check too.
    private val networks = mutableSetOf<Network>()
    // elapsedRealtime of the last network to appear / of the set going
    // empty. netLostAt is also stamped by watchNetwork on the tunnel thread:
    // the callback reports the current networks asynchronously, and the
    // grace covers that instead of a seed.
    private var netAppearedAt = 0L
    @Volatile private var netLostAt = 0L

    // Main thread only. Android knows about "no network" at once; the
    // relay's own verdict takes a breaker's worth of failures. Right after a
    // network appears the prober is still trying it: "server unavailable"
    // then would be a wrong diagnosis for a moment, so the old one stays.
    private fun updateWaiting() {
        mainHandler.removeCallbacks(recheckWaiting)
        val noNetwork = synchronized(networks) { networks.isEmpty() }
        val now = android.os.SystemClock.elapsedRealtime()
        val lostFor = now - netLostAt
        val appearedFor = now - netAppearedAt
        val w = when {
            TunnelState.state != VpnState.CONNECTED -> null
            noNetwork && lostFor >= NO_NETWORK_AFTER_MS -> Waiting.NO_NETWORK
            !relayDown -> null
            // A network gone for a moment, or none reported yet right after
            // the start: the old verdict stays until the grace is over.
            noNetwork -> TunnelState.waiting
            appearedFor < NEW_NETWORK_GRACE_MS -> TunnelState.waiting ?: Waiting.NO_SERVER
            else -> Waiting.NO_SERVER
        }
        when {
            noNetwork && lostFor < NO_NETWORK_AFTER_MS -> mainHandler.postDelayed(recheckWaiting, NO_NETWORK_AFTER_MS - lostFor)
            !noNetwork && appearedFor < NEW_NETWORK_GRACE_MS -> mainHandler.postDelayed(recheckWaiting, NEW_NETWORK_GRACE_MS - appearedFor)
        }
        // Go tells "down" once per endpoint: after a switch the stale
        // relayDown still says NO_SERVER, and only a fresh verdict judges the new one.
        val fresh = freshDown
        freshDown = false
        if (fresh) awaitingVerdict = false
        val was = TunnelState.waiting
        val changed = TunnelState.setWaiting(w)
        if (changed) AppLog.i("waiting: $w (no network=$noNetwork, relay down=$relayDown)")
        if (w == Waiting.NO_SERVER && (changed || fresh) && !awaitingVerdict) onNoServer()
        if (!changed) return
        // Not on a bare RelayDown: that one also comes with no network at all.
        mainHandler.removeCallbacks(noServerFetch)
        // Its run also checks for relay_down.
        if (w == Waiting.NO_SERVER) noServerFetch.run()
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, createNotification())
        // Pings measured during the outage are errors; measure again, once
        // the network that brought the relay back has settled (a Wi-Fi join
        // often follows right after).
        if (was != null && w == null) mainHandler.postDelayed({ running?.let { (enabled, _) -> reprobe(enabled) } }, REPROBE_DELAY_MS)
    }
    private val recheckWaiting = Runnable { updateWaiting() }

    // Main thread only. roundFails: endpoints judged down since the relay
    // last answered; the whole list down pauses the round.
    private var freshDown = false
    private var awaitingVerdict = false
    private var roundFails = 0
    private var paused = false
    private var roundLevel = 0
    private var fetchLevel = 0
    // uptimeMillis the pending nextRound / noServerFetch is due at.
    private var nextRoundAt = 0L
    private var noServerFetchAt = 0L
    private val nextRound = Runnable {
        paused = false
        roundFails = 0
        if (TunnelState.waiting == Waiting.NO_SERVER && !awaitingVerdict) onNoServer()
    }

    private fun resetRound() {
        mainHandler.removeCallbacks(nextRound)
        paused = false
        roundFails = 0
    }

    // The servers may well be reachable from here: the pause is over. The
    // current one gets Go's probe on this network first; a next network
    // restarts the wait, so Wi-Fi↔LTE flapping costs one switch, not one each.
    // A round from a network change at most once per base pause: networks
    // that keep changing (metro, the edge of a Wi-Fi) would each buy one.
    private fun newNetwork() {
        resetFetchBackoff()
        if (SystemClock.uptimeMillis() - networkRoundAt < ROUND_PAUSE_MS) return
        resetRound()
        resetRoundBackoff()
        mainHandler.removeCallbacks(switchOnNewNetwork)
        mainHandler.postDelayed(switchOnNewNetwork, NEW_NETWORK_SWITCH_MS)
    }
    private var networkRoundAt = -ROUND_PAUSE_MS
    private val switchOnNewNetwork = Runnable {
        checkOutage()
        if (TunnelState.waiting == Waiting.NO_SERVER && !awaitingVerdict) {
            networkRoundAt = SystemClock.uptimeMillis()
            onNoServer()
        }
    }

    private fun resetBackoff() {
        resetRoundBackoff()
        resetFetchBackoff()
    }

    // Timers already due later than a base wait from now come forward to it.
    private fun resetRoundBackoff() {
        roundLevel = 0
        val now = SystemClock.uptimeMillis()
        if (paused && nextRoundAt > now + ROUND_PAUSE_MS) {
            mainHandler.removeCallbacks(nextRound)
            nextRoundAt = now + ROUND_PAUSE_MS
            mainHandler.postAtTime(nextRound, nextRoundAt)
        }
    }

    private fun resetFetchBackoff() {
        fetchLevel = 0
        val now = SystemClock.uptimeMillis()
        if (TunnelState.waiting == Waiting.NO_SERVER && noServerFetchAt > now + CONFIG_RETRY_MS) {
            mainHandler.removeCallbacks(noServerFetch)
            noServerFetchAt = now + CONFIG_RETRY_MS
            mainHandler.postAtTime(noServerFetch, noServerFetchAt)
        }
    }

    private fun relayUp() {
        mainHandler.removeCallbacks(switchOnNewNetwork)
        // Not shown: updateWaiting right after takes NO_SERVER away and tells
        // the UI, a push before it would flash "server unavailable".
        newOutageEpisode(show = false)
        resetRound()
        resetBackoff()
        awaitingVerdict = false
        checkDay()
        checkActive()
        val ep = current ?: return
        val net = netName() ?: return
        // One from the network before, posted before followNetwork ran, would vouch for an untried one.
        if (testEndpoint == null && net == currentNet) Endpoints.setForNet(this, net, ep, testRc)
    }

    // The current endpoint is down with a network that has internet. The
    // instrumented tests' relay is the only one they have, and a single
    // endpoint is left to Go's own prober.
    private fun onNoServer() {
        val list = endpoints
        if (testEndpoint != null || paused || list.size < 2) return
        if (++roundFails >= list.size) {
            paused = true
            val wait = backoff(ROUND_PAUSE_MS, roundLevel++)
            AppLog.i("endpoint: all ${list.size} down, next round in ${wait / 1000} s")
            nextRoundAt = SystemClock.uptimeMillis() + wait
            mainHandler.postAtTime(nextRound, nextRoundAt)
            return
        }
        switchEndpoint(list[(list.indexOf(current) + 1) % list.size], "no server")
    }

    // Main thread only. New relay sessions go to [ep], open ones stay.
    private fun switchEndpoint(ep: Endpoint, why: String) {
        if (current == null || synchronized(lock) { stopping || rebuilding || TunnelState.state != VpnState.CONNECTED }) return
        try {
            backend.setEndpoint(ep, suspect = why != WHY_NEW_LIST)
        } catch (e: Exception) {
            AppLog.e("set endpoint", e)
            return
        }
        current = ep
        currentNet = netName()
        awaitingVerdict = true
        val list = endpoints
        val n = list.indexOf(ep) + 1
        if (why == WHY_NETWORK) {
            // Not in the journal: no server is down, and Wi-Fi↔LTE would add a line on every change.
            AppLog.i("endpoint: #$n of ${list.size} for ${netLabel(currentNet)} ($why)")
            return
        }
        AppLog.i("endpoint: switched to #$n of ${list.size} ($why)")
        // No ": " in these: MainActivity reads "<name>: <ping>" lines as probes.
        TunnelState.log(
            when {
                why == WHY_NEW_LIST -> "Получен новый список серверов"
                n == 1 -> "Сервер недоступен, возвращаюсь на основной"
                else -> "Сервер недоступен, переключаюсь на резервный ($n из ${list.size})"
            },
        )
    }

    // A list that differs from the cache is the operator's word: back to
    // its first. The same list again (every fetch on NO_SERVER) must not
    // pull the tunnel back onto a dead first one.
    private var missedChange = false

    private fun onNewList(changed: Boolean) {
        if (changed) Endpoints.clearByNet(this, testRc)
        if (changed && (current == null || synchronized(lock) { stopping || rebuilding || TunnelState.state != VpnState.CONNECTED })) {
            // Connecting or rebuilding: the tunnel may still come up on the
            // old list's endpoint, and the check once it is up must know.
            missedChange = true
            return
        }
        val cur = current ?: return
        val list = endpoints
        // A cache from before the labels: they come with a fetch, without a switch.
        list.getOrNull(list.indexOf(cur))?.takeIf { it.id != cur.id }?.let { labelled ->
            if (synchronized(lock) { stopping || rebuilding || TunnelState.state != VpnState.CONNECTED }) return@let
            backend.setEndpointId(labelled.id)
            current = labelled
        }
        if (!changed && cur in list) return
        resetRound()
        resetBackoff()
        val first = list.firstOrNull() ?: return
        if (first != cur) {
            switchEndpoint(first, WHY_NEW_LIST)
        } else if (TunnelState.waiting == Waiting.NO_SERVER && !awaitingVerdict) {
            // Already on it and known down: re-dialing it would only reset
            // Go's breaker, and no fresh verdict would ever come to move on.
            onNoServer()
        }
    }

    // Only a start blocked by min_version waits for it (on lock): until
    // it lands the cache is what we have. One at a time, a trigger during a
    // fetch is dropped.
    private val fetching = AtomicBoolean(false)
    private val periodicFetch = object : Runnable {
        override fun run() {
            fetchConfig("periodic")
            mainHandler.postDelayed(this, CONFIG_PERIOD_MS)
        }
    }
    private val noServerFetch = object : Runnable {
        override fun run() {
            checkOutage(recheck = true)
            fetchConfig("no server")
            noServerFetchAt = SystemClock.uptimeMillis() + backoff(CONFIG_RETRY_MS, fetchLevel++)
            mainHandler.postAtTime(this, noServerFetchAt)
        }
    }

    // The start's fetch races the TUN: its socket, opened before the TUN
    // took Google's routes, got reset on a phone at every start with a
    // credential. One opened once connected goes through Go and lives, so a
    // start whose fetch got no answer fetches once more then. Any answer
    // clears it before `fetching` goes false: CONNECTED must not take a
    // fetch that just landed for a failed one.
    @Volatile private var fetchAgain = false

    // Main thread only, as every fetchConfig: `fetching` cannot turn true meanwhile.
    private fun fetchAgainIfConnected() {
        // `fetching` first: false, it shows the flag as its fetch left it.
        if (fetching.get() || !fetchAgain || TunnelState.state != VpnState.CONNECTED) return
        fetchAgain = false
        fetchConfig("connected")
    }

    private fun stopFetching() {
        mainHandler.removeCallbacks(periodicFetch)
        mainHandler.removeCallbacks(noServerFetch)
    }

    private fun fetchConfig(why: String) {
        // The instrumented tests' relay: the real Firebase is none of their business.
        if (testStand) return
        if (!fetching.compareAndSet(false, true)) return
        Thread({
            try {
                val v = backend.fetchConfig()
                fetchAgain = false
                applyConfig(v, backend::decryptEndpoints)
            } catch (e: Throwable) {
                AppLog.e("remote config ($why) failed", e, expected = true) // offline, throttled
            } finally {
                fetching.set(false)
                synchronized(lock) { lock.notifyAll() }
                if (fetchAgain) mainHandler.post { fetchAgainIfConnected() }
            }
        }, "RemoteConfig").start()
    }

    private fun applyConfig(v: RcValues, decrypt: (String) -> String) {
        val before = Endpoints.cached(this, testRc)
        val versions = RemoteConfig.versions(this)
        val limit = Quota.limit(this)
        RemoteConfig.apply(this, v, decrypt, testRc)
        backend.setDialEvents(RemoteConfig.dialEventBp(this))
        // The way back to no race works without a restart.
        backend.setRaceMs(RemoteConfig.ytRaceMs(this))
        val after = Endpoints.cached(this, testRc)
        if (after != null) mainHandler.post { onNewList(changed = after != before) }
        if (RemoteConfig.versions(this) != versions) mainHandler.post { onNewVersions() }
        if (Quota.limit(this) != limit) mainHandler.post { onNewLimit() }
    }

    // Main thread only. A lower limit already used up stops the tunnel via
    // Go's QuotaExceeded; a raised one lets the next tap through.
    private fun onNewLimit() {
        AppLog.i("quota: limit ${Quota.limit(this)} bytes")
        if (countDay >= 0) backend.setQuota(backend.usage(), Quota.limit(this))
        synchronized(lock) {
            if (TunnelState.state == VpnState.ERROR && TunnelState.lastError == ERR_QUOTA && !Quota.exceeded(usedNow(), Quota.limit(this))) {
                TunnelState.set(VpnState.DISCONNECTED)
                getSystemService(NotificationManager::class.java).cancel(QUOTA_NOTIFICATION_ID)
            }
        }
        pushAll()
    }

    // The day Go's count began, -1 before any in this process. Go's counter
    // outlives Stop, so after it the count is still Go's to tell.
    @Volatile private var countDay = -1L

    private fun usedNow() = if (countDay == Quota.today()) backend.usage() else Quota.used(this)

    // Main thread only. Midnight has passed since the count began: today's
    // starts at zero. Go's full count, not the last step saved, is the
    // day's traffic. A count from tomorrow (the clock went back) is dropped.
    private fun rollDay(): Boolean {
        val today = Quota.today()
        if (countDay < 0 || countDay == today) return false
        if (countDay < today) relayDay(countDay, backend.usage())
        backend.setQuota(0, Quota.limit(this))
        countDay = today
        Quota.save(this, 0, today)
        AppLog.i("quota: new day")
        return true
    }

    // Main thread only. The day also turns on the screen and the network,
    // not only on Go's 64 MB steps: a quiet night would leave the new day's
    // first traffic in yesterday's count, and relay_day late. Apart from
    // checkActive: the limit's day must not depend on Analytics.
    private fun checkDay() {
        if (countDay < 0 || synchronized(lock) { stopping || TunnelState.state != VpnState.CONNECTING && TunnelState.state != VpnState.CONNECTED }) return
        rollDay()
    }

    // Main thread only. relay_day: the relay's traffic of a day gone by, for
    // the VDS's load; each day once, whenever it gets sent.
    private fun relayDay(day: Long, bytes: Long) {
        if (!collecting || bytes <= 0 || day <= vpnPrefs.getLong(KEY_RELAY_DAY, -1)) return
        vpnPrefs.edit().putLong(KEY_RELAY_DAY, day).apply()
        backend.event(this, "relay_day", mapOf("mb" to (bytes + Quota.MB - 1) / Quota.MB))
    }

    // Main thread only. Go's step of traffic: to prefs, and to the UI with it.
    // A killed process loses at most a step of the day.
    private fun onQuotaProgress() {
        if (countDay < 0 || synchronized(lock) { stopping || TunnelState.state != VpnState.CONNECTING && TunnelState.state != VpnState.CONNECTED }) return
        if (rollDay()) return
        Quota.save(this, backend.usage(), countDay)
        pushAll()
    }

    // Main thread only. Go refuses the relay from now on; the VPN goes off
    // for the rest of the day, so the apps are not left with a dead route.
    private fun onQuotaExceeded() {
        if (synchronized(lock) { stopping || TunnelState.state != VpnState.CONNECTING && TunnelState.state != VpnState.CONNECTED }) return
        // Go's count may still be yesterday's: only traffic rolls the day.
        if (rollDay()) return
        // Raised meanwhile: Go judged by the old limit.
        if (!Quota.exceeded(backend.usage(), Quota.limit(this))) return
        daily("quota_exhausted")
        AppLog.i("quota: ${backend.usage()} of ${Quota.limit(this)} bytes used, stopping")
        vpnPrefs.edit().putBoolean(KEY_WANTED, false).apply()
        cancelRetry()
        notifyQuota()
        stopTunnel(stopSelfWhenDone = true, error = ERR_QUOTA)
    }

    // The Host of the latest Start. Go reports CredRejected once per Start,
    // and a report of an older one (its goroutine late) must not count for
    // this one: kept while connecting, it would set off the restart cap.
    @Volatile private var goHost: tunnel.Host? = null

    private fun startHost(): tunnel.Host = object : tunnel.Host by host {
        override fun credRejected(cred: ByteArray) { mainHandler.post { onCredRejected(this) } }
    }.also { goHost = it }

    // Main thread only. The relay answered a session 404: the credential
    // expired or was revoked (or an older relay's session limit, which said
    // 404 too). A restart tells them apart: its probe registers again on a
    // real refusal, and passes once Stop has closed the sessions.
    private fun onCredRejected(from: tunnel.Host) {
        if (from !== goHost) return
        val state = synchronized(lock) { if (stopping) return; TunnelState.state }
        // Go armed the report before the start got to CONNECTED.
        if (state == VpnState.CONNECTING) {
            pendingRejected = from
            return
        }
        if (state != VpnState.CONNECTED) return
        val now = System.currentTimeMillis()
        // The probe let the credential in, so it is not a code's business.
        if (now - vpnPrefs.getLong(KEY_CRED_RESTART_AT, 0) in 0 until CRED_RESTART_GAP_MS) {
            AppLog.i("credential rejected by relay again within ${CRED_RESTART_GAP_MS / 60_000} min, giving up")
            vpnPrefs.edit().putLong(KEY_FAILED_AT, now).apply()
            daily("vpn_failed", "cred_loop", "run")
            notifyOff(CRED_NOTIFICATION_ID, ERR_CRED_LOOP)
            stopTunnel(stopSelfWhenDone = true, error = ERR_CRED_LOOP)
            return
        }
        vpnPrefs.edit().putLong(KEY_CRED_RESTART_AT, now).apply()
        AppLog.i("credential rejected by relay while running, restarting")
        stopTunnel {
            // A STOP or onRevoke while this one ran: theirs was skipped.
            if (!vpnPrefs.getBoolean(KEY_WANTED, false)) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                cancelLateNotification()
                stopSelf()
                return@stopTunnel
            }
            // The start's code too, as the offline retry does: one already used is only refused.
            startTunnel(vpnPrefs.getStringSet(KEY_SERVICES, null).orEmpty(), vpnPrefs.getBoolean(KEY_ADBLOCK, false), vpnPrefs.getBoolean(KEY_DIRECT, true), startInvite, "run")
        }
    }

    // Main thread only. The last start's invite, for onCredRejected's.
    private var startInvite: String? = null
    // Main thread only. A report that came while connecting, for CONNECTED.
    private var pendingRejected: tunnel.Host? = null

    private fun notifyQuota() = notifyOff(QUOTA_NOTIFICATION_ID, "$ERR_QUOTA. Включите VPN снова после 00:00")

    // The tunnel goes down in the background, often with the app closed:
    // the notification is how the user learns why.
    private fun notifyOff(id: Int, why: String) {
        val nm = getSystemService(NotificationManager::class.java)
        // Not the VPN's quiet channel: this one has to be noticed.
        nm.createNotificationChannel(NotificationChannel(OFF_CHANNEL_ID, "VPN выключен", NotificationManager.IMPORTANCE_DEFAULT))
        val open = android.app.PendingIntent.getActivity(
            this, 1,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            android.app.PendingIntent.FLAG_IMMUTABLE,
        )
        nm.notify(
            id,
            Notification.Builder(this, OFF_CHANNEL_ID)
                .setContentTitle("Split VPN выключен")
                .setContentText(why)
                .setStyle(Notification.BigTextStyle().bigText(why))
                .setSmallIcon(android.R.drawable.ic_menu_compass)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build(),
        )
    }

    private fun onNewVersions() {
        // min_version lowered: the red banner goes by itself, the next tap connects.
        synchronized(lock) {
            if (TunnelState.state == VpnState.ERROR && TunnelState.lastError == ERR_UPDATE_REQUIRED && !RemoteConfig.versions(this).required) {
                AppLog.i("min_version ${RemoteConfig.versions(this).min} lets this version through")
                TunnelState.set(VpnState.DISCONNECTED)
            }
        }
        pushAll()
        // Only while in the foreground: a notify() after that leaves an orphan.
        if (TunnelState.state == VpnState.CONNECTING || TunnelState.state == VpnState.CONNECTED || retryOnNetwork != null) {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, createNotification())
        }
    }

    // The system's default network and its resolvers. protect()ed sockets
    // leave by it, and another network's resolver may refuse them (a
    // carrier's does a Wi-Fi address). Never the VPN's own: that one is our
    // fake DNS and would loop.
    @Volatile private var defaultDns: Pair<Network, List<String>>? = null
    // The default network and whether Android found internet on it.
    @Volatile private var defaultValidated: Pair<Network, Boolean>? = null
    // elapsedRealtime the default network last changed. A network up for
    // long (LTE beside a Wi-Fi) is new to the relay once it becomes the
    // default. Main thread only.
    private var defaultChangedAt = 0L
    private val mainHandler = Handler(Looper.getMainLooper())
    private val disconnectFallback = Runnable {
        synchronized(lock) {
            stopping = false
            if (TunnelState.state != VpnState.DISCONNECTED) TunnelState.set(VpnState.DISCONNECTED)
        }
    }
    private val deferredRebuild = Runnable { rebuildTunnel("deferred") }
    private val periodicRebuild = object : Runnable {
        override fun run() {
            rebuildTunnel("periodic")
            mainHandler.postDelayed(this, REBUILD_PERIOD_MS)
        }
    }
    // What the tunnel runs with, for rebuilds.
    private var running: Pair<List<Service>, ByteArray>? = null
    private var routesInTun: List<Route> = emptyList()
    @Volatile private var lastRebuildAt = 0L
    private var rebuilding = false

    private fun establishTun(enabled: List<Service>): ParcelFileDescriptor {
        val known = enabled.flatMap { it.allRoutes }
        val extra = RouteCache.routesFor(this, enabled, known)
        if (extra.isNotEmpty()) AppLog.i("routes: +${extra.size} from cache: ${extra.joinToString { it.address }}")
        routesInTun = known + extra
        val fd = try {
            backend.establish(this, enabled, extra)
        } catch (e: Exception) {
            throw NoTun(e.javaClass.simpleName, e)
        }
        // null: not prepared, by the docs. Asked only now, on a failure.
        return fd ?: throw NoTun(if (VpnService.prepare(this) != null) PERM else null)
    }

    private fun startGo(fd: ParcelFileDescriptor, cred: ByteArray, enabled: List<Service>) {
        // Before each start, a rebuild's too: the list may have come with a fetch since.
        val yt = RemoteConfig.ytStrategies(this)
        val dropped = backend.setStrategies(yt)
        // Before Go starts: it tells a verdict at once. Empty is also a list
        // Go dropped whole as broken.
        directOff = !directOn || backend.strategyCount() == 0
        backend.setDialEvents(RemoteConfig.dialEventBp(this))
        backend.setRaceMs(RemoteConfig.ytRaceMs(this))
        // RC serves the same value on every fetch: a report the first time only.
        if (dropped.isNotEmpty()) AppLog.e("yt_strategies: dropped $dropped", expected = !RemoteConfig.firstDrop(this, yt, RemoteConfig.KEY_DROPPED_YT))
        anyEndpoint("start") {
            val domains = enabled.flatMap { s -> s.domains }.joinToString("\n")
            val routes = routesInTun.joinToString("\n") { r -> "${r.address}/${r.prefix}" }
            // Before start: Go's first verdict may reach relayUp while start still runs.
            current = it
            currentNet = netName()
            backend.start(fd, it, cred, domains, routes, RouteCache.file(this).path, File(filesDir, DESYNC_FILE).path, startHost(), goLogger)
            running = enabled to cred
            AppLog.i("Go tunnel started via ${it.host}")
        }
    }

    private fun startTunnel(serviceIds: Set<String>, adBlock: Boolean, direct: Boolean, invite: String?, src: String) {
        synchronized(lock) {
            // While stopping, the stop thread still owns tunnelThread and Go;
            // wanted stays true, so the next bind/boot brings it back.
            if (stopping || TunnelState.state == VpnState.CONNECTING || TunnelState.state == VpnState.CONNECTED) {
                AppLog.i("startTunnel: busy (state=${TunnelState.state}, stopping=$stopping), skip")
                return
            }
            TunnelState.clearLog()
            TunnelState.set(VpnState.CONNECTING)
        }
        startInvite = invite
        pendingRejected = null
        // Before any refusal below: its reason is not the permission. The
        // quota notice stays past the quota check, a refusal there keeps it.
        getSystemService(NotificationManager::class.java).cancel(PERM_NOTIFICATION_ID)
        getSystemService(NotificationManager::class.java).cancel(CRED_NOTIFICATION_ID)
        AppLog.i("startTunnel services=$serviceIds adblock=$adBlock direct=$direct")
        // Before any fail: the SDK stamps it on every event after it. Its
        // share among the active also tells when the ad list starts to
        // block the hosts Analytics sends to.
        backend.userProperty(this, "adblock", if (adBlock) "on" else "off")

        val enabled = Services.ALL.filter { it.id in serviceIds }
        if (enabled.isEmpty()) {
            fail("Не выбран ни один сервис", src = src)
            return
        }
        val used = Quota.used(this)
        val limit = Quota.limit(this)
        if (Quota.exceeded(used, limit)) {
            AppLog.i("startTunnel: quota $used of $limit bytes used today")
            // Boot and always-on would only come back here.
            vpnPrefs.edit().putBoolean(KEY_WANTED, false).apply()
            fail(ERR_QUOTA, src = src)
            // A limit raised in RC lifts the refusal (onNewLimit); nothing else would fetch it.
            fetchConfig("quota")
            return
        }
        // The tunnel was off at midnight: the last day's count is in prefs
        // (stopTunnel saves Go's exact one). Here, not with the save below:
        // that one comes only past the credential and the TUN.
        if (Quota.day(this) in 0 until Quota.today()) relayDay(Quota.day(this), Quota.stored(this))
        getSystemService(NotificationManager::class.java).cancel(QUOTA_NOTIFICATION_ID)
        // Persisted only when these routes really go in, so a null-intent
        // restart reproduces what was running, not what was asked last.
        vpnPrefs.edit().putStringSet(KEY_SERVICES, serviceIds).putBoolean(KEY_ADBLOCK, adBlock).putBoolean(KEY_DIRECT, direct).remove(KEY_NEED_CODE).apply()
        current = null
        followed = null
        sinceStart = true
        followSkip = null
        followRoundAt = -ROUND_PAUSE_MS
        mainHandler.removeCallbacks(switchOnNewNetwork)
        newOutageEpisode()
        networkRoundAt = -ROUND_PAUSE_MS
        resetRound()
        resetBackoff()
        missedChange = false
        freshDown = false
        awaitingVerdict = false
        stopFetching()
        fetchAgain = true
        fetchConfig("start")
        mainHandler.postDelayed(periodicFetch, CONFIG_PERIOD_MS)
        // Not against the instrumented tests' relay: RC's versions are not about it.
        val tooOld = !testStand && RemoteConfig.versions(this).required

        tunnelThread = Thread({
            var fd: ParcelFileDescriptor? = null
            try {
                // The cache may predate a lowered min_version: the start's own
                // fetch decides, and only when it fails or hangs, the cache.
                if (tooOld) {
                    // A STOP wakes it too: its thread joins this one.
                    val stopped = synchronized(lock) {
                        val until = System.nanoTime() + VERSION_FETCH_WAIT_MS * 1_000_000
                        var left = VERSION_FETCH_WAIT_MS
                        while (!stopping && fetching.get() && left > 0) {
                            lock.wait(left)
                            left = (until - System.nanoTime()) / 1_000_000
                        }
                        stopping
                    }
                    if (stopped) return@Thread
                    val versions = RemoteConfig.versions(this)
                    if (versions.required) {
                        AppLog.i("startTunnel: version ${BuildConfig.VERSION_CODE} below min_version ${versions.min}")
                        // No retries on bind or boot: only an update gets past this.
                        vpnPrefs.edit().putBoolean(KEY_WANTED, false).putBoolean(KEY_RESUME_AFTER_UPDATE, true).apply()
                        if (!synchronized(lock) { stopping }) fail(ERR_UPDATE_REQUIRED, src = src)
                        return@Thread
                    }
                }
                var cred = ensureCredential(invite)
                fd = establishTun(enabled)
                AppLog.i("TUN established, fd=${fd.fd}, starting Go tunnel")
                // countDay first: a fetch landing meanwhile sets Go itself,
                // or its limit is read here, or it lost to ours and goes again.
                val day = Quota.today()
                countDay = day
                val limitNow = Quota.limit(this)
                backend.setQuota(used, limitNow)
                if (Quota.limit(this) != limitNow) mainHandler.post { onNewLimit() }
                Quota.save(this, used, day)
                applyAdBlock()
                backend.setDirect(direct)
                directOn = direct
                try {
                    startGo(fd, cred, enabled)
                } catch (e: Exception) {
                    if (e.message?.contains("credential rejected") != true) throw e
                    // Revoked or expired on the server side: register again.
                    // The TUN must be down meanwhile, Integrity needs DNS.
                    AppLog.i("credential rejected by relay, registering again")
                    fd.close()
                    fd = null
                    Credentials.clear(this, testStand)
                    cred = ensureCredential(invite)
                    fd = establishTun(enabled)
                    startGo(fd, cred, enabled)
                }
                fd = null
                vpnPrefs.edit().remove(KEY_FAILED_AT).apply()
                val connected = synchronized(lock) {
                    // STOP arrived meanwhile: its thread joins us and stops Go.
                    if (stopping) return@synchronized false
                    TunnelState.set(VpnState.CONNECTED)
                    watchNetwork()
                    watchScreen()
                    mainHandler.post { updateWaiting() }
                    mainHandler.post { checkActive() }
                    mainHandler.post { fetchAgainIfConnected() }
                    mainHandler.post { pendingRejected?.let { pendingRejected = null; onCredRejected(it) } }
                    // A list that landed while connecting could not switch.
                    mainHandler.post { onNewList(changed = missedChange.also { missedChange = false }) }
                    mainHandler.removeCallbacks(periodicRebuild)
                    mainHandler.postDelayed(periodicRebuild, REBUILD_PERIOD_MS)
                    probeThread = Thread({ probeServices(enabled) }, "Probe")
                    true
                }
                if (!connected) return@Thread
                TunnelState.log("Туннель поднят")
                probeThread?.start()
            } catch (e: Throwable) {
                // A builder's exception is a bug, not the permission.
                AppLog.e("startTunnel failed", e, expected = if (e is NoTun) e.cause == null else expected(e))
                fd?.close()
                if (e is NeedCode) vpnPrefs.edit().putBoolean(KEY_NEED_CODE, true).apply()
                // STOP already running: it will report DISCONNECTED itself.
                if (synchronized(lock) { stopping }) return@Thread
                val msg = e.message ?: e.javaClass.simpleName
                when {
                    e is NoServer && e.offline -> retryWhenOnline(serviceIds, invite, src)
                    e is NoServer -> fail(msg, reason = "no_server", src = src)
                    e is NeedCode -> {
                        // The tunnel was running: the user may not have the app open.
                        if (src == "run") notifyOff(CRED_NOTIFICATION_ID, ERR_NEED_CODE)
                        fail(msg, reason = "need_code", src = src)
                    }
                    e is NoTun -> fail(msg, reason = "establish", src = src, detail = e.detail)
                    else -> fail(msg, src = src)
                }
            }
        }, "GoTunnel").also { it.start() }
    }

    // The credential expired while offline (a week without the relay) and
    // renewing needs a network: an error the user cannot fix by tapping.
    // The service stays in the foreground, so the retry is not a start from
    // the background, and registers again once a network with internet is
    // up. A network that is up but blocks the issuer stays a plain error.
    // [src]: the failed start's.
    private fun retryWhenOnline(services: Set<String>, invite: String?, src: String) = mainHandler.post {
        // STOP may have landed between the GoTunnel thread's check and this post.
        if (synchronized(lock) { stopping } || !vpnPrefs.getBoolean(KEY_WANTED, false)) return@post
        cancelRetry()
        vpnPrefs.edit().putLong(KEY_FAILED_AT, System.currentTimeMillis()).apply()
        TunnelState.set(VpnState.ERROR, ERR_OFFLINE)
        daily("vpn_failed", "offline", src)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                mainHandler.post {
                    if (retryOnNetwork !== this) return@post
                    cancelRetry()
                    // A network back is the retry, at once. The callback also
                    // fires for a network that already matches while
                    // hasInternet() judges only the default one: that round
                    // would repeat itself, so the second and later ones keep
                    // the backoff (Integrity + a handshake per proof each).
                    val now = SystemClock.elapsedRealtime()
                    val wait = (lastRetryAt + RESUME_BACKOFF_MS - now).coerceAtLeast(0)
                    lastRetryAt = now + wait
                    retryRunnable = Runnable {
                        retryRunnable = null
                        if (!vpnPrefs.getBoolean(KEY_WANTED, false) || TunnelState.lastError != ERR_OFFLINE) return@Runnable
                        AppLog.i("network available: $network, renewing the credential")
                        startForegroundCompat()
                        startTunnel(services, vpnPrefs.getBoolean(KEY_ADBLOCK, false), vpnPrefs.getBoolean(KEY_DIRECT, true), invite, "resume")
                    }.also { mainHandler.postDelayed(it, wait) }
                }
            }
        }
        getSystemService(ConnectivityManager::class.java).registerNetworkCallback(
            NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                .build(),
            cb
        )
        retryOnNetwork = cb
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, createNotification())
    }
    // Main thread only.
    private var retryOnNetwork: ConnectivityManager.NetworkCallback? = null
    private var retryRunnable: Runnable? = null
    private var lastRetryAt = -RESUME_BACKOFF_MS

    private fun cancelRetry() {
        retryOnNetwork?.let { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) }
        retryOnNetwork = null
        retryRunnable?.let { mainHandler.removeCallbacks(it) }
        retryRunnable = null
    }

    // Underlying network changed (wifi <-> LTE). A lost network takes every
    // relay connection with it: cut them so apps reconnect right away instead
    // of hanging on TCP retransmits. A new one only invalidates idle DoH.
    private fun watchNetwork() {
        val cm = getSystemService(ConnectivityManager::class.java)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                AppLog.i("network available: $network")
                synchronized(networks) { networks += network }
                backend.networkChanged()
                mainHandler.post {
                    netAppearedAt = android.os.SystemClock.elapsedRealtime()
                    newNetwork()
                    updateWaiting()
                    checkOutage()
                    checkDay()
                    checkActive()
                }
            }

            override fun onLost(network: Network) {
                val none = synchronized(networks) { networks -= network; networks.isEmpty() }
                AppLog.i("network lost: $network, cutting relay connections")
                backend.networkLost()
                mainHandler.post {
                    if (none) netLostAt = android.os.SystemClock.elapsedRealtime()
                    updateWaiting()
                }
            }
        }
        netLostAt = SystemClock.elapsedRealtime()
        // Default request carries NOT_VPN, so our own tun0 never triggers this.
        cm.registerNetworkCallback(
            NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(),
            cb
        )
        // The callback is the only source of `networks`: allNetworks lists
        // ones it never reports (restricted carrier networks), and those
        // would never be lost, so airplane mode would go unnoticed.
        netCallback = cb

        val def = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
                val dns = network to lp.dnsServers.mapNotNull { it.hostAddress }
                // Fires on every link change (signal, addresses), mostly with the same DNS.
                if (dns == defaultDns) return
                defaultDns = dns
                AppLog.i("default network $network dns: ${dns.second}")
                // The old resolvers' answers may be local to their network.
                backend.dnsChanged()
                updateNetKey()
                mainHandler.post {
                    checkDay()
                    checkActive()
                }
            }

            // A request's callback hears a new default network without a lost
            // for the old one: the old one's verdict must not carry over.
            override fun onAvailable(network: Network) {
                if (defaultValidated?.first != network) defaultValidated = null
                defaultChangedAt = SystemClock.elapsedRealtime()
                // Gone to a Wi-Fi without internet: "network restricted" goes at once.
                newOutageEpisode()
                // No checkOutage here: defaultCaps is still the old network's,
                // a probe would go over it. The caps that follow check.
            }

            // On every change: the validation may also go.
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                // The carrier's code may be empty right after a switch and come with a later call.
                val changed = defaultCaps?.first != network
                defaultCaps = network to caps
                updateNetKey()
                followNetwork()
                // The first caps of a new default network: the probe needs them,
                // and the start's NO_SERVER or onAvailable came before them.
                if (changed) checkOutage()
                val validated = network to caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                if (validated == defaultValidated) return
                defaultValidated = validated
                if (validated.second) mainHandler.post { checkOutage() }
            }

            override fun onLost(network: Network) {
                if (defaultDns?.first == network) defaultDns = null
                if (defaultValidated?.first == network) defaultValidated = null
                if (defaultCaps?.first == network) defaultCaps = null
            }
        }
        // The same capabilities as the system's default request, so the best
        // match is the default network. Only listening from S; below, a
        // request that follows the default one keeps nothing else up.
        val request = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) cm.registerBestMatchingNetworkCallback(request, def, mainHandler)
        else cm.requestNetwork(request, def, mainHandler)
        defaultCallback = def
    }

    // fail() on a tunnel thread may race stopTunnel() on main: whoever takes
    // the callbacks (under lock, as watchNetwork sets them) lets them go, the
    // other finds none. A second unregister throws.
    private fun unwatchNetwork() {
        val (net, def) = synchronized(lock) { (netCallback to defaultCallback).also { netCallback = null; defaultCallback = null } }
        val cm = getSystemService(ConnectivityManager::class.java)
        net?.let(cm::unregisterNetworkCallback)
        def?.let(cm::unregisterNetworkCallback)
        defaultDns = null
        defaultValidated = null
        defaultCaps = null
        synchronized(networks) { networks.clear() }
    }

    // The default network's transports.
    @Volatile private var defaultCaps: Pair<Network, NetworkCapabilities>? = null

    private fun updateNetKey() {
        val (net, caps) = defaultCaps ?: return
        val cell = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        val key = netKey(
            cell = cell,
            wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
            operator = if (cell) carrier() else null,
            wifiId = net.networkHandle.toString().takeIf { defaultDns?.first == net },
        )
        // Not known yet on this network (its resolvers after a restart, the
        // carrier's code): Go keeps what it has for it.
        if (net.networkHandle == sentNet && (key == sentNetKey || key == "" || key == "cell:")) return
        sentNet = net.networkHandle
        sentNetKey = key
        backend.setNetKey(key)
    }

    // The name endpoints are remembered by: a carrier only, by its code.
    // Before the default network's callback (start, registration), the
    // active network: from Android 9 the VPN's own capabilities carry the
    // transport under it.
    private fun netName(): String? {
        val caps = defaultCaps?.second ?: runCatching {
            getSystemService(ConnectivityManager::class.java).let { it.getNetworkCapabilities(it.activeNetwork) }
        }.getOrNull()
        if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) != true) return null
        return carrier()?.filter(Char::isDigit)?.takeIf { it.isNotEmpty() }?.let { "cell:$it" }
    }

    // Main thread. The default network (handle, name) the last decision was for.
    private var followed: Pair<Long, String?>? = null
    // No decision made since the start: followed == null does not tell the start from a code-less tick.
    private var sinceStart = false
    // Its own, not networkRoundAt: that one would mute newNetwork's deferred switch.
    private var followRoundAt = -ROUND_PAUSE_MS

    // A new default network, or its carrier's code come late: to its
    // remembered endpoint, else the list's first. Only on such a change: on
    // every caps tick a network without a record would undo the round's move.
    private fun followNetwork() {
        val (net, caps) = defaultCaps ?: return
        if (testStand) return
        // switchEndpoint would drop it; the callback after CONNECTED and the rebuild's end call again.
        val notNow = synchronized(lock) {
            when {
                current == null -> "no endpoint"
                stopping -> "stopping"
                rebuilding -> "rebuilding"
                TunnelState.state != VpnState.CONNECTED -> "state ${TunnelState.state}"
                else -> null
            }
        }
        if (notNow != null) return followSkipped(net, notNow)
        val name = netName()
        // Deciding before the code comes would cost a switch to the first and one back.
        // A new network forgets the last one: a return to it is a change too. Not
        // a code-less tick on the same one: the code back would undo the round's move.
        if (name == null && caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
            if (followed?.first != net.networkHandle) followed = null
            return followSkipped(net, "no carrier code yet")
        }
        val key = net.networkHandle to name
        if (key == followed) return
        val first = sinceStart.also { sinceStart = false }
        followed = key
        followSkip = null
        val list = endpoints
        // The first decision since the start, on the network current was chosen on
        // (by the start from its record, or by the round since): nothing to undo.
        if (first && name == currentNet) {
            AppLog.i("endpoint: #${list.indexOf(current) + 1} of ${list.size} for ${netLabel(name)} kept, chosen on it (network)")
            return
        }
        val record = name?.let { Endpoints.forNet(this, it, list, testRc) }
        val ep = record ?: list.firstOrNull() ?: return
        if (ep == current) {
            currentNet = name
            AppLog.i("endpoint: #${list.indexOf(ep) + 1} of ${list.size} for ${netLabel(name)} kept, ${if (record != null) "its record" else "the first"} (network)")
            return
        }
        // The old network's failures are no count against this one, but as in
        // newNetwork at most once per base pause: networks flapping between two dead choices.
        if ((paused || roundFails > 0) && SystemClock.uptimeMillis() - followRoundAt >= ROUND_PAUSE_MS) {
            followRoundAt = SystemClock.uptimeMillis()
            resetRound()
            resetRoundBackoff()
        }
        switchEndpoint(ep, WHY_NETWORK)
    }

    // Main thread. The last refusal logged: caps ticks repeat it on the same network.
    private var followSkip: String? = null

    private fun followSkipped(net: Network, why: String) {
        val line = "endpoint: network $net not followed ($why)"
        if (line == followSkip) return
        followSkip = line
        AppLog.i(line)
    }

    private fun netLabel(name: String?) =
        name ?: if (defaultCaps?.second?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) "wifi" else "other"

    // MCC-MNC of the network the data SIM is on: roaming, the one we stand
    // in, whose DPI it is. No permission needed.
    private fun carrier(): String? = runCatching {
        getSystemService(TelephonyManager::class.java)
            .createForSubscriptionId(SubscriptionManager.getDefaultDataSubscriptionId())
            .networkOperator
    }.getOrNull()

    private val channelReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (intent.getBooleanExtra(NotificationManager.EXTRA_BLOCKED_STATE, true)) return
            val id = intent.getStringExtra(NotificationManager.EXTRA_NOTIFICATION_CHANNEL_ID)
            if (id != null && id != CHANNEL_ID) return
            repostNotification()
        }
    }

    // Main thread. Same states as updateWaiting: outside them a notify() leaves an orphan.
    private fun repostNotification() {
        if (TunnelState.state == VpnState.CONNECTING || TunnelState.state == VpnState.CONNECTED || retryOnNetwork != null) {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, createNotification())
        }
    }

    // Screen on and off: the day's first relay session usually comes in
    // between (unlocked, opened Telegram). The screen woke the phone anyway.
    private var screenReceiver: BroadcastReceiver? = null

    private fun watchScreen() {
        val r = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                mainHandler.post {
                    checkDay()
                    checkActive()
                }
            }
        }
        val filter = IntentFilter(Intent.ACTION_SCREEN_ON).apply { addAction(Intent.ACTION_SCREEN_OFF) }
        ContextCompat.registerReceiver(this, r, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        screenReceiver = r
    }

    // Taken as in unwatchNetwork. fail() also comes before CONNECTED, with none.
    private fun unwatchScreen() {
        synchronized(lock) { screenReceiver.also { screenReceiver = null } }?.let { unregisterReceiver(it) }
    }

    // Always in release; in debug as EXTRA_ANALYTICS says. Off, a day must
    // not be marked: the event would never go, and a later run with the
    // extra would find the day taken.
    // Read by Go's DialEvent on its own threads.
    @Volatile private var collecting = !BuildConfig.DEBUG

    private fun eventKey(name: String, reason: String?, src: String? = null) = listOfNotNull("analytics", name, reason, src).joinToString(".")

    // Main thread only. Each event at most once a local day (per reason and
    // src): the reports count devices a day, and starts repeat themselves
    // (resume on every bind, the offline retry, always-on after the quota).
    // By src too: a background retry comes first on most days and would
    // otherwise hide the same failure of a tap. [detail] is not in the key.
    private fun daily(name: String, reason: String? = null, src: String? = null, detail: String? = null) {
        if (!collecting) return
        val key = eventKey(name, reason, src)
        val today = Quota.today()
        if (vpnPrefs.getLong(key, -1) == today) return
        vpnPrefs.edit().putLong(key, today).apply()
        val params = buildMap<String, Any> {
            reason?.let { put("reason", it) }
            src?.let { put("src", it) }
            detail?.takeIf { it.isNotEmpty() }?.let { put("detail", it) }
        }
        backend.event(this, name, params)
    }

    // Main thread only. vpn_active: the relay let a session in today, not
    // merely a tunnel up (white lists, a dead relay). Not by relayDown: that
    // one stays "up" through a night until a breaker's worth of failures.
    private fun checkActive() {
        if (!collecting || TunnelState.state != VpnState.CONNECTED || vpnPrefs.getLong(eventKey("vpn_active", null), -1) == Quota.today()) return
        val ok = backend.lastRelayOk()
        if (ok > 0 && Instant.ofEpochSecond(ok).atZone(ZoneId.systemDefault()).toLocalDate().toEpochDay() == Quota.today()) daily("vpn_active")
    }

    // Main thread only. relay_down: internet works and the VDS does not
    // answer. NO_SERVER alone also comes on a Wi-Fi without internet or
    // behind a captive portal; Android's validation tells those apart. And
    // the verdict counts only past the time a new network takes to judge
    // the relay (updateWaiting keeps the old one meanwhile), so a check
    // before that looks again once it is over.
    // On a cellular default network NO_SERVER may be the carrier's white
    // lists: relay_down there only once the probe found the rest of the
    // internet open. The probe does not wait for the network to settle: it
    // goes to other people's sites, and what Go knows of the relay does not
    // change its verdict. [recheck]: the no-server fetch's tick probes again
    // over a verdict already taken.
    private fun checkOutage(recheck: Boolean = false) {
        mainHandler.removeCallbacks(settledCheck)
        val due = recheck || recheckDue
        recheckDue = false
        if (TunnelState.waiting != Waiting.NO_SERVER) return
        val settling = settlingLeft()
        // A put-off recheck probes once the network has settled, not on any call before.
        val again = recheck || due && settling <= 0
        val (network, caps) = defaultCaps ?: (null to null)
        // The test stand's hosts would be the real internet's: only the extra's.
        val hosts = testWhitelistHosts ?: RemoteConfig.whitelistHosts(this).takeUnless { testStand }
        val key = network?.let { it.networkHandle to outageGen }
        val byProbe = network != null && key != null && caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true &&
            hosts != null && hosts.first.isNotEmpty() && hosts.second.isNotEmpty()
        var probed = false
        if (byProbe && probingFor == null && relayDown && (outageFor != key || again)) {
            startProbe(network, key, hosts)
            probed = true
        }
        if (settling > 0) {
            // A tick put off by a network that appeared beside the default is
            // still a recheck, unless its probe went just now.
            recheckDue = due && !probed
            mainHandler.postDelayed(settledCheck, settling)
            return
        }
        if (byProbe && (outageFor != key || outage != Outage.SERVER_DOWN)) return
        if (defaultValidated?.second == true) daily("vpn_failed", "relay_down", "run")
    }
    private val settledCheck = Runnable { checkOutage() }
    private fun settlingLeft() = maxOf(netAppearedAt, defaultChangedAt) + NEW_NETWORK_SWITCH_MS - SystemClock.elapsedRealtime()
    private var recheckDue = false

    // Main thread only. The white-list probe's verdict, for the default
    // network (its handle) and the outage episode it was taken in. The
    // episode ends with the relay back, a new default network, a start or a
    // stop. TunnelState keeps NO_SERVER: a value of its own there would set
    // off the round, the fetches and the notification on each recompute.
    private var outageGen = 0
    private var probingFor: Pair<Long, Int>? = null
    private var outageFor: Pair<Long, Int>? = null
    private var outage: Outage? = null

    private fun outageKey() = defaultCaps?.first?.networkHandle?.let { it to outageGen }

    /** What the UI and the notification show. */
    private fun shownWaiting() = TunnelState.waiting.let {
        if (it == Waiting.NO_SERVER && outage == Outage.WHITELIST && outageFor == outageKey()) Waiting.WHITELIST else it
    }

    // The verdict changes past TunnelState: its listeners do not hear of it.
    private fun showOutage() {
        pushAll()
        if (TunnelState.state == VpnState.CONNECTED) getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, createNotification())
    }

    private fun newOutageEpisode(show: Boolean = true) {
        val was = shownWaiting()
        outageGen++
        outage = null
        outageFor = null
        if (show && was == Waiting.WHITELIST) showOutage()
    }

    // Connects to other people's sites only, never to our servers.
    private fun startProbe(network: Network, key: Pair<Long, Int>, hosts: Pair<List<String>, List<String>>) {
        probingFor = key
        val early = settlingLeft() > 0
        val (allowed, blocked) = hosts
        Thread({
            val (a, b) = runCatching { backend.whitelistProbe(network, allowed, blocked) }
                .getOrElse { AppLog.e("whitelist probe", it, expected = true); 0 to 0 }
            val v = whitelistVerdict(a, allowed.size, b)
            AppLog.i("whitelist probe: allowed $a/${allowed.size}, blocked $b/${blocked.size} → ${v.name.lowercase()}")
            mainHandler.post { onProbed(key, v, early) }
        }, "WhitelistProbe").start()
    }

    // Main thread only. A verdict for a network or an episode gone is
    // dropped; the check after it probes the current one. Over white lists
    // only "server down" counts: one slow ya.ru on weak LTE must not bring
    // "server unavailable" back for the hours till the next tick.
    // [early]: the probe started before the network settled.
    private fun onProbed(key: Pair<Long, Int>, v: Outage, early: Boolean) {
        probingFor = null
        val keep = outageFor == key && outage == Outage.WHITELIST && v == Outage.UNCLEAR
        if (!keep && key == outageKey() && TunnelState.state == VpnState.CONNECTED && relayDown && TunnelState.waiting == Waiting.NO_SERVER) {
            val was = shownWaiting()
            outage = v
            outageFor = key
            if (shownWaiting() != was) showOutage()
            if (v == Outage.WHITELIST) whitelistDetected()
            // An early probe may meet a cellular network not ready yet: once
            // more when it has settled, at once if it already has. WHITELIST
            // and SERVER_DOWN stand: each needs every allowed host to answer.
            if (v == Outage.UNCLEAR && early) recheckDue = true
        }
        checkOutage()
    }

    // Main thread only. Days in white lists, by carrier: once a day each. No
    // code yet (right after a switch): no event, and the day is not spent.
    private fun whitelistDetected() {
        val op = carrier()?.filter(Char::isDigit).orEmpty()
        if (!collecting || op.isEmpty()) return
        val key = eventKey("whitelist_detected", op)
        if (vpnPrefs.getLong(key, -1) == Quota.today()) return
        vpnPrefs.edit().putLong(key, Quota.today()).apply()
        backend.event(this, "whitelist_detected", mapOf("op" to op))
    }

    // [src]: see srcOf; "run" for a failure of a running tunnel.
    private fun fail(msg: String, reason: String = reasonOf(msg), src: String, detail: String? = null) {
        vpnPrefs.edit().putLong(KEY_FAILED_AT, System.currentTimeMillis()).apply()
        // As stopTunnel: the next start in this process takes the count from prefs.
        if (countDay >= 0) Quota.save(this, backend.usage(), countDay)
        // Another VPN holds the permission, and only the app's screen can
        // take it back: a background start would fail on every boot and bind,
        // as after onRevoke, so it stops trying.
        if (detail == PERM && src != "ui") {
            vpnPrefs.edit().putBoolean(KEY_WANTED, false).putBoolean(KEY_RESUME_AFTER_UPDATE, false).apply()
            notifyOff(PERM_NOTIFICATION_ID, ERR_VPN_TAKEN)
        }
        unwatchNetwork()
        unwatchScreen()
        mainHandler.removeCallbacks(periodicRebuild)
        mainHandler.removeCallbacks(deferredRebuild)
        lastRebuildAt = 0L
        stopFetching()
        mainHandler.removeCallbacks(switchOnNewNetwork)
        mainHandler.removeCallbacks(settledCheck)
        // Off the main thread too: the round's flags are the main thread's.
        mainHandler.post {
            resetRound()
            newOutageEpisode()
        }
        current = null
        relayDown = false
        TunnelState.set(VpnState.ERROR, msg)
        mainHandler.post { daily("vpn_failed", reason, src, detail) }
        stopForeground(STOP_FOREGROUND_REMOVE)
        cancelLateNotification()
        stopSelf()
    }

    // updateWaiting may have been past its CONNECTED check on the main
    // thread when the service went down; a late notify() would leave an
    // orphan. Queued after it, this removes that one.
    private fun cancelLateNotification() {
        mainHandler.post { getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID) }
    }

    private fun reprobe(enabled: List<Service>) {
        synchronized(lock) {
            if (probeThread?.isAlive == true || TunnelState.state != VpnState.CONNECTED) return
            probeThread = Thread({ probeServices(enabled) }, "Probe").also { it.start() }
        }
    }

    // Runs on its own thread after CONNECTED. App's own traffic goes through
    // the TUN like everyone else's, so this measures the real path. stopTunnel
    // detaches the thread (probeThread = null); results after that are dropped.
    private fun probeServices(enabled: List<Service>) {
        val me = Thread.currentThread()
        val pool = Executors.newFixedThreadPool(enabled.size.coerceAtMost(6))
        try {
            val latch = java.util.concurrent.CountDownLatch(enabled.size)
            for (svc in enabled) {
                pool.submit {
                    try {
                        fun once(): String {
                            val t0 = System.nanoTime()
                            backend.probe(svc.probeUrl)
                            return "${(System.nanoTime() - t0) / 1_000_000} мс"
                        }
                        val result = try {
                            once()
                        } catch (_: Exception) {
                            try {
                                Thread.sleep(PROBE_RETRY_MS)
                                once()
                            } catch (e: InterruptedException) {
                                return@submit // stopTunnel: nobody waits for it
                            } catch (e: Exception) {
                                "ошибка: ${e.javaClass.simpleName}"
                            }
                        }
                        if (probeThread === me) TunnelState.log("${svc.title}: $result")
                    } finally {
                        latch.countDown()
                    }
                }
            }
            try { latch.await(15, TimeUnit.SECONDS) } catch (_: InterruptedException) {}
        } finally {
            pool.shutdownNow()
        }
    }

    /**
     * Rebuild the TUN with the routes the cache has learned. Runs on the main
     * thread's request, does the work on its own thread; the state stays
     * CONNECTED, sessions through the relay are cut and apps reconnect.
     */
    private fun rebuildTunnel(why: String) {
        val (enabled, cred) = synchronized(lock) {
            if (stopping || rebuilding || TunnelState.state != VpnState.CONNECTED) return
            val wait = REBUILD_MIN_GAP_MS - (System.currentTimeMillis() - lastRebuildAt)
            if (wait > 0) {
                // Not lost: retried once the gap has passed.
                AppLog.i("rebuild ($why): too soon, retry in ${wait / 1000} s")
                mainHandler.removeCallbacks(deferredRebuild)
                mainHandler.postDelayed(deferredRebuild, wait)
                return
            }
            val known = enabled().flatMap { it.allRoutes }
            if (RouteCache.routesFor(this, enabled(), known).none { it !in routesInTun }) {
                AppLog.i("rebuild ($why): nothing new in cache, skip")
                return
            }
            rebuilding = true
            // Its startGo takes netName() for the old current: a network changed meanwhile must not look chosen on.
            sinceStart = false
            lastRebuildAt = System.currentTimeMillis()
            running ?: return
        }
        AppLog.i("rebuild ($why): restarting TUN with cached routes")
        val t = Thread({
            var fd: ParcelFileDescriptor? = null
            try {
                // New TUN first: Android swaps the interface in place, so there
                // is no moment without a VPN. Only then the old stack goes.
                fd = establishTun(enabled)
                backend.stop()
                startGo(fd, cred, enabled)
                fd = null
                TunnelState.log("Маршруты обновлены")
            } catch (e: Throwable) {
                AppLog.e("rebuild failed", e, expected = if (e is NoTun) e.cause == null else expected(e))
                fd?.close()
                when {
                    synchronized(lock) { stopping } -> {}
                    // Go is stopped, the state still CONNECTED: the running tunnel's path.
                    e.message?.contains("credential rejected") == true -> goHost?.let { h -> mainHandler.post { onCredRejected(h) } }
                    else -> fail(e.message ?: e.javaClass.simpleName, reason = "rebuild", src = "run", detail = (e as? NoTun)?.detail)
                }
            } finally {
                synchronized(lock) { rebuilding = false }
                // A list or a network that landed meanwhile could not switch.
                mainHandler.post { onNewList(changed = missedChange.also { missedChange = false }) }
                mainHandler.post { followNetwork() }
            }
        }, "GoRebuild")
        tunnelThread = t
        t.start()
    }

    private fun enabled(): List<Service> = running?.first ?: emptyList()

    /** [error]: the state to end in instead of DISCONNECTED. [then]: on main once DISCONNECTED. */
    private fun stopTunnel(stopSelfWhenDone: Boolean = false, error: String? = null, then: (() -> Unit)? = null) {
        synchronized(lock) {
            if (stopping) {
                AppLog.i("stopTunnel: already stopping, skip")
                return
            }
            // Nothing runs: the DISCONNECTING dance would hold `stopping` for
            // the fallback's 3 s and swallow a START right behind this STOP.
            if (TunnelState.state == VpnState.DISCONNECTED) {
                AppLog.i("stopTunnel: nothing to stop")
                if (stopSelfWhenDone) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
                return
            }
            stopping = true
            lock.notifyAll()
            TunnelState.clearLog()
            TunnelState.set(VpnState.DISCONNECTING)
            unwatchNetwork()
            unwatchScreen()
            mainHandler.removeCallbacks(periodicRebuild)
            mainHandler.removeCallbacks(deferredRebuild)
            // The gap spares a running tunnel's relay sessions; the next one
            // starts with no sessions to cut, so its first rebuild is at once.
            lastRebuildAt = 0L
            stopFetching()
            mainHandler.removeCallbacks(switchOnNewNetwork)
            mainHandler.removeCallbacks(settledCheck)
            resetRound()
            current = null
            probeThread?.interrupt()
            probeThread = null
        }
        // onRevoke comes on a binder thread.
        mainHandler.post { newOutageEpisode() }
        AppLog.i("stopTunnel")
        val starting = tunnelThread
        Thread({
            // Tunnel.start's relay probe dials with a 10 s timeout; Go must
            // not be stopped underneath it or the stack outlives us.
            starting?.join(15_000)
            tunnelThread = null
            try {
                backend.stop()
            } catch (e: Throwable) {
                AppLog.e("Tunnel.stop crashed", e)
            }
            AppLog.i("stopTunnel done")
            relayDown = false
            if (countDay >= 0) Quota.save(this, backend.usage(), countDay)
            if (stopSelfWhenDone) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                cancelLateNotification()
                if (error != null) {
                    synchronized(lock) {
                        stopping = false
                        TunnelState.set(VpnState.ERROR, error)
                    }
                } else {
                    mainHandler.postDelayed(disconnectFallback, 3000)
                }
                stopSelf()
            } else {
                synchronized(lock) {
                    stopping = false
                    TunnelState.set(VpnState.DISCONNECTED)
                }
                then?.let { mainHandler.post(it) }
            }
        }, "TunnelStop").start()
    }

    override fun onDestroy() {
        unregisterReceiver(channelReceiver)
        mainHandler.removeCallbacks(disconnectFallback)
        stopFetching()
        cancelRetry()
        synchronized(lock) {
            stopping = false
            if (TunnelState.state != VpnState.DISCONNECTED) {
                TunnelState.set(VpnState.DISCONNECTED)
            }
        }
        TunnelState.unsubscribe(stateListener)
        TunnelState.unsubscribeLog(logListener)
        super.onDestroy()
    }

    override fun onRevoke() {
        // Another VPN took over or the user pulled permission: don't fight it.
        vpnPrefs.edit().putBoolean(KEY_WANTED, false).putBoolean(KEY_RESUME_AFTER_UPDATE, false).apply()
        stopTunnel(stopSelfWhenDone = true)
    }

    private fun createNotification(): Notification {
        createChannel(this)
        val stopIntent = android.app.PendingIntent.getService(
            this, 0,
            Intent(this, TunnelVpnService::class.java).setAction(ACTION_STOP),
            android.app.PendingIntent.FLAG_IMMUTABLE,
        )
        val b = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Split VPN")
            .setContentText(
                when {
                    retryOnNetwork != null -> "Нет сети · подключится автоматически"
                    TunnelState.waiting == Waiting.NO_NETWORK -> "Нет сети · подключится автоматически"
                    shownWaiting() == Waiting.WHITELIST -> "Мобильный интернет ограничен · подключится автоматически"
                    TunnelState.waiting == Waiting.NO_SERVER -> "Сервер недоступен · подключится автоматически"
                    else -> "VPN включён"
                }
            )
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .addAction(Notification.Action.Builder(null, "Выключить", stopIntent).build())
        if (RemoteConfig.versions(this).available) {
            // The download and the installer's dialog need an activity: the UI process does it.
            val update = android.app.PendingIntent.getActivity(
                this, 0,
                Intent(this, MainActivity::class.java)
                    .putExtra(MainActivity.EXTRA_UPDATE, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
            )
            b.setSubText("Доступно обновление")
                .addAction(Notification.Action.Builder(null, "Обновить", update).build())
        }
        return b.build()
    }
}
