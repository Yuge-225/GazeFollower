package com.gazefollower.mobile.experiment

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.VideoView
import com.gazefollower.mobile.R
import com.gazefollower.mobile.MODE_READY
import com.gazefollower.mobile.MODE_SCROLL
import com.gazefollower.mobile.MODE_MANUAL_SCROLL
import com.gazefollower.mobile.MODE_AUTOPLAY
import com.gazefollower.mobile.displayMode
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import kotlin.math.hypot

class VideoExperimentView(context: Context) : FrameLayout(context) {
    var onExit: (() -> Unit)? = null

    private data class Sample(
        val videoId: String,
        val positionMs: Long,
        val trialTimeMs: Long,
        val playbackPass: Int,
        val x: Float,
        val y: Float,
        val videoX: Float,
        val videoY: Float,
        val strictHit: Boolean,
        val tolerantHit: Boolean,
        val distancePx: Float,
        val matchedAois: String,
        val assignedLabelId: String,
    )

    private data class TrialResult(
        val video: ExperimentVideo,
        var capturedGazeSamples: Int = 0,
        var validSamples: Int = 0,
        var strictHits: Int = 0,
        var tolerantHits: Int = 0,
        var distanceSum: Float = 0f,
        var presentedDurationMs: Long = 0L,
        var completedLoops: Int = 0,
        var completedPlaybackMs: Long = 0L,
        var seekingToStart: Boolean = false,
        var finalVideoTimeMs: Long = 0L,
        var endedBySwipe: Boolean = false,
        var playbackFailed: Boolean = false,
        var geometry: JSONObject? = null,
        val attentionCounts: MutableMap<String, Int> = mutableMapOf(),
    )

    private val handler = Handler(Looper.getMainLooper())
    private val results = mutableListOf<TrialResult>()
    private val samples = mutableListOf<Sample>()
    private var capturedSamples = JSONArray()
    private var participantCode = ""
    private var validation = JSONObject()
    private var experiment: Experiment? = null
    private var trialIndex = 0
    private var videoView: VideoView? = null
    private var videoStage: View? = null
    private var collecting = false
    private var sessionId = ""
    private var presentationMode = MODE_READY
    private var startedAtMs = 0L
    private var processingPending = 0
    private var nextSampleMs = 0L
    private var finishing = false
    private var disposed = false
    private var progressLabel: TextView? = null
    private var nextOrdinal = 0
    data class CaptureTicket(
        val row: JSONObject, val resultIndex: Int, val bounds: RectF,
        val viewportWidth: Int, val viewportHeight: Int,
    )
    private val waitingSamples = mutableListOf<CaptureTicket>()
    private val samplingTick = object : Runnable {
        override fun run() {
            if (collecting) {
                createDueSamples()
                handler.postDelayed(this, 16L)
            }
        }
    }

    private var detailReplay: TrialReplay? = null

    init {
        setBackgroundColor(context.getColor(R.color.background))
        visibility = GONE
    }

    fun start(experiment: Experiment, mode: String, participantCode: String, validation: JSONObject) {
        this.experiment = experiment
        this.participantCode = participantCode
        this.validation = validation
        presentationMode = when (mode) {
            MODE_AUTOPLAY, MODE_MANUAL_SCROLL, MODE_SCROLL -> mode
            else -> MODE_READY
        }
        trialIndex = 0
        results.clear()
        samples.clear()
        capturedSamples = JSONArray()
        sessionId = UUID.randomUUID().toString()
        startedAtMs = System.currentTimeMillis()
        visibility = VISIBLE
        showInstruction()
    }

    private fun beginSampling() {
        handler.removeCallbacks(samplingTick)
        createDueSamples()
        handler.post(samplingTick)
    }

    private fun frameBoxes(video: ExperimentVideo, position: Long, bounds: RectF): JSONArray {
        val exp = experiment ?: return JSONArray()
        val tracks = listOf(Triple("primary", video.labelId, video.roiAt(position))) +
            video.additionalAois.map { Triple(it.id, it.labelId, it.roiAt(position)) }
        fun coords(roi: NormalizedRoi, pixels: Boolean) = JSONObject().apply {
            val rect = if (pixels) mapRoi(roi, bounds) else RectF(roi.left, roi.top, roi.right, roi.bottom)
            put("left", rect.left.toDouble()); put("top", rect.top.toDouble())
            put("right", rect.right.toDouble()); put("bottom", rect.bottom.toDouble())
        }
        return JSONArray().apply {
            tracks.forEach { (id, labelId, roi) ->
                put(JSONObject().apply {
                    put("boxId", id); put("labelId", labelId)
                    put("label", exp.labels.firstOrNull { it.id == labelId }?.name ?: labelId)
                    put("visible", roi != null)
                    if (roi != null) {
                        put("exactVideo", coords(roi, false)); put("exactPx", coords(roi, true))
                        put("tolerantVideo", coords(roi.expanded(.20f), false))
                        put("tolerantPx", coords(roi.expanded(.20f), true))
                    }
                })
            }
        }
    }

