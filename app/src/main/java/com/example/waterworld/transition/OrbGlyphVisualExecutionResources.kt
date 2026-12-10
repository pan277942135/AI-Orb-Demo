package com.example.waterworld.transition

import android.content.res.AssetManager
import android.graphics.BitmapFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import kotlin.math.pow

/** Verified, APK-sized subset of V1.1 execution resources consumed by the existing renderers. */
internal data class OrbGlyphVisualExecutionResources(
    val manifestSha256: String,
    val resourceVersion: String,
    val keyframeMs: LongArray,
    val productionHashesById: Map<String, String>,
    val pathsById: Map<String, VisualEnergyPath>,
    val bindingsByGroupId: Map<String, VisualSourcePathBinding>,
    val objectBehaviorById: Map<String, VisualObjectBehavior>,
    val crucianGlyphStrokes: List<VisualGlyphStroke>,
    val crucianStrokeFormationStartMs: Float,
    val crucianStrokeFormationEndMs: Float,
    val materialFields: Map<String, VisualMaterialField>,
    val materialPreset: VisualCrystalMaterialPreset,
) {
    fun requireForCrucian(): List<VisualGlyphStroke> {
        check(crucianGlyphStrokes.size == EXPECTED_GLYPH_STROKE_COUNT) {
            "GLYPH_STROKE_RESOURCE_COUNT:${crucianGlyphStrokes.size}/$EXPECTED_GLYPH_STROKE_COUNT"
        }
        return crucianGlyphStrokes
    }

    /**
     * Authored paths that no source group binds. `GOLD_FLOW_03` is authored as a standalone accent
     * (`UNBOUND_ACCENT`) and must be rendered as its own instance instead of being dropped or
     * faked into a synthetic binding.
     */
    val unboundAccentPaths: List<VisualEnergyPath> = run {
        val boundPathIds = bindingsByGroupId.values.map { it.pathId }.toSet()
        pathsById.values.filter { it.streamId !in boundPathIds }.sortedBy { it.depthOrder }
    }

    /** Stable object ordering shared by the CPU curve evaluation and the GPU LUT rows. */
    val objectCurveOrder: List<String> = objectBehaviorById.keys.sorted()

    fun objectCurveRow(objectId: String): Int {
        val index = objectCurveOrder.indexOf(objectId)
        check(index >= 0) { "OBJECT_CURVE_ROW_MISSING:$objectId" }
        return index
    }

    /**
     * Packs all 46 authored curve pairs into one RG8 lookup texture:
     * row = object index, R = shape retention, G = particle release.
     */
    fun buildObjectCurveLut(width: Int = CURVE_LUT_WIDTH): ObjectCurveLut {
        require(width >= 16) { "OBJECT_CURVE_LUT_WIDTH_TOO_SMALL:$width" }
        val rows = objectCurveOrder.size
        val pixels = ByteArray(width * rows * 2)
        objectCurveOrder.forEachIndexed { rowIndex, objectId ->
            val behavior = objectBehaviorById.getValue(objectId)
            val packed = AuthoredCurve.packLutRow(behavior.shapeRetentionCurve, behavior.particleReleaseCurve, width)
            System.arraycopy(packed, 0, pixels, rowIndex * width * 2, packed.size)
        }
        return ObjectCurveLut(width = width, height = rows, rg8 = pixels, rowByObjectId = objectCurveOrder.withIndex().associate { it.value to it.index })
    }

    companion object {
        const val CURVE_LUT_WIDTH = 256
        const val ASSET_ROOT = "transition_visual_execution/v1_1"
        const val EXPECTED_VERSION = "WATER_WORLD_V21_P0_02_R1_1"
        const val EXPECTED_OBJECT_COUNT = 46
        const val EXPECTED_SOURCE_GROUP_COUNT = 38
        const val EXPECTED_PATH_COUNT = 15
        const val EXPECTED_GLYPH_STROKE_COUNT = 43
        const val CANVAS_SIZE = 1254f
        private val SUPPORTED_DISSOLVE_DIRECTIONS = setOf(
            "TOP_LEFT_TO_LOWER_RIGHT_CURVED_TEARDOWN",
            "TAIL_TO_HEAD_WAVE_KEEP_SILHOUETTE_THROUGH_KF03",
            "ALONG_TANGENT_AND_REFORM_AS_STREAM",
            "FOLLOW_LEAF_TANGENT_TOWARD_NEAREST_STREAM",
            "SURFACE_TO_STREAM_RADIAL_RELEASE",
            "WIDE_OUTWARD_AND_DOWNSTREAM",
            "DOWNSTREAM_DIMMING",
            "UPWARD_DRIFT_THEN_GLYPH_SIDE_ORBIT",
        )

        fun load(assets: AssetManager): OrbGlyphVisualExecutionResources {
            val manifestPath = "$ASSET_ROOT/PRODUCTION_ASSET_MANIFEST.json"
            val manifestBytes = assets.open(manifestPath).use { it.readBytes() }
            val manifest = JSONObject(manifestBytes.toString(Charsets.UTF_8))
            require(manifest.getString("schema") == "water-world-v21-production-asset-manifest/1.0") {
                "VISUAL_RESOURCE_MANIFEST_SCHEMA_MISMATCH"
            }
            val version = manifest.getString("resourceVersion")
            requireVersion(version)
            require(manifest.optString("sourceResourceAdmission").contains("VISUAL_EXECUTION_RESOURCE_BLOCKED")) {
                "VISUAL_RESOURCE_HISTORY_MISSING"
            }

            val rows = manifest.getJSONArray("assets")
            val bytesById = LinkedHashMap<String, ByteArray>(rows.length())
            val metadataById = LinkedHashMap<String, JSONObject>(rows.length())
            val pathToId = HashMap<String, String>(rows.length())
            for (index in 0 until rows.length()) {
                val row = rows.getJSONObject(index)
                val id = row.getString("resourceId")
                require(bytesById[id] == null) { "DUPLICATE_VISUAL_RESOURCE_ID:$id" }
                require(row.getString("resourceVersion") == version) { "VISUAL_RESOURCE_ENTRY_VERSION_MISMATCH:$id" }
                val path = row.getString("productionPath")
                require(path.startsWith("$ASSET_ROOT/") && !path.contains("..")) {
                    "VISUAL_RESOURCE_PATH_OUTSIDE_ROOT:$id:$path"
                }
                val payload = assets.open(path).use { it.readBytes() }
                val expected = row.getString("productionSha256")
                verifySha256(id, payload, expected)
                require(row.getLong("bytes") == payload.size.toLong()) { "VISUAL_RESOURCE_SIZE_MISMATCH:$id" }
                bytesById[id] = payload
                metadataById[id] = row
                pathToId[path] = id
            }
            require(rows.length() == manifest.getInt("assetCount")) { "VISUAL_RESOURCE_MANIFEST_COUNT_MISMATCH" }

            fun json(id: String): JSONObject {
                val bytes = checkNotNull(bytesById[id]) { "VISUAL_RESOURCE_ID_MISSING:$id" }
                return JSONObject(bytes.toString(Charsets.UTF_8))
            }

            val timeline = json("six_frame_timeline")
            val keyframeJson = timeline.getJSONArray("keyframeMs")
            val keyframes = LongArray(keyframeJson.length()) { keyframeJson.getLong(it) }
            requireTimeline(keyframes)
            val timelineStartMs = keyframes.first().toFloat()
            val timelineEndMs = keyframes.last().toFloat()

            val pathDocument = json("authored_energy_paths")
            require(pathDocument.getString("coordinateSpace") == "SCENE_CANVAS_PX_TOP_LEFT") {
                "VISUAL_RESOURCE_PATH_COORDINATE_SPACE_MISMATCH"
            }
            val paths = LinkedHashMap<String, VisualEnergyPath>()
            val pathRows = pathDocument.getJSONArray("paths")
            for (index in 0 until pathRows.length()) {
                val row = pathRows.getJSONObject(index)
                val id = row.getString("streamId")
                val points = floatPairs(row.getJSONArray("centerlinePoints"))
                val width = floatValues(row.getJSONArray("widthProfilePx"))
                val opacity = floatValues(row.getJSONArray("opacityProfile"))
                val colorRows = row.getJSONArray("colorProfileSrgb8")
                val colors = FloatArray(colorRows.length() * 3)
                for (colorIndex in 0 until colorRows.length()) {
                    val rgb = colorRows.getJSONArray(colorIndex)
                    require(rgb.length() == 3) { "VISUAL_PATH_COLOR_CHANNELS:$id" }
                    for (channel in 0 until 3) {
                        val srgb = rgb.getInt(channel).coerceIn(0, 255) / 255f
                        colors[colorIndex * 3 + channel] = if (srgb <= 0.04045f) srgb / 12.92f
                        else ((srgb + 0.055f) / 1.055f).pow(2.4f)
                    }
                }
                require(points.size >= 8 && points.size % 2 == 0) { "VISUAL_PATH_CENTERLINE_INVALID:$id" }
                val pointCount = points.size / 2
                require(width.size == pointCount && opacity.size == pointCount && colors.size >= 3 && colors.size % 3 == 0) {
                    "VISUAL_PATH_PROFILE_LENGTH_MISMATCH:$id"
                }
                val sampledColors = resampleInterleaved(colors, pointCount, 3)
                require(width.all { it.isFinite() && it > 0f } && opacity.all { it.isFinite() && it in 0f..1f }) {
                    "VISUAL_PATH_PROFILE_VALUE_INVALID:$id"
                }
                val phaseObject = row.getJSONObject("phaseVisibility")
                val phase = arrayOf("KF01", "KF02", "KF03", "KF04", "KF05", "KF06")
                    .map { phaseObject.getDouble(it).toFloat() }.toFloatArray()
                require(phase.all { it.isFinite() && it in 0f..1f }) { "VISUAL_PATH_PHASE_INVALID:$id" }
                val release = row.getJSONObject("releaseFrontProfile")
                val path = VisualEnergyPath(
                    streamId = id,
                    streamRole = row.getString("streamRole"),
                    entryAnchor = floatValues(row.getJSONArray("entryAnchor")),
                    exitAnchor = floatValues(row.getJSONArray("exitAnchor")),
                    targetAnchor = floatValues(row.getJSONArray("targetAnchor")),
                    centerlinePx = points,
                    widthProfilePx = width,
                    opacityProfile = opacity,
                    colorProfile = sampledColors,
                    depthOrder = row.getInt("depthOrder"),
                    phaseVisibility = phase,
                    releaseStartMs = release.getDouble("startMs").toFloat(),
                    releaseEndMs = release.getDouble("endMs").toFloat(),
                )
                require(path.entryAnchor.size == 2 && path.targetAnchor.size == 2 && path.exitAnchor.size == 2 &&
                    path.entryAnchor.all { it.isFinite() && it in 0f..CANVAS_SIZE } &&
                    path.targetAnchor.all { it.isFinite() && it in 0f..CANVAS_SIZE } &&
                    path.exitAnchor.all { it.isFinite() && it in 0f..CANVAS_SIZE } &&
                    path.releaseStartMs.isFinite() && path.releaseEndMs.isFinite() &&
                    path.releaseStartMs >= timelineStartMs && path.releaseEndMs > path.releaseStartMs &&
                    path.releaseEndMs <= timelineEndMs
                ) {
                    "VISUAL_PATH_ANCHOR_OR_RELEASE_INVALID:$id"
                }
                require(paths.put(id, path) == null) { "DUPLICATE_VISUAL_PATH_ID:$id" }
            }
            require(paths.size == EXPECTED_PATH_COUNT) { "VISUAL_PATH_COUNT:${paths.size}/$EXPECTED_PATH_COUNT" }

            val bindingDocument = json("source_path_bindings")
            val bindingRows = bindingDocument.getJSONArray("bindings")
            val bindings = LinkedHashMap<String, VisualSourcePathBinding>()
            for (index in 0 until bindingRows.length()) {
                val row = bindingRows.getJSONObject(index)
                val groupId = row.getString("sourceGroupId")
                val objectIds = stringValues(row.getJSONArray("sourceObjectIds"))
                val pathId = row.getString("pathId")
                require(paths.containsKey(pathId)) { "VISUAL_BINDING_PATH_UNKNOWN:$groupId:$pathId" }
                val releaseWindow = longValues(row.getJSONArray("releaseTimeWindowMs"))
                val travelWindow = longValues(row.getJSONArray("travelTimeWindowMs"))
                require(objectIds.isNotEmpty() && objectIds.distinct().size == objectIds.size) { "VISUAL_BINDING_OBJECT_IDENTITY_INVALID:$groupId" }
                require(releaseWindow.size == 2 && releaseWindow[0] >= timelineStartMs.toLong() &&
                    releaseWindow[1] >= releaseWindow[0] && releaseWindow[1] <= timelineEndMs.toLong()
                ) { "VISUAL_BINDING_RELEASE_WINDOW_INVALID:$groupId" }
                require(travelWindow.size == 2 && travelWindow[0] > 0 &&
                    travelWindow[1] >= travelWindow[0] && travelWindow[1] <= timelineEndMs.toLong()
                ) { "VISUAL_BINDING_TRAVEL_WINDOW_INVALID:$groupId" }
                val binding = VisualSourcePathBinding(
                    sourceGroupId = groupId,
                    sourceObjectIds = objectIds,
                    pathId = pathId,
                    releaseStartMs = releaseWindow[0].toFloat(),
                    releaseEndMs = releaseWindow[1].toFloat(),
                    travelStartMs = travelWindow[0].toFloat(),
                    travelEndMs = travelWindow[1].toFloat(),
                    allocationWeight = row.getDouble("allocationWeight").toFloat(),
                    glyphTargetRegion = row.getString("glyphTargetRegion"),
                )
                require(bindings.put(groupId, binding) == null) { "DUPLICATE_SOURCE_GROUP_BINDING:$groupId" }
            }
            require(bindings.size == EXPECTED_SOURCE_GROUP_COUNT && bindingDocument.getInt("groupCount") == EXPECTED_SOURCE_GROUP_COUNT) {
                "VISUAL_SOURCE_GROUP_BINDING_COUNT:${bindings.size}/$EXPECTED_SOURCE_GROUP_COUNT"
            }

            val objectDocument = json("object_dissolve_behavior")
            val objectRows = objectDocument.getJSONArray("objects")
            val behaviors = LinkedHashMap<String, VisualObjectBehavior>()
            for (index in 0 until objectRows.length()) {
                val row = objectRows.getJSONObject(index)
                val id = row.getString("objectId")
                val shapeRetention = AuthoredCurve.parse(
                    "$id:shapeRetention", row.getJSONObject("shapeRetentionCurve"),
                )
                val particleRelease = AuthoredCurve.parse(
                    "$id:particleRelease", row.getJSONObject("particleReleaseCurve"),
                )
                val behavior = VisualObjectBehavior(
                    objectId = id,
                    behaviorType = row.getString("behaviorType"),
                    sourceGroupId = row.getString("sourceGroupId"),
                    releaseStartMs = row.getDouble("releaseStartMs").toFloat(),
                    releaseEndMs = row.getDouble("releaseEndMs").toFloat(),
                    residualVisibility = row.getDouble("residualVisibility").toFloat(),
                    dissolveFrontDirection = row.getString("dissolveFrontDirection"),
                    shapeRetentionCurve = shapeRetention,
                    particleReleaseCurve = particleRelease,
                    maskType = row.getString("maskType"),
                    sourceMaskSha256 = row.getString("sourceMaskSha256"),
                )
                require(behavior.releaseStartMs.isFinite() && behavior.releaseEndMs.isFinite() &&
                    behavior.releaseStartMs >= timelineStartMs && behavior.releaseEndMs > behavior.releaseStartMs &&
                    behavior.releaseEndMs <= timelineEndMs
                ) { "OBJECT_RELEASE_WINDOW_INVALID:$id" }
                require(behavior.residualVisibility.isFinite() && behavior.residualVisibility in 0f..1f) {
                    "OBJECT_RESIDUAL_VISIBILITY_INVALID:$id"
                }
                require(behavior.dissolveFrontDirection in SUPPORTED_DISSOLVE_DIRECTIONS) {
                    "OBJECT_DISSOLVE_DIRECTION_INVALID:$id:${behavior.dissolveFrontDirection}"
                }
                require(behavior.maskType in setOf("CONTRIBUTION_MASK", "PROJECTED_COVERAGE_MASK", "RESIDENT_SEGMENT_MASK")) {
                    "OBJECT_MASK_TYPE_INVALID:$id:${behavior.maskType}"
                }
                require(behavior.sourceMaskSha256.matches(Regex("[0-9a-f]{64}"))) { "OBJECT_MASK_SHA_INVALID:$id" }
                require(behaviors.put(id, behavior) == null) { "DUPLICATE_OBJECT_BEHAVIOR:$id" }
            }
            require(behaviors.size == EXPECTED_OBJECT_COUNT) { "OBJECT_BEHAVIOR_COUNT:${behaviors.size}/$EXPECTED_OBJECT_COUNT" }
            require(behaviors.keys == behaviors.values.map { it.objectId }.toSet()) { "OBJECT_BEHAVIOR_IDENTITY_INVALID" }
            require(behaviors.values.all { behavior ->
                bindings[behavior.sourceGroupId]?.sourceObjectIds?.contains(behavior.objectId) == true
            }) { "OBJECT_BEHAVIOR_BINDING_IDENTITY_MISMATCH" }

            val strokeDocument = json("crucian_glyph_strokes")
            val formation = strokeDocument.getJSONObject("formation")
            val strokeRows = strokeDocument.getJSONArray("strokes")
            val strokes = ArrayList<VisualGlyphStroke>(strokeRows.length())
            for (index in 0 until strokeRows.length()) {
                val row = strokeRows.getJSONObject(index)
                val rawPoints = floatPairs(row.getJSONArray("centerline"))
                val rawWidths = floatValues(row.getJSONArray("widthProfilePx"))
                require(rawPoints.size >= 4 && rawPoints.size % 2 == 0 && rawWidths.size >= 2 &&
                    rawWidths.all { it.isFinite() && it > 0f }) {
                    "GLYPH_STROKE_GEOMETRY_INVALID:${row.optString("strokePathId")}"
                }
                val profileCount = maxOf(rawPoints.size / 2, rawWidths.size)
                val points = resamplePolyline(rawPoints, profileCount)
                val widths = resampleProfile(rawWidths, profileCount)
                strokes += VisualGlyphStroke(
                    id = row.getString("strokePathId"),
                    sourceCharacterRegion = row.getString("sourceCharacterRegion"),
                    centerlineScenePx = points,
                    widthProfilePx = widths,
                    formationOrder = row.getInt("formationOrder"),
                    sourceGeometricPathId = row.optString("sourceGeometricPathId"),
                    authoredCenterlinePointCount = rawPoints.size / 2,
                    startAnchor = floatValues(row.getJSONArray("startAnchor")),
                    endAnchor = floatValues(row.getJSONArray("endAnchor")),
                )
            }
            require(strokeDocument.getString("targetGlyph") == "鲫鱼" &&
                strokes.size == EXPECTED_GLYPH_STROKE_COUNT && strokes.map { it.formationOrder }.toSet() == (1..EXPECTED_GLYPH_STROKE_COUNT).toSet()) {
                "GLYPH_STROKE_COUNT:${strokes.size}/$EXPECTED_GLYPH_STROKE_COUNT"
            }

            val fields = LinkedHashMap<String, VisualMaterialField>()
            val requiredFields = setOf(
                "crucian_glyph_fill_mask", "crucian_glyph_sdf", "crucian_glyph_height_field",
                "crucian_glyph_normal_map", "crucian_glyph_bevel_field", "crucian_directional_highlight_mask",
                "crucian_gold_edge_profile", "crucian_volume_glow_profile",
            )
            for ((id, bytes) in bytesById) {
                if (id !in requiredFields) continue
                val row = checkNotNull(metadataById[id])
                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    ?: error("VISUAL_MATERIAL_DECODE_FAILED:$id")
                try {
                    val isNormal = id == "crucian_glyph_normal_map"
                    val channels = if (isNormal) 3 else 1
                    val pixels = IntArray(bitmap.width * bitmap.height)
                    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                    val samples = ByteArray(bitmap.width * bitmap.height * channels)
                    for (pixelIndex in pixels.indices) {
                        val pixel = pixels[pixelIndex]
                        val offset = pixelIndex * channels
                        if (isNormal) {
                            samples[offset] = ((pixel shr 16) and 0xff).toByte()
                            samples[offset + 1] = ((pixel shr 8) and 0xff).toByte()
                            samples[offset + 2] = (pixel and 0xff).toByte()
                        } else {
                            samples[offset] = ((pixel shr 16) and 0xff).toByte()
                        }
                    }
                    fields[id] = VisualMaterialField(
                        resourceId = id,
                        productionPath = row.getString("productionPath"),
                        sha256 = row.getString("productionSha256"),
                        width = bitmap.width,
                        height = bitmap.height,
                        channels = channels,
                        pixels = samples,
                    )
                } finally {
                    bitmap.recycle()
                }
            }
            require(fields.keys == requiredFields) { "VISUAL_MATERIAL_FIELD_SET_MISMATCH:${fields.keys}" }
            val fieldShapes = fields.values.map { it.width to it.height }.distinct()
            require(fieldShapes.size == 1) { "VISUAL_MATERIAL_FIELD_DIMENSIONS_MISMATCH:$fieldShapes" }

            val presetJson = json("crystal_material_preset")
            require(presetJson.optBoolean("parametersDoNotClaimPhysicalRecovery")) { "CRYSTAL_PRESET_PROVENANCE_MISSING" }
            val parameters = presetJson.getJSONObject("parameters")
            fun parameterFloat(name: String): Float = when (val value = parameters.getJSONObject(name).get("value")) {
                is JSONArray -> value.getDouble(0).toFloat()
                is Number -> value.toFloat()
                else -> error("CRYSTAL_PRESET_VALUE_TYPE_INVALID:$name")
            }
            val materialPreset = VisualCrystalMaterialPreset(
                profileId = presetJson.getString("profileId"),
                baseColor = srgbColor(parameters.getJSONObject("baseColor").getJSONArray("value")),
                crystalColor = srgbColor(parameters.getJSONObject("crystalColor").getJSONArray("value")),
                interiorOpacity = parameterFloat("interiorOpacity").coerceIn(0f, 1f),
                bevelWidth = parameterFloat("bevelWidth").coerceAtLeast(0.1f),
                highlightDirection = floatValues(parameters.getJSONObject("highlightDirection").getJSONArray("value")),
                highlightStrength = parameterFloat("highlightStrength").coerceIn(0f, 1f),
                refractionOffset = parameterFloat("refractionOffset").coerceAtLeast(0f),
                reflectionStrength = parameterFloat("reflectionStrength").coerceIn(0f, 1f),
                glowRadius = parameterFloat("glowRadius").coerceAtLeast(0f),
                glowStrength = parameterFloat("glowStrength").coerceIn(0f, 1f),
                edgeGoldWeight = parameterFloat("edgeGoldWeight").coerceIn(0f, 1f),
                luminanceLimit = parameterFloat("luminanceLimit").coerceIn(0.1f, 1f),
            )
            require(materialPreset.baseColor.size == 3 && materialPreset.crystalColor.size == 3 &&
                materialPreset.highlightDirection.size == 3 && materialPreset.highlightDirection.all { it.isFinite() }) {
                "CRYSTAL_PRESET_VECTOR_INVALID"
            }

            val resources = OrbGlyphVisualExecutionResources(
                manifestSha256 = sha256(manifestBytes),
                resourceVersion = version,
                keyframeMs = keyframes,
                productionHashesById = metadataById.mapValues { (_, row) -> row.getString("productionSha256") },
                pathsById = paths,
                bindingsByGroupId = bindings,
                objectBehaviorById = behaviors,
                crucianGlyphStrokes = strokes,
                crucianStrokeFormationStartMs = formation.getDouble("startMs").toFloat(),
                crucianStrokeFormationEndMs = formation.getDouble("endMs").toFloat(),
                materialFields = fields,
                materialPreset = materialPreset,
            )
            // V2.1 section 3–4: the loaded resources must satisfy the frozen six-frame semantics
            // that the production renderers rely on. This is a data-level gate; pixel fidelity is
            // still a real-GLES/DEVICE_RUNTIME_PENDING matter.
            val fidelity = V21VisualFidelityContract.evaluate(resources)
            require(fidelity.passed) { "V21_VISUAL_FIDELITY_CONTRACT_FAILED:${fidelity.failed}" }
            return resources
        }

        internal fun verifySha256(resourceId: String, bytes: ByteArray, expected: String) {
            require(expected.matches(Regex("[0-9a-f]{64}"))) { "VISUAL_RESOURCE_SHA_FORMAT_INVALID:$resourceId" }
            val actual = sha256(bytes)
            require(actual == expected) { "VISUAL_RESOURCE_SHA_MISMATCH:$resourceId:$actual" }
        }

        internal fun requireVersion(version: String) {
            require(version == EXPECTED_VERSION) { "VISUAL_RESOURCE_VERSION_MISMATCH:$version" }
        }

        internal fun requireTimeline(keyframes: LongArray) {
            require(keyframes.contentEquals(longArrayOf(0L, 320L, 960L, 1760L, 2560L, 3200L))) {
                "VISUAL_RESOURCE_TIMELINE_MISMATCH"
            }
        }

        private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

        private fun floatValues(array: JSONArray): FloatArray = FloatArray(array.length()) { array.getDouble(it).toFloat() }

        private fun srgbColor(array: JSONArray): FloatArray = FloatArray(array.length()) { index ->
            val value = array.getDouble(index).toFloat().coerceIn(0f, 1f)
            if (value <= 0.04045f) value / 12.92f else ((value + 0.055f) / 1.055f).pow(2.4f)
        }

        private fun floatPairs(array: JSONArray): FloatArray {
            val result = FloatArray(array.length() * 2)
            for (index in 0 until array.length()) {
                val pair = array.getJSONArray(index)
                require(pair.length() == 2)
                result[index * 2] = pair.getDouble(0).toFloat()
                result[index * 2 + 1] = pair.getDouble(1).toFloat()
            }
            return result
        }

        private fun resamplePolyline(points: FloatArray, outputCount: Int): FloatArray {
            require(points.size >= 4 && points.size % 2 == 0 && outputCount >= 2)
            val count = points.size / 2
            val cumulative = FloatArray(count)
            for (index in 1 until count) {
                val dx = points[index * 2] - points[(index - 1) * 2]
                val dy = points[index * 2 + 1] - points[(index - 1) * 2 + 1]
                cumulative[index] = cumulative[index - 1] + kotlin.math.hypot(dx, dy)
            }
            val length = cumulative.last()
            require(length > 0f) { "GLYPH_STROKE_POLYLINE_ZERO_LENGTH" }
            val output = FloatArray(outputCount * 2)
            for (sample in 0 until outputCount) {
                val distance = length * sample / (outputCount - 1)
                var right = cumulative.indexOfFirst { it >= distance }.let { if (it < 0) count - 1 else it }
                right = right.coerceIn(1, count - 1)
                val left = right - 1
                val segmentLength = (cumulative[right] - cumulative[left]).coerceAtLeast(0.0001f)
                val t = ((distance - cumulative[left]) / segmentLength).coerceIn(0f, 1f)
                output[sample * 2] = points[left * 2] + (points[right * 2] - points[left * 2]) * t
                output[sample * 2 + 1] = points[left * 2 + 1] + (points[right * 2 + 1] - points[left * 2 + 1]) * t
            }
            return output
        }

        private fun resampleProfile(values: FloatArray, outputCount: Int): FloatArray = FloatArray(outputCount) { index ->
            val t = index.toFloat() / (outputCount - 1).coerceAtLeast(1)
            val position = t * (values.size - 1)
            val first = position.toInt().coerceIn(0, values.lastIndex)
            val second = (first + 1).coerceAtMost(values.lastIndex)
            values[first] + (values[second] - values[first]) * (position - first)
        }

        private fun resampleInterleaved(values: FloatArray, outputCount: Int, channels: Int): FloatArray {
            require(values.size % channels == 0 && values.size >= channels && outputCount >= 2)
            val inputCount = values.size / channels
            return FloatArray(outputCount * channels).also { result ->
                for (outputIndex in 0 until outputCount) {
                    val position = outputIndex.toFloat() / (outputCount - 1) * (inputCount - 1)
                    val first = position.toInt().coerceIn(0, inputCount - 1)
                    val second = (first + 1).coerceAtMost(inputCount - 1)
                    val fraction = position - first
                    for (channel in 0 until channels) {
                        result[outputIndex * channels + channel] = values[first * channels + channel] +
                            (values[second * channels + channel] - values[first * channels + channel]) * fraction
                    }
                }
            }
        }

        private fun longValues(array: JSONArray): LongArray = LongArray(array.length()) { array.getLong(it) }

        private fun stringValues(array: JSONArray): List<String> = List(array.length()) { array.getString(it) }
    }
}

