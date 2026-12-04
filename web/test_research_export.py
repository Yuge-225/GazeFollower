import copy
import io
import json
import unittest
import zipfile
from xml.etree import ElementTree as ET

from research_export import COLUMNS, research_tables
from server import prepare_bundle, test_workbook
from test_server import fixture, HASH


class ResearchExportTest(unittest.TestCase):
    def bundle(self):
        from tempfile import TemporaryDirectory
        from pathlib import Path
        body = fixture()
        body["summary"]["schemaVersion"] = 2
        body["summary"]["samplingIntervalMs"] = 100
        body["summary"]["validation"]["samples"] = [
            {"targetIndex": 0, "targetX": .5, "targetY": .5, "gazeX": .6, "gazeY": .5, "error": .1}]
        states = ["SUCCESS", "NO_FACE", "INFERENCE_FAILED", "SUCCESS", "SUCCESS",
                  "SUCCESS", "SUCCESS", "SUCCESS", "SUCCESS", "NO_CAMERA_FRAME"]
        rows = []
        for i, status in enumerate(states, 1):
            ms = i * 100
            roi = {"left": .1, "top": .2, "right": .4, "bottom": .4}
            tol = {"left": .07, "top": .18, "right": .43, "bottom": .42}
            visible = i != 8
            x = .41 if i == 7 else .2
            boxes = [{"boxId": "primary", "labelId": "head", "label": "Head", "visible": visible,
                      "exactVideo": roi if visible else None, "tolerantVideo": tol if visible else None,
                      "exactPx": {"left": 100, "top": 700, "right": 400, "bottom": 900} if visible else None,
                      "tolerantPx": {"left": 70, "top": 680, "right": 430, "bottom": 920} if visible else None}]
            row = {"trialIndex": 1, "videoId": "video-1", "videoTimeMs": ms, "trialTimeMs": ms,
                   "playbackPass": 1, "sampleId": f'P014_Stimulus01_round01_{body["summary"]["sessionId"]}_{i:06d}',
                   "inferenceStatus": status, "scored": status == "SUCCESS" and ms >= 500 and visible,
                   "aoiBoxes": boxes, "gazeXVideo": x if status == "SUCCESS" else -1,
                   "gazeYVideo": .3 if status == "SUCCESS" else -1,
                   "gazeXPx": x * 1000 if status == "SUCCESS" else -1,
                   "gazeYPx": 800 if status == "SUCCESS" else -1}
            if status != "NO_CAMERA_FRAME":
                row["captureElapsedMs"] = ms + 3
                row["captureVideoTimeMs"] = ms + 3
            rows.append(row)
        body["samples"] = rows
        with TemporaryDirectory() as directory:
            Path(directory, HASH).write_bytes(b"fixture")
            return prepare_bundle(body, Path(directory))

    def test_missing_gaze_keeps_boxes_and_no_aoi_preserves_successful_coordinates(self):
        tables = research_tables(self.bundle())
        gaze = tables["Gaze Samples"]
        self.assertEqual(["Gaze Samples", "AOI Boxes", "Validation Samples"], list(tables))
        self.assertEqual(10, len(gaze))
        for index in (1, 2, 9):
            self.assertEqual(-1, gaze[index]["Gaze X (px)"])
            self.assertEqual("NO_GAZE_ESTIMATE", gaze[index]["Exact AOI"])
            self.assertEqual(100, gaze[index]["Exact box left (px)"] if "Exact box left (px)" in gaze[index] else
                             tables["AOI Boxes"][index]["Exact box left (px)"])
        self.assertEqual("NO_VISIBLE_AOI", gaze[7]["Exact AOI"])
        self.assertEqual(200, gaze[7]["Gaze X (px)"])
        self.assertEqual("NO_VISIBLE_AOI", tables["AOI Boxes"][7]["Exact box left (px)"])
        self.assertEqual("Outside AOIs", gaze[6]["Exact AOI"])
        self.assertEqual("Head", gaze[6]["Tolerance AOI"])

    def test_visits_close_on_exit_or_loss_and_reentry_gets_new_time(self):
        gaze = research_tables(self.bundle())["Gaze Samples"]
        self.assertEqual(503, gaze[4]["AOI entry elapsed (ms)"])
        self.assertEqual(703, gaze[4]["AOI exit elapsed (ms)"])
        self.assertEqual(503, gaze[5]["AOI entry elapsed (ms)"])
        self.assertEqual(903, gaze[8]["AOI entry elapsed (ms)"])
        self.assertEqual("TRACKING_GAP", gaze[8]["AOI exit elapsed (ms)"])

    def test_full_ids_join_all_tables_and_workbook_has_exact_columns(self):
        bundle = self.bundle()
        tables = research_tables(bundle)
        ids = {r["Sample ID"] for r in tables["Gaze Samples"]}
        self.assertEqual(10, len(ids))
        self.assertTrue(all(r["Sample ID"] in ids for r in tables["AOI Boxes"]))
        validation = tables["Validation Samples"][0]
        self.assertEqual(bundle["summary"]["sessionId"], validation["Test ID"])
        self.assertNotIn(validation["Sample ID"], ids)
        ns = {"s": "http://schemas.openxmlformats.org/spreadsheetml/2006/main"}
        with zipfile.ZipFile(io.BytesIO(test_workbook([bundle]))) as archive:
            for index, columns in enumerate(COLUMNS.values(), 1):
                xml = ET.fromstring(archive.read(f"xl/worksheets/sheet{index}.xml"))
                headers = [cell.findtext("s:is/s:t", namespaces=ns)
                           for cell in xml.findall("s:sheetData/s:row", ns)[0]]
                self.assertEqual(columns, headers)

    def test_rejects_pending_or_duplicate_rows_and_accepts_non_integer_second_loops(self):
        from pathlib import Path
        from tempfile import TemporaryDirectory
        bundle = self.bundle()
        body = {"summary": bundle["summary"], "samples": copy.deepcopy(bundle["samples"])}
        with TemporaryDirectory() as directory:
            Path(directory, HASH).touch()
            body["samples"][0]["inferenceStatus"] = "QUEUED"
            with self.assertRaises(ValueError):
                prepare_bundle(body, Path(directory))
            body["samples"][0]["inferenceStatus"] = "SUCCESS"
            body["samples"][1]["sampleId"] = body["samples"][0]["sampleId"]
            with self.assertRaises(ValueError):
                prepare_bundle(body, Path(directory))
            body["samples"] = copy.deepcopy(bundle["samples"])
            body["samples"][0].update(playbackPass=2, trialTimeMs=3134, videoTimeMs=100)
            prepare_bundle(body, Path(directory))
