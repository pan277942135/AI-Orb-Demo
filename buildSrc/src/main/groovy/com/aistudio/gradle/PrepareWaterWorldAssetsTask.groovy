package com.aistudio.gradle

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

@CacheableTask
abstract class PrepareWaterWorldAssetsTask extends DefaultTask {
  private static final Map<String, String> ACCEPTED_FISH_V16_MESH_SHA256 = [
    "WW_FISH_01": "33c871cf46be69f67e5bc039a4b76d12d32ee39f134dc9158516a9bc87152b15",
    "WW_FISH_02": "9871831b649b9fd87daaf0005202661bb6a6637dd00f3ce7445aafef37bc0070",
    "WW_FISH_03": "1d593499f53e6c97993830d9b73012198bd4d9fb4c741a0cf12b6551e440b5dd",
    "WW_FISH_04": "2c63581c383ae223ee47f826d012bc7ca542023a3fa460eccdea6d0625382d68",
  ].asImmutable()

  @InputDirectory
  @PathSensitive(PathSensitivity.RELATIVE)
  abstract DirectoryProperty getReusedAssetsDir()

  @InputDirectory
  @PathSensitive(PathSensitivity.RELATIVE)
  abstract DirectoryProperty getSceneManifestDir()

  @InputDirectory
  @PathSensitive(PathSensitivity.RELATIVE)
  abstract DirectoryProperty getExistingGeometryDir()

  @InputFile
  @PathSensitive(PathSensitivity.NONE)
  abstract RegularFileProperty getFishGeometryFile()

  @InputFile
  @PathSensitive(PathSensitivity.NONE)
  abstract RegularFileProperty getEcologyGeometryFile()

  @InputFile
  @PathSensitive(PathSensitivity.NONE)
  abstract RegularFileProperty getResidentLockFile()

  @OutputDirectory
  abstract DirectoryProperty getOutputDirectory()