/** GPU-ready RG8 curve atlas: one row per object, R = shape retention, G = particle release. */
internal data class ObjectCurveLut(
    val width: Int,
    val height: Int,
    val rg8: ByteArray,
    val rowByObjectId: Map<String, Int>,
) {
    init {
        require(width > 0 && height > 0 && rg8.size == width * height * 2) { "OBJECT_CURVE_LUT_INVALID" }
    }

    fun retentionAt(row: Int, normalizedT: Float): Float = sample(row, normalizedT, 0)

    fun releaseAt(row: Int, normalizedT: Float): Float = sample(row, normalizedT, 1)

    private fun sample(row: Int, normalizedT: Float, channel: Int): Float {
        require(row in 0 until height) { "OBJECT_CURVE_ROW_OUT_OF_RANGE:$row" }
        val position = normalizedT.coerceIn(0f, 1f) * (width - 1)
        val first = position.toInt().coerceIn(0, width - 1)
        val second = (first + 1).coerceAtMost(width - 1)
        val fraction = position - first
        fun at(index: Int): Float = (rg8[(row * width + index) * 2 + channel].toInt() and 0xff) / 255f
        return at(first) + (at(second) - at(first)) * fraction
    }
}

internal data class VisualEnergyPath(    val streamId: String,
    val streamRole: String,
    val entryAnchor: FloatArray,
    val exitAnchor: FloatArray,
    val targetAnchor: FloatArray,
    /** Scene-pixel x/y pairs sampled from the authored centerline. */
    val centerlinePx: FloatArray,
    val widthProfilePx: FloatArray,
    val opacityProfile: FloatArray,
    /** Interleaved linearized R/G/B samples, one RGB triplet per centerline point. */
    val colorProfile: FloatArray,
    val depthOrder: Int,
    val phaseVisibility: FloatArray,
    val releaseStartMs: Float,
    val releaseEndMs: Float,
) {
    val sampleCount: Int get() = centerlinePx.size / 2

    fun samplePoint(normalizedT: Float, output: FloatArray = FloatArray(2)): FloatArray {
        require(output.size >= 2)
        val indexF = normalizedT.coerceIn(0f, 1f) * (sampleCount - 1)
        val first = indexF.toInt().coerceIn(0, sampleCount - 1)
        val second = (first + 1).coerceAtMost(sampleCount - 1)
        val fraction = indexF - first
        output[0] = centerlinePx[first * 2] + (centerlinePx[second * 2] - centerlinePx[first * 2]) * fraction
        output[1] = centerlinePx[first * 2 + 1] + (centerlinePx[second * 2 + 1] - centerlinePx[first * 2 + 1]) * fraction
        return output
    }

    fun sampleWidth(normalizedT: Float): Float = sampleProfile(widthProfilePx, normalizedT)
    fun sampleOpacity(normalizedT: Float): Float = sampleProfile(opacityProfile, normalizedT)

    private fun sampleProfile(values: FloatArray, normalizedT: Float): Float {
        val indexF = normalizedT.coerceIn(0f, 1f) * (values.size - 1)
        val first = indexF.toInt().coerceIn(0, values.lastIndex)
        val second = (first + 1).coerceAtMost(values.lastIndex)
        return values[first] + (values[second] - values[first]) * (indexF - first)
    }

    fun phaseOpacityAt(elapsedMs: Float): Float {
        val keys = floatArrayOf(0f, 320f, 960f, 1760f, 2560f, 3200f)
        if (elapsedMs <= keys.first()) return phaseVisibility.first()
        if (elapsedMs >= keys.last()) return phaseVisibility.last()
        for (index in 0 until keys.lastIndex) {
            if (elapsedMs <= keys[index + 1]) {
                val t = (elapsedMs - keys[index]) / (keys[index + 1] - keys[index])
                return phaseVisibility[index] + (phaseVisibility[index + 1] - phaseVisibility[index]) * t
            }
        }
        return phaseVisibility.last()
    }
}

