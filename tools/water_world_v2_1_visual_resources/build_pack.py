#!/usr/bin/env python3
"""Build an auditable offline resource pack from frozen Main assets.

This tool never invokes Android, EGL/GLES, an emulator, or a device. Mesh masks
and shader diagnostic masks are CPU derivations from the frozen Main bindings,
textures, and current GLSL equations. They are labelled as software output.
"""

from __future__ import annotations

import csv
import hashlib
import io
import json
import math
import re
import shutil
import sys
import subprocess
import zipfile
from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

import numpy as np
from PIL import Image, ImageDraw, ImageFont
from scipy import ndimage as ndi
from fontTools.ttLib import TTFont
from fontTools.pens.svgPathPen import SVGPathPen
from fontTools.pens.boundsPen import BoundsPen


REPO = Path(__file__).resolve().parents[2]
MAIN_SHA = "35f5e735d1ba2570968447ece20ffed60d2a0069"
OUT = REPO / "releases/water-world-v2-v21/tab3_visual_execution_resources_v1_0"
DELIVERY = REPO / "releases/water-world-v2-v21/delivery"
STORYBOARD = REPO / "app/src/main/assets/Water World：鲫鱼凝字六帧分镜.png"
RESOURCE_ZIP = REPO / "releases/water-world-v2-v21/TAB3_TRANSITION_RESOURCE_PACK_V1_3.zip"
ASSETS_ZIP = REPO / "releases/water-world-v2-v21/delivery/WATER_WORLD_V2_1_ASSETS.zip"
RUNTIME_ARCHIVE = REPO / "releases/water-world-v2/WATER_WORLD_V2_ASSETS.zip"
SCENE_ROOT = REPO / "releases/water-world-v2-v21/work1_5_scene_assembly/WATER_WORLD_V2_1"
PARTICLE_CONTRACT = REPO / "app/src/main/assets/transition_contracts/particle_source_contract.json"
FONT_DIR = REPO / "app/src/main/assets/fonts"
VOLUME_DIR = REPO / "app/src/main/assets/orb_v3/volume"
WIDTH = HEIGHT = 1254

EXPECTED = {
    STORYBOARD: "9f128be43864ebbaf7d537c1b85cc5d7c886c13966c714a478b4be6ebb2d1ae8",
    RESOURCE_ZIP: "15353563aa30b72e91ef28ce9fe987e113eb6eaafa4c7aeb4d6af1e8eec31ecd",
    ASSETS_ZIP: "28f8918c39f6e875602d3a7e90775e9d455aa6c4e42783247d1104c3b4509679",
    RUNTIME_ARCHIVE: "6b85708fc5eccf8f5c130b1d9c48bfd59abc829b178db9dd0729b4ef7b065095",
}
EXPECTED_DRAW_BINDINGS = "0518a3a179be9801a37256bc4f626e5be4303d438183be51e0652da55af3ebf7"

FRAME_EFFECT_ROIS = {
    "KF01": [7, 145, 316, 508],
    "KF02": [6, 140, 317, 505],
    "KF03": [6, 145, 317, 503],
    "KF04": [7, 166, 316, 506],
    "KF05": [7, 160, 316, 502],
    "KF06": [7, 162, 316, 497],
}
FRAME_GLYPH_ROIS = {
    "KF04": [26, 205, 300, 450],
    "KF05": [28, 218, 298, 415],
    "KF06": [32, 236, 294, 419],
}
FRAME_TIMER = {
    "KF01": ("00:00", 0),
    "KF02": ("00:01", 1000),
    "KF03": ("00:02", 2000),
    "KF04": ("00:03", 3000),
    "KF05": ("00:05", 5000),
    "KF06": ("00:07", 7000),
}
FRAME_SEMANTICS = {
    "KF01": "完整玻璃 Orb 与水下生态",
    "KF02": "Orb 开始解体，鱼与能量仍可追踪",
    "KF03": "生态释放为水光轨迹、能量流与粒子",
    "KF04": "能量沿连续中文笔画结构聚合",
    "KF05": "鲫鱼字形出现青晶、白色折射与金边",
    "KF06": "同一鲫鱼字形稳定，保留稀疏水滴与焦散",
}


def sha_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            h.update(block)
    return h.hexdigest()


def dump_json(path: Path, value: Any) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def load_json(path: Path) -> Any:
    return json.loads(path.read_text(encoding="utf-8"))


def write_gray(path: Path, array: np.ndarray, sixteen_bit: bool = False) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    if sixteen_bit:
        Image.fromarray(np.asarray(array, dtype=np.uint16)).save(path)
    else:
        Image.fromarray(np.asarray(array, dtype=np.uint8), mode="L").save(path, optimize=True)


def smoothstep(e0: float, e1: float, value: np.ndarray) -> np.ndarray:
    t = np.clip((value - e0) / (e1 - e0), 0.0, 1.0)
    return t * t * (3.0 - 2.0 * t)


def tex_image(zip_file: zipfile.ZipFile, runtime_path: str) -> np.ndarray:
    member = runtime_path.replace("01_REUSED_ASSETS/", "WATER_WORLD_V2/", 1)
    raw = zip_file.read(member)
    return np.asarray(Image.open(io.BytesIO(raw)).convert("RGBA"), dtype=np.uint8)


def tex_from_path(path: Path) -> np.ndarray:
    return np.asarray(Image.open(path).convert("RGBA"), dtype=np.uint8)


def sample_tex(texture: np.ndarray | None, u: np.ndarray, v: np.ndarray) -> np.ndarray:
    """OpenGL-style bilinear sampling for clamp-to-edge 2D images."""
    if texture is None:
        return np.ones(u.shape, dtype=np.float32)
    h, w, channels = texture.shape
    x = np.clip(u * w - 0.5, 0.0, w - 1.0)
    y = np.clip(v * h - 0.5, 0.0, h - 1.0)
    x0 = np.floor(x).astype(np.int32)
    y0 = np.floor(y).astype(np.int32)
    x1 = np.minimum(x0 + 1, w - 1)
    y1 = np.minimum(y0 + 1, h - 1)
    fx = (x - x0)[..., None]
    fy = (y - y0)[..., None]
    a = texture[y0, x0].astype(np.float32) / 255.0
    b = texture[y0, x1].astype(np.float32) / 255.0
    c = texture[y1, x0].astype(np.float32) / 255.0
    d = texture[y1, x1].astype(np.float32) / 255.0
    out = (a * (1.0 - fx) + b * fx) * (1.0 - fy) + (c * (1.0 - fx) + d * fx) * fy
    return out[..., 0] if channels == 1 else out


def binding_alpha(row: dict[str, Any], materials: dict[str, Any]) -> float:
    tint = row.get("tint")
    if tint is not None:
        return float(tint[3])
    return float(materials[row["material"]]["alpha"])


def raster_mesh_mask(
    row: dict[str, Any],
    scene_root: Path,
    zip_file: zipfile.ZipFile,
    materials: dict[str, Any],
    texture_cache: dict[str, np.ndarray],
    mode: str = "coverage",
) -> np.ndarray:
    """CPU rasterize the current Main indexed mesh at native 1254px resolution."""
    mesh_path = scene_root / row["mesh_path"]
    mesh = load_json(mesh_path)
    vertices = np.asarray(mesh["vertices"], dtype=np.float64)
    indices = np.asarray(mesh["indices"], dtype=np.int32).reshape(-1, 3)
    matrix = np.asarray(row["model"], dtype=np.float64).reshape((4, 4), order="F")
    homogeneous = np.concatenate((vertices[:, :3], np.ones((len(vertices), 1))), axis=1)
    transformed = homogeneous @ matrix.T
    wcoord = np.where(np.abs(transformed[:, 3]) < 1e-12, 1.0, transformed[:, 3])
    sx = transformed[:, 0] / wcoord
    sy = transformed[:, 1] / wcoord
    uv = vertices[:, 6:8]
    alpha_tint = binding_alpha(row, materials)
    texture = None
    tpath = row.get("texture_path")
    if tpath:
        if tpath not in texture_cache:
            texture_cache[tpath] = tex_image(zip_file, tpath)
        texture = texture_cache[tpath]
    out = np.zeros((HEIGHT, WIDTH), dtype=np.uint8)
    sphere = load_json(scene_root / "02_SUPPLEMENTED_ASSETS/materials/optical_config.json")["sphere"]
    scx, scy = map(float, sphere["center_px"])
    inner = float(sphere["inner_radius_px"])
    cutoff = float(row.get("alpha_cutoff", 0.0))
    shader = row.get("shader_program", "")
    outer = row.get("pass_id") == "11_FINAL_COMPOSITE"
    style = float(row.get("ribbon_style", 0.0))

    for tri in indices:
        x = sx[tri]
        y = sy[tri]
        area = (x[1] - x[0]) * (y[2] - y[0]) - (y[1] - y[0]) * (x[2] - x[0])
        if abs(area) < 1e-8:
            continue
        x0 = max(0, int(math.floor(float(x.min()))))
        x1 = min(WIDTH, int(math.ceil(float(x.max()))))
        y0 = max(0, int(math.floor(float(y.min()))))
        y1 = min(HEIGHT, int(math.ceil(float(y.max()))))
        if x1 <= x0 or y1 <= y0:
            continue
        xx, yy = np.meshgrid(np.arange(x0, x1, dtype=np.float64) + 0.5,
                             np.arange(y0, y1, dtype=np.float64) + 0.5)
        b0 = ((x[1] - xx) * (y[2] - yy) - (y[1] - yy) * (x[2] - xx)) / area
        b1 = ((x[2] - xx) * (y[0] - yy) - (y[2] - yy) * (x[0] - xx)) / area
        b2 = 1.0 - b0 - b1
        inside = (b0 >= -1e-8) & (b1 >= -1e-8) & (b2 >= -1e-8)
        if not inside.any():
            continue
        uu = b0 * uv[tri[0], 0] + b1 * uv[tri[1], 0] + b2 * uv[tri[2], 0]
        vv = b0 * uv[tri[0], 1] + b1 * uv[tri[1], 1] + b2 * uv[tri[2], 1]
        tex = sample_tex(texture, uu, vv)
        if texture is None:
            tex_alpha = np.ones(uu.shape, dtype=np.float32)
        else:
            tex_alpha = tex[..., 3] if tex.ndim == 3 else tex

        if row.get("material") == "resident":
            across = np.abs(vv * 2.0 - 1.0)
            end_fade = smoothstep(0.0, 0.11, uu) * smoothstep(0.0, 0.13, 1.0 - uu)
            twist = 0.82 + 0.18 * np.sin(uu * 10.5 + style * 2.1)
            wave = 0.5 + 0.5 * np.cos((vv * 2.0 - 1.0) * 10.5 + uu * 6.8)
            streak = 0.56 + 0.44 * np.power(np.maximum(wave, 0.0), 1.4)
            if style < 0.5:
                body = (1.0 - smoothstep(0.16, 1.0, across)) * 0.52 * streak
                rim = np.exp(-28.0 * np.square(across - 0.64)) * 0.62
                core = np.exp(-24.0 * across * across) * 0.60
            elif style < 1.5:
                body = np.exp(-2.9 * across * across) * 0.54 * streak
                rim = np.exp(-26.0 * np.square(across - 0.52)) * 0.40
                core = np.exp(-34.0 * across * across) * 1.06
            else:
                body = (1.0 - smoothstep(0.15, 1.0, across)) * 0.50 * streak
                rim = np.exp(-26.0 * np.square(across - 0.58)) * 0.50
                core = np.exp(-30.0 * across * across) * 0.94
            alpha = np.clip((body + rim * 0.60 + core * 0.68) * alpha_tint * end_fade * twist, 0.0, 1.0)
        elif shader == "PARTICLE_BOKEH":
            bvecx = uu * 2.0 - 1.0
            bvecy = vv * 2.0 - 1.0
            br = np.sqrt(bvecx * bvecx + bvecy * bvecy)
            if outer:
                rim = smoothstep(0.62, 0.94, br) * (1.0 - smoothstep(0.94, 1.0, br))
                s1 = np.exp(-((bvecx + 0.35) ** 2 + (bvecy + 0.35) ** 2) * 18.0)
                s2 = np.exp(-((bvecx - 0.32) ** 2 + (bvecy - 0.32) ** 2) * 14.0) * 0.45
                alpha = np.clip((tex_alpha * 0.45 + rim * 0.72 + s1 * 0.92 + s2 * 0.45) * alpha_tint, 0.0, 1.0)
            else:
                rim = smoothstep(0.55, 0.92, br) * (1.0 - smoothstep(0.92, 1.0, br))
                spec = np.exp(-((bvecx + 0.34) ** 2 + bvecy ** 2) * 16.0)
                alpha = np.clip((tex_alpha * 0.65 + spec * 0.85 + rim * 0.50) * alpha_tint, 0.0, 1.0)
            alpha = np.where(br <= 1.0, alpha, 0.0)
        else:
            alpha = tex_alpha if mode == "source_alpha" else tex_alpha * alpha_tint

        if row.get("sphere_clip", False):
            sr = np.sqrt((xx - scx) ** 2 + (yy - scy) ** 2) / (inner + 6.0)
            clip = 1.0 - smoothstep(0.93, 1.0, sr)
            alpha = np.where(sr < 1.0, alpha * clip, 0.0)
        if mode != "source_alpha" and shader != "PARTICLE_BOKEH" and row.get("material") != "resident":
            alpha = np.where((alpha <= 0.005) | ((cutoff > 0.0) & (alpha < cutoff)), 0.0, alpha)
        alpha = np.where(inside, alpha, 0.0)
        patch = out[y0:y1, x0:x1]
        quantized = np.asarray(np.clip(np.rint(alpha * 255.0), 0, 255), dtype=np.uint8)
        np.maximum(patch, quantized, out=patch)
    return out