    private fun createDueSamples(elapsedOverride: Long? = null) {
        if (!collecting && elapsedOverride == null) return
        val result = results.lastOrNull() ?: return
        val position = videoView?.currentPosition?.toLong() ?: return
        val elapsed = elapsedOverride ?: (result.completedPlaybackMs + position)
        val bounds = videoContentBounds(result.video)
        while (nextSampleMs <= elapsed) {
            val planned = nextSampleMs
            nextSampleMs += 100L
            if (planned < result.completedPlaybackMs || planned - result.completedPlaybackMs >= result.video.durationMs) continue
            nextOrdinal++
            val row = JSONObject().apply {
                put("sampleId", "%s_Stimulus%02d_round%02d_%s_%06d".format(
                    participantCode, results.size, result.completedLoops + 1, sessionId, nextOrdinal))
                put("videoId", result.video.id); put("trialIndex", results.size)
                put("videoTimeMs", planned - result.completedPlaybackMs)
                put("trialTimeMs", planned); put("playbackPass", result.completedLoops + 1)
                put("inferenceStatus", "AWAITING_FRAME"); put("scored", false)
                put("aoiBoxes", frameBoxes(result.video, planned - result.completedPlaybackMs, bounds))
                put("gazeXPx", -1); put("gazeYPx", -1); put("gazeXVideo", -1); put("gazeYVideo", -1)
            }
            capturedSamples.put(row)
            result.capturedGazeSamples++
            waitingSamples.add(CaptureTicket(row, results.lastIndex, RectF(bounds), width, height))
        }
    }

    /** Called on the UI thread, before camera work is queued. */
    fun claimCameraFrame(captureNs: Long, basis: String): CaptureTicket? {
        if (!collecting || disposed) return null
        createDueSamples()
        val result = results.lastOrNull() ?: return null
        val position = videoView?.currentPosition?.toLong() ?: return null
        val delayMs = ((SystemClock.elapsedRealtimeNanos() - captureNs) / 1_000_000L).coerceAtLeast(0)
        val actualVideoMs = position - delayMs
        if (actualVideoMs < 0) return null
        val elapsed = result.completedPlaybackMs + actualVideoMs
        val iterator = waitingSamples.iterator()
        while (iterator.hasNext()) {
            val ticket = iterator.next()
            val planned = ticket.row.getLong("trialTimeMs")
            if (ticket.resultIndex != results.lastIndex || elapsed >= planned + 100L) {
                iterator.remove()
                finishRecord(ticket, "NO_CAMERA_FRAME", null)
                continue
            }
            if (elapsed < planned) return null
            iterator.remove()
            ticket.row.put("captureElapsedMs", elapsed)
            ticket.row.put("captureVideoTimeMs", actualVideoMs)
            ticket.row.put("captureTimestampNs", captureNs)
            ticket.row.put("captureTimeBasis", basis)
            ticket.row.put("aoiBoxes", frameBoxes(result.video, actualVideoMs, ticket.bounds))
            ticket.row.put("inferenceStatus", "QUEUED")
            processingPending++
            return ticket
        }
        return null
    }

    fun completeCameraFrame(ticket: CaptureTicket, status: String, prediction: FloatArray?) {
        post {
            if (disposed) return@post
            ticket.row.put("inferenceCompletedAtElapsedNs", SystemClock.elapsedRealtimeNanos())
            finishRecord(ticket, status, prediction)
            processingPending--
            progressLabel?.text = "Processing saved frames… $processingPending remaining"
            if (finishing && processingPending == 0) finishProcessing()
        }
    }

    private fun closeWaitingSamples() {
        handler.removeCallbacks(samplingTick)
        val pending = waitingSamples.toList()
        waitingSamples.clear()
        pending.forEach { finishRecord(it, "NO_CAMERA_FRAME", null) }
    }

