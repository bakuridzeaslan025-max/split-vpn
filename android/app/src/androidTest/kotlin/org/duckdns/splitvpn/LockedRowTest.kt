package org.duckdns.splitvpn

import android.content.Context
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.widget.LinearLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The service list while the tunnel is up: a permanent hint says it is
 * locked, and taps neither change it nor pop up toasts.
 */
@RunWith(AndroidJUnit4::class)
class LockedRowTest {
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
        vpn.instr.uiAutomation.setOnAccessibilityEventListener(null)
        vpn.stop()
        vpn.awaitState(VpnState.DISCONNECTED)
        vpn.unbind()
    }

    @Test
    fun tapsOnLockedRowsChangeNothing() {
        vpn.start("telegram")
        vpn.awaitState(VpnState.CONNECTED)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            assertNotNull("no locked hint", vpn.device.wait(Until.findObject(By.text(LOCKED_HINT)), 10_000))
            val toasts = CopyOnWriteArrayList<String>()
            vpn.instr.uiAutomation.setOnAccessibilityEventListener { e ->
                if (e.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED && e.packageName == vpn.ctx.packageName) {
                    toasts.add(e.text.toString())
                }
            }
            val before = choices()
            scenario.onActivity { a ->
                assertEquals("lock icon", View.VISIBLE, a.findViewById<View>(R.id.hintLock).visibility)
                val list = a.findViewById<LinearLayout>(R.id.serviceList)
                assertEquals("rows", Services.ALL.size, list.childCount)
                for (i in 0 until list.childCount) list.getChildAt(i).performClick()
            }
            Thread.sleep(2_000)
            assertEquals("choices after taps", before, choices())
            assertEquals("toasts", emptyList<String>(), toasts.toList())

            // The same tap works once the VPN is off.
            vpn.stop()
            vpn.awaitStopped()
            assertNotNull("list still locked", vpn.device.wait(Until.findObject(By.text(OPEN_HINT)), 10_000))
            scenario.onActivity { tapTelegram(it) }
            val toggled = choices()
            scenario.onActivity { tapTelegram(it) }
            assertNotEquals("tap on an unlocked row", before, toggled)
        }
    }

    private fun tapTelegram(a: MainActivity) {
        a.findViewById<LinearLayout>(R.id.serviceList)
            .getChildAt(Services.ALL.indexOfFirst { it.id == "telegram" }).performClick()
    }

    private fun choices(): Map<String, Any?> {
        val all = vpn.ctx.getSharedPreferences(Services.PREFS, Context.MODE_PRIVATE).all
        return Services.ALL.associate { it.id to all[Services.prefKey(it.id)] }
    }

    private companion object {
        const val LOCKED_HINT = "Чтобы изменить список, выключите VPN"
        const val OPEN_HINT = "Что пойдёт через VPN"
    }
}
