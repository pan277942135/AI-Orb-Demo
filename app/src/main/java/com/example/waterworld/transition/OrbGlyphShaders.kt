package com.example.waterworld.transition

import android.opengl.GLES30
import com.example.waterworld.WaterWorldProgram
import com.example.waterworld.WaterWorldShaders

/** GLES 3 transition programs for directional mask dissolve, authored ribbons, and layered Chinese glyphs. */
internal object OrbGlyphShaders {
    val OBJECT_DISSOLVE_STENCIL_FRAGMENT = """#version 300 es
        precision highp float;
        precision highp int;
        uniform sampler2D uMaskAtlas;
        uniform sampler2D uCurveLut;
        uniform vec2 uCanvasSize;
        uniform vec2 uAtlasSize;
        uniform vec4 uSourceBounds;
        uniform vec4 uAtlasRect;
        uniform float uProgress;
        uniform float uCurveRow;
        uniform uint uSeed;
        uniform vec2 uFrontDirection;
        uniform float uResidualVisibility;
        out vec4 fragColor;
        uint stableHash(uvec2 pixel, uint seed) {
            uint value = pixel.x * 0x9e3779b9u + pixel.y * 0x85ebca6bu + seed;
            value ^= value >> 16;
            value *= 0x85ebca6bu;
            value ^= value >> 13;
            value *= 0xc2b2ae35u;
            value ^= value >> 16;
            return value;
        }
        void main() {
            vec2 canvasPixel = vec2(floor(gl_FragCoord.x), floor(uCanvasSize.y - gl_FragCoord.y));
            if (canvasPixel.x < uSourceBounds.x || canvasPixel.y < uSourceBounds.y ||
                canvasPixel.x >= uSourceBounds.z || canvasPixel.y >= uSourceBounds.w) discard;
            vec2 localPixel = canvasPixel - uSourceBounds.xy;
            vec2 atlasUv = (uAtlasRect.xy + localPixel + vec2(0.5)) / uAtlasSize;
            float coverage = texture(uMaskAtlas, atlasUv).r;
            if (coverage <= 0.0) discard;
            vec2 localUv = (localPixel + vec2(0.5)) / max(uSourceBounds.zw - uSourceBounds.xy, vec2(1.0));
            vec2 direction = normalize(uFrontDirection);
            float projectionRange = max(0.5 * (abs(direction.x) + abs(direction.y)), 0.001);
            float projectedFront = dot(localUv - vec2(0.5), direction) / (2.0 * projectionRange) + 0.5;
            float localT = clamp(uProgress, 0.0, 1.0);
            // Authored per-object curves: R = shape retention, G = particle release.
            vec2 curve = texture(uCurveLut, vec2(localT, uCurveRow)).rg;
            float shapeRetention = curve.r;
            float releaseFront = curve.g;
            float residual = clamp(uResidualVisibility, 0.0, 1.0);
            float front = releaseFront * (1.0 - residual);
            // A high shape retention keeps a crisp silhouette; as retention drops the edge tears open
            // into liquid fragments instead of wiping linearly.
            float tear = mix(0.085, 0.004, clamp(shapeRetention, 0.0, 1.0));
            uvec2 pixel = uvec2(canvasPixel);
            float edgeNoise = (float(stableHash(pixel, uSeed) >> 8) * (1.0 / 16777216.0) - 0.5) * tear;
            float retention = smoothstep(front - 0.010 + edgeNoise, front + 0.018 + edgeNoise, projectedFront);
            // The authored residual silhouette fraction is never fully released.
            if (retention <= 0.001 && residual > 0.0 && projectedFront >= 1.0 - residual) retention = 1.0;
            if (retention <= 0.001) discard;
            fragColor = vec4(0.0);
        }
    """.trimIndent()

