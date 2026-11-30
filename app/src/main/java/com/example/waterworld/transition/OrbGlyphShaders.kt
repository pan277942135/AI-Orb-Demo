package com.example.waterworld.transition

import android.opengl.GLES30
import com.example.waterworld.WaterWorldProgram
import com.example.waterworld.WaterWorldShaders

/**
 * Dedicated GLSL ES 3.0 shaders for the Tab 3 Post-Final Transition Overlay:
 *  1. Background Restore (erases Orb smoothly by radial exterior background sampling)
 *  2. 4096-Particle Morph (`GL_POINTS` along perpendicular Bezier-like sine arc)
 *  3. Final Chinese Species Glyph + Soft Cyan-White Outer Glow
 *
 * Every declared uniform is actively read in shader executable code to satisfy strict driver checks.
 */
internal object OrbGlyphShaders {

    val BACKGROUND_RESTORE_FRAGMENT = """#version 300 es
        precision highp float;
        in vec2 vUv;
        uniform sampler2D uSourceTex;
        uniform vec2 uCanvas;
        uniform vec2 uSphereCenter;
        uniform float uSphereRadius;
        uniform float uEraseProgress;
        out vec4 fragColor;
        void main() {
            if (uEraseProgress <= 0.001) discard;
            vec2 px = vUv * uCanvas;
            vec2 delta = px - uSphereCenter;
            float radius = length(delta);
            vec3 cTL = texture(uSourceTex, vec2(0.05, 0.95)).rgb;
            vec3 cTR = texture(uSourceTex, vec2(0.95, 0.95)).rgb;
            vec3 cBL = texture(uSourceTex, vec2(0.05, 0.05)).rgb;
            vec3 cBR = texture(uSourceTex, vec2(0.95, 0.05)).rgb;
            vec3 cornerOcean = mix(mix(cTL, cTR, vUv.x), mix(cBL, cBR, vUv.x), vUv.y);
            float radialNorm = clamp(radius / max(uSphereRadius, 1.0), 0.0, 1.0);
            vec3 restored = cornerOcean * mix(0.88, 1.04, radialNorm * radialNorm);
            float edgeMask = 1.0 - smoothstep(uSphereRadius - 12.0, uSphereRadius + 10.0, radius);
            float alpha = clamp(uEraseProgress * edgeMask, 0.0, 1.0);
            if (alpha <= 0.001) discard;
            fragColor = vec4(restored, alpha);
        }
    """.trimIndent()

    val PARTICLE_VERTEX = """#version 300 es
        precision highp float;
        layout(location = 0) in vec2 aSourcePosition;
        layout(location = 1) in vec2 aTargetUv;
        layout(location = 2) in float aSeed;
        uniform vec2 uCanvas;
        uniform vec4 uTargetRect;
        uniform float uMorph;
        uniform float uPointAlpha;
        out vec2 vSourceUv;
        out float vAlpha;
        out float vSeed;
        out float vMorph;
        void main() {
            vec2 targetPx = mix(uTargetRect.xy, uTargetRect.zw, aTargetUv);
            vec2 delta = targetPx - aSourcePosition;
            float deltaLen = length(delta);
            vec2 dir = (deltaLen > 0.001) ? (delta / deltaLen) : vec2(1.0, 0.0);
            vec2 perp = vec2(-dir.y, dir.x);
            float arcSign = (aSeed < 0.5) ? -1.0 : 1.0;
            float arcAmp = sin(uMorph * 3.14159265) * (18.0 + 46.0 * fract(aSeed * 7.13)) * arcSign;
            vec2 posPx = mix(aSourcePosition, targetPx, uMorph) + perp * arcAmp;
            gl_Position = vec4(posPx.x / uCanvas.x * 2.0 - 1.0, 1.0 - posPx.y / uCanvas.y * 2.0, 0.0, 1.0);
            gl_PointSize = mix(3.6, 2.0, uMorph);
            vSourceUv = aSourcePosition / uCanvas;
            vAlpha = uPointAlpha;
            vSeed = aSeed;
            vMorph = uMorph;
        }
    """.trimIndent()

