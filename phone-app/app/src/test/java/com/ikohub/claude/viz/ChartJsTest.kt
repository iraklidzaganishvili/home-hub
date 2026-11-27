package com.ikohub.claude.viz

import com.ikohub.claude.viz.ChartSpec.Companion.Parsed
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChartJsTest {
    private val theme = VizTheme.warm

    private fun cfg(src: String, interactive: Boolean = false): JSONObject {
        val spec = (ChartSpec.parse(src) as Parsed.Ok).spec
        // Round-trip through text: what the page actually parses.
        return JSONObject(ChartJs.config(spec, theme, interactive).toString())
    }

    @Test fun barCategory() {
        val c = cfg("""{"type":"bar","title":"Orders","x":{"label":"Day","kind":"category"},"y":{"label":"Orders","unit":"%"},"series":[{"name":"A","data":[["Mon",3],["Tue",5]]},{"name":"B","data":[["Tue",1],["Wed",2]]}]}""")
        assertEquals("bar", c.getString("type"))
        assertEquals(listOf("Mon", "Tue", "Wed"), c.getJSONObject("data").getJSONArray("labels").items())
        val ds = c.getJSONObject("data").getJSONArray("datasets")
        assertEquals(2, ds.length())
        assertEquals("A", ds.getJSONObject(0).getString("label"))
        assertEquals(theme.accent, ds.getJSONObject(0).getString("borderColor"))
        assertEquals(VizTheme.PALETTE_REST[0], ds.getJSONObject(1).getString("backgroundColor"))
        val p0 = ds.getJSONObject(0).getJSONArray("data").getJSONObject(0)
        assertEquals("Mon", p0.getString("x"))
        assertEquals(3.0, p0.getDouble("y"), 0.0)
        val o = c.getJSONObject("options")
        assertEquals("Orders", o.getJSONObject("plugins").getJSONObject("title").getString("text"))
        assertTrue(o.getJSONObject("plugins").getJSONObject("title").getBoolean("display"))
        assertTrue(o.getJSONObject("plugins").getJSONObject("legend").getBoolean("display"))
        assertEquals("category", o.getJSONObject("scales").getJSONObject("x").getString("type"))
        assertEquals("Day", o.getJSONObject("scales").getJSONObject("x").getJSONObject("title").getString("text"))
        assertEquals("Orders", o.getJSONObject("scales").getJSONObject("y").getJSONObject("title").getString("text"))
        assertTrue(o.getJSONObject("scales").getJSONObject("y").getBoolean("beginAtZero"))
        assertEquals("%", c.getJSONObject("meta").getString("unit"))
        assertFalse(o.getBoolean("animation"))
        assertFalse(o.getBoolean("maintainAspectRatio"))
    }

    @Test fun staticHasNoEventsInteractiveHasTooltips() {
        val src = """{"type":"line","interactive":true,"x":{"kind":"number"},"series":[{"name":"A","data":[[1,2],[2,3]]}]}"""
        val s = cfg(src, interactive = false).getJSONObject("options")
        assertEquals(0, s.getJSONArray("events").length())
        assertFalse(s.getJSONObject("plugins").getJSONObject("tooltip").getBoolean("enabled"))
        val i = cfg(src, interactive = true).getJSONObject("options")
        assertFalse(i.has("events"))
        assertTrue(i.getJSONObject("plugins").getJSONObject("tooltip").getBoolean("enabled"))
        assertEquals("nearest", i.getJSONObject("interaction").getString("mode"))
        // One series: no legend, no title.
        assertFalse(s.getJSONObject("plugins").getJSONObject("legend").getBoolean("display"))
        assertFalse(s.getJSONObject("plugins").getJSONObject("title").getBoolean("display"))
    }

    @Test fun dateAxisIsLinearEpochMs() {
        val c = cfg("""{"type":"line","x":{"kind":"date"},"series":[{"name":"T","data":[["2025-01-01",20],["2025-01-02T06:00Z",45]]}]}""")
        val x = c.getJSONObject("options").getJSONObject("scales").getJSONObject("x")
        assertEquals("linear", x.getString("type"))
        val d = c.getJSONObject("data").getJSONArray("datasets").getJSONObject(0).getJSONArray("data")
        assertEquals(1735689600000L, d.getJSONObject(0).getLong("x"))
        assertEquals(1735689600000L + 86_400_000L + 21_600_000L, d.getJSONObject(1).getLong("x"))
        assertEquals("date", c.getJSONObject("meta").getString("xKind"))
        assertTrue(c.getJSONObject("meta").getBoolean("dateTime"))
        assertFalse(c.getJSONObject("data").has("labels"))
        assertFalse(c.toString().contains("\"time\""))
    }

    @Test fun areaStackedFillsBetween() {
        val c = cfg("""{"type":"area","stacked":true,"x":{"kind":"number"},"y":{"min":0,"max":10},"series":[{"name":"a","data":[[1,1],[2,2]]},{"name":"b","data":[[1,3],[2,4]]}]}""")
        assertEquals("line", c.getString("type"))
        val ds = c.getJSONObject("data").getJSONArray("datasets")
        assertEquals("origin", ds.getJSONObject(0).getString("fill"))
        assertEquals("-1", ds.getJSONObject(1).getString("fill"))
        val scales = c.getJSONObject("options").getJSONObject("scales")
        assertTrue(scales.getJSONObject("x").getBoolean("stacked"))
        assertTrue(scales.getJSONObject("y").getBoolean("stacked"))
        assertEquals(0.0, scales.getJSONObject("y").getDouble("min"), 0.0)
        assertEquals(10.0, scales.getJSONObject("y").getDouble("max"), 0.0)
    }

    @Test fun stackedLineDoesNotStack() {
        val c = cfg("""{"type":"line","stacked":true,"x":{"kind":"number"},"series":[{"name":"a","data":[[1,1]]},{"name":"b","data":[[1,3]]}]}""")
        assertFalse(c.getJSONObject("options").getJSONObject("scales").getJSONObject("y").getBoolean("stacked"))
    }

    @Test fun pointIsScatter() {
        val c = cfg("""{"type":"point","x":{"kind":"number"},"series":[{"name":"a","data":[[1,1],[2.5,3]]}]}""")
        assertEquals("scatter", c.getString("type"))
        assertFalse(c.getJSONObject("data").getJSONArray("datasets").getJSONObject(0).getBoolean("showLine"))
    }

    @Test fun pieIsDoughnut() {
        val c = cfg("""{"type":"pie","x":{"kind":"category"},"series":[{"name":"Share","data":[["A",1],["B",3]]}]}""")
        assertEquals("doughnut", c.getString("type"))
        assertEquals(listOf("A", "B"), c.getJSONObject("data").getJSONArray("labels").items())
        val ds = c.getJSONObject("data").getJSONArray("datasets").getJSONObject(0)
        assertEquals(listOf(1, 3), ds.getJSONArray("data").items().map { (it as Number).toInt() })
        assertEquals(listOf(theme.accent, VizTheme.PALETTE_REST[0]), ds.getJSONArray("backgroundColor").items())
        assertFalse(c.getJSONObject("options").has("scales"))
        assertTrue(c.getJSONObject("meta").getBoolean("pie"))
        assertTrue(c.getJSONObject("options").getJSONObject("plugins").getJSONObject("legend").getBoolean("display"))
    }

    @Test fun modelStringsStayData() {
        // A hostile series name is JSON data and can't close the config <script> element.
        val c = ChartJs.config((ChartSpec.parse("""{"type":"bar","x":{"kind":"category"},"series":[{"name":"</script><script>alert(1)</script>","data":[["x",1]]}]}""") as Parsed.Ok).spec, theme, false)
        val page = VizPolicy.chartPage(c.toString(), theme)
        val dataStart = page.indexOf("id=\"cfg\">")
        val dataEnd = page.indexOf("</script>", dataStart)
        assertFalse(page.substring(dataStart, dataEnd).contains("<"))
        assertTrue(page.substring(dataStart, dataEnd).contains("\\u003c"))
    }
}

private fun JSONArray.items(): List<Any> = (0 until length()).map { get(it) }
