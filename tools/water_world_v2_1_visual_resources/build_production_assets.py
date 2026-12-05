#!/usr/bin/env python3
"""Select, calibrate and fingerprint the V1.1 assets used by the production Renderer.

This deliberately does not copy either visual resource ZIP or its offline previews into the APK.
The immutable V1.0/V1.1 source assets remain untouched.
"""

from __future__ import annotations

import hashlib
import json
from pathlib import Path

from PIL import Image, ImageChops


ROOT = Path(__file__).resolve().parents[2]
SOURCE = ROOT / "releases/water-world-v2-v21/tab3_visual_execution_resources_v1_1"
ASSET_ROOT = ROOT / "app/src/main/assets/transition_visual_execution/v1_1"
OUTPUT = ASSET_ROOT
VERSION = "WATER_WORLD_V21_P0_02_R1_1"


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for block in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def json_read(relative: str):
    return json.loads((SOURCE / relative).read_text(encoding="utf-8"))


def write_json(path: Path, value) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def write_asset(relative: str, value: bytes) -> Path:
    path = OUTPUT / relative
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(value)
    return path


def source_record(resource_id: str, source_paths: list[str], production_path: str,
                  coordinate_space: str, consumer: str, usage_policy: str,
                  classification: str) -> dict:
    path = OUTPUT / production_path
    return {
        "resourceId": resource_id,
        "sourcePath": source_paths[0] if len(source_paths) == 1 else source_paths,
        "sourceSha256": sha256(SOURCE / source_paths[0]) if len(source_paths) == 1 else None,
        "sourceFiles": [
            {"path": source, "sha256": sha256(SOURCE / source)} for source in source_paths
        ],
        "productionPath": f"transition_visual_execution/v1_1/{production_path}",
        "productionSha256": sha256(path),
        "resourceVersion": VERSION,
        "coordinateSpace": coordinate_space,
        "runtimeConsumer": consumer,
        "usagePolicy": usage_policy,
        "classification": classification,
        "bytes": path.stat().st_size,
    }


def crop_material_field(source_path: str, bbox: tuple[int, int, int, int]) -> bytes:
    with Image.open(SOURCE / source_path) as image:
        field = image.convert("RGB" if "NORMAL" in source_path else "L")
        cropped = field.crop(bbox)
        from io import BytesIO
        stream = BytesIO()
        cropped.save(stream, format="PNG", optimize=True)
        return stream.getvalue()