  @TaskAction
  void prepareAssets() {
    File reusedRoot = reusedAssetsDir.get().asFile
    File manifestRoot = sceneManifestDir.get().asFile
    File existingGeomRoot = existingGeometryDir.get().asFile
    File outRoot = outputDirectory.get().asFile

    outRoot.deleteDir()
    outRoot.mkdirs()

    // 1. Copy verified 01_REUSED_ASSETS while strictly excluding any master artwork.
    File outReused = new File(outRoot, "01_REUSED_ASSETS")
    copyTreeExcludingMaster(reusedRoot, outReused)

    // 2. Copy scene manifests into runtime asset paths expected by WaterWorldSceneBindings.
    copySingleFile(new File(manifestRoot, "draw_bindings.json"), new File(outRoot, "03_SCENE_GRAPH/draw_bindings.json"))
    copySingleFile(new File(manifestRoot, "materials.json"), new File(outRoot, "02_SUPPLEMENTED_ASSETS/materials/materials.json"))
    copySingleFile(new File(manifestRoot, "optical_config.json"), new File(outRoot, "02_SUPPLEMENTED_ASSETS/materials/optical_config.json"))
    copySingleFile(new File(manifestRoot, "lighting.json"), new File(outRoot, "02_SUPPLEMENTED_ASSETS/lighting/lighting.json"))

    // 3. Copy any existing geometry JSONs from the checked-in source closure.
    File outGeom = new File(outRoot, "02_SUPPLEMENTED_ASSETS/geometry")
    outGeom.mkdirs()
    if (existingGeomRoot.isDirectory()) {
      existingGeomRoot.listFiles()?.each { File f ->
        if (f.isFile() && f.name.endsWith(".json")) {
          copySingleFile(f, new File(outGeom, f.name))
        }
      }
    }

    JsonSlurper slurper = new JsonSlurper()
    Map drawBindings = slurper.parse(new File(outRoot, "03_SCENE_GRAPH/draw_bindings.json")) as Map
    Map opticalConfig = slurper.parse(new File(outRoot, "02_SUPPLEMENTED_ASSETS/materials/optical_config.json")) as Map
    Map fishGeo = slurper.parse(fishGeometryFile.get().asFile) as Map
    Map ecoGeo = slurper.parse(ecologyGeometryFile.get().asFile) as Map
    Map residentLock = slurper.parse(residentLockFile.get().asFile) as Map

    double canvasSize = (drawBindings.get("canvas_size") as Number).doubleValue()
    Map sphereObj = opticalConfig.get("sphere") as Map
    List sphereCenter = sphereObj.get("center_px") as List
    double cx = (sphereCenter[0] as Number).doubleValue()
    double cy = (sphereCenter[1] as Number).doubleValue()
    double rOuter = (sphereObj.get("outer_radius_px") as Number).doubleValue()
    double rInner = (sphereObj.get("inner_radius_px") as Number).doubleValue()

    // 4. Generate missing geometry meshes deterministically from checked-in source metadata.
    writeJsonIfMissing(new File(outGeom, "environment_quad.json"), buildQuad(0.0, 0.0, canvasSize, canvasSize))
    writeJsonIfMissing(new File(outGeom, "sphere_mesh.json"), buildQuad(cx - rOuter, cy - rOuter, cx + rOuter, cy + rOuter))
    writeJsonIfMissing(new File(outGeom, "water_disc.json"), buildQuad(cx - rInner, cy - rInner, cx + rInner, cy + rInner))

    // Outer bubbles B01..B09 from bubble_placements.json
    File bubblePlacementsFile = new File(outReused, "09_BUBBLES/bubble_placements.json")
    if (bubblePlacementsFile.isFile()) {
      Map bubbleData = slurper.parse(bubblePlacementsFile) as Map
      (bubbleData.get("bubbles") as List).each { Map b ->
        String id = b.get("id") as String
        List center = b.get("center") as List
        double bx = (center[0] as Number).doubleValue() * canvasSize
        double by = (center[1] as Number).doubleValue() * canvasSize
        double r = (b.get("radius_d") as Number).doubleValue() * canvasSize
        writeJsonIfMissing(new File(outGeom, "${id}_quad.json"), buildQuad(bx - r, by - r, bx + r, by + r))
      }
    }

    // Inner underwater bubbles IB01..IB14 inside the sphere water cavity
    List<List<Double>> innerBubbles = [
      [430.0, 465.0, 11.0],
      [485.0, 515.0, 8.5],
      [535.0, 445.0, 10.0],
      [610.0, 470.0, 12.0],
      [695.0, 430.0, 9.5],
      [755.0, 485.0, 11.5],
      [815.0, 540.0, 9.0],
      [445.0, 615.0, 10.5],
      [510.0, 675.0, 8.0],
      [590.0, 610.0, 7.5],
      [665.0, 645.0, 9.0],
      [740.0, 615.0, 10.0],
      [790.0, 680.0, 8.5],
      [635.0, 725.0, 11.0],
    ]
    innerBubbles.eachWithIndex { List<Double> spec, int idx ->
      String id = String.format("IB%02d", idx + 1)
      double bx = spec[0]
      double by = spec[1]
      double r = spec[2]
      writeJsonIfMissing(new File(outGeom, "${id}_quad.json"), buildQuad(bx - r, by - r, bx + r, by + r))
    }

    // Fish meshes WW_FISH_01..04 transformed from 05_FISH/meshes/fish_0X_mesh.json + master_fish_geometry.json
    (fishGeo.get("fish") as List).eachWithIndex { Map f, int idx ->
      String fishId = f.get("id") as String
      Map xform = f.get("asset_transform") as Map
      List centerPx = xform.get("center_px") as List
      List scaleXY = xform.get("scale_px_per_source_pixel_xy") as List
      double rotDeg = (xform.get("rotation_degrees") as Number).doubleValue()
      String meshNum = String.format("%02d", idx + 1)
      File srcMeshFile = new File(outReused, "05_FISH/meshes/fish_${meshNum}_mesh.json")
      Map fishMesh = buildFishMesh(slurper.parse(srcMeshFile) as Map, centerPx, scaleXY, rotDeg)
      File fishMeshFile = new File(outGeom, "${fishId}_v16_mesh.json")
      writeJsonIfMissing(fishMeshFile, fishMesh)
      Map stagedFishMesh = slurper.parse(fishMeshFile) as Map
      int vertexCount = (stagedFishMesh.get("vertices") as List).size()
      int indexCount = (stagedFishMesh.get("indices") as List).size()
      String expectedFishMeshSha256 = ACCEPTED_FISH_V16_MESH_SHA256.get(fishId)
      String actualFishMeshSha256 = computeSha256(fishMeshFile.bytes)
      // Missing V16 meshes may be generated above, but the fallback is not accepted for
      // production fish: it silently drops the detailed fin and contour triangles.
      if (vertexCount != 119 || indexCount != 576 || actualFishMeshSha256 != expectedFishMeshSha256) {
        throw new IllegalStateException(
          "WATER_WORLD_FISH_MESH_MISMATCH: ${fishId} vertices=${vertexCount} indices=${indexCount} " +
            "sha256=${actualFishMeshSha256} expected=119/576/${expectedFishMeshSha256}"
        )
      }
    }

    // Primary plants & rocks from master_ecology_geometry.json
    (ecoGeo.get("plants") as List).each { Map p ->
      String id = p.get("id") as String
      List bbox = (p.get("asset_transform") as Map).get("target_bbox_px") as List
      writeJsonIfMissing(
        new File(outGeom, "${id}_v16_mesh.json"),
        buildQuad(
          (bbox[0] as Number).doubleValue(),
          (bbox[1] as Number).doubleValue(),
          (bbox[2] as Number).doubleValue(),
          (bbox[3] as Number).doubleValue()
        )
      )
    }
    (ecoGeo.get("rocks") as List).each { Map r ->
      String id = r.get("id") as String
      List bbox = (r.get("asset_transform") as Map).get("target_bbox_px") as List
      writeJsonIfMissing(
        new File(outGeom, "${id}_v16_mesh.json"),
        buildQuad(
          (bbox[0] as Number).doubleValue(),
          (bbox[1] as Number).doubleValue(),
          (bbox[2] as Number).doubleValue(),
          (bbox[3] as Number).doubleValue()
        )
      )
    }

    // Secondary far ecology & mid sprout quads within the underwater basin
    Map<String, List<Double>> secondaryEcologyBboxes = [
      "far_plant_left_bg_v16_mesh.json" : [295.0, 470.0, 470.0, 865.0],
      "far_plant_mid_bg_v16_mesh.json"  : [530.0, 505.0, 690.0, 855.0],
      "far_plant_right_bg_v16_mesh.json": [745.0, 495.0, 915.0, 860.0],
      "plant_mid_sprout_v16_mesh.json"  : [555.0, 620.0, 710.0, 895.0],
      "far_rock_left_bg_v16_mesh.json"  : [330.0, 725.0, 575.0, 875.0],
      "far_rock_right_bg_v16_mesh.json" : [665.0, 725.0, 875.0, 875.0],
    ]
    secondaryEcologyBboxes.each { String fileName, List<Double> b ->
      writeJsonIfMissing(new File(outGeom, fileName), buildQuad(b[0], b[1], b[2], b[3]))
    }

    // 13 Resident ribbon paired-strip meshes from five_resident_geometry_lock.json
    (residentLock.get("segments") as List).each { Map seg ->
      String relPath = seg.get("meshRelativePath") as String
      File targetFile = new File(outRoot, relPath)
      writeJsonIfMissing(targetFile, buildResidentRibbonMesh(seg, cx, cy))
    }

    // 5. Generate Work 3/3.2 motion profile JSON matching WaterWorldMotionProfile.defaultProfile().
    File motionOut = new File(outRoot, "04_MOTION/work3_motion_profile.json")
    motionOut.parentFile.mkdirs()
    motionOut.setText(JsonOutput.prettyPrint(JsonOutput.toJson(buildWork3MotionProfile(cx, cy, rOuter, rInner))), "UTF-8")

    // 6. Verify every draw binding mesh and texture SHA-256 exists in the staged output.
    verifyOutputIntegrity(outRoot, drawBindings, opticalConfig)
  }

