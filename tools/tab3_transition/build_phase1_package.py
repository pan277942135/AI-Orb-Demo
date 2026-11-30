#!/usr/bin/env python3
"""Build the Phase 1 resource and evidence ZIPs from frozen sources and real API36 captures."""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import shutil
import subprocess
import tempfile
import urllib.request
import zipfile
from pathlib import Path

from fontTools.ttLib import TTFont
from PIL import Image, ImageChops, ImageDraw, ImageFont

SCHEMA = "tab3-transition-phase1-resource-pack/1.3"
MASTER_REL = Path("app/src/main/assets/Water World：鲫鱼凝字六帧分镜.png")
SCENE_INPUT_REL = Path("releases/water-world-v2-v21/work1_5_scene_assembly/WATER_WORLD_V2_1_SCENE_ASSEMBLY_WORK2_INPUT.zip")
DELIVERY_REL = Path("releases/water-world-v2-v21/delivery/WATER_WORLD_V2_1_ASSETS.zip")
REGISTRY_REL = Path("releases/water-world-v2-v21/work1_5_scene_assembly/WATER_WORLD_V2_1/07_MANIFEST/ASSET_REUSE_AND_SUPPLEMENT_REGISTRY.json")
SCENE_ROOT_REL = Path("releases/water-world-v2-v21/work1_5_scene_assembly/WATER_WORLD_V2_1")
GROUND_TRUTH_REL = Path("releases/water-world-v2-v21/work1_6_structure_closure_android_gpu/02_GROUND_TRUTH/GROUND_TRUTH_MANIFEST.json")
CORE_MANIFEST_REL = Path("app/src/main/assets/orb_v3/manifest/ORB_V3_ASSET_MANIFEST.json")
CORE_SHA_REL = Path("app/src/main/assets/orb_v3/manifest/SHA256SUMS")
CATALOG_REL = Path("app/src/main/java/com/example/waterworld/transition/DemoSpeciesCatalog.kt")
RESIDENT_CONTRACT_REL = Path("app/src/main/java/com/example/waterworld/WaterWorldResidentContractV1.kt")
VOLUME_DIR_REL = Path("app/src/main/assets/orb_v3/volume")
OUT_REL = Path("releases/water-world-v2-v21/tab3_transition_p0_01_v1_3")
ZIP_RESOURCE = "TAB3_TRANSITION_RESOURCE_PACK_V1_3.zip"
ZIP_EVIDENCE = "TAB3_TRANSITION_EVIDENCE_V1_3.zip"
GOOGLE_FONTS_COMMIT = "5026800714d07231937d92eb4cceabf06e05d74e"
FONTS = {
    "MaShanZheng-Regular.ttf": {
        "url": f"https://raw.githubusercontent.com/google/fonts/{GOOGLE_FONTS_COMMIT}/ofl/mashanzheng/MaShanZheng-Regular.ttf",
        "sha256": "6d2546bb189c732a8ca29af9e22457b152387d158aa459e4ac2ce1e51788b7fb",
    },
    "MaShanZheng-OFL.txt": {
        "url": f"https://raw.githubusercontent.com/google/fonts/{GOOGLE_FONTS_COMMIT}/ofl/mashanzheng/OFL.txt",
        "sha256": "d7bdb1cee215b689e23c2f95672a6084c790542170648267a55114103d756a08",
    },
    "NotoSansSC-variable.ttf": {
        "url": f"https://raw.githubusercontent.com/google/fonts/{GOOGLE_FONTS_COMMIT}/ofl/notosanssc/NotoSansSC[wght].ttf",
        "sha256": "a3041811a78c361b1de50f953c805e0244951c21c5bd412f7232ef0d899af0da",
    },
    "NotoSansSC-OFL.txt": {
        "url": f"https://raw.githubusercontent.com/google/fonts/{GOOGLE_FONTS_COMMIT}/ofl/notosanssc/OFL.txt",
        "sha256": "1c05c68c34f9708415aada51f17e1b0092d2cea709bf4a94cd38114f9e73d7d9",
    },
}


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def write_json(path: Path, value: object) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def git(repo: Path, *args: str) -> str:
    return subprocess.check_output(["git", "-C", str(repo), *args], text=True).strip()


def ensure_font_sources(font_dir: Path) -> dict[str, Path]:
    font_dir.mkdir(parents=True, exist_ok=True)
    result: dict[str, Path] = {}
    for filename, metadata in FONTS.items():
        path = font_dir / filename
        if not path.is_file() or sha256(path) != metadata["sha256"]:
            request = urllib.request.Request(metadata["url"], headers={"User-Agent": "tab3-transition-phase1-audit"})
            with urllib.request.urlopen(request, timeout=90) as response:
                path.write_bytes(response.read())
        actual = sha256(path)
        if actual != metadata["sha256"]:
            raise ValueError(f"Pinned font source hash mismatch for {filename}: {actual}")
        result[filename] = path
    return result


def species_from_source(path: Path) -> list[dict]:
    matches = re.findall(r'DemoSpecies\((\d+),\s*"([^"]+)",\s*"([^"]+)"\)', path.read_text(encoding="utf-8"))
    if len(matches) != 15:
        raise ValueError(f"DemoSpeciesCatalog must remain at exactly 15 entries; found {len(matches)}")
    return [{"classIndex": int(index), "speciesKey": key, "displayNameZh": name} for index, key, name in matches]


def resident_mappings(path: Path) -> list[dict]:
    source = path.read_text(encoding="utf-8")
    pattern = re.compile(
        r'SegmentMapping\(\s*parentResidentId = "([^"]+)",\s*parentResidentGroup = "([^"]+)",\s*'
        r'segmentId = "([^"]+)",\s*segmentPass = "([^"]+)",\s*'
        r'segmentArcLengthStart = (-?[\d.]+)f,\s*segmentArcLengthEnd = (-?[\d.]+)f,\s*'
        r'localUvDirection = (-?[\d.]+)f,\s*localFlowPhaseOffset = (-?[\d.]+)f,\s*'
        r'continuityStatus = "([^"]+)"',
        re.MULTILINE,
    )
    entries = []
    for parent, group, segment, pass_id, start, end, uv, phase, continuity in pattern.findall(source):
        entries.append({
            "parentResidentId": parent,
            "parentResidentGroup": group,
            "segmentId": segment,
            "passId": pass_id,
            "segmentArcLengthStart": float(start),
            "segmentArcLengthEnd": float(end),
            "localUvDirection": float(uv),
            "localFlowPhaseOffset": float(phase),
            "continuityStatus": continuity,
        })
    if len(entries) != 13:
        raise ValueError(f"Frozen Resident contract must expose 13 SegmentMappings; parsed {len(entries)}")
    return entries


def font_coverage(font_path: Path) -> set[int]:
    font = TTFont(font_path)
    return set().union(*(set(table.cmap) for table in font["cmap"].tables))


