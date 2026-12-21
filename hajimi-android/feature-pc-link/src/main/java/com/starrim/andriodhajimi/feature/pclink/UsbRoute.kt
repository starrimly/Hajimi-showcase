package com.starrim.andriodhajimi.feature.pclink

import com.starrim.andriodhajimi.core.state.PcConnectionConfig

/** The address and port are a single snapshot. A route is bound to the exact pairing that was probed. */
internal data class PcEndpoint(val host: String, val port: Int)

internal class UsbRoute private constructor(
    private val fingerprint: String,
    private val configuredPort: Int,
    private val loopbackPort: Int,
) {
    fun endpointFor(config: PcConnectionConfig): PcEndpoint =
        if (config.enabled && config.useTls && config.token.isNotBlank() &&
            configuredPort == config.port && fingerprint == config.certFingerprint
        ) PcEndpoint(LOOPBACK, loopbackPort) else PcEndpoint(config.host, config.port)

    fun hostFor(config: PcConnectionConfig) = endpointFor(config).host

    companion object {
        const val LOOPBACK = "127.0.0.1"
        const val DEFAULT_USB_PORT = 8765

        // ADB reverse can map the fixed phone port to a different, dynamically allocated PC port.
        fun candidatePorts(lanPort: Int): List<Int> =
            listOf(DEFAULT_USB_PORT, lanPort).filter { it in 1..65535 }.distinct()

        fun forPairedDevice(config: PcConnectionConfig, localPort: Int = DEFAULT_USB_PORT): UsbRoute? {
            if (!config.enabled || !config.useTls || config.host.isBlank() ||
                config.token.isBlank() || !PinnedLanTlsFactory.isValidSha256Hex(config.certFingerprint) ||
                localPort !in candidatePorts(config.port)) return null
            return UsbRoute(config.certFingerprint, config.port, localPort)
        }
    }
}
