package com.example.waterworld.transition

import android.opengl.GLES30
import com.example.waterworld.WaterWorldProgram
import com.example.waterworld.WaterWorldShaders

/** GLES 3 transition programs for mask-driven dissolve, 38 Bézier flows, and layered Chinese glyphs. */
internal object OrbGlyphShaders {
    val OBJECT_DISSOLVE_STENCIL_FRAGMENT = """#version 300 es
        precision highp float;
        precision highp int;
        uniform sampler2D uMaskAtlas;
        uniform vec2 uCanvasSize;
        uniform vec2 uAtlasSize;
        uniform vec4 uSourceBounds;
        uniform vec4 uAtlasRect;
        uniform float uProgress;
        uniform uint uSeed;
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
            uvec2 pixel = uvec2(canvasPixel);
            float randomValue = float(stableHash(pixel, uSeed) >> 8) * (1.0 / 16777216.0);
            // The stencil prepass writes RETAINED_STENCIL_VALUE only for pixels that survive dissolve.
            if (randomValue < clamp(uProgress, 0.0, 1.0)) discard;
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
            float released = smoothstep(aTimingWidth.y, aTimingWidth.y + 420.0, uElapsedMs);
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
        layout(location = 0) in vec2 aPath;
        uniform vec2 uCanvas;
        uniform vec2 uSource;
        uniform vec2 uControlA;
        uniform vec2 uControlB;
        uniform vec4 uTargetRect;
        uniform vec4 uTargetGlyphRange;
        uniform float uFlowWidth;
        uniform float uElapsedMs;
        uniform float uReleaseStartMs;
        uniform float uTravelDurationMs;
        out float vPathT;
        out float vFlowFront;
        out float vSide;
        out float vFlowFade;
        vec2 bezier(vec2 p0, vec2 p1, vec2 p2, vec2 p3, float t) {
            float u = 1.0 - t;
            return u*u*u*p0 + 3.0*u*u*t*p1 + 3.0*u*t*t*p2 + t*t*t*p3;
        }
        void main() {
            float t = aPath.x;
            vec2 targetUv = (uTargetGlyphRange.xy + uTargetGlyphRange.zw) * 0.5;
            vec2 target = mix(uTargetRect.xy, uTargetRect.zw, targetUv);
            vec2 pos = bezier(uSource, uControlA, uControlB, target, t);
            float before = max(0.0, t - 0.001);
            float after = min(1.0, t + 0.001);
            vec2 direction = bezier(uSource, uControlA, uControlB, target, after) -
                bezier(uSource, uControlA, uControlB, target, before);
            vec2 tangent = direction / max(length(direction), 0.001);
            vec2 normal = vec2(-tangent.y, tangent.x);
            float wave = sin(t * 18.8495559 + uReleaseStartMs * 0.003) * 0.42 + 1.0;
            pos += normal * aPath.y * uFlowWidth * wave;
            gl_Position = vec4(pos.x / uCanvas.x * 2.0 - 1.0, 1.0 - pos.y / uCanvas.y * 2.0, 0.0, 1.0);
            vPathT = t;
            vFlowFront = clamp((uElapsedMs - uReleaseStartMs) / max(uTravelDurationMs, 1.0), 0.0, 1.2);
            vSide = aPath.y;
            vFlowFade = smoothstep(uReleaseStartMs, uReleaseStartMs + 120.0, uElapsedMs) *
                (1.0 - smoothstep(1860.0, 2260.0, uElapsedMs));
        }
    """.trimIndent()

    val ENERGY_STREAM_FRAGMENT = """#version 300 es
        precision highp float;
        in float vPathT;
        in float vFlowFront;
        in float vSide;
        in float vFlowFade;
        uniform vec3 uSourceColor;
        uniform float uFlowOpacity;
        out vec4 fragColor;
        void main() {
            float behindFront = smoothstep(vPathT - 0.045, vPathT + 0.015, vFlowFront);
            float front = exp(-abs(vPathT - vFlowFront) * 36.0);
            float edge = 1.0 - smoothstep(0.62, 1.0, abs(vSide));
            float alpha = behindFront * (0.15 + front * 0.72) * edge * uFlowOpacity * vFlowFade;
            if (alpha <= 0.002) discard;
            vec3 color = mix(uSourceColor, vec3(0.82, 0.98, 0.87), front * 0.32);
            fragColor = vec4(color * (0.85 + front * 0.9), alpha);
        }
    """.trimIndent()

    val FINAL_GLYPH_FRAGMENT = """#version 300 es
        precision highp float;
        in vec2 vUv;
        uniform sampler2D uGlyphTex;
        uniform sampler2D uSdfTex;
        uniform vec2 uCanvas;
        uniform vec4 uTargetRect;
        uniform float uGlyphOpacity;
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
            if (fill <= 0.002) discard;
            float innerCrystal = smoothstep(0.4, 3.0, signedDistance);
            float whiteRefraction = (1.0 - smoothstep(0.2, 2.2, abs(signedDistance - 1.2))) * 0.78;
            float goldEdge = (1.0 - smoothstep(1.0, 2.4, abs(signedDistance - 2.3))) * 0.66;
            float verticalLight = 0.5 + 0.5 * cos((uv.y * 2.0 - 1.0) * 2.4 + uv.x * 3.1);
            vec3 ink = vec3(0.018, 0.105, 0.135);
            vec3 crystalDeep = vec3(0.035, 0.39, 0.46);
            vec3 crystalLight = vec3(0.19, 0.76, 0.78);
            vec3 crystal = mix(crystalDeep, crystalLight, verticalLight * 0.72 + uv.x * 0.12);
            vec3 color = mix(ink, crystal, innerCrystal);
            color = mix(color, vec3(0.83, 0.96, 0.93), clamp(whiteRefraction, 0.0, 1.0));
            color = mix(color, vec3(0.88, 0.58, 0.20), clamp(goldEdge, 0.0, 0.72));
            float alpha = clamp(fill * uGlyphOpacity, 0.0, 1.0);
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
