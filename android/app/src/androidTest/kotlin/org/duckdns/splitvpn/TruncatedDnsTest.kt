package org.duckdns.splitvpn

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.UnknownHostException

/**
 * The stand's resolver (testenv/dns.py) tells big.test's 100 addresses only
 * over TCP. DoH does not know the name, so they prove the TCP retry.
 */
@RunWith(AndroidJUnit4::class)
class TruncatedDnsTest {
    private val vpn = VpnHarness()

    @Before
    fun setUp() {
        vpn.requireStand()
        vpn.consent()
        vpn.bind()
        if (vpn.state != VpnState.DISCONNECTED) { vpn.stop(); vpn.awaitStopped() }
    }

    @After
    fun tearDown() {
        vpn.stop()
        vpn.awaitState(VpnState.DISCONNECTED)
        vpn.unbind()
    }

    @Test
    fun answerTooBigForUdpComesOverTcp() {
        vpn.start("telegram", dns = "10.0.2.2")
        vpn.awaitState(VpnState.CONNECTED)
        // A new name every run: neither Android's cache nor Go's may answer.
        val name = "t${System.currentTimeMillis()}.big.test"
        val got = try {
            InetAddress.getAllByName(name).map { it.hostAddress }
        } catch (e: UnknownHostException) {
            throw AssertionError("$name not resolved\n${vpn.fileLog()}", e)
        }
        assertEquals((1..100).map { "203.0.113.$it" }.toSet(), got.toSet())
    }
}
