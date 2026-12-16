package org.duckdns.splitvpn

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The relay revokes the credential under a live tunnel, against the local
 * stand: the tunnel registers again by itself, or says a code is needed.
 */
@RunWith(AndroidJUnit4::class)
class CredRevokedTest {
    private val vpn = VpnHarness()
    private val url = "https://web.telegram.org/"

    @Before
    fun setUp() {
        vpn.requireStand()
        vpn.relay(up = true)
        vpn.consent()
        vpn.bind()
        if (vpn.state != VpnState.DISCONNECTED) { vpn.stop(); vpn.awaitStopped() }
    }

    @After
    fun tearDown() {
        vpn.relay(up = true)
        vpn.stop()
        vpn.awaitState(VpnState.DISCONNECTED)
        vpn.unbind()
    }

    /** CONNECTED with a credential of the stand, which the relay then revokes; that credential. */
    private fun connectedThenRevoked(): ByteArray {
        vpn.awaitState(VpnState.CONNECTED)
        vpn.headEventually(url)
        val cred = vpn.standCred()
        assertNotNull("no stand credential stored", cred)
        vpn.revoke(cred!!)
        return cred
    }

    // The start's own code was not needed (the credential was still good):
    // the renewal uses it, as a fresh start would.
    @Test
    fun revokedRegistersAgainAndReconnects() {
        vpn.start("telegram", forgetCred = true)
        vpn.awaitState(VpnState.CONNECTED)
        vpn.stop()
        vpn.awaitStopped()
        vpn.start("telegram")
        val old = connectedThenRevoked()

        vpn.trafficUntil(url, { vpn.standCred()?.contentEquals(old) == false }, 90_000)
        assertFalse("no new credential\n${vpn.fileLog()}", vpn.standCred()?.contentEquals(old) != false)
        vpn.awaitState(VpnState.CONNECTED)
        vpn.awaitLog("Доступ получен")
        vpn.headEventually(url)
    }

    // The start's code is spent and Integrity does not pass on the stand:
    // nothing to register with, the user is asked for a code.
    @Test
    fun revokedWithoutProofNeedsCode() {
        vpn.start("telegram", forgetCred = true)
        connectedThenRevoked()

        vpn.trafficUntil(url, { vpn.state == VpnState.ERROR }, 90_000)
        vpn.awaitState(VpnState.ERROR, 5_000)
        assertEquals(TunnelVpnService.ERR_NEED_CODE, vpn.error)
    }
}
