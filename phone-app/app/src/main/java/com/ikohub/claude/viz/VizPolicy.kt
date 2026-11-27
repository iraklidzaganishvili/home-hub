package com.ikohub.claude.viz

import java.net.URI

/**
 * Colours handed to web content as CSS variables `--bg --fg --muted --accent --line` (+ `--card`), taken from the
 * Claude box theme (Home Hub's warm dark scheme, see `CBoxTheme.kt` / MainActivity `HubColors`).
 */
internal data class VizTheme(
    val bg: String,
    val fg: String,
    val muted: String,
    val accent: String,
    val line: String,
    val card: String,
) {
    /** Series colours in order (charts never use model-picked colours); the first is the theme accent. */
    val palette: List<String> get() = listOf(accent) + PALETTE_REST

    companion object {
        /** Home Hub defaults (HubColors): surfaceContainer / onSurface / onSurfaceVariant / primary / outlineVariant. */
        val warm = VizTheme(bg = "#241c18", fg = "#f8eee8", muted = "#d3bcad", accent = "#ffad77", line = "#4d3c31", card = "#30241d")
        /** The reference app palette after its red accent, so both apps' charts read alike. */
        val PALETTE_REST = listOf("#4ea8ff", "#ffb020", "#30d158", "#bf5af2", "#64d2ff", "#ff3b4f", "#c7c7cc")

        fun hex(argb: Int): String = "#%06x".format(argb and 0xFFFFFF)
    }
}

/**
 * The sandbox policy for visual cards: page/lib URL routing (only bundled libs are served, every other request is
 * refused), CSP, the lockdown script, the trusted shell documents and the card height rules. Pure (JVM-tested);
 * `VizWebView.kt` applies it to a real WebView. Mirrors the reference app's UI kit `VizSandbox.swift`, with `hubviz://lib/<name>`
 * mapped to the `https://hubviz.invalid/lib/<name>` host that `shouldInterceptRequest` answers.
 */
internal object VizPolicy {
    const val HOST = "hubviz.invalid"
    const val ORIGIN = "https://$HOST"
    const val LIB_BASE = "$ORIGIN/lib/"

    const val TOO_BIG_NOTE = "Visual source can be up to 256 KB."
    const val EMPTY_NOTE = "The visual source is empty."
    const val MAX_SOURCE_BYTES = 256 * 1024

    val HEIGHT_RANGE = 120..640
    const val CHART_HEIGHT = 240
    const val HTML_HEIGHT = 320
    const val MERMAID_HEIGHT = 320

    fun clampHeight(h: Int): Int = h.coerceIn(HEIGHT_RANGE)

    /** How a visual fence shows in the chat. */
    enum class Mode {
        /** Our own trusted page (chart / mermaid): drawn in the card right away, no tap needed. */
        Inline,
        /** Model HTML: never runs until tapped; after that the card shows a snapshot of the rendered page. */
        TapToRun,
        /** Not a visual: plain code block. */
        Code,
    }

    fun mode(lang: String): Mode = when (lang.trim().lowercase()) {
        "chart", "mermaid" -> Mode.Inline
        "html" -> Mode.TapToRun
        else -> Mode.Code
    }

    /** Grace after `document.readyState == complete` before a tapped HTML card is snapshotted (Chart.js animates ~1 s). */
    const val SNAPSHOT_SETTLE_MS = 1_600L
    /** Deadline for the whole snapshot of a tapped HTML card (load + settle + capture); past it the card shows the preview. */
    const val SNAPSHOT_TIMEOUT_MS = 15_000L

    /** Snapshot cache key: the page (source + theme, hashed) at one card size in pixels. Null until laid out. */
    fun snapshotKey(pageHash: String, widthPx: Int, heightPx: Int): String? =
        if (widthPx <= 0 || heightPx <= 0) null else "$pageHash@${widthPx}x$heightPx"

    /** True when evaluateJavascript("document.readyState") came back as "complete". */
    fun isLoaded(evaluated: String?): Boolean = evaluated?.trim() == "\"complete\""

    /**
     * Card height in dp: the fence's `height=N` wins (clamped), then a chart spec's own `height`, else the default
     * (chart 240, html 320, mermaid 320 = the cap an unhinted diagram shrinks inside).
     */
    fun cardHeight(lang: String, fenceHeight: Int?, specHeight: Int? = null): Int {
        fenceHeight?.let { return clampHeight(it) }
        specHeight?.let { return clampHeight(it) }
        return when (lang.lowercase()) {
            "chart" -> CHART_HEIGHT
            "mermaid" -> MERMAID_HEIGHT
            else -> HTML_HEIGHT
        }
    }

