package com.local.tgphotosync

import android.content.Context
import android.content.res.AssetManager
import java.io.IOException
import java.lang.ref.SoftReference
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** 查找 APK 内置公开城市中心点，传入坐标仅用于本机计算。 */
internal class OfflineCityLookup(context: Context) {
    private class CityIndex(
        val lat: FloatArray,
        val lon: FloatArray,
        val radiusKm: FloatArray,
        val latCos: FloatArray,
        val names: Array<String>,
        val displayOverrides: HashMap<Int, String>
    ) {
        val size: Int get() = names.size
    }

    private val assets = context.applicationContext.assets

    fun cityFor(latitude: Double, longitude: Double): String? {
        if (latitude !in -90.0..90.0 || longitude !in -180.0..180.0) return null
        val index = loadIndex(assets)
        val count = index.size
        if (count == 0) return null
        val lower = (latitude - LATITUDE_WINDOW).toFloat()
        val upper = (latitude + LATITUDE_WINDOW).toFloat()
        val latitudeCosine = cos(Math.toRadians(latitude))
        var nearestIdx = -1
        var nearestName: String? = null
        var bestKm = Double.POSITIVE_INFINITY
        var alternativeKm = Double.POSITIVE_INFINITY

        val lats = index.lat
        val lons = index.lon
        val coses = index.latCos
        val names = index.names
        val start = lowerBound(lats, lower)
        for (i in start until count) {
            val cityLat = lats[i]
            if (cityLat > upper) break
            val dy = sin(Math.toRadians(cityLat.toDouble() - latitude) / 2.0)
            val dx = sin(Math.toRadians(lons[i].toDouble() - longitude) / 2.0)
            val a = dy * dy + latitudeCosine * coses[i].toDouble() * dx * dx
            val distanceKm = EARTH_DIAMETER_KM * asin(sqrt(a.coerceIn(0.0, 1.0)))
            val cityName = names[i]
            if (distanceKm < bestKm) {
                if (cityName != nearestName) alternativeKm = bestKm
                nearestIdx = i
                nearestName = cityName
                bestKm = distanceKm
            } else if (cityName != nearestName && distanceKm < alternativeKm) {
                alternativeKm = distanceKm
            }
        }
        if (nearestIdx < 0) return null
        if (bestKm > index.radiusKm[nearestIdx].toDouble() || alternativeKm - bestKm < MIN_SEPARATION_KM) {
            return null
        }
        return index.displayOverrides[nearestIdx] ?: names[nearestIdx]
    }

