package org.duckdns.splitvpn

import android.content.Context
import android.content.Intent
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowNetworkCapabilities

/** Credential lifecycle in the service: register, store, renew, fall back. */
@RunWith(RobolectricTestRunner::class)
class CredentialTest {

    private lateinit var controller: ServiceController<TunnelVpnService>
    private val app get() = RuntimeEnvironment.getApplication()
    private val svc get() = controller.get()
    private val be = FakeBackend()
    private val now get() = System.currentTimeMillis() / 1000

    @Before
    fun setUp() {
        TunnelState.set(VpnState.DISCONNECTED)
        ShadowLooper.idleMainLooper()
        app.getSharedPreferences(TunnelVpnService.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        controller = Robolectric.buildService(TunnelVpnService::class.java).create()
        svc.backend = be
    }

    @After
    fun tearDown() {
        be.release()
        controller.destroy()
        ShadowLooper.idleMainLooper()
    }

    private fun start(invite: String? = null, analytics: Boolean = false) {
        val i = Intent(TunnelVpnService.ACTION_START).putStringArrayListExtra(TunnelVpnService.EXTRA_SERVICES, arrayListOf("telegram"))
            .putExtra(TunnelVpnService.EXTRA_ANALYTICS, analytics)
        if (invite != null) i.putExtra(TunnelVpnService.EXTRA_INVITE, invite)
        svc.onStartCommand(i, 0, 1)
    }

    private fun awaitState(want: VpnState) {
        val deadline = System.currentTimeMillis() + 10_000
        while (TunnelState.state != want && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }
        assertEquals(TunnelState.lastError ?: "", want, TunnelState.state)
    }

    private fun stored() = Credentials.load(app)

    private fun online(yes: Boolean) {
        val cm = app.getSystemService(android.net.ConnectivityManager::class.java)
        val caps = ShadowNetworkCapabilities.newInstance()
        if (yes) {
            shadowOf(caps).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
            shadowOf(caps).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
    }

    @Test
    fun inviteRegistersStoresAndStarts() {
        val cred = fakeCred(now + 7 * 86400, kind = 2)
        be.registerResult = cred
        start(invite = " abc-123 ")
        awaitState(VpnState.CONNECTED)
        assertEquals(1, be.registered.size)
        assertEquals(tunnel.Tunnel.KindInvite.toInt(), be.registered[0].first)
        assertEquals("abc-123", String(be.registered[0].second))
        assertArrayEquals(cred, be.startedWith)
        assertArrayEquals(cred, stored())
    }

    @Test
    fun relayRejectsStoredCredential_reRegistersAndStarts() {
        val stale = fakeCred(now + 5 * 86400)
        val fresh = fakeCred(now + 7 * 86400)
        Credentials.save(app, stale)
        be.rejectCreds += stale.toList()
        be.token = "tok".toByteArray()
        be.registerResult = fresh
        start()
        awaitState(VpnState.CONNECTED)
        assertEquals(1, be.registered.size)
        assertArrayEquals(fresh, be.startedWith)
        assertArrayEquals(fresh, stored())
    }

    @Test
    fun freshCredentialSkipsRegistration() {
        val cred = fakeCred(now + 5 * 86400)
        Credentials.save(app, cred)
        start()
        awaitState(VpnState.CONNECTED)
        assertTrue(be.registered.isEmpty())
        assertArrayEquals(cred, be.startedWith)
    }

    @Test
    fun expiringCredentialRenewsViaIntegrity() {
        val old = fakeCred(now + 3600)
        val fresh = fakeCred(now + 7 * 86400)
        Credentials.save(app, old)
        be.token = "tok".toByteArray()
        be.registerResult = fresh
        start()
        awaitState(VpnState.CONNECTED)
        assertEquals(tunnel.Tunnel.KindIntegrity.toInt(), be.registered.single().first)
        val proof = be.registered.single().second
        assertEquals(32 + 3, proof.size)
        assertEquals("tok", String(proof.copyOfRange(32, 35)))
        assertArrayEquals(fresh, be.startedWith)
        assertArrayEquals(fresh, stored())
    }

    @Test
    fun renewalFailureKeepsUsableCredential() {
        val old = fakeCred(now + 3600)
        Credentials.save(app, old)
        be.token = "tok".toByteArray()
        be.registerError = Exception("registration rejected")
        start()
        awaitState(VpnState.CONNECTED)
        assertArrayEquals(old, be.startedWith)
    }

    @Test
    fun expiredCredentialWithoutProofNeedsCode() {
        online(true)
        Credentials.save(app, fakeCred(now - 10))
        start()
        awaitState(VpnState.ERROR)
        assertEquals(TunnelVpnService.ERR_NEED_CODE, TunnelState.lastError)
        assertTrue(be.events.isEmpty())
        assertNull("expired credential must be dropped", stored())
    }

    @Test
    fun integrityPreferredOverInviteAndInviteIsFallback() {
        val cred = fakeCred(now + 7 * 86400)
        be.token = "tok".toByteArray()
        be.registerResult = cred
        start(invite = "code")
        awaitState(VpnState.CONNECTED)
        assertEquals(listOf(tunnel.Tunnel.KindIntegrity.toInt()), be.registered.map { it.first })

        controller.destroy(); ShadowLooper.idleMainLooper()
        TunnelState.set(VpnState.DISCONNECTED)
        app.getSharedPreferences(TunnelVpnService.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        controller = Robolectric.buildService(TunnelVpnService::class.java).create()
        val be2 = FakeBackend().apply { token = "tok".toByteArray(); registerResult = null }
        svc.backend = be2
        // Integrity rejected → invite used.
        var calls = 0
        val rejecting = object : Backend by be2 {
            override fun register(addr: String, sni: String, path: String, kind: Int, proof: ByteArray): ByteArray {
                calls++
                if (kind == tunnel.Tunnel.KindIntegrity.toInt()) throw Exception("registration rejected")
                return cred
            }
        }
        svc.backend = rejecting
        start(invite = "code")
        awaitState(VpnState.CONNECTED)
        assertEquals(2, calls)
    }

    // Offline even Integrity fails: the fix is the network, not a code.
    @Test
    fun expiredCredentialOfflineSaysNoServer() {
        online(false)
        Credentials.save(app, fakeCred(now - 10))
        start()
        awaitState(VpnState.ERROR)
        assertEquals(TunnelVpnService.ERR_OFFLINE, TunnelState.lastError)
    }

    // ...and the network coming back is the retry, without a tap.
    @Test
    fun expiredCredentialOfflineRenewsWhenOnline() {
        online(false)
        Credentials.save(app, fakeCred(now - 10))
        start()
        awaitState(VpnState.ERROR)
        ShadowLooper.idleMainLooper()
        assertTrue("wanted must survive the wait",
            app.getSharedPreferences(TunnelVpnService.PREFS, Context.MODE_PRIVATE).getBoolean(TunnelVpnService.KEY_WANTED, false))

        online(true)
        be.token = "tok".toByteArray()
        val cred = fakeCred(now + 7 * 86400)
        be.registerResult = cred
        val cm = app.getSystemService(android.net.ConnectivityManager::class.java)
        shadowOf(cm).networkCallbacks.toList().forEach { it.onAvailable(org.robolectric.shadows.ShadowNetwork.newInstance(7)) }
        awaitState(VpnState.CONNECTED)
        assertArrayEquals(cred, be.startedWith)
        assertEquals("retry callback leaked; only the tunnel's own two stay", 2, shadowOf(cm).networkCallbacks.size)
        val note = shadowOf(app.getSystemService(android.app.NotificationManager::class.java)).getNotification(1)
        assertEquals("VPN включён", note?.extras?.getString(android.app.Notification.EXTRA_TEXT))
    }

    @Test
    fun registrationUnreachableSaysNoServer() {
        online(true)
        be.token = "tok".toByteArray()
        be.registerError = Exception("relay reply: EOF")
        start()
        awaitState(VpnState.ERROR)
        assertEquals(TunnelVpnService.ERR_NO_SERVER, TunnelState.lastError)
    }

    // A 404 is also what a relay that is not an issuer says: ask the next one.
    @Test
    fun registrationRejectedByOneEndpointTriesTheNext() {
        online(true)
        be.token = "tok".toByteArray()
        be.endpoints = listOf(
            TunnelVpnService.Endpoint("a.example.org", "203.0.113.10", 443, "/a"),
            TunnelVpnService.Endpoint("b.example.org", "203.0.113.11", 443, "/b"),
        )
        val cred = fakeCred(now + 7 * 86400)
        val asked = mutableListOf<String>()
        svc.backend = object : Backend by be {
            override fun register(addr: String, sni: String, path: String, kind: Int, proof: ByteArray): ByteArray {
                asked += sni
                if (sni == "a.example.org") throw Exception("registration rejected")
                return cred
            }
        }
        start()
        awaitState(VpnState.CONNECTED)
        assertEquals(listOf("a.example.org", "b.example.org"), asked)
        assertArrayEquals(cred, stored())
    }

    @Test
    fun registrationRejectedStillNeedsCode() {
        online(true)
        be.token = "tok".toByteArray()
        be.registerError = Exception("registration rejected")
        start()
        awaitState(VpnState.ERROR)
        assertEquals(TunnelVpnService.ERR_NEED_CODE, TunnelState.lastError)
    }

    /** Whether a fresh process resumes the tunnel by itself, [failedAgoMs] after the failure. */
    private fun resumes(failedAgoMs: Long): Boolean {
        controller.destroy()
        app.getSharedPreferences(TunnelVpnService.PREFS, Context.MODE_PRIVATE).edit()
            .putLong(TunnelVpnService.KEY_FAILED_AT, System.currentTimeMillis() - failedAgoMs).commit()
        TunnelState.set(VpnState.DISCONNECTED)
        ShadowLooper.idleMainLooper()
        while (shadowOf(app).nextStartedService != null) Unit
        controller = Robolectric.buildService(TunnelVpnService::class.java).create()
        svc.backend = be
        return shadowOf(app).nextStartedService?.action == TunnelVpnService.ACTION_START
    }

    // A refusal keeps the tunnel wanted (it may be the issuer's outage or a
    // late GMS after boot), but a fresh process retries it hourly, not every minute.
    @Test
    fun registrationRejectedResumesHourlyAndTheCodeStillStarts() {
        online(true)
        be.token = "tok".toByteArray()
        be.registerError = Exception("registration rejected")
        start()
        awaitState(VpnState.ERROR)
        assertEquals(TunnelVpnService.ERR_NEED_CODE, TunnelState.lastError)
        val prefs = app.getSharedPreferences(TunnelVpnService.PREFS, Context.MODE_PRIVATE)
        assertTrue(prefs.getBoolean(TunnelVpnService.KEY_WANTED, false))
        assertFalse(resumes(2 * 60_000L))
        assertTrue(resumes(61 * 60_000L))

        val cred = fakeCred(now + 7 * 86400, kind = 2)
        be.registerError = null
        be.registerResult = cred
        start(invite = "abc-123")
        awaitState(VpnState.CONNECTED)
        assertArrayEquals(cred, stored())
        assertTrue(prefs.getBoolean(TunnelVpnService.KEY_WANTED, false))
        assertFalse(prefs.contains(TunnelVpnService.KEY_NEED_CODE))
    }

    @Test
    fun otherFailureResumesAfterAMinute() {
        online(true)
        be.token = "tok".toByteArray()
        be.registerError = Exception("relay reply: EOF")
        start()
        awaitState(VpnState.ERROR)
        assertEquals(TunnelVpnService.ERR_NO_SERVER, TunnelState.lastError)
        assertFalse(resumes(30_000L))
        assertTrue(resumes(2 * 60_000L))
    }

    private fun awaitUntil(what: String, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!cond() && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }
        assertTrue(what, cond())
    }

    /** Go's CredRejected, from a thread of its own as Go calls it; the latest Start's by default. */
    private fun relayRejects(cred: ByteArray, host: tunnel.Host = be.startedHost!!) {
        Thread { host.credRejected(cred) }.apply { start(); join() }
    }

    private fun startsAndStops() = be.events.filter { it == "start" || it == "stop" }

    private fun offNotice() = shadowOf(app.getSystemService(android.app.NotificationManager::class.java)).getNotification(TunnelVpnService.CRED_NOTIFICATION_ID)

    // Expired or revoked while running: the restart's probe gets the 404 too
    // and the tunnel registers again by itself.
    @Test
    fun rejectedWhileRunning_reRegistersAndReconnects() {
        val old = fakeCred(now + 5 * 86400)
        val fresh = fakeCred(now + 7 * 86400)
        Credentials.save(app, old)
        be.token = "tok".toByteArray()
        be.registerResult = fresh
        start()
        awaitState(VpnState.CONNECTED)
        assertTrue(be.registered.isEmpty())

        be.rejectCreds += old.toList()
        relayRejects(old)
        awaitUntil("restarted with the fresh credential") { be.startedWith.contentEquals(fresh) && TunnelState.state == VpnState.CONNECTED }
        assertEquals(tunnel.Tunnel.KindIntegrity.toInt(), be.registered.single().first)
        assertArrayEquals(fresh, stored())
        assertEquals(listOf("start", "stop", "start"), startsAndStops())
    }

    // An older relay says 404 for its session limit too: after the restart the
    // probe passes, and the credential is still good.
    @Test
    fun rejectedWhileRunning_probePassesKeepsCredential() {
        val cred = fakeCred(now + 5 * 86400)
        Credentials.save(app, cred)
        be.token = "tok".toByteArray()
        be.registerResult = fakeCred(now + 7 * 86400)
        start()
        awaitState(VpnState.CONNECTED)

        relayRejects(cred)
        awaitUntil("restarted") { startsAndStops().size == 3 && TunnelState.state == VpnState.CONNECTED }
        assertEquals(listOf("start", "stop", "start"), startsAndStops())
        assertTrue(be.registered.isEmpty())
        assertArrayEquals(cred, be.startedWith)
        assertArrayEquals(cred, stored())
    }

    @Test
    fun rejectedWhileRunning_registrationRefusedNeedsCode() {
        online(true)
        val old = fakeCred(now + 5 * 86400)
        Credentials.save(app, old)
        be.token = "tok".toByteArray()
        be.registerError = Exception("registration rejected")
        start(analytics = true)
        awaitState(VpnState.CONNECTED)

        be.rejectCreds += old.toList()
        relayRejects(old)
        awaitState(VpnState.ERROR)
        assertEquals(TunnelVpnService.ERR_NEED_CODE, TunnelState.lastError)
        assertNull("the rejected credential must be dropped", stored())
        assertTrue(app.getSharedPreferences(TunnelVpnService.PREFS, Context.MODE_PRIVATE).getBoolean(TunnelVpnService.KEY_NEED_CODE, false))
        ShadowLooper.idleMainLooper()
        assertTrue(be.analytics.contains("vpn_failed" to mapOf<String, Any>("reason" to "need_code", "src" to "run")))
        assertNotNull("no notice of the VPN going off", offNotice())
    }

    // A relay that lets the probe in and refuses every session: one restart,
    // then the tunnel gives up instead of restarting forever. The credential
    // passed the probe: no code is asked for.
    @Test
    fun rejectedAgainSoonAfterARestartGivesUp() {
        online(true)
        val cred = fakeCred(now + 5 * 86400)
        Credentials.save(app, cred)
        start(analytics = true)
        awaitState(VpnState.CONNECTED)
        relayRejects(cred)
        awaitUntil("restarted") { startsAndStops().size == 3 && TunnelState.state == VpnState.CONNECTED }

        relayRejects(cred)
        awaitState(VpnState.ERROR)
        assertEquals(TunnelVpnService.ERR_CRED_LOOP, TunnelState.lastError)
        assertEquals(listOf("start", "stop", "start", "stop"), startsAndStops())
        ShadowLooper.idleMainLooper()
        assertTrue(be.analytics.contains("vpn_failed" to mapOf<String, Any>("reason" to "cred_loop", "src" to "run")))
        assertFalse(app.getSharedPreferences(TunnelVpnService.PREFS, Context.MODE_PRIVATE).contains(TunnelVpnService.KEY_NEED_CODE))
        assertArrayEquals(cred, stored())
        assertEquals(TunnelVpnService.ERR_CRED_LOOP, offNotice()?.extras?.getString(android.app.Notification.EXTRA_TEXT))
        assertTrue(shadowOf(svc).isStoppedBySelf)
    }

    // STOP lands while the restart's own stop runs: it is skipped there, so
    // the restart must not leave the service in the foreground.
    @Test
    fun stopDuringTheRestartStopsTheService() {
        val cred = fakeCred(now + 5 * 86400)
        Credentials.save(app, cred)
        start()
        awaitState(VpnState.CONNECTED)

        be.blockStop = true
        relayRejects(cred)
        awaitState(VpnState.DISCONNECTING)
        svc.onStartCommand(Intent(TunnelVpnService.ACTION_STOP), 0, 2)
        be.stopGate.countDown()
        awaitState(VpnState.DISCONNECTED)
        awaitServiceThreads()
        ShadowLooper.idleMainLooper()
        assertEquals(listOf("start", "stop"), startsAndStops())
        assertTrue(shadowOf(svc).isForegroundStopped)
        assertTrue(shadowOf(svc).isStoppedBySelf)
    }

    // Go armed the report before the start reached CONNECTED: kept until then.
    @Test
    fun rejectedWhileConnectingIsHandledOnceConnected() {
        val cred = fakeCred(now + 5 * 86400)
        Credentials.save(app, cred)
        be.blockStart = true
        start()
        awaitUntil("Go started") { be.startedHost != null }
        relayRejects(cred)
        ShadowLooper.idleMainLooper()
        assertEquals(VpnState.CONNECTING, TunnelState.state)
        be.startGate.countDown()
        awaitUntil("restarted") { startsAndStops().size == 3 && TunnelState.state == VpnState.CONNECTED }
        assertEquals(listOf("start", "stop", "start"), startsAndStops())
    }

    // The first Start's report, late: it lands while the restart connects
    // and must not count for the new tunnel (it would set off the cap).
    @Test
    fun staleReportDuringTheRestartIsIgnored() {
        val cred = fakeCred(now + 5 * 86400)
        Credentials.save(app, cred)
        start()
        awaitState(VpnState.CONNECTED)
        val first = be.startedHost!!

        be.blockStart = true
        relayRejects(cred)
        awaitUntil("the restart's Start runs") { be.startedHost !== first && TunnelState.state == VpnState.CONNECTING }
        relayRejects(cred, host = first)
        ShadowLooper.idleMainLooper()
        be.startGate.countDown()
        awaitState(VpnState.CONNECTED)
        Thread.sleep(200)
        ShadowLooper.idleMainLooper()
        assertEquals(VpnState.CONNECTED, TunnelState.state)
        assertEquals(listOf("start", "stop", "start"), startsAndStops())
    }
}
