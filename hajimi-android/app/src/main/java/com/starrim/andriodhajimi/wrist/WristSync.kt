package com.starrim.andriodhajimi.wrist

import com.starrim.andriodhajimi.HajimiApplication
import com.starrim.andriodhajimi.core.state.ConnectionPhase
import com.starrim.andriodhajimi.core.state.PcConnectionConfig
import com.starrim.andriodhajimi.feature.pclink.PinnedLanTlsFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import com.starrim.andriodhajimi.feature.rumi.WristReceipt
import kotlinx.coroutines.isActive

internal class WristSync(private val app: HajimiApplication) {
    private val retry = MutableStateFlow(0L)
    private val inBackoff = MutableStateFlow(false)
    val retrying = inBackoff.asStateFlow()
    fun retryNow() { retry.value++ }

    data class Progress(val computer: String, val ready: Int, val waiting: Int, val other: Int)

    fun progress() = combine(app.stateRepository.pcConnectionConfig, app.stateRepository.pcLiveState,
        app.rumiRepository.wristMoments.pendingPeers()) { config, live, peers ->
        val pin = config.pairedPin()
        val online = config.enabled && live.phase == ConnectionPhase.CONNECTED
        val other = peers.count { it.isNotBlank() && it != pin }
        val computer = when {
            pin == null -> "电脑未配对 · 请用设备互联扫码"
            !online -> "电脑离线 · 重连后自动补传"
            else -> "电脑已连接"
        }
        Progress(computer, if (online && pin != null) peers.size - other else 0, peers.size, other)
    }.distinctUntilChanged()

    // Fast path only. Reconnects obtain the same receipts from the durable queue.
    val delivered = MutableSharedFlow<WristReceipt>(extraBufferCapacity = 32)
    private fun PcConnectionConfig.pairedPin(): String? =
        if (useTls && host.isNotBlank() && token.isNotBlank() && PinnedLanTlsFactory.isValidSha256Hex(certFingerprint))
            PinnedLanTlsFactory.normalizeFingerprint(certFingerprint)
        else null

    suspend fun receive(id: String, kind: String, millis: Long, deleted: Long): String {
        val peer = app.stateRepository.pcConnectionConfig.value.pairedPin().orEmpty()
        return app.rumiRepository.wristMoments.receive(id, kind, millis, deleted, peer)
    }

    /** One application-scoped job. The watch can go offline as soon as receive returns. */
    suspend fun run() {
        val state = app.stateRepository
        combine(state.pcConnectionConfig, state.pcLiveState) { config, live ->
            if (config.enabled && live.phase == ConnectionPhase.CONNECTED) config.pairedPin() else null
        }.distinctUntilChanged().collectLatest { peer ->
            if (peer == null) return@collectLatest
            var backoff = 2_000L
            while (currentCoroutineContext().isActive) {
                val attempt = retry.value
                try {
                    val saved = app.rumiRepository.wristMoments.forwardNext(peer) { request ->
                        app.pcLinkManager.syncWristMoment(peer, request).getOrThrow()
                    }
                    if (saved != null) delivered.tryEmit(saved)
                    backoff = 2_000L
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Keep the durable receipt pending on transport errors and unsupported desktops.
                    inBackoff.value = true
                    try {
                        withTimeoutOrNull(backoff) { retry.first { it != attempt } }
                    } finally {
                        inBackoff.value = false
                    }
                    backoff = (backoff * 2).coerceAtMost(300_000L)
                }
            }
        }
    }
}