    val PARTICLE_VERTEX = """#version 300 es
        precision highp float;
        layout(location = 0) in vec2 aSourcePosition;
        layout(location = 1) in vec2 aStrokeUv;
        layout(location = 2) in vec2 aFillUv;
        layout(location = 3) in vec2 aControlA;
        layout(location = 4) in vec2 aControlB;
        layout(location = 5) in vec4 aTimingWidth;
        layout(location = 6) in vec4 aMaterial;
        layout(location = 7) in vec2 aVolume;
        uniform vec2 uCanvas;
        uniform vec4 uTargetRect;
        uniform float uElapsedMs;
        uniform float uGlyphFillProgress;
        uniform float uPointAlpha;
        out vec3 vColor;
        out float vAlpha;
        out float vSeed;
        out float vDensity;
        out float vArrival;
        vec2 cubicBezier(vec2 p0, vec2 p1, vec2 p2, vec2 p3, float t) {
            float u = 1.0 - t;
            return u*u*u*p0 + 3.0*u*u*t*p1 + 3.0*u*t*t*p2 + t*t*t*p3;
        }
        void main() {
            vec2 targetUv = mix(aStrokeUv, aFillUv, clamp(uGlyphFillProgress, 0.0, 1.0));
            vec2 targetPx = mix(uTargetRect.xy, uTargetRect.zw, targetUv);
            float travel = clamp((uElapsedMs - aTimingWidth.y) / max(aTimingWidth.z, 1.0), 0.0, 1.0);
            vec2 posPx = cubicBezier(aSourcePosition, aControlA, aControlB, targetPx, travel);
            vec2 direction = targetPx - aSourcePosition;
            vec2 tangent = direction / max(length(direction), 0.001);
            vec2 normal = vec2(-tangent.y, tangent.x);
            float zWobble = sin(aVolume.x * 6.2831853 + aTimingWidth.x * 17.0) * aVolume.y * 2.5;
            float arc = sin(travel * 3.14159265) * (2.0 + 8.0 * fract(aTimingWidth.x * 7.13));
            posPx += normal * (arc + zWobble);
            gl_Position = vec4(posPx.x / uCanvas.x * 2.0 - 1.0, 1.0 - posPx.y / uCanvas.y * 2.0, 0.0, 1.0);
            gl_PointSize = clamp(2.1 + aTimingWidth.w + aVolume.y * 1.8, 2.0, 7.0);
            float released = smoothstep(aTimingWidth.y, aTimingWidth.y + 160.0, uElapsedMs);
            float terminalFade = 1.0 - smoothstep(2910.0, 3200.0, uElapsedMs);
            vAlpha = released * terminalFade * aMaterial.x * uPointAlpha;
            vColor = aMaterial.yzw;
            vSeed = aTimingWidth.x;
            vDensity = aVolume.y;
            vArrival = travel;
        }
    """.trimIndent()

    val PARTICLE_FRAGMENT = """#version 300 es
        precision highp float;
        in vec3 vColor;
        in float vAlpha;
        in float vSeed;
        in float vDensity;
        in float vArrival;
        out vec4 fragColor;
        void main() {
            if (vAlpha <= 0.001) discard;
            vec2 pc = gl_PointCoord * 2.0 - 1.0;
            float radiusSquared = dot(pc, pc);
            if (radiusSquared > 1.0) discard;
            float glow = exp(-radiusSquared * 2.8);
            vec3 arrivalColor = mix(vColor, vec3(0.54, 0.91, 0.87), vArrival * 0.45);
            vec3 depthColor = mix(vec3(0.16, 0.48, 0.70), vec3(0.88, 0.68, 0.28), fract(vSeed * 11.3));
            vec3 color = mix(arrivalColor, depthColor, vDensity * 0.24);
            float alpha = clamp(glow * vAlpha * (0.84 + 0.16 * fract(vSeed * 17.1)), 0.0, 1.0);
            fragColor = vec4(color * (1.0 + vDensity * 0.5), alpha);
        }
    """.trimIndent()