  static Map<String, Object> buildQuad(double x0, double y0, double x1, double y1) {
    return [
      vertices: [
        [x0, y0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0],
        [x1, y0, 0.0, 0.0, 0.0, 1.0, 1.0, 0.0],
        [x0, y1, 0.0, 0.0, 0.0, 1.0, 0.0, 1.0],
        [x1, y1, 0.0, 0.0, 0.0, 1.0, 1.0, 1.0],
      ],
      indices : [0, 1, 2, 2, 1, 3],
    ]
  }

  static Map<String, Object> buildFishMesh(
    Map srcMesh,
    List centerPx,
    List scaleXY,
    double rotDeg
  ) {
    List texSize = srcMesh.get("texture_size_px") as List
    double texW = (texSize[0] as Number).doubleValue()
    double texH = (texSize[1] as Number).doubleValue()
    double cX = (centerPx[0] as Number).doubleValue()
    double cY = (centerPx[1] as Number).doubleValue()
    double sX = (scaleXY[0] as Number).doubleValue()
    double sY = (scaleXY[1] as Number).doubleValue()
    double rad = Math.toRadians(rotDeg)
    double cosR = Math.cos(rad)
    double sinR = Math.sin(rad)

    List<List<Double>> vertices = []
    (srcMesh.get("vertices_uv") as List).each { List uv ->
      double u = (uv[0] as Number).doubleValue()
      double v = (uv[1] as Number).doubleValue()
      double lx = (u - 0.5) * texW * sX
      double ly = (v - 0.5) * texH * sY
      double wx = cX + lx * cosR - ly * sinR
      double wy = cY + lx * sinR + ly * cosR
      vertices.add([wx, wy, 0.0, 0.0, 0.0, 1.0, u, v])
    }

    List<Integer> indices = []
    (srcMesh.get("triangles") as List).each { List tri ->
      indices.add((tri[0] as Number).intValue())
      indices.add((tri[1] as Number).intValue())
      indices.add((tri[2] as Number).intValue())
    }
    return [vertices: vertices, indices: indices]
  }