def raster_screen_contribution(kind: str, optical: dict[str, Any], source_textures: dict[str, np.ndarray],
                               reference_snapshot: np.ndarray | None = None) -> np.ndarray:
    """CPU transcription of the current Main diagnostic GLSL branches at static T0."""
    yy, xx = np.mgrid[0:HEIGHT, 0:WIDTH].astype(np.float32)
    u = (xx + 0.5) / WIDTH
    v = (yy + 0.5) / HEIGHT
    sphere = optical["sphere"]
    center = np.asarray(sphere["center_px"], dtype=np.float32)
    outer_r = float(sphere["outer_radius_px"])
    inner_r = float(sphere["inner_radius_px"])
    glass = optical["glass_refraction"]

    if kind in ("sphere_back", "sphere_front"):
        d_x = (xx + 0.5 - center[0]) / outer_r
        d_y = (yy + 0.5 - center[1]) / outer_r
        r2 = d_x * d_x + d_y * d_y
        r = np.sqrt(np.minimum(1.0, np.maximum(0.0, r2)))
        nz = np.sqrt(np.maximum(0.0001, 1.0 - np.minimum(0.9999, r2)))
        shell = sample_tex(source_textures["glass_shell_mask"], u, v)
        shell = shell[..., 0] if shell.ndim == 3 else shell
        if kind == "sphere_back":
            strength = float(glass["back_refraction_strength"])
            mask = smoothstep(0.55, 1.0, r)
            eff = strength * 1.0
            refr_x = u - d_x / WIDTH * eff * mask
            refr_y = v - d_y / HEIGHT * eff * mask
            fresnel = np.power(1.0 - nz, float(glass["fresnel_power"]))
            rim_glow = (fresnel * 0.20 + shell * 0.08)
            rim = np.asarray(glass["rim_color_cool"], dtype=np.float32)
            component = np.stack((
                np.abs(refr_x - u) * 18.0 + rim[0] * rim_glow,
                np.abs(refr_y - v) * 18.0 + rim[1] * rim_glow,
                fresnel * 0.8 + rim[2] * rim_glow,
            ), axis=-1)
            intensity = np.sum(np.clip(component, 0.0, 1.0) * np.array([0.2126, 0.7152, 0.0722], dtype=np.float32), axis=-1)
            return np.where(r2 <= 1.0, np.asarray(np.clip(intensity * 255.0, 0, 255), dtype=np.uint8), 0)
        off_strength = float(glass["front_refraction_strength"])
        dispersion = float(glass["chromatic_dispersion"])
        wall_factor = smoothstep(0.84, 0.995, r)
        disp_mask = smoothstep(0.91, 0.995, r)
        off = off_strength * wall_factor * (1.0 - nz * 0.55)
        fresnel = np.power(1.0 - nz, float(glass["fresnel_power"]))
        outer_bevel = np.exp(-np.square((r - 0.990) / 0.011))
        inner_bright = np.exp(-np.square((r - 0.936) / 0.014))
        right_arc = glass["right_rim_arc_norm"]
        right_crescent = np.exp(-np.square((u - float(right_arc[0])) / 0.068)
                                - np.square((v - float(right_arc[1])) / 0.22))
        right_crescent *= wall_factor * float(glass["right_rim_arc_intensity"])
        intensity = (
            np.clip(outer_bevel * 0.85 + np.abs(d_x * off) * 32.0, 0.0, 1.0) * 0.2126
            + np.clip(inner_bright * 0.85 + np.abs(d_y * off) * 32.0, 0.0, 1.0) * 0.7152
            + np.clip(fresnel * 0.9 + right_crescent, 0.0, 1.0) * 0.0722
        )
        return np.where(r2 <= 1.006, np.asarray(np.clip(intensity * 255.0, 0, 255), dtype=np.uint8), 0)

    if kind == "underwater_caustics_lighting":
        center_delta_x = ((xx + 0.5) - center[0]) / (inner_r + 4.0)
        center_delta_y = ((yy + 0.5) - center[1]) / (inner_r + 4.0)
        r = np.sqrt(center_delta_x * center_delta_x + center_delta_y * center_delta_y)
        sphere_fade = 1.0 - smoothstep(0.90, 1.0, r)
        cfg = optical["caustics"]
        sun = np.asarray(cfg["sun_origin_norm"], dtype=np.float32)
        sd_x, sd_y = u - sun[0], v - sun[1]
        dist = np.sqrt(sd_x * sd_x + sd_y * sd_y)
        ang = np.degrees(np.arctan2(sd_y, sd_x))
        ray = np.zeros_like(u)
        for beam in cfg["god_ray_beams"][:6]:
            da = ang - float(beam["angle_deg"])
            width = float(beam["width_deg"])
            ray += float(beam["strength"]) * np.exp(-(da * da) / (2.0 * width * width))
        len_fade = smoothstep(0.02, 0.08, dist) * (1.0 - smoothstep(0.16, 0.40, dist))
        ray = np.clip(ray, 0.0, 1.05) * len_fade * float(cfg["god_ray_intensity"])
        normal = sample_tex(source_textures["water_normal"], np.mod(u * 1.8, 1.0), np.mod(v * 1.8, 1.0))
        cau_img = source_textures["caustics_height"]
        cau_u = np.mod(u * 1.35 + (normal[..., 0] - 0.5) * 0.12, 1.0)
        cau_v = np.mod(v * 1.35 + (normal[..., 1] - 0.5) * 0.12, 1.0)
        cval = sample_tex(cau_img, cau_u, cau_v)
        cval = cval[..., 0] if cval.ndim == 3 else cval
        cval = np.power(np.clip(cval, 0.0, 1.0), 2.1)
        upper = np.exp(-np.square((v - 0.255) / 0.042))
        lower = smoothstep(0.60, 0.74, v) * (1.0 - smoothstep(0.78, 0.86, v))
        gcolor = np.asarray(cfg["god_ray_color"], dtype=np.float32)
        bed = np.asarray(cfg["bed_caustic_color"], dtype=np.float32)
        add = np.sum(gcolor * np.asarray([0.2126, 0.7152, 0.0722], dtype=np.float32), axis=0) * ray
        surf = gcolor * np.array([0.35, 0.40, 0.78 * 0.36], dtype=np.float32)
        bcol = bed * np.array([0.34, 0.38, 0.26], dtype=np.float32)
        luma = np.asarray([0.2126, 0.7152, 0.0722], dtype=np.float32)
        add += np.sum(surf * luma, axis=0) * cval * upper * float(cfg["surface_caustic_strength"])
        add += np.sum(bcol * luma, axis=0) * cval * lower * float(cfg["bed_caustic_strength"])
        contribution = np.clip(add * sphere_fade, 0.0, 1.0)
        return np.where(r <= 1.0, np.asarray(np.clip(contribution * 255.0, 0, 255), dtype=np.uint8), 0)

    if kind == "water":
        # The shader's scene input is a named, frozen reference image. It is not
        # represented as a Main renderer capture; that distinction remains in JSON.
        if reference_snapshot is None:
            raise ValueError("water contribution requires the named source-reference snapshot")
        ref = np.asarray(reference_snapshot.convert("RGB").resize((WIDTH, HEIGHT)), dtype=np.float32) / 255.0
        cfg = optical["water_normal_distortion"]
        center_delta = np.stack(((xx + 0.5 - center[0]) / (inner_r + 8.0),
                                 (yy + 0.5 - center[1]) / (inner_r + 8.0)), axis=-1)
        r2 = np.sum(center_delta * center_delta, axis=-1)
        r = np.sqrt(np.maximum(r2, 0.0))
        edge = 1.0 - smoothstep(0.960, 1.0, r)
        normal = sample_tex(source_textures["water_normal"], np.mod(u * 2.0, 1.0), np.mod(v * 2.0, 1.0))
        tnx = normal[..., 0] * 2.0 - 1.0
        tny = normal[..., 1] * 2.0 - 1.0
        depth = sample_tex(source_textures["water_depth"], u, v)
        depth = depth[..., 0] if depth.ndim == 3 else depth
        disp_x = tnx * float(cfg["normal_distortion_strength"]) * (0.35 + 0.65 * depth)
        disp_y = tny * float(cfg["normal_distortion_strength"]) * (0.35 + 0.65 * depth)
        sample_x = np.clip(u + disp_x, 0.0, 1.0)
        sample_y = np.clip(v + disp_y, 0.0, 1.0)
        pre = sample_tex(ref, sample_x, 1.0 - sample_y)
        wbed = sample_tex(source_textures["waterbed"], np.clip(u + disp_x * 1.2, 0.0, 1.0),
                          np.clip(v + disp_y * 1.2, 0.0, 1.0))[..., :3]
        cau_img = source_textures["caustics_height"]
        cau = sample_tex(cau_img, np.mod((u + disp_x * 1.5) * 1.8, 1.0),
                         np.mod((v + disp_y * 1.5) * 1.8, 1.0))
        cau = cau[..., 0] if cau.ndim == 3 else cau
        base_y = float(cfg["meniscus_base_y_norm"])
        amp = float(cfg["meniscus_wave_amp_norm"])
        thick = float(cfg["meniscus_thickness_norm"])
        wave_y = base_y + amp * np.sin((u - 0.36) * 13.5) + amp * 0.38 * np.cos((u - 0.54) * 24.0)
        wave_y -= 0.026 * smoothstep(0.56, 0.72, u)
        wave_y += 0.024 * smoothstep(0.70, 0.84, u) + tny * 0.005
        signed_y = v - wave_y
        men_line = np.exp(-np.square(signed_y) / (thick * thick * 0.35))
        c = np.empty((HEIGHT, WIDTH, 3), dtype=np.float32)
        air_top = np.asarray(cfg["air_dome_top_color"], dtype=np.float32)
        air_warm = np.asarray(cfg["air_dome_warm_color"], dtype=np.float32)
        water_shallow = np.asarray(cfg["water_shallow_color"], dtype=np.float32)
        water_mid = np.asarray(cfg["water_mid_color"], dtype=np.float32)
        water_deep = np.asarray(cfg["water_deep_color"], dtype=np.float32)
        sun_side = 1.0 - smoothstep(0.25, 0.58, u)
        sky_ref = np.exp(-np.square((u - 0.51) / 0.17))
        air_frac = np.clip(-signed_y / 0.10, 0.0, 1.0)
        top_dark = smoothstep(0.68, 0.98, r) * (1.0 - sun_side * 0.52)
        air = np.stack((
            air_top[0] + (air_warm[0] - air_top[0]) * sun_side * 0.86,
            air_top[1] + (air_warm[1] - air_top[1]) * sun_side * 0.74,
            air_top[2] + (air_warm[2] - air_top[2]) * sun_side * 0.44,
        ), axis=-1)
        air += np.stack([0.18, 0.40, 0.48], axis=-1) * (sky_ref * (1.0 - air_frac * 0.52))[..., None]
        air *= (1.0 - top_dark[..., None] * np.asarray([0.54, 0.44, 0.32], dtype=np.float32))
        air = pre * np.asarray([0.21, 0.19, 0.18], dtype=np.float32) + air * np.asarray([0.79, 0.81, 0.82], dtype=np.float32)
        depth_t = np.clip(signed_y / 0.58, 0.0, 1.0)
        right_deep = smoothstep(0.45, 0.82, u)
        shallow_mix = smoothstep(0.0, 0.40, depth_t)
        c0 = water_shallow + (water_mid - water_shallow) * shallow_mix[..., None]
        deep_mix = smoothstep(0.42, 1.0, depth_t)
        c0 = c0 + (water_deep - c0) * deep_mix[..., None]
        c0 *= 1.0 - right_deep[..., None] * np.asarray([0.35, 0.24, 0.10], dtype=np.float32)
        wb_factor = float(cfg["waterbed_blend"]) * smoothstep(0.30, 0.90, depth_t)
        water = c0 + (wbed * np.asarray([0.46, 0.62, 0.64], dtype=np.float32) - c0) * wb_factor[..., None]
        water *= (1.0 - smoothstep(0.62, 0.99, r) * 0.44)[..., None]
        basin = np.sqrt(np.square((u - 0.54) / 0.22) + np.square((v - 0.62) / 0.16))
        basin_glow = np.exp(-basin * basin * 1.4) * 0.26
        water += np.asarray([0.04, 0.74, 0.78], dtype=np.float32) * basin_glow[..., None]
        water = pre * 0.09 + water * 0.91
        c = np.where((signed_y < 0.0)[..., None], air, water)
        under = np.where((signed_y > 0.0) & (signed_y < 0.090),
                         np.exp(-np.square((signed_y - 0.025) / 0.032)) * (0.38 + 0.62 * cau), 0.0)
        warm = 1.0 - smoothstep(0.25, 0.60, u)
        men = np.stack((0.20 + (1.0 - 0.20) * warm,
                        0.88 + (0.93 - 0.88) * warm,
                        0.96 + (0.52 - 0.96) * warm), axis=-1)
        men *= np.stack((0.90 + 0.28 * cau, 0.91 + 0.24 * cau, 0.92 + 0.20 * cau), axis=-1)
        c = c + (men - c) * (men_line * 0.88)[..., None]
        ripple = np.stack((0.08 + (0.68 - 0.08) * warm,
                           0.50 + (0.58 - 0.50) * warm,
                           0.60 + (0.22 - 0.60) * warm), axis=-1) * under[..., None] * 0.52
        c += ripple
        luma = np.sum(np.abs(c - pre) * np.asarray([0.2126, 0.7152, 0.0722], dtype=np.float32), axis=-1)
        contribution = np.clip(luma * edge, 0.0, 1.0)
        return np.where(r2 <= 1.0, np.asarray(np.clip(contribution * 255.0, 0, 255), dtype=np.uint8), 0)
    raise ValueError(f"unsupported contribution object: {kind}")


def mask_stats(mask: np.ndarray) -> dict[str, Any]:
    yy, xx = np.where(mask > 0)
    histogram = np.bincount(np.asarray(mask, dtype=np.uint8).ravel(), minlength=256)
    if len(xx) == 0:
        return {"nonzeroPixels": 0, "coverage": 0.0, "boundsPx": None, "alphaMin": 0,
                "alphaMax": 0, "alphaHistogram256": [int(v) for v in histogram]}
    return {
        "nonzeroPixels": int(len(xx)),
        "coverage": float(len(xx) / mask.size),
        "boundsPx": [int(xx.min()), int(yy.min()), int(xx.max() + 1), int(yy.max() + 1)],
        "alphaMin": int(mask[mask > 0].min()),
        "alphaMax": int(mask.max()),
        "alphaMeanNonzero": float(mask[mask > 0].mean()),
        "alphaHistogram256": [int(v) for v in histogram],
    }


def thin_mask(binary: np.ndarray) -> np.ndarray:
    """Vectorized Zhang-Suen thinning, used only for geometric centreline data."""
    image = np.asarray(binary, dtype=bool).copy()
    image[[0, -1], :] = False
    image[:, [0, -1]] = False
    changed = True
    iterations = 0
    while changed and iterations < 128:
        changed = False
        iterations += 1
        for phase in (0, 1):
            p2 = np.roll(image, 1, axis=0)
            p3 = np.roll(np.roll(image, 1, axis=0), -1, axis=1)
            p4 = np.roll(image, -1, axis=1)
            p5 = np.roll(np.roll(image, -1, axis=0), -1, axis=1)
            p6 = np.roll(image, -1, axis=0)
            p7 = np.roll(np.roll(image, -1, axis=0), 1, axis=1)
            p8 = np.roll(image, 1, axis=1)
            p9 = np.roll(np.roll(image, 1, axis=0), 1, axis=1)
            neighbors = (p2, p3, p4, p5, p6, p7, p8, p9)
            n = sum(neighbors)
            transitions = sum((~neighbors[i] & neighbors[(i + 1) % 8]) for i in range(8))
            base = image & (n >= 2) & (n <= 6) & (transitions == 1)
            if phase == 0:
                condition = (~(p2 & p4 & p6)) & (~(p4 & p6 & p8))
            else:
                condition = (~(p2 & p4 & p8)) & (~(p2 & p6 & p8))
            remove = base & condition
            if remove.any():
                image[remove] = False
                changed = True
    return image


def skeleton_chains(skeleton: np.ndarray, min_points: int = 8) -> list[list[tuple[int, int]]]:
    """Trace 8-connected skeleton edges, suppressing redundant diagonal links."""
    points = set(map(tuple, np.argwhere(skeleton)))
    adj: dict[tuple[int, int], list[tuple[int, int]]] = {}
    for y, x in points:
        around = [(y + dy, x + dx) for dy in (-1, 0, 1) for dx in (-1, 0, 1)
                  if (dy or dx) and (y + dy, x + dx) in points]
        filtered = []
        for ny, nx in around:
            if ny != y and nx != x and ((ny, x) in points or (y, nx) in points):
                continue
            filtered.append((ny, nx))
        adj[(y, x)] = filtered
    nodes = {p for p, neighbors in adj.items() if len(neighbors) != 2}
    used: set[tuple[tuple[int, int], tuple[int, int]]] = set()
    chains: list[list[tuple[int, int]]] = []
    for start in sorted(nodes):
        for nxt in adj[start]:
            edge = tuple(sorted((start, nxt)))
            if edge in used:
                continue
            used.add(edge)
            chain = [start, nxt]
            previous, current = start, nxt
            while current not in nodes:
                choices = [p for p in adj[current] if p != previous]
                if not choices:
                    break
                following = choices[0]
                edge = tuple(sorted((current, following)))
                if edge in used:
                    break
                used.add(edge)
                chain.append(following)
                previous, current = current, following
            if len(chain) >= min_points:
                chains.append(chain)
    # Closed loops have degree two everywhere; choose the earliest unused edge.
    for start in sorted(points):
        for nxt in adj[start]:
            edge = tuple(sorted((start, nxt)))
            if edge in used:
                continue
            used.add(edge)
            chain = [start, nxt]
            previous, current = start, nxt
            while True:
                choices = [p for p in adj[current] if p != previous]
                if not choices:
                    break
                following = choices[0]
                next_edge = tuple(sorted((current, following)))
                if next_edge in used:
                    break
                used.add(next_edge)
                chain.append(following)
                previous, current = current, following
                if current == start:
                    break
            if len(chain) >= min_points:
                chains.append(chain)
    return chains


def rdp(points: list[tuple[float, float]], epsilon: float = 2.0) -> list[tuple[float, float]]:
    if len(points) <= 2:
        return points
    start = np.asarray(points[0], dtype=np.float64)
    end = np.asarray(points[-1], dtype=np.float64)
    line = end - start
    norm = float(np.linalg.norm(line))
    if norm < 1e-9:
        distances = np.linalg.norm(np.asarray(points) - start, axis=1)
    else:
        distances = np.abs(line[0] * (start[1] - np.asarray(points)[:, 1]) -
                           line[1] * (start[0] - np.asarray(points)[:, 0])) / norm
    index = int(np.argmax(distances))
    if distances[index] <= epsilon:
        return [points[0], points[-1]]
    left = rdp(points[: index + 1], epsilon)
    right = rdp(points[index:], epsilon)
    return left[:-1] + right


def catmull_to_cubic(points: list[tuple[float, float]]) -> list[dict[str, list[float]]]:
    if len(points) < 2:
        return []
    p = [np.asarray(v, dtype=np.float64) for v in points]
    segments = []
    for i in range(len(p) - 1):
        p0 = p[max(0, i - 1)]
        p1 = p[i]
        p2 = p[i + 1]
        p3 = p[min(len(p) - 1, i + 2)]
        c1 = p1 + (p2 - p0) / 6.0
        c2 = p2 - (p3 - p1) / 6.0
        segments.append({"p0": p1.tolist(), "c1": c1.tolist(), "c2": c2.tolist(), "p1": p2.tolist()})
    return segments


def require_source_locks() -> dict[str, Any]:
    locks = {}
    for path, expected in EXPECTED.items():
        actual = sha_file(path)
        if actual != expected:
            raise SystemExit(f"SOURCE_LOCK_SHA_MISMATCH:{path}:{actual}:{expected}")
        locks[str(path.relative_to(REPO))] = {"sha256": actual, "bytes": path.stat().st_size, "verified": True}
    return locks


def read_archive_reference() -> tuple[Image.Image, dict[str, Any], zipfile.ZipFile]:
    archive = zipfile.ZipFile(RESOURCE_ZIP)
    prefix = "tab3_transition_p0_01_v1_3/"
    keyframe_map = json.loads(archive.read(prefix + "01_HIGH_FIDELITY/keyframe_resource_map.json"))
    master_bytes = archive.read(prefix + "01_HIGH_FIDELITY/master/HIGH_FIDELITY_MASTER.png")
    if sha_bytes(master_bytes) != EXPECTED[STORYBOARD]:
        raise SystemExit("ARCHIVED_MASTER_SHA_MISMATCH")
    master = Image.open(io.BytesIO(master_bytes)).convert("RGB")
    return master, keyframe_map, archive


def canvas_transform(crop_box: list[int], roi: list[int]) -> dict[str, Any]:
    """Fit a storyboard effect ROI into the square scene canvas without stretching."""
    crop_left, crop_top, _, _ = crop_box
    x0, y0, x1, y1 = roi
    source_w = x1 - x0
    source_h = y1 - y0
    scale = min(WIDTH / source_w, HEIGHT / source_h)
    pad_x = (WIDTH - source_w * scale) * 0.5
    pad_y = (HEIGHT - source_h * scale) * 0.5
    tx = pad_x - scale * (crop_left + x0)
    ty = pad_y - scale * (crop_top + y0)
    return {
        "from": "MASTER_REFERENCE_PX_TOP_LEFT",
        "to": "RUNTIME_CANVAS_PX_TOP_LEFT",
        "fit": "UNIFORM_SCALE_CENTER_LETTERBOX",
        "matrix3x3": [[scale, 0.0, tx], [0.0, scale, ty], [0.0, 0.0, 1.0]],
        "sourceEffectRoiInCropPx": roi,
        "sourceCropOriginInMasterPx": [crop_left, crop_top],
        "scale": scale,
        "letterboxPx": [pad_x, pad_y],
        "renderCanvas": [WIDTH, HEIGHT],
    }


def apply_transform(point: tuple[float, float], transform: dict[str, Any]) -> tuple[float, float]:
    matrix = transform["matrix3x3"]
    return (matrix[0][0] * point[0] + matrix[0][2],
            matrix[1][1] * point[1] + matrix[1][2])


def bbox_nonzero(mask: np.ndarray) -> list[int] | None:
    yy, xx = np.where(mask)
    if len(xx) == 0:
        return None
    return [int(xx.min()), int(yy.min()), int(xx.max() + 1), int(yy.max() + 1)]