    val ENERGY_STREAM_VERTEX = """#version 300 es
        precision highp float;
        layout(location = 0) in vec3 aPosition;
        layout(location = 1) in vec3 aTangent;
        layout(location = 2) in vec3 aNormal;
        layout(location = 3) in vec2 aUv;
        layout(location = 4) in float aWidth;
        layout(location = 5) in float aAlpha;
        layout(location = 6) in vec3 aColor;
        layout(location = 7) in float aDepthLayer;
        layout(location = 8) in float aPhase;
        uniform vec2 uCanvas;
        uniform float uElapsedMs;
        uniform float uFrontStartMs;
        uniform float uFrontEndMs;
        uniform float uDepthRange;
        uniform float uDepthLayer;
        uniform int uRenderMode;
        uniform vec2 uShellCenter;
        uniform float uShellRadius;
        uniform float uShellProgress;
        uniform float uShellOpacity;
        uniform vec2 uShellBridgeOffset;
        out float vPathT;
        out float vFlowFront;
        out float vSide;
        out float vProfileOpacity;
        out vec3 vColor;
        out vec3 vNormal;
        out float vDepth;
        out float vWidth;
        out vec2 vShellLocal;
        out vec2 vScreenUv;
        out float vShellOpacity;
        out vec3 vShellNormal;
        flat out int vRenderMode;
        void main() {
            vRenderMode = uRenderMode;
            if (uRenderMode == 1) {
                vec2 local = aPosition.xy;
                float angle = atan(local.y, local.x);
                float time = uElapsedMs / 1000.0;
                float localRadius = clamp(length(local), 0.0, 1.0);
                float surfaceWave = sin(angle * 3.0 + time * 2.15) * 0.072 +
                    sin(angle * 7.0 - time * 1.55) * 0.024 +
                    sin(localRadius * 17.0 - time * 5.0) * 0.018;
                float radial = 1.0 + uShellProgress * surfaceWave;
                vec2 shaped = local * radial;
                shaped.x *= 1.0 + uShellProgress * 0.46;
                shaped.y *= 1.0 - uShellProgress * 0.28;
                float dome = clamp(aPosition.z, 0.0, 1.0);
                float peelBand = smoothstep(0.42, 0.98, localRadius) * uShellProgress;
                vec2 tangent = normalize(vec2(-local.y, local.x) + vec2(0.00001));
                shaped += tangent * sin(localRadius * 8.0 + time * 2.4) * peelBand * 0.045;
                float depth = dome * mix(0.38, 0.105, uShellProgress) +
                    sin(angle * 4.0 + time * 2.8) * uShellProgress * 0.055 * localRadius +
                    peelBand * (0.12 + 0.04 * sin(time * 3.0 + angle * 2.0));
                vec2 screenPx = uShellCenter + shaped * uShellRadius;
                screenPx.y -= depth * uShellRadius * 0.14;
                gl_Position = vec4(
                    screenPx.x / uCanvas.x * 2.0 - 1.0,
                    1.0 - screenPx.y / uCanvas.y * 2.0,
                    0.0,
                    1.0
                );
                vShellLocal = local;
                vScreenUv = screenPx / uCanvas;
                vShellOpacity = uShellOpacity;
                vShellNormal = normalize(vec3(local.x, local.y, dome + 0.08));
                vPathT = 0.0;
                vFlowFront = 0.0;
                vSide = 0.0;
                vProfileOpacity = 0.0;
                vColor = vec3(0.0);
                vNormal = vShellNormal;
                vDepth = 0.0;
                vWidth = 0.0;
                return;
            }
            float time = uElapsedMs / 1000.0;
            vec3 binormal = normalize(cross(aNormal, aTangent) + vec3(0.00001, 0.00001, 0.00001));
            // Spatial motion: the spine breathes in depth and twists laterally along the ribbon,
            // so the stream occupies a real 3D volume instead of a flat z = 0 quad strip.
            vec3 pos = aPosition;
            // The first ring is attached to the live Orb seam. The per-attempt bridge vector is
            // zero for non-fish streams and tapers continuously to the unchanged glyph endpoint.
            float sourceWeight = 1.0 - clamp(aUv.y, 0.0, 1.0);
            sourceWeight *= sourceWeight;
            pos.xy += uShellBridgeOffset * sourceWeight;
            float membraneFlare = (1.0 - smoothstep(0.0, 0.14, aUv.y)) * length(uShellBridgeOffset) * 0.018;
            pos += aNormal * membraneFlare;
            pos.z += sin(aPhase * 6.2831853 + time * 2.7 + aUv.y * 9.0) * 1.6 + uDepthLayer * 2.0;
            pos += binormal * sin(time * 1.9 + aPhase * 12.566 + aUv.y * 4.0) * 0.9;
            float depth = clamp((pos.z + uDepthLayer * 4.0) / max(uDepthRange * 8.0, 1.0), 0.0, 1.0);
            gl_Position = vec4(
                pos.x / uCanvas.x * 2.0 - 1.0,
                1.0 - pos.y / uCanvas.y * 2.0,
                depth * 2.0 - 1.0,
                1.0
            );
            vPathT = aUv.y;
            vFlowFront = clamp((uElapsedMs - uFrontStartMs) / max(uFrontEndMs - uFrontStartMs, 1.0), 0.0, 1.0);
            vSide = aUv.x * 2.0 - 1.0;
            vProfileOpacity = aAlpha;
            vColor = aColor;
            vNormal = normalize(aNormal + vec3(0.0, 0.0, 0.35));
            vDepth = depth;
            vWidth = aWidth;
        }
    """.trimIndent()

