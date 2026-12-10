package com.realclimate.client.lighting;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.common.Mod;
import org.joml.Matrix4f;

/**
 * Блики и отражение неба на воде. Цвет и прозрачность считаются в каждом углу клетки отдельно, поэтому
 * переходы между клетками плавные (раньше была одна яркость на блок - квадратные «ступеньки»).
 * Блик состоит из узкой пораженной полосы «дорожки» и мелких искорок на наклонах волн.
 */
@Mod.EventBusSubscriber(modid = "real_climate", value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class WaterReflectionRenderer {

    private static final float[] OUT = new float[4];

    // контекст расчёта на текущий кадр
    private static double cX;
    private static double cY;
    private static double cZ;
    private static float cTime;
    private static float cLx;
    private static float cLy;
    private static float cLz;
    private static float cInt;
    private static float cLr;
    private static float cLg;
    private static float cLb;
    private static float cSkyR;
    private static float cSkyG;
    private static float cSkyB;
    private static float cRadius;
    private static boolean cLit;
    private static boolean cSun;

    private WaterReflectionRenderer() {}

    /** Цвет и прозрачность блика в одной точке поверхности воды. Результат - в OUT (r,g,b,a). */
    private static void shade(double px, double py, double pz, float shore) {
        double tx = cX - px;
        double ty = cY - py;
        double tz = cZ - pz;
        double dist = Math.sqrt(tx * tx + ty * ty + tz * tz);
        if (ty < 0.08D || dist > cRadius) {
            OUT[3] = 0.0F;
            return;
        }
        double inv = 1.0D / Math.max(0.25D, dist);
        float cosT = (float) Math.min(1.0D, Math.max(0.0D, ty * inv));
        float f1 = 1.0F - cosT;
        float fres = f1 * f1 * f1;
        float distFade = 1.0F - (float) (dist / cRadius);

        // волны: высота H и её наклон по x и z (наклон даёт мелкие искорки, а не широкие полосы)
        float a1 = cTime + (float) (px * 0.42D + pz * 0.34D);
        float a2 = cTime * 0.85F - (float) (px * 0.28D) + (float) (pz * 0.48D);
        float a3 = cTime * 1.3F + (float) (px * 0.9D - pz * 0.7D);
        float h = 0.5F * Mth.sin(a1) + 0.5F * Mth.cos(a2) + 0.25F * Mth.sin(a3);
        float k = 0.30F;
        float sx = k * (0.21F * Mth.cos(a1) + 0.14F * Mth.sin(a2) + 0.225F * Mth.cos(a3));
        float sz = k * (0.17F * Mth.cos(a1) - 0.24F * Mth.sin(a2) - 0.175F * Mth.cos(a3));

        float reflAlpha = fres * distFade * shore * (0.14F + 0.035F * h);

        float specAlpha = 0.0F;
        if (cLit) {
            float vx = (float) (tx * inv);
            float vy = (float) (ty * inv);
            float vz = (float) (tz * inv);
            float hx = vx + cLx;
            float hy = vy + cLy;
            float hz = vz + cLz;
            float hl = (float) Math.sqrt(hx * hx + hy * hy + hz * hz);
            if (hl > 1.0e-4F) {
                hx /= hl;
                hy /= hl;
                hz /= hl;
                float nl = (float) (1.0D / Math.sqrt(1.0D + sx * sx + sz * sz));
                float nDotH = Math.max(0.0F, Math.min(1.0F, (hy + sx * hx + sz * hz) * nl));
                float p2 = nDotH * nDotH;
                float p4 = p2 * p2;
                float p8 = p4 * p4;
                float p16 = p8 * p8;
                float p32 = p16 * p16;
                float p64 = p32 * p32;
                float broad = p16 * 0.10F + p32 * 0.16F;
                float glint = p64 * 0.70F;
                float shimmer = 0.80F + 0.20F * Mth.sin(cTime * 2.1F + (float) (px * 0.95D + pz * 0.85D));
                float eff = Math.max(cInt, cSun ? 0.50F : 0.22F);
                specAlpha = (broad + glint) * eff * distFade * shore * shimmer * (cSun ? 1.0F : 0.5F);
            }
        }

        float total = Math.min(0.70F, reflAlpha + specAlpha);
        if (total < 0.004F) {
            OUT[3] = 0.0F;
            return;
        }
        float w = Math.min(1.0F, specAlpha / Math.max(0.001F, total));
        OUT[0] = cSkyR + (cLr - cSkyR) * w;
        OUT[1] = cSkyG + (cLg - cSkyG) * w;
        OUT[2] = cSkyB + (cLb - cSkyB) * w;
        OUT[3] = total;
    }

    @SubscribeEvent
    public static void onRenderLevelStage(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS) {
            return;
        }
        if (ModList.get().isLoaded("oculus") || ModList.get().isLoaded("iris")) {
            return;
        }

        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || mc.player == null || mc.player.isUnderWater()) {
            return;
        }

        Camera camera = event.getCamera();
        Vec3 camPos = camera.getPosition();
        CelestialLightVector.LightState light = CelestialLightVector.compute(event.getPartialTick());

        int renderChunks = mc.options.getEffectiveRenderDistance();
        int radius = Mth.clamp(renderChunks * 6, 32, 80);

        Vec3 skyColor = level.getSkyColor(camPos, event.getPartialTick());
        cSkyR = Mth.clamp((float) skyColor.x * 1.15F + 0.08F, 0.05F, 0.85F);
        cSkyG = Mth.clamp((float) skyColor.y * 1.15F + 0.12F, 0.08F, 0.92F);
        cSkyB = Mth.clamp((float) skyColor.z * 1.20F + 0.18F, 0.14F, 1.00F);
        cX = camPos.x;
        cY = camPos.y;
        cZ = camPos.z;
        cRadius = radius;
        cTime = (level.getGameTime() + event.getPartialTick()) * 0.07F;
        cLit = light.isActive();
        cSun = light.isSun;
        cInt = light.intensity;
        cLx = light.toLightDir.x;
        cLy = light.toLightDir.y;
        cLz = light.toLightDir.z;
        cLr = light.r;
        cLg = light.g;
        cLb = light.b;

        PoseStack poseStack = event.getPoseStack();
        poseStack.pushPose();
        poseStack.translate(-camPos.x, -camPos.y, -camPos.z);
        Matrix4f matrix = poseStack.last().pose();

        Tesselator tesselator = Tesselator.getInstance();
        BufferBuilder builder = tesselator.getBuilder();
        if (builder.building()) {
            try {
                builder.end();
            } catch (Exception ignored) {
            }
        }

        RenderSystem.enableBlend();
        RenderSystem.blendFunc(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE);
        RenderSystem.depthMask(false);
        RenderSystem.disableCull();
        RenderSystem.enablePolygonOffset();
        RenderSystem.polygonOffset(-3.5F, -14.0F);
        RenderSystem.setShader(GameRenderer::getPositionColorShader);

        int baseX = Mth.floor(camPos.x);
        int baseY = Mth.floor(camPos.y);
        int baseZ = Mth.floor(camPos.z);

        boolean hasQuads = false;
        BlockPos.MutableBlockPos mPos = new BlockPos.MutableBlockPos();
        float[] c = new float[16];
        try {
            builder.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);

            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    int wx = baseX + dx;
                    int wz = baseZ + dz;

                    int waterY = findSurfaceY(level, mPos, wx, baseY, wz);
                    if (waterY == Integer.MIN_VALUE) {
                        continue;
                    }

                    mPos.set(wx, waterY + 1, wz);
                    int skyLight = level.getBrightness(LightLayer.SKY, mPos);
                    if (skyLight < 9) {
                        continue;
                    }

                    float shore = computeShoreFade(level, mPos, wx, waterY, wz);
                    if (shore < 0.05F) {
                        continue;
                    }

                    double ddx = camPos.x - (wx + 0.5D);
                    double ddz = camPos.z - (wz + 0.5D);
                    if (ddx * ddx + ddz * ddz > (double) radius * radius) {
                        continue;
                    }

                    float y = waterY + 0.896F;
                    shade(wx, y, wz, shore);
                    System.arraycopy(OUT, 0, c, 0, 4);
                    shade(wx, y, wz + 1.0D, shore);
                    System.arraycopy(OUT, 0, c, 4, 4);
                    shade(wx + 1.0D, y, wz + 1.0D, shore);
                    System.arraycopy(OUT, 0, c, 8, 4);
                    shade(wx + 1.0D, y, wz, shore);
                    System.arraycopy(OUT, 0, c, 12, 4);

                    if (c[3] < 0.006F && c[7] < 0.006F && c[11] < 0.006F && c[15] < 0.006F) {
                        continue;
                    }

                    builder.vertex(matrix, wx, y, wz).color(c[0], c[1], c[2], c[3]).endVertex();
                    builder.vertex(matrix, wx, y, wz + 1.0F).color(c[4], c[5], c[6], c[7]).endVertex();
                    builder.vertex(matrix, wx + 1.0F, y, wz + 1.0F).color(c[8], c[9], c[10], c[11]).endVertex();
                    builder.vertex(matrix, wx + 1.0F, y, wz).color(c[12], c[13], c[14], c[15]).endVertex();
                    hasQuads = true;
                }
            }

            if (hasQuads) {
                tesselator.end();
            } else {
                try {
                    builder.end();
                } catch (Exception ignored) {
                }
            }
        } finally {
            if (builder.building()) {
                try {
                    builder.end();
                } catch (Exception ignored) {
                }
            }
            RenderSystem.disablePolygonOffset();
            RenderSystem.enableCull();
            RenderSystem.depthMask(true);
            RenderSystem.defaultBlendFunc();
            RenderSystem.disableBlend();
            poseStack.popPose();
        }
    }

    private static float computeShoreFade(ClientLevel level, BlockPos.MutableBlockPos pos, int wx, int wy, int wz) {
        int waterNeighbors = 0;
        pos.set(wx + 1, wy, wz);
        if (level.getFluidState(pos).is(FluidTags.WATER)) waterNeighbors++;
        pos.set(wx - 1, wy, wz);
        if (level.getFluidState(pos).is(FluidTags.WATER)) waterNeighbors++;
        pos.set(wx, wy, wz + 1);
        if (level.getFluidState(pos).is(FluidTags.WATER)) waterNeighbors++;
        pos.set(wx, wy, wz - 1);
        if (level.getFluidState(pos).is(FluidTags.WATER)) waterNeighbors++;

        return 0.25F + 0.1875F * waterNeighbors;
    }

    private static int findSurfaceY(ClientLevel level, BlockPos.MutableBlockPos pos, int x, int camY, int z) {
        int startY = Mth.clamp(camY + 6, level.getMinBuildHeight() + 1, level.getMaxBuildHeight() - 2);
        int endY = Math.max(level.getMinBuildHeight(), camY - 32);
        for (int y = startY; y >= endY; y--) {
            pos.set(x, y, z);
            FluidState fs = level.getFluidState(pos);
            if (fs.is(FluidTags.WATER) && fs.isSource()) {
                pos.set(x, y + 1, z);
                if (level.getFluidState(pos).isEmpty() && level.getBlockState(pos).isAir()) {
                    return y;
                }
                return Integer.MIN_VALUE;
            }
        }
        return Integer.MIN_VALUE;
    }
}
