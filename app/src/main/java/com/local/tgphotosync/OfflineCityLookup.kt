package com.local.tgphotosync

import android.content.Context
import java.io.IOException
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** 查找 APK 内置公开城市中心点，传入坐标仅用于本机计算。 */
internal class OfflineCityLookup(context: Context) {
    private data class City(
        val latitude: Double,
        val longitude: Double,
        val radiusKm: Double,
        val name: String,
        val displayName: String
    ) {
        val latitudeCosine = cos(Math.toRadians(latitude))
    }

    private val assets = context.applicationContext.assets
    private val cities by lazy { readCities() }

    fun cityFor(latitude: Double, longitude: Double): String? {
        if (latitude !in -90.0..90.0 || longitude !in -180.0..180.0) return null
        val locations = cities
        val lower = latitude - LATITUDE_WINDOW
        val upper = latitude + LATITUDE_WINDOW
        val latitudeCosine = cos(Math.toRadians(latitude))
        var nearest: City? = null
        var bestKm = Double.POSITIVE_INFINITY
        var alternativeKm = Double.POSITIVE_INFINITY

        val start = locations.binarySearchBy(lower) { it.latitude }.let { if (it < 0) -it - 1 else it }
        for (index in start until locations.size) {
            val city = locations[index]
            if (city.latitude > upper) break
            val dy = sin(Math.toRadians(city.latitude - latitude) / 2)
            val dx = sin(Math.toRadians(city.longitude - longitude) / 2)
            val a = dy * dy + latitudeCosine * city.latitudeCosine * dx * dx
            val distanceKm = EARTH_DIAMETER_KM * asin(sqrt(a.coerceIn(0.0, 1.0)))
            if (distanceKm < bestKm) {
                if (city.name != nearest?.name) alternativeKm = bestKm
                nearest = city
                bestKm = distanceKm
            } else if (city.name != nearest?.name && distanceKm < alternativeKm) {
                alternativeKm = distanceKm
            }
        }
        return nearest?.takeIf { bestKm <= it.radiusKm && alternativeKm - bestKm >= MIN_SEPARATION_KM }
            ?.displayName
    }

    private fun readCities(): List<City> = try {
        assets.open("offline_cities.tsv").bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.filterNot { it.startsWith('#') }.mapNotNull(::parseCity).sortedBy { it.latitude }.toList()
        }
    } catch (_: IOException) {
        emptyList()
    }

    private fun parseCity(line: String): City? {
        val fields = line.split('\t', limit = 5)
        if (fields.size < 4) return null
        val latitude = fields[0].toDoubleOrNull()?.takeIf { it in -90.0..90.0 } ?: return null
        val longitude = fields[1].toDoubleOrNull()?.takeIf { it in -180.0..180.0 } ?: return null
        val radius = fields[2].toDoubleOrNull()?.takeIf { it in 1.0..MAX_RADIUS_KM } ?: return null
        val name = fields[3].takeIf { it.isNotBlank() && it.length <= 100 && it.none(Char::isISOControl) } ?: return null
        val displayName = fields.getOrNull(4)
            ?.takeIf { it.isNotBlank() && it.length <= 120 && it.none(Char::isISOControl) } ?: name
        return City(latitude, longitude, radius, name, displayName)
    }

    private companion object {
        const val EARTH_DIAMETER_KM = 12_742.0
        const val MAX_RADIUS_KM = 28.0
        const val MIN_SEPARATION_KM = 2.5
        // 只按纬度缩小搜索范围，保留跨国际日期变更线的临近城市。
        const val LATITUDE_WINDOW = (MAX_RADIUS_KM + MIN_SEPARATION_KM) / 110.0
    }
}
