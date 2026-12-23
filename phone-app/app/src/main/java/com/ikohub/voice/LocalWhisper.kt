package com.ikohub.voice

import android.content.Context
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * On-device dictation (the user 12-07): whisper large-v3-turbo (q8_0) on the S24's Snapdragon NPU through whisper.cpp's
 * ggml Hexagon backend, the same model family, word list and decode settings as pc's `dictate`. Measured over adb on
 * the user's clips: ~1 s per clip on the NPU (CPU only: ~9 s), 26/30 word-identical to the PC.
 *
 * The libraries come from `android/native/whisper/build.sh` (gitignored jniLibs); without them, on a phone that isn't
 * arm64, or before the model is downloaded, [usable] is false and the mic keeps using Google's recognizer.
 * The model (874 MB) is a one-time download into app storage, never in the APK.
 */
object LocalWhisper {
    private const val TAG = "LocalWhisper"

    data class ModelFile(val name: String, val url: String, val size: Long, val sha256: String)

    val MODEL = ModelFile("ggml-large-v3-turbo-q8_0.bin",
        "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-large-v3-turbo-q8_0.bin",
        874_188_075L, "317eb69c11673c9de1e1f0d459b253999804ec71ac4c23c17ecf5fbe24e259a1")
    val VAD = ModelFile("ggml-silero-v5.1.2.bin",
        "https://huggingface.co/ggml-org/whisper-vad/resolve/main/ggml-silero-v5.1.2.bin",
        885_098L, "29940d98d42b91fbd05ce489f3ecf7c72f0a42f027e4875919a28fb4c04ea2cf")
    private val FILES = listOf(MODEL, VAD)

    /**
     * Unload the model after this long without a dictation. It holds ~1.1 GB (873 MB weights + ~300 MB buffers in
     * DSP-shared memory), which made Home Hub the first app Android killed in the background, so the next open was a
     * cold start (12-08). Loading again takes ~2 s and overlaps the recording, so freeing it early costs little.
     */
    private const val IDLE_UNLOAD_MS = 3 * 60_000L
    /** Unload this soon after the app leaves the screen ([background]). */
    private const val BACKGROUND_UNLOAD_MS = 30_000L
    /** Shorter recordings are a tap-tap with nothing said: not worth a native call. */
    private const val MIN_SAMPLES = 16_000 * 3 / 10
    private const val THREADS = 6

    @JvmStatic private external fun nativeInit(model: String, vad: String): Long
    @JvmStatic private external fun nativeOnNpu(handle: Long): Boolean
    @JvmStatic private external fun nativeTranscribe(handle: Long, pcm: FloatArray, prompt: String?, threads: Int): ByteArray?
    @JvmStatic private external fun nativeFree(handle: Long)

    private val libsLoaded: Boolean by lazy {
        Build.SUPPORTED_ABIS.contains("arm64-v8a") && runCatching { System.loadLibrary("ikowhisper"); true }
            .onFailure { Log.w(TAG, "native libraries missing: ${it.message}") }.getOrDefault(false)
    }

    /** One thread for every native call: load, transcribe and free never overlap. */
    private val native = Executors.newSingleThreadExecutor { Thread(it, "whisper").apply { isDaemon = true } }
        .asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var handle = 0L
    private var idle: Job? = null
    private val idleLock = Any()

    fun dir(context: Context): File = File(context.filesDir, "whisper")
    private fun file(context: Context, f: ModelFile) = File(dir(context), f.name)
    private fun ok(context: Context, f: ModelFile) = File(dir(context), f.name + ".ok")

    /** The libraries load on this phone (arm64, built into this APK). */
    fun supported(): Boolean = libsLoaded

    /** Every model file is downloaded and verified. */
    fun installed(context: Context): Boolean = FILES.all { ok(context, it).isFile && file(context, it).length() == it.size }

    fun usable(context: Context): Boolean = supported() && installed(context)

    // ---- download -------------------------------------------------------------------------------------------------

    /** Model download progress: null = idle; percent 0..100 while it runs; [error] when the last attempt failed. */
    data class Download(val percent: Int, val error: String? = null)

    private val _download = MutableStateFlow<Download?>(null)
    val download: StateFlow<Download?> = _download

    /** Starts the one-time model download unless it is done or running. Resumes a partial file. */
    fun ensureDownloaded(context: Context) {
        val app = context.applicationContext
        if (!supported() || installed(app)) return
        val d = _download.value
        if (d != null && d.error == null) return
        _download.value = Download(0)
        scope.launch {
            try {
                val total = FILES.filterNot { ok(app, it).isFile }.sumOf { it.size }
                var before = 0L
                for (f in FILES) {
                    if (ok(app, f).isFile) continue
                    fetch(app, f) { got -> _download.value = Download(((before + got) * 100 / total).toInt()) }
                    before += f.size
                }
                _download.value = null
            } catch (e: Exception) {
                Log.w(TAG, "model download failed", e)
                _download.value = Download(0, e.localizedMessage ?: "download failed")
            }
        }
    }

