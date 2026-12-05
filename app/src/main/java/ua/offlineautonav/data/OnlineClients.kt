package ua.offlineautonav.data

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/** Клієнт Overpass API для дельта-оновлення камер у межах регіону. */
object OverpassClient {
    private val endpoints = listOf(
        "https://overpass-api.de/api/interpreter",
        "https://overpass.kumi.systems/api/interpreter"
    )

    /** bbox: minLon, minLat, maxLon, maxLat. */
    fun fetchCameras(bbox: DoubleArray): List<SyncedCamera> {
        val b = "${bbox[1]},${bbox[0]},${bbox[3]},${bbox[2]}"
        val q = """
            [out:json][timeout:120];
            (
              node["highway"="speed_camera"]($b);
              node["enforcement"="maxspeed"]($b);
              node["man_made"="surveillance"]($b);
              node["highway"="traffic_signals"]["enforcement"="traffic_signals"]($b);
            );
            out body;
        """.trimIndent()
        var lastError: Throwable? = null
        for (ep in endpoints) {
            try {
                val text = RegionRepository.httpGet("$ep?data=" + URLEncoder.encode(q, "UTF-8"), 150_000)
                return parse(JSONObject(text).getJSONArray("elements"))
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw lastError ?: IllegalStateException("Overpass недоступний")
    }

    private fun parse(arr: JSONArray): List<SyncedCamera> {
        val out = ArrayList<SyncedCamera>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            if (o.optString("type") != "node") continue
            val tags = o.optJSONObject("tags") ?: JSONObject()
            val kind = when {
                tags.optString("highway") == "speed_camera" || tags.optString("enforcement") == "maxspeed" -> "speed"
                tags.optString("enforcement") == "traffic_signals" -> "redlight"
                else -> "cctv"
            }
            val maxspeed = tags.optString("maxspeed").filter { it.isDigit() }.toIntOrNull()
            val dir = tags.optString("direction").toDoubleOrNull()
                ?: tags.optString("camera:direction").toDoubleOrNull()
            out.add(SyncedCamera(o.getLong("id"), o.getDouble("lat"), o.getDouble("lon"), kind, maxspeed, dir))
        }
        return out
    }
}

/** Онлайн-пошук Nominatim (лише коли є інтернет; основний пошук — офлайн FTS5). */
object NominatimClient {
    fun search(query: String, limit: Int = 15): List<Place> {
        val url = "https://nominatim.openstreetmap.org/search?format=jsonv2&accept-language=uk&limit=$limit&q=" +
            URLEncoder.encode(query, "UTF-8")
        val arr = JSONArray(RegionRepository.httpGet(url, 20_000))
        val out = ArrayList<Place>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out.add(
                Place(
                    id = o.optLong("place_id"),
                    name = o.optString("name").ifBlank { o.optString("display_name").substringBefore(',') },
                    nameLatin = null,
                    kind = o.optString("type", "place"),
                    lat = o.getString("lat").toDouble(),
                    lon = o.getString("lon").toDouble(),
                    addr = o.optString("display_name"),
                    settlement = null
                )
            )
        }
        return out
    }
}
