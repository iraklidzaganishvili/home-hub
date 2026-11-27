package com.ikohub.claude.viz

import org.json.JSONArray
import org.json.JSONObject

/**
 * ChartSpec → Chart.js 4 config (JSON). Pure; the chart page (`VizPolicy.chartPage`) adds the formatting callbacks
 * from the `meta` member, which it removes before handing the config to Chart.js.
 *
 * Date axes use a plain `linear` scale over epoch ms with our own tick/tooltip labels, so no Chart.js date adapter
 * is needed (Chart.js' `time` scale throws without one, and none is bundled).
 */
internal object ChartJs {
    /** [interactive] = hover/tap tooltips on (full-screen view); false = no events at all (inline card). */
    fun config(spec: ChartSpec, theme: VizTheme, interactive: Boolean): JSONObject {
        val palette = theme.palette
        val pie = spec.type == ChartSpec.Type.pie
        val stack = spec.stacked && (spec.type == ChartSpec.Type.bar || spec.type == ChartSpec.Type.area)
        val kind = spec.x.kind
        val data = JSONObject()
        val datasets = JSONArray()

        if (pie) {
            val s = spec.series[0]
            data.put("labels", JSONArray(s.data.map { pieLabel(it.x) }))
            datasets.put(JSONObject()
                .put("label", s.name)
                .put("data", JSONArray(s.data.map { it.y }))
                .put("backgroundColor", JSONArray(s.data.indices.map { palette[it % palette.size] }))
                .put("borderColor", theme.bg)
                .put("borderWidth", 2))
        } else {
            if (kind == ChartSpec.XKind.category) {
                val labels = LinkedHashSet<String>()
                spec.series.forEach { s -> s.data.forEach { labels += it.x as String } }
                data.put("labels", JSONArray(labels.toList()))
            }
            val dense = spec.series.maxOf { it.data.size } > 60
            for ((i, s) in spec.series.withIndex()) {
                val color = palette[i % palette.size]
                val points = JSONArray()
                for (p in s.data) {
                    val x: Any = when (kind) {
                        ChartSpec.XKind.category -> p.x
                        ChartSpec.XKind.number -> p.x as Double
                        ChartSpec.XKind.date -> spec.axisValue(p.x) as Long
                    }
                    points.put(JSONObject().put("x", x).put("y", p.y))
                }
                val ds = JSONObject().put("label", s.name).put("data", points).put("borderColor", color)
                when (spec.type) {
                    ChartSpec.Type.bar -> ds.put("backgroundColor", color).put("borderWidth", 0).put("borderRadius", 3)
                        .put("maxBarThickness", 48)
                    ChartSpec.Type.line -> ds.put("backgroundColor", color).put("borderWidth", 2)
                        .put("pointRadius", if (dense) 0 else 2).put("tension", 0.2).put("fill", false)
                    ChartSpec.Type.area -> ds.put("backgroundColor", color + "55").put("borderWidth", 2)
                        .put("pointRadius", 0).put("tension", 0.2)
                        .put("fill", if (stack && i > 0) "-1" else "origin")
                    ChartSpec.Type.point -> ds.put("backgroundColor", color).put("pointRadius", if (dense) 2 else 3)
                        .put("showLine", false)
                    ChartSpec.Type.pie -> Unit
                }
                datasets.put(ds)
            }
        }
        data.put("datasets", datasets)

        val plugins = JSONObject()
            .put("title", JSONObject().put("display", spec.title != null).put("text", spec.title ?: "")
                .put("color", theme.fg).put("font", JSONObject().put("size", 13).put("weight", "600"))
                .put("padding", JSONObject().put("top", 0).put("bottom", 6)))
            .put("legend", JSONObject().put("display", pie || spec.series.size > 1).put("position", "bottom")
                .put("labels", JSONObject().put("boxWidth", 10).put("boxHeight", 10).put("color", theme.muted)))
            .put("tooltip", JSONObject().put("enabled", interactive))

        val options = JSONObject()
            .put("responsive", true)
            .put("maintainAspectRatio", false)
            .put("animation", false)
            .put("plugins", plugins)
        if (!interactive) options.put("events", JSONArray())
        if (pie) {
            options.put("cutout", "55%")
        } else {
            options.put("interaction", JSONObject()
                .put("mode", if (kind == ChartSpec.XKind.category) "index" else "nearest")
                .put("axis", "x").put("intersect", false))
            val x = JSONObject()
                .put("type", if (kind == ChartSpec.XKind.category) "category" else "linear")
                .put("stacked", stack)
                .put("grid", JSONObject().put("color", theme.line).put("display", kind != ChartSpec.XKind.category))
                .put("ticks", JSONObject().put("maxRotation", 0).put("autoSkip", true).put("color", theme.muted))
                .put("title", axisTitle(spec.x.label, theme))
            if (kind != ChartSpec.XKind.category && spec.type == ChartSpec.Type.bar) x.put("offset", true)
            val y = JSONObject()
                .put("type", "linear")
                .put("stacked", stack)
                .put("beginAtZero", spec.type == ChartSpec.Type.bar || spec.type == ChartSpec.Type.area)
                .put("grid", JSONObject().put("color", theme.line))
                .put("ticks", JSONObject().put("color", theme.muted))
                .put("title", axisTitle(spec.y?.label, theme))
            spec.y?.min?.let { y.put("min", it) }
            spec.y?.max?.let { y.put("max", it) }
            options.put("scales", JSONObject().put("x", x).put("y", y))
        }

        val dateTime = kind == ChartSpec.XKind.date &&
            spec.series.any { s -> s.data.any { (it.x as? String)?.contains('T') == true } }
        val meta = JSONObject()
            .put("xKind", kind.name)
            .put("unit", spec.y?.unit ?: "")
            .put("dateTime", dateTime)
            .put("pie", pie)
            .put("muted", theme.muted)
            .put("line", theme.line)

        return JSONObject()
            .put("type", when (spec.type) {
                ChartSpec.Type.bar -> "bar"
                ChartSpec.Type.line, ChartSpec.Type.area -> "line"
                ChartSpec.Type.point -> "scatter"
                ChartSpec.Type.pie -> "doughnut"
            })
            .put("data", data)
            .put("options", options)
            .put("meta", meta)
    }

    private fun axisTitle(label: String?, theme: VizTheme) =
        JSONObject().put("display", label != null).put("text", label ?: "").put("color", theme.muted)

    private fun pieLabel(x: Any): String = when (x) {
        is Double -> if (x == Math.floor(x) && Math.abs(x) < 1e15) x.toLong().toString() else x.toString()
        else -> x.toString()
    }
}