  static Map<String, Object> buildResidentRibbonMesh(Map seg, double sphereCx, double sphereCy) {
    List startPt = seg.get("startCenterPx") as List
    List endPt = seg.get("endCenterPx") as List
    List bbox = seg.get("bboxPx") as List
    int pairs = Math.max(8, (seg.get("stripPairCount") as Number).intValue())
    double wMin = (seg.get("widthMinPx") as Number).doubleValue()
    double wMax = (seg.get("widthMaxPx") as Number).doubleValue()
    double halfMax = 0.5 * wMax

    double x0 = (startPt[0] as Number).doubleValue()
    double y0 = (startPt[1] as Number).doubleValue()
    double x2 = (endPt[0] as Number).doubleValue()
    double y2 = (endPt[1] as Number).doubleValue()
    double bx0 = (bbox[0] as Number).doubleValue()
    double by0 = (bbox[1] as Number).doubleValue()
    double bx1 = (bbox[2] as Number).doubleValue()
    double by1 = (bbox[3] as Number).doubleValue()

    double midX = 0.5 * (x0 + x2)
    double midY = 0.5 * (y0 + y2)
    double leftMargin = Math.min(x0, x2) - bx0
    double rightMargin = bx1 - Math.max(x0, x2)
    double topMargin = Math.min(y0, y2) - by0
    double botMargin = by1 - Math.max(y0, y2)

    double targetMidX = midX
    if (leftMargin > rightMargin && leftMargin > halfMax * 0.6) {
      targetMidX = bx0 + halfMax * 0.55
    } else if (rightMargin > leftMargin && rightMargin > halfMax * 0.6) {
      targetMidX = bx1 - halfMax * 0.55
    }

    double targetMidY = midY
    if (topMargin > botMargin && topMargin > halfMax * 0.6) {
      targetMidY = by0 + halfMax * 0.55
    } else if (botMargin > topMargin && botMargin > halfMax * 0.6) {
      targetMidY = by1 - halfMax * 0.55
    }

    if (Math.hypot(targetMidX - midX, targetMidY - midY) < 12.0) {
      double rx = midX - sphereCx
      double ry = midY - sphereCy
      double rLen = Math.max(1.0, Math.hypot(rx, ry))
      targetMidX = Math.max(bx0 + halfMax * 0.4, Math.min(bx1 - halfMax * 0.4, midX + (rx / rLen) * 45.0))
      targetMidY = Math.max(by0 + halfMax * 0.4, Math.min(by1 - halfMax * 0.4, midY + (ry / rLen) * 45.0))
    }

    // Quadratic Bezier control point so B(0.5) == (targetMidX, targetMidY)
    double cpx = 2.0 * targetMidX - midX
    double cpy = 2.0 * targetMidY - midY

    List<List<Double>> vertices = []
    for (int i = 0; i < pairs; i++) {
      double t = i / (double) (pairs - 1)
      double omt = 1.0 - t
      double px = omt * omt * x0 + 2.0 * omt * t * cpx + t * t * x2
      double py = omt * omt * y0 + 2.0 * omt * t * cpy + t * t * y2

      double dx = 2.0 * omt * (cpx - x0) + 2.0 * t * (x2 - cpx)
      double dy = 2.0 * omt * (cpy - y0) + 2.0 * t * (y2 - cpy)
      double dLen = Math.hypot(dx, dy)
      double nx = dLen > 1e-6 ? (-dy / dLen) : 0.0
      double ny = dLen > 1e-6 ? (dx / dLen) : 1.0

      double taper = Math.pow(Math.max(0.0, Math.sin(Math.PI * t)), 0.72)
      double hw = 0.5 * (wMin + (wMax - wMin) * taper)

      // Vertex 2k (v=0): +normal outward; Vertex 2k+1 (v=1): -normal outward
      vertices.add([px + nx * hw, py + ny * hw, 0.0, nx, ny, 0.0, t, 0.0])
      vertices.add([px - nx * hw, py - ny * hw, 0.0, -nx, -ny, 0.0, t, 1.0])
    }

    List<Integer> indices = []
    for (int i = 0; i < pairs - 1; i++) {
      int a = i * 2
      int b = a + 1
      int c = a + 2
      int d = a + 3
      indices.add(a); indices.add(b); indices.add(c)
      indices.add(b); indices.add(d); indices.add(c)
    }

    return [vertices: vertices, indices: indices]
  }

