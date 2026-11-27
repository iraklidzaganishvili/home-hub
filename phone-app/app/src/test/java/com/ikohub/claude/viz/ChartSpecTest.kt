package com.ikohub.claude.viz

import com.ikohub.claude.viz.ChartSpec.Companion.Parsed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Validation vectors mirror the reference app's UI kit `ChartSpec.validate()` (same limits, same notes). */
class ChartSpecTest {
    private fun ok(src: String): ChartSpec {
        val p = ChartSpec.parse(src)
        assertTrue("expected ok, got $p", p is Parsed.Ok)
        return (p as Parsed.Ok).spec
    }

    private fun note(src: String): String {
        val p = ChartSpec.parse(src)
        assertTrue("expected invalid, got $p", p is Parsed.Invalid)
        return (p as Parsed.Invalid).note
    }

    private fun series(n: Int, points: Int, prefix: String = "s") = (0 until n).joinToString(",") { i ->
        """{"name":"$prefix$i","data":[${(0 until points).joinToString(",") { "[$it,$it]" }}]}"""
    }

    @Test fun guideExamplesParse() {
        val bar = ok("""{"type":"bar","title":"Orders","x":{"label":"Day","kind":"category"},"y":{"label":"Orders"},"series":[{"name":"Orders","data":[["Mon",3],["Tue",5]]}]}""")
        assertEquals(ChartSpec.Type.bar, bar.type)
        assertEquals("Orders", bar.title)
        assertEquals(listOf(ChartSpec.Point("Mon", 3.0), ChartSpec.Point("Tue", 5.0)), bar.series[0].data)
        assertEquals(false, bar.interactive)
        assertNull(bar.height)
        val line = ok("""{"type":"line","title":"Completion","interactive":true,"x":{"label":"Day","kind":"date"},"y":{"label":"Completion","unit":"%"},"series":[{"name":"Total","data":[["2025-01-01",20],["2025-01-02",45]]}]}""")
        assertTrue(line.interactive)
        assertEquals("%", line.y?.unit)
    }

    @Test fun seriesCount() {
        assertEquals(ChartSpec.Error.SeriesCount.note, note("""{"type":"line","x":{"kind":"number"},"series":[]}"""))
        assertEquals(ChartSpec.Error.SeriesCount.note, note("""{"type":"line","x":{"kind":"number"},"series":[${series(9, 1)}]}"""))
        ok("""{"type":"line","x":{"kind":"number"},"series":[${series(8, 1)}]}""")
    }

    @Test fun pointLimits() {
        ok("""{"type":"line","x":{"kind":"number"},"series":[${series(1, 500)}]}""")
        assertEquals(ChartSpec.Error.PointsPerSeries.note, note("""{"type":"line","x":{"kind":"number"},"series":[${series(1, 501)}]}"""))
        ok("""{"type":"line","x":{"kind":"number"},"series":[${series(4, 500)}]}""")
        assertEquals(ChartSpec.Error.TotalPoints.note, note("""{"type":"line","x":{"kind":"number"},"series":[${series(5, 401)}]}"""))
        assertEquals(ChartSpec.Error.NoData.note, note("""{"type":"line","x":{"kind":"number"},"series":[{"name":"a","data":[]}]}"""))
    }

    @Test fun stringLimits() {
        val s80 = "a".repeat(80)
        ok("""{"type":"bar","title":"$s80","x":{"kind":"category"},"series":[{"name":"a","data":[["$s80",1]]}]}""")
        assertEquals(ChartSpec.Error.StringTooLong.note, note("""{"type":"bar","title":"${s80}b","x":{"kind":"category"},"series":[{"name":"a","data":[["x",1]]}]}"""))
        assertEquals(ChartSpec.Error.StringTooLong.note, note("""{"type":"bar","x":{"kind":"category"},"series":[{"name":"a","data":[["${s80}b",1]]}]}"""))
        assertEquals(ChartSpec.Error.StringTooLong.note, note("""{"type":"bar","x":{"kind":"category"},"y":{"unit":"${s80}b"},"series":[{"name":"a","data":[["x",1]]}]}"""))
        // 80 emoji = 80 code points but 320 bytes: fits; 81 doesn't.
        val e80 = "😀".repeat(80)
        ok("""{"type":"bar","x":{"kind":"category"},"series":[{"name":"$e80","data":[["x",1]]}]}""")
        assertEquals(ChartSpec.Error.StringTooLong.note, note("""{"type":"bar","x":{"kind":"category"},"series":[{"name":"${e80}😀","data":[["x",1]]}]}"""))
    }

