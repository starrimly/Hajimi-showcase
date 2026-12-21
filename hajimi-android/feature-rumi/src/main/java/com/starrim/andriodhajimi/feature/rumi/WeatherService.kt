package com.starrim.andriodhajimi.feature.rumi

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import androidx.core.content.ContextCompat
import com.starrim.andriodhajimi.core.state.HajimiSecureVault
import com.starrim.andriodhajimi.core.state.LanSecurityPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.math.hypot

/**
 * Privacy-first Open-Meteo weather & geocoding client:
 * - Strictly HTTPS via [LanSecurityPolicy.StrictTransportInterceptor].
 * - Stores weather cache encrypted in [HajimiSecureVault] (purges legacy plaintext cache).
 * - Supports one-shot ACCESS_COARSE_LOCATION (never background or fine GPS) OR manual city search.
 * - Caches for 2 hours (1~3h budget) and degrades silently to time-of-day scene when offline.
 */
class WeatherService(
    context: Context,
    private val client: OkHttpClient = defaultWeatherHttpClient(),
) {
    private val appContext = context.applicationContext
    private val vault = HajimiSecureVault.getInstance(appContext)
    private val legacyCacheFile = File(appContext.filesDir, LEGACY_CACHE_FILE)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun readCached(): WeatherSnapshot? {
        val encryptedRaw = vault.getString(HajimiSecureVault.KEY_RUMI_WEATHER_CACHE)
        if (!encryptedRaw.isNullOrBlank()) {
            cleanupLegacyPlainCache()
            return runCatching { json.decodeFromString<WeatherSnapshot>(encryptedRaw) }.getOrNull()
        }
        if (legacyCacheFile.exists()) {
            val legacy = runCatching {
                json.decodeFromString<WeatherSnapshot>(legacyCacheFile.readText(Charsets.UTF_8))
            }.getOrNull()
            if (legacy != null) {
                vault.putString(HajimiSecureVault.KEY_RUMI_WEATHER_CACHE, json.encodeToString(legacy))
            }
            cleanupLegacyPlainCache()
            return legacy
        }
        return null
    }

    suspend fun fetchIfStale(
        cityName: String,
        latitude: Double,
        longitude: Double,
        force: Boolean = false,
    ): WeatherSnapshot? = withContext(Dispatchers.IO) {
        if (cityName.isBlank()) return@withContext null
        val now = System.currentTimeMillis()
        val cached = readCached()
        if (!force &&
            cached != null &&
            cached.cityName == cityName &&
            (now - cached.fetchedAtMillis) < CACHE_TTL_MS
        ) {
            return@withContext cached
        }

        val url = "https://api.open-meteo.com/v1/forecast".toHttpUrl().newBuilder()
            .addQueryParameter("latitude", "%.4f".format(Locale.US, latitude))
            .addQueryParameter("longitude", "%.4f".format(Locale.US, longitude))
            .addQueryParameter("current", "temperature_2m,weather_code")
            .addQueryParameter("timezone", "auto")
            .build()
        val req = Request.Builder().url(url).get().build()

        runCatching {
            client.newCall(req).execute().use { resp ->
                if (resp.code !in 200..299) return@withContext cached
                val body = resp.body?.string().orEmpty()
                val root = json.parseToJsonElement(body).jsonObject
                val current = root["current"]?.jsonObject ?: return@withContext cached
                val temp = current["temperature_2m"]?.jsonPrimitive?.doubleOrNull
                val code = current["weather_code"]?.jsonPrimitive?.intOrNull
                val snapshot = WeatherSnapshot(
                    cityName = cityName,
                    temperatureC = temp,
                    weatherCode = code,
                    conditionLabel = describeWmoCode(code),
                    fetchedAtMillis = now,
                )
                vault.putString(HajimiSecureVault.KEY_RUMI_WEATHER_CACHE, json.encodeToString(snapshot))
                cleanupLegacyPlainCache()
                snapshot
            }
        }.getOrElse { cached }
    }

    /**
     * Keyless Open-Meteo geocoding search for any city worldwide (returns at most 8 matches).
     */
    suspend fun searchCities(query: String): Result<List<CityPreset>> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return@withContext Result.success(RumiNotionConstants.CITY_PRESETS)

        val localMatches = RumiNotionConstants.CITY_PRESETS.filter {
            it.name.contains(trimmed, ignoreCase = true) || it.region.contains(trimmed, ignoreCase = true)
        }
        val url = "https://geocoding-api.open-meteo.com/v1/search".toHttpUrl().newBuilder()
            .addQueryParameter("name", trimmed)
            .addQueryParameter("count", "8")
            .addQueryParameter("language", "zh")
            .addQueryParameter("format", "json")
            .build()
        val req = Request.Builder().url(url).get().build()

        runCatching {
            client.newCall(req).execute().use { resp ->
                if (resp.code !in 200..299) {
                    if (localMatches.isNotEmpty()) return@use localMatches
                    error("城市搜索暂不可用（HTTP ${resp.code}）")
                }
                val body = resp.body?.string().orEmpty()
                val remote = parseGeocodingResponse(body)
                if (remote.isNotEmpty()) remote else localMatches
            }
        }.recoverCatching { err ->
            if (localMatches.isNotEmpty()) localMatches else throw err
        }
    }

    /**
     * One-shot coarse location lookup using ONLY ACCESS_COARSE_LOCATION (never background or fine GPS).
     * Resolves to a rounded city preset (2-decimal coarse coordinates stored locally only).
     */
    @SuppressLint("MissingPermission")
    suspend fun fetchOneShotCoarseLocation(): Result<CityPreset> = withContext(Dispatchers.IO) {
        val granted = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            return@withContext Result.failure(SecurityException("未授予粗略定位权限"))
        }

        val lm = appContext.getSystemService(LocationManager::class.java)
            ?: return@withContext Result.failure(IllegalStateException("设备定位服务不可用"))

        val location = resolveSingleCoarseFix(lm)
            ?: return@withContext Result.failure(IllegalStateException("未能获取粗略位置，请尝试手动选择城市"))

        // Round coordinates to ~1km coarse granularity before persisting locally
        val lat = (location.latitude * 100.0).toInt() / 100.0
        val lon = (location.longitude * 100.0).toInt() / 100.0
        val cityName = resolveCoarseCityName(lat, lon)
        Result.success(CityPreset(name = cityName, latitude = lat, longitude = lon))
    }

    @SuppressLint("MissingPermission")
    private suspend fun resolveSingleCoarseFix(lm: LocationManager): Location? {
        // 1. Prefer instant cached network/passive coarse location if recent (< 2 hours)
        val candidates = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
            .mapNotNull { provider -> runCatching { lm.getLastKnownLocation(provider) }.getOrNull() }
        val freshest = candidates.maxByOrNull { it.time }
        if (freshest != null && (System.currentTimeMillis() - freshest.time) < 2L * 3600_000L) {
            return freshest
        }

        // 2. Otherwise perform a single bounded (<= 6s) one-shot coarse request on API 30+
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
            val single = withTimeoutOrNull(6_000L) {
                suspendCancellableCoroutine<Location?> { cont ->
                    val signal = CancellationSignal()
                    cont.invokeOnCancellation { signal.cancel() }
                    runCatching {
                        lm.getCurrentLocation(
                            LocationManager.NETWORK_PROVIDER,
                            signal,
                            ContextCompat.getMainExecutor(appContext),
                        ) { loc ->
                            if (cont.isActive) cont.resume(loc)
                        }
                    }.onFailure {
                        if (cont.isActive) cont.resume(null)
                    }
                }
            }
            if (single != null) return single
        }
        return freshest
    }

    private fun resolveCoarseCityName(lat: Double, lon: Double): String {
        // Try system Geocoder first (non-blocking bounded)
        runCatching {
            if (Geocoder.isPresent()) {
                @Suppress("DEPRECATION")
                val list = Geocoder(appContext, Locale.CHINA).getFromLocation(lat, lon, 1)
                val addr = list?.firstOrNull()
                val city = addr?.locality?.ifBlank { null }
                    ?: addr?.subAdminArea?.ifBlank { null }
                    ?: addr?.adminArea?.ifBlank { null }
                if (!city.isNullOrBlank()) {
                    return city.removeSuffix("市")
                }
            }
        }
        // Fallback: match nearest known preset within ~0.8 deg
        val nearest = RumiNotionConstants.CITY_PRESETS.minByOrNull {
            hypot(it.latitude - lat, it.longitude - lon)
        }
        if (nearest != null && hypot(nearest.latitude - lat, nearest.longitude - lon) <= 0.85) {
            return nearest.name
        }
        return "当前城市"
    }

    private fun cleanupLegacyPlainCache() {
        runCatching { if (legacyCacheFile.exists()) legacyCacheFile.delete() }
    }

    companion object {
        private const val LEGACY_CACHE_FILE = "rumi_weather_cache.json"
        private const val CACHE_TTL_MS = 2L * 60L * 60L * 1000L // 2 hours
        private val staticJson = Json { ignoreUnknownKeys = true }

        fun defaultWeatherHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .addInterceptor(LanSecurityPolicy.StrictTransportInterceptor(allowPrivateLanCleartext = false))
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build()

        fun parseGeocodingResponse(body: String): List<CityPreset> {
            return runCatching {
                val root = staticJson.parseToJsonElement(body).jsonObject
                val arr = root["results"]?.jsonArray ?: return emptyList()
                arr.mapNotNull { elem ->
                    runCatching {
                        val obj = elem.jsonObject
                        val name = obj["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                        val lat = obj["latitude"]?.jsonPrimitive?.doubleOrNull ?: return@runCatching null
                        val lon = obj["longitude"]?.jsonPrimitive?.doubleOrNull ?: return@runCatching null
                        val admin = obj["admin1"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                        val country = obj["country"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                        val region = listOf(admin, country).filter { it.isNotBlank() && it != name }.joinToString(" / ")
                        if (name.isBlank()) null else CityPreset(name = name, latitude = lat, longitude = lon, region = region)
                    }.getOrNull()
                }.distinctBy { "${it.name}_${it.region}" }
            }.getOrDefault(emptyList())
        }

        fun describeWmoCode(code: Int?): String {
            return when (code) {
                null -> ""
                0 -> "晴"
                1, 2 -> "少云"
                3 -> "阴"
                45, 48 -> "雾"
                in 51..57 -> "毛毛雨"
                in 61..67 -> "雨"
                in 71..77, 85, 86 -> "雪"
                in 80..82 -> "阵雨"
                in 95..99 -> "雷阵雨"
                else -> "多云"
            }
        }
    }
}