  static Map<String, Object> buildWork3MotionProfile(
    double sphereCx,
    double sphereCy,
    double outerR,
    double innerR
  ) {
    String prov = "WORK3_AUTHORED_RUNTIME_HYPOTHESIS"
    String resProv = "V1_DESIGN_TARGET_NOT_GROUND_TRUTH_MEASURED"
    String orbProv = "WORK3_2_AUTHORED_ORBITAL_RUNTIME_HYPOTHESIS"
    return [
      schema_version                    : "WATER_WORLD_V21_WORK3_MOTION_PROFILE_V1",
      motion_parameter_provenance       : prov,
      water_world_motion_values_validated: false,
      core_volume_slice_count           : 32,
      core_volume_slice_semantics       : "SPATIAL_Z_SLICE_NOT_TIME_FRAME",
      canvas_size_px                    : 1254.0,
      sphere                            : [
        center_px      : [sphereCx, sphereCy],
        outer_radius_px: outerR,
        inner_radius_px: innerR,
      ],
      playback                          : [
        auto_play_on_enter : true,
        default_speed_scale: 1.0,
        max_frame_delta_sec: 0.10,
        deterministic_seed : 20260417L,
      ],
      fish                              : [
        [
          id: "WW_FISH_01", tail_id: "WW_FISH_01_TAIL", fins_id: "WW_FISH_01_FINS", draw_id: "WW_FISH_01",
          provenance: prov, t0_center_px: [775.4, 497.9], size_px: [206.1, 109.1],
          path_period_sec: 26.0, phase_offset_rad: 0.0, vertical_bob_px: 5.5, vertical_bob_hz: 0.28,
          tail_freq_hz: 1.18, tail_amp_deg: 5.6, fin_freq_hz: 0.84, fin_amp_deg: 4.2,
          max_pitch_deg: 11.5, depth_scale_range: [0.91, 1.04],
          waypoints_offset_px: [[0.0, 0.0, 0.0], [44.0, -24.0, 0.22], [18.0, -48.0, -0.35], [-78.0, -28.0, -0.52], [-132.0, 12.0, -0.18], [-64.0, 26.0, 0.26]],
        ],
        [
          id: "WW_FISH_02", tail_id: "WW_FISH_02_TAIL", fins_id: "WW_FISH_02_FINS", draw_id: "WW_FISH_02",
          provenance: prov, t0_center_px: [569.2, 551.4], size_px: [164.9, 83.8],
          path_period_sec: 21.5, phase_offset_rad: 1.15, vertical_bob_px: 6.2, vertical_bob_hz: 0.34,
          tail_freq_hz: 1.42, tail_amp_deg: 6.4, fin_freq_hz: 1.05, fin_amp_deg: 4.8,
          max_pitch_deg: 12.5, depth_scale_range: [0.90, 1.05],
          waypoints_offset_px: [[0.0, 0.0, 0.0], [78.0, -22.0, 0.25], [124.0, 14.0, -0.15], [62.0, 42.0, -0.45], [-42.0, 28.0, -0.25], [-58.0, -10.0, 0.18]],
        ],
        [
          id: "WW_FISH_03", tail_id: "WW_FISH_03_TAIL", fins_id: "WW_FISH_03_FINS", draw_id: "WW_FISH_03",
          provenance: prov, t0_center_px: [679.9, 587.2], size_px: [150.8, 79.8],
          path_period_sec: 29.5, phase_offset_rad: 2.38, vertical_bob_px: 4.8, vertical_bob_hz: 0.25,
          tail_freq_hz: 1.29, tail_amp_deg: 6.0, fin_freq_hz: 0.92, fin_amp_deg: 4.5,
          max_pitch_deg: 10.5, depth_scale_range: [0.89, 1.04],
          waypoints_offset_px: [[0.0, 0.0, 0.0], [64.0, 18.0, 0.24], [86.0, -24.0, -0.22], [-12.0, -46.0, -0.48], [-94.0, -14.0, -0.20], [-48.0, 22.0, 0.20]],
        ],
        [
          id: "WW_FISH_04", tail_id: "WW_FISH_04_TAIL", fins_id: "WW_FISH_04_FINS", draw_id: "WW_FISH_04",
          provenance: prov, t0_center_px: [599.1, 657.5], size_px: [139.5, 74.7],
          path_period_sec: 24.0, phase_offset_rad: 3.72, vertical_bob_px: 4.2, vertical_bob_hz: 0.31,
          tail_freq_hz: 1.56, tail_amp_deg: 7.1, fin_freq_hz: 1.18, fin_amp_deg: 5.1,
          max_pitch_deg: 11.0, depth_scale_range: [0.91, 1.04],
          waypoints_offset_px: [[0.0, 0.0, 0.0], [68.0, -16.0, 0.20], [102.0, -36.0, -0.24], [24.0, -52.0, -0.44], [-64.0, -24.0, -0.18], [-44.0, 8.0, 0.16]],
        ],
      ],
      residents                         : [
        [
          id: "WW_RESIDENT_G01", group_key: "G01", flow_id: "WW_RESIDENT_G01_FLOW", pulse_id: "WW_RESIDENT_G01_PULSE",
          provenance: resProv, occlusion_status: "GROUND_TRUTH_UNKNOWN_RENDER_HYPOTHESIS_WORK2",
          draw_ids: ["G01_back_arch", "G01_back_outer_veil", "G01_front_lower_sweep"],
          cycle_period_sec: 16.0, flow_direction: 1.0, phase_offset_rad: 0.00,
          width_pulse_amp: 0.060, width_pulse_hz: 0.19, brightness_pulse_amp: 0.090, brightness_pulse_hz: 0.19, lateral_wave_px: 8.0,
          orbital_enabled: true, orbital_angular_velocity_deg_per_sec: 16.0,
          orbital_axis: [0.04, 0.03, 0.9987], orbital_provenance: orbProv,
        ],
        [
          id: "WW_RESIDENT_G02", group_key: "G02", flow_id: "WW_RESIDENT_G02_FLOW", pulse_id: "WW_RESIDENT_G02_PULSE",
          provenance: resProv, occlusion_status: "GROUND_TRUTH_UNKNOWN_RENDER_HYPOTHESIS_WORK2",
          draw_ids: ["G02_back_upper_arc", "G02_back_upper_hairline", "G02_back_right_rim", "G02_front_right_embrace"],
          cycle_period_sec: 18.0, flow_direction: -1.0, phase_offset_rad: 1.24,
          width_pulse_amp: 0.050, width_pulse_hz: 0.18, brightness_pulse_amp: 0.080, brightness_pulse_hz: 0.16, lateral_wave_px: 7.0,
          orbital_enabled: true, orbital_angular_velocity_deg_per_sec: -13.0,
          orbital_axis: [-0.04, 0.03, 0.9987], orbital_provenance: orbProv,
        ],
        [
          id: "WW_RESIDENT_A01", group_key: "A01", flow_id: "WW_RESIDENT_A01_FLOW", pulse_id: "WW_RESIDENT_A01_PULSE",
          provenance: resProv, occlusion_status: "GROUND_TRUTH_UNKNOWN_RENDER_HYPOTHESIS_WORK2",
          draw_ids: ["A01_back_upper_left", "A01_front_left_embrace"],
          cycle_period_sec: 20.0, flow_direction: 1.0, phase_offset_rad: 2.41,
          width_pulse_amp: 0.070, width_pulse_hz: 0.21, brightness_pulse_amp: 0.100, brightness_pulse_hz: 0.22, lateral_wave_px: 9.0,
          orbital_enabled: true, orbital_angular_velocity_deg_per_sec: 11.0,
          orbital_axis: [0.00, 0.00, 1.0000], orbital_provenance: orbProv,
        ],
        [
          id: "WW_RESIDENT_A02", group_key: "A02", flow_id: "WW_RESIDENT_A02_FLOW", pulse_id: "WW_RESIDENT_A02_PULSE",
          provenance: resProv, occlusion_status: "GROUND_TRUTH_UNKNOWN_RENDER_HYPOTHESIS_WORK2",
          draw_ids: ["A02_back_lower_halo", "A02_front_lower_strand"],
          cycle_period_sec: 14.0, flow_direction: -1.0, phase_offset_rad: 3.85,
          width_pulse_amp: 0.060, width_pulse_hz: 0.25, brightness_pulse_amp: 0.090, brightness_pulse_hz: 0.21, lateral_wave_px: 8.0,
          orbital_enabled: true, orbital_angular_velocity_deg_per_sec: -19.0,
          orbital_axis: [-0.03, 0.06, 0.9977], orbital_provenance: orbProv,
        ],
        [
          id: "WW_RESIDENT_C01", group_key: "C01", flow_id: "WW_RESIDENT_C01_FLOW", pulse_id: "WW_RESIDENT_C01_PULSE",
          provenance: resProv, occlusion_status: "GROUND_TRUTH_UNKNOWN_RENDER_HYPOTHESIS_WORK2",
          draw_ids: ["C01_back_lower_thread", "C01_front_lower_right"],
          cycle_period_sec: 22.0, flow_direction: 1.0, phase_offset_rad: 5.02,
          width_pulse_amp: 0.045, width_pulse_hz: 0.17, brightness_pulse_amp: 0.070, brightness_pulse_hz: 0.15, lateral_wave_px: 6.5,
          orbital_enabled: true, orbital_angular_velocity_deg_per_sec: 9.0,
          orbital_axis: [0.05, -0.02, 0.9985], orbital_provenance: orbProv,
        ],
      ],
      plants                            : [
        [
          id: "WW_PLANT_LEFT", leaves_id: "WW_PLANT_LEFT_LEAVES",
          draw_ids: ["plant_left", "far_plant_left_bg"],
          provenance: prov, sway_freq_hz: 0.115, leaf_flutter_hz: 0.27,
          max_sway_height_ratio: 0.018, phase_offset_rad: 0.0, water_flow_coupling: 0.42,
        ],
        [
          id: "WW_PLANT_RIGHT", leaves_id: "WW_PLANT_RIGHT_LEAVES",
          draw_ids: ["plant_right", "plant_mid_sprout", "far_plant_mid_bg", "far_plant_right_bg"],
          provenance: prov, sway_freq_hz: 0.138, leaf_flutter_hz: 0.31,
          max_sway_height_ratio: 0.017, phase_offset_rad: 1.92, water_flow_coupling: 0.38,
        ],
      ],
      rocks                             : [
        [id: "WW_ROCK_01", draw_ids: ["rock_01", "far_rock_left_bg"], physically_stationary: true, caustics_response_gain: 1.0, provenance: prov],
        [id: "WW_ROCK_02", draw_ids: ["rock_02", "far_rock_right_bg"], physically_stationary: true, caustics_response_gain: 0.92, provenance: prov],
        [id: "WW_ROCK_03", draw_ids: ["rock_03"], physically_stationary: true, caustics_response_gain: 0.85, provenance: prov],
      ],
      bubbles                           : [
        [id: "WW_BUBBLE_B01", draw_id: "B01", rise_period_sec: 10.2, rise_span_px: 145.0, drift_amp_px: 8.4, drift_hz: 0.32, phase_rad: 0.18, scale_pulse_amp: 0.06, seed: 3101L],
        [id: "WW_BUBBLE_B02", draw_id: "B02", rise_period_sec: 12.6, rise_span_px: 160.0, drift_amp_px: 9.8, drift_hz: 0.27, phase_rad: 1.05, scale_pulse_amp: 0.05, seed: 3102L],
        [id: "WW_BUBBLE_B03", draw_id: "B03", rise_period_sec: 14.4, rise_span_px: 185.0, drift_amp_px: 11.2, drift_hz: 0.23, phase_rad: 1.88, scale_pulse_amp: 0.07, seed: 3103L],
        [id: "WW_BUBBLE_B04", draw_id: "B04", rise_period_sec: 9.4, rise_span_px: 150.0, drift_amp_px: 7.6, drift_hz: 0.36, phase_rad: 2.71, scale_pulse_amp: 0.05, seed: 3104L],
        [id: "WW_BUBBLE_B05", draw_id: "B05", rise_period_sec: 8.6, rise_span_px: 135.0, drift_amp_px: 6.8, drift_hz: 0.41, phase_rad: 3.44, scale_pulse_amp: 0.06, seed: 3105L],
        [id: "WW_BUBBLE_B06", draw_id: "B06", rise_period_sec: 11.8, rise_span_px: 170.0, drift_amp_px: 10.4, drift_hz: 0.29, phase_rad: 4.19, scale_pulse_amp: 0.06, seed: 3106L],
        [id: "WW_BUBBLE_B07", draw_id: "B07", rise_period_sec: 15.2, rise_span_px: 190.0, drift_amp_px: 11.8, drift_hz: 0.22, phase_rad: 4.92, scale_pulse_amp: 0.07, seed: 3107L],
        [id: "WW_BUBBLE_B08", draw_id: "B08", rise_period_sec: 13.1, rise_span_px: 175.0, drift_amp_px: 9.2, drift_hz: 0.26, phase_rad: 5.56, scale_pulse_amp: 0.05, seed: 3108L],
        [id: "WW_BUBBLE_B09", draw_id: "B09", rise_period_sec: 15.8, rise_span_px: 195.0, drift_amp_px: 12.0, drift_hz: 0.21, phase_rad: 0.74, scale_pulse_amp: 0.08, seed: 3109L],
      ],
      water_and_optics                  : [
        provenance                         : prov,
        water_normal_uv_velocity           : [0.0046, -0.0028],
        water_meniscus_wave_rad_per_sec    : 0.62,
        water_meniscus_secondary_rad_per_sec: 0.94,
        water_flow_rad_per_sec             : 0.24,
        caustics_phase_rad_per_sec         : 0.145,
        god_ray_shimmer_hz                 : 0.18,
        god_ray_shimmer_amp                : 0.065,
        glass_refraction_shimmer_amp       : 0.032,
        glass_fresnel_pulse_amp            : 0.035,
        bloom_response_coupling            : 0.04,
        bokeh_drift_uv_amp                 : 0.0045,
        bokeh_drift_hz                     : 0.09,
      ],
      core                              : [
        provenance               : prov,
        core_volume_slice_count  : 32,
        core_volume_slice_semantics: "SPATIAL_Z_SLICE_NOT_TIME_FRAME",
        rotation_axis            : [0.14, 0.98, -0.14],
        rotation_deg_per_sec     : 3.6,
        fluid_rad_per_sec        : 0.24,
        density_pulse_amp        : 0.045,
        density_pulse_hz         : 0.14,
        color_shift_amp          : 0.04,
        color_shift_hz           : 0.11,
        caustics_rad_per_sec     : 0.16,
        glass_optical_coupling   : 0.035,
        particles_rad_per_sec    : 0.21,
        filament_status          : "ASSET_GAP_PROCEDURAL_RUNTIME_HYPOTHESIS",
        filament_rad_per_sec     : 0.19,
      ],
    ]
  }