    private fun finishRecord(ticket: CaptureTicket, status: String, prediction: FloatArray?) {
        val captured = ticket.row
        val result = results[ticket.resultIndex]
        val video = result.video
        val bounds = ticket.bounds
        val exp = experiment ?: return
        val position = captured.optLong("captureVideoTimeMs", captured.getLong("videoTimeMs"))
        val trialTime = captured.optLong("captureElapsedMs", captured.getLong("trialTimeMs"))
        val pass = captured.getInt("playbackPass")
        val success = status == "SUCCESS" && prediction != null && prediction.all { it.isFinite() }
        val finalStatus = if (status == "SUCCESS" && !success) "INFERENCE_FAILED" else status
        captured.put("inferenceStatus", finalStatus)
        val gazeX = if (success) prediction!![0] * ticket.viewportWidth else -1f
        val gazeY = if (success) prediction!![1] * ticket.viewportHeight else -1f
        if (success) {
            captured.put("gazeXPx", gazeX.toDouble()); captured.put("gazeYPx", gazeY.toDouble())
            captured.put("gazeXVideo", ((gazeX - bounds.left) / bounds.width()).toDouble())
            captured.put("gazeYVideo", ((gazeY - bounds.top) / bounds.height()).toDouble())
        }
        val activeAois = video.activeAoisAt(position)
        val reasons = mutableListOf<String>()
        if (trialTime < SCORING_DELAY_MS) reasons += "START_DELAY"
        if (activeAois.isEmpty()) reasons += "NO_VISIBLE_AOI"
        if (!success) reasons += finalStatus
        val boxes = captured.getJSONArray("aoiBoxes")
        for (i in 0 until boxes.length()) {
            val box = boxes.getJSONObject(i)
            fun contains(key: String): Boolean {
                val r = box.optJSONObject(key) ?: return false
                return success && gazeX >= r.getDouble("left") && gazeX < r.getDouble("right") &&
                    gazeY >= r.getDouble("top") && gazeY < r.getDouble("bottom")
            }
            box.put("strictHit", contains("exactPx")); box.put("tolerantHit", contains("tolerantPx"))
        }
        if (reasons.isNotEmpty()) {
            captured.put("excludedReason", reasons.joinToString(";"))
            return
        }
        val videoX = (gazeX - bounds.left) / bounds.width()
        val videoY = (gazeY - bounds.top) / bounds.height()
        val strictRegions = activeAois.map { (target, roi) -> target to mapRoi(roi, bounds) }
        val tolerantRegions = activeAois.map { (target, roi) -> target to mapRoi(roi.expanded(0.20f), bounds) }
        val strictHit = strictRegions.any { (_, region) -> region.contains(gazeX, gazeY) }
        val tolerantHit = tolerantRegions.any { (_, region) -> region.contains(gazeX, gazeY) }
        val distance = strictRegions.minOf { (_, region) ->
            val dx = when {
                gazeX < region.left -> region.left - gazeX
                gazeX > region.right -> gazeX - region.right
                else -> 0f
            }
            val dy = when {
                gazeY < region.top -> region.top - gazeY
                gazeY > region.bottom -> gazeY - region.bottom
                else -> 0f
            }
            hypot(dx, dy)
        }
        val assignedLabelId = strictRegions
            .filter { (_, region) -> region.contains(gazeX, gazeY) }
            .minByOrNull { (_, region) -> region.width() * region.height() }
            ?.first
            ?: OUTSIDE_LABEL_ID
        val matchedAois = if (assignedLabelId == OUTSIDE_LABEL_ID) {
            "Outside AOIs"
        } else {
            exp.labels.firstOrNull { it.id == assignedLabelId }?.name ?: assignedLabelId
        }
        result.validSamples += 1
        if (strictHit) result.strictHits += 1
        if (tolerantHit) result.tolerantHits += 1
        result.distanceSum += distance
        result.attentionCounts[assignedLabelId] = (result.attentionCounts[assignedLabelId] ?: 0) + 1
        samples += Sample(video.id, position, trialTime, pass, gazeX, gazeY, videoX, videoY, strictHit, tolerantHit, distance, matchedAois, assignedLabelId)
        captured.put("scored", true)
        captured.put("strictHit", strictHit)
        captured.put("tolerantHit", tolerantHit)
        captured.put("distancePx", distance.toDouble().takeIf { it.isFinite() })
        captured.put("assignedLabelId", assignedLabelId)
        captured.put("assignedLabel", matchedAois)
    }