    val ENERGY_STREAM_FRAGMENT = """#version 300 es
        precision highp float;
        in float vPathT;
        in float vFlowFront;
        in float vSide;
        in float vProfileOpacity;
        in vec3 vColor;
        in vec3 vNormal;
        in float vDepth;
        in float vWidth;
        in vec2 vShellLocal;
        in vec2 vScreenUv;
        in float vShellOpacity;
        in vec3 vShellNormal;
        flat in int vRenderMode;
        uniform float uElapsedMs;
        uniform float uShellProgress;
        uniform float uPhaseOpacity;
        uniform float uFlowOpacity;
        uniform sampler2D uEnvironmentTex;
        out vec4 fragColor;
        void main() {
            if (vRenderMode == 1) {
                float radius = length(vShellLocal);
                if (radius > 1.0 || vShellOpacity <= 0.001) discard;
                float shellAngle = atan(vShellLocal.y, vShellLocal.x);
                // The four authored fish paths meet the Orb on its left perimeter. Open that
                // seam so the first water rings share the membrane boundary instead of pointing
                // away from it as the previous right-facing slit did.
                float seamCenter = 3.34;
                float openingHalfAngle = uShellProgress * 0.98;
                float openingDistance = abs(atan(sin(shellAngle - seamCenter), cos(shellAngle - seamCenter)));
                if (uShellProgress > 0.08 && radius > 0.28 && openingDistance < openingHalfAngle) discard;
                vec3 normal = normalize(vShellNormal);
                float edge = smoothstep(0.58, 1.0, radius);
                float fresnel = pow(1.0 - clamp(normal.z, 0.0, 1.0), 2.2);
                vec2 refraction = normal.xy * (0.0025 + 0.007 * uShellProgress);
                vec3 environment = texture(uEnvironmentTex, clamp(vScreenUv + refraction, vec2(0.0), vec2(1.0))).rgb;
                vec3 lightDirection = normalize(vec3(-0.38, -0.52, 0.76));
                float specular = pow(max(dot(normal, lightDirection), 0.0), 24.0);
                float caustic = 0.5 + 0.5 * sin(vShellLocal.x * 17.0 + vShellLocal.y * 13.0 + uElapsedMs * 0.004);
                vec3 water = mix(vec3(0.012, 0.11, 0.16), vec3(0.02, 0.43, 0.54),
                    clamp(0.24 + fresnel * 0.58 + caustic * 0.12, 0.0, 1.0));
                vec3 color = mix(water, environment, 0.18 + fresnel * 0.22);
                color += vec3(0.34, 0.78, 0.88) * specular * 0.52;
                float goldGlint = edge * specular * 0.10;
                color += vec3(0.82, 0.56, 0.20) * goldGlint;
                float alpha = vShellOpacity * (0.16 + edge * 0.26 + fresnel * 0.24 + specular * 0.20);
                fragColor = vec4(color, clamp(alpha, 0.0, 0.74));
                return;
            }
            float behindFront = smoothstep(vPathT - 0.008, vPathT + 0.018, vFlowFront);
            float front = exp(-abs(vPathT - vFlowFront) * 44.0);
            float edge = 1.0;
            float lambert = clamp(dot(normalize(vNormal), normalize(vec3(-0.35, -0.55, 0.75))), 0.0, 1.0);
            float fresnel = pow(1.0 - abs(dot(normalize(vNormal), vec3(0.0, 0.0, 1.0))), 2.0);
            float specular = pow(lambert, 22.0) + fresnel * 0.12;
            float depthFade = mix(0.78, 1.12, vDepth);
            float alpha = behindFront * (0.46 + front * 0.40) * edge * vProfileOpacity * uFlowOpacity * uPhaseOpacity;
            alpha *= (0.80 + fresnel * 0.20) * depthFade;
            if (alpha <= 0.002) discard;
            vec3 color = mix(vColor, vec3(0.82, 0.98, 0.95), front * 0.26);
            color *= 0.82 + lambert * 0.34;
            color += vec3(0.42, 0.86, 0.92) * specular * 0.35;
            color += vec3(0.42, 0.86, 0.92) * fresnel * 0.18;
            fragColor = vec4(color * (0.92 + front * 0.28), alpha);
        }
    """.trimIndent()