  static void verifyOutputIntegrity(File outRoot, Map drawBindings, Map opticalConfig) {
    (drawBindings.get("draws") as List).each { Map draw ->
      String meshPath = draw.get("mesh_path") as String
      File meshFile = new File(outRoot, meshPath)
      if (!meshFile.isFile()) {
        throw new IllegalStateException("WATER_WORLD_MESH_MISSING: ${meshPath}")
      }
      String texPath = draw.get("texture_path") as String
      String texSha = draw.get("texture_sha256") as String
      if (texPath != null) {
        verifyTextureSha(outRoot, texPath, texSha)
      }
    }
    Map aux = opticalConfig.get("auxiliary_textures") as Map
    aux.values().each { Object entry ->
      Map ref = entry as Map
      verifyTextureSha(outRoot, ref.get("path") as String, ref.get("sha256") as String)
    }
  }

  static void verifyTextureSha(File outRoot, String relPath, String expectedSha) {
    if (relPath.toLowerCase().contains("master") || relPath.contains("奇幻")) {
      throw new IllegalStateException("WATER_WORLD_MASTER_TEXTURE_FORBIDDEN: ${relPath}")
    }
    File f = new File(outRoot, relPath)
    if (!f.isFile()) {
      throw new IllegalStateException("WATER_WORLD_TEXTURE_MISSING: ${relPath}")
    }
    String actual = computeSha256(f.bytes)
    if (expectedSha != null && actual != expectedSha) {
      throw new IllegalStateException("WATER_WORLD_TEXTURE_SHA_MISMATCH: ${relPath} expected=${expectedSha} actual=${actual}")
    }
  }