def main() -> None:
    if not SOURCE.is_dir():
        raise SystemExit(f"V1.1 source directory missing: {SOURCE}")
    OUTPUT.mkdir(parents=True, exist_ok=True)
    rows: list[dict] = []

    object_source = "03_OBJECT_DISSOLVE/OBJECT_DISSOLVE_BEHAVIOR_CONTRACT.json"
    object_contract = json_read(object_source)
    object_rows = []
    for item in object_contract["objects"]:
        object_rows.append({
            "objectId": item["objectId"],
            "behaviorType": item["behaviorType"],
            "sourceGroupId": item["sourceGroupId"],
            "releaseStartMs": item["releaseStartMs"],
            "releaseEndMs": item["releaseEndMs"],
            "residualVisibility": item["residualVisibility"],
            "dissolveFrontDirection": item["dissolveFrontDirection"],
            "shapeRetentionCurve": item["shapeRetentionCurve"],
            "particleReleaseCurve": item["particleReleaseCurve"],
            "flowTargetId": item["flowTargetId"],
            "depthPolicy": item["depthPolicy"],
            "maskType": item["sourceMaskIdentity"]["maskType"],
            "sourceMaskSha256": item["sourceMaskIdentity"]["sha256"],
        })
    assert len(object_rows) == 46
    object_path = "OBJECT_BEHAVIOR.json"
    write_json(OUTPUT / object_path, {
        "schema": "water-world-v21-p0-02-object-behavior/1.0",
        "sourceSchema": object_contract["schema"],
        "sourceSha256": sha256(SOURCE / object_source),
        "coordinateSpace": "SCENE_CANVAS_PX_TOP_LEFT",
        "objects": object_rows,
    })
    rows.append(source_record(
        "object_dissolve_behavior", [object_source], object_path,
        "runtime mask local UV; direction resolved from current source and authored flow binding",
        "TransitionRuntimeModels.buildParticleBuffer; OrbGlyphObjectDissolveRenderer",
        "A_DIRECT_CONTRACT_WITH_RUNTIME_SNAPSHOT_BINDING",
        "A_DIRECT_REUSE_CALIBRATED_TO_LIVE_MASKS",
    ))

    path_sources = [
        "04_ENERGY_PATHS/MAIN_ENERGY_PATH_LIBRARY.json",
        "04_ENERGY_PATHS/SECONDARY_ENERGY_PATH_LIBRARY.json",
    ]
    path_by_id = {}
    for source in path_sources:
        library = json_read(source)
        assert library["coordinateSpace"] == "SCENE_CANVAS_PX_TOP_LEFT"
        for item in library["paths"]:
            path_id = item["streamId"]
            assert path_id not in path_by_id
            path_by_id[path_id] = {
                "streamId": path_id,
                "streamRole": item["streamRole"],
                "entryAnchor": item["entryAnchor"],
                "exitAnchor": item["exitAnchor"],
                "targetAnchor": item["targetAnchor"],
                "centerlinePoints": item["centerlinePoints"],
                "widthProfilePx": item["widthProfilePx"],
                "opacityProfile": item["opacityProfile"],
                "colorProfileSrgb8": item["colorProfileSrgb8"],
                "depthOrder": item["depthOrder"],
                "flowDirection": item["flowDirection"],
                "phaseVisibility": item["phaseVisibility"],
                "releaseFrontProfile": item["releaseFrontProfile"],
            }
    assert len(path_by_id) == 15
    path_path = "ENERGY_PATHS.json"
    write_json(OUTPUT / path_path, {
        "schema": "water-world-v21-p0-02-energy-paths/1.0",
        "sourceSchemas": [json_read(path)["schema"] for path in path_sources],
        "coordinateSpace": "SCENE_CANVAS_PX_TOP_LEFT",
        "keyframeMs": [0, 320, 960, 1760, 2560, 3200],
        "paths": list(path_by_id.values()),
    })
    rows.append(source_record(
        "authored_energy_paths", path_sources, path_path,
        "SCENE_CANVAS_PX_TOP_LEFT (1254x1254 source scene; scaled to live render canvas)",
        "TransitionRuntimeModels.buildParticleBuffer; OrbGlyphEnergyStreamRenderer.upload/draw",
        "B_RUNTIME_ANCHOR_AND_TARGET_CALIBRATION",
        "A_DIRECT_PATH_GEOMETRY_WITH_DYNAMIC_ENDPOINTS",
    ))

    binding_source = "04_ENERGY_PATHS/PARTICLE_GROUP_TO_STREAM_BINDING.json"
    bindings = json_read(binding_source)["bindings"]
    selected_bindings = []
    for row in bindings:
        if row["entryStreamId"] not in path_by_id:
            continue
        selected_bindings.append({
            "sourceGroupId": row["sourceGroupId"],
            "sourceObjectIds": row["sourceObjectIds"],
            "pathId": row["entryStreamId"],
            "glyphTargetRegion": row["glyphTargetRegion"],
            "releaseTimeWindowMs": row["releaseTimeWindowMs"],
            "travelTimeWindowMs": row["travelTimeWindowMs"],
            "sourceColorPolicy": row["sourceColorPolicy"],
            "allocationWeight": row["allocationWeight"],
        })
    assert len(selected_bindings) == 38
    assert len({x["sourceGroupId"] for x in selected_bindings}) == 38
    binding_path = "SOURCE_PATH_BINDINGS.json"
    write_json(OUTPUT / binding_path, {
        "schema": "water-world-v21-p0-02-source-path-bindings/1.0",
        "sourceSchema": json_read(binding_source)["schema"],
        "groupCount": 38,
        "bindings": selected_bindings,
        "anchorPolicy": "Use a pixel sampled from the current T0 source mask; never trust static insideSourceMask claims.",
    })
    rows.append(source_record(
        "source_path_bindings", [binding_source], binding_path,
        "SCENE_CANVAS_PX_TOP_LEFT; object and mask identities resolve against the current T0 snapshot",
        "TransitionRuntimeModels.buildParticleBuffer; OrbGlyphEnergyStreamRenderer",
        "D_DYNAMIC_T0_MASK_ANCHOR_VALIDATION",
        "B_BINDING_MAP_WITH_LIVE_SOURCE_OWNERSHIP",
    ))

    stroke_source = "05_GLYPH_FORMATION/GLYPH_STROKE_FORMATION_CONTRACT.json"
    stroke_contract = json_read(stroke_source)
    stroke_path = "GLYPH_STROKES.json"
    write_json(OUTPUT / stroke_path, {
        "schema": "water-world-v21-p0-02-glyph-strokes/1.0",
        "sourceSchema": stroke_contract["schema"],
        "sourceSha256": sha256(SOURCE / stroke_source),
        "targetGlyph": stroke_contract["targetGlyph"],
        "sameGlyphIdentityThroughKF04KF05KF06": stroke_contract["sameGlyphIdentityThroughKF04KF05KF06"],
        "coordinateSpace": "SCENE_CANVAS_PX_TOP_LEFT",
        "timeContractMs": stroke_contract["timeContractMs"],
        "formation": stroke_contract["formation"],
        "strokes": stroke_contract["strokes"],
    })
    assert len(stroke_contract["strokes"]) == 43
    rows.append(source_record(
        "crucian_glyph_strokes", [stroke_source], stroke_path,
        "SCENE_CANVAS_PX_TOP_LEFT, normalized to the runtime glyph mask bounds",
        "OrbGlyphTextMaskFactory; OrbGlyphFinalRenderer",
        "B_MASK_BOUNDS_CALIBRATION_AND_ARCLENGTH_PROGRESS_MAP",
        "B_DIRECT_GLYPH_GEOMETRY_FOR_CRUCIAN_ONLY",
    ))

    preset_source = "06_CRYSTAL_MATERIAL/CRYSTAL_MATERIAL_EXECUTION_PRESET.json"
    preset = json_read(preset_source)
    preset_path = "CRYSTAL_MATERIAL_PRESET.json"
    write_json(OUTPUT / preset_path, {
        "schema": "water-world-v21-p0-02-crystal-material-preset/1.0",
        "sourceSchema": preset["schema"],
        "sourceSha256": sha256(SOURCE / preset_source),
        "profileId": preset["profileId"],
        "colorSpace": preset["colorSpace"],
        "parametersDoNotClaimPhysicalRecovery": True,
        "parameters": preset["parameters"],
    })
    rows.append(source_record(
        "crystal_material_preset", [preset_source], preset_path,
        "sRGB inputs decoded for shading; source fields cropped to V1.1 glyph ROI",
        "OrbGlyphFinalRenderer; OrbGlyphShaders.FINAL_GLYPH_FRAGMENT",
        "A_SHADER_UNIFORMS_AND_LINEARIZED_PARAMETERS",
        "B_AUTHORED_INITIAL_PARAMETERS_NOT_PHYSICAL_RECOVERY",
    ))

    field_names = [
        "GLYPH_FILL_MASK.png", "GLYPH_SDF.png", "GLYPH_HEIGHT_FIELD.png",
        "GLYPH_NORMAL_MAP.png", "GLYPH_BEVEL_FIELD.png", "DIRECTIONAL_HIGHLIGHT_MASK.png",
        "GOLD_EDGE_PROFILE.png", "VOLUME_GLOW_PROFILE.png",
    ]
    fill_rel = "06_CRYSTAL_MATERIAL/GLYPH_FILL_MASK.png"
    with Image.open(SOURCE / fill_rel) as fill_image:
        fill = fill_image.convert("L")
        support = fill.point(lambda value: 255 if value > 0 else 0)
        bbox = support.getbbox()
        if bbox is None:
            raise RuntimeError("V1.1 glyph fill mask is empty")
        margin = 16
        left, top, right, bottom = bbox
        crop = (
            max(0, left - margin), max(0, top - margin),
            min(fill.width, right + margin), min(fill.height, bottom + margin),
        )
    for name in field_names:
        source = f"06_CRYSTAL_MATERIAL/{name}"
        dest = f"material/{name.removesuffix('.png').lower()}.png"
        encoded = crop_material_field(source, crop)
        out_path = write_asset(dest, encoded)
        rows.append({
            "resourceId": f"crucian_{name.removesuffix('.png').lower()}",
            "sourcePath": source,
            "sourceSha256": sha256(SOURCE / source),
            "productionPath": f"transition_visual_execution/v1_1/{dest}",
            "productionSha256": sha256(out_path),
            "resourceVersion": VERSION,
            "coordinateSpace": "cropped glyph ROI from 1254x1254 SCENE_CANVAS_PX_TOP_LEFT",
            "runtimeConsumer": "OrbGlyphFinalRenderer and corresponding GLSL sampler",
            "usagePolicy": "sample only for the crucian glyph profile; dynamically generated glyph alpha remains authoritative",
            "classification": "B_CROPPED_AND_BOUND_IN_GPU_FINAL_GLYPH_SHADER",
            "bytes": out_path.stat().st_size,
            "cropRectPx": list(crop),
        })

    timeline_source = "07_TIMELINE/SIX_FRAME_VISUAL_EXECUTION_TIMELINE.json"
    timeline = json_read(timeline_source)
    timeline_path = "TIMELINE.json"
    write_json(OUTPUT / timeline_path, {
        "schema": "water-world-v21-p0-02-timeline/1.0",
        "sourceSchema": timeline["schema"],
        "sourceSha256": sha256(SOURCE / timeline_source),
        "durationMs": 3200,
        "keyframeMs": [0, 320, 960, 1760, 2560, 3200],
        "recordingTimeMapStatus": timeline["recordingTimeMapStatus"],
    })
    rows.append(source_record(
        "six_frame_timeline", [timeline_source], timeline_path,
        "single elapsed runtime clock in milliseconds",
        "OrbGlyphTransitionController; OrbGlyphTransitionRenderer",
        "A_RETAIN_EXISTING_T0_PRESENT_AND_3200MS_CLOCK",
        "A_DIRECT_TIMING_CONTRACT",
    ))

    manifest = {
        "schema": "water-world-v21-production-asset-manifest/1.0",
        "resourceVersion": VERSION,
        "sourceMainSha": "4543f54dc5dc38a5b433fa9f32897b6724e4d574",
        "sourceResourceAdmission": "VISUAL_EXECUTION_RESOURCE_BLOCKED; history preserved; production calibration authorized by Work P0-02 R1.1",
        "productionAssetRoot": "transition_visual_execution/v1_1",
        "assetCount": len(rows),
        "sourceResourceGroups": {"objectBehaviors": 46, "particleGroups": 38, "authoredEnergyPaths": 15, "glyphStrokes": 43, "materialFields": 8, "durationMs": 3200},
        "assets": rows,
        "exclusions": [
            "V1.0/V1.1 ZIP archives",
            "reference storyboard PNG",
            "offline preview videos and images",
            "unselected trace candidates",
            "V1.0 Water Contribution Mask proxy",
            "V1.1 dissolved field images marked offline-only",
        ],
    }
    write_json(OUTPUT / "PRODUCTION_ASSET_MANIFEST.json", manifest)

    ledger = {
        "schema": "water-world-v21-resource-calibration-ledger/1.0",
        "taskId": "WATER_WORLD_V21_HIGH_FIDELITY_PRODUCTION_P0_02_R1_1",
        "resourceVersion": VERSION,
        "sourceAdmissionHistory": "V1.1 VISUAL_EXECUTION_RESOURCE_BLOCKED retained unchanged",
        "calibrations": [
            {"resourceId": "authored_energy_paths", "reason": "V1.1 offline comparison still reads as an orbital ring and uses static source anchors", "adjustment": "Runtime translates each authored path to a verified current T0 mask sample and current glyph target; its centerline/profile remains authored", "productionSha256": next(r["productionSha256"] for r in rows if r["resourceId"] == "authored_energy_paths")},
            {"resourceId": "source_path_bindings", "reason": "Offline binding records set insideSourceMask=true without live proof", "adjustment": "Discard static anchor claims; resolve source object and choose an actual current-mask sample at runtime", "productionSha256": next(r["productionSha256"] for r in rows if r["resourceId"] == "source_path_bindings")},
            {"resourceId": "crucian_glyph_strokes", "reason": "V1.1 reveal output exposed region-based progression", "adjustment": "Normalize the 43 chains to the generated glyph mask and build an arc-length progress map over its valid alpha coverage", "productionSha256": next(r["productionSha256"] for r in rows if r["resourceId"] == "crucian_glyph_strokes")},
            {"resourceId": "crystal_material_fields", "reason": "V1.1 material remains a flat offline composite", "adjustment": "Crop its eight fields to the V1.1 glyph support and bind each field to a named production fragment sampler; use the live T0 environment texture for refraction", "productionSha256": [r["productionSha256"] for r in rows if r["resourceId"].startswith("crucian_")]},
        ],
        "runtimeCalibration": "Source mask anchoring, live object IDs and target coordinates are validated against each current attempt and immutable T0 snapshot.",
    }
    artifacts = ROOT / "artifacts/water-world-v21-p0-02-r1_1/resources"
    artifacts.mkdir(parents=True, exist_ok=True)
    write_json(artifacts / "RESOURCE_CALIBRATION_LEDGER.json", ledger)

    print(json.dumps({
        "assetRoot": str(OUTPUT),
        "assetCount": len(rows),
        "bytes": sum((OUTPUT / asset["productionPath"].removeprefix("transition_visual_execution/v1_1/")).stat().st_size for asset in rows),
        "materialCrop": list(crop),
        "pathCount": len(path_by_id),
        "bindingCount": len(selected_bindings),
    }, indent=2))


if __name__ == "__main__":
    main()
