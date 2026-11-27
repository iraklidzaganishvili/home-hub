package com.ikohub.claude.viz

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * The ` ```chart ` fence model: one JSON object (ChartSpec), same schema, limits and error texts as the reference app
 * (the reference app's UI kit `ClaudeVisuals.swift`, guide VISUALS section). Pure: no Android types, unit-tested on the JVM.
 */
internal data class ChartSpec(
    val type: Type,
    val title: String? = null,
    val interactive: Boolean = false,
    val x: XAxis,
    val y: YAxis? = null,
    val series: List<Series>,
    val stacked: Boolean = false,
    /** Whole height from the JSON, clamped 120..640; null when the spec has none. */
    val height: Int? = null,
) {
    enum class Type { bar, line, area, point, pie }
    enum class XKind { category, number, date }

    data class XAxis(val label: String? = null, val kind: XKind)
    data class YAxis(val label: String? = null, val unit: String? = null, val min: Double? = null, val max: Double? = null)

    /** One `[x, y]` pair: x is a String (category / ISO date) or a Double (number axis). */
    data class Point(val x: Any, val y: Double)
    data class Series(val name: String, val data: List<Point>)

    /** Validation failures, with the reference app's texts (shown under the code-block fallback). */
    enum class Error(val note: String) {
        SeriesCount("Use one to eight chart series."),
        NoData("The chart needs at least one data point."),
        PointsPerSeries("A chart series can contain up to 500 points."),
        TotalPoints("A chart can contain up to 2,000 points in total."),
        StringTooLong("Chart strings can contain up to 80 characters and 320 UTF-8 bytes."),
        NonFiniteNumber("Chart numbers must be finite."),
        InvalidXValue("The chart x values must match the axis kind. Dates must use ISO 8601."),
        InvalidYDomain("The y-axis minimum must be less than the maximum."),
        InvalidPie("A pie chart needs one series of nonnegative values with a positive, finite total."),
        MismatchedStackedX("Stacked chart series must have matching x values in the same order."),
    }

    /** Null when valid. Same order of checks as iOS `ChartSpec.validate()`. */
    fun validate(): Error? {
        if (series.size !in 1..8) return Error.SeriesCount
        if (series.any { it.data.size > 500 }) return Error.PointsPerSeries
        val pointCount = series.sumOf { it.data.size }
        if (pointCount == 0) return Error.NoData
        if (pointCount > 2000) return Error.TotalPoints
        val labels = listOfNotNull(title, x.label, y?.label, y?.unit) + series.map { it.name }
        if (!labels.all(::stringFits)) return Error.StringTooLong
        if (!listOfNotNull(y?.min, y?.max).all { it.isFinite() }) return Error.NonFiniteNumber
        val lo = y?.min
        val hi = y?.max
        if (lo != null && hi != null && lo >= hi) return Error.InvalidYDomain
        var firstX: List<Any> = emptyList()
        for ((i, s) in series.withIndex()) {
            val xs = ArrayList<Any>()
            for (p in s.data) {
                if (!p.y.isFinite()) return Error.NonFiniteNumber
                val px = p.x
                if (px is Double && !px.isFinite()) return Error.NonFiniteNumber
                if (px is String && !stringFits(px)) return Error.StringTooLong
                val v = axisValue(px) ?: return Error.InvalidXValue
                if (stacked) xs += v
            }
            if (i == 0) firstX = xs else if (xs != firstX) return Error.MismatchedStackedX
        }
        if (type == Type.pie) {
            if (series.size != 1 || series[0].data.any { it.y < 0 }) return Error.InvalidPie
            val sum = series[0].data.sumOf { it.y }
            if (!sum.isFinite() || sum <= 0) return Error.InvalidPie
        }
        return null
    }

    /** Typed x for the axis kind: String (category), Double (number), Long epoch ms (date); null = wrong kind. */
    fun axisValue(value: Any): Any? = when (x.kind) {
        XKind.category -> value as? String
        XKind.number -> value as? Double
        XKind.date -> (value as? String)?.let(::isoDateMillis)
    }

    companion object {
        const val DEFAULT_HEIGHT = 240
        const val MAX_SOURCE_BYTES = 256 * 1024

        /** Parse result: a valid spec, or the note for the code-block fallback. */
        sealed interface Parsed {
            data class Ok(val spec: ChartSpec) : Parsed
            data class Invalid(val note: String, val height: Int? = null) : Parsed
        }

        const val FORMAT_NOTE = "The chart JSON does not match the chart format."

        fun parse(source: String): Parsed {
            if (source.toByteArray(Charsets.UTF_8).size > MAX_SOURCE_BYTES) return Parsed.Invalid(VizPolicy.TOO_BIG_NOTE)
            if (source.isBlank()) return Parsed.Invalid(VizPolicy.EMPTY_NOTE)
            val spec = try { decode(source) } catch (e: Exception) { null } ?: return Parsed.Invalid(FORMAT_NOTE)
            val error = spec.validate() ?: return Parsed.Ok(spec)
            return Parsed.Invalid(error.note, spec.height)
        }

        private class Bad : Exception()

        private fun bad(): Nothing = throw Bad()

        /** Strict-ish decode mirroring Swift's Codable: required keys, exact types, `[x, y]` pairs. */
        private fun decode(source: String): ChartSpec {
            val tokener = JSONTokener(source)
            val root = tokener.nextValue() as? JSONObject ?: bad()
            if (tokener.nextClean() != 0.toChar()) bad()
            val type = enumOf<Type>(root.get("type"))
            val xObj = root.get("x") as? JSONObject ?: bad()
            val xAxis = XAxis(optString(xObj, "label"), enumOf(xObj.get("kind")))
            val yAxis = when (val yv = opt(root, "y")) {
                null -> null
                is JSONObject -> YAxis(optString(yv, "label"), optString(yv, "unit"), optNumber(yv, "min"), optNumber(yv, "max"))
                else -> bad()
            }
            val seriesArr = root.get("series") as? JSONArray ?: bad()
            val series = (0 until seriesArr.length()).map { i ->
                val s = seriesArr.get(i) as? JSONObject ?: bad()
                val name = s.get("name") as? String ?: bad()
                val data = s.get("data") as? JSONArray ?: bad()
                Series(name, (0 until data.length()).map { j ->
                    val pair = data.get(j) as? JSONArray ?: bad()
                    if (pair.length() != 2) bad()
                    val px: Any = when (val raw = pair.get(0)) {
                        is String -> raw
                        is Number -> raw.toDouble()
                        else -> bad()
                    }
                    Point(px, number(pair.get(1)))
                })
            }
            val height = opt(root, "height")?.let { normalizedHeight(number(it)) ?: bad() }
            return ChartSpec(
                type = type,
                title = optString(root, "title"),
                interactive = optBool(root, "interactive"),
                x = xAxis,
                y = yAxis,
                series = series,
                stacked = optBool(root, "stacked"),
                height = height,
            )
        }

        private fun opt(o: JSONObject, key: String): Any? = if (!o.has(key) || o.isNull(key)) null else o.get(key)
        private fun optString(o: JSONObject, key: String): String? = opt(o, key)?.let { it as? String ?: bad() }
        private fun optNumber(o: JSONObject, key: String): Double? = opt(o, key)?.let(::number)
        private fun optBool(o: JSONObject, key: String): Boolean = opt(o, key)?.let { it as? Boolean ?: bad() } ?: false
        private fun number(v: Any): Double = (v as? Number)?.toDouble() ?: bad()
        private inline fun <reified E : Enum<E>> enumOf(v: Any): E {
            val s = v as? String ?: bad()
            return enumValues<E>().firstOrNull { it.name == s } ?: bad()
        }

        private fun normalizedHeight(h: Double): Int? {
            if (!h.isFinite() || h != Math.floor(h)) return null
            return VizPolicy.clampHeight(h.coerceIn(-1e6, 1e6).toInt())
        }

        fun stringFits(s: String): Boolean =
            s.toByteArray(Charsets.UTF_8).size <= 320 && s.codePointCount(0, s.length) <= 80

        private val isoRegex = Regex(
            "([0-9]{4}-[0-9]{2}-[0-9]{2})(?:T([01][0-9]|2[0-3]):([0-5][0-9])(?::([0-5][0-9])(\\.[0-9]+)?)?" +
                "(Z|[+-](?:[01][0-9]|2[0-3])(?::?[0-5][0-9])?)?)?"
        )

        /** ISO 8601 date or datetime → epoch ms. Date-only and zone-free values are UTC (iOS `iso8601Date`). */
        fun isoDateMillis(value: String): Long? {
            val m = isoRegex.matchEntire(value) ?: return null
            val day = try {
                LocalDate.parse(m.groupValues[1], DateTimeFormatter.ISO_LOCAL_DATE)
            } catch (e: Exception) {
                return null
            }
            val dayMs = day.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()
            val hour = m.groups[2]?.value ?: return dayMs
            val minute = m.groups[3]!!.value.toLong()
            val second = m.groups[4]?.value?.toLong() ?: 0L
            val fraction = m.groups[5]?.value?.let { ("0$it").toDouble() } ?: 0.0
            val zone = m.groups[6]?.value?.replace(":", "") ?: "Z"
            val offsetMin = if (zone == "Z") 0L else {
                val sign = if (zone[0] == '-') -1 else 1
                val hh = zone.substring(1, 3).toLong()
                val mm = if (zone.length >= 5) zone.substring(3, 5).toLong() else 0L
                sign * (hh * 60 + mm)
            }
            val local = dayMs + ((hour.toLong() * 60 + minute) * 60 + second) * 1000 + Math.round(fraction * 1000)
            return local - offsetMin * 60_000
        }
    }
}
