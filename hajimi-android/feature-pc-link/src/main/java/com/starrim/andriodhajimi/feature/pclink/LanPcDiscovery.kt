package com.starrim.andriodhajimi.feature.pclink

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException

/**
 * Dual-mode LAN PC discovery combining Android NsdManager (mDNS `_hajimilink._tcp.`) and
 * low-latency UDP broadcast probe (port 48765) for instant Hajimi Desktop discovery and
 * DHCP IP-change auto-recovery.
 */
class LanPcDiscovery(context: Context) {

    companion object {
        private const val SERVICE_TYPE = "_hajimilink._tcp."
        const val UDP_DISCOVERY_PORT = 48765
        private val json = Json { ignoreUnknownKeys = true }

        /**
         * Pure parser for Hajimi Desktop UDP `hajimi_announce` JSON packets.
         */
        fun parseUdpAnnounce(payload: String, senderIp: String): DiscoveredPc? {
            return runCatching {
                val obj = json.parseToJsonElement(payload).jsonObject
                val type = obj["type"]?.jsonPrimitive?.contentOrNull ?: return null
                if (type != "hajimi_announce") return null
                val hostName = obj["host_name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val port = obj["port"]?.jsonPrimitive?.intOrNull?.coerceIn(1, 65535) ?: 8765
                val tls = obj["tls"]?.jsonPrimitive?.booleanOrNull ?: false
                val fp = PinnedLanTlsFactory.normalizeFingerprint(
                    obj["cert_fingerprint"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                )
                val advertisedIp = obj["hosts"]?.let { runCatching { it.jsonArray }.getOrNull() }
                    ?.mapNotNull { runCatching { it.jsonPrimitive.contentOrNull?.trim() }.getOrNull() }
                    ?.firstOrNull { it.isNotBlank() && it != "127.0.0.1" }
                val effectiveIp = senderIp.trim().ifBlank { advertisedIp.orEmpty() }
                if (effectiveIp.isBlank()) return null

                DiscoveredPc(
                    serviceName = "udp_${effectiveIp}_$port",
                    hostName = hostName.ifBlank { effectiveIp },
                    ipAddress = effectiveIp,
                    port = port,
                    useTls = tls && PinnedLanTlsFactory.isValidSha256Hex(fp),
                    certFingerprint = if (PinnedLanTlsFactory.isValidSha256Hex(fp)) fp else "",
                )
            }.getOrNull()
        }

        /**
         * Performs a fast one-shot UDP LAN broadcast probe on port 48765.
         * Never transmits any secrets; optionally includes target `cert_fingerprint` for reconnect matching.
         */
        suspend fun discoverUdpOnce(
            timeoutMs: Long = 1_500L,
            targetCertFingerprint: String? = null,
        ): List<DiscoveredPc> = withContext(Dispatchers.IO) {
            val found = LinkedHashMap<String, DiscoveredPc>()
            val probeJson = if (!targetCertFingerprint.isNullOrBlank()) {
                val safeFp = PinnedLanTlsFactory.normalizeFingerprint(targetCertFingerprint)
                """{"type":"hajimi_discover","v":2,"cert_fingerprint":"$safeFp"}"""
            } else {
                """{"type":"hajimi_discover","v":2}"""
            }
            val probeBytes = probeJson.toByteArray(Charsets.UTF_8)

            runCatching {
                DatagramSocket().use { socket ->
                    socket.broadcast = true
                    socket.soTimeout = 350

                    // Send broadcast discovery packet twice (t=0 and t=200ms) to resist Wi-Fi multicast drops
                    val broadcastAddr = InetAddress.getByName("255.255.255.255")
                    runCatching {
                        socket.send(DatagramPacket(probeBytes, probeBytes.size, broadcastAddr, UDP_DISCOVERY_PORT))
                    }

                    val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(400L, 4_000L)
                    var resent = false
                    val buf = ByteArray(2048)

                    while (System.currentTimeMillis() < deadline) {
                        if (!resent && System.currentTimeMillis() >= deadline - timeoutMs / 2) {
                            resent = true
                            runCatching {
                                socket.send(DatagramPacket(probeBytes, probeBytes.size, broadcastAddr, UDP_DISCOVERY_PORT))
                            }
                        }
                        val packet = DatagramPacket(buf, buf.size)
                        try {
                            socket.receive(packet)
                            val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                            val senderIp = packet.address?.hostAddress.orEmpty()
                            parseUdpAnnounce(text, senderIp)?.let { pc ->
                                found["${pc.ipAddress}:${pc.port}"] = pc
                            }
                        } catch (_: SocketTimeoutException) {
                            // keep waiting until deadline
                        }
                    }
                }
            }
            found.values.toList()
        }
    }

    private val nsdManager = context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var udpScanJob: Job? = null

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    private val _devices = MutableStateFlow<List<DiscoveredPc>>(emptyList())
    val devices: StateFlow<List<DiscoveredPc>> = _devices.asStateFlow()

    fun startScan() {
        stopScan()
        _devices.value = emptyList()
        _scanning.value = true

        // 1. Fast UDP broadcast discovery
        udpScanJob = scope.launch {
            val udpHits = discoverUdpOnce(timeoutMs = 1_800L)
            if (isActive) {
                udpHits.forEach(::mergeDiscovered)
            }
            if (discoveryListener == null) {
                _scanning.value = false
            }
        }

        // 2. Android mDNS/DNS-SD discovery
        val manager = nsdManager ?: return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                _scanning.value = true
            }

            override fun onServiceFound(service: NsdServiceInfo) {
                if (!service.serviceType.contains("_hajimilink")) return
                resolveServiceCompat(manager, service)
            }

            override fun onServiceLost(service: NsdServiceInfo) {
                _devices.update { list -> list.filterNot { it.serviceName == service.serviceName } }
            }

            override fun onDiscoveryStopped(serviceType: String) {
                _scanning.value = false
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                runCatching { manager.stopServiceDiscovery(this) }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                _scanning.value = false
            }
        }

        discoveryListener = listener
        runCatching {
            manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure {
            discoveryListener = null
        }
    }

    fun stopScan() {
        udpScanJob?.cancel()
        udpScanJob = null
        val manager = nsdManager
        val listener = discoveryListener
        discoveryListener = null
        if (manager != null && listener != null) {
            runCatching { manager.stopServiceDiscovery(listener) }
        }
        _scanning.value = false
    }

    private fun mergeDiscovered(found: DiscoveredPc) {
        _devices.update { current ->
            val existing = current.firstOrNull { it.ipAddress == found.ipAddress && it.port == found.port }
            val merged = if (existing != null) {
                found.copy(
                    useTls = found.useTls || existing.useTls,
                    certFingerprint = found.certFingerprint.ifBlank { existing.certFingerprint },
                )
            } else {
                found
            }
            current.filterNot { it.ipAddress == found.ipAddress && it.port == found.port } + merged
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveServiceCompat(manager: NsdManager, service: NsdServiceInfo) {
        runCatching {
            manager.resolveService(
                service,
                object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit

                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                        val ip = serviceInfo.host?.hostAddress ?: return
                        val attrs = serviceInfo.attributes
                        val hostAttr = attrs["host_name"]
                            ?.let { String(it, Charsets.UTF_8) }
                            ?.takeIf { it.isNotBlank() }
                            ?: serviceInfo.serviceName
                        val tlsStr = attrs["tls"]?.let { String(it, Charsets.UTF_8) }?.trim()
                        val fpStr = PinnedLanTlsFactory.normalizeFingerprint(
                            attrs["fp"]?.let { String(it, Charsets.UTF_8) }.orEmpty(),
                        )
                        val useTls = (tlsStr == "1" || tlsStr.equals("true", ignoreCase = true)) &&
                            PinnedLanTlsFactory.isValidSha256Hex(fpStr)
                        mergeDiscovered(
                            DiscoveredPc(
                                serviceName = serviceInfo.serviceName,
                                hostName = hostAttr,
                                ipAddress = ip,
                                port = serviceInfo.port,
                                useTls = useTls,
                                certFingerprint = if (useTls) fpStr else "",
                            ),
                        )
                    }
                },
            )
        }
    }
}
