package com.gazefollower.mobile.experiment

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import com.gazefollower.mobile.R
import android.widget.Button
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** The phone and website use the same header manifest. Coordinates are video-relative or viewport pixels. */
object ResearchExport {
    private const val NO_AOI = "NO_VISIBLE_AOI"
    private const val NO_GAZE = "NO_GAZE_ESTIMATE"

    fun sampleId(summary: JSONObject, sample: JSONObject, ordinal: Int): String =
        sample.optString("sampleId").ifBlank {
            "%s_Stimulus%02d_round%02d_%s_%06d".format(
                summary.getString("participantCode"), sample.getInt("trialIndex"),
                sample.optInt("playbackPass", 1), summary.getString("sessionId"), ordinal)
        }

    private fun arrayObjects(array: JSONArray?): List<JSONObject> =
        (0 until (array?.length() ?: 0)).map { array!!.getJSONObject(it) }

    private fun geometry(row: JSONObject, box: JSONObject?) {
        for ((kind, prefix) in listOf("Exact box" to "exact", "Tolerance box" to "tolerant")) {
            for ((unit, suffix) in listOf("(px)" to "Px", "relative" to "Video")) {
                for (edge in listOf("left", "top", "right", "bottom")) {
                    val coords = box?.optJSONObject(prefix + suffix)
                    row.put("$kind $edge $unit", coords?.opt(edge)
                        ?: if (box != null && !box.optBoolean("visible")) NO_AOI else JSONObject.NULL)
                }
            }
        }
    }

