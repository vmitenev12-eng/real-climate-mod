package com.realclimate.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.math.Axis;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.renderer.GameRenderer;
import org.joml.Matrix4f;
import org.joml.Vector3f;

public final class RealStarField {

    private static final class StarPoint {
        final float x, y, z;
        final float halfSize;
        final float r, g, b, a;

        StarPoint(float x, float y, float z, float halfSize, float r, float g, float b, float a) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.halfSize = halfSize;
            this.r = r;
            this.g = g;
            this.b = b;
            this.a = a;
        }
    }

    private static final List<StarPoint> STARS = new ArrayList<>(9200);
    private static boolean loaded = false;

    private RealStarField() {}

    public static void ensureLoaded() {
        if (loaded) {
            return;
        }
        loaded = true;
        try (InputStream in = RealStarField.class.getResourceAsStream("/assets/real_climate/sky/bsc5.dat")) {
            if (in == null) {
                return;
            }
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.US_ASCII))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.length() < 107) {
                        continue;
                    }
                    try {
                        String raStr = line.substring(75, 83).trim();
                        String decStr = line.substring(83, 90).trim();
                        String magStr = line.substring(102, 107).trim();
                        if (raStr.length() < 6 || decStr.length() < 7 || magStr.isEmpty()) {
                            continue;
                        }

                        double raH = Double.parseDouble(raStr.substring(0, 2));
                        double raM = Double.parseDouble(raStr.substring(2, 4));
                        double raS = Double.parseDouble(raStr.substring(4));
                        double raRad = Math.toRadians((raH + raM / 60.0D + raS / 3600.0D) * 15.0D);

                        double sign = decStr.charAt(0) == '-' ? -1.0D : 1.0D;
                        double decD = Double.parseDouble(decStr.substring(1, 3));
                        double decM = Double.parseDouble(decStr.substring(3, 5));
                        double decS = Double.parseDouble(decStr.substring(5));
                        double decRad = Math.toRadians(sign * (decD + decM / 60.0D + decS / 3600.0D));

                        double mag = Double.parseDouble(magStr);

                        double bv = 0.0D;
                        if (line.length() >= 114) {
                            String bvStr = line.substring(109, 114).trim();
                            if (!bvStr.isEmpty()) {
                                bv = Double.parseDouble(bvStr);
                            }
                        }

                        float[] rgb = bvToRgb((float) bv);

                        float x = (float) (Math.cos(decRad) * Math.sin(raRad));
                        float y = (float) (Math.cos(decRad) * Math.cos(raRad));
                        float z = (float) -Math.sin(decRad);

                        float brightness = (float) Math.max(0.35D, Math.min(1.0D, 1.15D - mag * 0.13D));
                        float halfSize = (float) Math.max(0.08D, Math.min(0.28D, 0.22D - mag * 0.022D));

                        STARS.add(new StarPoint(x, y, z, halfSize, rgb[0], rgb[1], rgb[2], brightness));
                    } catch (Exception ignored) {
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static float[] bvToRgb(float bv) {
        bv = Math.max(-0.4F, Math.min(2.0F, bv));
        float r, g, b;
        if (bv < 0.0F) {
            r = 0.72F + 0.28F * ((bv + 0.4F) / 0.4F);
            g = 0.82F + 0.18F * ((bv + 0.4F) / 0.4F);
            b = 1.0F;
        } else if (bv < 0.4F) {
            r = 1.0F;
            g = 1.0F - 0.04F * (bv / 0.4F);
            b = 1.0F - 0.15F * (bv / 0.4F);
        } else if (bv < 1.0F) {
            float t = (bv - 0.4F) / 0.6F;
            r = 1.0F;
            g = 0.96F - 0.16F * t;
            b = 0.85F - 0.35F * t;
        } else {
            float t = (bv - 1.0F) / 1.0F;
            r = 1.0F;
            g = 0.80F - 0.25F * t;
            b = 0.50F - 0.25F * t;
        }
        return new float[]{r, g, b};
    }

    public static void render(PoseStack poseStack, double latDeg, double lonDeg, float starAlpha) {
        ensureLoaded();
        if (STARS.isEmpty() || starAlpha <= 0.01F) {
            return;
        }

        double jd = System.currentTimeMillis() / 86_400_000.0D + 2440587.5D;
        double d = jd - 2451545.0D;
        double gmstDeg = (280.46061837D + 360.98564736629D * d) % 360.0D;
        double lstDeg = (gmstDeg + lonDeg + 360.0D) % 360.0D;

        poseStack.pushPose();
        poseStack.mulPose(Axis.XP.rotationDegrees((float) latDeg));
        poseStack.mulPose(Axis.ZP.rotationDegrees((float) lstDeg));

        Matrix4f mat = poseStack.last().pose();
        RenderSystem.disableCull();
        RenderSystem.setShader(GameRenderer::getPositionColorShader);
        RenderSystem.setShaderColor(1.0F, 1.0F, 1.0F, starAlpha);

        Tesselator tesselator = Tesselator.getInstance();
        BufferBuilder builder = tesselator.getBuilder();
        builder.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);

        for (int i = 0; i < STARS.size(); i++) {
            StarPoint s = STARS.get(i);
            float dx = s.x;
            float dy = s.y;
            float dz = s.z;

            // Вектор "вправо" = cross(dir, up)
            float ux = Math.abs(dy) > 0.99F ? 1.0F : 0.0F;
            float uy = Math.abs(dy) > 0.99F ? 0.0F : 1.0F;
            float uz = 0.0F;

            float rx = dy * uz - dz * uy;
            float ry = dz * ux - dx * uz;
            float rz = dx * uy - dy * ux;
            float rLen = (float) Math.sqrt(rx * rx + ry * ry + rz * rz);
            if (rLen < 1e-5F) {
                continue;
            }
            rx = (rx / rLen) * s.halfSize;
            ry = (ry / rLen) * s.halfSize;
            rz = (rz / rLen) * s.halfSize;

            // Вектор "вверх" = cross(right, dir)
            float ox = ry * dz - rz * dy;
            float oy = rz * dx - rx * dz;
            float oz = rx * dy - ry * dx;
            float oLen = (float) Math.sqrt(ox * ox + oy * oy + oz * oz);
            ox = (ox / oLen) * s.halfSize;
            oy = (oy / oLen) * s.halfSize;
            oz = (oz / oLen) * s.halfSize;

            float cx = dx * 30.0F;
            float cy = dy * 30.0F;
            float cz = dz * 30.0F;

            builder.vertex(mat, cx - rx - ox, cy - ry - oy, cz - rz - oz).color(s.r, s.g, s.b, s.a).endVertex();
            builder.vertex(mat, cx - rx + ox, cy - ry + oy, cz - rz + oz).color(s.r, s.g, s.b, s.a).endVertex();
            builder.vertex(mat, cx + rx + ox, cy + ry + oy, cz + rz + oz).color(s.r, s.g, s.b, s.a).endVertex();
            builder.vertex(mat, cx + rx - ox, cy + ry - oy, cz + rz - oz).color(s.r, s.g, s.b, s.a).endVertex();
        }

        tesselator.end();

        RenderSystem.setShaderColor(1.0F, 1.0F, 1.0F, 1.0F);
        RenderSystem.enableCull();
        poseStack.popPose();
    }
}