    val STROKE_CRYSTAL_VERTEX = """#version 300 es
        precision highp float;
        layout(location = 0) in vec3 aPosition;
        layout(location = 1) in vec3 aNormal;
        layout(location = 2) in vec2 aUv;
        layout(location = 3) in float aAlongT;
        layout(location = 4) in float aWidth;
        layout(location = 5) in float aSide;
        layout(location = 6) in float aFormationOrder;
        uniform vec2 uCanvas;
        out vec2 vCanvasUv;
        out float vAlongT;
        out float vSide;
        out float vWidth;
        out float vFormationOrder;
        out vec3 vGeometryNormal;
        void main() {
            // A shallow off-axis camera exposes the tube side wall while preserving the authored
            // 2D calligraphy silhouette and target alignment.
            float screenY = aPosition.y + aPosition.z * 0.18;
            gl_Position = vec4(
                aPosition.x / uCanvas.x * 2.0 - 1.0,
                1.0 - screenY / uCanvas.y * 2.0,
                clamp(-aPosition.z / 120.0, -0.3, 0.3),
                1.0
            );
            vCanvasUv = aUv;
            vAlongT = aAlongT;
            vSide = aSide;
            vWidth = aWidth;
            vFormationOrder = aFormationOrder;
            vGeometryNormal = normalize(aNormal);
        }
    """.trimIndent()

