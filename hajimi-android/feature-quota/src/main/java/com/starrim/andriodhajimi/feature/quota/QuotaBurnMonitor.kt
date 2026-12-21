package com.starrim.andriodhajimi.feature.quota

import com.starrim.andriodhajimi.core.state.AlertSeverity
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Locale

/**
 * 额度烧钱速率熔断策略。
 *
 * @param windowMinutes 滑动窗口分钟数，默认最近 15 分钟
 * @param windowBurnThresholdUsd 窗口内累计消耗红线（美元）
 * @param singleJumpThresholdUsd 单次刷新余额跳变红线（美元）
 * @param minBalanceUsd 余额绝对红线（美元）
 */
data class QuotaBurnPolicy(
    val windowMinutes: Int = 15,
    val windowBurnThresholdUsd: Double = 5.0,
    val singleJumpThresholdUsd: Double = 4.0,
    val minBalanceUsd: Double = 2.0,
)

/**
 * 一条额度余额采样。
 *
 * 仅保存账户标识、时间戳、余额与累计消耗，绝不包含 API Key、Token 或请求头。
 */
@Serializable
data class QuotaBalanceSample(
    val accountId: String,
    val tsMillis: Long,
    val remainingUsd: Double,
    val usedUsd: Double = 0.0,
)

/** 一次熔断评估命中的告警，severity 复用全局告警级别。 */
data class QuotaBurnAlert(
    val severity: AlertSeverity,
    val title: String,
    val detail: String,
    val burnRatePerHourUsd: Double,
    val windowDeltaUsd: Double,
    val singleJumpUsd: Double,
)

/**
 * 纯函数额度烧钱评估器，不读写任何外部状态，便于 JVM 单测直接覆盖。
 */
object QuotaBurnEvaluator {

    fun evaluate(
        history: List<QuotaBalanceSample>,
        current: QuotaBalanceSample,
        policy: QuotaBurnPolicy,
    ): List<QuotaBurnAlert> {
        val windowMs = policy.windowMinutes.coerceAtLeast(1) * 60_000L
        val cutoff = current.tsMillis - windowMs
        val window = history
            .filter { it.accountId == current.accountId }
            .filter { it.tsMillis in cutoff..current.tsMillis }
            .sortedBy { it.tsMillis }

        val baseline = window.firstOrNull { it.tsMillis < current.tsMillis }
        val previous = window.lastOrNull { it.tsMillis < current.tsMillis }

        var windowDeltaUsd = 0.0
        var singleJumpUsd = 0.0
        var burnRatePerHourUsd = 0.0

        if (baseline != null) {
            windowDeltaUsd = consumption(baseline, current)
            singleJumpUsd = previous?.let { consumption(it, current) } ?: 0.0
            val elapsedMinutes = ((current.tsMillis - baseline.tsMillis) / 60_000.0)
                .coerceIn(1.0, policy.windowMinutes.coerceAtLeast(1).toDouble())
            burnRatePerHourUsd = windowDeltaUsd * 60.0 / elapsedMinutes
        }

        val alerts = ArrayList<QuotaBurnAlert>(3)

        if (windowDeltaUsd >= policy.windowBurnThresholdUsd) {
            alerts += QuotaBurnAlert(
                severity = AlertSeverity.WARN,
                title = "AI 额度消耗过快",
                detail = "最近 ${policy.windowMinutes} 分钟消耗 ${money(windowDeltaUsd)}，" +
                    "折合每小时 ${money(burnRatePerHourUsd)}，已超过烧钱速率红线。",
                burnRatePerHourUsd = burnRatePerHourUsd,
                windowDeltaUsd = windowDeltaUsd,
                singleJumpUsd = singleJumpUsd,
            )
        }

        if (singleJumpUsd >= policy.singleJumpThresholdUsd) {
            alerts += QuotaBurnAlert(
                severity = AlertSeverity.WARN,
                title = "AI 额度出现单次跳变",
                detail = "单次刷新余额减少 ${money(singleJumpUsd)}，请确认是否有失控任务在持续烧钱。",
                burnRatePerHourUsd = burnRatePerHourUsd,
                windowDeltaUsd = windowDeltaUsd,
                singleJumpUsd = singleJumpUsd,
            )
        }

        if (current.remainingUsd <= policy.minBalanceUsd) {
            alerts += QuotaBurnAlert(
                severity = AlertSeverity.ERROR,
                title = "AI 额度余额跌破红线",
                detail = "当前余额 ${money(current.remainingUsd)}，已低于安全红线 ${money(policy.minBalanceUsd)}。",
                burnRatePerHourUsd = burnRatePerHourUsd,
                windowDeltaUsd = windowDeltaUsd,
                singleJumpUsd = singleJumpUsd,
            )
        }

        return alerts
    }

