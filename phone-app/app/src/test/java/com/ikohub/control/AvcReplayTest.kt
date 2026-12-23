package com.ikohub.control

import android.graphics.SurfaceTexture
import android.media.MediaFormat
import android.view.Surface
import com.ikohub.VideoSize
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaCodec

/** Replays two seconds of real H.264 (`ffmpeg testsrc`, Annex B, one picture per message like the agent sends it). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AvcReplayTest {
    private val pictures: List<ByteString> = checkNotNull(javaClass.getResourceAsStream("/control/testsrc.h264")).readBytes().let { raw ->
        // Every picture starts with an access unit delimiter (00 00 00 01 09).
        val starts = (0..raw.size - 5).filter { raw[it].toInt() == 0 && raw[it + 1].toInt() == 0 && raw[it + 2].toInt() == 0 && raw[it + 3].toInt() == 1 && raw[it + 4].toInt() and 31 == 9 }
        starts.mapIndexed { i, at -> raw.toByteString(at, (starts.getOrNull(i + 1) ?: raw.size) - at) }
    }

    @Test fun everyPictureOfTheStreamReachesTheScreen() = runBlocking {
        ShadowMediaCodec.addDecoder(MediaFormat.MIMETYPE_VIDEO_AVC, ShadowMediaCodec.CodecConfig(1 shl 20, 1 shl 20) { input, output -> output.put(input) })
        assertEquals(60, pictures.size)
        val shown = AtomicInteger()
        val asked = AtomicInteger()
        val decoder = AvcDecoder(30)
        val job = launch(Dispatchers.Default) {
            decoder.run(VideoSize(320, 180, 320), Surface(SurfaceTexture(0)), { asked.incrementAndGet() }) { shown.incrementAndGet() }
        }
        for (picture in pictures) { decoder.offer(picture) { asked.incrementAndGet() }; delay(12) }
        withTimeout(5_000) { while (shown.get() < 50) delay(10) }
        job.cancel(); job.join()
        // Pictures that finish together show as one, so a few fewer than 60 is right.
        assertTrue("shown ${shown.get()}", shown.get() in 50..60)
        assertEquals(0, asked.get())
    }

    @Test fun joiningMidStreamAsksForAKeyframeAndStartsAtIt() {
        val asked = AtomicInteger()
        val decoder = AvcDecoder(30)
        // From the second picture on: no decoder can start there. The stream's next keyframe is picture 31.
        pictures.subList(1, 30).forEach { decoder.offer(it) { asked.incrementAndGet() } }
        assertEquals("one request, not one per picture", 1, asked.get())
        decoder.offer(pictures[30]) { asked.incrementAndGet() }
        assertEquals(1, asked.get())
    }
}
