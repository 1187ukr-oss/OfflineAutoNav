package ua.offlineautonav.ui

import org.json.JSONArray
import org.json.JSONObject
import ua.offlineautonav.data.RegionInfo

/**
 * Генератор стилю MapLibre для офлайн-тайлів схеми OpenMapTiles (Planetiler)
 * з локального сервера + шари навігатора (маршрут, «хлібні крихти», ґрунтові треки, камери, позиція).
 */
object MapStyle {
    private data class Pal(
        val bg: String, val water: String, val wood: String, val park: String, val residential: String,
        val building: String, val motorway: String, val trunk: String, val primary: String, val secondary: String,
        val minor: String, val track: String, val casing: String, val label: String, val halo: String, val placeLabel: String
    )

    private val dark = Pal(
        bg = "#151A24", water = "#1B3A55", wood = "#1A2A22", park = "#1C2E24", residential = "#1A1F2A",
        building = "#232A37", motorway = "#4F86C6", trunk = "#5B8FC9", primary = "#5E6B80", secondary = "#4E596B",
        minor = "#3A4354", track = "#8A6D45", casing = "#0E1219", label = "#B8C2D3", halo = "#0E1219", placeLabel = "#E3E9F3"
    )
    private val light = Pal(
        bg = "#EEF0F3", water = "#A9CDEB", wood = "#CFE3C8", park = "#D6EBCF", residential = "#E7E9EE",
        building = "#D9DCE3", motorway = "#F2A65A", trunk = "#F7C46C", primary = "#FFFFFF", secondary = "#FFFFFF",
        minor = "#FFFFFF", track = "#A0794A", casing = "#B9C0CC", label = "#3E4757", halo = "#FFFFFF", placeLabel = "#1E2533"
    )