    private fun finishProcessing() {
        // Inference callbacks may complete in a different order from acquisition.
        val ordered = (0 until capturedSamples.length()).map { capturedSamples.getJSONObject(it) }
            .sortedWith(compareBy<JSONObject> { it.getInt("trialIndex") }.thenBy { it.getLong("trialTimeMs") })
        capturedSamples = JSONArray(ordered)
        samples.sortWith(compareBy<Sample> { it.videoId }.thenBy { it.trialTimeMs })
        finishing = true
        removeAllViews()
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(ProgressBar(context))
            addView(label("Preparing Excel results…", 20f, true), params(16))
        }, LayoutParams(-1, -1))
        Thread {
            val saved = runCatching { saveSession() }
            post {
                if (!disposed) {
                    finishing = false
                    progressLabel = null
                    saved.onSuccess { showDashboard(save = false) }.onFailure {
                        removeAllViews()
                        addView(label("Could not save results. Free storage and retry.", 20f, true), params(16))
                        addView(button("Retry saving") { finishProcessing() }, params(16))
                    }
                }
            }
        }.start()
    }

    override fun onDetachedFromWindow() {
        disposed = true
        handler.removeCallbacksAndMessages(null)
        videoView?.stopPlayback()
        super.onDetachedFromWindow()
    }

    private fun showInstruction() {
        stopDetailReplay()
        collecting = false
        removeAllViews()
        val exp = experiment ?: return
        val video = exp.videos.getOrNull(trialIndex) ?: run {
            closeWaitingSamples()
            if (processingPending == 0) finishProcessing() else {
                finishing = true
                val loading = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    addView(ProgressBar(context))
                    progressLabel = label("Processing saved frames… $processingPending remaining", 20f, true)
                    addView(progressLabel, params(20))
                }
                addView(loading, LayoutParams(-1, -1))
            }
            return
        }
        if (presentationMode == MODE_AUTOPLAY || (presentationMode != MODE_READY && trialIndex > 0)) {
            playVideo(video)
            return
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
            addView(label(if (presentationMode != MODE_READY) presentationMode.displayMode().uppercase() else "VIDEO ${trialIndex + 1} OF ${exp.videos.size}", 16f, false), params(18))
            addView(label(if (presentationMode != MODE_READY) "Swipe up for the next video" else "Ready for the next video?", 25f, true), params(10))
            addView(label(when (presentationMode) {
                MODE_MANUAL_SCROLL -> "Each video loops until you swipe up."
                MODE_SCROLL -> "Swipe up to advance before a video ends."
                else -> video.displayName
            }, 15f, false), params(30))
            addView(button(if (presentationMode != MODE_READY) "Start Manual Scroll" else "Ready") {
                if (presentationMode != MODE_READY) playVideo(video) else startCountdown(video)
            }, params(12, 64))
            addView(button("Exit experiment") { onExit?.invoke() }, params(height = 52))
        }
        addView(content, LayoutParams(-1, -1))
    }

    private fun startCountdown(video: ExperimentVideo) {
        removeAllViews()
        val countdown = label("3", 82f, true).apply { gravity = Gravity.CENTER }
        addView(countdown, LayoutParams(-1, -1))
        listOf("3", "2", "1", "•").forEachIndexed { index, value ->
            handler.postDelayed({ countdown.text = value }, index * 500L)
        }
        handler.postDelayed({ playVideo(video) }, 2_000L)
    }

    private fun playVideo(video: ExperimentVideo) {
        removeAllViews()
        val result = TrialResult(video)
        results += result
        val player = VideoView(context).apply {
            setVideoPath(video.localPath)
            setOnPreparedListener { mediaPlayer ->
                if (videoView !== this) return@setOnPreparedListener
                mediaPlayer.isLooping = false
                mediaPlayer.setOnSeekCompleteListener {
                    if (videoView === this && result.seekingToStart && !result.endedBySwipe) {
                        result.seekingToStart = false
                        start()
                        collecting = true
                        nextSampleMs = result.completedPlaybackMs
                        beginSampling()
                    }
                }
                result.geometry = captureGeometry(videoContentBounds(video))
                collecting = true
                nextSampleMs = 0L
                start()
                beginSampling()
            }
            setOnCompletionListener {
                if (videoView !== this || !collecting) return@setOnCompletionListener
                if (presentationMode == MODE_MANUAL_SCROLL) {
                    createDueSamples(result.completedPlaybackMs + duration - 1)
                    closeWaitingSamples()
                    collecting = false
                    result.completedLoops += 1
                    result.completedPlaybackMs += duration.toLong().takeIf { it > 0 } ?: video.durationMs
                    result.seekingToStart = true
                    seekTo(0)
                } else {
                    finishCurrentVideo(swiped = false)
                }
            }
            setOnErrorListener { _, _, _ ->
                if (videoView === this && !result.endedBySwipe) {
                    result.playbackFailed = true
                    finishCurrentVideo(swiped = false, cutoffMs = currentPosition.toLong().coerceAtLeast(0L))
                }
                true
            }
        }
        videoView = player
        val stage = AspectFitFrameLayout(context, video.width, video.height).apply {
            setBackgroundColor(0xFF05080D.toInt())
            addView(player, LayoutParams(-1, -1))
        }
        videoStage = stage
        val viewport = FrameLayout(context).apply {
            addView(stage, LayoutParams(-2, -2, Gravity.CENTER))
        }
        addView(viewport, LayoutParams(-1, -1))
        if (presentationMode == MODE_MANUAL_SCROLL || presentationMode == MODE_SCROLL) {
            installSwipeGesture(viewport, stage)
        }
    }

    private fun installSwipeGesture(viewport: View, stage: View) {
        var downY = 0f
        viewport.setOnTouchListener { _, event ->
            val view = stage
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val delta = (event.rawY - downY).coerceAtMost(0f)
                    view.translationY = delta * 0.35f
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val result = results.lastOrNull() ?: return@setOnTouchListener true
                    if ((!collecting && !result.seekingToStart) || result.endedBySwipe) return@setOnTouchListener true
                    val delta = event.rawY - downY
                    if (delta < -dp(72)) {
                        collecting = false
                        result.endedBySwipe = true
                        val player = videoView
                        val cutoffAtSwipe = if (result.seekingToStart) 0L else player?.currentPosition?.toLong()?.coerceAtLeast(0L)
                        player?.pause()
                        view.animate().translationY(-height.toFloat()).alpha(0f).setDuration(180L)
                            .withEndAction {
                                if (videoView === player) finishCurrentVideo(swiped = true, cutoffMs = cutoffAtSwipe)
                            }.start()
                    } else {
                        view.animate().translationY(0f).alpha(1f).setDuration(140L).start()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    view.animate().translationY(0f).alpha(1f).setDuration(140L).start()
                    true
                }
                else -> false
            }
        }
    }

    private fun finishCurrentVideo(swiped: Boolean, cutoffMs: Long? = null) {
        val player = videoView
        val result = results.lastOrNull()
        collecting = false
        if (result != null) {
            result.finalVideoTimeMs = if (swiped || result.playbackFailed) {
                cutoffMs ?: player?.currentPosition?.toLong()?.coerceAtLeast(0L) ?: 0L
            } else {
                player?.duration?.toLong()?.takeIf { it > 0 } ?: result.video.durationMs
            }
            createDueSamples(result.completedPlaybackMs + result.finalVideoTimeMs - 1)
            result.presentedDurationMs = result.completedPlaybackMs + result.finalVideoTimeMs
            result.endedBySwipe = swiped
        }
        closeWaitingSamples()
        player?.stopPlayback()
        videoView = null
        videoStage = null
        trialIndex += 1
        showInstruction()
    }

    private fun showDashboard(save: Boolean = true) {
        stopDetailReplay()
        collecting = false
        videoView = null
        videoStage = null
        removeAllViews()
        if (save) saveSession()
        val totalValid = results.sumOf { it.validSamples }
        val totalCaptured = results.sumOf { it.capturedGazeSamples }
        val totalStrict = results.sumOf { it.strictHits }
        val totalTolerant = results.sumOf { it.tolerantHits }
        val totalAttention = mutableMapOf<String, Int>()
        results.forEach { result -> result.attentionCounts.forEach { (id, count) ->
            totalAttention[id] = (totalAttention[id] ?: 0) + count
        } }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(24))
            addView(label("Test Result", 26f, true).apply { gravity = Gravity.START }, params(3))
            addView(label("${presentationMode.displayMode().uppercase()} · ${results.size} videos · $totalValid valid samples", 14f, false).apply { gravity = Gravity.START }, params(16))
            addView(label("Attention", 20f, true).apply { gravity = Gravity.START }, params(8))
            totalAttention.entries.sortedByDescending { it.value }.forEach { (id, count) ->
                addView(attentionBar(labelName(id), count, totalValid), params(7))
            }
            val technical = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                visibility = GONE
                addView(label("Scheduled observations · $totalCaptured", 14f, false).apply { gravity = Gravity.START }, params(3))
                addView(label("Inside exact AOIs · ${hitFraction(totalStrict, totalValid)}", 14f, false).apply { gravity = Gravity.START }, params(3))
                addView(label("Inside tolerant AOIs · ${hitFraction(totalTolerant, totalValid)}", 14f, false).apply { gravity = Gravity.START })
            }
            val toggle = button("Show Technical Details") {}
            toggle.setOnClickListener {
                val show = technical.visibility != VISIBLE
                technical.visibility = if (show) VISIBLE else GONE
                toggle.text = if (show) "Hide Technical Details" else "Show Technical Details"
            }
            addView(toggle, params(5, 44))
            addView(technical, params(14))
            addView(label("Videos", 20f, true).apply { gravity = Gravity.START }, params(8))
            results.forEachIndexed { index, result ->
                addView(resultCard(index, result), params(9))
            }
            addView(ResearchExport.button(context, sessionId), params(8))
            addView(SessionUpload.button(context, sessionId), params(8))
            addView(button("Return to Home") { onExit?.invoke() }, params(8, 46))
        }
        addView(ScrollView(context).apply { addView(content) }, LayoutParams(-1, -1))
    }

    private fun resultCard(index: Int, result: TrialResult): View = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(14), dp(14), dp(14))
        background = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            setColor(context.getColor(R.color.card_background))
            setStroke(dp(1), context.getColor(R.color.card_border))
        }
        isClickable = true
        isFocusable = true
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(label("${index + 1}. ${result.video.displayName}", 16f, true).apply { gravity = Gravity.START }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(label("›", 22f, true), LinearLayout.LayoutParams(-2, -2))
        }, params(4))
        addView(label("${presentationMode.displayMode().uppercase()} · ${result.validSamples} valid samples", 13f, false).apply { gravity = Gravity.START }, params(5))
        if (presentationMode == MODE_SCROLL || presentationMode == MODE_MANUAL_SCROLL) {
            addView(label(
                when {
                    result.playbackFailed -> "Video playback failed"
                    result.endedBySwipe -> "Swiped after ${formatTime(result.presentedDurationMs)} · ${result.completedLoops} complete loops"
                    else -> "Video completed before a swipe"
                },
                13f,
                false,
            ).apply { gravity = Gravity.START }, params(8))
        }
        addView(label(attentionSummary(result).lineSequence().take(2).joinToString(" · "), 13f, false).apply { gravity = Gravity.START })
        setOnClickListener { showResultDetail(index) }
    }

    private fun attentionBar(name: String, count: Int, total: Int): View = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(label(name, 14f, true).apply { gravity = Gravity.START }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(label("${percent(count, total)} · $count", 13f, false), LinearLayout.LayoutParams(-2, -2))
        })
        addView(ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progress = if (total == 0) 0 else count * 1000 / total
            progressTintList = ColorStateList.valueOf(context.getColor(R.color.button_background))
            progressBackgroundTintList = ColorStateList.valueOf(context.getColor(R.color.card_border))
        }, LinearLayout.LayoutParams(-1, dp(6)).apply { topMargin = dp(3) })
    }

    private fun showResultDetail(index: Int) {
        stopDetailReplay()
        removeAllViews()
        val result = results.getOrNull(index) ?: return showDashboard(save = false)
        val video = result.video
        val pointsByPass = samples.asSequence().filter { it.videoId == video.id }
            .groupBy({ it.playbackPass }, { HeatmapPoint(it.positionMs, it.videoX, it.videoY) })
        val timeline = ReplayTimeline(
            video.durationMs, result.completedLoops, result.finalVideoTimeMs,
            result.presentedDurationMs, presentationMode == MODE_MANUAL_SCROLL, result.endedBySwipe,
        )
        val heatmap = GazeHeatmapView(context).apply {
            setLabelColors(experiment?.labels?.associate { it.id to it.colorArgb }.orEmpty())
            setLabelNames(experiment?.labels?.associate { it.id to it.name }.orEmpty())
        }
        val unavailableOverlay = label("GAZE DATA NOT AVAILABLE\nAFTER SWIPE", 18f, true).apply {
            gravity = Gravity.CENTER
            setBackgroundColor(0xD905080D.toInt())
            setPadding(dp(18), dp(12), dp(18), dp(12))
            visibility = GONE
        }
        val player = VideoView(context).apply { setVideoPath(video.localPath) }
        val stage = AspectFitFrameLayout(context, video.width, video.height).apply {
            setBackgroundColor(0xFF05080D.toInt())
            addView(player, LayoutParams(-1, -1))
            addView(heatmap, LayoutParams(-1, -1))
            addView(unavailableOverlay, LayoutParams(-2, -2, Gravity.CENTER))
        }
        val replayArea = FrameLayout(context).apply {
            setBackgroundColor(0xFF05080D.toInt())
            addView(stage, LayoutParams(-2, -2, Gravity.CENTER))
        }
        val replayTime = label("", 14f, false)
        val replayProgress = SeekBar(context)
        val playPause = button("Pause replay") {}

        val meanDistance = if (result.validSamples == 0) 0f else result.distanceSum / result.validSamples
        val excludedSamples = (result.capturedGazeSamples - result.validSamples).coerceAtLeast(0)
        val metrics = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(10), dp(18), dp(20))
            addView(label(video.displayName, 19f, true).apply { gravity = Gravity.START }, params(3))
            addView(label(presentationMode.displayMode(), 13f, false).apply { gravity = Gravity.START }, params(6))
            addView(replayTime, params(2))
            addView(replayProgress, params(4, 42))
            addView(playPause, params(10, 44))
            addView(sectionLabel("ATTENTION"), params(7))
            result.attentionCounts.entries.sortedByDescending { it.value }.forEach { (labelId, count) ->
                addView(attentionBar(labelName(labelId), count, result.validSamples), params(6))
            }
            val technical = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                visibility = GONE
                addView(label("Source frames · ${frameCount(video)}", 13f, false).apply { gravity = Gravity.START }, params(3))
                addView(label("Scheduled · ${result.capturedGazeSamples} · Valid · ${result.validSamples} · Excluded · $excludedSamples", 13f, false).apply { gravity = Gravity.START }, params(3))
                addView(label("Inside exact AOIs · ${hitFraction(result.strictHits, result.validSamples)}", 13f, false).apply { gravity = Gravity.START }, params(3))
                addView(label("Inside tolerant AOIs · ${hitFraction(result.tolerantHits, result.validSamples)}", 13f, false).apply { gravity = Gravity.START }, params(3))
                addView(label("Mean distance · ${meanDistance.toInt()} px", 13f, false).apply { gravity = Gravity.START })
            }
            val toggle = button("Show Technical Details") {}
            toggle.setOnClickListener {
                val show = technical.visibility != VISIBLE
                technical.visibility = if (show) VISIBLE else GONE
                toggle.text = if (show) "Hide Technical Details" else "Show Technical Details"
            }
            addView(toggle, params(5, 42))
            addView(technical, params(7))
            addView(button("Back") { showDashboard(save = false) }, params(height = 44))
        }
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(replayArea, LinearLayout.LayoutParams(-1, 0, 0.58f))
            addView(ScrollView(context).apply { addView(metrics) }, LinearLayout.LayoutParams(-1, 0, 0.42f))
        }
        addView(root, LayoutParams(-1, -1))

        detailReplay = TrialReplay(
            player, timeline, replayProgress, replayTime, playPause,
            heatmap, unavailableOverlay, video, pointsByPass,
        ).also { it.start() }
    }

    private fun metric(name: String, value: String, explanation: String): View = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            setColor(context.getColor(R.color.card_background))
        }
        addView(label("$name · $value", 18f, true).apply { gravity = Gravity.START }, params(4))
        addView(label(explanation, 14f, false).apply { gravity = Gravity.START })
    }

    private fun sectionLabel(textValue: String) = label(textValue, 15f, false).apply {
        gravity = Gravity.START
    }

    private fun attentionSummary(result: TrialResult): String {
        if (result.validSamples == 0 || result.attentionCounts.isEmpty()) return "Attention: no valid samples"
        return result.attentionCounts.entries.sortedByDescending { it.value }.joinToString("\n") { (id, count) ->
            "${labelName(id)}  $count / ${result.validSamples} (${percent(count, result.validSamples)})"
        }
    }

    private fun labelName(id: String): String = if (id == OUTSIDE_LABEL_ID) {
        "Outside AOIs"
    } else {
        experiment?.labels?.firstOrNull { it.id == id }?.name ?: id
    }

    private fun dwellMs(videoId: String, labelId: String): Long {
        val ordered = (0 until capturedSamples.length()).map { capturedSamples.getJSONObject(it) }
            .filter { it.getString("videoId") == videoId }
            .sortedBy { it.getLong("trialTimeMs") }
        return ordered.zipWithNext().sumOf { (current, next) ->
            if (current.optBoolean("scored") && next.optBoolean("scored") &&
                current.optString("assignedLabelId") == labelId &&
                current.getInt("playbackPass") == next.getInt("playbackPass")) {
                (next.optLong("captureElapsedMs", next.getLong("trialTimeMs")) -
                    current.optLong("captureElapsedMs", current.getLong("trialTimeMs"))).coerceIn(0L, MAX_DWELL_GAP_MS)
            } else 0L
        }
    }

    private fun formatDwell(ms: Long): String = "%.2f s dwell".format(ms / 1000.0)

    private fun stopDetailReplay() {
        detailReplay?.stop()
        detailReplay = null
    }

    @Suppress("DEPRECATION")
    private fun captureGeometry(bounds: RectF): JSONObject? {
        if (width <= 0 || height <= 0 || bounds.width() <= 0 || bounds.height() <= 0) return null
        val display = DisplayMetrics()
        (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(display)
        return JSONObject().apply {
            put("manufacturer", Build.MANUFACTURER)
            put("model", Build.MODEL)
            put("androidApi", Build.VERSION.SDK_INT)
            put("displayWidthPx", display.widthPixels)
            put("displayHeightPx", display.heightPixels)
            put("viewportWidthPx", width)
            put("viewportHeightPx", height)
            put("videoRectPx", JSONObject().apply {
                put("left", bounds.left.toDouble())
                put("top", bounds.top.toDouble())
                put("right", bounds.right.toDouble())
                put("bottom", bounds.bottom.toDouble())
            })
        }
    }

    private fun saveSession() {
        val exp = experiment ?: return
        val directory = File(context.filesDir, "sessions/$sessionId").apply { mkdirs() }
        val summary = JSONObject().apply {
            put("schemaVersion", 2)
            put("samplingIntervalMs", 100)
            put("sampleCoverage", "fixed_100ms")
            put("sessionId", sessionId)
            put("participantCode", participantCode)
            put("validation", validation)
            put("experimentId", exp.id)
            put("experimentName", exp.name)
            put("experimentVersion", exp.version)
            // The deployed server still accepts only its original mode values.
            put("presentationMode", if (presentationMode == MODE_MANUAL_SCROLL) MODE_SCROLL else
                if (presentationMode == MODE_AUTOPLAY) MODE_READY else presentationMode)
            put("playbackMode", presentationMode)
            put("startedAtMs", startedAtMs)
            put("completedAtMs", System.currentTimeMillis())
            put("experimentSnapshot", ExperimentStore(context).snapshot(exp))
            put("trials", JSONArray().apply {
                results.forEachIndexed { index, result ->
                    put(JSONObject().apply {
                        put("trialIndex", index + 1)
                        put("trialId", "$sessionId-${index + 1}")
                        put("geometry", result.geometry)
                        put("videoId", result.video.id)
                        put("videoName", result.video.displayName)
                        put("targets", JSONArray(result.video.allTargets().map { it.name }))
                        put("sourceVideoFrames", result.video.sourceFrameCount)
                        put("videoDurationMs", result.video.durationMs)
                        put("presentedDurationMs", result.presentedDurationMs)
                        put("completedLoops", result.completedLoops)
                        put("finalVideoTimeMs", result.finalVideoTimeMs)
                        put("endedBySwipe", result.endedBySwipe)
                        put("playbackFailed", result.playbackFailed)
                        val observations = (0 until capturedSamples.length()).map { capturedSamples.getJSONObject(it) }
                            .filter { it.getInt("trialIndex") == index + 1 }
                        val successful = observations.count { it.optString("inferenceStatus") == "SUCCESS" }
                        put("scheduledSamples", result.capturedGazeSamples)
                        put("capturedFrames", observations.count { it.has("captureTimestampNs") })
                        put("capturedGazeSamples", successful)
                        put("missingGazeSamples", result.capturedGazeSamples - successful)
                        put("validSamples", result.validSamples)
                        put("excludedGazeSamples", (successful - result.validSamples).coerceAtLeast(0))
                        put("strictHits", result.strictHits)
                        put("strictHitRate", if (result.validSamples == 0) JSONObject.NULL else result.strictHits.toDouble() / result.validSamples)
                        put("tolerantHits", result.tolerantHits)
                        put("tolerantHitRate", if (result.validSamples == 0) JSONObject.NULL else result.tolerantHits.toDouble() / result.validSamples)
                        put("scoringDelayMs", SCORING_DELAY_MS)
                        put("toleranceExpansionFraction", 0.20)
                        put("meanDistancePx", if (result.validSamples == 0) 0.0 else result.distanceSum / result.validSamples)
                        put("attentionByLabel", JSONArray().apply {
                            result.attentionCounts.entries.sortedByDescending { it.value }.forEach { (labelId, count) ->
                                put(JSONObject().apply {
                                    put("labelId", labelId)
                                    put("labelName", labelName(labelId))
                                    put("samples", count)
                                    put("share", if (result.validSamples == 0) JSONObject.NULL else count.toDouble() / result.validSamples)
                                    put("estimatedDwellMs", dwellMs(result.video.id, labelId))
                                })
                            }
                        })
                    })
                }
            })
        }
        File(directory, "captured_samples.json").writeText(capturedSamples.toString())
        File(directory, "gaze_samples.csv").bufferedWriter().use { writer ->
            writer.appendLine("video_id,video_time_ms,gaze_x_px,gaze_y_px,video_x_normalized,video_y_normalized,strict_hit,tolerant_hit,distance_px,matched_aois,assigned_label_id,trial_time_ms,playback_pass")
            samples.forEach { sample ->
                writer.appendLine("${sample.videoId},${sample.positionMs},${sample.x},${sample.y},${sample.videoX},${sample.videoY},${sample.strictHit},${sample.tolerantHit},${sample.distancePx},\"${sample.matchedAois}\",${sample.assignedLabelId},${sample.trialTimeMs},${sample.playbackPass}")
            }
        }
        ResearchExport.write(context, directory, summary, capturedSamples)
        val temporarySummary = File(directory, "session_summary.json.tmp")
        temporarySummary.writeText(summary.toString(2))
        check(temporarySummary.renameTo(File(directory, "session_summary.json"))) { "Cannot finalize test summary" }
    }

    private fun videoContentBounds(video: ExperimentVideo): RectF {
        videoStage?.let { stage ->
            return RectF(
                stage.left.toFloat(),
                stage.top.toFloat(),
                stage.right.toFloat(),
                stage.bottom.toFloat(),
            )
        }
        val videoWidth = video.width.coerceAtLeast(1)
        val videoHeight = video.height.coerceAtLeast(1)
        val scale = kotlin.math.min(width.toFloat() / videoWidth, height.toFloat() / videoHeight)
        val drawWidth = videoWidth * scale
        val drawHeight = videoHeight * scale
        val left = (width - drawWidth) / 2f
        val top = (height - drawHeight) / 2f
        return RectF(left, top, left + drawWidth, top + drawHeight)
    }

    private fun mapRoi(roi: NormalizedRoi, content: RectF) = RectF(
        content.left + roi.left * content.width(),
        content.top + roi.top * content.height(),
        content.left + roi.right * content.width(),
        content.top + roi.bottom * content.height(),
    )

    private fun label(textValue: String, size: Float, primary: Boolean) = TextView(context).apply {
        text = textValue
        textSize = size
        gravity = Gravity.CENTER
        setTextColor(context.getColor(if (primary) R.color.foreground else R.color.secondary))
    }

    private fun button(textValue: String, click: () -> Unit) = Button(context).apply {
        text = textValue
        textSize = 17f
        isAllCaps = false
        setTextColor(ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(context.getColor(R.color.button_text), context.getColor(R.color.button_text_disabled)),
        ))
        backgroundTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(context.getColor(R.color.button_background), context.getColor(R.color.button_background_disabled)),
        )
        setOnClickListener { click() }
    }

    private fun params(bottom: Int = 0, height: Int = ViewGroup.LayoutParams.WRAP_CONTENT): LinearLayout.LayoutParams {
        val resolvedHeight = if (height == ViewGroup.LayoutParams.WRAP_CONTENT) height else dp(height)
        return LinearLayout.LayoutParams(-1, resolvedHeight).apply { bottomMargin = dp(bottom) }
    }

    private fun percent(hit: Int, total: Int): String = if (total == 0) "--" else "%.1f%%".format(hit * 100.0 / total)
    private fun hitFraction(hit: Int, total: Int): String =
        if (total == 0) "$hit / 0 (--%)" else "$hit / $total (${percent(hit, total)})"
    private fun frameCount(video: ExperimentVideo): String =
        if (video.sourceFrameCount > 0L) video.sourceFrameCount.toString() else "Unavailable"
    private fun formatTime(ms: Long): String {
        val safe = ms.coerceAtLeast(0L)
        return "%02d:%02d.%03d".format(safe / 60_000, (safe / 1_000) % 60, safe % 1_000)
    }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val SCORING_DELAY_MS = 500L
        private const val OUTSIDE_LABEL_ID = "__OUTSIDE_AOIS__"
        private const val MAX_DWELL_GAP_MS = 250L
    }
}