    /** An unhinted mermaid card shrinks to its rendered diagram (never grows past the reserved frame). */
    fun mermaidFitHeight(reserved: Int, measuredContent: Int): Int =
        (measuredContent + 16).coerceIn(HEIGHT_RANGE.first, reserved)

    // ---- libraries + routing ----

    /** `<name>` in `hubviz://lib/<name>` → asset path under `assets/`. */
    val LIBS = mapOf(
        "chart.js" to "viz/chart.umd.min.js",
        "d3.js" to "viz/d3.min.js",
        "mermaid.js" to "viz/mermaid.min.js",
    )
    /** Libraries model HTML may load (mermaid is only for our own diagram page). */
    val HTML_LIBS = setOf("chart.js", "d3.js")
    val CHART_LIBS = setOf("chart.js")
    val MERMAID_LIBS = setOf("mermaid.js")

    sealed interface Resource {
        data object Page : Resource
        data class Lib(val asset: String) : Resource
    }

    fun pageUrl(hash: String) = "$ORIGIN/page/$hash"

    /**
     * What a WebView whose only page is [pageHash] (with [libs] allowed) may load for [url]. Null = refuse
     * (the WebView answers 403 with no body; it never falls through to the network). Anything odd is refused:
     * other schemes/hosts, ports, user info, queries, fragments-only tricks, path traversal, unknown names.
     */
    fun resolve(url: String, pageHash: String, libs: Set<String>): Resource? {
        val u = try { URI(url) } catch (e: Exception) { return null }
        if (u.scheme?.lowercase() != "https" || u.host?.lowercase() != HOST) return null
        if (u.rawUserInfo != null || u.port != -1 || u.rawQuery != null) return null
        val path = u.rawPath ?: return null
        val parts = path.split('/')
        if (parts.size != 3 || parts[0].isNotEmpty()) return null
        val name = parts[2]
        if (name.isEmpty() || name.startsWith('.') || !name.all { it.isAsciiNameChar() }) return null
        return when (parts[1]) {
            "page" -> if (name == pageHash) Resource.Page else null
            "lib" -> if (name in libs) LIBS[name]?.let(Resource::Lib) else null
            else -> null
        }
    }

    private fun Char.isAsciiNameChar() = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9' || this in "._-"

    /** Navigation policy: the app loads the page itself; every navigation the page starts is refused. */
    @Suppress("UNUSED_PARAMETER")
    fun allowsNavigation(url: String): Boolean = false

    private val hubvizLib = Regex("hubviz://lib/", RegexOption.IGNORE_CASE)

    /** Model HTML keeps using the guide's `hubviz://lib/<name>`; we point it at the intercepted host. */
    fun rewriteLibs(html: String): String = hubvizLib.replace(html, LIB_BASE)

    // ---- CSP + lockdown ----

    val CSP = listOf(
        "default-src 'none'",
        "script-src 'unsafe-inline' $LIB_BASE",
        "style-src 'unsafe-inline'",
        "img-src data: blob:",
        "font-src data:",
        "connect-src 'none'",
        "media-src 'none'",
        "frame-src 'none'",
        "child-src 'none'",
        "worker-src 'none'",
        "object-src 'none'",
        "manifest-src 'none'",
        "base-uri 'none'",
        "form-action 'none'",
    ).joinToString("; ")

    /** Model pages also get `sandbox allow-scripts` (header only: opaque origin, no same-origin storage). */
    val SANDBOX_CSP = "$CSP; sandbox allow-scripts"

    fun headers(resource: Resource, sandboxed: Boolean): Map<String, String> = mapOf(
        "Content-Security-Policy" to if (resource == Resource.Page && sandboxed) SANDBOX_CSP else CSP,
        "X-Content-Type-Options" to "nosniff",
        "Referrer-Policy" to "no-referrer",
        "Cache-Control" to "no-store",
    )