    val STROKE_CRYSTAL_FRAGMENT = """#version 300 es
        precision highp float;
        in vec2 vCanvasUv;
        in float vAlongT;
        in float vSide;
        in float vWidth;
        in float vFormationOrder;
        in vec3 vGeometryNormal;
        uniform sampler2D uMaterialFillTex;
        uniform sampler2D uMaterialSdfTex;
        uniform sampler2D uMaterialHeightTex;
        uniform sampler2D uMaterialNormalTex;
        uniform sampler2D uMaterialBevelTex;
        uniform sampler2D uDirectionalHighlightTex;
        uniform sampler2D uGoldEdgeTex;
        uniform sampler2D uVolumeGlowTex;
        uniform sampler2D uEnvironmentTex;
        uniform vec2 uCanvas;
        uniform vec4 uTargetRect;
        uniform float uStrokeProgress;
        uniform float uCrystalProgress;
        uniform float uStrokeOpacity;
        uniform vec3 uMaterialBaseColor;
        uniform vec3 uCrystalColor;
        uniform vec4 uMaterialTuning;
        uniform vec4 uAccentTuning;
        uniform vec3 uHighlightDirection;
        out vec4 fragColor;
        void main() {
            if (uStrokeOpacity <= 0.001) discard;
            // Progressive formation: the stroke is drawn from its authored start anchor inward and
            // never retracts once formed (progress is clamped to 1 by the renderer).
            float revealEdge = smoothstep(uStrokeProgress - 0.02, uStrokeProgress + 0.02, vAlongT);
            if (revealEdge >= 0.999) discard;
            float edge = 1.0;
            vec2 px = vCanvasUv * uCanvas;
            vec2 rectSize = max(uTargetRect.zw - uTargetRect.xy, vec2(1.0));
            vec2 uv = (px - uTargetRect.xy) / rectSize;
            if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) discard;
            float materialFill = texture(uMaterialFillTex, uv).r;
            float authoredSdf = (texture(uMaterialSdfTex, uv).r - 0.5) * 32.0;
            float heightField = texture(uMaterialHeightTex, uv).r;
            vec3 mappedNormal = texture(uMaterialNormalTex, uv).rgb * 2.0 - 1.0;
            mappedNormal.xy *= 0.72;
            vec3 normal = normalize(mappedNormal * 0.62 + vGeometryNormal * 0.88);
            float bevelField = texture(uMaterialBevelTex, uv).r;
            float directionalField = texture(uDirectionalHighlightTex, uv).r;
            float goldField = texture(uGoldEdgeTex, uv).r;
            float glowField = texture(uVolumeGlowTex, uv).r;
            float authoredEdge = 1.0 - smoothstep(0.45, 3.2, abs(authoredSdf));
            float bevel = bevelField * (1.0 - smoothstep(uMaterialTuning.y, uMaterialTuning.y + 3.0, abs(authoredSdf)));
            vec3 lightDirection = normalize(uHighlightDirection);
            float nDotL = max(dot(normal, lightDirection), 0.0);
            float specular = pow(max(dot(normal, normalize(lightDirection + vec3(0.0, 0.0, 1.0))), 0.0), 18.0);
            vec2 refractionOffset = normal.xy * (uMaterialTuning.w / max(uCanvas, vec2(1.0)));
            vec3 environment = texture(uEnvironmentTex, clamp(vCanvasUv + refractionOffset, vec2(0.0), vec2(1.0))).rgb;
            vec3 interior = mix(uMaterialBaseColor, uCrystalColor, clamp(heightField * 0.72 + nDotL * 0.24, 0.0, 1.0));
            interior = mix(interior, environment, clamp(uAccentTuning.x * 0.30 * uMaterialTuning.x, 0.0, 0.38));
            // Real stroke geometry: thickness comes from the authored width profile, so the body is
            // shaded as a solid crystal volume rather than a single outline.
            float body = clamp(vWidth / 18.0, 0.15, 1.0);
            interior *= mix(0.78, 1.0, materialFill) * mix(0.82, 1.08, body);
            interior *= mix(0.62, 1.0, abs(vGeometryNormal.z));
            // The authored tube coordinate distinguishes its broad faces from the narrow side
            // walls. Darkening the wall gives the stroke body readable thickness without adding
            // an outline or substituting a flat full-glyph layer.
            float sideFace = 1.0 - smoothstep(0.86, 1.0, abs(vSide));
            interior *= mix(0.68, 1.0, sideFace);
            interior += vec3(0.35, 0.86, 0.96) * (specular * uMaterialTuning.z + directionalField * authoredEdge * 0.22);
            interior += vec3(0.68, 0.88, 0.92) * bevel * uMaterialTuning.z * 0.22;
            interior = mix(interior, vec3(0.88, 0.59, 0.24), clamp(goldField * uAccentTuning.z, 0.0, 0.55));
            interior += vec3(0.04, 0.35, 0.43) * glowField * uAccentTuning.y * 0.28;
            float luminance = dot(interior, vec3(0.2126, 0.7152, 0.0722));
            vec3 color = interior * min(1.0, uAccentTuning.w / max(luminance, 0.001));
            float alpha = clamp(edge * uStrokeOpacity * mix(0.72, 1.0, uCrystalProgress), 0.0, 1.0);
            alpha *= 1.0 - revealEdge * 0.92;
            fragColor = vec4(color, alpha);
        }
    """.trimIndent()

