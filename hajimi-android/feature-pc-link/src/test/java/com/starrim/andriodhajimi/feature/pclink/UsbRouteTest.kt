package com.starrim.andriodhajimi.feature.pclink

import com.starrim.andriodhajimi.core.state.PcConnectionConfig
import org.junit.Assert.*
import org.junit.Test

class UsbRouteTest {
    private val paired = PcConnectionConfig(enabled = true, host = "192.168.1.10",
        token = java.util.UUID.randomUUID().toString(), useTls = true, certFingerprint = "a".repeat(64))

    @Test fun routeIsLimitedToSamePinnedDeviceAndPort() {
        val route = requireNotNull(UsbRoute.forPairedDevice(paired))
        assertEquals(UsbRoute.LOOPBACK, route.hostFor(paired))
        assertEquals(paired.host, route.hostFor(paired.copy(certFingerprint = "b".repeat(64))))
        assertEquals(paired.host, route.hostFor(paired.copy(port = 443)))
        assertEquals(paired.host, route.hostFor(paired.copy(enabled = false)))
    }

    @Test fun cannotOptInPlaintextOrUnpairedDevices() {
        assertNull(UsbRoute.forPairedDevice(paired.copy(useTls = false)))
        assertNull(UsbRoute.forPairedDevice(paired.copy(certFingerprint = "")))
        assertNull(UsbRoute.forPairedDevice(paired.copy(enabled = false)))
        assertNull(UsbRoute.forPairedDevice(paired.copy(token = "")))
    }

    @Test fun independentUsbForwardingNeverChangesSavedLanPort() {
        val lan = paired.copy(port = 18765)
        val usb = requireNotNull(UsbRoute.forPairedDevice(lan))
        assertEquals(PcEndpoint(UsbRoute.LOOPBACK, 8765), usb.endpointFor(lan))
        assertEquals(PcEndpoint(lan.host, 18765), usb.endpointFor(lan.copy(token = "")))
        assertEquals(listOf(8765,18765), UsbRoute.candidatePorts(lan.port))
        assertEquals(listOf(8765), UsbRoute.candidatePorts(8765))
        assertEquals(18765, UsbRoute.forPairedDevice(lan, 18765)!!.endpointFor(lan).port)
        assertNull(UsbRoute.forPairedDevice(lan, 0))
    }
}