    /**
     * First script of every page (before any model markup): removes network-capable APIs that `connect-src 'none'`
     * does not fully cover, plus window.open and frame windows (reference app `lockdownScript`).
     */
    val LOCKDOWN_JS = """
(function () {
  'use strict';
  var g = window;
  function kill(o, k, v) {
    if (!o) return;
    try { Object.defineProperty(o, k, { value: v, writable: false, configurable: false, enumerable: false }); }
    catch (e) { try { delete o[k]; } catch (_) {} }
  }
  ['RTCPeerConnection', 'webkitRTCPeerConnection', 'RTCDataChannel', 'RTCRtpSender', 'RTCRtpReceiver',
   'RTCIceTransport', 'RTCDtlsTransport', 'RTCSctpTransport', 'WebSocket', 'WebTransport', 'EventSource',
   'Worker', 'SharedWorker', 'ServiceWorker', 'ServiceWorkerContainer', 'ServiceWorkerRegistration',
   'PushManager', 'Notification', 'PaymentRequest'
  ].forEach(function (k) { kill(g, k, undefined); });
  var n = g.navigator;
  var np = g.Navigator && g.Navigator.prototype;
  ['serviceWorker', 'mediaDevices', 'geolocation', 'credentials', 'clipboard', 'share', 'canShare',
   'requestMediaKeySystemAccess', 'getUserMedia', 'webkitGetUserMedia', 'bluetooth', 'usb', 'serial', 'hid'
  ].forEach(function (k) {
    try { if (np) delete np[k]; } catch (e) {}
    kill(n, k, undefined);
  });
  try { if (np) delete np.sendBeacon; } catch (e) {}
  kill(n, 'sendBeacon', function () { return false; });
  kill(g, 'open', function () { return null; });
  ['HTMLIFrameElement', 'HTMLFrameElement', 'HTMLObjectElement', 'HTMLEmbedElement'].forEach(function (c) {
    var p = g[c] && g[c].prototype;
    if (!p) return;
    ['contentWindow', 'contentDocument'].forEach(function (k) {
      try { Object.defineProperty(p, k, { get: function () { return null; }, configurable: false }); } catch (e) {}
    });
  });
  try {
    new MutationObserver(function (ms) {
      ms.forEach(function (m) {
        m.addedNodes.forEach(function (el) {
          if (el.nodeType !== 1) return;
          if (/^(IFRAME|FRAME|OBJECT|EMBED|PORTAL)$/.test(el.nodeName)) { el.remove(); return; }
          if (el.querySelectorAll) el.querySelectorAll('iframe,frame,object,embed,portal').forEach(function (x) { x.remove(); });
        });
      });
    }).observe(document, { childList: true, subtree: true });
  } catch (e) {}
})();
""".trimIndent()

    // ---- trusted shell documents ----

    private fun escapeAttr(s: String) =
        s.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;")

    /** JSON (or any text) placed inside `<script type="application/json">`: no way to close the element early. */
    fun scriptData(json: String): String =
        json.replace("<", "\\u003c").replace(">", "\\u003e").replace("&", "\\u0026")
            .replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")

    fun head(theme: VizTheme, extraCss: String = ""): String = """
<meta http-equiv="Content-Security-Policy" content="${escapeAttr(CSP)}">
<meta http-equiv="x-dns-prefetch-control" content="off">
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=5">
<meta name="referrer" content="no-referrer">
<meta name="format-detection" content="telephone=no, email=no, address=no">
<script>$LOCKDOWN_JS</script>
<style>
:root{--bg:${theme.bg};--fg:${theme.fg};--muted:${theme.muted};--accent:${theme.accent};--line:${theme.line};--card:${theme.card};color-scheme:dark}
html,body{margin:0;padding:0;background:var(--bg);color:var(--fg);font-family:Roboto,system-ui,sans-serif;font-size:14px;-webkit-text-size-adjust:100%}
code,pre,kbd,samp{font-family:ui-monospace,"Roboto Mono","Droid Sans Mono",monospace}
body{padding:8px;box-sizing:border-box;overflow-wrap:anywhere}
*,*::before,*::after{box-sizing:inherit}
$extraCss
</style>
""".trim()

    /** Strips a leading doctype from model markup (the shell provides the document). */
    fun stripDoctype(s: String): String {
        val t = s.trimStart { it.isWhitespace() || it == '\uFEFF' }
        if (!t.take(9).equals("<!doctype", ignoreCase = true)) return s
        val end = t.indexOf('>')
        return if (end < 0) s else t.substring(end + 1)
    }

    /** The trusted shell around one model `html` fence. Our CSP meta + lockdown come before any model markup. */
    fun htmlPage(modelHtml: String, theme: VizTheme): String =
        "<!DOCTYPE html><html><head>${head(theme)}</head><body>${rewriteLibs(stripDoctype(modelHtml))}</body></html>"