    val FINAL_GLYPH_FRAGMENT = """#version 300 es
        precision highp float;
        in vec2 vUv;
        uniform sampler2D uGlyphTex;
        uniform sampler2D uSdfTex;
        uniform sampler2D uStrokeProgressTex;
        uniform sampler2D uMaterialFillTex;
        uniform sampler2D uMaterialSdfTex;
        uniform sampler2D uMaterialHeightTex;
        uniform sampler2D uMaterialNormalTex;
        uniform sampler2D uMaterialBevelTex;
        uniform sampler2D uDirectionalHighlightTex;
        uniform sampler2D uGoldEdgeTex;
        uniform sampler2D uVolumeGlowTex;
        uniform sampler2D uEnvironmentTex;
        uniform vec2 uCanvas;
        uniform vec4 uTargetRect;
        uniform float uGlyphOpacity;
        uniform float uCrystalProgress;
        uniform float uStrokeRevealProgress;
        uniform float uStrokePhaseOpacity;
        uniform int uStrokeEnabled;
        uniform int uMaterialEnabled;
        uniform vec3 uMaterialBaseColor;
        uniform vec3 uCrystalColor;
        uniform vec4 uMaterialTuning;
        uniform vec4 uAccentTuning;
        uniform vec3 uHighlightDirection;
        uniform float uGlowRadius;
        out vec4 fragColor;
        void main() {
            if (uGlyphOpacity <= 0.001) discard;
            vec2 px = vUv * uCanvas;
            vec2 rectSize = max(uTargetRect.zw - uTargetRect.xy, vec2(1.0));
            vec2 uv = (px - uTargetRect.xy) / rectSize;
            if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) discard;
            float alphaMask = texture(uGlyphTex, uv).a;
            float signedDistance = (texture(uSdfTex, uv).r - 0.5) * 32.0;
            float edgeAA = max(fwidth(signedDistance), 0.7);
            float fill = smoothstep(-edgeAA, edgeAA, signedDistance) * alphaMask;
            float glowField = texture(uVolumeGlowTex, uv).r;
            if (uStrokeEnabled != 0) {
                float strokeProgress = texture(uStrokeProgressTex, uv).r;
                float strokeAA = max(fwidth(strokeProgress), 0.003);
                fill *= smoothstep(strokeProgress - strokeAA, strokeProgress + strokeAA, uStrokeRevealProgress);
            }
            float haloSupport = (uMaterialEnabled != 0) ? glowField * uAccentTuning.y * clamp(uGlowRadius / 18.0, 0.5, 1.5) * 0.24 : 0.0;
            if (fill <= 0.002 && haloSupport <= 0.002) discard;
            float crystalFill = smoothstep(0.15, 0.9, uCrystalProgress);
            vec3 color;
            if (uMaterialEnabled != 0) {
                float materialFill = texture(uMaterialFillTex, uv).r;
                float authoredSdf = (texture(uMaterialSdfTex, uv).r - 0.5) * 32.0;
                float heightField = texture(uMaterialHeightTex, uv).r;
                vec3 mappedNormal = texture(uMaterialNormalTex, uv).rgb * 2.0 - 1.0;
                mappedNormal.xy *= 0.72;
                vec3 normal = normalize(mappedNormal);
                float bevelField = texture(uMaterialBevelTex, uv).r;
                float directionalField = texture(uDirectionalHighlightTex, uv).r;
                float goldField = texture(uGoldEdgeTex, uv).r;
                float authoredEdge = 1.0 - smoothstep(0.45, 3.2, abs(authoredSdf));
                float bevel = bevelField * (1.0 - smoothstep(uMaterialTuning.y, uMaterialTuning.y + 3.0, abs(signedDistance)));
                vec3 lightDirection = normalize(uHighlightDirection);
                float nDotL = max(dot(normal, lightDirection), 0.0);
                float specular = pow(max(dot(normal, normalize(lightDirection + vec3(0.0, 0.0, 1.0))), 0.0), 18.0);
                vec2 refractionOffset = normal.xy * (uMaterialTuning.w / max(uCanvas, vec2(1.0)));
                vec3 environment = texture(uEnvironmentTex, clamp(vUv + refractionOffset, vec2(0.0), vec2(1.0))).rgb;
                vec3 interior = mix(uMaterialBaseColor, uCrystalColor, clamp(heightField * 0.72 + nDotL * 0.24, 0.0, 1.0));
                interior = mix(interior, environment, clamp(uAccentTuning.x * 0.30 * uMaterialTuning.x, 0.0, 0.38));
                interior *= mix(0.76, 1.0, materialFill);
                interior += vec3(0.35, 0.86, 0.96) * (specular * uMaterialTuning.z + directionalField * authoredEdge * 0.22);
                interior += vec3(0.68, 0.88, 0.92) * bevel * uMaterialTuning.z * 0.22;
                interior = mix(interior, vec3(0.88, 0.59, 0.24), clamp(goldField * uAccentTuning.z, 0.0, 0.55));
                interior += vec3(0.04, 0.35, 0.43) * glowField * uAccentTuning.y * 0.28;
                float luminance = dot(interior, vec3(0.2126, 0.7152, 0.0722));
                color = interior * min(1.0, uAccentTuning.w / max(luminance, 0.001));
            } else {
                float innerCrystal = smoothstep(0.4, 3.0, signedDistance) * crystalFill;
                float whiteRefraction = (1.0 - smoothstep(0.2, 2.2, abs(signedDistance - 1.2))) * 0.78;
                float goldEdge = (1.0 - smoothstep(1.0, 2.4, abs(signedDistance - 2.3))) * 0.66;
                float verticalLight = 0.5 + 0.5 * cos((uv.y * 2.0 - 1.0) * 2.4 + uv.x * 3.1);
                vec3 crystal = mix(vec3(0.035, 0.39, 0.46), vec3(0.19, 0.76, 0.78), verticalLight * 0.72 + uv.x * 0.12);
                color = mix(vec3(0.018, 0.105, 0.135), crystal, innerCrystal);
                color = mix(color, vec3(0.83, 0.96, 0.93), clamp(whiteRefraction, 0.0, 1.0));
                color = mix(color, vec3(0.88, 0.58, 0.20), clamp(goldEdge, 0.0, 0.72));
            }
            if (fill <= 0.002) color = vec3(0.025, 0.18, 0.25) + uCrystalColor * glowField * 0.22;
            float strokePhaseTint = mix(1.0, 0.94 + 0.06 * clamp(uStrokePhaseOpacity, 0.0, 1.0), float(uStrokeEnabled));
            float alpha = clamp(max(fill * uGlyphOpacity * strokePhaseTint, haloSupport * uGlyphOpacity), 0.0, 1.0);
            fragColor = vec4(color, alpha);
        }
    """.trimIndent()

