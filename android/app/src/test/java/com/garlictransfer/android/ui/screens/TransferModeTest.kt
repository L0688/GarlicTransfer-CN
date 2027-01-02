package com.garlictransfer.android.ui.screens

import com.garlictransfer.android.session.ConsoleLan
import com.garlictransfer.android.settings.AppSettings
import com.garlictransfer.android.settings.ListenerMode
import com.garlictransfer.android.settings.ListenerPorts
import com.garlictransfer.android.settings.TransferMode
import com.garlictransfer.core.ddp.LanRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferModeTest {
    @Test fun onlyAnExplicitCompatibilityChoiceCanAskForRoot() {
        assertEquals(TransferMode.AUTO, TransferMode.parse(null))
        assertEquals(TransferMode.AUTO, TransferMode.parse("unknown"))
        assertEquals(ListenerMode.STANDARD, TransferMode.AUTO.listener(false))
        assertEquals(ListenerMode.HIGH, TransferMode.AUTO.listener(true))
        assertEquals(ListenerMode.HIGH, TransferMode.ROOTLESS.listener(false))
        assertEquals(ListenerMode.HIGH, TransferMode.ROOTLESS.listener(true))
        assertEquals(ListenerMode.ROOT, TransferMode.ROOT.listener(true))
        assertEquals(ListenerMode.STANDARD, TransferMode.ROOT.listener(false))
        for (mode in TransferMode.entries) {
            val values = AppSettings(transferMode = mode).toProperties()
            assertEquals(mode, TransferMode.parse(values.getProperty("transferMode")))
        }
    }

    @Test fun highPortsNeverAdvertiseRedirectedPorts() {
        assertEquals(ListenerPorts(11004, 11005, 11006), ListenerPorts.HIGH)
        assertEquals(ListenerPorts(1004, 1005, 1006), ListenerPorts.STANDARD)
        assertEquals(ListenerPorts(41004, 41005, 41006, 1004, 41007), ListenerPorts.REDIRECT)
    }

    @Test fun onlyTheProfileOwnerCanSupplyAnAddressAutomatically() {
        val remembered = mapOf("112233445566" to "192.168.1.25", "AABBCCDDEEFF" to "192.168.1.28")
        val state = UploadUiState(listener = ListenerMode.HIGH, knownTargets = remembered)
        assertEquals("", state.targetIp)
        assertEquals(UploadField.HOST, state.transferIssue?.field)
        val first = state.withProfile("112233445566")
        assertEquals("192.168.1.25", first.targetIp)
        assertNull(first.transferIssue)
        val overridden = first.copy(targetOverride = "192.168.1.28")
        assertEquals("112233445566", overridden.expectedHost)
        val second = overridden.withProfile("aabbccddeeff")
        assertNull(second.targetOverride)
        assertEquals("192.168.1.28", second.targetIp)
        assertEquals("AABBCCDDEEFF", state.copy(targetOverride = second.targetIp).expectedHost)
        assertEquals("", first.withProfile("000000000001").targetIp)
    }

    @Test fun onlyHighPortTransferRequiresPrivateIPv4() {
        for (host in listOf("", "example.com", "192.168.300.1", "127.0.0.1", "8.8.8.8", "::1", "224.0.0.1")) {
            val state = UploadUiState(targetOverride = host)
            assertNull(state.transferIssue)
            assertNull(state.copy(listener = ListenerMode.ROOT).transferIssue)
            assertEquals(UploadField.HOST, state.copy(listener = ListenerMode.HIGH).transferIssue?.field)
        }
    }

    @Test fun networkSelectionPrefersTheMostSpecificLocalRoute() {
        fun lan(ip: String, prefix: Int) = LanRoute(requireNotNull(LanRoute.ipv4(ip)), prefix, "test")
        val wifi = lan("192.168.1.2", 16)
        val cable = lan("192.168.2.1", 24)
        assertEquals(cable, ConsoleLan.select(listOf(wifi, cable), "192.168.2.12"))
        assertEquals(wifi, ConsoleLan.select(listOf(cable, wifi), "192.168.1.12"))
        assertNull(ConsoleLan.select(listOf(wifi), "10.0.0.1"))
        assertTrue(ConsoleLan.describe(cable).contains("192.168.2.1/24"))
    }
}