    private val http by lazy {
        OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
    }

    private fun fetch(context: Context, f: ModelFile, progress: (Long) -> Unit) {
        dir(context).mkdirs()
        val part = File(dir(context), f.name + ".part")
        var have = if (part.isFile) part.length() else 0L
        if (have > f.size) { part.delete(); have = 0 }
        if (have < f.size) {
            val req = Request.Builder().url(f.url).apply { if (have > 0) header("Range", "bytes=$have-") }.build()
            http.newCall(req).execute().use { r ->
                if (!r.isSuccessful) error("HTTP ${r.code} for ${f.name}")
                if (have > 0 && r.code != 206) have = 0   // server ignored the range: start over
                RandomAccessFile(part, "rw").use { out ->
                    out.setLength(have); out.seek(have)
                    val buf = ByteArray(1 shl 16)
                    var got = have
                    var last = 0L
                    r.body!!.byteStream().use { input ->
                        while (true) {
                            val n = input.read(buf); if (n < 0) break
                            out.write(buf, 0, n); got += n
                            if (got - last > (4 shl 20)) { progress(got); last = got }
                        }
                    }
                }
            }
        }
        if (part.length() != f.size) error("${f.name}: got ${part.length()} of ${f.size} bytes")
        if (sha256(part) != f.sha256) { part.delete(); error("${f.name}: checksum mismatch") }
        val dst = file(context, f)
        if (!part.renameTo(dst)) error("${f.name}: rename failed")
        ok(context, f).writeText(f.sha256)
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(1 shl 20)
            while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    // ---- engine ---------------------------------------------------------------------------------------------------

    /** Loads the model now (about 2 s), e.g. while the user is still talking. False when it can't. */
    suspend fun preload(context: Context): Boolean = withContext(native) {
        // A cancelled recording never transcribes: without this the model stayed loaded until the process died.
        loadLocked(context.applicationContext).also { if (it) scheduleUnload() }
    }

    /** The app left the screen: free the model soon, unless a dictation comes first. */
    fun background() { if (handle != 0L) scheduleUnload(BACKGROUND_UNLOAD_MS) }

    /** Loads the libraries off the main thread, so the composer's first [supported] doesn't wait on them. */
    fun warm() { scope.launch { supported() } }

    private fun loadLocked(context: Context): Boolean {
        if (handle != 0L) return true
        if (!usable(context)) return false
        val t0 = System.nanoTime()
        handle = nativeInit(file(context, MODEL).path, file(context, VAD).path)
        if (handle == 0L) { Log.w(TAG, "model load failed"); return false }
        Log.i(TAG, "model loaded in ${(System.nanoTime() - t0) / 1_000_000} ms, npu=${nativeOnNpu(handle)}")
        return true
    }

    /**
     * [pcm]: 16 kHz mono, -1..1. The text (trimmed; empty when nothing was said), or null when on-device dictation
     * failed (the caller falls back to the system recognizer).
     */
    suspend fun transcribe(context: Context, pcm: FloatArray): String? = withContext(native) {
        val app = context.applicationContext
        if (pcm.size < MIN_SAMPLES) return@withContext ""
        if (!loadLocked(app)) return@withContext null
        val t0 = System.nanoTime()
        val bytes = nativeTranscribe(handle, pcm, Vocab.prompt(app), THREADS)
        if (bytes == null) {
            // the NPU session may be gone (12-10: the DSP dropped it while the app sat in the background): free the
            // model, which also closes the session, so the next dictation loads onto a fresh one
            Log.w(TAG, "transcription failed; unloading")
            nativeFree(handle); handle = 0L
            return@withContext null
        }
        Log.i(TAG, "transcribed ${pcm.size / 16} ms of audio in ${(System.nanoTime() - t0) / 1_000_000} ms")
        scheduleUnload()
        Vocab.fix(app, bytes.toString(Charsets.UTF_8).trim())
    }

    private fun scheduleUnload(after: Long = IDLE_UNLOAD_MS) = synchronized(idleLock) {
        idle?.cancel()
        idle = scope.launch {
            delay(after)
            withContext(native) { if (handle != 0L) { nativeFree(handle); handle = 0L; Log.i(TAG, "model unloaded (idle)") } }
        }
    }
}