    /**
     * Our chart page: bundled Chart.js draws [config] (the JSON from [ChartJs.config]); the page reports
     * `window.__viz` = "ok" | "error: …" for the app to poll. Formatting callbacks live here, not in the JSON.
     */
    fun chartPage(config: String, theme: VizTheme, libBase: String = LIB_BASE): String = """
<!DOCTYPE html><html><head>${head(theme, "body{padding:6px;overflow:hidden}#wrap{position:absolute;inset:6px}")}
<script src="${libBase}chart.js"></script>
<script type="application/json" id="cfg">${scriptData(config)}</script>
</head><body><div id="wrap"><canvas id="c"></canvas></div>
<script>
(function () {
  window.__viz = 'pending';
  try {
    if (typeof Chart === 'undefined') throw new Error('chart.js missing');
    var cfg = JSON.parse(document.getElementById('cfg').textContent);
    var meta = cfg.meta; delete cfg.meta;
    function fmt(v) {
      if (typeof v !== 'number' || !isFinite(v)) return '–';
      var neg = v < 0, c = Math.round(Math.abs(v) * 100), w = Math.floor(c / 100), f = c % 100;
      var s = String(w).replace(/\B(?=(\d{3})+(?!\d))/g, ',');
      if (neg && c > 0) s = '-' + s;
      if (f > 0) { var fs = f < 10 ? '0' + f : String(f); if (fs[1] === '0') fs = fs[0]; s += '.' + fs; }
      if (!meta.unit) return s;
      return meta.unit === '%' ? s + '%' : s + ' ' + meta.unit;
    }
    function pad(n) { return n < 10 ? '0' + n : String(n); }
    function day(ms) { var d = new Date(ms); return d.getUTCFullYear() + '-' + pad(d.getUTCMonth() + 1) + '-' + pad(d.getUTCDate()); }
    function dateLabel(ms) {
      var d = new Date(ms);
      return meta.dateTime ? day(ms) + ' ' + pad(d.getUTCHours()) + ':' + pad(d.getUTCMinutes()) : day(ms);
    }
    var o = cfg.options;
    if (meta.pie) {
      o.plugins.tooltip.callbacks = { label: function (c) { return c.label + ': ' + fmt(c.parsed); } };
    } else {
      o.scales.y.ticks.callback = function (v) { return fmt(v); };
      if (meta.xKind === 'date') {
        var DAY = 864e5;
        o.scales.x.bounds = 'data';
        // Whole-day ticks (UTC midnights) unless it's a short span of datetimes.
        o.scales.x.afterBuildTicks = function (axis) {
          var span = axis.max - axis.min;
          if (meta.dateTime && span < 3 * DAY) return;
          var step = DAY * Math.max(1, Math.ceil(span / DAY / 6)), out = [];
          for (var t = Math.ceil(axis.min / DAY) * DAY; t <= axis.max; t += step) out.push({ value: t });
          if (out.length) axis.ticks = out;
        };
        o.scales.x.ticks.callback = function (v) { return v % DAY === 0 ? day(v) : dateLabel(v); };
        o.plugins.tooltip.callbacks = { title: function (items) { return items.length ? dateLabel(items[0].parsed.x) : ''; } };
      }
      o.plugins.tooltip.callbacks = o.plugins.tooltip.callbacks || {};
      o.plugins.tooltip.callbacks.label = function (c) { return c.dataset.label + ': ' + fmt(c.parsed.y); };
    }
    Chart.defaults.font.family = getComputedStyle(document.body).fontFamily;
    Chart.defaults.font.size = 11;
    Chart.defaults.color = meta.muted;
    Chart.defaults.borderColor = meta.line;
    new Chart(document.getElementById('c'), cfg);
    window.__viz = 'ok';
  } catch (e) {
    window.__viz = 'error: ' + (e && e.message ? e.message : e);
  }
})();
</script></body></html>
""".trim()