    /** 相邻采样之间的消耗：余额下降或累计消耗上升，取较大值并禁止负数。 */
    private fun consumption(from: QuotaBalanceSample, to: QuotaBalanceSample): Double {
        val balanceDrop = from.remainingUsd - to.remainingUsd
        val usedRise = to.usedUsd - from.usedUsd
        return maxOf(balanceDrop, usedRise, 0.0)
    }

    private fun money(value: Double): String = String.format(Locale.US, "\$%.2f", value)
}

/** 采样持久化接口，测试可注入内存实现。 */
interface QuotaBurnSamplePersistence {
    fun read(): String?
    fun write(text: String)
}

/** 纯函数编解码器：只包含数值与时间戳，不包含任何敏感凭据字段。 */
object QuotaBurnSampleCodec {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    const val MAX_SAMPLES = 512

    @Serializable
    private data class Envelope(
        val version: Int = 1,
        val samples: List<QuotaBalanceSample> = emptyList(),
    )

    fun encode(samples: List<QuotaBalanceSample>): String =
        json.encodeToString(Envelope(samples = samples.takeLast(MAX_SAMPLES)))

    fun decode(raw: String?): List<QuotaBalanceSample> {
        if (raw.isNullOrBlank()) return emptyList()
        val envelope = runCatching { json.decodeFromString<Envelope>(raw) }.getOrNull() ?: return emptyList()
        return envelope.samples
            .filter { it.accountId.isNotBlank() && it.tsMillis > 0L && it.remainingUsd >= 0.0 }
            .sortedBy { it.tsMillis }
            .takeLast(MAX_SAMPLES)
    }
}

/** 应用私有目录下的采样 JSON 持久化（仅数值，无密钥）。 */
class FileQuotaBurnSamplePersistence(private val filesDir: File) : QuotaBurnSamplePersistence {
    override fun read(): String? {
        val file = File(filesDir, FILE_NAME)
        if (!file.exists()) return null
        return runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
    }

    override fun write(text: String) {
        runCatching {
            val file = File(filesDir, FILE_NAME)
            val tmp = File(filesDir, "$FILE_NAME.tmp")
            tmp.writeText(text, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(text, Charsets.UTF_8)
                runCatching { tmp.delete() }
            }
        }
    }

    companion object {
        const val FILE_NAME = "quota_burn_samples.json"
    }
}

/**
 * 额度烧钱速率熔断哨兵：维护每账户最近窗口采样，按纯函数评估并在超阈值时返回告警。
 *
 * 窗口外采样立即淘汰；持久化只写 [QuotaBalanceSample] 的白名单字段。
 */
class QuotaBurnMonitor(
    val policy: QuotaBurnPolicy = QuotaBurnPolicy(),
    private val persistence: QuotaBurnSamplePersistence? = null,
    initialSamples: List<QuotaBalanceSample> = emptyList(),
) {
    private val lock = Any()
    private val samplesByAccount = linkedMapOf<String, MutableList<QuotaBalanceSample>>()

    init {
        val restored = if (initialSamples.isNotEmpty()) initialSamples else persistence?.let {
            QuotaBurnSampleCodec.decode(it.read())
        }.orEmpty()
        restored.forEach { sample ->
            samplesByAccount.getOrPut(sample.accountId) { mutableListOf() }.add(sample)
        }
    }

    /**
     * 记录一次余额快照并返回本次命中的熔断告警。
     * 相同账户超出窗口的历史采样会被立即淘汰，不会参与后续窗口计算。
     */
    fun record(sample: QuotaBalanceSample): List<QuotaBurnAlert> = synchronized(lock) {
        if (sample.accountId.isBlank()) return@synchronized emptyList()
        val cutoff = sample.tsMillis - policy.windowMinutes.coerceAtLeast(1) * 60_000L
        val existing = samplesByAccount.getOrPut(sample.accountId) { mutableListOf() }
            .filter { it.tsMillis in cutoff..sample.tsMillis }
            .toMutableList()
        val alerts = QuotaBurnEvaluator.evaluate(existing, sample, policy)
        existing.add(sample)
        samplesByAccount[sample.accountId] = existing
            .sortedBy { it.tsMillis }
            .takeLast(MAX_SAMPLES_PER_ACCOUNT)
            .toMutableList()
        persistLocked()
        alerts
    }

    /** 当前账户窗口内的采样（按时间升序），用于 UI 与单测断言。 */
    fun samplesFor(accountId: String): List<QuotaBalanceSample> = synchronized(lock) {
        samplesByAccount[accountId].orEmpty().toList()
    }

    /** 当前全部采样快照（只读副本）。 */
    fun allSamples(): List<QuotaBalanceSample> = synchronized(lock) {
        samplesByAccount.values.flatten().sortedBy { it.tsMillis }
    }

    private fun persistLocked() {
        val store = persistence ?: return
        runCatching { store.write(QuotaBurnSampleCodec.encode(allSamples())) }
    }

    companion object {
        const val MAX_SAMPLES_PER_ACCOUNT = 64
    }
}
