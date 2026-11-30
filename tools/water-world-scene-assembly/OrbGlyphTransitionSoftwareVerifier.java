import javax.imageio.ImageIO;
import java.awt.AlphaComposite;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.GraphicsEnvironment;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Software reference verifier for Tab 3 Orb-dissolve -> Chinese glyph formation (MVP V1.0).
 * Generates KF01..KF06 (1254x1254 PNGs), orb_glyph_transition.json, and OrbGlyphTransition_Evidence.zip.
 * Explicitly marks hardwareGpuVerified=false and classification=SOFTWARE_VERIFICATION_ONLY.
 */
public class OrbGlyphTransitionSoftwareVerifier {

    static final int N_PARTICLES = 4096;
    static final long DURATION_MS = 2300L;
    static final double GOLDEN_ANGLE = 2.399963229728653;

    static final Object[][] KEYFRAMES = {
        {0L, "KF01_ORB_COMPLETE"},
        {250L, "KF02_PARTICLE_RELEASE"},
        {800L, "KF03_ORB_DISSOLVE"},
        {1300L, "KF04_PARTICLE_CONVERGE"},
        {1850L, "KF05_GLYPH_FORM"},
        {2300L, "KF06_GLYPH_STABLE"},
    };

    static float clamp(float x, float lo, float hi) {
        return Math.max(lo, Math.min(hi, x));
    }

    static float mix(float a, float b, float t) {
        return a + (b - a) * t;
    }

    static float smoothstep(float e0, float e1, float x) {
        if (e1 <= e0) return x >= e1 ? 1f : 0f;
        float t = clamp((x - e0) / (e1 - e0), 0f, 1f);
        return t * t * (3f - 2f * t);
    }

    static Font resolveChineseFont(float size) {
        String[] preferred = {
            "Noto Sans CJK SC", "Noto Sans SC", "WenQuanYi Zen Hei", "WenQuanYi Micro Hei",
            "Source Han Sans CN", "PingFang SC", "Microsoft YaHei", "SimHei", "SansSerif"
        };
        String[] available = GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames();
        List<String> availList = Arrays.asList(available);
        for (String name : preferred) {
            if (availList.contains(name)) {
                Font f = new Font(name, Font.BOLD, Math.round(size));
                if (f.canDisplay('黑') && f.canDisplay('鱼')) {
                    return f;
                }
            }
        }
        for (String name : available) {
            Font f = new Font(name, Font.BOLD, Math.round(size));
            if (f.canDisplay('黑') && f.canDisplay('鱼')) {
                return f;
            }
        }
        return new Font(Font.SANS_SERIF, Font.BOLD, Math.round(size));
    }