    val PARTICLE_FRAGMENT = """#version 300 es
        precision highp float;
        in vec2 vSourceUv;
        in float vAlpha;
        in float vSeed;
        in float vMorph;
        uniform sampler2D uSourceTex;
        out vec4 fragColor;
        void main() {
            if (vAlpha <= 0.001) discard;
            vec2 pc = gl_PointCoord * 2.0 - 1.0;
            float r2 = dot(pc, pc);
            if (r2 > 1.0) discard;
            float soft = exp(-r2 * 2.6);
            vec3 srcCol = texture(uSourceTex, vec2(vSourceUv.x, 1.0 - vSourceUv.y)).rgb;
            vec3 col = mix(srcCol * 1.25 + vec3(0.05, 0.14, 0.18), vec3(0.84, 0.97, 1.0), vMorph * 0.65);
            float alpha = clamp(soft * vAlpha * (0.78 + 0.22 * fract(vSeed * 13.7)), 0.0, 1.0);
            if (alpha <= 0.002) discard;
            fragColor = vec4(col, alpha);
        }
    """.trimIndent()

    val FINAL_GLYPH_FRAGMENT = """#version 300 es
        precision highp float;
        in vec2 vUv;
        uniform sampler2D uGlyphTex;
        uniform vec2 uCanvas;
        uniform vec4 uTargetRect;
        uniform vec2 uTexelStep;
        uniform float uGlyphOpacity;
        out vec4 fragColor;
        void main() {
            if (uGlyphOpacity <= 0.001) discard;
            vec2 px = vUv * uCanvas;
            vec2 rectSize = max(uTargetRect.zw - uTargetRect.xy, vec2(1.0));
            vec2 uv = (px - uTargetRect.xy) / rectSize;
            if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) discard;
            float centerA = texture(uGlyphTex, uv).a;
            float g1 = texture(uGlyphTex, clamp(uv + vec2(uTexelStep.x * 2.5, 0.0), 0.0, 1.0)).a;
            float g2 = texture(uGlyphTex, clamp(uv - vec2(uTexelStep.x * 2.5, 0.0), 0.0, 1.0)).a;
            float g3 = texture(uGlyphTex, clamp(uv + vec2(0.0, uTexelStep.y * 2.5), 0.0, 1.0)).a;
            float g4 = texture(uGlyphTex, clamp(uv - vec2(0.0, uTexelStep.y * 2.5), 0.0, 1.0)).a;
            float glowA = clamp((g1 + g2 + g3 + g4) * 0.25, 0.0, 1.0);
            float combinedA = clamp(max(centerA, glowA * 0.55) * uGlyphOpacity, 0.0, 1.0);
            if (combinedA <= 0.002) discard;
            vec3 glowColor = vec3(0.42, 0.90, 1.0);
            vec3 coreColor = vec3(0.95, 0.99, 1.0);
            vec3 rgb = mix(glowColor, coreColor, smoothstep(0.25, 0.85, centerA));
            fragColor = vec4(rgb, combinedA);
        }
    """.trimIndent()

    fun compileProgram(
        vertexSource: String = WaterWorldShaders.FULLSCREEN_VERTEX,
        fragmentSource: String,
    ): WaterWorldProgram {
        try {
            return WaterWorldProgram(vertexSource, fragmentSource)
        } catch (err: Throwable) {
            val msg = err.message.orEmpty()
            val code = if (msg.contains("link", ignoreCase = true)) {
                OrbGlyphTransitionController.TransitionErrorCode.SHADER_LINK_FAILED
            } else {
                OrbGlyphTransitionController.TransitionErrorCode.SHADER_COMPILE_FAILED
            }
            throw OrbGlyphTransitionException(code, "${code.name}: $msg", err)
        }
    }

    fun checkGlErrorOrThrow(passName: String) {
        val err = GLES30.glGetError()
        if (err != GLES30.GL_NO_ERROR) {
            throw OrbGlyphTransitionException(
                OrbGlyphTransitionController.TransitionErrorCode.GL_ERROR,
                "GL_ERROR in $passName: 0x${err.toString(16)}",
            )
        }
    }
}
