package com.realclimate.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.math.Axis;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import net.minecraft.client.renderer.FogRenderer;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.ShaderInstance;
import org.joml.Matrix4f;
import org.joml.Vector3f;

public final class RealStarField {

    private static VertexBuffer starVbo;
    private static boolean loaded = false;

    private RealStarField() {}

    public static void ensureBuilt() {
        if (loaded) {
            return;
        }
        loaded = true;
        try (InputStream in = RealStarField.class.getResourceAsStream("/assets/real_climate/sky/bsc5.dat")) {
            if (in == null) {
                return;
            }
            BufferBuilder builder = new BufferBuilder(262144);
            builder.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
            int count = 0;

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

                        // Яркость и размер откалиброваны под радиус сферы 20.0F
                        float brightness = (float) Math.max(0.30D, Math.min(1.0D, 1.15D - mag * 0.13D));
                        float halfSize = (float) Math.max(0.055D, Math.min(0.18D, 0.14D - mag * 0.014D));

                        addStarQuad(builder, new Vector3f(x, y, z), halfSize, rgb[0], rgb[1], rgb[2], brightness);
                        count++;
                    } catch (Exception ignored) {
                    }
                }
            }

            BufferBuilder.RenderedBuffer rendered = builder.end();
            if (count > 0) {
                starVbo = new VertexBuffer(VertexBuffer.Usage.STATIC);
                starVbo.bind();
                starVbo.upload(rendered);
                VertexBuffer.unbind();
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

    private static void addStarQuad(
        BufferBuilder builder, Vector3f dir, float halfSize, float r, float g, float b, float alpha
    ) {
        Vector3f up = Math.abs(dir.y) > 0.99F ? new Vector3f(1, 0, 0) : new Vector3f(0, 1, 0);
        Vector3f right = new Vector3f(dir).cross(up).normalize().mul(halfSize);
        Vector3f orthoUp = new Vector3f(right).cross(dir).normalize().mul(halfSize);

        // Радиус 20.0F гарантирует, что звезды НИКОГДА не обрежутся низкой дальностью прорисовки (zFar)
        Vector3f center = new Vector3f(dir).mul(20.0F);
        Vector3f v1 = new Vector3f(center).sub(right).sub(orthoUp);
        Vector3f v2 = new Vector3f(center).add(right).sub(orthoUp);
        Vector3f v3 = new Vector3f(center).add(right).add(orthoUp);
        Vector3f v4 = new Vector3f(center).sub(right).add(orthoUp);

        builder.vertex(v1.x, v1.y, v1.z).color(r, g, b, alpha).endVertex();
        builder.vertex(v4.x, v4.y, v4.z).color(r, g, b, alpha).endVertex();
        builder.vertex(v3.x, v3.y, v3.z).color(r, g, b, alpha).endVertex();
        builder.vertex(v2.x, v2.y, v2.z).color(r, g, b, alpha).endVertex();
    }

    public static void render(PoseStack poseStack, Matrix4f projectionMatrix, double latDeg, double lonDeg, float starAlpha) {
        ensureBuilt();
        if (starVbo == null || starAlpha <= 0.01F) {
            return;
        }

        double jd = System.currentTimeMillis() / 86_400_000.0D + 2440587.5D;
        double d = jd - 2451545.0D;
        double gmstDeg = (280.46061837D + 360.98564736629D * d) % 360.0D;
        double lstDeg = (gmstDeg + lonDeg + 360.0D) % 360.0D;

        poseStack.pushPose();
        poseStack.mulPose(Axis.XP.rotationDegrees((float) latDeg));
        poseStack.mulPose(Axis.ZP.rotationDegrees((float) lstDeg));

        // Отключаем туман и запись в буфер глубины, чтобы туман не съедал звезды
        FogRenderer.setupNoFog();
        RenderSystem.depthMask(false);
        RenderSystem.disableCull();
        RenderSystem.setShaderColor(1.0F, 1.0F, 1.0F, starAlpha);

        ShaderInstance shader = GameRenderer.getPositionColorShader();
        starVbo.bind();
        starVbo.drawWithShader(poseStack.last().pose(), projectionMatrix, shader);
        VertexBuffer.unbind();

        RenderSystem.setShaderColor(1.0F, 1.0F, 1.0F, 1.0F);
        RenderSystem.enableCull();
        RenderSystem.depthMask(true);
        poseStack.popPose();
    }
}