    fun tables(summary: JSONObject, samples: JSONArray): JSONObject {
        val gazeRows = JSONArray()
        val boxRows = JSONArray()
        val validationRows = JSONArray()
        data class Visit(val entry: Long, val rows: MutableList<JSONObject> = mutableListOf())
        val visits = mutableMapOf<Pair<Int, Int>, MutableMap<String, Visit>>()
        val trials = arrayObjects(summary.getJSONArray("trials")).associateBy { it.getInt("trialIndex") }
        arrayObjects(samples).forEachIndexed { index, sample ->
            val common = JSONObject().apply {
                put("Participant", summary.getString("participantCode"))
                put("Test ID", summary.getString("sessionId"))
                put("Sample ID", sampleId(summary, sample, index + 1))
                put("Version", summary.getInt("experimentVersion"))
            }
            val row = JSONObject(common.toString())
            val boxes = arrayObjects(sample.optJSONArray("aoiBoxes"))
            val visible = boxes.filter { it.optBoolean("visible") }
            val success = sample.optString("inferenceStatus") == "SUCCESS"
            val strict = boxes.filter { it.optBoolean("strictHit") }
            val tolerant = boxes.filter { it.optBoolean("tolerantHit") }
            val chosen = (strict.ifEmpty { tolerant }.ifEmpty { if (success) emptyList() else visible }).minWithOrNull(
                compareBy<JSONObject> {
                    val roi = it.getJSONObject("exactVideo")
                    (roi.getDouble("right") - roi.getDouble("left")) * (roi.getDouble("bottom") - roi.getDouble("top"))
                }.thenBy { it.getString("boxId") })
            val state = when {
                visible.isEmpty() -> NO_AOI
                !success -> NO_GAZE
                else -> "Outside AOIs"
            }
            fun labels(matches: List<JSONObject>): String = when (matches.size) {
                0 -> state
                1 -> matches.first().getString("label")
                else -> JSONArray(matches.map { it.getString("label") }).toString()
            }
            row.put("Video time (ms)", sample.getLong("videoTimeMs"))
            row.put("Video elapsed across rounds (ms)", sample.optLong("trialTimeMs", sample.getLong("videoTimeMs")))
            row.put("Actual capture elapsed (ms)", sample.opt("captureElapsedMs") ?: JSONObject.NULL)
            row.put("Inference status", sample.getString("inferenceStatus"))
            row.put("Used for analysis", if (sample.optBoolean("scored")) "Yes" else "No")
            row.put("Exclusion reason", sample.opt("excludedReason") ?: JSONObject.NULL)
            for ((heading, field) in listOf("Gaze X (px)" to "gazeXPx", "Gaze Y (px)" to "gazeYPx",
                    "Gaze X relative" to "gazeXVideo", "Gaze Y relative" to "gazeYVideo")) {
                row.put(heading, if (success) sample.opt(field) ?: JSONObject.NULL else -1)
            }
            row.put("Exact AOI", labels(strict))
            row.put("Tolerance AOI", labels(tolerant))
            row.put("Box geometry for", chosen?.getString("boxId") ?: state)
            geometry(row, chosen)
            if (visible.isEmpty()) {
                geometry(row, JSONObject().put("visible", false))
            }
            val key = sample.getInt("trialIndex") to sample.optInt("playbackPass", 1)
            val active = visits.getOrPut(key) { mutableMapOf() }
            val time = sample.optLong("captureElapsedMs", sample.optLong("trialTimeMs", sample.getLong("videoTimeMs")))
            val hits = if (sample.optBoolean("scored")) strict.map { it.getString("boxId") }.toSet() else emptySet()
            active.keys.toList().filter { it !in hits }.forEach { id ->
                val visit = active.remove(id)!!
                val exit: Any = if (!success) "TRACKING_GAP" else if (visible.isEmpty()) NO_AOI else time
                visit.rows.forEach { it.put("AOI exit elapsed (ms)", exit) }
            }
            when {
                visible.isEmpty() -> {
                    row.put("AOI entry elapsed (ms)", NO_AOI); row.put("AOI exit elapsed (ms)", NO_AOI)
                }
                !success -> {
                    row.put("AOI entry elapsed (ms)", NO_GAZE); row.put("AOI exit elapsed (ms)", NO_GAZE)
                }
                chosen != null && chosen.getString("boxId") in hits -> {
                    val visit = active.getOrPut(chosen.getString("boxId")) { Visit(time) }
                    row.put("AOI entry elapsed (ms)", visit.entry)
                    visit.rows.add(row)
                }
            }
            gazeRows.put(row)
            boxes.forEach { box ->
                boxRows.put(JSONObject(common.toString()).apply {
                    put("AOI ID", box.getString("boxId"))
                    put("AOI label", box.getString("label"))
                    put("Annotation status", if (box.optBoolean("visible")) "Visible" else NO_AOI)
                    geometry(this, box)
                })
            }
        }
        visits.forEach { (key, active) ->
            val trial = trials.getValue(key.first)
            var end = trial.optLong("presentedDurationMs")
            if (key.second <= trial.optInt("completedLoops")) {
                val full = (trial.getLong("presentedDurationMs") - trial.getLong("finalVideoTimeMs")) / trial.getInt("completedLoops")
                end = full * key.second
            }
            active.values.forEach { visit -> visit.rows.forEach { it.put("AOI exit elapsed (ms)", end) } }
        }
        arrayObjects(summary.optJSONObject("validation")?.optJSONArray("samples")).forEachIndexed { index, sample ->
            val point = sample.getInt("targetIndex")
            validationRows.put(JSONObject().apply {
                put("Participant", summary.getString("participantCode"))
                put("Test ID", summary.getString("sessionId"))
                put("Sample ID", "%s_validation_point%02d_%s_%06d".format(
                    summary.getString("participantCode"), point, summary.getString("sessionId"), index + 1))
                put("Version", summary.getInt("experimentVersion"))
                put("Validation point index", point)
                listOf("Target x" to "targetX", "Target y" to "targetY", "Gaze x" to "gazeX",
                    "Gaze y" to "gazeY", "Error" to "error").forEach { (heading, field) -> put(heading, sample.opt(field)) }
            })
        }
        return JSONObject().put("Gaze Samples", gazeRows).put("AOI Boxes", boxRows).put("Validation Samples", validationRows)
    }