    @Test fun yDomain() {
        ok("""{"type":"line","x":{"kind":"number"},"y":{"min":0,"max":100},"series":[${series(1, 2)}]}""")
        assertEquals(ChartSpec.Error.InvalidYDomain.note, note("""{"type":"line","x":{"kind":"number"},"y":{"min":5,"max":5},"series":[${series(1, 2)}]}"""))
        assertEquals(ChartSpec.Error.InvalidYDomain.note, note("""{"type":"line","x":{"kind":"number"},"y":{"min":9,"max":1},"series":[${series(1, 2)}]}"""))
        assertEquals(ChartSpec.Error.NonFiniteNumber.note, note("""{"type":"line","x":{"kind":"number"},"y":{"max":1e400},"series":[${series(1, 2)}]}"""))
        assertEquals(ChartSpec.Error.NonFiniteNumber.note, note("""{"type":"line","x":{"kind":"number"},"series":[{"name":"a","data":[[1,1e999]]}]}"""))
    }

    @Test fun xKinds() {
        assertEquals(ChartSpec.Error.InvalidXValue.note, note("""{"type":"bar","x":{"kind":"category"},"series":[{"name":"a","data":[[1,1]]}]}"""))
        assertEquals(ChartSpec.Error.InvalidXValue.note, note("""{"type":"line","x":{"kind":"number"},"series":[{"name":"a","data":[["1",1]]}]}"""))
        assertEquals(ChartSpec.Error.InvalidXValue.note, note("""{"type":"line","x":{"kind":"date"},"series":[{"name":"a","data":[["2025-02-30",1]]}]}"""))
        assertEquals(ChartSpec.Error.InvalidXValue.note, note("""{"type":"line","x":{"kind":"date"},"series":[{"name":"a","data":[["Jan 3",1]]}]}"""))
        assertEquals(ChartSpec.Error.InvalidXValue.note, note("""{"type":"line","x":{"kind":"date"},"series":[{"name":"a","data":[[1700000000,1]]}]}"""))
        ok("""{"type":"line","x":{"kind":"date"},"series":[{"name":"a","data":[["2024-02-29",1],["2025-01-02T10:30",2],["2025-01-02T10:30:15.5Z",3],["2025-01-02T10:30+05:30",4]]}]}""")
    }

    @Test fun isoDates() {
        assertEquals(1735689600000L, ChartSpec.isoDateMillis("2025-01-01"))
        assertEquals(1735689600000L + 37_800_000L, ChartSpec.isoDateMillis("2025-01-01T10:30"))
        assertEquals(1735689600000L + 37_815_500L, ChartSpec.isoDateMillis("2025-01-01T10:30:15.5Z"))
        assertEquals(1735689600000L + 37_800_000L - 19_800_000L, ChartSpec.isoDateMillis("2025-01-01T10:30+05:30"))
        assertEquals(1735689600000L + 37_800_000L - 19_800_000L, ChartSpec.isoDateMillis("2025-01-01T10:30+0530"))
        assertEquals(1735689600000L + 37_800_000L + 3_600_000L, ChartSpec.isoDateMillis("2025-01-01T10:30-01"))
        assertNull(ChartSpec.isoDateMillis("2025-13-01"))
        assertNull(ChartSpec.isoDateMillis("2025-01-01T24:00"))
        assertNull(ChartSpec.isoDateMillis("2025-01-01 10:30"))
        assertNull(ChartSpec.isoDateMillis("2025-1-1"))
        assertNull(ChartSpec.isoDateMillis("2023-02-29"))
    }