  static void copyTreeExcludingMaster(File srcDir, File dstDir) {
    if (!srcDir.isDirectory()) {
      throw new IllegalStateException("Missing source directory: ${srcDir.path}")
    }
    srcDir.listFiles()?.each { File child ->
      String lower = child.name.toLowerCase()
      if (lower.contains("master") || child.name.contains("奇幻")) {
        // The frozen V2 archive stores its non-artwork source lock under 00_MASTER.
        // Preserve that exact archive member while excluding every other entry in the
        // master-artwork directory from runtime packaging.
        if (child.isDirectory() && child.name.equalsIgnoreCase("00_MASTER")) {
          File sourceLock = new File(child, "SOURCE_LOCK.md")
          if (sourceLock.isFile()) {
            copySingleFile(sourceLock, new File(new File(dstDir, child.name), sourceLock.name))
          }
        }
        return
      }
      File target = new File(dstDir, child.name)
      if (child.isDirectory()) {
        copyTreeExcludingMaster(child, target)
      } else {
        copySingleFile(child, target)
      }
    }
  }

  static void copySingleFile(File src, File dst) {
    if (!src.isFile()) {
      throw new IllegalStateException("Missing source file: ${src.path}")
    }
    dst.parentFile.mkdirs()
    Files.copy(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
  }

  static void writeJsonIfMissing(File target, Map<String, Object> payload) {
    if (!target.isFile()) {
      target.parentFile.mkdirs()
      target.setText(JsonOutput.toJson(payload), "UTF-8")
    }
  }

  static String computeSha256(byte[] bytes) {
    MessageDigest.getInstance("SHA-256").digest(bytes).collect { byte value ->
      String.format("%02x", value & 0xff)
    }.join()
  }
}
