"""Three linked observation tables. Old sessions retain their original irregular times."""
import json
import math
from pathlib import Path

COLUMNS = json.loads((Path(__file__).parent / "export-schema/columns.json").read_text())
NO_AOI = "NO_VISIBLE_AOI"
NO_GAZE = "NO_GAZE_ESTIMATE"


def sample_id(summary, sample, ordinal):
    return sample.get("sampleId") or (
        f'{summary["participantCode"]}_Stimulus{sample["trialIndex"]:02d}_'
        f'round{sample.get("playbackPass", 1):02d}_{summary["sessionId"]}_{ordinal:06d}')


def geometry_fields(box):
    output = {}
    for kind, field in (("Exact box", "exact"), ("Tolerance box", "tolerant")):
        for unit, suffix in (("(px)", "Px"), ("relative", "Video")):
            coords = box.get(field + suffix)
            for edge in ("left", "top", "right", "bottom"):
                output[f"{kind} {edge} {unit}"] = coords.get(edge) if coords else (
                    NO_AOI if not box.get("visible") else None)
    return output


def contains(box, x, y):
    return bool(box and x is not None and y is not None
                and box["left"] <= x < box["right"] and box["top"] <= y < box["bottom"])


def research_tables(bundle):
    summary = bundle["summary"]
    tables = {name: [] for name in COLUMNS}
    trials = {t["trialIndex"]: t for t in summary["trials"]}
    # An interval lookup is per trial and box, not a cross-product of all samples and boxes.
    tracks = {}
    for box in bundle["boxes"]:
        tracks.setdefault(box["trialIndex"], {}).setdefault(box["boxId"], []).append(box)
    for by_box in tracks.values():
        for frames in by_box.values():
            frames.sort(key=lambda b: b["startMs"])
    previous = {}
    for ordinal, sample in enumerate(bundle["samples"], 1):
        trial = trials[sample["trialIndex"]]
        common = {"Participant": summary["participantCode"], "Test ID": summary["sessionId"],
                  "Sample ID": sample_id(summary, sample, ordinal), "Version": summary["experimentVersion"]}
        actual = sample.get("captureVideoTimeMs", sample["videoTimeMs"])
        boxes = sample.get("aoiBoxes")
        if boxes is None:
            boxes = []
            for frames in tracks.get(sample["trialIndex"], {}).values():
                active = next((b for b in reversed(frames) if b["startMs"] <= actual), None)
                if active:
                    boxes.append(active)
        visible = [b for b in boxes if b["visible"]]
        status = sample.get("inferenceStatus", "SUCCESS" if "gazeXVideo" in sample else "UNKNOWN_LEGACY")
        success = status == "SUCCESS"
        x, y = (sample.get("gazeXVideo"), sample.get("gazeYVideo")) if success else (None, None)
        strict = [b for b in visible if contains(b.get("exactVideo"), x, y)]
        tolerant = [b for b in visible if contains(b.get("tolerantVideo"), x, y)]
        smallest = lambda options: min(options, key=lambda b: (
            (b["exactVideo"]["right"] - b["exactVideo"]["left"]) *
            (b["exactVideo"]["bottom"] - b["exactVideo"]["top"]), b["boxId"]), default=None)
        chosen = smallest(strict) or smallest(tolerant) or (smallest(visible) if not success else None)
        state = NO_AOI if not visible else NO_GAZE if not success else "Outside AOIs"
        def labels(matches):
            names = [b.get("label") or b.get("labelId") or b["boxId"] for b in matches]
            if not names:
                return state
            return names[0] if len(names) == 1 else json.dumps(names, ensure_ascii=False, separators=(",", ":"))
        row = {**common, "Video time (ms)": sample["videoTimeMs"],
               "Video elapsed across rounds (ms)": sample.get("trialTimeMs", sample["videoTimeMs"]),
               "Actual capture elapsed (ms)": sample.get("captureElapsedMs"),
               "Inference status": status, "Used for analysis": "Yes" if sample["scored"] else "No",
               "Exclusion reason": sample.get("excludedReason"),
               "Gaze X (px)": sample.get("gazeXPx") if success else -1,
               "Gaze Y (px)": sample.get("gazeYPx") if success else -1,
               "Gaze X relative": x if success else -1, "Gaze Y relative": y if success else -1,
               "Exact AOI": labels(strict), "Tolerance AOI": labels(tolerant),
               "Box geometry for": chosen.get("boxId") if chosen else state}
        if chosen:
            row.update(geometry_fields(chosen))
        elif state == NO_AOI:
            row.update({column: NO_AOI for column in COLUMNS["Gaze Samples"] if "box " in column.lower()})
        key = (sample["trialIndex"], sample.get("playbackPass", 1))
        elapsed = sample.get("captureElapsedMs", sample.get("trialTimeMs", sample["videoTimeMs"]))
        # Actual unknown capture times in historical data remain blank, never fabricated.
        if elapsed is None:
            elapsed = sample.get("trialTimeMs", sample["videoTimeMs"])
        active = previous.setdefault(key, {})
        hit_ids = {b["boxId"] for b in strict} if sample["scored"] else set()
        for box_id in list(active):
            if box_id not in hit_ids:
                entry, members = active.pop(box_id)
                exit_value = elapsed if success and visible else "TRACKING_GAP" if not success else NO_AOI
                for member in members:
                    member["AOI exit elapsed (ms)"] = exit_value
        if not visible:
            row["AOI entry elapsed (ms)"] = row["AOI exit elapsed (ms)"] = NO_AOI
        elif not success:
            row["AOI entry elapsed (ms)"] = row["AOI exit elapsed (ms)"] = NO_GAZE
        elif sample["scored"] and chosen and chosen["boxId"] in hit_ids:
            entry, members = active.setdefault(chosen["boxId"], (elapsed, []))
            row["AOI entry elapsed (ms)"] = entry
            members.append(row)
        tables["Gaze Samples"].append(row)
        for box in boxes:
            tables["AOI Boxes"].append({**common, "AOI ID": box["boxId"], "AOI label": box.get("label"),
                                       "Annotation status": "Visible" if box["visible"] else NO_AOI,
                                       **geometry_fields(box)})
    for key, active in previous.items():
        trial = trials[key[0]]
        end = trial.get("presentedDurationMs")
        # A pass ending in a loop is bounded by the source duration.
        if key[1] <= trial.get("completedLoops", 0):
            full = ((trial["presentedDurationMs"] - trial.get("finalVideoTimeMs", 0))
                    / trial["completedLoops"])
            end = round(full * key[1])
        for _, members in active.values():
            for row in members:
                row["AOI exit elapsed (ms)"] = "VIDEO_ENDED" if end is None else end
    for index, sample in enumerate((summary.get("validation") or {}).get("samples", []), 1):
        point = sample["targetIndex"]
        tables["Validation Samples"].append({
            "Participant": summary["participantCode"], "Test ID": summary["sessionId"],
            "Sample ID": f'{summary["participantCode"]}_validation_point{point:02d}_{summary["sessionId"]}_{index:06d}',
            "Version": summary["experimentVersion"], "Validation point index": point,
            **{heading: sample.get(field) for heading, field in
               (("Target x", "targetX"), ("Target y", "targetY"), ("Gaze x", "gazeX"),
                ("Gaze y", "gazeY"), ("Error", "error"))}})
    return tables