    private fun annotateLegacy(context: Context, summary: JSONObject, samples: JSONArray) {
        val snapshot = summary.optJSONObject("experimentSnapshot") ?: return
        val experiment = ExperimentStore(context).fromSnapshot(snapshot)
        val trials = arrayObjects(summary.getJSONArray("trials")).associateBy { it.getInt("trialIndex") }
        arrayObjects(samples).filter { !it.has("aoiBoxes") }.forEach { sample ->
            val trial = trials[sample.getInt("trialIndex")] ?: return@forEach
            val video = experiment.videos.firstOrNull { it.id == sample.getString("videoId") } ?: return@forEach
            val time = sample.getLong("videoTimeMs")
            val x = sample.optDouble("gazeXVideo", Double.NaN)
            val y = sample.optDouble("gazeYVideo", Double.NaN)
            sample.put("inferenceStatus", if (x.isFinite() && y.isFinite()) "SUCCESS" else "UNKNOWN_LEGACY")
            val bounds = trial.optJSONObject("geometry")?.optJSONObject("videoRectPx")
            val tracks = listOf(Triple("primary", video.labelId, video.roiAt(time))) +
                video.additionalAois.map { Triple(it.id, it.labelId, it.roiAt(time)) }
            sample.put("aoiBoxes", JSONArray().apply {
                tracks.forEach { (id, label, roi) ->
                    put(JSONObject().apply {
                        put("boxId", id); put("labelId", label)
                        put("label", experiment.labels.firstOrNull { it.id == label }?.name ?: label)
                        put("visible", roi != null)
                        if (roi != null) {
                            for ((prefix, region) in listOf("exact" to roi, "tolerant" to roi.expanded(.20f))) {
                                put(prefix + "Video", JSONObject().apply {
                                    put("left", region.left.toDouble()); put("top", region.top.toDouble())
                                    put("right", region.right.toDouble()); put("bottom", region.bottom.toDouble())
                                })
                                if (bounds != null) {
                                    val left = bounds.getDouble("left"); val top = bounds.getDouble("top")
                                    val width = bounds.getDouble("right") - left
                                    val height = bounds.getDouble("bottom") - top
                                    put(prefix + "Px", JSONObject().apply {
                                        put("left", left + region.left * width); put("top", top + region.top * height)
                                        put("right", left + region.right * width); put("bottom", top + region.bottom * height)
                                    })
                                }
                                put(if (prefix == "exact") "strictHit" else "tolerantHit",
                                    x >= region.left && x < region.right && y >= region.top && y < region.bottom)
                            }
                        }
                    })
                }
            })
        }
    }

