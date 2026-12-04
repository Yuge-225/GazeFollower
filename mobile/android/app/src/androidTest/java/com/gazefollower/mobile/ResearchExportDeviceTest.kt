package com.gazefollower.mobile

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaMetadataRetriever
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gazefollower.mobile.experiment.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.zip.ZipFile

@RunWith(AndroidJUnit4::class)
class ResearchExportDeviceTest {
    @Test
    fun fixedSamplingWaitsForInferenceAndExportsThreeLinkedTables() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val qa = File(context.cacheDir, "research-export-qa").apply { deleteRecursively(); mkdirs() }
        val video = File(qa, "synthetic.mp4")
        createVideo(video)
        val metadata = MediaMetadataRetriever().apply { setDataSource(video.absolutePath) }
        val duration = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong()
        metadata.release()
        val experiment = Experiment(name = "Synthetic export QA", status = Experiment.STATUS_PUBLISHED,
            labels = mutableListOf(AoiLabel("head", "Head", 0xff00ff00.toInt())),
            videos = mutableListOf(ExperimentVideo("synthetic", "Synthetic", video.absolutePath, duration, 64, 64,
                target = BodyTarget.HEAD, labelId = "head",
                keyframes = mutableListOf(RoiKeyframe(0, true, NormalizedRoi(.1f, .1f, .9f, .9f)),
                    RoiKeyframe(1300, false, null)))))
        experiment.videos += experiment.videos.first().copy(id = "synthetic-second")
        val validation = JSONObject().put("samples", JSONArray().put(JSONObject()
            .put("targetIndex", 0).put("targetX", .5).put("targetY", .5)
            .put("gazeX", .5).put("gazeY", .5).put("error", 0)))
        val pending = mutableListOf<VideoExperimentView.CaptureTicket>()
        var view: VideoExperimentView? = null
        ActivityScenario.launch(HomeActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                view = VideoExperimentView(activity)
                activity.setContentView(view)
                view!!.start(experiment, MODE_AUTOPLAY, "QAEXPORT", validation)
            }
            val end = SystemClock.uptimeMillis() + 6000
            while (SystemClock.uptimeMillis() < end) {
                instrumentation.runOnMainSync {
                    view!!.claimCameraFrame(SystemClock.elapsedRealtimeNanos(), "SYNTHETIC_TEST")?.let(pending::add)
                }
                Thread.sleep(25)
            }
            assertTrue("Real video playback must produce sampling tickets", pending.size >= 8)
            assertTrue("Results must wait for queued inference", pending.all { it.row.getString("inferenceStatus") == "QUEUED" })
            val id = pending.first().row.getString("sampleId").split("_")[3]
            val directory = File(context.filesDir, "sessions/$id")
            assertFalse(directory.resolve("session_summary.json").exists())
            // Finish deliberately out of acquisition order to test stable export ordering.
            pending.reversed().forEachIndexed { i, ticket ->
                val status = when (i % 4) { 0 -> "NO_FACE"; 1 -> "INFERENCE_FAILED"; else -> "SUCCESS" }
                instrumentation.runOnMainSync {
                    view!!.completeCameraFrame(ticket, status, if (status == "SUCCESS") floatArrayOf(.5f, .5f) else null)
                }
            }
            var excel: File? = null
            val deadline = SystemClock.uptimeMillis() + 10000
            while (SystemClock.uptimeMillis() < deadline) {
                excel = directory.listFiles()?.firstOrNull { it.extension == "xlsx" && it.length() > 0 }
                if (excel != null && directory.resolve("session_summary.json").exists() && runCatching { ZipFile(excel).use { it.size() > 0 } }.getOrDefault(false)) break
                Thread.sleep(50)
            }
            assertNotNull("A finished Excel file must be created", excel)
            val samples = JSONArray(directory.resolve("captured_samples.json").readText())
            val perVideo = ((duration + 99) / 100).toInt()
            assertEquals(perVideo * 2, samples.length())
            for (i in 0 until samples.length()) {
                val row = samples.getJSONObject(i)
                assertEquals((i % perVideo) * 100L, row.getLong("videoTimeMs"))
                assertEquals(i / perVideo + 1, row.getInt("trialIndex"))
                assertFalse(row.getString("inferenceStatus") in listOf("QUEUED", "AWAITING_FRAME"))
                if (row.getString("inferenceStatus") != "SUCCESS") assertEquals(-1, row.getInt("gazeXPx"))
            }
            ZipFile(excel).use { zip ->
                val xml = zip.getInputStream(zip.getEntry("xl/workbook.xml")).reader().readText()
                assertTrue(xml.contains("Gaze Samples")); assertTrue(xml.contains("AOI Boxes"))
                assertTrue(xml.contains("Validation Samples")); assertFalse(xml.contains("Attention"))
            }
            directory.listFiles()?.forEach { it.copyTo(File(qa, it.name), overwrite = true) }
            directory.deleteRecursively()
        }
    }

    @Test
    fun uploadResearchTablesToDisposableServer() {
        val args = InstrumentationRegistry.getArguments()
        val url = args.getString("dashboardUrl")
        val code = args.getString("dashboardPairingCode")
        org.junit.Assume.assumeTrue("Requires a disposable test server", url != null && code != null)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(context.cacheDir, "research-export-qa")
        val summary = JSONObject(directory.resolve("session_summary.json").readText())
        val authorization = SessionUpload.redeem(java.net.URI(url!!), code!!)
        assertEquals("Uploaded", SessionUpload.upload(authorization, directory, summary))
        assertEquals("Already Uploaded", SessionUpload.upload(authorization, directory,
            JSONObject(directory.resolve("session_summary.json").readText())))
    }

    private fun createVideo(file: File) {
        val codec = MediaCodec.createEncoderByType("video/avc")
        codec.configure(MediaFormat.createVideoFormat("video/avc", 64, 64).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, 100_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 10)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        codec.start()
        var input = 0
        var track = -1
        val info = MediaCodec.BufferInfo()
        var ended = false
        try {
            while (!ended) {
                if (input <= 20) {
                    val index = codec.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val bytes = ByteArray(64 * 64 * 3 / 2) { 100.toByte() }
                        codec.getInputBuffer(index)!!.apply { clear(); put(bytes) }
                        codec.queueInputBuffer(index, 0, if (input == 20) 0 else bytes.size,
                            input * 100_000L, if (input == 20) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                        input++
                    }
                }
                val output = codec.dequeueOutputBuffer(info, 10_000)
                if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = muxer.addTrack(codec.outputFormat); muxer.start()
                } else if (output >= 0) {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        muxer.writeSampleData(track, codec.getOutputBuffer(output)!!, info)
                    }
                    ended = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    codec.releaseOutputBuffer(output, false)
                }
            }
        } finally {
            codec.stop(); codec.release()
            if (track >= 0) muxer.stop()
            muxer.release()
        }
    }
}