    private companion object {
        const val EARTH_DIAMETER_KM = 12_742.0
        const val MAX_RADIUS_KM = 28.0
        const val MIN_SEPARATION_KM = 2.5
        const val INITIAL_CAPACITY = 5_120
        // 只按纬度缩小搜索范围，保留跨国际日期变更线的临近城市。
        const val LATITUDE_WINDOW = (MAX_RADIUS_KM + MIN_SEPARATION_KM) / 110.0

        private val cacheLock = Any()
        @Volatile
        private var cachedRef: SoftReference<CityIndex>? = null

        private fun loadIndex(assets: AssetManager): CityIndex {
            cachedRef?.get()?.let { return it }
            return synchronized(cacheLock) {
                cachedRef?.get()?.let { return@synchronized it }
                val loaded = readCities(assets)
                if (loaded.size > 0) cachedRef = SoftReference(loaded)
                loaded
            }
        }

        private fun lowerBound(values: FloatArray, target: Float): Int {
            var low = 0
            var high = values.size
            while (low < high) {
                val mid = (low + high) ushr 1
                if (values[mid] < target) low = mid + 1 else high = mid
            }
            return low
        }

        private fun readCities(assets: AssetManager): CityIndex {
            var capacity = INITIAL_CAPACITY
            var lat = FloatArray(capacity)
            var lon = FloatArray(capacity)
            var radiusKm = FloatArray(capacity)
            var latCos = FloatArray(capacity)
            var names = arrayOfNulls<String>(capacity)
            val displayOverrides = HashMap<Int, String>(320)
            var count = 0
            var sorted = true
            var prevLat = Float.NEGATIVE_INFINITY

            try {
                assets.open("offline_cities.tsv").bufferedReader(Charsets.UTF_8).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty() || line[0] == '#') continue
                        val t1 = line.indexOf('\t')
                        if (t1 <= 0) continue
                        val t2 = line.indexOf('\t', t1 + 1)
                        if (t2 <= t1 + 1) continue
                        val t3 = line.indexOf('\t', t2 + 1)
                        if (t3 <= t2 + 1) continue
                        val t4 = line.indexOf('\t', t3 + 1)

                        val latVal = line.substring(0, t1).toDoubleOrNull()?.takeIf { it in -90.0..90.0 } ?: continue
                        val lonVal = line.substring(t1 + 1, t2).toDoubleOrNull()?.takeIf { it in -180.0..180.0 } ?: continue
                        val radVal = line.substring(t2 + 1, t3).toDoubleOrNull()?.takeIf { it in 1.0..MAX_RADIUS_KM } ?: continue
                        val nameEnd = if (t4 < 0) line.length else t4
                        val name = line.substring(t3 + 1, nameEnd)
                            .takeIf { it.isNotBlank() && it.length <= 100 && it.none(Char::isISOControl) } ?: continue
                        val display = if (t4 >= 0 && t4 + 1 < line.length) {
                            line.substring(t4 + 1)
                                .takeIf { it.isNotBlank() && it.length <= 120 && it.none(Char::isISOControl) }
                        } else null

                        if (count == capacity) {
                            capacity = capacity + (capacity ushr 1)
                            lat = lat.copyOf(capacity)
                            lon = lon.copyOf(capacity)
                            radiusKm = radiusKm.copyOf(capacity)
                            latCos = latCos.copyOf(capacity)
                            names = names.copyOf(capacity)
                        }
                        val latF = latVal.toFloat()
                        if (count > 0 && latF < prevLat) sorted = false
                        prevLat = latF
                        lat[count] = latF
                        lon[count] = lonVal.toFloat()
                        radiusKm[count] = radVal.toFloat()
                        latCos[count] = cos(Math.toRadians(latVal)).toFloat()
                        names[count] = name
                        if (display != null && display != name) {
                            displayOverrides[count] = display
                        }
                        count++
                    }
                }
            } catch (_: IOException) {
                return CityIndex(FloatArray(0), FloatArray(0), FloatArray(0), FloatArray(0), emptyArray(), HashMap(0))
            }

            if (count == 0) {
                return CityIndex(FloatArray(0), FloatArray(0), FloatArray(0), FloatArray(0), emptyArray(), HashMap(0))
            }
            if (sorted) {
                val finalNames = Array(count) { i -> names[i]!! }
                return CityIndex(
                    lat.copyOf(count),
                    lon.copyOf(count),
                    radiusKm.copyOf(count),
                    latCos.copyOf(count),
                    finalNames,
                    displayOverrides
                )
            }
            val order = Array(count) { it }
            order.sortBy { lat[it] }
            val sortedLat = FloatArray(count)
            val sortedLon = FloatArray(count)
            val sortedRadius = FloatArray(count)
            val sortedCos = FloatArray(count)
            val sortedNames = Array(count) { "" }
            val sortedOverrides = HashMap<Int, String>(displayOverrides.size)
            for (newIdx in 0 until count) {
                val oldIdx = order[newIdx]
                sortedLat[newIdx] = lat[oldIdx]
                sortedLon[newIdx] = lon[oldIdx]
                sortedRadius[newIdx] = radiusKm[oldIdx]
                sortedCos[newIdx] = latCos[oldIdx]
                sortedNames[newIdx] = names[oldIdx]!!
                displayOverrides[oldIdx]?.let { sortedOverrides[newIdx] = it }
            }
            return CityIndex(sortedLat, sortedLon, sortedRadius, sortedCos, sortedNames, sortedOverrides)
        }
    }
}