    static String sha256(File f) throws Exception {
        byte[] data = Files.readAllBytes(f.toPath());
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) sb.append(String.format(Locale.US, "%02x", b & 0xff));
        return sb.toString();
    }

    public static void main(String[] args) throws Exception {
        File repoRoot = new File(".").getCanonicalFile();
        File srcPng = new File(repoRoot, "releases/water-world-v2-v21/work1_6_structure_closure_android_gpu/05_RENDER_PASS_EVIDENCE/11_final_composite.png");
        if (!srcPng.isFile()) {
            throw new IllegalStateException("Missing base scene PNG: " + srcPng.getAbsolutePath());
        }
        BufferedImage baseImg = ImageIO.read(srcPng);
        int w = baseImg.getWidth();
        int h = baseImg.getHeight();
        float cx = 626.47575f;
        float cy = 596.34413f;
        float radius = 422.29866f;

        String speciesKey = "snakehead";
        String speciesZh = "黑鱼";
        long seed = 20261129L;

        // 1. Build 1024x256 white-on-transparent glyph mask
        int mw = 1024, mh = 256;
        BufferedImage fullMask = new BufferedImage(mw, mh, BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = fullMask.createGraphics();
        graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        graphics.setComposite(AlphaComposite.Clear);
        graphics.fillRect(0, 0, mw, mh);
        graphics.setComposite(AlphaComposite.SrcOver);
        graphics.setColor(Color.WHITE);
        Font font = resolveChineseFont(180f);
        graphics.setFont(font);
        FontMetrics fm = graphics.getFontMetrics();
        int textW = fm.stringWidth(speciesZh);
        if (textW > 900) {
            font = font.deriveFont(180f * (900f / textW));
            graphics.setFont(font);
            fm = graphics.getFontMetrics();
            textW = fm.stringWidth(speciesZh);
        }
        int drawX = Math.round((mw - textW) * 0.5f);
        int drawY = Math.round(mh * 0.5f + (fm.getAscent() - fm.getDescent()) * 0.5f);
        graphics.drawString(speciesZh, drawX, drawY);
        graphics.dispose();

        int minX = mw, minY = mh, maxX = -1, maxY = -1;
        for (int py = 0; py < mh; py++) {
            for (int px = 0; px < mw; px++) {
                int a = (fullMask.getRGB(px, py) >>> 24) & 0xff;
                if (a > 0) {
                    if (px < minX) minX = px;
                    if (px > maxX) maxX = px;
                    if (py < minY) minY = py;
                    if (py > maxY) maxY = py;
                }
            }
        }
        if (maxX < minX || maxY < minY) {
            throw new IllegalStateException("GLYPH_MASK_EMPTY in software verifier");
        }
        int cropL = Math.max(0, minX - 12);
        int cropT = Math.max(0, minY - 12);
        int cropR = Math.min(mw - 1, maxX + 12);
        int cropB = Math.min(mh - 1, maxY + 12);
        int boxW = cropR - cropL + 1;
        int boxH = cropB - cropT + 1;
        BufferedImage glyphImg = fullMask.getSubimage(cropL, cropT, boxW, boxH);

        List<float[]> samples = new ArrayList<>();
        for (int py = 0; py < boxH; py++) {
            float v = (py + 0.5f) / boxH;
            for (int px = 0; px < boxW; px++) {
                int a = (glyphImg.getRGB(px, py) >>> 24) & 0xff;
                if (a > 128) {
                    samples.add(new float[]{(px + 0.5f) / boxW, v});
                }
            }
        }
        float aspect = (float) boxH / (float) boxW;
        float sphereDia = radius * 2f;
        float targetW = Math.min(sphereDia * 0.86f, w * 0.76f);
        float targetH = targetW * aspect;
        if (targetH > sphereDia * 0.52f) {
            float sc = (sphereDia * 0.52f) / targetH;
            targetW *= sc;
            targetH *= sc;
        }
        float rectL = cx - targetW * 0.5f;
        float rectT = cy - targetH * 0.5f;
        float rectR = cx + targetW * 0.5f;
        float rectB = cy + targetH * 0.5f;

        // 2. Build 4096 Vogel disk particles + stratified seeded target samples
        Random rng = new Random(seed);
        int sampleCount = samples.size();
        int[] assigned = new int[N_PARTICLES];
        for (int i = 0; i < N_PARTICLES; i++) {
            int s0 = (int) (((long) i * sampleCount) / N_PARTICLES);
            int s1 = Math.max(s0 + 1, (int) (((long) (i + 1) * sampleCount) / N_PARTICLES));
            assigned[i] = Math.min(sampleCount - 1, s0 + rng.nextInt(Math.max(1, s1 - s0)));
        }
        for (int i = N_PARTICLES - 1; i > 0; i--) {
            int j = rng.nextInt(i + 1);
            int tmp = assigned[i];
            assigned[i] = assigned[j];
            assigned[j] = tmp;
        }
        float[] sx = new float[N_PARTICLES], sy = new float[N_PARTICLES];
        float[] tu = new float[N_PARTICLES], tv = new float[N_PARTICLES];
        float[] pSeed = new float[N_PARTICLES];
        float[] pR = new float[N_PARTICLES], pG = new float[N_PARTICLES], pB = new float[N_PARTICLES];
        for (int i = 0; i < N_PARTICLES; i++) {
            float r = (float) (Math.sqrt((i + 0.5) / N_PARTICLES) * radius * 0.88);
            double theta = i * GOLDEN_ANGLE;
            sx[i] = cx + (float) (r * Math.cos(theta));
            sy[i] = cy + (float) (r * Math.sin(theta));
            float[] uv = samples.get(assigned[i]);
            tu[i] = uv[0];
            tv[i] = uv[1];
            pSeed[i] = rng.nextFloat();

            int ix = Math.max(0, Math.min(w - 1, Math.round(sx[i])));
            int iy = Math.max(0, Math.min(h - 1, Math.round(sy[i])));
            int rgb = baseImg.getRGB(ix, iy);
            pR[i] = ((rgb >>> 16) & 0xff) / 255f;
            pG[i] = ((rgb >>> 8) & 0xff) / 255f;
            pB[i] = (rgb & 0xff) / 255f;
        }

        // Extract base pixels to float buffer
        float[] baseR = new float[w * h];
        float[] baseG = new float[w * h];
        float[] baseB = new float[w * h];
        int[] baseArgb = baseImg.getRGB(0, 0, w, h, null, 0, w);
        for (int idx = 0; idx < baseArgb.length; idx++) {
            baseR[idx] = ((baseArgb[idx] >>> 16) & 0xff) / 255f;
            baseG[idx] = ((baseArgb[idx] >>> 8) & 0xff) / 255f;
            baseB[idx] = (baseArgb[idx] & 0xff) / 255f;
        }

        File outDir = new File(repoRoot, "releases/water-world-v2-v21/tab3_orb_glyph_transition_mvp_software_evidence");
        outDir.mkdirs();
        Map<String, String> fileShas = new LinkedHashMap<>();
        List<String> kfMetrics = new ArrayList<>();

        for (Object[] kf : KEYFRAMES) {
            long ms = (Long) kf[0];
            String name = (String) kf[1];
            float p = clamp(ms / (float) DURATION_MS, 0f, 1f);
            float orbErase = smoothstep(0.08f, 0.40f, p);
            float particleIn = smoothstep(0.06f, 0.18f, p);
            float particleOut = 1f - smoothstep(0.80f, 0.95f, p);
            float pointAlpha = particleIn * particleOut;
            float glyphOpacity = smoothstep(0.68f, 0.90f, p);
            float morph = smoothstep(0.08f, 0.84f, p);

            float[] outR = Arrays.copyOf(baseR, baseR.length);
            float[] outG = Arrays.copyOf(baseG, baseG.length);
            float[] outB = Arrays.copyOf(baseB, baseB.length);

            // Step A: Background Restore (matches BACKGROUND_RESTORE_FRAGMENT bilinear corner ocean sampling)
            if (orbErase > 0.001f) {
                float restoreRadius = 395.75f + 12f;
                int xL = Math.round(0.05f * (w - 1));
                int xR = Math.round(0.95f * (w - 1));
                int yT = Math.round(0.05f * (h - 1));
                int yB = Math.round(0.95f * (h - 1));
                int iTL = yT * w + xL, iTR = yT * w + xR, iBL = yB * w + xL, iBR = yB * w + xR;
                for (int y = 0; y < h; y++) {
                    float vy = y / (float) (h - 1);
                    for (int x = 0; x < w; x++) {
                        float dx = x - cx;
                        float dy = y - cy;
                        float rad = (float) Math.hypot(dx, dy);
                        float edgeMask = 1f - smoothstep(restoreRadius - 12f, restoreRadius + 10f, rad);
                        float alpha = clamp(orbErase * edgeMask, 0f, 1f);
                        if (alpha <= 0.001f) continue;
                        float vx = x / (float) (w - 1);
                        float ocR = mix(mix(baseR[iTL], baseR[iTR], vx), mix(baseR[iBL], baseR[iBR], vx), vy);
                        float ocG = mix(mix(baseG[iTL], baseG[iTR], vx), mix(baseG[iBL], baseG[iBR], vx), vy);
                        float ocB = mix(mix(baseB[iTL], baseB[iTR], vx), mix(baseB[iBL], baseB[iBR], vx), vy);
                        float radNorm = clamp(rad / Math.max(restoreRadius, 1f), 0f, 1f);
                        float shade = mix(0.88f, 1.04f, radNorm * radNorm);
                        int dIdx = y * w + x;
                        outR[dIdx] = mix(outR[dIdx], ocR * shade, alpha);
                        outG[dIdx] = mix(outG[dIdx], ocG * shade, alpha);
                        outB[dIdx] = mix(outB[dIdx], ocB * shade, alpha);
                    }
                }
            }

            // Step B: 4096 Particles
            if (pointAlpha > 0.001f) {
                float pointSize = mix(3.6f, 2.0f, morph);
                float halfRad = pointSize * 0.5f;
                int pad = (int) Math.ceil(halfRad + 1f);
                for (int i = 0; i < N_PARTICLES; i++) {
                    float tx = mix(rectL, rectR, tu[i]);
                    float ty = mix(rectT, rectB, tv[i]);
                    float dx = tx - sx[i];
                    float dy = ty - sy[i];
                    float dLen = (float) Math.hypot(dx, dy);
                    float dirX = dLen > 0.001f ? dx / dLen : 1f;
                    float dirY = dLen > 0.001f ? dy / dLen : 0f;
                    float perpX = -dirY;
                    float perpY = dirX;
                    float arcSign = pSeed[i] < 0.5f ? -1f : 1f;
                    float fracSeed = (pSeed[i] * 7.13f) - (float) Math.floor(pSeed[i] * 7.13f);
                    float arcAmp = (float) Math.sin(morph * Math.PI) * (18f + 46f * fracSeed) * arcSign;
                    float px = mix(sx[i], tx, morph) + perpX * arcAmp;
                    float py = mix(sy[i], ty, morph) + perpY * arcAmp;

                    float frac13 = (pSeed[i] * 13.7f) - (float) Math.floor(pSeed[i] * 13.7f);
                    float cr = mix(pR[i] * 1.25f + 0.05f, 0.84f, morph * 0.65f);
                    float cg = mix(pG[i] * 1.25f + 0.14f, 0.97f, morph * 0.65f);
                    float cb = mix(pB[i] * 1.25f + 0.18f, 1.00f, morph * 0.65f);
                    float baseA = pointAlpha * (0.78f + 0.22f * frac13);

                    int x0 = Math.max(0, (int) Math.floor(px - pad));
                    int x1 = Math.min(w - 1, (int) Math.ceil(px + pad));
                    int y0 = Math.max(0, (int) Math.floor(py - pad));
                    int y1 = Math.min(h - 1, (int) Math.ceil(py + pad));
                    for (int iy = y0; iy <= y1; iy++) {
                        for (int ix = x0; ix <= x1; ix++) {
                            float nx = (ix - px) / Math.max(0.5f, halfRad);
                            float ny = (iy - py) / Math.max(0.5f, halfRad);
                            float r2 = nx * nx + ny * ny;
                            if (r2 > 1f) continue;
                            float a = (float) Math.exp(-r2 * 2.6) * baseA;
                            if (a <= 0.002f) continue;
                            int idx = iy * w + ix;
                            outR[idx] = clamp(mix(outR[idx], cr, a), 0f, 1f);
                            outG[idx] = clamp(mix(outG[idx], cg, a), 0f, 1f);
                            outB[idx] = clamp(mix(outB[idx], cb, a), 0f, 1f);
                        }
                    }
                }
            }

            // Step C: Final Glyph + Glow
            if (glyphOpacity > 0.001f) {
                int x0 = Math.max(0, (int) Math.floor(rectL));
                int x1 = Math.min(w - 1, (int) Math.ceil(rectR));
                int y0 = Math.max(0, (int) Math.floor(rectT));
                int y1 = Math.min(h - 1, (int) Math.ceil(rectB));
                for (int iy = y0; iy <= y1; iy++) {
                    float v = (iy - rectT) / (rectB - rectT);
                    if (v < 0f || v > 1f) continue;
                    for (int ix = x0; ix <= x1; ix++) {
                        float u = (ix - rectL) / (rectR - rectL);
                        if (u < 0f || u > 1f) continue;
                        float centerA = sampleAlpha(glyphImg, u, v);
                        float g1 = sampleAlpha(glyphImg, clamp(u + 2.5f / boxW, 0f, 1f), v);
                        float g2 = sampleAlpha(glyphImg, clamp(u - 2.5f / boxW, 0f, 1f), v);
                        float g3 = sampleAlpha(glyphImg, u, clamp(v + 2.5f / boxH, 0f, 1f));
                        float g4 = sampleAlpha(glyphImg, u, clamp(v - 2.5f / boxH, 0f, 1f));
                        float glowA = clamp((g1 + g2 + g3 + g4) * 0.25f, 0f, 1f);
                        float combA = clamp(Math.max(centerA, glowA * 0.55f) * glyphOpacity, 0f, 1f);
                        if (combA <= 0.002f) continue;
                        float blend = smoothstep(0.25f, 0.85f, centerA);
                        float cr = mix(0.42f, 0.95f, blend);
                        float cg = mix(0.90f, 0.99f, blend);
                        float cb = 1.00f;
                        int idx = iy * w + ix;
                        outR[idx] = clamp(mix(outR[idx], cr, combA), 0f, 1f);
                        outG[idx] = clamp(mix(outG[idx], cg, combA), 0f, 1f);
                        outB[idx] = clamp(mix(outB[idx], cb, combA), 0f, 1f);
                    }
                }
            }

            BufferedImage outImg = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
            int[] outArgb = new int[w * h];
            for (int idx = 0; idx < outArgb.length; idx++) {
                int ir = Math.round(clamp(outR[idx], 0f, 1f) * 255f);
                int ig = Math.round(clamp(outG[idx], 0f, 1f) * 255f);
                int ib = Math.round(clamp(outB[idx], 0f, 1f) * 255f);
                outArgb[idx] = (0xff << 24) | (ir << 16) | (ig << 8) | ib;
            }
            outImg.setRGB(0, 0, w, h, outArgb, 0, w);
            File kfFile = new File(outDir, name + ".png");
            ImageIO.write(outImg, "PNG", kfFile);
            String sha = sha256(kfFile);
            fileShas.put(kfFile.getName(), sha);
            kfMetrics.add(String.format(
                Locale.US,
                "{\"keyframe\":\"%s\",\"timeMs\":%d,\"orbErase\":%.4f,\"particleAlpha\":%.4f,\"glyphOpacity\":%.4f,\"particleMorph\":%.4f,\"sha256\":\"%s\"}",
                name, ms, orbErase, pointAlpha, glyphOpacity, morph, sha
            ));
        }

        String json = "{\n"
            + "  \"taskId\": \"TAB3_ORB_DISSOLVE_TO_GLYPH_MVP_V1\",\n"
            + "  \"classification\": \"SOFTWARE_VERIFICATION_ONLY\",\n"
            + "  \"hardwareGpuVerified\": false,\n"
            + "  \"api36InstrumentationStatus\": \"NOT_RUN_NO_EMULATOR_OR_ADB\",\n"
            + "  \"speciesKey\": \"" + speciesKey + "\",\n"
            + "  \"displayNameZh\": \"" + speciesZh + "\",\n"
            + "  \"particleCount\": " + N_PARTICLES + ",\n"
            + "  \"durationMs\": " + DURATION_MS + ",\n"
            + "  \"glyphMaskBox\": {\"width\": " + boxW + ", \"height\": " + boxH + ", \"samples\": " + sampleCount + "},\n"
            + "  \"keyframes\": [\n    " + String.join(",\n    ", kfMetrics) + "\n  ]\n"
            + "}\n";
        File jsonFile = new File(outDir, "orb_glyph_transition.json");
        Files.write(jsonFile.toPath(), json.getBytes(StandardCharsets.UTF_8));
        fileShas.put(jsonFile.getName(), sha256(jsonFile));

        File zipFile = new File(outDir, "OrbGlyphTransition_Evidence.zip");
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zipFile))) {
            byte[] buf = new byte[16384];
            for (String fn : fileShas.keySet()) {
                File f = new File(outDir, fn);
                zos.putNextEntry(new ZipEntry(fn));
                try (FileInputStream fis = new FileInputStream(f)) {
                    int n;
                    while ((n = fis.read(buf)) > 0) zos.write(buf, 0, n);
                }
                zos.closeEntry();
            }
        }
        System.out.println("Software evidence generated in: " + outDir.getAbsolutePath());
        System.out.println("ZIP bytes=" + zipFile.length() + " sha256=" + sha256(zipFile));
    }

    static float sampleAlpha(BufferedImage img, float u, float v) {
        float fx = clamp(u, 0f, 1f) * (img.getWidth() - 1);
        float fy = clamp(v, 0f, 1f) * (img.getHeight() - 1);
        int x0 = (int) fx, y0 = (int) fy;
        int x1 = Math.min(x0 + 1, img.getWidth() - 1);
        int y1 = Math.min(y0 + 1, img.getHeight() - 1);
        float tx = fx - x0, ty = fy - y0;
        float a00 = ((img.getRGB(x0, y0) >>> 24) & 0xff) / 255f;
        float a10 = ((img.getRGB(x1, y0) >>> 24) & 0xff) / 255f;
        float a01 = ((img.getRGB(x0, y1) >>> 24) & 0xff) / 255f;
        float a11 = ((img.getRGB(x1, y1) >>> 24) & 0xff) / 255f;
        return mix(mix(a00, a10, tx), mix(a01, a11, tx), ty);
    }
}