    @Test fun pieRules() {
        ok("""{"type":"pie","x":{"kind":"category"},"series":[{"name":"a","data":[["x",1],["y",0]]}]}""")
        assertEquals(ChartSpec.Error.InvalidPie.note, note("""{"type":"pie","x":{"kind":"category"},"series":[{"name":"a","data":[["x",1]]},{"name":"b","data":[["x",1]]}]}"""))
        assertEquals(ChartSpec.Error.InvalidPie.note, note("""{"type":"pie","x":{"kind":"category"},"series":[{"name":"a","data":[["x",2],["y",-1]]}]}"""))
        assertEquals(ChartSpec.Error.InvalidPie.note, note("""{"type":"pie","x":{"kind":"category"},"series":[{"name":"a","data":[["x",0],["y",0]]}]}"""))
        assertEquals(ChartSpec.Error.InvalidPie.note, note("""{"type":"pie","x":{"kind":"category"},"series":[{"name":"a","data":[["x",1.7e308],["y",1.7e308]]}]}"""))
    }

    @Test fun stackedRules() {
        val a = """{"name":"a","data":[["Mon",1],["Tue",2]]}"""
        ok("""{"type":"bar","stacked":true,"x":{"kind":"category"},"series":[$a,{"name":"b","data":[["Mon",3],["Tue",4]]}]}""")
        assertEquals(ChartSpec.Error.MismatchedStackedX.note,
            note("""{"type":"bar","stacked":true,"x":{"kind":"category"},"series":[$a,{"name":"b","data":[["Tue",3],["Mon",4]]}]}"""))
        assertEquals(ChartSpec.Error.MismatchedStackedX.note,
            note("""{"type":"area","stacked":true,"x":{"kind":"category"},"series":[$a,{"name":"b","data":[["Mon",3]]}]}"""))
        // Not stacked: different x values are fine.
        ok("""{"type":"bar","x":{"kind":"category"},"series":[$a,{"name":"b","data":[["Wed",3]]}]}""")
        // Dates compare as instants: same moment, different spelling.
        ok("""{"type":"area","stacked":true,"x":{"kind":"date"},"series":[{"name":"a","data":[["2025-01-01",1]]},{"name":"b","data":[["2025-01-01T00:00Z",2]]}]}""")
    }

    @Test fun formatErrors() {
        val f = ChartSpec.FORMAT_NOTE
        assertEquals(f, note("""not json"""))
        assertEquals(f, note("""[1,2]"""))
        assertEquals(f, note("""{"type":"donut","x":{"kind":"category"},"series":[{"name":"a","data":[["x",1]]}]}"""))
        assertEquals(f, note("""{"type":"bar","series":[{"name":"a","data":[["x",1]]}]}"""))
        assertEquals(f, note("""{"type":"bar","x":{"kind":"category"}}"""))
        assertEquals(f, note("""{"type":"bar","x":{"kind":"category"},"series":[{"name":"a","data":[["x",1,2]]}]}"""))
        assertEquals(f, note("""{"type":"bar","x":{"kind":"category"},"series":[{"name":"a","data":[["x","1"]]}]}"""))
        assertEquals(f, note("""{"type":"bar","x":{"kind":"category"},"series":[{"name":"a","data":[[true,1]]}]}"""))
        assertEquals(f, note("""{"type":"bar","interactive":"yes","x":{"kind":"category"},"series":[{"name":"a","data":[["x",1]]}]}"""))
        assertEquals(f, note("""{"type":"bar","height":250.5,"x":{"kind":"category"},"series":[{"name":"a","data":[["x",1]]}]}"""))
        assertEquals(f, note("""{"type":"bar","x":{"kind":"category"},"series":[{"name":"a","data":[["x",1]]}]} trailing"""))
        assertEquals(VizPolicy.EMPTY_NOTE, note("   \n"))
        assertEquals(VizPolicy.TOO_BIG_NOTE, note("{" + " ".repeat(256 * 1024) + "}"))
    }

    @Test fun nullsAndHeight() {
        val s = ok("""{"type":"point","title":null,"interactive":null,"x":{"kind":"number","label":null},"y":null,"series":[{"name":"a","data":[[1,1]]}],"height":1000}""")
        assertNull(s.title)
        assertNull(s.y)
        assertEquals(640, s.height)
        assertEquals(120, ok("""{"type":"point","height":10,"x":{"kind":"number"},"series":[{"name":"a","data":[[1,1]]}]}""").height)
        // An invalid spec still carries its height for the reserved frame.
        val p = ChartSpec.parse("""{"type":"pie","height":300,"x":{"kind":"category"},"series":[{"name":"a","data":[["x",0]]}]}""")
        assertEquals(300, (p as Parsed.Invalid).height)
    }
}