    /**
     * Our mermaid page: bundled mermaid with `securityLevel: 'strict'`; the diagram source is JSON data (never
     * markup). Reports `window.__viz` = "ok:<w>x<h>" (rendered SVG size in CSS px) | "error: …".
     */
    fun mermaidPage(source: String, theme: VizTheme, libBase: String = LIB_BASE): String = """
<!DOCTYPE html><html><head>${head(theme, "body{padding:0;overflow:hidden}#out{width:100vw;height:100vh;display:flex;align-items:center;justify-content:center}#out svg{max-width:100%;max-height:100%;height:auto}")}
<script src="${libBase}mermaid.js"></script>
<script type="application/json" id="src">${scriptData(jsonString(source))}</script>
</head><body><div id="out"></div>
<script>
(function () {
  window.__viz = 'pending';
  try {
    if (typeof mermaid === 'undefined') throw new Error('mermaid missing');
    var font = getComputedStyle(document.body).fontFamily;
    mermaid.initialize({startOnLoad:false,securityLevel:'strict',theme:'base',htmlLabels:false,fontFamily:font,
      flowchart:{htmlLabels:false,useMaxWidth:true},
      themeVariables:{darkMode:true,background:'${theme.bg}',primaryColor:'${theme.card}',
        primaryTextColor:'${theme.fg}',primaryBorderColor:'${theme.accent}',lineColor:'${theme.muted}',
        secondaryColor:'${theme.card}',tertiaryColor:'${theme.bg}',textColor:'${theme.fg}',mainBkg:'${theme.card}',
        nodeBorder:'${theme.accent}',clusterBkg:'${theme.bg}',clusterBorder:'${theme.line}',edgeLabelBackground:'${theme.bg}',
        fontFamily:font,fontSize:'14px'}});
    var src = JSON.parse(document.getElementById('src').textContent);
    mermaid.render('ikom1', src).then(function (r) {
      var out = document.getElementById('out');
      out.innerHTML = r.svg;
      var svg = out.querySelector('svg');
      if (!svg) throw new Error('no svg');
      requestAnimationFrame(function () {
        var b = svg.getBoundingClientRect();
        window.__viz = 'ok:' + Math.ceil(b.width) + 'x' + Math.ceil(b.height);
      });
    }).catch(function (e) { window.__viz = 'error: ' + (e && e.message ? e.message : e); });
  } catch (e) {
    window.__viz = 'error: ' + (e && e.message ? e.message : e);
  }
})();
</script></body></html>
""".trim()

    /** A JSON string literal for [s]. */
    fun jsonString(s: String): String {
        val b = StringBuilder(s.length + 2).append('"')
        for (ch in s) when {
            ch == '"' -> b.append("\\\"")
            ch == '\\' -> b.append("\\\\")
            ch == '\n' -> b.append("\\n")
            ch == '\r' -> b.append("\\r")
            ch == '\t' -> b.append("\\t")
            ch < ' ' -> b.append("\\u%04x".format(ch.code))
            else -> b.append(ch)
        }
        return b.append('"').toString()
    }

    // ---- misc ----

    /** FNV-1a 64 over UTF-8, 16 hex chars (same hash as reference app `ClaudeVisualID.contentHash`). */
    fun fnv(s: String): String {
        var h = -0x340d631b7bdddcdbL // 0xcbf29ce484222325
        for (b in s.toByteArray(Charsets.UTF_8)) {
            h = h xor (b.toLong() and 0xFF)
            h *= 0x100000001b3L
        }
        return "%016x".format(h)
    }

    /** First few non-blank lines of model HTML for the "Tap to run" card (each cut to [width] chars). */
    fun sourcePreview(source: String, lines: Int = 6, width: Int = 80): String =
        source.lineSequence().map { it.trimEnd() }.filter { it.isNotBlank() }.take(lines)
            .map { if (it.length > width) it.take(width - 1) + "…" else it }.joinToString("\n")

    /** Parses the page's `window.__viz` as returned by evaluateJavascript (a JSON string literal or "null"). */
    sealed interface State {
        data object Pending : State
        data class Ok(val width: Int = 0, val height: Int = 0) : State
        data class Failed(val message: String) : State
    }

    fun parseState(evaluated: String?): State {
        val raw = evaluated?.trim() ?: return State.Pending
        if (raw.length < 2 || raw[0] != '"') return State.Pending
        val s = raw.substring(1, raw.length - 1).replace("\\\"", "\"").replace("\\\\", "\\")
        return when {
            s == "ok" -> State.Ok()
            s.startsWith("ok:") -> {
                val wh = s.removePrefix("ok:").split('x')
                State.Ok(wh.getOrNull(0)?.toIntOrNull() ?: 0, wh.getOrNull(1)?.toIntOrNull() ?: 0)
            }
            s.startsWith("error") -> State.Failed(s.removePrefix("error:").trim())
            else -> State.Pending
        }
    }
}