    fun compileProgram(
        vertexSource: String = WaterWorldShaders.FULLSCREEN_VERTEX,
        fragmentSource: String,
        programLabel: String,
        glContextGeneration: Long,
        requiredUniforms: List<String> = emptyList(),
        samplerUnitBindings: Map<String, Int> = emptyMap(),
        validateReadiness: Boolean = true,
    ): WaterWorldProgram {
        var program: WaterWorldProgram? = null
        try {
            check(glContextGeneration > 0L) { "GL_CONTEXT_GENERATION_REQUIRED_FOR_SHADER_ADMISSION" }
            val candidate = WaterWorldProgram(vertexSource, fragmentSource, programLabel, glContextGeneration)
            program = candidate
            if (validateReadiness) {
                val receipt = candidate.readinessReceipt(glContextGeneration, requiredUniforms, samplerUnitBindings)
                check(receipt.isReady) { "${receipt.programLabel} shader admission failed: ${receipt.toJson()}" }
            }
            return candidate
        } catch (error: Throwable) {
            program?.release()
            val message = error.message.orEmpty()
            val code = if (message.contains("link", ignoreCase = true)) {
                OrbGlyphTransitionController.TransitionErrorCode.SHADER_LINK_FAILED
            } else OrbGlyphTransitionController.TransitionErrorCode.SHADER_COMPILE_FAILED
            throw OrbGlyphTransitionException(code, "${code.name}: $message", error)
        }
    }

    fun checkGlErrorOrThrow(passName: String) {
        val error = GLES30.glGetError()
        if (error != GLES30.GL_NO_ERROR) {
            throw OrbGlyphTransitionException(
                OrbGlyphTransitionController.TransitionErrorCode.GL_ERROR,
                "GL_ERROR in $passName: 0x${error.toString(16)}",
            )
        }
    }
}