    fun write(context: Context, directory: File, summary: JSONObject, samples: JSONArray): File {
        annotateLegacy(context, summary, samples)
        val tables = tables(summary, samples)
        File(directory, "research_tables.json").writeText(JSONObject()
            .put("schemaVersion", 2).put("tables", tables).toString())
        val schema = JSONObject(context.assets.open("columns.json").bufferedReader().use { it.readText() })
        val names = listOf("Gaze Samples", "AOI Boxes", "Validation Samples")
        val file = File(directory, "${summary.getString("participantCode")}_V${summary.getInt("experimentVersion")}_${summary.getString("sessionId")}.xlsx")
        val temporary = File(directory, file.name + ".tmp")
        ZipOutputStream(temporary.outputStream().buffered()).use { zip ->
            fun part(name: String, xml: String) {
                zip.putNextEntry(ZipEntry(name)); zip.write(xml.toByteArray(Charsets.UTF_8)); zip.closeEntry()
            }
            val rel = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
            val ns = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
            part("_rels/.rels", """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="$rel/officeDocument" Target="xl/workbook.xml"/></Relationships>""")
            part("xl/workbook.xml", """<workbook xmlns="$ns" xmlns:r="$rel"><sheets>${names.mapIndexed { i, name -> """<sheet name="$name" sheetId="${i + 1}" r:id="rId${i + 1}"/>""" }.joinToString("")}</sheets></workbook>""")
            part("xl/_rels/workbook.xml.rels", """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">${names.indices.joinToString("") { """<Relationship Id="rId${it + 1}" Type="$rel/worksheet" Target="worksheets/sheet${it + 1}.xml"/>""" }}</Relationships>""")
            val overrides = names.indices.joinToString("") { """<Override PartName="/xl/worksheets/sheet${it + 1}.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>""" }
            part("[Content_Types].xml", """<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>$overrides</Types>""")
            names.forEachIndexed { index, name ->
                val columns = schema.getJSONArray(name)
                val rows = tables.getJSONArray(name)
                zip.putNextEntry(ZipEntry("xl/worksheets/sheet${index + 1}.xml"))
                fun text(value: String) { zip.write(value.toByteArray(Charsets.UTF_8)) }
                text("""<worksheet xmlns="$ns"><sheetViews><sheetView workbookViewId="0"><pane ySplit="1" topLeftCell="A2" activePane="bottomLeft" state="frozen"/></sheetView></sheetViews><cols>""")
                for (j in 0 until columns.length()) text("""<col min="${j + 1}" max="${j + 1}" width="${if (columns.getString(j) == "Sample ID") 100 else 26}" customWidth="1"/>""")
                text("</cols><sheetData>")
                for (r in 0..rows.length()) {
                    text("""<row r="${r + 1}">""")
                    for (c in 0 until columns.length()) {
                        val value = if (r == 0) columns.getString(c) else rows.getJSONObject(r - 1).opt(columns.getString(c))
                        if (value == null || value == JSONObject.NULL) continue
                        val reference = columnName(c + 1) + (r + 1)
                        if (value is Number) text("""<c r="$reference"><v>$value</v></c>""")
                        else text("""<c r="$reference" t="inlineStr"><is><t xml:space="preserve">${escape(value.toString())}</t></is></c>""")
                    }
                    text("</row>")
                }
                text("</sheetData></worksheet>")
                zip.closeEntry()
            }
        }
        check(temporary.renameTo(file)) { "Cannot finalize Excel file" }
        return file
    }

    private fun columnName(value: Int): String {
        var n = value
        var name = ""
        while (n > 0) { n--; name = ('A'.code + n % 26).toChar() + name; n /= 26 }
        return name
    }

    private fun escape(value: String) = value.filter { it >= ' ' || it == '\n' || it == '\r' || it == '\t' }
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    fun button(context: Context, sessionId: String) = Button(context).apply {
        text = "Export Excel"
        isAllCaps = false
        textSize = 16f
        setTextColor(context.getColor(R.color.button_text))
        backgroundTintList = ColorStateList.valueOf(context.getColor(R.color.button_background))
        setOnClickListener {
            val directory = ExperimentStore(context).sessionDirectory(sessionId)
            val file = directory.listFiles()?.firstOrNull { it.extension == "xlsx" }
            if (file == null) {
                if (!directory.resolve("captured_samples.json").exists()) {
                    android.widget.Toast.makeText(context, "Open this older test on the website to export its historical records.", android.widget.Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                isEnabled = false
                text = "Preparing Excel…"
                Thread {
                    val exported = runCatching {
                        write(context, directory, JSONObject(directory.resolve("session_summary.json").readText()),
                            JSONArray(directory.resolve("captured_samples.json").readText()))
                    }
                    post {
                        isEnabled = true; text = "Export Excel"
                        exported.onSuccess { share(context, it) }.onFailure {
                            android.widget.Toast.makeText(context, "Could not export: ${it.message}", android.widget.Toast.LENGTH_LONG).show()
                        }
                    }
                }.start()
                return@setOnClickListener
            }
            share(context, file)
        }
    }

    private fun share(context: Context, file: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.exports", file)
        context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }, "Export test results"))
    }
}