internal data class VisualSourcePathBinding(
    val sourceGroupId: String,
    val sourceObjectIds: List<String>,
    val pathId: String,
    val releaseStartMs: Float,
    val releaseEndMs: Float,
    val travelStartMs: Float,
    val travelEndMs: Float,
    val allocationWeight: Float,
    val glyphTargetRegion: String,
)

internal data class VisualObjectBehavior(
    val objectId: String,
    val behaviorType: String,
    val sourceGroupId: String,
    val releaseStartMs: Float,
    val releaseEndMs: Float,
    val residualVisibility: Float,
    val dissolveFrontDirection: String,
    /** Authored silhouette retention: 1.0 keeps the original outline, 0.0 has fully released. */
    val shapeRetentionCurve: AuthoredCurve,
    /** Authored liquid release front travel across the object's local normalized space. */
    val particleReleaseCurve: AuthoredCurve,
    val maskType: String,
    val sourceMaskSha256: String,
) {
    /** Local normalized time for an absolute timestamp inside this object's authored window. */
    fun localTimeAt(elapsedMs: Float): Float {
        val span = (releaseEndMs - releaseStartMs).coerceAtLeast(1f)
        return ((elapsedMs - releaseStartMs) / span).coerceIn(0f, 1f)
    }
}

internal data class VisualGlyphStroke(
    val id: String,
    val sourceCharacterRegion: String,
    /** Arc-length resampled centreline in 1254px scene space (x/y pairs). */
    val centerlineScenePx: FloatArray,
    val widthProfilePx: FloatArray,
    val formationOrder: Int,
    /** Authored geometric source chain id from `GLYPH_STROKES.json`. */
    val sourceGeometricPathId: String = "",
    /** Point count before resampling; <= 2 marks a stroke that needs controlled expansion. */
    val authoredCenterlinePointCount: Int = 0,
    val startAnchor: FloatArray = FloatArray(0),
    val endAnchor: FloatArray = FloatArray(0),
)