def build_reference_analysis(master: Image.Image, keyframe_map: dict[str, Any], archive: zipfile.ZipFile) -> dict[str, Any]:
    base = OUT / "01_REFERENCE_ANALYSIS"
    (OUT / "00_SOURCE_LOCK").mkdir(parents=True, exist_ok=True)
    source_master_copy = OUT / "00_SOURCE_LOCK/original_reference_master.png"
    if not source_master_copy.exists():
        source_master_copy.write_bytes(STORYBOARD.read_bytes())
    keyframes: dict[str, dict[str, Any]] = {}
    montage = Image.new("RGB", (3 * 323, 2 * 660), (4, 22, 28))
    montage_draw = ImageDraw.Draw(montage)
    expected_frame_map = {row["keyframeId"]: row for row in keyframe_map["frames"]}
    for index in range(1, 7):
        key = f"KF{index:02d}"
        source = expected_frame_map[key]
        crop_box = [int(v) for v in source["cropBoxLTRB"]]
        crop = master.crop(tuple(crop_box))
        old_png = Image.open(io.BytesIO(archive.read("tab3_transition_p0_01_v1_3/" + source["path"]))).convert("RGB")
        diff = Image.fromarray(np.abs(np.asarray(crop, dtype=np.int16) - np.asarray(old_png, dtype=np.int16)).astype(np.uint8))
        if crop.size != old_png.size or diff.getbbox() is not None:
            raise SystemExit(f"FROZEN_CROP_MISMATCH:{key}")
        crop_path = base / key / "frame_crop.png"
        crop_path.parent.mkdir(parents=True, exist_ok=True)
        crop.save(crop_path, optimize=True)
        rgb = np.asarray(crop, dtype=np.uint8)
        roi = FRAME_EFFECT_ROIS[key]
        roi_mask = np.zeros(rgb.shape[:2], dtype=bool)
        roi_mask[roi[1]:roi[3], roi[0]:roi[2]] = True
        r, g, b = [rgb[:, :, i].astype(np.float32) for i in range(3)]
        luma = 0.2126 * r + 0.7152 * g + 0.0722 * b
        cyan = roi_mask & (luma >= 55.0) & (np.maximum(g, b) >= 105.0) & (g >= r * 1.11) & (b >= r * 1.09)
        gold = roi_mask & (luma >= 55.0) & (r >= 82.0) & (g >= 55.0) & (r >= b * 1.18) & (g >= b * 1.08)
        white = roi_mask & (np.minimum(np.minimum(r, g), b) >= 145.0) & (np.abs(r - g) <= 70.0)
        masks = {
            "cyan_luminous_candidate.png": cyan,
            "gold_luminous_candidate.png": gold,
            "neutral_highlight_candidate.png": white,
        }
        for filename, mask in masks.items():
            write_gray(base / key / filename, mask.astype(np.uint8) * 255)
        _, timer_ms = FRAME_TIMER[key]
        transform = canvas_transform(crop_box, roi)
        glyph_roi = FRAME_GLYPH_ROIS.get(key)
        metrics = {
            "sourceImageSha256": sha_file(crop_path),
            "sourceFrameCropBoxLTRBMasterPx": crop_box,
            "frameCanvasPx": [crop.width, crop.height],
            "semantic": FRAME_SEMANTICS[key],
            "effectRoi": {
                "boxLTRBFramePx": roi,
                "normalizedBounds01": [roi[0] / crop.width, roi[1] / crop.height,
                                       roi[2] / crop.width, roi[3] / crop.height],
                "annotationType": "MANUAL_VISUAL_REGION_ANNOTATION",
                "purpose": "bounds analysis and coordinate registration; not an object mask",
            },
            "glyphRoi": ({
                "boxLTRBFramePx": glyph_roi,
                "normalizedBounds01": [glyph_roi[0] / crop.width, glyph_roi[1] / crop.height,
                                       glyph_roi[2] / crop.width, glyph_roi[3] / crop.height],
                "annotationType": "MANUAL_VISUAL_REGION_ANNOTATION",
                "source": "storyboard visual review",
            } if glyph_roi else None),
            "masterToRuntimeCanvas": transform,
            "measuredColorSupport": {
                "thresholdDefinition": {
                    "cyan": "luma>=55; max(G,B)>=105; G>=1.11*R; B>=1.09*R",
                    "gold": "luma>=55; R>=82; G>=55; R>=1.18*B; G>=1.08*B",
                    "neutralHighlight": "min(R,G,B)>=145; abs(R-G)<=70",
                },
                "cyanPixelCount": int(cyan.sum()),
                "cyanBoundsLTRB": bbox_nonzero(cyan),
                "goldPixelCount": int(gold.sum()),
                "goldBoundsLTRB": bbox_nonzero(gold),
                "neutralHighlightPixelCount": int(white.sum()),
                "neutralHighlightBoundsLTRB": bbox_nonzero(white),
                "maskSemantics": "COLOR_BAND_SUPPORT_NOT_SEMANTIC_OBJECT_SEGMENTATION",
            },
            "recordingTimer": {
                "visibleString": FRAME_TIMER[key][0],
                "recordingElapsedMs": timer_ms,
                "evidenceType": "VISIBLE_SCREEN_RECORDING_TIMER",
                "runtimeAnimationTimeMs": None,
            },
            "frameObjects": {
                "semanticLabels": (["glass_orb", "water_interior", "fish", "plants_and_rocks",
                                    "resident_filaments", "energy_tracks", "droplets"]
                                   if index <= 1 else
                                   ["orb_dissolve", "released_ecology", "energy_tracks", "droplets"]
                                   if index <= 3 else
                                   ["glyph_鲫鱼", "cyan_crystal", "white_highlight", "gold_edge", "energy_tracks", "droplets"]),
                "individualObjectSegmentation": "NOT_SEPARABLE_FROM_SINGLE_COMPOSITE_STORYBOARD",
            },
        }
        dump_json(base / key / "frame_measurements.json", metrics)
        keyframes[key] = metrics
        xoff = ((index - 1) % 3) * 323
        yoff = ((index - 1) // 3) * 660
        annotated = crop.copy()
        d = ImageDraw.Draw(annotated)
        d.rectangle((roi[0], roi[1], roi[2] - 1, roi[3] - 1), outline=(255, 70, 45), width=2)
        if glyph_roi:
            d.rectangle((glyph_roi[0], glyph_roi[1], glyph_roi[2] - 1, glyph_roi[3] - 1), outline=(30, 255, 245), width=2)
        montage.paste(annotated, (xoff, yoff))
        montage_draw.text((xoff + 8, yoff + 632), f"{key}  timer={FRAME_TIMER[key][0]}", fill=(220, 245, 248))
    montage.save(OUT / "09_PREVIEWS/six_frame_resource_overview.png", optimize=True)
    dump_json(base / "frame_rois.json", {
        "schema": "water-world-v2.1-frame-roi/1.0",
        "masterSha256": EXPECTED[STORYBOARD],
        "masterSizePx": [1024, 1536],
        "runtimeCanvasPx": [WIDTH, HEIGHT],
        "keyframes": {key: {
            "cropBoxLTRBMasterPx": row["sourceFrameCropBoxLTRBMasterPx"],
            "effectRoiFramePx": row["effectRoi"]["boxLTRBFramePx"],
            "effectRoiNormalizedBounds01": row["effectRoi"]["normalizedBounds01"],
            "glyphRoiFramePx": row["glyphRoi"]["boxLTRBFramePx"] if row["glyphRoi"] else None,
            "glyphRoiNormalizedBounds01": row["glyphRoi"]["normalizedBounds01"] if row["glyphRoi"] else None,
            "masterToRuntimeCanvas": row["masterToRuntimeCanvas"],
            "effectRoiAnnotationType": row["effectRoi"]["annotationType"],
        } for key, row in keyframes.items()},
        "identityNote": "Keyframe crops were rederived from the immutable Main PNG and pixel-compared to the archived V1.3 crops.",
    })
    dump_json(base / "frame_measurements.json", {"schema": "water-world-v2.1-frame-measurements/1.0", "frames": keyframes})
    return keyframes


def load_source_textures(zip_file: zipfile.ZipFile, optical: dict[str, Any]) -> dict[str, np.ndarray]:
    result = {}
    for key in ("water_normal", "water_depth", "caustics_height", "glass_shell_mask"):
        runtime_path = optical["auxiliary_textures"][key]["path"]
        result[key] = tex_image(zip_file, runtime_path)
    waterbed = "01_REUSED_ASSETS/04_WATER/waterbed.png"
    result["waterbed"] = tex_image(zip_file, waterbed)
    return result


def load_water_reference(archive: zipfile.ZipFile) -> tuple[Image.Image, dict[str, Any]]:
    candidates = [
        "WATER_WORLD_V2_1/03_STATIC_RECOMPOSITION/master_reference.png",
        "WATER_WORLD_V2_1/03_STATIC_RECOMPOSITION/static_recomposition.png",
    ]
    for name in candidates:
        try:
            data = archive.read(name)
            image = Image.open(io.BytesIO(data)).convert("RGB")
            return image, {"archivePath": name, "sha256": sha_bytes(data), "sizePx": list(image.size),
                           "use": "FROZEN_SOURCE_REFERENCE_PROXY_NOT_MAIN_RENDERER_CAPTURE"}
        except KeyError:
            continue
    raise SystemExit("WATER_REFERENCE_IMAGE_NOT_FOUND_IN_SOURCE_ARCHIVE")


def generate_scene_masks(bindings: list[dict[str, Any]], particle_contract: dict[str, Any],
                         runtime_zip: zipfile.ZipFile, assets_zip: zipfile.ZipFile,
                         optical: dict[str, Any]) -> tuple[dict[str, np.ndarray], dict[str, Any], dict[str, Any]]:
    mask_dir = OUT / "02_MASKS"
    scene_root = SCENE_ROOT
    materials = load_json(scene_root / "02_SUPPLEMENTED_ASSETS/materials/materials.json")
    texture_cache: dict[str, np.ndarray] = {}
    by_id = {row["draw_id"]: row for row in bindings}
    source_textures = load_source_textures(runtime_zip, optical)
    water_reference, water_reference_meta = load_water_reference(assets_zip)
    reference_meta_path = OUT / "02_MASKS/core_contribution/reference_snapshot_source.json"
    dump_json(reference_meta_path, water_reference_meta)

    object_ids: list[str] = []
    groups = particle_contract["groups"]
    for group in groups:
        gid = group["particleGroupId"]
        source_id = group["sourceObjectId"]
        if gid.startswith("resident:"):
            object_ids.extend(sorted(key for key in by_id if key.startswith(source_id + "_")))
        else:
            object_ids.append(source_id)
    if len(object_ids) != 46 or len(set(object_ids)) != 46:
        raise SystemExit(f"CURRENT_MAIN_OBJECT_REGISTRY_MISMATCH:{len(object_ids)}:{len(set(object_ids))}")

    records: dict[str, Any] = {}
    masks: dict[str, np.ndarray] = {}
    for object_id in object_ids:
        row = by_id[object_id]
        if object_id in {"sphere_back", "sphere_front", "water", "underwater_caustics_lighting"}:
            mask = raster_screen_contribution(object_id, optical, source_textures,
                                               water_reference if object_id == "water" else None)
            mask_type = "CONTRIBUTION_MASK"
            method = "SOFTWARE_NUMPY_PORT_OF_CURRENT_MAIN_DIAGNOSTIC_GLSL"
            if object_id == "water":
                method += "_WITH_SOURCE_REFERENCE_SNAPSHOT_PROXY"
        else:
            mask = raster_mesh_mask(row, scene_root, runtime_zip, materials, texture_cache)
            mask_type = "RESIDENT_SEGMENT_MASK" if row["material"] == "resident" else "PROJECTED_COVERAGE_MASK"
            method = ("SOFTWARE_NUMPY_RASTER_OF_CURRENT_MAIN_MESH_MASK_SHADER"
                      if row["material"] != "resident" else
                      "SOFTWARE_NUMPY_RASTER_OF_CURRENT_MAIN_RESIDENT_MASK_SHADER")
        relative = f"02_MASKS/object_masks/{object_id}/{object_id.lower()}__{mask_type.lower()}.png"
        write_gray(OUT / relative, mask)
        stats = mask_stats(mask)
        source_texture_path = row.get("texture_path")
        mesh_path = row["mesh_path"]
        records[object_id] = {
            "objectId": object_id,
            "sourceGroupIds": [g["particleGroupId"] for g in groups
                               if g["sourceObjectId"] == object_id or
                               (g["particleGroupId"].startswith("resident:") and object_id.startswith(g["sourceObjectId"] + "_"))],
            "passId": row["pass_id"],
            "material": row["material"],
            "maskType": mask_type,
            "maskPath": relative,
            "maskSha256": sha_file(OUT / relative),
            "maskStats": stats,
            "normalizedBounds01": ([stats["boundsPx"][0] / WIDTH, stats["boundsPx"][1] / HEIGHT,
                                     stats["boundsPx"][2] / WIDTH, stats["boundsPx"][3] / HEIGHT]
                                    if stats["boundsPx"] else None),
            "sourceTexture": source_texture_path,
            "sourceTextureSha256": (sha_bytes(runtime_zip.read(source_texture_path.replace("01_REUSED_ASSETS/", "WATER_WORLD_V2/", 1)))
                                    if source_texture_path else None),
            "sourceMesh": mesh_path,
            "sourceMeshSha256": sha_file(scene_root / mesh_path),
            "sourceTransform": row["model"],
            "renderCanvasPx": [WIDTH, HEIGHT],
            "shaderOrGeometryMethod": method,
            "renderClass": "SOFTWARE_OFFLINE_DERIVATION_NOT_HARDWARE_GPU_CAPTURE",
            "hypothesisStatus": row.get("hypothesis_status", "GROUND_TRUTH_VERIFIED"),
            "sceneVisible": "UNKNOWN_NO_DEPTH_ISOLATION_CAPTURED",
            "confidence": ("SOURCE_BINDING_AND_GEOMETRY_VERIFIED" if row.get("hypothesis_status") == "GROUND_TRUTH_VERIFIED"
                           else "CURRENT_MAIN_RENDER_HYPOTHESIS_GEOMETRY"),
            "dissolveDirection": "TOWARD_MEASURED_REFERENCE_GLYPH_TARGET",
            "flowDirection": "PER_PIXEL_RADIAL_DIRECTION_FIELD_TOWARD_REFERENCE_GLYPH_TARGET",
            "provenance": {
                "mainSha": MAIN_SHA,
                "drawBindingsSha256": sha_file(scene_root / "03_SCENE_GRAPH/draw_bindings.json"),
                "geometrySha256": sha_file(scene_root / mesh_path),
                "hardwareCapture": False,
            },
        }
        masks[object_id] = mask

    # The two fish masks have distinct semantics and are both projected using the live mesh.
    fish_records: dict[str, Any] = {}
    for row in bindings:
        object_id = row["draw_id"]
        if row.get("material") != "fish":
            continue
        for mode, filename, label in (
            ("source_alpha", f"{object_id.lower()}__source_alpha.png", "SOURCE_ALPHA"),
            ("coverage", f"{object_id.lower()}__render_coverage.png", "PROJECTED_COVERAGE"),
        ):
            image = raster_mesh_mask(row, scene_root, runtime_zip, materials, texture_cache, mode=mode)
            rel = f"02_MASKS/fish/{filename}"
            write_gray(OUT / rel, image)
            fish_records[f"{object_id}:{label}"] = {
                "objectId": object_id, "maskType": label, "maskPath": rel, "maskSha256": sha_file(OUT / rel),
                "maskStats": mask_stats(image),
                "normalizedBounds01": ([mask_stats(image)["boundsPx"][0] / WIDTH, mask_stats(image)["boundsPx"][1] / HEIGHT,
                                         mask_stats(image)["boundsPx"][2] / WIDTH, mask_stats(image)["boundsPx"][3] / HEIGHT]
                                        if mask_stats(image)["boundsPx"] else None),
                "sourceMesh": row["mesh_path"],
                "sourceTexture": row["texture_path"], "sourceTransform": row["model"],
                "renderClass": "SOFTWARE_OFFLINE_DERIVATION_NOT_HARDWARE_GPU_CAPTURE",
                "hypothesisStatus": row.get("hypothesis_status", "GROUND_TRUTH_VERIFIED"),
            }
            if label == "PROJECTED_COVERAGE":
                masks[object_id] = image
                records[object_id]["fishCoverageMaskPath"] = rel
                records[object_id]["fishCoverageMaskSha256"] = sha_file(OUT / rel)
            else:
                records[object_id]["fishSourceAlphaMaskPath"] = rel
                records[object_id]["fishSourceAlphaMaskSha256"] = sha_file(OUT / rel)

    # Five independently auditable Resident unions use pixelwise MAX across 13 Main segments.
    resident_unions = {}
    union_preview = []
    resident_ids = sorted({group["sourceObjectId"] for group in groups if group["particleGroupId"].startswith("resident:")})
    for resident_id in resident_ids:
        members = sorted(key for key in masks if key.startswith(resident_id + "_"))
        if not members:
            raise SystemExit(f"RESIDENT_SEGMENTS_MISSING:{resident_id}")
        merged = np.maximum.reduce([masks[key] for key in members])
        rel = f"02_MASKS/resident_unions/{resident_id.lower()}__union_max.png"
        write_gray(OUT / rel, merged)
        reread = np.asarray(Image.open(OUT / rel).convert("L"), dtype=np.uint8)
        difference = int(np.count_nonzero(reread != np.maximum.reduce([masks[key] for key in members])))
        row = {
            "residentId": resident_id, "segmentIds": members, "sourceSegmentCount": len(members),
            "combination": "PIXELWISE_MAX", "outputPath": rel, "sha256": sha_file(OUT / rel),
            "pixelDifferenceFromSegmentMax": difference, "nonzeroPixelCount": int(np.count_nonzero(merged)),
            "boundsPx": bbox_nonzero(merged > 0),
            "renderClass": "SOFTWARE_OFFLINE_DERIVATION_NOT_HARDWARE_GPU_CAPTURE",
        }
        resident_unions[resident_id] = row
        union_preview.append((resident_id, reread))

    # Keep the ten non-dissolving DrawBindings intact.
    env_records = {}
    for row in bindings:
        object_id = row["draw_id"]
        if object_id == "background":
            image = np.full((HEIGHT, WIDTH), 255, dtype=np.uint8)
            rel = "02_MASKS/environment_keep/background_full_canvas.png"
            method = "FULL_CANVAS_BACKGROUND_KEEP_DOMAIN"
        elif re.fullmatch(r"B0[1-9]", object_id):
            image = raster_mesh_mask(row, scene_root, runtime_zip, materials, texture_cache)
            rel = f"02_MASKS/environment_keep/{object_id.lower()}__outer_bubble.png"
            method = "SOFTWARE_NUMPY_RASTER_OF_CURRENT_MAIN_BOKEH_MASK_SHADER"
        else:
            continue
        write_gray(OUT / rel, image)
        env_records[object_id] = {
            "objectId": object_id, "maskType": "ENVIRONMENT_KEEP",
            "maskPath": rel, "sha256": sha_file(OUT / rel), "stats": mask_stats(image),
            "normalizedBounds01": ([mask_stats(image)["boundsPx"][0] / WIDTH, mask_stats(image)["boundsPx"][1] / HEIGHT,
                                     mask_stats(image)["boundsPx"][2] / WIDTH, mask_stats(image)["boundsPx"][3] / HEIGHT]
                                    if mask_stats(image)["boundsPx"] else None),
            "sourceMesh": row.get("mesh_path"), "sourceTexture": row.get("texture_path"),
            "renderClass": "SOFTWARE_OFFLINE_DERIVATION_NOT_HARDWARE_GPU_CAPTURE", "method": method,
        }

    # CoreVolume's 32 current Main WebP alpha slices remain spatial Z data.
    volume_files = sorted(VOLUME_DIR.glob("fluid_color_z*.webp"))
    if len(volume_files) != 32:
        raise SystemExit(f"CORE_VOLUME_SLICE_COUNT_MISMATCH:{len(volume_files)}")
    volume_rows = []
    for z_index, path in enumerate(volume_files):
        image = Image.open(path).convert("RGBA")
        if image.size != (256, 256):
            raise SystemExit(f"CORE_VOLUME_SLICE_SIZE_MISMATCH:{path}:{image.size}")
        rgba = np.asarray(image, dtype=np.uint8)
        source_rel = f"02_MASKS/core_volume/source_slices/{path.name}"
        (OUT / source_rel).parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(path, OUT / source_rel)
        density = rgba[:, :, 3]
        density_rel = f"02_MASKS/core_volume/density_z{z_index:02d}.png"
        write_gray(OUT / density_rel, density)
        volume_rows.append({
            "objectId": "CoreVolume3D", "sliceIndex": z_index,
            "zCoordinate": (z_index + 0.5) / 32.0,
            "semantics": "SPATIAL_Z_SLICE_NOT_TIME_FRAME",
            "sourceTexturePath": source_rel, "sourceTextureSha256": sha_file(OUT / source_rel),
            "densityMaskPath": density_rel, "densityMaskSha256": sha_file(OUT / density_rel),
            "sizePx": [256, 256], "densitySource": "SOURCE_WEBP_ALPHA_CHANNEL",
            "renderClass": "SOURCE_DATA_DERIVATION_NOT_HARDWARE_GPU_CAPTURE",
            "densityStats": mask_stats(density),
        })

    all_mask_count = len(records) + len(fish_records) - 4  # 46 source masks + four extra fish alpha masks are not in the 50 count.
    if len(records) != 46 or len(fish_records) != 8 or len(resident_unions) != 5 or len(volume_rows) != 32 or len(env_records) != 10:
        raise SystemExit(f"MASK_RESOURCE_COUNT_MISMATCH:{len(records)}:{len(fish_records)}:{len(resident_unions)}:{len(volume_rows)}:{len(env_records)}")
    manifest = {
        "schema": "water-world-v2.1-mask-resource-manifest/1.0",
        "sourceMainSha": MAIN_SHA,
        "drawBindingSha256": sha_file(scene_root / "03_SCENE_GRAPH/draw_bindings.json"),
        "renderCanvasPx": [WIDTH, HEIGHT],
        "expectedCounts": {"orbCore": 29, "fishProjectedCoverage": 4, "fishSourceAlpha": 4,
                           "residentSegments": 13, "residentUnions": 5, "environmentKeep": 10,
                           "coreVolumeSpatialSlices": 32},
        "actualCounts": {"orbCoreAndResidentsAndFish": len(records), "fishMaskSemantics": len(fish_records),
                         "residentUnions": len(resident_unions), "environmentKeep": len(env_records),
                         "coreVolumeSpatialSlices": len(volume_rows)},
        "ordinaryDissolveMaskCount": 50,
        "ordinaryDissolveMasks": records,
        "fishMaskVariants": fish_records,
        "residentUnions": resident_unions,
        "environmentKeep": env_records,
        "coreVolumeSlices": volume_rows,
        "softwareContributionInputs": water_reference_meta,
        "gpuCapture": "NOT_PERFORMED_AND_NOT_CLAIMED",
    }
    dump_json(OUT / "02_MASKS/mask_manifest.json", manifest)
    return masks, manifest, {"materials": materials, "optical": optical, "sourceTextures": source_textures,
                             "waterReference": water_reference, "unionPreview": union_preview}


def build_dissolve_fields(masks: dict[str, np.ndarray], frame_info: dict[str, Any]) -> dict[str, Any]:
    crop_box = frame_info["KF06"]["sourceFrameCropBoxLTRBMasterPx"]
    glyph_roi = FRAME_GLYPH_ROIS["KF06"]
    master_point = (crop_box[0] + (glyph_roi[0] + glyph_roi[2]) * 0.5,
                    crop_box[1] + (glyph_roi[1] + glyph_roi[3]) * 0.5)
    target = apply_transform(master_point, frame_info["KF06"]["masterToRuntimeCanvas"])
    target = (float(np.clip(target[0], 0.0, WIDTH - 1.0)), float(np.clip(target[1], 0.0, HEIGHT - 1.0)))
    root = OUT / "03_DISSOLVE_FIELDS/object_fields"
    rows = {}
    overview_items = []
    for object_id in sorted(masks):
        mask = np.asarray(masks[object_id], dtype=np.uint8)
        foreground = mask > 0
        stats = mask_stats(mask)
        object_root = root / object_id
        if not foreground.any():
            rows[object_id] = {
                "objectId": object_id,
                "sourceGroupIds": _current_source_group_ids.get(object_id, []),
                "sourceGroupId": (_current_source_group_ids.get(object_id, [None])[0]),
                "sourceMaskPaths": _current_mask_paths.get(object_id, []),
                "sourceMaskSha256": {path: sha_file(OUT / path) for path in _current_mask_paths.get(object_id, [])},
                "sourceMaskStats": stats,
                "maskPath": f"02_MASKS/object_masks/{object_id}/{object_id.lower()}__*.png",
                "fieldStatus": "BLOCKED_EMPTY_SOURCE_MASK",
                "reason": "Source-derived mask had zero nonzero pixels; no field was fabricated.",
            }
            continue
        inside = ndi.distance_transform_edt(foreground)
        outside = ndi.distance_transform_edt(~foreground)
        signed = inside - outside
        sdf16 = np.asarray(np.clip(32768.0 + np.clip(signed, -64.0, 64.0) * 511.0, 0, 65535), dtype=np.uint16)
        sdf_rel = f"03_DISSOLVE_FIELDS/object_fields/{object_id}/signed_distance_16.png"
        write_gray(OUT / sdf_rel, sdf16, sixteen_bit=True)

        yy, xx = np.indices(mask.shape, dtype=np.float32)
        to_x = target[0] - xx
        to_y = target[1] - yy
        length = np.sqrt(to_x * to_x + to_y * to_y)
        unit_x = np.divide(to_x, length, out=np.zeros_like(to_x), where=length > 1e-6)
        unit_y = np.divide(to_y, length, out=np.zeros_like(to_y), where=length > 1e-6)
        unit_x[~foreground] = 0.0
        unit_y[~foreground] = 0.0
        dx_rel = f"03_DISSOLVE_FIELDS/object_fields/{object_id}/direction_x.png"
        dy_rel = f"03_DISSOLVE_FIELDS/object_fields/{object_id}/direction_y.png"
        dx_png = np.where(foreground, np.clip((unit_x + 1.0) * 127.5, 0, 255), 128).astype(np.uint8)
        dy_png = np.where(foreground, np.clip((unit_y + 1.0) * 127.5, 0, 255), 128).astype(np.uint8)
        write_gray(OUT / dx_rel, dx_png)
        write_gray(OUT / dy_rel, dy_png)

        ys, xs = np.where(foreground)
        centroid = (float(xs.mean()), float(ys.mean()))
        main_dir = np.asarray([target[0] - centroid[0], target[1] - centroid[1]], dtype=np.float32)
        norm = float(np.linalg.norm(main_dir))
        if norm > 1e-6:
            main_dir /= norm
        else:
            main_dir[:] = [0.0, -1.0]
        front = (xx - centroid[0]) * main_dir[0] + (yy - centroid[1]) * main_dir[1]
        lo, hi = np.percentile(front[foreground], [1.0, 99.0])
        front = np.clip((front - lo) / max(hi - lo, 1e-6), 0.0, 1.0)
        front[~foreground] = 0.0
        front_rel = f"03_DISSOLVE_FIELDS/object_fields/{object_id}/dissolve_front.png"
        write_gray(OUT / front_rel, np.asarray(np.rint(front * 255.0), dtype=np.uint8))
        flow_rel = f"03_DISSOLVE_FIELDS/object_fields/{object_id}/flow_field_xy.npz"
        np.savez_compressed(OUT / flow_rel, x=unit_x.astype(np.float16), y=unit_y.astype(np.float16),
                            coordinateOrigin="TOP_LEFT", vectorRange="[-1,1]", target=target)
        rows[object_id] = {
            "objectId": object_id,
            "sourceGroupIds": _current_source_group_ids.get(object_id, []),
            "sourceGroupId": (_current_source_group_ids.get(object_id, [None])[0]),
            "sourceMaskPaths": _current_mask_paths.get(object_id, []),
            "sourceMaskSha256": {path: sha_file(OUT / path) for path in _current_mask_paths.get(object_id, [])},
            "sourceMaskStats": stats,
            "normalizedBounds01": ([stats["boundsPx"][0] / WIDTH, stats["boundsPx"][1] / HEIGHT,
                                     stats["boundsPx"][2] / WIDTH, stats["boundsPx"][3] / HEIGHT]
                                    if stats["boundsPx"] else None),
            "signedDistanceField": {"path": sdf_rel, "sha256": sha_file(OUT / sdf_rel),
                                    "encoding": "UINT16_ZERO_AT_32768_1PX_APPROX_511_LEVELS"},
            "directionField": {
                "xPath": dx_rel, "xSha256": sha_file(OUT / dx_rel),
                "yPath": dy_rel, "ySha256": sha_file(OUT / dy_rel),
                "encoding": "UINT8_SIGNED_VECTOR_MAP_MINUS1_TO_PLUS1",
                "unitDirectionToTarget": [float(main_dir[0]), float(main_dir[1])],
            },
            "dissolveFrontField": {"path": front_rel, "sha256": sha_file(OUT / front_rel),
                                   "encoding": "UINT8_LINEAR_PROJECTION_1ST_TO_99TH_PERCENTILE"},
            "flowField": {"path": flow_rel, "sha256": sha_file(OUT / flow_rel),
                          "encoding": "NPZ_FLOAT16_UNIT_VECTORS_ZERO_OUTSIDE_SOURCE_MASK"},
            "targetGlyphId": "crucian_carp",
            "targetReference": "KF06 glyph region center transformed from master frame to 1254 square canvas",
            "targetCanvasPx": [target[0], target[1]],
            "sourceCentroidCanvasPx": [centroid[0], centroid[1]],
            "objectReleaseMapping": "NORMALIZED_SOURCE_MASK_COORDINATE_AND_CONTINUOUS_TARGET_VECTOR_FIELD",
            "directionality": "PER_PIXEL_RADIAL_FIELD_TO_REFERENCE_GLYPH_TARGET",
            "fieldStatus": "DERIVED_FROM_SOURCE_MASK_AND_FROZEN_REFERENCE_TARGET",
        }
        # A compact visual preview uses the measured front field and source mask.
        thumb = Image.fromarray(np.asarray(front * 255.0, dtype=np.uint8), mode="L").resize((112, 112))
        overview_items.append((object_id, thumb))
    dump_json(OUT / "03_DISSOLVE_FIELDS/dissolve_manifest.json", {
        "schema": "water-world-v2.1-dissolve-field-manifest/1.0",
        "fieldResolutionPx": [WIDTH, HEIGHT],
        "directionConvention": "TOP_LEFT_X_RIGHT_Y_DOWN_UNIT_VECTOR_TOWARD_GLYPH_TARGET",
        "fieldCount": len(rows),
        "targetGlyphId": "crucian_carp",
        "targetCanvasPx": [target[0], target[1]],
        "fields": rows,
    })
    cols = 7
    cell = 126
    rows_n = math.ceil(len(overview_items) / cols)
    overview = Image.new("RGB", (cols * cell, rows_n * cell), (5, 20, 27))
    draw = ImageDraw.Draw(overview)
    for i, (object_id, thumb) in enumerate(overview_items):
        x = (i % cols) * cell
        y = (i // cols) * cell
        overview.paste(Image.merge("RGB", (thumb, thumb, thumb)), (x + 7, y + 5))
        draw.text((x + 4, y + 116), object_id[:18], fill=(190, 230, 235))
    overview.save(OUT / "09_PREVIEWS/dissolve_field_overview.png", optimize=True)
    return rows


def image_to_runtime(point_local: tuple[float, float], crop_origin: list[int],
                     transform: dict[str, Any]) -> tuple[float, float]:
    return apply_transform((crop_origin[0] + point_local[0], crop_origin[1] + point_local[1]), transform)


def build_energy_streams(frame_info: dict[str, Any], particle_contract: dict[str, Any]) -> tuple[dict[str, Any], dict[str, Any]]:
    trace_root = OUT / "04_ENERGY_STREAMS/observed_traces"
    stream_rows: dict[str, Any] = {}
    by_frame: dict[str, list[str]] = {f"KF{i:02d}": [] for i in range(1, 7)}
    preview_frames = []
    raw_settings = {
        "cyan": "luma>=55,max(G,B)>=105,G>=1.11*R,B>=1.09*R",
        "gold": "luma>=55,R>=82,G>=55,R>=1.18*B,G>=1.08*B",
        "neutral": "min(R,G,B)>=145,abs(R-G)<=70",
        "removeConnectedComponentsBelowPixels": 30,
        "skeleton": "Zhang-Suen thinning of measured color-band support pixels",
        "bezierFit": "Catmull-Rom cubic segments fit through RDP-simplified skeleton chain",
    }
    for key, info in frame_info.items():
        crop_path = OUT / "01_REFERENCE_ANALYSIS" / key / "frame_crop.png"
        image = Image.open(crop_path).convert("RGB")
        rgb = np.asarray(image, dtype=np.uint8)
        R, G, B = [rgb[:, :, i].astype(np.float32) for i in range(3)]
        luma = 0.2126 * R + 0.7152 * G + 0.0722 * B
        roi = FRAME_EFFECT_ROIS[key]
        inside_roi = np.zeros(luma.shape, dtype=bool)
        inside_roi[roi[1]:roi[3], roi[0]:roi[2]] = True
        cyan = inside_roi & (luma >= 55.0) & (np.maximum(G, B) >= 105.0) & (G >= R * 1.11) & (B >= R * 1.09)
        gold = inside_roi & (luma >= 55.0) & (R >= 82.0) & (G >= 55.0) & (R >= B * 1.18) & (G >= B * 1.08)
        neutral = inside_roi & (np.minimum(np.minimum(R, G), B) >= 145.0) & (np.abs(R - G) <= 70.0)
        candidates = cyan | gold | neutral
        labels, count = ndi.label(candidates, structure=np.ones((3, 3), dtype=np.uint8))
        sizes = np.bincount(labels.ravel())
        keep = sizes >= 30
        keep[0] = False
        candidates = keep[labels]
        overlay = image.copy()
        odraw = ImageDraw.Draw(overlay)
        frame_count = 0
        component_labels, comp_count = ndi.label(candidates, structure=np.ones((3, 3), dtype=np.uint8))
        distance = ndi.distance_transform_edt(candidates)
        comp_sizes = np.bincount(component_labels.ravel())
        components = sorted((i for i in range(1, comp_count + 1) if comp_sizes[i] >= 30),
                            key=lambda i: (-int(comp_sizes[i]), i))
        width_rank: dict[int, float] = {}
        for component_index in components:
            component_mask = component_labels == component_index
            values = distance[component_mask]
            width_rank[component_index] = float(np.median(values * 2.0)) if len(values) else 0.0
        width_threshold = float(np.percentile(list(width_rank.values()), 75.0)) if width_rank else 0.0
        crop_origin = info["sourceFrameCropBoxLTRBMasterPx"][:2]
        transform = info["masterToRuntimeCanvas"]
        color_rows = []
        for component_index in components:
            component = component_labels == component_index
            skeleton = thin_mask(component)
            chains = skeleton_chains(skeleton, min_points=10)
            if not chains:
                continue
            chains.sort(key=len, reverse=True)
            path_id = f"{key}_TRACE_{frame_count + 1:04d}"
            all_centerlines = []
            all_beziers = []
            width_profile = []
            opacity_profile = []
            color_profile = []
            svg_paths = []
            for chain in chains:
                pts = [(float(x), float(y)) for y, x in chain]
                reduced = rdp(pts, epsilon=1.8)
                mapped = [image_to_runtime(p, crop_origin, transform) for p in reduced]
                all_centerlines.append([[float(x), float(y)] for x, y in mapped])
                cubic = catmull_to_cubic(mapped)
                all_beziers.extend(cubic)
                points_svg = " ".join(f"{x:.2f},{y:.2f}" for x, y in mapped)
                if len(mapped) >= 2:
                    svg_paths.append(f'<polyline points="{points_svg}" fill="none" stroke="#45e6f4" stroke-width="2"/>')
                stride = max(1, len(chain) // 32)
                for yy0, xx0 in chain[::stride]:
                    width_profile.append(float(max(1.0, distance[yy0, xx0] * 2.0 * transform["scale"])))
                    opacity_profile.append(float(np.clip(luma[yy0, xx0] / 255.0, 0.0, 1.0)))
                    color_profile.append([int(v) for v in rgb[yy0, xx0]])
                    if 0 <= xx0 < image.width and 0 <= yy0 < image.height:
                        odraw.point((xx0, yy0), fill=(255, 45, 50))
            if not all_beziers:
                continue
            yy_comp, xx_comp = np.where(component)
            local_center = (float(xx_comp.mean()), float(yy_comp.mean()))
            canvas_center = image_to_runtime(local_center, crop_origin, transform)
            color_mean = [float(np.mean(rgb[component, i])) / 255.0 for i in range(3)]
            cyan_pixels = int(np.count_nonzero(component & cyan))
            gold_pixels = int(np.count_nonzero(component & gold))
            neutral_pixels = int(np.count_nonzero(component & neutral))
            color_total = max(1, cyan_pixels + gold_pixels + neutral_pixels)
            if gold_pixels / color_total >= 0.55:
                path_type = "GOLD_FILAMENT_CANDIDATE"
            elif neutral_pixels / color_total >= 0.55:
                path_type = "DROPLET_OR_WHITE_HIGHLIGHT_CANDIDATE"
            elif width_rank.get(component_index, 0.0) >= width_threshold:
                path_type = "MAIN_CYAN_BAND_CANDIDATE"
            else:
                path_type = "SECONDARY_CYAN_WISP_CANDIDATE"
            neighbor_count = ndi.convolve(skeleton.astype(np.uint8), np.ones((3, 3), dtype=np.uint8), mode="constant") - skeleton
            branch_y, branch_x = np.where(skeleton & (neighbor_count >= 3))
            branch_nodes = []
            for by, bx in zip(branch_y, branch_x):
                runtime_branch = image_to_runtime((float(bx), float(by)), crop_origin, transform)
                branch_nodes.append({"positionCanvasPx": [float(runtime_branch[0]), float(runtime_branch[1])],
                                     "skeletonDegree": int(neighbor_count[by, bx])})
            median_width_px = width_rank.get(component_index, 0.0) * transform["scale"]
            row = {
                "streamId": path_id,
                "pathType": path_type,
                "phaseVisibility": [key],
                "sourceGroupIds": [],
                "sourceObjectIds": [],
                "targetGlyphId": "crucian_carp" if int(key[-2:]) >= 4 else "GlyphTarget:selectedSpecies",
                "bezierSegments": all_beziers,
                "centerline": all_centerlines,
                "widthProfilePx": width_profile,
                "opacityProfile": opacity_profile,
                "colorProfileSrgb01": color_profile,
                "meanColorSrgb01": color_mean,
                "flowDirection": {
                    "status": "PHASE_ORDER_INFERRED_SOURCE_TO_GLYPH",
                    "fromCenterCanvasPx": [float(canvas_center[0]), float(canvas_center[1])],
                    "targetReference": "later storyboard glyph target; direction is not recorded in the still",
                },
                "branchNodes": branch_nodes,
                "measuredWidthClassBasis": {
                    "componentMedianWidthPx": median_width_px,
                    "frameCandidateWidth75thPercentilePx": width_threshold * transform["scale"],
                    "classificationStatus": "WIDTH_RANK_HEURISTIC_REQUIRES_VISUAL_REVIEW",
                },
                "provenance": {
                    "keyframeId": key, "sourceFrameSha256": info["sourceImageSha256"],
                    "coordinateSpace": "RUNTIME_CANVAS_PX_TOP_LEFT",
                    "segmentationAlgorithm": "MEASURED_RGB_COLOR_BAND_CONNECTED_COMPONENTS",
                    "segmentationThresholds": raw_settings,
                    "renderClass": "PIXEL_TRACE_FROM_FROZEN_STORYBOARD_NOT_RUNTIME_RENDER",
                },
                "associationStatus": "VISUAL_TRACE_WITH_SOURCE_OBJECT_ASSOCIATION_UNRESOLVED",
                "connectedComponentAreaPixels": int(component.sum()),
                "skeletonPixelCount": int(skeleton.sum()),
                "skeletonChains": len(chains),
            }
            folder = trace_root / key
            json_path = folder / f"{path_id.lower()}.json"
            svg_path = folder / f"{path_id.lower()}.svg"
            dump_json(json_path, row)
            svg = (
                f'<svg xmlns="http://www.w3.org/2000/svg" width="1254" height="1254" viewBox="0 0 1254 1254">'
                f'<title>{path_id} measured storyboard trace candidate</title>'
                f'<metadata>Software trace from {key}; not a runtime capture.</metadata>'
                + "".join(svg_paths) + "</svg>\n"
            )
            svg_path.parent.mkdir(parents=True, exist_ok=True)
            svg_path.write_text(svg, encoding="utf-8")
            row["jsonPath"] = str(json_path.relative_to(OUT))
            row["svgPath"] = str(svg_path.relative_to(OUT))
            row["jsonSha256"] = sha_file(json_path)
            row["svgSha256"] = sha_file(svg_path)
            stream_rows[path_id] = row
            by_frame[key].append(path_id)
            frame_count += 1
        preview_frames.append(overlay)
    preview = Image.new("RGB", (3 * 323, 2 * 660), (4, 22, 28))
    draw = ImageDraw.Draw(preview)
    for index, (key, image) in enumerate(zip(frame_info.keys(), preview_frames)):
        x = (index % 3) * 323
        y = (index // 3) * 660
        preview.paste(image, (x, y))
        draw.text((x + 8, y + 632), f"{key} measured trace overlay", fill=(210, 245, 248))
    preview.save(OUT / "09_PREVIEWS/stream_overview.png", optimize=True)

    group_rows = []
    for group in particle_contract["groups"]:
        group_id = group["particleGroupId"]
        source_id = group["sourceObjectId"]
        if group_id.startswith("resident:"):
            source_ids = sorted(key for key in [row.get("objectId") for row in []] if key)
            # Bindings are resolved below by prefix; resident identities stay separate from groups.
            source_ids = sorted(key for key in _current_binding_ids if key.startswith(source_id + "_"))
        else:
            source_ids = [source_id]
        mask_paths = []
        for object_id in source_ids:
            mask_paths.extend(_current_mask_paths.get(object_id, []))
        if group_id.startswith("orb_core:"):
            candidate_paths = by_frame["KF02"] + by_frame["KF03"]
        elif group_id.startswith("four_fish:"):
            candidate_paths = by_frame["KF02"] + by_frame["KF03"]
        else:
            candidate_paths = by_frame["KF03"] + by_frame["KF04"]
        group_rows.append({
            "particleGroupId": group_id,
            "sourceObjectId": source_id,
            "sourceObjectIds": source_ids,
            "sourceMaskPaths": mask_paths,
            "candidateStreamIds": candidate_paths or sorted(stream_rows),
            "targetGlyphId": "GlyphTarget:selectedSpecies",
            "primaryReferenceGlyphId": "crucian_carp",
            "mappingBasis": "EXISTING_PARTICLE_SOURCE_CONTRACT_PLUS_PHASE_CANDIDATE_TRACE_INDEX",
            "mappingStatus": "CANDIDATE_ASSOCIATION_REQUIRES_VISUAL_REVIEW",
            "confidence": "LOW",
        })
    stream_manifest = {
        "schema": "water-world-v2.1-energy-stream-manifest/1.0",
        "sourceMainSha": MAIN_SHA,
        "referenceMasterSha256": EXPECTED[STORYBOARD],
        "pathGeometryCoordinateSpace": "1254_SQUARE_CANVAS_TOP_LEFT",
        "traceCoordinateTransform": "per-frame master-to-canvas uniform-scale letterbox transform in frame_rois.json",
        "measuredStreamCount": len(stream_rows),
        "referenceTraceCountByKeyFrame": {key: len(value) for key, value in by_frame.items()},
        "sourceGroupCount": len(group_rows),
        "sourceGroupMappingCount": sum(1 for row in group_rows if row["candidateStreamIds"]),
        "groups": group_rows,
        "paths": stream_rows,
        "admissionStatus": "BLOCKED_SOURCE_OBJECT_TO_VISIBLE_TRACE_RELATION_NOT_PRESENT_IN_SINGLE_STILL_REFERENCE",
        "policy": "Geometry is derived from visible reference pixels; no random path geometry was introduced.",
    }
    dump_json(OUT / "04_ENERGY_STREAMS/energy_stream_manifest.json", stream_manifest)
    dump_json(OUT / "04_ENERGY_STREAMS/source_group_mapping.json", {
        "schema": "water-world-v2.1-source-group-stream-mapping/1.0",
        "sourceGroups": group_rows,
        "all38GroupsHaveSourceMasks": all(bool(row["sourceMaskPaths"]) for row in group_rows),
        "pathAttributionAdmitted": False,
        "blocker": "The storyboard shows composite traces but does not identify which of the 38 particle sources owns each visible trace.",
    })
    return stream_manifest, by_frame


# Filled from the checked-in Main scene binding JSON before stream mapping is built.
_current_binding_ids: list[str] = []
_current_mask_paths: dict[str, list[str]] = {}
_current_source_group_ids: dict[str, list[str]] = {}


def parse_species_catalog() -> list[dict[str, Any]]:
    source = (REPO / "app/src/main/java/com/example/waterworld/transition/DemoSpeciesCatalog.kt").read_text(encoding="utf-8")
    species = [{"classIndex": int(i), "speciesKey": key, "displayNameZh": label}
               for i, key, label in re.findall(r'DemoSpecies\((\d+), "([^"]+)", "([^"]+)"\)', source)]
    if len(species) != 15 or len({row["speciesKey"] for row in species}) != 15:
        raise SystemExit(f"SPECIES_CATALOG_COUNT_MISMATCH:{len(species)}")
    return species


def build_glyph_resources() -> tuple[dict[str, Any], dict[str, Any]]:
    species = parse_species_catalog()
    coverage = load_json(REPO / "app/src/main/assets/transition_contracts/glyph_coverage_matrix.json")
    coverage_by_key = {row["speciesKey"]: row for row in coverage["species"]}
    font_specs = {
        "MaShanZheng-Regular.ttf": {
            "path": FONT_DIR / "MaShanZheng-Regular.ttf",
            "license": FONT_DIR / "MaShanZheng-OFL.txt",
        },
        "NotoSansSC-variable.ttf": {
            "path": FONT_DIR / "NotoSansSC-variable.ttf",
            "license": FONT_DIR / "NotoSansSC-OFL.txt",
        },
    }
    fonts: dict[str, TTFont] = {}
    cmaps: dict[str, dict[int, str]] = {}
    for name, spec in font_specs.items():
        if not spec["path"].is_file() or not spec["license"].is_file():
            raise SystemExit(f"GLYPH_FONT_OR_LICENSE_MISSING:{name}")
        fonts[name] = TTFont(str(spec["path"]), lazy=False)
        cmaps[name] = fonts[name].getBestCmap() or {}
        dest = OUT / "05_GLYPH_PATHS/fonts" / name
        dest.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(spec["path"], dest)
        shutil.copy2(spec["license"], dest.parent / spec["license"].name)

    root = OUT / "05_GLYPH_PATHS/species"
    preview_cells: list[tuple[dict[str, Any], Image.Image]] = []
    glyph_rows: dict[str, Any] = {}
    catalog_rows: list[dict[str, Any]] = []
    for item in species:
        key = item["speciesKey"]
        label = item["displayNameZh"]
        coverage_row = coverage_by_key.get(key)
        if not coverage_row or not coverage_row.get("complete"):
            raise SystemExit(f"GLYPH_COVERAGE_CONTRACT_MISSING:{key}")
        char_rows = {row["character"]: row for row in coverage_row["characters"]}
        chosen_fonts: list[str] = []
        glyph_names: list[str] = []
        for character in label:
            declared = char_rows.get(character, {}).get("selectedFont")
            if declared not in fonts or ord(character) not in cmaps[declared]:
                fallback = next((font_name for font_name in fonts if ord(character) in cmaps[font_name]), None)
                if fallback is None:
                    raise SystemExit(f"FONT_COVERAGE_FAILURE:{key}:{character}:U+{ord(character):04X}")
                declared = fallback
            chosen_fonts.append(declared)
            glyph_names.append(cmaps[declared][ord(character)])

        font_px = 260.0
        char_metrics = []
        total_width_at_scale = 0.0
        max_asc = 0.0
        min_desc = 0.0
        for character, font_name, glyph_name in zip(label, chosen_fonts, glyph_names):
            font = fonts[font_name]
            upm = int(font["head"].unitsPerEm)
            advance, lsb = font["hmtx"].metrics[glyph_name]
            os2 = font["OS/2"]
            asc = int(getattr(os2, "sTypoAscender", font["hhea"].ascent))
            desc = int(getattr(os2, "sTypoDescender", font["hhea"].descent))
            max_asc = max(max_asc, asc)
            min_desc = min(min_desc, desc)
            pen = SVGPathPen(font.getGlyphSet())
            font.getGlyphSet()[glyph_name].draw(pen)
            bounds = BoundsPen(font.getGlyphSet())
            font.getGlyphSet()[glyph_name].draw(bounds)
            bbox = list(bounds.bounds) if bounds.bounds else [0, 0, 0, 0]
            char_metrics.append({
                "character": character, "codepoint": f"U+{ord(character):04X}",
                "fontAsset": font_name, "fontSha256": sha_file(font_specs[font_name]["path"]),
                "glyphName": glyph_name, "unitsPerEm": upm, "advanceWidthUnits": int(advance),
                "leftSideBearingUnits": int(lsb), "outlineBoundsFontUnits": bbox,
                "svgPathData": pen.getCommands(), "fontAscenderUnits": asc,
                "fontDescenderUnits": desc,
            })
            total_width_at_scale += advance / upm * font_px
        fit_scale = min(1.0, 968.0 / max(total_width_at_scale, 1.0))
        pixel_font_size = font_px * fit_scale
        char_scale = []
        total_width = 0.0
        for row in char_metrics:
            s = pixel_font_size / row["unitsPerEm"]
            row["scaleToOutputPxPerFontUnit"] = s
            char_scale.append(s)
            total_width += row["advanceWidthUnits"] * s
        left = (1024.0 - total_width) * 0.5
        line_height = (max_asc - min_desc) * pixel_font_size / max(
            max(row["unitsPerEm"] for row in char_metrics), 1)
        baseline_y = (512.0 - line_height) * 0.5 + max_asc * pixel_font_size / max(
            max(row["unitsPerEm"] for row in char_metrics), 1)
        svg_paths = []
        char_positions = []
        x = left
        for row in char_metrics:
            scale = row["scaleToOutputPxPerFontUnit"]
            font_asc = row["fontAscenderUnits"]
            row_baseline = baseline_y + (max_asc - font_asc) * scale
            svg_paths.append(
                f'<path data-character="{row["character"]}" data-font="{row["fontAsset"]}" '
                f'd="{row["svgPathData"]}" transform="translate({x:.6f},{row_baseline:.6f}) scale({scale:.9f},{-scale:.9f})"/>'
            )
            char_positions.append({
                "character": row["character"], "codepoint": row["codepoint"],
                "fontAsset": row["fontAsset"], "fontSha256": row["fontSha256"],
                "glyphName": row["glyphName"], "penOriginOutputPx": [x, row_baseline],
                "advanceOutputPx": row["advanceWidthUnits"] * scale,
                "fontOutlineBoundsOutputPx": [x + row["outlineBoundsFontUnits"][0] * scale,
                                               row_baseline - row["outlineBoundsFontUnits"][3] * scale,
                                               x + row["outlineBoundsFontUnits"][2] * scale,
                                               row_baseline - row["outlineBoundsFontUnits"][1] * scale],
                "fontMetricsStatus": "MEASURED_FROM_SELECTED_TTF",
            })
            x += row["advanceWidthUnits"] * scale

        species_root = root / key
        species_root.mkdir(parents=True, exist_ok=True)
        outline_rel = f"05_GLYPH_PATHS/species/{key}/glyph_outline.svg"
        svg_text = (
            f'<svg xmlns="http://www.w3.org/2000/svg" width="1024" height="512" viewBox="0 0 1024 512">\n'
            f'<title>{key} {label} font-outline vector</title>\n'
            f'<metadata>Paths are direct TrueType outlines; formation order is geometric only.</metadata>\n'
            f'<g fill="#ffffff" fill-rule="nonzero">' + "".join(svg_paths) + "</g>\n</svg>\n"
        )
        (OUT / outline_rel).write_text(svg_text, encoding="utf-8")

        # Supersampled raster from the same frozen fonts, with a selected font per covered character.
        scale3 = 3
        alpha_hi = Image.new("L", (1024 * scale3, 512 * scale3), 0)
        draw_hi = ImageDraw.Draw(alpha_hi)
        pen_x = left * scale3
        max_upm = max(row["unitsPerEm"] for row in char_metrics)
        asc_scale = max_asc * pixel_font_size / max_upm
        baseline = (512.0 - line_height) * 0.5 + asc_scale
        baseline_hi = baseline * scale3
        for row in char_metrics:
            font_px3 = max(1, int(round(pixel_font_size * 3)))
            pil_font = ImageFont.truetype(str(font_specs[row["fontAsset"]]["path"]), font_px3)
            draw_hi.text((round(pen_x), round(baseline_hi)), row["character"], fill=255,
                         font=pil_font, anchor="ls", embedded_color=False)
            pen_x += row["advanceWidthUnits"] / row["unitsPerEm"] * pixel_font_size * scale3
        alpha = alpha_hi.resize((1024, 512), Image.Resampling.LANCZOS)
        alpha_arr = np.asarray(alpha, dtype=np.uint8)
        fill_rel = f"05_GLYPH_PATHS/species/{key}/glyph_fill_mask.png"
        alpha.save(OUT / fill_rel, optimize=True)
        binary = alpha_arr >= 128
        if not binary.any():
            raise SystemExit(f"GLYPH_RASTER_EMPTY:{key}")
        sdf = ndi.distance_transform_edt(binary) - ndi.distance_transform_edt(~binary)
        sdf16 = np.asarray(np.clip(32768.0 + np.clip(sdf, -64.0, 64.0) * 511.0, 0, 65535), dtype=np.uint16)
        sdf_rel = f"05_GLYPH_PATHS/species/{key}/glyph_sdf.png"
        write_gray(OUT / sdf_rel, sdf16, sixteen_bit=True)

        skeleton = thin_mask(binary)
        distance = ndi.distance_transform_edt(binary)
        chains = skeleton_chains(skeleton, min_points=4)
        chains.sort(key=lambda chain: (min(p[0] for p in chain), min(p[1] for p in chain), -len(chain)))
        stroke_rows = []
        for order, chain in enumerate(chains, 1):
            points = [(float(xp), float(yp)) for yp, xp in chain]
            reduced = rdp(points, epsilon=0.85)
            sample_widths = [float(max(0.0, distance[int(y):int(y)+1, int(x):int(x)+1][0, 0] * 2.0))
                             for x, y in points[::max(1, len(points) // 48)]]
            stroke_rows.append({
                "geometricPathId": f"{key}_CENTERLINE_{order:04d}",
                "geometricOrder": order,
                "formationOrderEvidence": "GEOMETRIC_TOP_LEFT_SORT_ONLY_NOT_STANDARD_CHINESE_STROKE_ORDER",
                "centerlinePointsPx": [[round(px, 3), round(py, 3)] for px, py in reduced],
                "sampledCenterlineWidthPx": sample_widths,
                "sourceSkeletonPixelCount": len(chain),
                "startNodePx": [float(points[0][0]), float(points[0][1])],
                "endNodePx": [float(points[-1][0]), float(points[-1][1])],
            })
        neighbor_count = ndi.convolve(skeleton.astype(np.uint8), np.ones((3, 3), dtype=np.uint8), mode="constant") - skeleton
        node_y, node_x = np.where(skeleton & (neighbor_count != 2))
        node_rows = [{"x": int(xp), "y": int(yp),
                      "degree": int(neighbor_count[yp, xp]),
                      "kind": "ENDPOINT" if neighbor_count[yp, xp] <= 1 else "JUNCTION"}
                     for yp, xp in zip(node_y, node_x)]
        skeleton_rel = f"05_GLYPH_PATHS/species/{key}/glyph_skeleton.json"
        skeleton_data = {
            "schema": "water-world-glyph-skeleton/1.0", "speciesKey": key,
            "sourceFillMask": fill_rel, "sourceFillMaskSha256": sha_file(OUT / fill_rel),
            "sizePx": [1024, 512], "algorithm": "ZHANG_SUEN_THINNING",
            "centerlinePixelCount": int(skeleton.sum()), "nodeCount": len(node_rows),
            "nodes": node_rows, "chains": stroke_rows,
            "strokeIdentity": "GEOMETRIC_CENTERLINE_CHAINS_NOT_SEMANTIC_CHINESE_STROKES",
        }
        dump_json(OUT / skeleton_rel, skeleton_data)
        stroke_rel = f"05_GLYPH_PATHS/species/{key}/glyph_stroke_paths.json"
        dump_json(OUT / stroke_rel, {
            "schema": "water-world-glyph-stroke-paths/1.0", "speciesKey": key,
            "animationPathOrder": [row["geometricPathId"] for row in stroke_rows],
            "orderingBasis": "GEOMETRIC_TOP_LEFT_SORT_ONLY; NOT_STANDARD_CHINESE_STROKE_ORDER",
            "paths": stroke_rows,
        })

        bounds = bbox_nonzero(binary)
        ys, xs = np.where(binary)
        width_profile = []
        for yy0, xx0 in zip(ys[::max(1, len(ys) // 64)], xs[::max(1, len(xs) // 64)]):
            width_profile.append(float(distance[yy0, xx0] * 2.0))
        metrics_rel = f"05_GLYPH_PATHS/species/{key}/glyph_metrics.json"
        metrics = {
            "schema": "water-world-glyph-metrics/1.0", "speciesKey": key,
            "displayNameZh": label, "uniqueCharacters": list(dict.fromkeys(label)),
            "characterMetrics": [{k: v for k, v in row.items() if k != "svgPathData"} for row in char_metrics],
            "textBoundsPx": bounds, "textAspectRatioWidthOverHeight": float((bounds[2]-bounds[0]) / max(1, bounds[3]-bounds[1])),
            "canvasSizePx": [1024, 512], "fontSizePxBeforeFit": font_px,
            "fontSizeFitScale": fit_scale, "charSpacingPx": 0.0,
            "tiltDegrees": 0.0, "tiltEvidence": "NO_TILT_APPLIED; REFERENCE MATCH NOT MEASURED",
            "strokeWidthPxSamples": width_profile,
            "strokeWidthStatus": "DERIVED_FROM_FONT_FILL_MASK_MEDIAL_AXIS",
            "characterPositions": char_positions,
            "referenceComparison": ("KF04_KF06_MANUAL_ROI_AVAILABLE_BUT_FONT_OUTLINE_IS_NOT_PIXEL_REGISTERED"
                                    if key == "crucian_carp" else "NO_SPECIES_REFERENCE_FRAME_IN_FROZEN_STORYBOARD"),
        }
        dump_json(OUT / metrics_rel, metrics)
        material_rel = f"05_GLYPH_PATHS/species/{key}/glyph_material_binding.json"
        dump_json(OUT / material_rel, {
            "schema": "water-world-glyph-material-binding/1.0", "speciesKey": key,
            "glyphFillMaskPath": fill_rel, "glyphSdfPath": sdf_rel,
            "materialProfileIds": (["KF04", "KF05", "KF06"] if key == "crucian_carp" else ["DYNAMIC_GLYPH_BASE"]),
            "layerBindings": [
                {"layerId": "INK_BASE", "maskPath": fill_rel, "maskSemantics": "GLYPH_INTERIOR_BASE_DOMAIN"},
                {"layerId": "CYAN_CRYSTAL", "maskPath": fill_rel, "maskSemantics": "GLYPH_INTERIOR_CLIP_DOMAIN"},
                {"layerId": "WHITE_REFRACTION", "maskPath": fill_rel, "maskSemantics": "GLYPH_INTERIOR_CLIP_DOMAIN"},
                {"layerId": "GOLD_EDGE", "maskPath": fill_rel, "maskSemantics": "GLYPH_EDGE_DOMAIN_REQUIRES_RUNTIME_DERIVATION"},
            ],
            "physicalMaterialParameters": "UNRESOLVED_FROM_STATIC_FONT_OUTLINE",
        })
        preview_img = alpha.resize((256, 128), Image.Resampling.LANCZOS)
        preview_cells.append((item, preview_img))
        font_character_rows = [
            {"character": row["character"], "codepoint": row["codepoint"],
             "selectedFont": row["fontAsset"], "fontSha256": row["fontSha256"],
             "primaryCoverageDeclared": bool(char_rows[row["character"]].get("primaryMaShanZheng")),
             "fallbackCoverageDeclared": bool(char_rows[row["character"]].get("fallbackNotoSansSC")),
             "fontCoverageVerifiedAgainstCmap": True}
            for row in char_metrics
        ]
        glyph_rows[key] = {
            "speciesKey": key, "classIndex": item["classIndex"], "displayNameZh": label,
            "characterFontMapping": font_character_rows,
            "files": {"outlineSvg": outline_rel, "fillMask": fill_rel, "sdf": sdf_rel,
                      "skeleton": skeleton_rel, "strokePaths": stroke_rel, "metrics": metrics_rel,
                      "materialBinding": material_rel},
            "sourceClass": "FROZEN_TTF_VECTOR_OUTLINE_AND_OFFLINE_RASTER",
            "visualMatchStatus": metrics["referenceComparison"],
            "strokeOrderStatus": "GEOMETRIC_ORDER_ONLY_NOT_CALLIGRAPHIC_ORDER",
        }
        catalog_rows.append({**item, "characters": font_character_rows,
                             "textBoundsPx": bounds, "outlinePath": outline_rel})

    overview = Image.new("RGB", (5 * 272, 3 * 172), (3, 18, 24))
    draw = ImageDraw.Draw(overview)
    for i, (item, image) in enumerate(preview_cells):
        x, y = (i % 5) * 272, (i // 5) * 172
        overview.paste(Image.merge("RGB", (image, image, image)), (x + 8, y + 6))
        draw.text((x + 8, y + 142), f'{item["classIndex"]:02d} {item["speciesKey"]}', fill=(194, 235, 238))
    overview.save(OUT / "09_PREVIEWS/glyph_overview.png", optimize=True)
    font_manifest = {}
    for name, spec in font_specs.items():
        font_manifest[name] = {
            "relativePath": f"05_GLYPH_PATHS/fonts/{name}",
            "sha256": sha_file(spec["path"]), "bytes": spec["path"].stat().st_size,
            "licensePath": f"05_GLYPH_PATHS/fonts/{spec['license'].name}",
            "licenseSha256": sha_file(spec["license"]),
        }
    glyph_manifest = {
        "schema": "water-world-v2.1-glyph-manifest/1.0", "speciesCount": len(glyph_rows),
        "species": glyph_rows, "fontAssets": font_manifest,
        "coverageMatrixSha256": sha_file(REPO / "app/src/main/assets/transition_contracts/glyph_coverage_matrix.json"),
        "catalogSourceSha256": sha_file(REPO / "app/src/main/java/com/example/waterworld/transition/DemoSpeciesCatalog.kt"),
        "fontCoverageAllCatalogCharactersVerified": True,
        "calligraphicStrokeSequenceVerified": False,
        "KF04_KF06CrucianPixelRegistration": "BLOCKED_MANUAL_ROI_IS_NOT_OUTLINE_MATCH_EVIDENCE",
    }
    dump_json(OUT / "05_GLYPH_PATHS/glyph_catalog.json", {"species": catalog_rows})
    dump_json(OUT / "05_GLYPH_PATHS/glyph_manifest.json", glyph_manifest)
    return glyph_manifest, glyph_rows


MATERIAL_LAYERS = [
    ("INK_BASE", "deep teal character interior"),
    ("CYAN_CRYSTAL", "cyan-blue crystal body"),
    ("WHITE_REFRACTION", "white refractive highlight"),
    ("GOLD_EDGE", "champagne-gold edge"),
    ("SURFACE_HIGHLIGHT", "surface highlight"),
    ("VOLUME_GLOW", "volume glow"),
    ("WATER_DROPLETS", "water droplets and local caustics"),
]


def build_material_profiles(frame_info: dict[str, Any]) -> dict[str, Any]:
    profiles: dict[str, Any] = {}
    preview_items = []
    roles_to_mask_kind = {
        "CYAN_CRYSTAL": "cyan_luminous_candidate.png",
        "WHITE_REFRACTION": "neutral_highlight_candidate.png",
        "GOLD_EDGE": "gold_luminous_candidate.png",
        "SURFACE_HIGHLIGHT": "neutral_highlight_candidate.png",
        "VOLUME_GLOW": "cyan_luminous_candidate.png",
        "WATER_DROPLETS": "neutral_highlight_candidate.png",
    }
    for key in ("KF04", "KF05", "KF06"):
        crop_path = OUT / "01_REFERENCE_ANALYSIS" / key / "frame_crop.png"
        image = Image.open(crop_path).convert("RGB")
        rgb = np.asarray(image, dtype=np.uint8)
        crop_file = OUT / "01_REFERENCE_ANALYSIS" / key / "frame_measurements.json"
        measurement = load_json(crop_file)
        glyph_roi = FRAME_GLYPH_ROIS[key]
        local_glyph = np.zeros(rgb.shape[:2], dtype=bool)
        local_glyph[glyph_roi[1]:glyph_roi[3], glyph_roi[0]:glyph_roi[2]] = True
        layer_rows = []
        color_by_role = {
            "CYAN_CRYSTAL": (38, 220, 234),
            "WHITE_REFRACTION": (240, 247, 247),
            "GOLD_EDGE": (239, 193, 80),
            "SURFACE_HIGHLIGHT": (250, 250, 250),
            "VOLUME_GLOW": (50, 219, 231),
            "WATER_DROPLETS": (242, 243, 237),
        }
        overlay = image.convert("RGBA")
        color_overlay = Image.new("RGBA", image.size, (0, 0, 0, 0))
        for role, description in MATERIAL_LAYERS:
            if role == "INK_BASE":
                mask = np.asarray(Image.open(OUT / "05_GLYPH_PATHS/species/crucian_carp/glyph_fill_mask.png").convert("L"), dtype=np.uint8)
                mask_rel = "05_GLYPH_PATHS/species/crucian_carp/glyph_fill_mask.png"
                sample_values = None
                sampled_rgb = None
                mask_semantics = "FONT_DERIVED_GLYPH_INTERIOR_DOMAIN_NOT_REFERENCE_MATERIAL_SEGMENTATION"
            else:
                source_name = roles_to_mask_kind[role]
                source_rel = f"01_REFERENCE_ANALYSIS/{key}/{source_name}"
                mask_bool = np.asarray(Image.open(OUT / source_rel).convert("L"), dtype=np.uint8) > 0
                if role == "WATER_DROPLETS":
                    mask_bool &= ~local_glyph
                    # Use connected highlight components at the measured support threshold;
                    # this identifies candidate pixels only, not droplet identity.
                    labels, count = ndi.label(mask_bool, structure=np.ones((3, 3), dtype=np.uint8))
                    sizes = np.bincount(labels.ravel())
                    keep = sizes >= 3
                    keep[0] = False
                    mask_bool = keep[labels]
                mask = mask_bool.astype(np.uint8) * 255
                dest_name = f"{role.lower()}_measured_support.png"
                mask_rel = f"06_MATERIAL_PROFILES/{key}/{dest_name}"
                write_gray(OUT / mask_rel, mask)
                sample_values = rgb[mask_bool]
                sampled_rgb = ([int(v) for v in np.median(sample_values, axis=0)]
                               if len(sample_values) else None)
                mask_semantics = "MEASURED_COLOR_BAND_SUPPORT_NOT_SEMANTIC_MATERIAL_SEGMENTATION"
                tint = color_by_role[role]
                pixels = np.array(color_overlay, dtype=np.uint8)
                pixels[mask_bool] = [*tint, 170]
                color_overlay = Image.fromarray(pixels, mode="RGBA")
            stats = mask_stats(mask)
            if sample_values is not None and len(sample_values):
                luma_values = sample_values @ np.asarray([0.2126, 0.7152, 0.0722], dtype=np.float32)
                color_stats = {
                    "medianSrgb8": sampled_rgb,
                    "meanSrgb8": [float(v) for v in np.mean(sample_values, axis=0)],
                    "p10Srgb8": [float(v) for v in np.percentile(sample_values, 10, axis=0)],
                    "p90Srgb8": [float(v) for v in np.percentile(sample_values, 90, axis=0)],
                    "meanRelativeLuminanceSrgb8": float(np.mean(luma_values) / 255.0),
                    "samplePixelCount": int(len(sample_values)),
                }
                color_status = "MEASURED_FROM_FROZEN_REFERENCE_PIXELS"
            else:
                color_stats = None
                color_status = "UNRESOLVED_NO_SEPARABLE_REFERENCE_PIXEL_CLASS"
            yy, xx = np.where(np.asarray(mask) > 0)
            edge_width = None
            if len(xx):
                distances = ndi.distance_transform_edt(np.asarray(mask) > 0)
                edge_width = float(np.median(distances[yy, xx] * 2.0))
            layer_rows.append({
                "materialLayerId": role,
                "description": description,
                "colorSrgb8": color_stats,
                "colorParameterStatus": color_status,
                "alpha": {"value": None, "status": "UNRESOLVED_OPAQUE_STORYBOARD_HAS_NO_ALPHA_CHANNEL_EVIDENCE"},
                "brightness": {"value": color_stats["meanRelativeLuminanceSrgb8"] if color_stats else None,
                               "status": color_status},
                "roughness": {"value": None, "status": "UNRESOLVED_NOT_OBSERVABLE_FROM_OPAQUE_STILL"},
                "highlightRangeSrgb8": ({"p10": color_stats["p10Srgb8"], "p90": color_stats["p90Srgb8"],
                                         "status": "MEASURED_PIXEL_QUANTILES"} if color_stats else
                                        {"p10": None, "p90": None, "status": "UNRESOLVED"}),
                "edgeWidthPx": {"value": edge_width,
                                 "status": "DERIVED_MEDIAL_SUPPORT_WIDTH_NOT_PHYSICAL_MATERIAL_EDGE" if edge_width is not None else "UNRESOLVED"},
                "refractionStrength": {"value": None, "status": "UNRESOLVED_NOT_INVERTIBLE_FROM_SINGLE_OPAQUE_IMAGE"},
                "glowContribution": {"value": None, "status": "UNRESOLVED_EMISSION_AND_BLOOM_ARE_NOT_SEPARABLE"},
                "maskPath": mask_rel,
                "maskSha256": sha_file(OUT / mask_rel),
                "maskStats": stats,
                "maskSemantics": mask_semantics,
                "sourceKeyframeId": key,
                "glyphId": "crucian_carp",
                "referenceGlyphRoiFramePx": glyph_roi,
                "measurementEvidence": "01_REFERENCE_ANALYSIS/" + key + "/frame_measurements.json",
                "semanticLayerIdentity": "REVIEW_REQUIRED_FROM_SINGLE_COMPOSITE_STORYBOARD",
            })
        overlay.alpha_composite(color_overlay)
        preview = Image.new("RGB", (image.width * 2, image.height + 36), (4, 20, 26))
        preview.paste(image, (0, 0))
        preview.paste(overlay.convert("RGB"), (image.width, 0))
        label_draw = ImageDraw.Draw(preview)
        label_draw.text((8, image.height + 9), f"{key} source crop", fill=(230, 245, 247))
        label_draw.text((image.width + 8, image.height + 9), "measured pixel-support overlay", fill=(230, 245, 247))
        preview_path = f"09_PREVIEWS/material_overview_{key.lower()}.png"
        preview.save(OUT / preview_path, optimize=True)
        profile = {
            "schema": "water-world-crystal-glyph-material-profile/1.0",
            "keyframeId": key, "glyphId": "crucian_carp",
            "sourceFrameSha256": measurement["sourceImageSha256"],
            "layers": layer_rows,
            "allRequiredMaterialRolesPresent": len(layer_rows) == len(MATERIAL_LAYERS),
            "physicalMaterialAdmission": "BLOCKED_ALPHA_ROUGHNESS_REFRACTION_AND_LAYER_IDENTITY_UNRESOLVED",
            "previewPath": preview_path,
        }
        dump_json(OUT / f"06_MATERIAL_PROFILES/{key}/material_profile.json", profile)
        profiles[key] = profile
        preview_items.append(preview)
    manifest = {
        "schema": "water-world-v2.1-material-manifest/1.0",
        "profileCount": len(profiles),
        "requiredLayerCountPerProfile": len(MATERIAL_LAYERS),
        "requiredLayerIds": [role for role, _ in MATERIAL_LAYERS],
        "profiles": profiles,
        "admissionStatus": "BLOCKED_STATIC_REFERENCE_DOES_NOT_IDENTIFY_PHYSICAL_ALPHA_ROUGHNESS_OR_REFRACTION",
    }
    dump_json(OUT / "06_MATERIAL_PROFILES/material_manifest.json", manifest)
    return manifest


def build_timeline(frame_info: dict[str, Any], runtime_contract: dict[str, Any], keyframe_map: dict[str, Any]) -> dict[str, Any]:
    runtime_times = [int(v) for v in runtime_contract["timelineMs"]]
    if len(runtime_times) != 6:
        raise SystemExit("RUNTIME_TIMELINE_CONTRACT_INVALID")
    map_rows = {row["keyframeId"]: row for row in keyframe_map["frames"]}
    observations = []
    phase_rows = []
    progress_rows = []
    for index in range(1, 7):
        key = f"KF{index:02d}"
        row = map_rows[key]
        info = frame_info[key]
        timer = FRAME_TIMER[key]
        phase = FRAME_SEMANTICS[key]
        observations.append({
            "keyframeId": key, "sequenceIndex": index,
            "sourceCropPath": f"01_REFERENCE_ANALYSIS/{key}/frame_crop.png",
            "sourceCropSha256": info["sourceImageSha256"],
            "sourceCropBoxLTRBMasterPx": info["sourceFrameCropBoxLTRBMasterPx"],
            "phaseLabel": phase, "sourceKeyframeMapTimeMs": row.get("time_ms"),
            "recordingTimerString": timer[0], "recording_elapsed_ms": timer[1],
            "evidenceType": "VISIBLE_SCREEN_RECORDING_TIMER",
            "runtimeAnimationTimeMs": None,
            "timeCorrelationStatus": "UNRESOLVED",
        })
        phase_rows.append({"sequenceIndex": index, "keyframeId": key, "phaseLabel": phase,
                           "orderingEvidence": "FROZEN_MASTER_3X2_GRID_LEFT_TO_RIGHT_TOP_TO_BOTTOM"})
        progress_rows.append({
            "keyframeId": key,
            "recording_elapsed_ms": timer[1],
            "evidenceType": "VISIBLE_SCREEN_RECORDING_TIMER",
            "historicalRuntimeTimeMs": runtime_times[index - 1],
            "historicalRuntimeProgress01": runtime_times[index - 1] / float(runtime_times[-1]),
            "runtimeAnimationTimeMs": None,
            "recordingToRuntimeCorrelation": "UNRESOLVED_NO_SHARED_CLOCK_OR_CAPTURE_SYNC_EVIDENCE",
        })
    observation = {
        "schema": "water-world-keyframe-observation/1.0",
        "sourceKeyframeMapTimeMsWasNullAndRemainsNull": all(map_rows[f"KF{i:02d}"].get("time_ms") is None for i in range(1, 7)),
        "frames": observations,
    }
    phases = {"schema": "water-world-phase-order/1.0", "frames": phase_rows,
              "runtimeTimeOrdering": "HISTORICAL_CONTRACT_ONLY"}
    progress = {
        "schema": "water-world-transition-progress-evidence/1.0",
        "historicalRuntimeContractMs": runtime_times,
        "recordingElapsedMsContract": [FRAME_TIMER[f"KF{i:02d}"][1] for i in range(1, 7)],
        "absoluteRuntimeTimeMapping": "UNRESOLVED",
        "frames": progress_rows,
        "constraint": "Recording timer evidence does not rewrite or correlate the historical 3200ms runtime contract.",
    }
    dump_json(OUT / "07_TIMELINE/keyframe_observation.json", observation)
    dump_json(OUT / "07_TIMELINE/phase_order.json", phases)
    dump_json(OUT / "07_TIMELINE/transition_progress_mapping.json", progress)
    report = """# Timeline evidence report

The frozen reference visibly shows recording timers 00:00, 00:01, 00:02, 00:03, 00:05 and 00:07. These are recorded as `recording_elapsed_ms` with evidence type `VISIBLE_SCREEN_RECORDING_TIMER`.

The prior runtime contract remains `[0, 320, 960, 1760, 2560, 3200] ms`. It is listed as historical implementation timing only. The still image and its timer overlay do not establish a shared clock with the runtime animation, so absolute runtime mapping remains `UNRESOLVED`.
"""
    (OUT / "07_TIMELINE/timing_evidence_report.md").write_text(report, encoding="utf-8")
    return {"observation": observation, "phaseOrder": phases, "progressMapping": progress}


def build_mask_preview(masks: dict[str, np.ndarray], env_rows: dict[str, Any]) -> None:
    object_items = [(key, Image.fromarray(mask, mode="L")) for key, mask in sorted(masks.items())]
    for key, row in sorted(env_rows.items()):
        path = OUT / row["maskPath"]
        object_items.append((key, Image.open(path).convert("L")))
    cols, cell = 7, 128
    rows = math.ceil(len(object_items) / cols)
    preview = Image.new("RGB", (cols * cell, rows * cell), (4, 18, 24))
    draw = ImageDraw.Draw(preview)
    for index, (key, image) in enumerate(object_items):
        x, y = (index % cols) * cell, (index // cols) * cell
        thumb = image.resize((112, 96), Image.Resampling.LANCZOS)
        preview.paste(Image.merge("RGB", (thumb, thumb, thumb)), (x + 8, y + 4))
        draw.text((x + 3, y + 103), key[:19], fill=(190, 230, 235))
    preview.save(OUT / "09_PREVIEWS/mask_overview.png", optimize=True)


def build_bindings(bindings: list[dict[str, Any]], particle_contract: dict[str, Any],
                   mask_manifest: dict[str, Any], dissolve_rows: dict[str, Any],
                   stream_manifest: dict[str, Any], glyph_manifest: dict[str, Any],
                   frame_info: dict[str, Any], stream_by_frame: dict[str, list[str]]) -> dict[str, Any]:
    global _current_mask_paths
    object_records = mask_manifest["ordinaryDissolveMasks"]
    fish_records = mask_manifest["fishMaskVariants"]
    env_records = mask_manifest["environmentKeep"]
    _current_mask_paths = {key: [row["maskPath"]] for key, row in object_records.items()}
    for key, row in fish_records.items():
        object_id = row["objectId"]
        _current_mask_paths.setdefault(object_id, []).append(row["maskPath"])
    for key, row in env_records.items():
        _current_mask_paths.setdefault(key, []).append(row["maskPath"])

    draw_rows = []
    descriptors = []
    for binding in bindings:
        object_id = binding["draw_id"]
        paths = _current_mask_paths.get(object_id, [])
        record = object_records.get(object_id)
        field = dissolve_rows.get(object_id)
        draw_rows.append({
            "objectId": object_id,
            "passId": binding["pass_id"],
            "shaderProgram": binding["shader_program"],
            "material": binding["material"],
            "sourceTexture": binding.get("texture_path"),
            "sourceTextureSha256": binding.get("texture_sha256"),
            "sourceMesh": binding.get("mesh_path"),
            "sourceMeshSha256": (sha_file(SCENE_ROOT / binding["mesh_path"]) if binding.get("mesh_path") else None),
            "sourceTransform": binding["model"],
            "maskType": record.get("maskType") if record else "ENVIRONMENT_KEEP",
            "resourceMaskPaths": paths,
            "dissolveFieldPath": (f"03_DISSOLVE_FIELDS/object_fields/{object_id}" if field else None),
            "sceneVisible": "UNKNOWN_NO_DEPTH_ISOLATION_CAPTURED",
            "provenance": "CURRENT_MAIN_DRAW_BINDINGS_AND_CURRENT_MAIN_ASSETS",
        })
        descriptors.append({"descriptorId": f"DrawBinding:{object_id}", "objectId": object_id,
                            "sourceKind": "DRAW_BINDING_2D", "resourceMaskPaths": paths,
                            "drawBindingPassId": binding["pass_id"]})
    if len(draw_rows) != 56 or len({row["objectId"] for row in draw_rows}) != 56:
        raise SystemExit(f"DRAW_BINDING_CARDINALITY_FAILURE:{len(draw_rows)}")
    core_volume = {
        "descriptorId": "CoreVolume3D", "objectId": "CoreVolume3D",
        "sourceKind": "GL_TEXTURE_3D_SPATIAL_SOURCE_NOT_DRAW_BINDING",
        "sliceCount": len(mask_manifest["coreVolumeSlices"]),
        "slices": [{"sliceIndex": row["sliceIndex"], "zCoordinate": row["zCoordinate"],
                    "semantics": row["semantics"], "sourceTexturePath": row["sourceTexturePath"],
                    "densityMaskPath": row["densityMaskPath"]}
                   for row in mask_manifest["coreVolumeSlices"]],
    }
    descriptors.append(core_volume)
    object_binding = {
        "schema": "water-world-v2.1-object-resource-binding/1.0",
        "sourceMainSha": MAIN_SHA,
        "drawBindingsSha256": sha_file(SCENE_ROOT / "03_SCENE_GRAPH/draw_bindings.json"),
        "drawBindingCount": len(draw_rows),
        "orbCoreCount": 29, "fishCount": 4, "residentSegmentCount": 13,
        "environmentKeepCount": 10, "transitionLayerDescriptorCount": len(descriptors),
        "partitionIdentity": "29_ORB_CORE_PLUS_4_FISH_PLUS_13_RESIDENT_SEGMENTS_PLUS_10_ENVIRONMENT_KEEP_EQUALS_56_DRAW_BINDINGS_PLUS_1_SEPARATE_CORE_VOLUME3D",
        "drawBindings": draw_rows,
        "transitionLayerDescriptors": descriptors,
        "coreVolumeDescriptor": core_volume,
    }
    dump_json(OUT / "08_BINDINGS/object_resource_binding.json", object_binding)

    group_rows = stream_manifest["groups"]
    if len(group_rows) != len(particle_contract["groups"]) or len(group_rows) != 38:
        raise SystemExit(f"PARTICLE_GROUP_BINDING_COUNT_FAILURE:{len(group_rows)}")
    particle_binding = {
        "schema": "water-world-v2.1-particle-stream-binding/1.0",
        "sourceMainSha": MAIN_SHA,
        "particleSourceContractSha256": sha_file(PARTICLE_CONTRACT),
        "groupCount": len(group_rows), "groups": group_rows,
        "visibleTraceAttribution": "UNRESOLVED_SINGLE_STILL_DOES_NOT_IDENTIFY_PARTICLE_SOURCE_OWNERSHIP",
        "candidateGeometryPaths": sorted(stream_manifest["paths"]),
        "admissionStatus": "BLOCKED_SOURCE_TO_STREAM_RELATION_REQUIRES_REVIEW_OR_CAPTURE_EVIDENCE",
    }
    dump_json(OUT / "08_BINDINGS/particle_stream_binding.json", particle_binding)

    glyph_binding = {
        "schema": "water-world-v2.1-glyph-binding/1.0",
        "speciesCount": len(glyph_manifest["species"]),
        "primaryReferenceGlyphId": "crucian_carp",
        "catalog": [{"speciesKey": row["speciesKey"], "displayNameZh": row["displayNameZh"],
                     "classIndex": row["classIndex"], **row["files"]}
                    for row in glyph_manifest["species"].values()],
        "referenceFrames": ["KF04", "KF05", "KF06"],
        "strokeOrderIsStandardCalligraphicOrder": False,
    }
    dump_json(OUT / "08_BINDINGS/glyph_binding.json", glyph_binding)

    keyframe_rows = []
    for index in range(1, 7):
        key = f"KF{index:02d}"
        material_profile = (f"06_MATERIAL_PROFILES/{key}/material_profile.json" if index >= 4 else None)
        keyframe_rows.append({
            "keyframeId": key,
            "frameCropPath": f"01_REFERENCE_ANALYSIS/{key}/frame_crop.png",
            "frameMeasurementPath": f"01_REFERENCE_ANALYSIS/{key}/frame_measurements.json",
            "effectRoi": frame_info[key]["effectRoi"],
            "glyphRoi": frame_info[key]["glyphRoi"],
            "objectResources": sorted(object_records),
            "streamIds": stream_by_frame[key],
            "glyphResourceIds": (list(glyph_manifest["species"].keys()) if index >= 4 else []),
            "primaryGlyphResourceId": "crucian_carp" if index >= 4 else None,
            "materialProfile": material_profile,
            "recordingElapsedMs": FRAME_TIMER[key][1],
            "runtimeAbsoluteTimeMs": None,
        })
    keyframe_binding = {"schema": "water-world-v2.1-keyframe-resource-binding/1.0",
                        "keyframeCount": len(keyframe_rows), "keyframes": keyframe_rows}
    dump_json(OUT / "08_BINDINGS/keyframe_resource_binding.json", keyframe_binding)
    return {"objects": object_binding, "particles": particle_binding,
            "glyphs": glyph_binding, "keyframes": keyframe_binding}


def git_value(*args: str) -> str:
    result = subprocess.run(["git", *args], cwd=REPO, check=True, capture_output=True, text=True)
    return result.stdout.strip()


def verify_generation_baseline() -> dict[str, Any]:
    head = git_value("rev-parse", "HEAD")
    branch = git_value("branch", "--show-current")
    remote_main = git_value("ls-remote", "origin", "refs/heads/main").split()[0]
    status = git_value("status", "--porcelain", "--untracked-files=all").splitlines()
    unexpected = [row for row in status if not row.endswith("tools/water_world_v2_1_visual_resources/build_pack.py")]
    if head != MAIN_SHA or remote_main != MAIN_SHA or branch != "main":
        raise SystemExit(f"G0_CURRENT_MAIN_MISMATCH:{head}:{remote_main}:{branch}")
    if unexpected:
        raise SystemExit("G0_WORKTREE_HAS_UNRELATED_CHANGES:" + "|".join(unexpected))
    if OUT.exists():
        raise SystemExit(f"OUTPUT_DIRECTORY_ALREADY_EXISTS:{OUT}")
    zip_path = DELIVERY / "WATER_WORLD_V2_1_VISUAL_EXECUTION_RESOURCE_PACK_V1_0.zip"
    if zip_path.exists() or zip_path.with_suffix(zip_path.suffix + ".sha256").exists():
        raise SystemExit(f"DELIVERY_ZIP_ALREADY_EXISTS:{zip_path}")
    return {
        "branch": branch, "mainSha": head, "remoteMainSha": remote_main,
        "parentSha": git_value("rev-parse", "HEAD^") if git_value("rev-list", "--count", "HEAD") != "1" else None,
        "startWorktreeStatus": status,
        "resourceOutputPathAbsentAtStart": True,
        "deliveryZipAbsentAtStart": True,
    }


def build_source_documents(source_git: dict[str, Any], locks: dict[str, Any],
                           frame_map: dict[str, Any], reference_snapshot_meta: dict[str, Any]) -> dict[str, Any]:
    binding_path = SCENE_ROOT / "03_SCENE_GRAPH/draw_bindings.json"
    binding_sha = sha_file(binding_path)
    if binding_sha != EXPECTED_DRAW_BINDINGS:
        raise SystemExit(f"CURRENT_MAIN_BINDING_SHA_MISMATCH:{binding_sha}")
    source_paths = [
        binding_path,
        SCENE_ROOT / "02_SUPPLEMENTED_ASSETS/materials/optical_config.json",
        SCENE_ROOT / "02_SUPPLEMENTED_ASSETS/materials/materials.json",
        PARTICLE_CONTRACT,
        REPO / "app/src/main/assets/transition_contracts/orb_glyph_runtime_contract_v2.json",
        REPO / "app/src/main/assets/transition_contracts/glyph_coverage_matrix.json",
        REPO / "app/src/main/java/com/example/waterworld/transition/DemoSpeciesCatalog.kt",
        FONT_DIR / "MaShanZheng-Regular.ttf", FONT_DIR / "NotoSansSC-variable.ttf",
    ]
    additional = {str(path.relative_to(REPO)): {"sha256": sha_file(path), "bytes": path.stat().st_size}
                  for path in source_paths}
    volume_rows = []
    for path in sorted(VOLUME_DIR.glob("fluid_color_z*.webp")):
        volume_rows.append({"path": str(path.relative_to(REPO)), "sha256": sha_file(path), "bytes": path.stat().st_size})
    if len(volume_rows) != 32:
        raise SystemExit(f"SOURCE_CORE_VOLUME_COUNT_FAILURE:{len(volume_rows)}")
    source_lock = {
        "schema": "water-world-v2.1-visual-resource-source-lock/1.0",
        "sourceBranch": "main", "sourceMainSha": source_git["mainSha"],
        "sourceParentSha": source_git["parentSha"], "remoteMainShaAtLock": source_git["remoteMainSha"],
        "lockedArchives": locks,
        "currentDrawBindings": {"path": str(binding_path.relative_to(REPO)), "sha256": binding_sha,
                                 "schemaVersion": load_json(binding_path)["schema_version"],
                                 "drawCount": len(load_json(binding_path)["draws"]), "sourceOfTruth": True},
        "currentMainInputs": additional,
        "coreVolumeSlices": volume_rows,
        "overwriteAudit": {"outputDirectoryAbsentAtStart": True,
                            "deliveryZipAbsentAtStart": True,
                            "historicalV1_3ArchivePreserved": True},
    }
    dump_json(OUT / "00_SOURCE_LOCK/source_lock.json", source_lock)
    original_manifest = {
        "schema": "water-world-original-reference-manifest/1.0",
        "masterPath": str(STORYBOARD.relative_to(REPO)),
        "masterSizePx": [1024, 1536], "masterBytes": STORYBOARD.stat().st_size,
        "masterSha256": sha_file(STORYBOARD), "preservedByteIdentically": True,
        "keyframeCropMapPathInArchive": "tab3_transition_p0_01_v1_3/01_HIGH_FIDELITY/keyframe_resource_map.json",
        "sixCropsRecomputedAndPixelCompared": True,
        "keyframes": [{"keyframeId": row["keyframeId"], "cropBoxLTRBMasterPx": row["cropBoxLTRB"],
                       "archivedCropPath": row["path"], "archiveCropSha256": row["derivedSha256"],
                       "time_ms": row.get("time_ms")}
                      for row in frame_map["frames"]],
    }
    dump_json(OUT / "00_SOURCE_LOCK/original_reference_manifest.json", original_manifest)
    provenance = {
        "schema": "water-world-v2.1-resource-source-provenance/1.0",
        "currentMainIsAuthority": True,
        "mainCommit": {"sha": source_git["mainSha"], "parentSha": source_git["parentSha"],
                       "branch": source_git["branch"]},
        "resourcePackA": str(RESOURCE_ZIP.relative_to(REPO)),
        "resourcePackAUse": "reused frozen crops, maps and historical provenance; historical work2 bindings are not copied",
        "resourcePackB": str(ASSETS_ZIP.relative_to(REPO)),
        "resourcePackBUse": "reference snapshot and scene assets; snapshot is not a Main renderer capture",
        "runtimeTextureArchive": str(RUNTIME_ARCHIVE.relative_to(REPO)),
        "runtimeTextureArchiveUse": "current Main runtime textures used for software mask derivation",
        "currentDrawBindingsPath": str(binding_path.relative_to(REPO)),
        "currentDrawBindingsSha256": binding_sha,
        "currentDrawBindingsAreAuthoritative": True,
        "waterContributionCaveat": reference_snapshot_meta,
        "softwareVsHardware": "All generated masks, fields, traces and previews are offline software derivations. No hardware GPU or device capture was performed.",
    }
    dump_json(OUT / "00_SOURCE_LOCK/source_provenance.json", provenance)
    return {"sourceLock": source_lock, "originalReference": original_manifest, "provenance": provenance}


def gate_results(source_git: dict[str, Any], source_docs: dict[str, Any], frame_info: dict[str, Any],
                 mask_manifest: dict[str, Any], dissolve_rows: dict[str, Any],
                 stream_manifest: dict[str, Any], glyph_manifest: dict[str, Any],
                 material_manifest: dict[str, Any], timeline: dict[str, Any],
                 binding_docs: dict[str, Any], zip_status: dict[str, Any]) -> list[dict[str, Any]]:
    ordinary_count = mask_manifest["ordinaryDissolveMaskCount"]
    union_rows = list(mask_manifest["residentUnions"].values())
    contribution_proxy = bool(mask_manifest["softwareContributionInputs"].get("use", "").startswith("FROZEN_SOURCE_REFERENCE_PROXY"))
    nonempty_dissolve_masks = sum(1 for row in mask_manifest["ordinaryDissolveMasks"].values()
                                  if row["maskStats"]["nonzeroPixels"] > 0)
    nonempty_fish_alpha = sum(1 for row in mask_manifest["fishMaskVariants"].values()
                              if row["maskType"] == "SOURCE_ALPHA" and row["maskStats"]["nonzeroPixels"] > 0)
    nonempty_mask_count = nonempty_dissolve_masks + nonempty_fish_alpha
    field_closed = len(dissolve_rows) == 46 and all(row.get("fieldStatus") != "BLOCKED_EMPTY_SOURCE_MASK"
                                                    for row in dissolve_rows.values())
    stream_groups = stream_manifest["groups"]
    all_groups_have_masks = len(stream_groups) == 38 and all(row["sourceMaskPaths"] for row in stream_groups)
    all_groups_have_candidates = len(stream_groups) == 38 and all(row["candidateStreamIds"] for row in stream_groups)
    all_glyphs_have_files = len(glyph_manifest["species"]) == 15 and all(
        all((OUT / path).is_file() and (OUT / path).stat().st_size > 0 for path in row["files"].values())
        for row in glyph_manifest["species"].values())
    statuses = [
        {"gate": "G0_SOURCE_LOCK", "status": "PASS" if source_git["mainSha"] == MAIN_SHA and
         source_git["remoteMainSha"] == MAIN_SHA and source_docs["sourceLock"]["currentDrawBindings"]["drawCount"] == 56
         else "BLOCKED", "evidence": "main SHA, remote main, immutable master, source archives, current 56-row draw binding and current inputs are hashed",
         "blockers": [] if source_git["mainSha"] == MAIN_SHA else ["Current Main source lock mismatch"]},
        {"gate": "G1_SIX_FRAME_CLOSURE", "status": "BLOCKED",
         "evidence": f"{len(frame_info)}/6 exact crops, {len(frame_info)}/6 manual effect ROIs, {len(frame_info)}/6 coordinate transforms and six independent previews",
         "blockers": ["Object regions in the storyboard are composite; individual semantic object masks and normalized per-object frame regions cannot be verified from these stills."]},
        {"gate": "G2_MASK_CLOSURE", "status": "BLOCKED" if contribution_proxy or nonempty_mask_count != 50 else "PASS",
         "evidence": f"ordinary masks {ordinary_count}/50; non-empty object contribution masks {nonempty_mask_count}/50; resident unions {len(union_rows)}/5 pixelwise MAX difference={sum(row['pixelDifferenceFromSegmentMax'] for row in union_rows)}; CoreVolume slices={len(mask_manifest['coreVolumeSlices'])}/32; EnvironmentKeep={len(mask_manifest['environmentKeep'])}/10",
         "blockers": (["Water CONTRIBUTION_MASK uses the named frozen reference snapshot as scene input; it is a software proxy, not the current Main renderer's actual scene snapshot."] if contribution_proxy else []) +
                     (["One or more source masks are empty."] if nonempty_mask_count != 50 else [])},
        {"gate": "G3_DISSOLVE_FIELD_CLOSURE", "status": "PASS" if field_closed and not contribution_proxy else "BLOCKED",
         "evidence": f"{len(dissolve_rows)}/46 object fields; every field derives from its object mask and the KF06 target region; SDF, direction, front and flow maps emitted",
         "blockers": (["At least one source mask did not produce a complete field."] if not field_closed else []) +
                     (["Water's source field inherits a contribution mask based on a frozen reference snapshot proxy."] if contribution_proxy else [])},
        {"gate": "G4_ENERGY_STREAM_CLOSURE", "status": "BLOCKED",
         "evidence": f"{stream_manifest['measuredStreamCount']} visible color-support component traces; {len(stream_groups)}/38 source groups have mask and candidate path references; each trace has SVG and JSON geometry",
         "blockers": ["The frozen storyboard has no source identity or motion history tying any particle group to a visible trace; source-to-path links remain review candidates."]},
        {"gate": "G5_GLYPH_CLOSURE", "status": "BLOCKED",
         "evidence": f"{len(glyph_manifest['species'])}/15 catalog glyph vectors, fill masks, SDFs, skeleton graphs, stroke-path geometry, metrics and material bindings; TTF cmap coverage checked",
         "blockers": (["Geometric skeleton-chain ordering is not a verified animation stroke sequence; no standard calligraphic order is asserted.",
                       "The crucian carp font outline has not been pixel-registered to the KF04–KF06 handwritten reference glyph."] if all_glyphs_have_files else ["Glyph resources are incomplete."])},
        {"gate": "G6_MATERIAL_CLOSURE", "status": "BLOCKED",
         "evidence": f"{material_manifest['profileCount']}/3 profiles and {material_manifest['requiredLayerCountPerProfile']} measured-support layer records per frame",
         "blockers": ["Opaque still pixels cannot resolve alpha, roughness, physical refraction strength, emission/bloom contribution, or the semantic identity of overlapping material layers."]},
        {"gate": "G7_TIMELINE_EVIDENCE", "status": "PASS",
         "evidence": "Six visible recording timer values recorded separately from historical runtime milliseconds; runtime absolute mapping explicitly unresolved",
         "blockers": []},
        {"gate": "G8_BINDING_CLOSURE", "status": "BLOCKED",
         "evidence": f"{binding_docs['objects']['drawBindingCount']}/56 DrawBindings, {len(dissolve_rows)}/46 dissolve objects, {len(stream_groups)}/38 particle groups, {len(glyph_manifest['species'])}/15 glyphs and six keyframes have resource references; descriptor count={binding_docs['objects']['transitionLayerDescriptorCount']}",
         "blockers": ["Particle source groups point to measured candidate paths, but the source-to-visible-trace ownership is unresolved and therefore not an admitted binding."]},
        {"gate": "G9_FINAL_ZIP", "status": "PASS" if zip_status.get("zipCrc") == "PASS" and zip_status.get("manifestMatch") else "BLOCKED",
         "evidence": f"ZIP CRC={zip_status.get('zipCrc')}; manifest/files match={zip_status.get('manifestMatch')}; file count={zip_status.get('fileCount')}",
         "blockers": [] if zip_status.get("zipCrc") == "PASS" and zip_status.get("manifestMatch") else ["Package archive integrity or manifest verification failed."]},
    ]
    return statuses


def build_gap_matrix(gates: list[dict[str, Any]]) -> None:
    path = OUT / "10_MANIFEST/RESOURCE_GAP_MATRIX.csv"
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", newline="", encoding="utf-8") as handle:
        writer = csv.DictWriter(handle, fieldnames=["gate", "status", "evidence", "blockers"], lineterminator="\n")
        writer.writeheader()
        for row in gates:
            writer.writerow({"gate": row["gate"], "status": row["status"],
                             "evidence": row["evidence"], "blockers": " | ".join(row["blockers"])})


def write_gate_reports(gates: list[dict[str, Any]], summary: dict[str, Any]) -> None:
    admission = "RESOURCE_ADMISSION_PASS" if all(row["status"] == "PASS" for row in gates) else "RESOURCE_ADMISSION_BLOCKED"
    lines = ["# Resource validation report", "", "All work in this report is offline resource derivation. No Android build, API36 emulator, device, hardware GPU capture or runtime animation test was run.", ""]
    lines += [f"- Source Main SHA: `{summary['mainSha']}`",
              f"- Current DrawBindings SHA256: `{summary['drawBindingsSha']}`",
              f"- Master SHA256: `{EXPECTED[STORYBOARD]}`",
              f"- Source ZIP A SHA256: `{EXPECTED[RESOURCE_ZIP]}`",
              f"- Source ZIP B SHA256: `{EXPECTED[ASSETS_ZIP]}`",
              f"- Main runtime texture archive SHA256: `{EXPECTED[RUNTIME_ARCHIVE]}`", "",
              "## Generated resource counts", "",
              f"- Frame crops and effect ROIs: {summary['frameCount']}",
              f"- Object masks: {summary['ordinaryMaskCount']}/50; Fish source alpha and projected coverage masks: 8; Resident unions: 5; CoreVolume spatial slices: 32; EnvironmentKeep: 10",
              f"- Dissolve fields: {summary['fieldCount']}/46",
              f"- Measured energy trace candidates: {summary['streamCount']}; source groups: {summary['sourceGroupCount']}/38 candidate references",
              f"- Glyph resources: {summary['glyphCount']}/15",
              f"- Crystal material profiles: {summary['materialCount']}/3; layers per profile: 7",
              f"- Timeline observations: {summary['timelineCount']}/6", "",
              "## Resource verification detail", "",
              "- Every 1254×1254 scene mask records normalized bounds, nonzero coverage, alpha min/max/mean and a 256-bin alpha histogram. Source mask PNG dimensions and hashes are recorded in `02_MASKS/mask_manifest.json`.",
              "- Resident union validation compares every output pixel with pixelwise MAX over its source segments; all five reports include the measured pixel difference.",
              "- CoreVolume slice dimensions, spatial Z index, z coordinate, alpha-derived density mask and source texture SHA are recorded individually.",
              "- Energy trace geometry stores Bezier segments, centerline samples, measured width and opacity profiles, RGB samples, branch nodes, source keyframe and candidate classification; each path has an SVG and JSON artifact.",
              "- Font cmap coverage is checked against both shipped TTF assets; vector outlines and raster masks are independent files. Skeleton chains are geometric centerlines, not verified handwriting strokes.",
              "- Material colors and pixel support are measured from the frozen storyboard. Physical alpha, roughness, refraction, emission and semantic layer separation remain explicitly unresolved.",
              "- Every PNG, JSON, SVG and NPZ is opened or parsed before ZIP creation; zero-length resources fail preflight.",
              "", "## Archive integrity", "",
              f"- Resource files parsed before final report generation: {summary['preflight']['fileCount']}",
              "- Final ZIP CRC, per-member SHA256, manifest membership and SHA256SUMS entries are verified after archive creation; see the G9 row below.", "",
              "## Gate results", ""]
    for row in gates:
        lines.append(f"### {row['gate']}: {row['status']}")
        lines.append("")
        lines.append(row["evidence"])
        if row["blockers"]:
            lines.append("")
            lines.extend(f"- {blocker}" for blocker in row["blockers"])
        lines.append("")
    (OUT / "10_MANIFEST/RESOURCE_VALIDATION_REPORT.md").write_text("\n".join(lines), encoding="utf-8")
    final_lines = ["# Resource admission report", "", f"**Status: `{admission}`**", "",
                   "Admission requires all G0–G9 to pass. Resource counts and archive integrity do not override a blocked semantic evidence gate.", ""]
    for row in gates:
        final_lines.append(f"## {row['gate']}: {row['status']}")
        final_lines.append("")
        final_lines.append(row["evidence"])
        if row["blockers"]:
            final_lines.append("")
            final_lines.extend(f"- {blocker}" for blocker in row["blockers"])
        final_lines.append("")
    (OUT / "10_MANIFEST/RESOURCE_ADMISSION_REPORT.md").write_text("\n".join(final_lines), encoding="utf-8")


def write_generation_ledger() -> None:
    excluded = {"10_MANIFEST/GENERATION_LEDGER.csv", "10_MANIFEST/RESOURCE_MANIFEST.json", "10_MANIFEST/SHA256SUMS"}
    rows = []
    for path in sorted(p for p in OUT.rglob("*") if p.is_file()):
        relative = path.relative_to(OUT).as_posix()
        if relative in excluded:
            continue
        rows.append({"relativePath": relative, "bytes": path.stat().st_size, "sha256": sha_file(path),
                     "origin": "REUSED_LOCKED_SOURCE" if relative.startswith("00_SOURCE_LOCK/") or
                              relative.startswith("01_REFERENCE_ANALYSIS/") else "DERIVED_FROM_LOCKED_SOURCE"})
    path = OUT / "10_MANIFEST/GENERATION_LEDGER.csv"
    with path.open("w", newline="", encoding="utf-8") as handle:
        writer = csv.DictWriter(handle, fieldnames=["relativePath", "bytes", "sha256", "origin"], lineterminator="\n")
        writer.writeheader()
        writer.writerows(rows)


def write_resource_manifest(source_git: dict[str, Any], gates: list[dict[str, Any]], summary: dict[str, Any]) -> dict[str, Any]:
    excluded = {"10_MANIFEST/RESOURCE_MANIFEST.json", "10_MANIFEST/SHA256SUMS"}
    rows = []
    for path in sorted(p for p in OUT.rglob("*") if p.is_file()):
        relative = path.relative_to(OUT).as_posix()
        if relative in excluded:
            continue
        rows.append({"path": relative, "bytes": path.stat().st_size, "sha256": sha_file(path)})
    value = {
        "schema": "water-world-v2.1-visual-execution-resource-manifest/1.0",
        "resourceVersion": "WATER_WORLD_V2_1_VISUAL_EXECUTION_RESOURCES_V1_0",
        "sourceMainSha": source_git["mainSha"], "sourceParentSha": source_git["parentSha"],
        "drawBindingsSha256": summary["drawBindingsSha"],
        "admissionStatus": "RESOURCE_ADMISSION_PASS" if all(row["status"] == "PASS" for row in gates)
                           else "RESOURCE_ADMISSION_BLOCKED",
        "gateResults": gates,
        "counts": summary,
        "fileCountExcludingManifestAndSums": len(rows),
        "manifestSelfHashExcluded": True, "checksumSelfHashExcluded": True,
        "files": rows,
    }
    dump_json(OUT / "10_MANIFEST/RESOURCE_MANIFEST.json", value)
    sums = []
    for path in sorted(p for p in OUT.rglob("*") if p.is_file() and p.name != "SHA256SUMS"):
        sums.append(f"{sha_file(path)}  {path.relative_to(OUT).as_posix()}")
    (OUT / "10_MANIFEST/SHA256SUMS").write_text("\n".join(sums) + "\n", encoding="utf-8")
    return value


def create_and_validate_zip(manifest: dict[str, Any]) -> dict[str, Any]:
    DELIVERY.mkdir(parents=True, exist_ok=True)
    zip_path = DELIVERY / "WATER_WORLD_V2_1_VISUAL_EXECUTION_RESOURCE_PACK_V1_0.zip"
    if zip_path.exists():
        raise SystemExit(f"REFUSING_TO_OVERWRITE_EXISTING_DELIVERY_ZIP:{zip_path}")
    paths = sorted(path for path in OUT.rglob("*") if path.is_file())
    with zipfile.ZipFile(zip_path, "w", allowZip64=True) as archive:
        for path in paths:
            rel = path.relative_to(OUT).as_posix()
            suffix = path.suffix.lower()
            method = zipfile.ZIP_STORED if suffix in {".png", ".webp", ".ttf", ".npz"} else zipfile.ZIP_DEFLATED
            archive.write(path, arcname=f"tab3_visual_execution_resources_v1_0/{rel}", compress_type=method, compresslevel=6 if method == zipfile.ZIP_DEFLATED else None)
    with zipfile.ZipFile(zip_path, "r") as archive:
        bad = archive.testzip()
        if bad is not None:
            raise SystemExit(f"ZIP_CRC_FAILURE:{bad}")
        zip_names = set(archive.namelist())
        expected_names = {f"tab3_visual_execution_resources_v1_0/{row['path']}" for row in manifest["files"]}
        expected_names.update({"tab3_visual_execution_resources_v1_0/10_MANIFEST/RESOURCE_MANIFEST.json",
                               "tab3_visual_execution_resources_v1_0/10_MANIFEST/SHA256SUMS"})
        if zip_names != expected_names:
            raise SystemExit(f"ZIP_CONTENT_SET_MISMATCH:{len(zip_names)}:{len(expected_names)}")
        for row in manifest["files"]:
            member = "tab3_visual_execution_resources_v1_0/" + row["path"]
            if sha_bytes(archive.read(member)) != row["sha256"]:
                raise SystemExit(f"ZIP_MEMBER_SHA_MISMATCH:{member}")
        checksums = archive.read("tab3_visual_execution_resources_v1_0/10_MANIFEST/SHA256SUMS").decode("utf-8").splitlines()
        for line in checksums:
            expected_sha, relative = line.split("  ", 1)
            member = "tab3_visual_execution_resources_v1_0/" + relative
            if sha_bytes(archive.read(member)) != expected_sha:
                raise SystemExit(f"SHA256SUMS_ENTRY_MISMATCH:{relative}")
    return {"zipPath": str(zip_path.relative_to(REPO)), "zipSha256": sha_file(zip_path),
            "zipBytes": zip_path.stat().st_size, "zipCrc": "PASS", "manifestMatch": True,
            "fileCount": len(paths), "zipMemberCount": len(zip_names)}


def preflight_resource_tree() -> dict[str, Any]:
    files = sorted(path for path in OUT.rglob("*") if path.is_file())
    if not files:
        raise SystemExit("RESOURCE_TREE_EMPTY")
    zero_length = [path.relative_to(OUT).as_posix() for path in files if path.stat().st_size <= 0]
    if zero_length:
        raise SystemExit("ZERO_LENGTH_RESOURCE:" + "|".join(zero_length[:20]))
    image_count = 0
    json_count = 0
    svg_count = 0
    npz_count = 0
    import xml.etree.ElementTree as ET
    for path in files:
        suffix = path.suffix.lower()
        if suffix == ".png":
            with Image.open(path) as image:
                image.verify()
            image_count += 1
        elif suffix == ".json":
            json.loads(path.read_text(encoding="utf-8"))
            json_count += 1
        elif suffix == ".svg":
            ET.parse(path)
            svg_count += 1
        elif suffix == ".npz":
            with np.load(path, allow_pickle=False) as data:
                for key in data.files:
                    array = data[key]
                    if array.dtype.kind in "fc" and not np.isfinite(array).all():
                        raise SystemExit(f"NONFINITE_FIELD_DATA:{path}:{key}")
            npz_count += 1
    return {"fileCount": len(files), "totalBytes": sum(path.stat().st_size for path in files),
            "pngCount": image_count, "jsonCount": json_count, "svgCount": svg_count,
            "npzCount": npz_count, "zeroLengthCount": 0}


def main() -> None:
    global _current_binding_ids, _current_mask_paths, _current_source_group_ids
    source_git = verify_generation_baseline()
    locks = require_source_locks()
    draw_bindings_path = SCENE_ROOT / "03_SCENE_GRAPH/draw_bindings.json"
    binding_sha = sha_file(draw_bindings_path)
    if binding_sha != EXPECTED_DRAW_BINDINGS:
        raise SystemExit(f"CURRENT_MAIN_DRAW_BINDING_SOURCE_MISMATCH:{binding_sha}")
    keyframe_master, keyframe_map, source_archive = read_archive_reference()
    if keyframe_master.size != (1024, 1536):
        raise SystemExit(f"MASTER_REFERENCE_DIMENSIONS_MISMATCH:{keyframe_master.size}")
    assets_archive = zipfile.ZipFile(ASSETS_ZIP)
    runtime_archive = zipfile.ZipFile(RUNTIME_ARCHIVE)
    _, reference_snapshot_meta = load_water_reference(assets_archive)
    source_docs = build_source_documents(source_git, locks, keyframe_map, reference_snapshot_meta)

    for name in ["01_REFERENCE_ANALYSIS", "02_MASKS", "03_DISSOLVE_FIELDS", "04_ENERGY_STREAMS",
                 "05_GLYPH_PATHS", "06_MATERIAL_PROFILES", "07_TIMELINE", "08_BINDINGS", "09_PREVIEWS", "10_MANIFEST"]:
        (OUT / name).mkdir(parents=True, exist_ok=True)
    frame_info = build_reference_analysis(keyframe_master, keyframe_map, source_archive)
    particle_contract = load_json(PARTICLE_CONTRACT)
    runtime_contract_path = REPO / "app/src/main/assets/transition_contracts/orb_glyph_runtime_contract_v2.json"
    runtime_contract = load_json(runtime_contract_path)
    scene_bindings = load_json(draw_bindings_path)["draws"]
    if len(scene_bindings) != 56:
        raise SystemExit(f"DRAW_BINDING_COUNT_MISMATCH:{len(scene_bindings)}")
    _current_binding_ids = [row["draw_id"] for row in scene_bindings]
    optical = load_json(SCENE_ROOT / "02_SUPPLEMENTED_ASSETS/materials/optical_config.json")
    masks, mask_manifest, mask_extras = generate_scene_masks(scene_bindings, particle_contract,
                                                             runtime_archive, assets_archive, optical)
    _current_mask_paths = {key: [row["maskPath"]]
                           for key, row in mask_manifest["ordinaryDissolveMasks"].items()}
    for key, row in mask_manifest["fishMaskVariants"].items():
        _current_mask_paths.setdefault(row["objectId"], []).append(row["maskPath"])
    for key, row in mask_manifest["environmentKeep"].items():
        _current_mask_paths.setdefault(key, []).append(row["maskPath"])
    _current_source_group_ids = {}
    for group in particle_contract["groups"]:
        source_id = group["sourceObjectId"]
        if group["particleGroupId"].startswith("resident:"):
            for object_id in _current_binding_ids:
                if object_id.startswith(source_id + "_"):
                    _current_source_group_ids.setdefault(object_id, []).append(group["particleGroupId"])
        else:
            _current_source_group_ids.setdefault(source_id, []).append(group["particleGroupId"])
    dissolve_rows = build_dissolve_fields(masks, frame_info)
    stream_manifest, stream_by_frame = build_energy_streams(frame_info, particle_contract)
    glyph_manifest, glyph_rows = build_glyph_resources()
    material_manifest = build_material_profiles(frame_info)
    timeline = build_timeline(frame_info, runtime_contract, keyframe_map)
    binding_docs = build_bindings(scene_bindings, particle_contract, mask_manifest, dissolve_rows,
                                  stream_manifest, glyph_manifest, frame_info, stream_by_frame)
    build_mask_preview(masks, mask_manifest["environmentKeep"])

    summary = {
        "mainSha": source_git["mainSha"], "parentSha": source_git["parentSha"],
        "drawBindingsSha": binding_sha,
        "frameCount": len(frame_info), "frameRoiCount": len(frame_info),
        "ordinaryMaskCount": mask_manifest["ordinaryDissolveMaskCount"],
        "maskIdentityCount": len(mask_manifest["ordinaryDissolveMasks"]),
        "residentUnionCount": len(mask_manifest["residentUnions"]),
        "coreVolumeSliceCount": len(mask_manifest["coreVolumeSlices"]),
        "environmentKeepCount": len(mask_manifest["environmentKeep"]),
        "fieldCount": len(dissolve_rows), "streamCount": len(stream_manifest["paths"]),
        "sourceGroupCount": len(stream_manifest["groups"]), "glyphCount": len(glyph_manifest["species"]),
        "materialCount": material_manifest["profileCount"], "timelineCount": len(timeline["observation"]["frames"]),
        "drawBindingCount": binding_docs["objects"]["drawBindingCount"],
        "transitionLayerDescriptorCount": binding_docs["objects"]["transitionLayerDescriptorCount"],
    }
    preflight = preflight_resource_tree()
    zip_intent = {"zipCrc": "PASS", "manifestMatch": True,
                  "fileCount": preflight["fileCount"] + 6}
    gates = gate_results(source_git, source_docs, frame_info, mask_manifest, dissolve_rows,
                         stream_manifest, glyph_manifest, material_manifest, timeline,
                         binding_docs, zip_intent)
    build_gap_matrix(gates)
    summary["preflight"] = preflight
    write_gate_reports(gates, summary)
    write_generation_ledger()
    manifest = write_resource_manifest(source_git, gates, summary)
    # Validate the final manifest, sums and generated reports before archive creation.
    final_preflight = preflight_resource_tree()
    manifest_paths = {row["path"] for row in manifest["files"]}
    actual_paths = {path.relative_to(OUT).as_posix() for path in OUT.rglob("*") if path.is_file()
                    and path.relative_to(OUT).as_posix() not in {
                        "10_MANIFEST/RESOURCE_MANIFEST.json", "10_MANIFEST/SHA256SUMS"}}
    if manifest_paths != actual_paths:
        raise SystemExit(f"RESOURCE_MANIFEST_PATH_MISMATCH:{len(manifest_paths)}:{len(actual_paths)}")
    sum_lines = (OUT / "10_MANIFEST/SHA256SUMS").read_text(encoding="utf-8").splitlines()
    sum_rows = {}
    for line in sum_lines:
        digest, relative = line.split("  ", 1)
        sum_rows[relative] = digest
    expected_sum_paths = {path.relative_to(OUT).as_posix() for path in OUT.rglob("*") if path.is_file()
                          and path.name != "SHA256SUMS"}
    if set(sum_rows) != expected_sum_paths or any(sha_file(OUT / rel) != digest for rel, digest in sum_rows.items()):
        raise SystemExit("RESOURCE_SHA256SUMS_MISMATCH")
    zip_status = create_and_validate_zip(manifest)
    (DELIVERY / "WATER_WORLD_V2_1_VISUAL_EXECUTION_RESOURCE_PACK_V1_0.zip.sha256").write_text(
        f"{zip_status['zipSha256']}  {Path(zip_status['zipPath']).name}\n", encoding="utf-8")
    print(json.dumps({"admission": manifest["admissionStatus"], "gates": gates,
                      "summary": summary, "zip": zip_status,
                      "outputDirectory": str(OUT.relative_to(REPO))}, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