def create_glyph_previews(
    species: list[dict],
    primary_path: Path,
    fallback_path: Path,
    output_dir: Path,
) -> tuple[dict, list[dict]]:
    primary_codepoints = font_coverage(primary_path)
    fallback_codepoints = font_coverage(fallback_path)
    primary_font = ImageFont.truetype(str(primary_path), 112)
    fallback_font = ImageFont.truetype(str(fallback_path), 112)
    output_dir.mkdir(parents=True, exist_ok=True)
    coverage: list[dict] = []
    previews: list[Path] = []
    for species_entry in species:
        text = species_entry["displayNameZh"]
        glyphs = []
        for char in text:
            primary_has = ord(char) in primary_codepoints
            fallback_has = ord(char) in fallback_codepoints
            if not primary_has and not fallback_has:
                raise ValueError(f"Both pinned fonts lack required species glyph U+{ord(char):04X} {char}")
            glyphs.append({
                "character": char,
                "codepoint": f"U+{ord(char):04X}",
                "primaryMaShanZheng": primary_has,
                "fallbackNotoSansSC": fallback_has,
                "selectedFont": "MaShanZheng-Regular.ttf" if primary_has else "NotoSansSC-variable.ttf",
            })
        font_widths = [primary_font.getlength(char) if item["primaryMaShanZheng"] else fallback_font.getlength(char) for char, item in zip(text, glyphs)]
        total_width = sum(font_widths)
        image = Image.new("RGBA", (768, 192), (5, 31, 41, 255))
        draw = ImageDraw.Draw(image)
        draw.rounded_rectangle((12, 12, 756, 180), radius=18, outline=(46, 206, 226, 180), width=2)
        x = (768 - total_width) / 2
        baseline = 132
        for char, item, char_width in zip(text, glyphs, font_widths):
            font = primary_font if item["primaryMaShanZheng"] else fallback_font
            draw.text((x, baseline), char, font=font, anchor="ls", fill=(232, 252, 255, 255), stroke_width=1, stroke_fill=(16, 120, 141, 255))
            x += char_width
        preview = output_dir / f"{species_entry['speciesKey']}.png"
        image.save(preview, format="PNG", optimize=True)
        image.close()
        previews.append(preview)
        coverage.append({**species_entry, "characters": glyphs, "complete": True, "previewPath": str(preview.relative_to(output_dir.parent.parent))})

    sheet = Image.new("RGB", (3 * 768, 5 * 236), (2, 14, 20))
    draw_sheet = ImageDraw.Draw(sheet)
    small_font = ImageFont.truetype(str(fallback_path), 22)
    for index, (entry, preview) in enumerate(zip(species, previews)):
        x = (index % 3) * 768
        y = (index // 3) * 236
        with Image.open(preview) as item:
            sheet.paste(item.convert("RGB"), (x, y))
        draw_sheet.text((x + 20, y + 195), f"{entry['classIndex']:02d}  {entry['speciesKey']}  {entry['displayNameZh']}", font=small_font, fill=(174, 224, 233))
    sheet_path = output_dir.parent / "15_species_glyph_previews.png"
    sheet.save(sheet_path, optimize=True)
    sheet.close()
    summary = {
        "speciesCount": len(coverage),
        "characterCount": sum(len(item["characters"]) for item in coverage),
        "primaryMissingGlyphs": sorted({c["character"] for item in coverage for c in item["characters"] if not c["primaryMaShanZheng"]}),
        "fallbackResolvedMissingGlyphs": sorted({c["character"] for item in coverage for c in item["characters"] if not c["primaryMaShanZheng"] and c["fallbackNotoSansSC"]}),
        "allSpeciesCovered": all(item["complete"] for item in coverage),
        "contactSheet": sheet_path.name,
    }
    return summary, coverage


def classify(draw: dict) -> str:
    object_id = draw["draw_id"]
    if object_id.startswith("WW_FISH_"):
        return "four_fish"
    if draw.get("material") == "resident":
        return "five_resident"
    if object_id == "background" or object_id.startswith("B"):
        return "environment"
    return "orb_core"


def category_indices(draws: list[dict], closure_root: Path, dependency_origins: dict[str, str]) -> dict[str, list[dict]]:
    categories: dict[str, list[dict]] = {key: [] for key in ("orb_core", "four_fish", "five_resident", "environment")}
    for draw in draws:
        category = classify(draw)
        scene_prefix = f"WATER_WORLD_V2_1/"
        mesh_rel = draw["mesh_path"]
        texture_rel = draw.get("texture_path")
        mesh_path = closure_root / mesh_rel
        if not mesh_path.is_file():
            raise FileNotFoundError(f"DrawBinding mesh is outside the frozen scene archive: {mesh_rel}")
        texture_sha = None
        if texture_rel:
            texture_path = closure_root / texture_rel
            if not texture_path.is_file():
                raise FileNotFoundError(f"DrawBinding texture is outside the frozen scene archive: {texture_rel}")
            texture_sha = sha256(texture_path)
            declared = draw.get("texture_sha256")
            if declared and texture_sha != declared:
                raise ValueError(f"DrawBinding texture SHA mismatch for {draw['draw_id']}: {texture_sha} != {declared}")
        categories[category].append({
            "drawId": draw["draw_id"],
            "passId": draw["pass_id"],
            "shaderProgram": draw["shader_program"],
            "material": draw["material"],
            "meshPath": f"03_SOURCE_ASSETS/source_closure/main_checkout/{scene_prefix}{mesh_rel}",
            "meshSha256": sha256(mesh_path),
            "texturePath": f"03_SOURCE_ASSETS/source_closure/main_checkout/{scene_prefix}{texture_rel}" if texture_rel else None,
            "textureSha256": texture_sha,
            "meshSourceOrigin": dependency_origins[f"{draw['draw_id']}:mesh_path"],
            "textureSourceOrigin": dependency_origins.get(f"{draw['draw_id']}:texture_path") if texture_rel else None,
            "confidence": draw.get("confidence"),
            "hypothesisStatus": draw.get("hypothesis_status"),
        })
    counts = {key: len(value) for key, value in categories.items()}
    if counts != {"orb_core": 29, "four_fish": 4, "five_resident": 13, "environment": 10}:
        raise ValueError(f"Frozen DrawBinding split mismatch: {counts}")
    return categories


def archive_extract(archive: Path, destination: Path) -> None:
    destination.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(archive) as zf:
        for item in zf.infolist():
            target_name = Path(item.filename)
            if target_name.is_absolute() or ".." in target_name.parts:
                raise ValueError(f"Unsafe source archive entry: {item.filename}")
        zf.extractall(destination)


def copy_file(source: Path, destination: Path) -> None:
    if not source.is_file():
        raise FileNotFoundError(source)
    destination.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(source, destination)


def materialize_current_scene_dependencies(repo: Path, draws: list[dict], archived_root: Path, package: Path) -> tuple[Path, dict[str, str]]:
    """Copy current Main DrawBindings and their exact referenced files beside the frozen input archive."""
    source_root = repo / SCENE_ROOT_REL
    destination_root = package / "03_SOURCE_ASSETS/source_closure/main_checkout/WATER_WORLD_V2_1"
    copy_file(source_root / "03_SCENE_GRAPH/draw_bindings.json", destination_root / "03_SCENE_GRAPH/draw_bindings.json")
    for relative in (
        "02_SUPPLEMENTED_ASSETS/materials/materials.json",
        "02_SUPPLEMENTED_ASSETS/materials/optical_config.json",
        "02_SUPPLEMENTED_ASSETS/lighting/lighting.json",
    ):
        copy_file(source_root / relative, destination_root / relative)
    origins: dict[str, str] = {}
    for draw in draws:
        for key in ("mesh_path", "texture_path"):
            relative = draw.get(key)
            if relative:
                current_file = source_root / relative
                archived_file = archived_root / relative
                if current_file.is_file():
                    chosen, origin = current_file, "CURRENT_MAIN_CHECKOUT"
                elif archived_file.is_file():
                    chosen, origin = archived_file, "FROZEN_WORK2_INPUT_ARCHIVE"
                else:
                    raise FileNotFoundError(f"Current DrawBinding dependency not found in Main or input archive: {relative}")
                if key == "texture_path" and draw.get("texture_sha256") and sha256(chosen) != draw["texture_sha256"]:
                    raise ValueError(f"Current DrawBinding texture SHA mismatch for {draw['draw_id']}: {relative}")
                copy_file(chosen, destination_root / relative)
                origins[f"{draw['draw_id']}:{key}"] = origin
    return destination_root, origins


def crop_keyframes(master: Path, output_dir: Path) -> list[dict]:
    semantics = [
        "Orb intact; fish, internal ecology, residents, background and bubbles visible.",
        "Energy starts; orb begins to dissolve while source forms remain traceable.",
        "Orb fully disperses into water, light streams and particles; environment remains.",
        "Energy starts aligning into the Chinese glyph stroke skeleton.",
        "Chinese glyph fills with ink, cyan crystal, white refraction and gold edges.",
        "Stable species name reveal with sparse droplets and caustics; original orb absent.",
    ]
    crops = [(14, 122, 337, 748), (352, 122, 675, 748), (689, 122, 1012, 748), (14, 790, 337, 1416), (352, 790, 675, 1416), (689, 790, 1012, 1416)]
    output_dir.mkdir(parents=True, exist_ok=True)
    result = []
    with Image.open(master) as image:
        if image.size != (1024, 1536):
            raise ValueError(f"High fidelity master dimension changed: {image.size}")
        for index, box in enumerate(crops, start=1):
            frame = image.crop(box)
            path = output_dir / f"KF{index:02d}.png"
            frame.save(path, format="PNG", optimize=True)
            frame.close()
            result.append({
                "keyframeId": f"KF{index:02d}",
                "semantic": semantics[index - 1],
                "time_ms": None,
                "sourcePath": "01_HIGH_FIDELITY/master/HIGH_FIDELITY_MASTER.png",
                "cropBoxLTRB": list(box),
                "cropOnly": True,
                "derivedSha256": sha256(path),
                "path": str(path.relative_to(output_dir.parent.parent)),
            })
    return result


def find_capture_entries(api36_run: Path | None, expected_source_sha: str | None = None, expected_binding_sha: str | None = None) -> tuple[list[dict], dict]:
    if api36_run is None:
        return [], {"status": "NOT_CAPTURED", "blocker": "No processed hosted API36 capture was supplied; no masks were fabricated."}
    manifest = json.loads((api36_run / "05_MASK_EVIDENCE/mask_manifest.json").read_text(encoding="utf-8"))
    report = json.loads((api36_run / "07_TEST_EVIDENCE/test_report.json").read_text(encoding="utf-8"))
    if report.get("status") not in {"PASS", "PARTIAL"}:
        return manifest.get("entries", []), {"status": "FAILED", "blocker": "API36 GLES capture or exact T=0 render parity did not pass.", "report": report}
    if (
        report.get("rawGpuCaptureCount") != 78
        or report.get("coreVolumeDensitySliceCount") != 32
        or report.get("glStateRestoreProbeCount") != 4
    ):
        raise ValueError("API36 report must include 78 core captures, 32 volume layers, and four GL-state probes")
    if expected_source_sha and report.get("workflowSha") != expected_source_sha:
        return manifest.get("entries", []), {"status": "FAILED", "blocker": "API36 capture workflow SHA does not match the package source HEAD.", "report": report}
    if expected_binding_sha and report.get("drawBindingSha256") != expected_binding_sha:
        return manifest.get("entries", []), {"status": "FAILED", "blocker": "API36 capture DrawBindings SHA does not match current Main.", "report": report}
    entries = manifest.get("entries", [])
    count_types = {
        kind: sum(1 for item in entries if item.get("maskType") == kind and item.get("status") == "CAPTURED")
        for kind in ("PROJECTED_COVERAGE_MASK", "SOURCE_ALPHA_MASK", "CONTRIBUTION_MASK", "RESIDENT_SEGMENT_MASK")
    }
    if count_types != {"PROJECTED_COVERAGE_MASK": 56, "SOURCE_ALPHA_MASK": 4, "CONTRIBUTION_MASK": 5, "RESIDENT_SEGMENT_MASK": 13}:
        raise ValueError(f"API36 mask closure incomplete: {count_types}")
    return entries, {"status": report["status"], "report": report, "counts": count_types}


def validate_captured_mask_files(package: Path, entries: list[dict], manifest: dict) -> None:
    import struct

    counts = {"PROJECTED_COVERAGE_MASK": 0, "SOURCE_ALPHA_MASK": 0, "CONTRIBUTION_MASK": 0, "RESIDENT_SEGMENT_MASK": 0}
    residents = []
    for entry in entries:
        if entry.get("status") != "CAPTURED":
            continue
        object_id = entry["objectId"]
        mask_type = entry["maskType"]
        if object_id == "CoreVolume3D":
            relative = Path("04_GPU_MASKS/orb_core/CoreVolume3D_density.png")
        elif mask_type == "RESIDENT_SEGMENT_MASK":
            relative = Path(f"04_GPU_MASKS/resident_segments/independent/{object_id}.png")
        elif mask_type == "SOURCE_ALPHA_MASK":
            relative = Path(f"04_GPU_MASKS/four_fish/source_alpha/{object_id}.png")
        elif mask_type == "PROJECTED_COVERAGE_MASK":
            category = "four_fish" if object_id.startswith("WW_FISH_") else "resident_segments" if entry.get("material") == "resident" else "environment_keep" if object_id == "background" or object_id.startswith("B") else "orb_core"
            relative = Path(f"04_GPU_MASKS/{category}/{object_id}.png")
            if category == "resident_segments":
                residents.append(relative)
        elif mask_type == "CONTRIBUTION_MASK":
            relative = Path(f"04_GPU_MASKS/orb_core/contributions/{object_id}.png")
        else:
            continue
        file = package / relative
        if not file.is_file() or entry.get("renderSha256") != sha256(file):
            raise ValueError(f"GPU mask output hash mismatch: {relative}")
        header = file.read_bytes()[:26]
        width, height, depth, color_type = struct.unpack(">IIBB", header[16:26])
        if (width, height, depth, color_type) != (1254, 1254, 8, 0):
            raise ValueError(f"GPU mask is not a 1254x1254 8-bit grayscale PNG: {relative}")
        with Image.open(file) as mask:
            if mask.mode != "L" or mask.size != (1254, 1254):
                raise ValueError(f"GPU mask mode or size mismatch: {relative}, {mask.mode}, {mask.size}")
        counts[mask_type] += 1
    expected_counts = {"PROJECTED_COVERAGE_MASK": 56, "SOURCE_ALPHA_MASK": 4, "CONTRIBUTION_MASK": 5, "RESIDENT_SEGMENT_MASK": 13}
    if counts != expected_counts:
        raise ValueError(f"Packaged mask count mismatch: {counts}")
    if len(residents) != 13 or len(list((package / "04_GPU_MASKS/resident_groups").glob("*_union.png"))) != 5:
        raise ValueError("Packaged Resident Segment or Group Union masks are incomplete")
    resident_entries = [entry for entry in entries if entry.get("maskType") == "RESIDENT_SEGMENT_MASK" and entry.get("status") == "CAPTURED"]
    segment_files = {path.stem: path for path in (package / "04_GPU_MASKS/resident_segments/independent").glob("*.png")}
    if set(segment_files) != {entry["objectId"] for entry in resident_entries}:
        raise ValueError("Packaged independent Resident Segment mask identity mismatch")
    unions = {path.stem.removesuffix("_union"): path for path in (package / "04_GPU_MASKS/resident_groups").glob("*_union.png")}
    if set(unions) != {"G01", "G02", "A01", "A02", "C01"}:
        raise ValueError("Packaged Resident Group Union identity mismatch")
    for group, union_path in unions.items():
        sources = [path for object_id, path in segment_files.items() if object_id.startswith(group + "_")]
        if not sources:
            raise ValueError(f"Resident group {group} has no independent segments")
        with Image.open(sources[0]) as first:
            derived = first.convert("L")
        for source in sources[1:]:
            with Image.open(source) as opened:
                derived = ImageChops.lighter(derived, opened.convert("L"))
        with Image.open(union_path) as union_image:
            if ImageChops.difference(derived, union_image.convert("L")).getbbox() is not None:
                raise ValueError(f"Packaged Resident Group Union differs from independent segments: {group}")
        derived.close()

    volume_slices = manifest.get("coreVolumeDensitySlices") or []
    if len(volume_slices) != 32 or {entry.get("sliceIndex") for entry in volume_slices} != set(range(32)):
        raise ValueError("Packaged manifest must contain all 32 runtime GPU Core Volume layer captures")
    core_density_entry = next(
        (entry for entry in entries if entry.get("objectId") == "CoreVolume3D" and entry.get("maskType") == "CONTRIBUTION_MASK"),
        None,
    )
    if core_density_entry is None:
        raise ValueError("Packaged evidence is missing the CoreVolume3D density contribution capture")
    for entry in volume_slices:
        index = entry["sliceIndex"]
        relative = Path(f"04_GPU_MASKS/core_volume_slices/z{index:02d}.png")
        file = package / relative
        if not file.is_file() or entry.get("renderSha256") != sha256(file):
            raise ValueError(f"Packaged GPU Core Volume density layer SHA failure: {relative}")
        if (
            entry.get("maskType") != "CORE_VOLUME_DENSITY_SLICE"
            or entry.get("status") != "CAPTURED"
            or entry.get("sourceSha256") != core_density_entry.get("sourceSha256")
            or entry.get("fboComplete") is not True
            or entry.get("glError") != "GL_NO_ERROR"
        ):
            raise ValueError(f"Packaged GPU Core Volume density layer metadata mismatch: {relative}")
        width, height, depth, color_type = struct.unpack(">IIBB", file.read_bytes()[16:26])
        if (width, height, depth, color_type) != (256, 256, 8, 0):
            raise ValueError(f"Packaged GPU Core Volume density layer dimensions/format mismatch: {relative}")
        with Image.open(file) as image:
            histogram = image.convert("L").histogram()
            if sum(histogram[1:]) == 0 or sum(histogram[1:]) != entry.get("nonzeroPixelCount"):
                raise ValueError(f"Packaged GPU Core Volume density layer is blank or count mismatched: {relative}")


def add_source_assets(repo: Path, package: Path, categories: dict[str, list[dict]], fonts: dict[str, Path], species: list[dict]) -> dict:
    source_base = package / "03_SOURCE_ASSETS"
    for category, references in categories.items():
        destination = source_base / category
        destination.mkdir(parents=True, exist_ok=True)
        write_json(destination / "SOURCE_REFERENCES.json", {"drawCount": len(references), "assets": references})
    volume_dir = source_base / "core_volume_3d"
    volume_source = repo / VOLUME_DIR_REL
    slices = sorted(volume_source.glob("fluid_color_z*.webp"))
    if len(slices) != 32:
        raise ValueError(f"Expected exactly 32 Core Volume spatial Z slices; found {len(slices)}")
    declared_sums = {}
    for line in (repo / CORE_SHA_REL).read_text(encoding="utf-8").splitlines():
        parts = line.strip().split(maxsplit=1)
        if len(parts) == 2:
            declared_sums[parts[1].lstrip("* ")] = parts[0]
    slice_entries = []
    for path in slices:
        actual_sha = sha256(path)
        expected_sha = declared_sums.get(f"volume/{path.name}")
        if expected_sha is None or actual_sha != expected_sha:
            raise ValueError(f"Core Volume slice lock mismatch for {path.name}: {actual_sha} != {expected_sha}")
        copy_file(path, volume_dir / path.name)
        slice_entries.append({"path": str((volume_dir / path.name).relative_to(package)), "sha256": actual_sha, "bytes": path.stat().st_size, "semantics": "SPATIAL_Z_SLICE_NOT_TIME_FRAME"})
    copy_file(repo / CORE_MANIFEST_REL, volume_dir / "ORB_V3_ASSET_MANIFEST.json")
    copy_file(repo / CORE_SHA_REL, volume_dir / "SHA256SUMS")

    font_dest = source_base / "fonts"
    for name, source in fonts.items():
        copy_file(source, font_dest / name)
    preview_dir = font_dest / "glyph_previews"
    preview_summary, coverage = create_glyph_previews(
        species,
        font_dest / "MaShanZheng-Regular.ttf",
        font_dest / "NotoSansSC-variable.ttf",
        preview_dir,
    )
    font_hashes = {name: sha256(font_dest / name) for name in fonts}
    audit = {
        "licenseStandard": "SIL OPEN FONT LICENSE 1.1",
        "googleFontsCommit": GOOGLE_FONTS_COMMIT,
        "fonts": [
            {"name": "Ma Shan Zheng", "asset": "MaShanZheng-Regular.ttf", "license": "MaShanZheng-OFL.txt", "sha256": font_hashes["MaShanZheng-Regular.ttf"], "licenseSha256": font_hashes["MaShanZheng-OFL.txt"], "coverageRole": "primary"},
            {"name": "Noto Sans SC", "asset": "NotoSansSC-variable.ttf", "license": "NotoSansSC-OFL.txt", "sha256": font_hashes["NotoSansSC-variable.ttf"], "licenseSha256": font_hashes["NotoSansSC-OFL.txt"], "coverageRole": "per-glyph fallback when Ma Shan Zheng lacks a character"},
        ],
        "coverage": preview_summary,
        "runtimeFontChangeThisPhase": False,
    }
    write_json(font_dest / "font_license_and_coverage.json", audit)
    write_json(font_dest / "glyph_coverage_matrix.json", {"species": coverage, "allCovered": preview_summary["allSpeciesCovered"]})
    return {"sliceEntries": slice_entries, "fontAudit": audit, "coverage": coverage, "fontHashes": font_hashes}


def mask_path_for(draw_id: str, category: str) -> str:
    folder = {"orb_core": "orb_core", "four_fish": "four_fish", "five_resident": "resident_segments", "environment": "environment_keep"}[category]
    return f"04_GPU_MASKS/{folder}/{draw_id}.png"


def deterministic_seed(binding_sha: str, source_group_id: str) -> int:
    digest = hashlib.sha256(f"TAB3_TRANSITION_P0_01_V1_3:{binding_sha}:{source_group_id}".encode("utf-8")).hexdigest()
    return int(digest[:8], 16) & 0x7FFFFFFF


def make_contracts(
    package: Path,
    repo: Path,
    draws: list[dict],
    categories: dict[str, list[dict]],
    resident_map: list[dict],
    species: list[dict],
    glyph_coverage: list[dict],
    api_status: dict,
    entries: list[dict],
    source_lock: dict,
    binding_sha: str,
    layer_descriptors: list[dict],
    font_audit: dict,
) -> None:
    capture_available = api_status["status"] in {"PASS", "PARTIAL"}
    contracts = package / "06_TRANSITION_CONTRACTS"
    contracts.mkdir(parents=True, exist_ok=True)
    pass_order = json.loads((package / "02_SCENE_MANIFEST/draw_bindings.json").read_text(encoding="utf-8"))["pass_order"]
    by_id = {draw["draw_id"]: draw for draw in draws}
    mask_by_key = {(entry.get("objectId"), entry.get("maskType")): entry for entry in entries if entry.get("status") == "CAPTURED"}
    core_volume_slice_entries = []
    manifest_path = package / "05_MASK_EVIDENCE/mask_manifest.json"
    if capture_available and manifest_path.is_file():
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        core_volume_slice_entries = [
            {
                "sliceIndex": entry["sliceIndex"],
                "path": entry["path"],
                "sha256": entry.get("renderSha256"),
                "sourceSha256": entry.get("sourceSha256"),
            }
            for entry in sorted(manifest.get("coreVolumeDensitySlices", []), key=lambda item: item["sliceIndex"])
        ]

    core_groups = [
        {"layerId": "GlassBack", "drawIds": [d["draw_id"] for d in draws if d["pass_id"] == "03_SPHERE_BACK"]},
        {"layerId": "WaterInterior", "drawIds": [d["draw_id"] for d in draws if d["pass_id"] == "04_WATER_INTERIOR"]},
        {"layerId": "CoreVolume3D", "drawIds": ["CoreVolume3D"], "passId": "04_WATER_INTERIOR"},
        {"layerId": "FarEcology", "drawIds": [d["draw_id"] for d in draws if d["pass_id"] == "05_FAR_ECOLOGY"]},
        {"layerId": "CausticsLighting", "drawIds": [d["draw_id"] for d in draws if d["pass_id"] == "06_LIGHTING"]},
        {"layerId": "NearEcology", "drawIds": [d["draw_id"] for d in draws if d["pass_id"] == "08_NEAR_ECOLOGY"]},
        {"layerId": "GlassFront", "drawIds": [d["draw_id"] for d in draws if d["pass_id"] == "09_SPHERE_FRONT"]},
    ]
    for layer in core_groups:
        layer["maskPaths"] = [mask_path_for(draw_id, "orb_core") if draw_id != "CoreVolume3D" else "04_GPU_MASKS/orb_core/CoreVolume3D_density.png" for draw_id in layer["drawIds"]]
    architecture = {
        "schema": "tab3-transition-architecture-contract/1.3",
        "phase": "PHASE_1_ARCHITECTURE_RESOURCE_FREEZE_ONLY",
        "runtimeImplementationInThisPhase": False,
        "resourceVersion": "TAB3_TRANSITION_P0_01_V1_3",
        "sourceLock": source_lock,
        "canvas": {"width": 1254, "height": 1254, "coordinateOrigin": "TOP_LEFT_PNG"},
        "drawBindingCounts": {"total": len(draws), "orbCore": len(categories["orb_core"]), "fourFish": len(categories["four_fish"]), "residentSegments": len(categories["five_resident"]), "environment": len(categories["environment"]), "equation": "29 + 4 + 13 + 10 = 56"},
        "renderPassOrder": pass_order,
        "sceneDomains": [
            {"domain": "EnvironmentKeep", "drawIds": [d["draw_id"] for d in draws if classify(d) == "environment"], "preserveBackgroundBokeh": True, "preserveForegroundBokeh": True, "outerBubbleCount": 9,
             "baseBackgroundMask": "04_GPU_MASKS/environment_keep/background.png" if capture_available else None,
             "backgroundBokehSource": {"renderer": "WaterWorldStaticRenderer.renderBokehLayer", "layer": "BG", "passId": "01_BACKGROUND", "opticalNode": "bokeh", "drawBinding": False},
             "foregroundBokehSource": {"renderer": "WaterWorldStaticRenderer.renderBokehLayer", "layer": "FG", "passId": "11_FINAL_COMPOSITE", "opticalNode": "bokeh", "drawBinding": False},
             "outerBubbleMaskPaths": [f"04_GPU_MASKS/environment_keep/{d['draw_id']}.png" for d in draws if d["draw_id"].startswith("B")]},
            {"domain": "OrbCore", "layers": core_groups},
            {"domain": "FourFish", "drawIds": [d["draw_id"] for d in draws if d["draw_id"].startswith("WW_FISH_")], "independentSources": True},
            {"domain": "FiveResident", "parentCount": 5, "segmentCount": 13, "segments": resident_map, "groupUnionsDerivedFromCapturedSegments": True},
            {"domain": "TransitionOutput", "particleSourceGroups": ["OrbCore", "FourFish", "ResidentSegments"], "energyStreams": "Phase 2 geometry contract only", "glyph": "selected DemoSpeciesCatalog target"},
        ],
        "maskTypeContract": ["SOURCE_ALPHA_MASK", "PROJECTED_COVERAGE_MASK", "RESIDENT_SEGMENT_MASK", "SCENE_VISIBLE_MASK", "CONTRIBUTION_MASK", "CORE_VOLUME_DENSITY_SLICE"],
        "sceneVisiblePolicy": "UNKNOWN until depth-correct isolation is independently evidenced",
        "particleCount": None,
        "sourceFiles": {"drawBindingsSha256": binding_sha, "maskManifest": "05_MASK_EVIDENCE/mask_manifest.json" if capture_available else "NOT_CAPTURED"},
    }
    write_json(contracts / "architecture_contract.json", architecture)

    reuse_rows = [
        ("app/src/main/java/com/example/orb/scene/OrbFluidVolumeRenderer.kt", "Reuse actual GL_TEXTURE_3D and drawVolumeOnly entry point with 32 spatial Z slices.", "CORE_DENSITY diagnostic now exports linear accumulated opacity; production mode remains unchanged."),
        ("app/src/main/java/com/example/orb/gl/CoreFluidShaders.kt", "Reuse existing raymarch shader and its isolated CoreDiagMode dispatch.", "Only CORE_DENSITY diagnostic branch changes; production composite branch is untouched."),
        ("app/src/main/java/com/example/waterworld/WaterWorldRenderGraph.kt", "Reuse all 11 existing ordered passes and 5 optical nodes.", "No pass order or ordinary output changes."),
        ("app/src/main/java/com/example/waterworld/WaterWorldStaticRenderer.kt", "Reuse loaded DrawBindings, production mesh/texture cache, resident, fish, water, glass, caustics and T=0 frame path.", "New diagnostic capture entry points; ordinary FINAL_SCENE parity captured against parent Main."),
        ("app/src/main/java/com/example/waterworld/WaterWorldRenderTargetPool.kt", "Reuse pooled render targets and add one lazy R8/RGBA8 diagnostic mask target.", "No per-object framebuffer allocation; target released with the renderer."),
        ("app/src/main/java/com/example/waterworld/WaterWorldSceneBindings.kt", "Reuse frozen scene bindings, optical configuration and source asset paths.", "No asset reassignment or production material rewrite."),
        ("app/src/main/java/com/example/waterworld/WaterWorldDynamicFrameSnapshot.kt", "Reuse immutable dynamic frame; capture requires exact static T=0.", "No motion parameter or production state changed."),
        ("app/src/main/java/com/example/waterworld/WaterWorldMotionEvaluator.kt", "Reuse evaluator for a deterministic static reference snapshot.", "No motion rates or loops introduced."),
        ("app/src/main/java/com/example/waterworld/WaterWorldResidentContractV1.kt", "Reuse all frozen five Resident / thirteen Segment arc-length, UV and phase mappings.", "No mesh edits, bridging, or interpolation."),
        ("app/src/main/java/com/example/waterworld/transition/DemoSpeciesCatalog.kt", "Reuse frozen fifteen species and existing seeded non-repeating random selector.", "No classifier, database, or species list changes."),
        ("app/src/main/java/com/example/waterworld/transition/OrbGlyphTransitionController.kt", "Audit the existing 2300ms MVP state machine and six historical checkpoints.", "No Phase 2 transition animation implementation or timing assignment to storyboard frames."),
        ("app/src/main/java/com/example/waterworld/transition/OrbGlyphTransitionRenderer.kt", "Audit single-source capture, transition status and existing overlay orchestration.", "No rewrite or new Transition Runtime in Phase 1."),
        ("app/src/main/java/com/example/waterworld/transition/OrbGlyphParticleRenderer.kt", "Audit current particle VBO upload, draw path and source capture lifecycle.", "No particle rendering or production visual change."),
        ("app/src/main/java/com/example/waterworld/transition/OrbGlyphShaders.kt", "Audit the existing MVP particle and text-mask shader variants.", "No new glyph material or replacement shader in this phase."),
        ("app/src/main/java/com/example/waterworld/transition/OrbGlyphParticleData.kt", "Audit current 4096-particle Vogel-disk source and deterministic target assignment.", "Count remains a legacy MVP fact; it is not frozen in Phase 1 contracts."),
        ("app/src/main/java/com/example/waterworld/transition/OrbGlyphTextMaskFactory.kt", "Audit existing 1024x256 mask and Android sans-serif-medium.", "Pack licensed font previews only; existing runtime font remains unchanged in this phase."),
        ("app/src/main/java/com/example/waterworld/transition/OrbGlyphFinalRenderer.kt", "Audit the current text-mask composite output and final-state rendering.", "No new Phase 2 glyph material or shader implementation."),
    ]
    source_map = []
    for path, reuse, boundary in reuse_rows:
        full = repo / path
        source_map.append({
            "path": path, "exists": full.is_file(), "sha256": sha256(full) if full.is_file() else None,
            "existingCapability": reuse, "gap": boundary, "reuse": reuse, "phaseBoundary": boundary,
        })
    if any(not item["exists"] for item in source_map):
        raise FileNotFoundError("One or more mandatory reuse audit sources are missing")
    write_json(contracts / "source_code_reuse_map.json", {"schema": "tab3-transition-source-code-reuse-audit/1.3", "files": source_map})

    transition_layers = layer_descriptors
    transition_contract = {
        "schema": "tab3-transition-source-contract/1.3",
        "TransitionSceneManifest": {
            "mainSha": source_lock["mainSourceSha"],
            "highFidelitySha256": source_lock["highFidelitySha256"],
            "drawBindingSha256": binding_sha,
            "canvas": [1254, 1254],
            "layerList": [layer["layerId"] for layer in core_groups],
            "maskManifest": "05_MASK_EVIDENCE/mask_manifest.json" if capture_available else None,
            "coreVolumeManifest": "03_SOURCE_ASSETS/core_volume_3d/ORB_V3_ASSET_MANIFEST.json",
            "resourceVersion": "TAB3_TRANSITION_P0_01_V1_3",
        },
        "TransitionLayerDescriptor": transition_layers,
        "FishTransitionSource": [],
        "ResidentSegmentSource": [],
        "OrbCoreLayerSource": core_groups,
        "ParticleGroupSource": [],
        "EnergyStreamSource": [],
        "GlyphTarget": {"catalogPath": str(CATALOG_REL), "catalogSha256": sha256(repo / CATALOG_REL), "species": species, "targetId": "GlyphTarget:selectedSpecies", "textMaterial": "Phase 2"},
    }
    for draw in draws:
        category = classify(draw)
        mask_path = mask_path_for(draw["draw_id"], category)
        if category == "four_fish":
            alpha_entry = mask_by_key.get((draw["draw_id"], "SOURCE_ALPHA_MASK"), {})
            coverage_entry = mask_by_key.get((draw["draw_id"], "PROJECTED_COVERAGE_MASK"), {})
            transition_contract["FishTransitionSource"].append({
                "fishId": draw["draw_id"], "originalMesh": draw["mesh_path"], "originalTexture": draw.get("texture_path"),
                "meshSha256": next(ref["meshSha256"] for ref in categories["four_fish"] if ref["drawId"] == draw["draw_id"]),
                "textureSha256": draw.get("texture_sha256"), "renderPass": draw["pass_id"],
                "alphaCutoff": draw.get("alpha_cutoff"), "sphereClip": draw.get("sphere_clip"),
                "alphaSourceSha256": alpha_entry.get("sourceTextureSha256"), "sourceAlphaMask": f"04_GPU_MASKS/four_fish/source_alpha/{draw['draw_id']}.png" if capture_available else None,
                "transform": draw["model"], "fishMotionState": coverage_entry.get("fishMotion"),
                "motionSnapshot": coverage_entry.get("motionSnapshot") if capture_available else None,
                "renderMask": mask_path if capture_available else None, "sourceConfidence": draw.get("confidence"),
            })
        elif category == "five_resident":
            mapping = next((entry for entry in resident_map if entry["segmentId"] == draw["draw_id"]), None)
            if mapping is None:
                raise ValueError(f"Resident Segment mapping missing for {draw['draw_id']}")
            transition_contract["ResidentSegmentSource"].append({**mapping, "mesh": draw["mesh_path"], "mask": mask_path if capture_available else None, "confidence": draw.get("confidence"), "sourceSha256": mask_by_key.get((draw["draw_id"], "PROJECTED_COVERAGE_MASK"), {}).get("sourceSha256")})
        elif category == "orb_core":
            transition_contract["ParticleGroupSource"].append({
                "particleGroupId": f"{category}:{draw['draw_id']}", "sourceObjectId": draw["draw_id"],
                "sourceMask": mask_path if capture_available else None, "sourceTransform": draw["model"],
                "deterministicSeed": deterministic_seed(binding_sha, f"{category}:{draw['draw_id']}"), "targetReference": "GlyphTarget:selectedSpecies", "particleCount": None,
                "sourceIdentityPreserved": True,
            })
    for fish in transition_contract["FishTransitionSource"]:
        transition_contract["ParticleGroupSource"].append({
            "particleGroupId": f"four_fish:{fish['fishId']}", "sourceObjectId": fish["fishId"], "sourceMask": fish["sourceAlphaMask"],
            "sourceTransform": fish["transform"], "deterministicSeed": deterministic_seed(binding_sha, f"four_fish:{fish['fishId']}"), "targetReference": "GlyphTarget:selectedSpecies", "particleCount": None,
            "sourceIdentityPreserved": True,
        })
    for resident_group in sorted({entry["parentResidentGroup"] for entry in resident_map}):
        transition_contract["ParticleGroupSource"].append({
            "particleGroupId": f"resident:{resident_group}", "sourceObjectId": resident_group,
            "sourceMask": f"04_GPU_MASKS/resident_groups/{resident_group}_union.png" if capture_available else None,
            "sourceSegmentIds": [entry["segmentId"] for entry in resident_map if entry["parentResidentGroup"] == resident_group],
            "sourceTransform": "per-segment transforms in ResidentSegmentSource", "deterministicSeed": deterministic_seed(binding_sha, f"resident:{resident_group}"),
            "targetReference": "GlyphTarget:selectedSpecies", "particleCount": None, "sourceIdentityPreserved": True,
        })
    for group in transition_contract["ParticleGroupSource"]:
        transition_contract["EnergyStreamSource"].append({
            "sourceObject": group["sourceObjectId"], "sourceGroup": group["particleGroupId"],
            "sourceSegment": group.get("sourceSegmentIds"), "sourceParticleGroup": group["particleGroupId"],
            "targetGlyph": "GlyphTarget:selectedSpecies", "streamGeometryReference": "PHASE_2_TBD",
            "implementationStatus": "PHASE_2_TBD",
        })
    write_json(contracts / "transition_source_contract.json", transition_contract)
    write_json(contracts / "glyph_source_contract.json", {
        "schema": "tab3-glyph-source-contract/1.3", "catalog": species,
        "selector": "DemoSpeciesCatalog.selectNextSpecies(previousClassIndex, seed)",
        "fontLicenseStandard": font_audit["licenseStandard"],
        "fontAssets": font_audit["fonts"],
        "fontCoverage": glyph_coverage,
        "previewDirectory": "03_SOURCE_ASSETS/fonts/glyph_previews/",
        "previewCount": len(species),
        "fontPreviewOnly": True,
        "runtimeFontChangeThisPhase": False,
        "glyphMaterial": "PHASE_2_TBD",
    })
    write_json(contracts / "particle_source_contract.json", {
        "schema": "tab3-particle-source-contract/1.3",
        "groups": transition_contract["ParticleGroupSource"],
        "particleCount": None,
        "deterministicSeedPolicy": "SHA256(TAB3_TRANSITION_P0_01_V1_3 || DrawBindings SHA256 || ParticleGroupId), first 31 bits; per-group values are included above",
        "sourceIdentitiesMustRemainSeparate": True,
        "legacyMvp4096CountIsNotFrozen": True,
    })
    write_json(contracts / "energy_stream_contract.json", {
        "schema": "tab3-energy-stream-contract/1.3",
        "streams": transition_contract["EnergyStreamSource"],
        "geometryImplementation": "PHASE_2_TBD",
    })
    write_json(contracts / "architecture_contract.json", architecture)
    development = [
        "# Transition 开发合同冻结",
        "",
        "本目录为 Phase 1 架构、来源和数据接口冻结。Phase 2 才能实现 Transition Runtime、Orb 解体、液态鱼、Resident 解体、Energy Stream 与 Glyph Formation。",
        "",
        "## 固定来源",
        "",
        f"- Draw Binding: `{binding_sha}`；56 个对象来自当前真实 Render Binding。",
        "- 场景对象数量：29 Core + 4 Fish + 13 Resident Segment + 10 Environment。",
        "- Core Volume：独立 32 个 SPATIAL_Z_SLICE_NOT_TIME_FRAME WebP，继续复用 `drawVolumeOnly` / GL_TEXTURE_3D。",
        "- T=0 Mask 使用同一不可变 WaterWorldDynamicFrameSnapshot；SCENE_VISIBLE 在无深度隔离证据时保持 UNKNOWN。",
        "- 玻璃、水体、Caustics 与 Core Volume 使用 CONTRIBUTION_MASK；不得把它们称作普通轮廓。",
        "- Four Fish 保留四份独立 Source Alpha 和 Render Coverage；Resident 保留 13 份 Segment Mask，五份 Group Union 只由实捕 Segment 像素最大值合成。",
        "- ParticleGroupSource 的 count/seed 均未冻结；不得把来源汇成不可追踪的统一粒子池。",
        "- 六帧母版只确定视觉顺序；`time_ms` 全部为 null。历史 MVP 2300ms checkpoints 不映射到母版。",
        "- 15 类 Species 与现有 seeded selector 冻结；字体资产和预览通过 OFL 审计，但运行时字体变更属于 Phase 2。",
        "",
        "## Phase 1 禁止边界",
        "",
        "不修改正常 Orb 参数、11 Pass 顺序、光学正常输出、鱼/Resident 网格、2300ms 旧 MVP、4096 粒子、页面布局，不开发新解体动画或字形材质。",
        "",
        f"Mask capture 状态：`{api_status['status']}`。",
    ]
    (contracts / "development_contract.md").write_text("\n".join(development) + "\n", encoding="utf-8")
    architecture_md = [
        "# Water World Transition Architecture Contract",
        "",
        "## Frozen graph",
        "",
        "```text\nTransitionScene\n├── EnvironmentKeep: BaseBackground + BackgroundBokeh + ForegroundBokeh + B01-B09\n├── OrbCore: GlassBack + WaterInterior + CoreVolume3D + FarEcology + CausticsLighting + NearEcology + GlassFront\n├── FourFish: WW_FISH_01..04, independent sources\n├── FiveResident: G01, G02, A01, A02, C01; 13 independent segments\n└── TransitionOutput: source-separated particle groups + EnergyStreams + GlyphPath/SDF/Material (Phase 2)\n```",
        "",
        "## Draw and pass closure",
        "",
        f"Current Main DrawBindings contain {len(draws)} objects across {len(pass_order)} canonical passes. The verified split is 29 + 4 + 13 + 10 = 56. CoreVolume3D is a separate 04_WATER_INTERIOR sub-pass and is excluded from that count.",
        "",
        "## Capture contract",
        "",
        "Masks are isolated through the renderer's pooled diagnostic FBO and written as 1254x1254, 8-bit grayscale, anti-aliased PNG. GL bottom-left rows are flipped to PNG top-left. Source Alpha, Projected Coverage, Scene Visible and Contribution are different semantics. Scene Visible remains UNKNOWN until depth-correct isolation is proven.",
        "",
        "## Phase boundary",
        "",
        "This freezes sources and interfaces only. Runtime transition geometry, new animation timing, particle counts, and glyph material remain Phase 2 decisions.",
    ]
    (contracts / "architecture_contract.md").write_text("\n".join(architecture_md) + "\n", encoding="utf-8")


def build_checksums(package: Path) -> None:
    checksum_path = package / "00_SOURCE_LOCK/SHA256SUMS"
    lines = []
    for path in sorted(p for p in package.rglob("*") if p.is_file() and p != checksum_path and p.name != "resource_manifest.json"):
        lines.append(f"{sha256(path)}  {path.relative_to(package).as_posix()}")
    checksum_path.write_text("\n".join(lines) + "\n", encoding="utf-8")


def create_resource_manifest(package: Path) -> dict:
    entries = []
    for path in sorted(p for p in package.rglob("*") if p.is_file() and p.name != "resource_manifest.json"):
        entries.append({"path": path.relative_to(package).as_posix(), "bytes": path.stat().st_size, "sha256": sha256(path)})
    return {"schema": SCHEMA, "root": package.name, "fileCount": len(entries), "selfHashExcluded": True, "files": entries}


def write_zip(zip_path: Path, package: Path, selected: list[Path] | None = None) -> None:
    zip_path.parent.mkdir(parents=True, exist_ok=True)
    files = selected if selected is not None else sorted(path for path in package.rglob("*") if path.is_file())
    with zipfile.ZipFile(zip_path, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=8) as archive:
        for path in files:
            archive.write(path, f"{package.name}/{path.relative_to(package).as_posix()}")
    with zipfile.ZipFile(zip_path) as archive:
        bad = archive.testzip()
        if bad:
            raise ValueError(f"ZIP CRC error in {zip_path}: {bad}")
    zip_path.with_name(zip_path.name + ".sha256").write_text(f"{sha256(zip_path)}  {zip_path.name}\n", encoding="ascii")


def validate_zip(zip_path: Path, package: Path, require_masks: bool, full_closure: bool) -> None:
    with tempfile.TemporaryDirectory(prefix="tab3-p0-01-zip-check-") as temporary:
        destination = Path(temporary)
        with zipfile.ZipFile(zip_path) as archive:
            archive.extractall(destination)
        extracted = destination / package.name
        manifest_path = extracted / "08_DELIVERY/resource_manifest.json"
        if not manifest_path.is_file():
            raise ValueError(f"Resource Manifest missing in independent ZIP extraction: {zip_path}")
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        for entry in manifest["files"]:
            path = extracted / entry["path"]
            if not path.exists() and not full_closure:
                continue
            if not path.is_file() or path.stat().st_size != entry["bytes"] or sha256(path) != entry["sha256"]:
                raise ValueError(f"ZIP dependency closure SHA failure: {zip_path}:{entry['path']}")
        if require_masks:
            mask_report = json.loads((extracted / "05_MASK_EVIDENCE/coverage_statistics.json").read_text(encoding="utf-8"))
            if (
                mask_report["projectedCoverageMaskCount"] != 56
                or mask_report["fishSourceAlphaMaskCount"] != 4
                or mask_report["opticalContributionMaskCount"] != 4
                or mask_report["coreVolumeDensityMaskCount"] != 1
                or mask_report["coreVolumeDensitySliceCount"] != 32
                or mask_report["residentSegmentMaskCount"] != 13
                or mask_report["residentGroupUnionMaskCount"] != 5
                or mask_report["rawGpuCaptureCount"] != 78
                or mask_report["coreVolumeDensitySliceCount"] != 32
                or mask_report["glStateRestoreProbeCount"] != 4
            ):
                raise ValueError("Resource ZIP does not contain the frozen GPU mask closure")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--repo-root", type=Path, default=Path(__file__).resolve().parents[2])
    parser.add_argument("--api36-run", type=Path)
    parser.add_argument("--api36-logs", type=Path)
    parser.add_argument("--ci-run-url")
    parser.add_argument("--font-cache", type=Path, default=Path("/tmp/tab3-p0-01-font-cache"))
    parser.add_argument("--output-dir", type=Path)
    args = parser.parse_args()
    repo = args.repo_root.resolve()
    output = args.output_dir.resolve() if args.output_dir else repo / OUT_REL
    if output.exists():
        raise SystemExit(f"Output directory already exists; preserving it: {output}")
    package = output
    package.mkdir(parents=True)

    source_archive = repo / SCENE_INPUT_REL
    delivery_archive = repo / DELIVERY_REL
    master = repo / MASTER_REL
    if sha256(master) != "9f128be43864ebbaf7d537c1b85cc5d7c886c13966c714a478b4be6ebb2d1ae8":
        raise ValueError("Frozen six-frame high-fidelity master SHA changed")
    lock_dir = package / "00_SOURCE_LOCK"
    lock_dir.mkdir(parents=True)
    high_fidelity_sha = sha256(master)
    source_head = git(repo, "rev-parse", "HEAD")
    master_lock = {
        "sourcePath": str(MASTER_REL), "originalFilename": master.name, "width": 1024, "height": 1536,
        "fileSizeBytes": master.stat().st_size, "sha256": high_fidelity_sha,
        "gitBlobSha": git(repo, "hash-object", str(MASTER_REL)),
        "provenance": "User-confirmed unique high-fidelity six-frame Orb dissolution and Chinese glyph storyboard; mirrored unchanged in Main.",
        "sourceReference": "https://github.com/pan277942135/AI-Orb-Demo/blob/main/app/src/main/assets/Water%20World%EF%BC%9A%E9%B2%AB%E9%B1%BC%E5%87%9D%E5%AD%97%E5%85%AD%E5%B8%A7%E5%88%86%E9%95%9C.png",
        "freezeStatus": "FROZEN_UNMODIFIED",
    }
    write_json(lock_dir / "high_fidelity_source_lock.json", master_lock)
    write_json(lock_dir / "TAB3_TRANSITION_HIGH_FIDELITY_SOURCE_LOCK_V1_3.json", master_lock)

    archive_sha = sha256(source_archive)
    delivery_sha = sha256(delivery_archive)
    with zipfile.ZipFile(source_archive) as archive_zip:
        source_archive_bad_entry = archive_zip.testzip()
        source_entry_count = len(archive_zip.infolist())
    with zipfile.ZipFile(delivery_archive) as delivery_zip:
        delivery_bad_entry = delivery_zip.testzip()
        delivery_entry_count = len(delivery_zip.infolist())
    if source_archive_bad_entry or delivery_bad_entry:
        raise ValueError(f"Source ZIP CRC check failed: work2={source_archive_bad_entry}, delivery={delivery_bad_entry}")
    main_lock = {
        "repository": "pan277942135/AI-Orb-Demo", "branch": "main",
        "expectedStartingHeadFromTask": "614f25495e22175526e68e84ec1ca32fc3707e16",
        "observedTaskStartHead": "614f25495e22175526e68e84ec1ca32fc3707e16",
        "packageBuildSourceHead": source_head,
        "packageSourceHeadDiffersFromTaskStart": source_head != "614f25495e22175526e68e84ec1ca32fc3707e16",
        "governance": "MAIN_ONLY_DIRECT_COMMIT_NO_BRANCH_NO_PR_NO_FORCE_PUSH",
    }
    write_json(lock_dir / "main_source_lock.json", main_lock)

    source_closure = package / "03_SOURCE_ASSETS/source_closure"
    archive_extract(source_archive, source_closure)
    archived_root = source_closure / "WATER_WORLD_V2_1"
    archived_bindings_path = archived_root / "03_SCENE_GRAPH/draw_bindings.json"
    if not archived_bindings_path.is_file():
        raise FileNotFoundError(archived_bindings_path)
    source_archive_drawbindings_sha = sha256(archived_bindings_path)
    scene_source_root = repo / SCENE_ROOT_REL
    scene_graph_path = scene_source_root / "03_SCENE_GRAPH/draw_bindings.json"
    source_draws = json.loads(scene_graph_path.read_text(encoding="utf-8"))
    draws = source_draws["draws"]
    if len(draws) != 56 or len(source_draws["pass_order"]) != 11:
        raise ValueError("Current Main DrawBindings do not match 56 DrawBindings / 11 Passes")
    current_scene_root, dependency_origins = materialize_current_scene_dependencies(repo, draws, archived_root, package)
    registry_path = repo / REGISTRY_REL
    registry = json.loads(registry_path.read_text(encoding="utf-8"))
    if registry.get("source_count") != 65:
        raise ValueError(f"Asset Reuse Registry expected 65 sources, got {registry.get('source_count')}")
    categories = category_indices(draws, current_scene_root, dependency_origins)
    binding_sha = sha256(scene_graph_path)

    copy_file(scene_graph_path, package / "02_SCENE_MANIFEST/draw_bindings.json")
    copy_file(scene_source_root / "02_SUPPLEMENTED_ASSETS/materials/materials.json", package / "02_SCENE_MANIFEST/materials.json")
    copy_file(scene_source_root / "02_SUPPLEMENTED_ASSETS/materials/optical_config.json", package / "02_SCENE_MANIFEST/optical_config.json")
    copy_file(scene_source_root / "02_SUPPLEMENTED_ASSETS/lighting/lighting.json", package / "02_SCENE_MANIFEST/lighting.json")
    copy_file(registry_path, package / "02_SCENE_MANIFEST/asset_reuse_and_supplement_registry.json")
    ground_truth = repo / GROUND_TRUTH_REL
    copy_file(ground_truth, package / "02_SCENE_MANIFEST/ground_truth_reference_only.json")
    copy_file(repo / CORE_MANIFEST_REL, package / "02_SCENE_MANIFEST/core_volume_asset_manifest.json")
    pass_count = len(source_draws["pass_order"])
    dependency_index = {item["drawId"]: item for group in categories.values() for item in group}
    scene_manifest = {
        "schema": "tab3-transition-scene-resource-manifest/1.3", "canvas": [source_draws["canvas_size"], source_draws["canvas_size"]],
        "drawCount": len(draws), "passCount": pass_count,
        "counts": {key: len(value) for key, value in categories.items()},
        "drawBindingSha256": binding_sha,
        "assets": [
            {"drawId": d["draw_id"], "passId": d["pass_id"], "shaderProgram": d["shader_program"],
             "material": d["material"], "meshPath": d["mesh_path"], "meshSha256": dependency_index[d["draw_id"]]["meshSha256"],
             "texturePath": d.get("texture_path"),
             "textureSha256": dependency_index[d["draw_id"]]["textureSha256"],
             "transform": d["model"], "alphaCutoff": d.get("alpha_cutoff"), "sphereClip": d.get("sphere_clip"),
             "confidence": d.get("confidence"), "hypothesisStatus": d.get("hypothesis_status")}
            for d in draws
        ],
        "coreVolume": {"independentSubPass": True, "drawBindingCounted": False, "sliceCount": 32, "semantics": "SPATIAL_Z_SLICE_NOT_TIME_FRAME"},
    }
    write_json(package / "02_SCENE_MANIFEST/scene_resource_manifest.json", scene_manifest)

    high_dir = package / "01_HIGH_FIDELITY"
    copy_file(master, high_dir / "master/HIGH_FIDELITY_MASTER.png")
    keyframe_map = crop_keyframes(high_dir / "master/HIGH_FIDELITY_MASTER.png", high_dir / "keyframes")
    write_json(high_dir / "keyframe_resource_map.json", {
        "sourceSha256": high_fidelity_sha,
        "motionReferenceStatus": "MOTION_REFERENCE_NOT_AVAILABLE",
        "timeEvidence": "NO_VIDEO_OR_RELIABLE_TIMESTAMP_AVAILABLE",
        "frames": keyframe_map,
    })

    fonts = ensure_font_sources(args.font_cache.resolve())
    species = species_from_source(repo / CATALOG_REL)
    resident_map = resident_mappings(repo / RESIDENT_CONTRACT_REL)
    source_assets = add_source_assets(repo, package, categories, fonts, species)
    if {entry["segmentId"] for entry in resident_map} != {d["draw_id"] for d in draws if d.get("material") == "resident"}:
        raise ValueError("Resident contract IDs do not exactly match actual DrawBindings")
    resident_pass_counts = {pass_id: sum(entry["passId"] == pass_id for entry in resident_map) for pass_id in ("02_RESIDENT_BACK", "10_RESIDENT_FRONT")}
    resident_groups = {entry["parentResidentGroup"] for entry in resident_map}
    if resident_pass_counts != {"02_RESIDENT_BACK": 8, "10_RESIDENT_FRONT": 5} or resident_groups != {"G01", "G02", "A01", "A02", "C01"}:
        raise ValueError(f"Resident contract must contain five parents and 8 Back + 5 Front segments: {resident_pass_counts}, {resident_groups}")
    if len(source_assets["sliceEntries"]) != 32 or not source_assets["fontAudit"]["coverage"]["allSpeciesCovered"]:
        raise ValueError("Core volume slices or species font coverage incomplete")

    api_entries, api_status = find_capture_entries(
        args.api36_run.resolve() if args.api36_run else None,
        expected_source_sha=source_head,
        expected_binding_sha=binding_sha,
    )
    capture_available = api_status["status"] in {"PASS", "PARTIAL"}
    if args.api36_run and capture_available:
        api_run = args.api36_run.resolve()
        for name in ("04_GPU_MASKS", "05_MASK_EVIDENCE", "07_TEST_EVIDENCE"):
            source = api_run / name
            if not source.is_dir():
                raise FileNotFoundError(source)
            shutil.copytree(source, package / name)
        # Rewrite device-absolute paths into stable package-relative paths.
        manifest_path = package / "05_MASK_EVIDENCE/mask_manifest.json"
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        for entry in manifest.get("entries", []):
            if entry.get("status") != "CAPTURED":
                continue
            object_id = entry["objectId"]
            kind = entry["maskType"]
            if object_id == "CoreVolume3D":
                path = "04_GPU_MASKS/orb_core/CoreVolume3D_density.png"
            elif kind == "RESIDENT_SEGMENT_MASK":
                path = f"04_GPU_MASKS/resident_segments/independent/{object_id}.png"
            elif kind == "SOURCE_ALPHA_MASK":
                path = f"04_GPU_MASKS/four_fish/source_alpha/{object_id}.png"
            elif kind == "PROJECTED_COVERAGE_MASK":
                draw = next(d for d in draws if d["draw_id"] == object_id)
                path = mask_path_for(object_id, classify(draw))
            elif kind == "CONTRIBUTION_MASK":
                path = f"04_GPU_MASKS/orb_core/contributions/{object_id}.png"
            else:
                continue
            entry["packagePath"] = path
            entry["outputPath"] = path
        write_json(manifest_path, manifest)
        validate_captured_mask_files(package, manifest.get("entries", []), manifest)
    else:
        write_json(package / "04_GPU_MASKS/NOT_CAPTURED.json", {"status": api_status["status"], "blocker": api_status.get("blocker"), "masksFabricated": False})
        package_evidence = package / "07_TEST_EVIDENCE"
        package_evidence.mkdir(parents=True, exist_ok=True)
        write_json(package_evidence / "test_report.json", {"status": "PARTIAL", "api36": api_status, "maskFabrication": False})
        if args.api36_logs and args.api36_logs.is_dir():
            shutil.copytree(args.api36_logs, package_evidence / "api36/raw_hosted_logs", dirs_exist_ok=True)

    layer_descriptors = []
    entry_index = {(entry.get("objectId"), entry.get("maskType")): entry for entry in api_entries}
    resource_by_id = {d["draw_id"]: d for d in draws}
    for category, values in categories.items():
        for reference in values:
            draw = resource_by_id[reference["drawId"]]
            coverage_entry = entry_index.get((draw["draw_id"], "PROJECTED_COVERAGE_MASK"), {})
            mask_path = mask_path_for(draw["draw_id"], category)
            extra_masks = []
            resident_segment = entry_index.get((draw["draw_id"], "RESIDENT_SEGMENT_MASK"))
            if resident_segment:
                extra_masks.append({
                    "path": f"04_GPU_MASKS/resident_segments/independent/{draw['draw_id']}.png",
                    "type": "RESIDENT_SEGMENT_MASK",
                    "sha256": resident_segment.get("renderSha256"),
                })
            contribution = entry_index.get((draw["draw_id"], "CONTRIBUTION_MASK"))
            if contribution:
                extra_masks.append({"path": f"04_GPU_MASKS/orb_core/contributions/{draw['draw_id']}.png", "type": "CONTRIBUTION_MASK", "sha256": contribution.get("renderSha256")})
            layer_descriptors.append({
                "layerId": draw["draw_id"], "category": category, "drawIds": [draw["draw_id"]], "passId": draw["pass_id"],
                "mesh": reference["meshPath"], "texture": reference["texturePath"], "material": draw["material"],
                "transform": draw["model"],
                "mask": {"path": mask_path if capture_available else None, "type": "PROJECTED_COVERAGE_MASK", "sha256": coverage_entry.get("renderSha256")},
                "additionalMasks": extra_masks, "sourceSha256": reference["meshSha256"],
                "textureSha256": reference["textureSha256"], "confidence": draw.get("confidence"),
            })
    layer_descriptors.append({
        "layerId": "CoreVolume3D", "category": "orb_core", "drawIds": ["CoreVolume3D"], "passId": "04_WATER_INTERIOR",
        "mesh": "03_SOURCE_ASSETS/core_volume_3d/ORB_V3_ASSET_MANIFEST.json", "texture": "GL_TEXTURE_3D:32-slice-webp",
        "material": "OrbFluidVolumeRenderer.drawVolumeOnly", "transform": "production volume camera at static T=0",
        "mask": {"path": "04_GPU_MASKS/orb_core/CoreVolume3D_density.png" if capture_available else None, "type": "CONTRIBUTION_MASK", "sha256": entry_index.get(("CoreVolume3D", "CONTRIBUTION_MASK"), {}).get("renderSha256")},
        "densitySliceCount": len(core_volume_slice_entries),
        "densitySlices": core_volume_slice_entries,
        "sourceSha256": entry_index.get(("CoreVolume3D", "CONTRIBUTION_MASK"), {}).get("sourceSha256"),
        "confidence": entry_index.get(("CoreVolume3D", "CONTRIBUTION_MASK"), {}).get("confidence", "UNKNOWN"),
    })

    source_lock = {
        "mainSourceSha": source_head,
        "taskStartHead": main_lock["observedTaskStartHead"],
        "highFidelitySha256": high_fidelity_sha,
        "drawBindingsSha256": binding_sha,
        "work2InputEmbeddedDrawBindingsSha256": source_archive_drawbindings_sha,
        "work2InputBindingMatchesCurrentMain": source_archive_drawbindings_sha == binding_sha,
        "sourceArchiveSha256": archive_sha,
        "api36Status": api_status["status"],
    }
    write_json(lock_dir / "source_archive_lock.json", {
        "sceneAssemblyInputZip": {
            "path": str(SCENE_INPUT_REL), "bytes": source_archive.stat().st_size, "sha256": archive_sha,
            "entryCount": source_entry_count, "crcStatus": "PASS", "embeddedDrawBindingsSha256": source_archive_drawbindings_sha,
        },
        "work21DeliveryZip": {
            "path": str(DELIVERY_REL), "bytes": delivery_archive.stat().st_size, "sha256": delivery_sha,
            "entryCount": delivery_entry_count, "crcStatus": "PASS",
        },
        "drawBindingLineage": {
            "currentMainDrawBindingsSha256": binding_sha,
            "work2InputEmbeddedDrawBindingsSha256": source_archive_drawbindings_sha,
            "sameBytes": source_archive_drawbindings_sha == binding_sha,
            "status": "CURRENT_MAIN_BINDINGS_ARE_AUTHORITATIVE; WORK2_INPUT_BINDINGS_ARE_HISTORICAL" if source_archive_drawbindings_sha != binding_sha else "MATCH",
        },
        "currentDrawDependencyOrigins": {
            "currentMainCheckout": sum(origin == "CURRENT_MAIN_CHECKOUT" for origin in dependency_origins.values()),
            "frozenWork2InputArchive": sum(origin == "FROZEN_WORK2_INPUT_ARCHIVE" for origin in dependency_origins.values()),
            "byDrawAndDependency": dependency_origins,
        },
        "assetRegistrySha256": sha256(registry_path),
        "groundTruthManifestReferenceOnlySha256": sha256(ground_truth),
        "coreVolumeManifestSha256": sha256(repo / CORE_MANIFEST_REL),
        "coreVolumeSliceCount": len(source_assets["sliceEntries"]),
        "coreVolumeSliceSha256": {Path(entry["path"]).name: entry["sha256"] for entry in source_assets["sliceEntries"]},
    })
    make_contracts(package, repo, draws, categories, resident_map, species, source_assets["coverage"], api_status, api_entries, source_lock, binding_sha, layer_descriptors, source_assets["fontAudit"])

    report_status = "PASS" if api_status["status"] == "PASS" and source_assets["fontAudit"]["coverage"]["allSpeciesCovered"] else "PARTIAL"
    parity = api_status.get("report", {}).get("renderParity", {})
    api_telemetry = {}
    if args.api36_run:
        telemetry_path = args.api36_run.resolve() / "07_TEST_EVIDENCE/gpu_telemetry.json"
        if telemetry_path.is_file():
            api_telemetry = json.loads(telemetry_path.read_text(encoding="utf-8"))
    runtime_evidence_line = "- Runtime GPU evidence: NOT_CAPTURED; no masks or density slices were fabricated."
    if capture_available:
        runtime_report = api_status.get("report", {})
        runtime_evidence_line = (
            "- Runtime GPU evidence: 56 Projected Coverage + 4 Fish Source Alpha + 5 Contributions + "
            f"13 independent Resident Segment masks; {runtime_report.get('residentGroupUnionMaskCount', 0)} exact group unions; "
            f"{runtime_report.get('coreVolumeDensitySliceCount', 0)} live 3D texture density layers; "
            f"{runtime_report.get('glStateRestoreProbeCount', 0)} GL-state restoration probes."
        )
    final_report = [
        "# Phase 1 Resource Freeze Delivery Report",
        "",
        f"**Status: {report_status}**",
        "",
        f"- Main source head used to build this package: `{source_head}`",
        f"- User expected starting head: `{main_lock['expectedStartingHeadFromTask']}`",
        f"- Observed Main at task admission: `{main_lock['observedTaskStartHead']}`",
        f"- High-fidelity source SHA-256: `{high_fidelity_sha}` (1024x1536, original image unchanged)",
        f"- Draw bindings and passes: {len(draws)} / {pass_count}; split 29 + 4 + 13 + 10.",
        f"- Core Volume: {len(source_assets['sliceEntries'])}/32 verified spatial Z slices; separate from the 56 draws.",
        runtime_evidence_line,
        f"- Species glyph coverage: {len(species)}/15; Ma Shan Zheng is primary and Noto Sans SC fills missing `鮰`.",
        f"- API36 GLES Mask closure: {api_status['status']}.",
        f"- API36 GL: vendor=`{api_telemetry.get('glVendor', 'NOT_CAPTURED')}`; renderer=`{api_telemetry.get('glRenderer', 'NOT_CAPTURED')}`; version=`{api_telemetry.get('glVersion', 'NOT_CAPTURED')}`.",
        f"- EGL: vendor=`{api_telemetry.get('eglVendor', 'NOT_CAPTURED')}`; version=`{api_telemetry.get('eglVersion', 'NOT_CAPTURED')}`; hardware status=`{api_telemetry.get('hardwareGpuVerificationStatus', 'NOT_CAPTURED')}`.",
        f"- Mask FBO=`{api_telemetry.get('maskCaptureFboFormat', 'NOT_CAPTURED')}`; render GL error count=`{api_telemetry.get('glErrorCount', 'NOT_CAPTURED')}`.",
        f"- Same-emulator T=0 RGBA render parity: `{parity.get('status', 'NOT_CAPTURED')}`; MAE={parity.get('meanAbsoluteErrorRgba', 'n/a')}; max={parity.get('maximumChannelError', 'n/a')}; changed pixels={parity.get('differencePixelCount', 'n/a')}.",
        f"- Work 2 archive DrawBindings match current Main: `{source_archive_drawbindings_sha == binding_sha}`; current Main bindings and SHA-verified dependencies are authoritative.",
        "- Scene Visible masks remain UNKNOWN unless depth-correct visibility isolation is evidenced.",
        "- The six storyboard frame timestamps are null because no original video timestamp evidence was supplied.",
        f"- Exact-head API36 workflow: `{args.ci_run_url or 'NOT_CAPTURED'}`.",
        "- No product APK is included.",
        "",
        "## Exact-head CI",
        "",
        "The committed package source head is validated by the dedicated API36 workflow on Main. Check the workflow run for the final package commit before treating G8 as closed.",
    ]
    (package / "08_DELIVERY/FINAL_DELIVERY_REPORT.md").parent.mkdir(parents=True, exist_ok=True)
    (package / "08_DELIVERY/FINAL_DELIVERY_REPORT.md").write_text("\n".join(final_report) + "\n", encoding="utf-8")
    checksum_path = package / "00_SOURCE_LOCK/SHA256SUMS"
    build_checksums(package)
    resource_manifest = create_resource_manifest(package)
    write_json(package / "08_DELIVERY/resource_manifest.json", resource_manifest)

    resource_zip = output.parent / ZIP_RESOURCE
    evidence_zip = output.parent / ZIP_EVIDENCE
    write_zip(resource_zip, package)
    evidence_parts = {"00_SOURCE_LOCK", "04_GPU_MASKS", "05_MASK_EVIDENCE", "06_TRANSITION_CONTRACTS", "07_TEST_EVIDENCE", "08_DELIVERY"}
    evidence_files = [path for path in sorted(package.rglob("*")) if path.is_file() and path.relative_to(package).parts[0] in evidence_parts]
    write_zip(evidence_zip, package, evidence_files)
    validate_zip(resource_zip, package, capture_available, full_closure=True)
    validate_zip(evidence_zip, package, capture_available, full_closure=False)
    print(json.dumps({
        "package": str(output), "resourceZip": str(resource_zip), "resourceZipSha256": sha256(resource_zip),
        "evidenceZip": str(evidence_zip), "evidenceZipSha256": sha256(evidence_zip),
        "reportStatus": report_status, "api36Status": api_status["status"], "fileCount": resource_manifest["fileCount"],
        "drawCount": len(draws), "passCount": pass_count, "residentSegmentCount": len(resident_map), "speciesCount": len(species),
    }, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