    fun build(regions: List<RegionInfo>, baseUrl: String, darkTheme: Boolean): String {
        val p = if (darkTheme) dark else light
        val sources = JSONObject()
        val layers = JSONArray()
        layers.put(JSONObject().put("id", "background").put("type", "background").put("paint", JSONObject().put("background-color", p.bg)))

        for (r in regions.filter { it.hasTiles }) {
            val sid = "omt_${r.id}"
            sources.put(
                sid, JSONObject()
                    .put("type", "vector")
                    .put("tiles", JSONArray().put("$baseUrl/tiles/${r.id}/{z}/{x}/{y}.pbf"))
                    .put("minzoom", 0).put("maxzoom", 14)
                    .put("bounds", JSONArray().put(r.bbox[0]).put(r.bbox[1]).put(r.bbox[2]).put(r.bbox[3]))
            )
            fun L(id: String) = "${id}_${r.id}"
            layers.put(fill(L("landcover_wood"), sid, "landcover", p.wood, JSONArray("[\"==\",[\"get\",\"class\"],\"wood\"]")))
            layers.put(fill(L("park"), sid, "park", p.park, null))
            layers.put(fill(L("landuse_res"), sid, "landuse", p.residential, JSONArray("[\"in\",[\"get\",\"class\"],[\"literal\",[\"residential\",\"suburb\",\"neighbourhood\"]]]")))
            layers.put(fill(L("water"), sid, "water", p.water, null))
            layers.put(
                JSONObject().put("id", L("waterway")).put("type", "line").put("source", sid).put("source-layer", "waterway")
                    .put("paint", JSONObject().put("line-color", p.water).put("line-width", 1.5))
            )
            layers.put(fill(L("building"), sid, "building", p.building, null).put("minzoom", 14))
            // Ґрунтові дороги: пунктир
            layers.put(
                JSONObject().put("id", L("road_track")).put("type", "line").put("source", sid).put("source-layer", "transportation")
                    .put("filter", JSONArray("[\"in\",[\"get\",\"class\"],[\"literal\",[\"track\",\"path\"]]]"))
                    .put("minzoom", 11)
                    .put("paint", JSONObject().put("line-color", p.track).put("line-width", 1.6).put("line-dasharray", JSONArray("[2,2]")))
            )
            val roadClasses = listOf(
                Triple("minor", p.minor, listOf("minor", "service")),
                Triple("secondary", p.secondary, listOf("secondary", "tertiary")),
                Triple("primary", p.primary, listOf("primary")),
                Triple("trunk", p.trunk, listOf("trunk")),
                Triple("motorway", p.motorway, listOf("motorway"))
            )
            for ((name, color, classes) in roadClasses) {
                val filter = JSONArray().put("in").put(JSONArray().put("get").put("class")).put(JSONArray().put("literal").put(JSONArray(classes)))
                val w = when (name) {
                    "motorway" -> 3.5; "trunk" -> 3.0; "primary" -> 2.6; "secondary" -> 2.0; else -> 1.2
                }
                layers.put(
                    JSONObject().put("id", L("road_${name}_casing")).put("type", "line").put("source", sid).put("source-layer", "transportation")
                        .put("filter", filter).put("layout", JSONObject().put("line-join", "round").put("line-cap", "round"))
                        .put("paint", JSONObject().put("line-color", p.casing).put("line-width", zoomWidth(w + 1.5)))
                )
                layers.put(
                    JSONObject().put("id", L("road_$name")).put("type", "line").put("source", sid).put("source-layer", "transportation")
                        .put("filter", filter).put("layout", JSONObject().put("line-join", "round").put("line-cap", "round"))
                        .put("paint", JSONObject().put("line-color", color).put("line-width", zoomWidth(w)))
                )
            }
            layers.put(
                JSONObject().put("id", L("road_label")).put("type", "symbol").put("source", sid).put("source-layer", "transportation_name")
                    .put("minzoom", 13)
                    .put(
                        "layout", JSONObject().put("symbol-placement", "line")
                            .put("text-field", JSONArray("[\"coalesce\",[\"get\",\"name:uk\"],[\"get\",\"name\"]]"))
                            .put("text-font", JSONArray().put("Noto Sans Regular")).put("text-size", 12)
                    )
                    .put("paint", JSONObject().put("text-color", p.label).put("text-halo-color", p.halo).put("text-halo-width", 1.5))
            )
            layers.put(
                JSONObject().put("id", L("place_label")).put("type", "symbol").put("source", sid).put("source-layer", "place")
                    .put("filter", JSONArray("[\"in\",[\"get\",\"class\"],[\"literal\",[\"city\",\"town\",\"village\",\"hamlet\",\"suburb\"]]]"))
                    .put(
                        "layout", JSONObject()
                            .put("text-field", JSONArray("[\"coalesce\",[\"get\",\"name:uk\"],[\"get\",\"name\"]]"))
                            .put("text-font", JSONArray().put("Noto Sans Bold"))
                            .put("text-size", JSONArray("[\"match\",[\"get\",\"class\"],\"city\",17,\"town\",14,12]"))
                    )
                    .put("paint", JSONObject().put("text-color", p.placeLabel).put("text-halo-color", p.halo).put("text-halo-width", 2))
            )
        }

        // ---- Шари навігатора (GeoJSON, оновлюються в реальному часі) ----
        for (id in listOf("learned_tracks", "route", "trail", "cameras", "position")) {
            sources.put(id, JSONObject().put("type", "geojson").put("data", JSONObject().put("type", "FeatureCollection").put("features", JSONArray())))
        }
        layers.put(
            JSONObject().put("id", "learned_tracks").put("type", "line").put("source", "learned_tracks")
                .put("paint", JSONObject().put("line-color", "#D4A35A").put("line-width", 3).put("line-dasharray", JSONArray("[1.5,1.2]")).put("line-opacity", 0.85))
        )
        layers.put(
            JSONObject().put("id", "route_casing").put("type", "line").put("source", "route")
                .put("layout", JSONObject().put("line-join", "round").put("line-cap", "round"))
                .put("paint", JSONObject().put("line-color", "#0B2A55").put("line-width", 10))
        )
        layers.put(
            JSONObject().put("id", "route").put("type", "line").put("source", "route")
                .put("layout", JSONObject().put("line-join", "round").put("line-cap", "round"))
                .put("paint", JSONObject().put("line-color", "#3D9BFF").put("line-width", 6))
        )
        layers.put(
            JSONObject().put("id", "trail").put("type", "line").put("source", "trail")
                .put("layout", JSONObject().put("line-join", "round").put("line-cap", "round"))
                .put("paint", JSONObject().put("line-color", "#1DE9B6").put("line-width", 5))
        )
        layers.put(
            JSONObject().put("id", "trail_arrows").put("type", "symbol").put("source", "trail")
                .put(
                    "layout", JSONObject().put("symbol-placement", "line").put("symbol-spacing", 60)
                        .put("text-field", "▶").put("text-font", JSONArray().put("Noto Sans Regular")).put("text-size", 14)
                        .put("text-keep-upright", false)
                )
                .put("paint", JSONObject().put("text-color", "#0B3D33"))
        )
        layers.put(
            JSONObject().put("id", "cameras").put("type", "circle").put("source", "cameras")
                .put(
                    "paint", JSONObject()
                        .put("circle-radius", 8)
                        .put("circle-color", JSONArray("[\"match\",[\"get\",\"kind\"],\"CCTV\",\"#90A4AE\",\"#FF3D3D\"]"))
                        .put("circle-stroke-color", "#FFFFFF").put("circle-stroke-width", 2)
                )
        )
        layers.put(
            JSONObject().put("id", "cameras_label").put("type", "symbol").put("source", "cameras")
                .put(
                    "layout", JSONObject().put("text-field", JSONArray("[\"get\",\"label\"]"))
                        .put("text-font", JSONArray().put("Noto Sans Bold")).put("text-size", 12).put("text-offset", JSONArray("[0,1.4]"))
                )
                .put("paint", JSONObject().put("text-color", if (darkTheme) "#FFFFFF" else "#000000").put("text-halo-color", p.halo).put("text-halo-width", 1.5))
        )
        layers.put(
            JSONObject().put("id", "position_halo").put("type", "circle").put("source", "position")
                .put("paint", JSONObject().put("circle-radius", 22).put("circle-color", "#00E5FF").put("circle-opacity", 0.18))
        )
        layers.put(
            JSONObject().put("id", "position").put("type", "circle").put("source", "position")
                .put("paint", JSONObject().put("circle-radius", 11).put("circle-color", "#1E88E5").put("circle-stroke-color", "#FFFFFF").put("circle-stroke-width", 3))
        )
        layers.put(
            JSONObject().put("id", "position_arrow").put("type", "symbol").put("source", "position")
                .put(
                    "layout", JSONObject().put("text-field", "▲").put("text-font", JSONArray().put("Noto Sans Bold")).put("text-size", 14)
                        .put("text-rotate", JSONArray("[\"get\",\"bearing\"]")).put("text-rotation-alignment", "map")
                        .put("text-allow-overlap", true).put("text-ignore-placement", true)
                )
                .put("paint", JSONObject().put("text-color", "#FFFFFF"))
        )

        return JSONObject()
            .put("version", 8)
            .put("name", "OfflineAutoNav")
            .put("glyphs", "$baseUrl/fonts/{fontstack}/{range}.pbf")
            .put("sources", sources)
            .put("layers", layers)
            .toString()
    }

    private fun fill(id: String, source: String, layer: String, color: String, filter: JSONArray?): JSONObject {
        val o = JSONObject().put("id", id).put("type", "fill").put("source", source).put("source-layer", layer)
            .put("paint", JSONObject().put("fill-color", color))
        if (filter != null) o.put("filter", filter)
        return o
    }

    private fun zoomWidth(base: Double): JSONArray =
        JSONArray("[\"interpolate\",[\"exponential\",1.5],[\"zoom\"],8,${base * 0.4},14,${base * 2.0},18,${base * 6.0}]")
}