internal data class VisualMaterialField(
    val resourceId: String,
    val productionPath: String,
    val sha256: String,
    val width: Int,
    val height: Int,
    val channels: Int,
    val pixels: ByteArray,
)

internal data class VisualCrystalMaterialPreset(
    val profileId: String,
    val baseColor: FloatArray,
    val crystalColor: FloatArray,
    val interiorOpacity: Float,
    val bevelWidth: Float,
    val highlightDirection: FloatArray,
    val highlightStrength: Float,
    val refractionOffset: Float,
    val reflectionStrength: Float,
    val glowRadius: Float,
    val glowStrength: Float,
    val edgeGoldWeight: Float,
    val luminanceLimit: Float,
) {
    fun parametersAreBounded(): Boolean =
        profileId.isNotBlank() && baseColor.size == 3 && crystalColor.size == 3 && highlightDirection.size == 3 &&
            (baseColor + crystalColor + highlightDirection).all(Float::isFinite) &&
            baseColor.all { it in 0f..1f } && crystalColor.all { it in 0f..1f } &&
            highlightDirection.all { it in -1f..1f } && highlightDirection.any { it != 0f } &&
            interiorOpacity.isFinite() && interiorOpacity in 0f..1f &&
            bevelWidth.isFinite() && bevelWidth in 0f..64f &&
            highlightStrength.isFinite() && highlightStrength in 0f..1f &&
            refractionOffset.isFinite() && refractionOffset in 0f..32f &&
            reflectionStrength.isFinite() && reflectionStrength in 0f..1f &&
            glowRadius.isFinite() && glowRadius in 0f..256f &&
            glowStrength.isFinite() && glowStrength in 0f..1f &&
            edgeGoldWeight.isFinite() && edgeGoldWeight in 0f..1f &&
            luminanceLimit.isFinite() && luminanceLimit in 0.1f..1f
}
