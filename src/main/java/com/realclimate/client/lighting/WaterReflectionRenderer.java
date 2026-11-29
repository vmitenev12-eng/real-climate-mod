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
import org.joml.Vector3f;

@Mod.EventBusSubscriber(modid = "real_climate", value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class WaterReflectionRenderer {

    private WaterReflectionRenderer() {}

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
        float skyR = Mth.clamp((float) skyColor.x * 1.15F + 0.08F, 0.05F, 0.85F);
        float skyG = Mth.clamp((float) skyColor.y * 1.15F + 0.12F, 0.08F, 0.92F);
        float skyB = Mth.clamp((float) skyColor.z * 1.20F + 0.18F, 0.14F, 1.00F);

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

        float timeSec = (level.getGameTime() + event.getPartialTick()) * 0.07F;
        int baseX = Mth.floor(camPos.x);
        int baseY = Mth.floor(camPos.y);
        int baseZ = Mth.floor(camPos.z);

        boolean hasQuads = false;
        BlockPos.MutableBlockPos mPos = new BlockPos.MutableBlockPos();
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
                    if (Integer.compare(skyLight, 9) == -1) {
                        continue;
                    }

                    float shoreFade = computeShoreFade(level, mPos, wx, waterY, wz);
                    if (Float.compare(shoreFade, 0.05F) == -1) {
                        continue;
                    }

                    float y = waterY + 0.896F;
                    double toCamX = camPos.x - (wx + 0.5D);
                    double toCamY = camPos.y - y;
                    double toCamZ = camPos.z - (wz + 0.5D);
                    double distSq = toCamX * toCamX + toCamY * toCamY + toCamZ * toCamZ;
                    if (Double.compare(distSq, radius * radius) == 1 || Double.compare(toCamY, 0.08D) == -1) {
                        continue;
                    }

                    float dist = (float) Math.sqrt(distSq);
                    float distFade = 1.0F - Mth.clamp(dist / radius, 0.0F, 1.0F);
                    float cosTheta = Mth.clamp((float) (toCamY / Math.max(0.25D, dist)), 0.0F, 1.0F);
                    float fresnel = (float) Math.pow(1.0F - cosTheta, 3.0D);

                    float wave = Mth.sin(timeSec + wx * 0.42F + wz * 0.34F) * 0.5F
                        + Mth.cos(timeSec * 0.85F - wx * 0.28F + wz * 0.48F) * 0.5F;

                    float reflAlpha = fresnel * distFade * shoreFade * (0.18F + 0.03F * wave);

                    float specAlpha = 0.0F;
                    if (light.isActive()) {
                        Vector3f vDir = new Vector3f((float) toCamX, (float) toCamY, (float) toCamZ).normalize();
                        Vector3f hVec = new Vector3f(vDir).add(light.toLightDir).normalize();
                        float nDotH = Mth.clamp(hVec.y + wave * 0.045F, 0.0F, 1.0F);

                        float broadPath = (float) Math.pow(nDotH, 8.0D) * 0.36F;
                        float sharpGlint = (float) Math.pow(nDotH, 22.0D) * 0.82F;
                        float shimmer = 0.72F + 0.28F * Mth.sin(timeSec * 2.1F + wx * 0.95F + wz * 0.85F);
                        float effectiveLight = Math.max(light.intensity, light.isSun ? 0.50F : 0.22F);

                        specAlpha = (broadPath + sharpGlint) * effectiveLight * distFade * shoreFade * shimmer * (light.isSun ? 1.05F : 0.48F);
                    }

                    float totalAlpha = Mth.clamp(reflAlpha + specAlpha, 0.0F, 0.88F);
                    if (Float.compare(totalAlpha, 0.015F) != 1) {
                        continue;
                    }

                    float specWeight = Mth.clamp(specAlpha / Math.max(0.001F, totalAlpha), 0.0F, 1.0F);
                    float r = Mth.lerp(specWeight, skyR, light.r);
                    float g = Mth.lerp(specWeight, skyG, light.g);
                    float b = Mth.lerp(specWeight, skyB, light.b);

                    builder.vertex(matrix, wx, y, wz).color(r, g, b, totalAlpha).endVertex();
                    builder.vertex(matrix, wx, y, wz + 1.0F).color(r, g, b, totalAlpha).endVertex();
                    builder.vertex(matrix, wx + 1.0F, y, wz + 1.0F).color(r, g, b, totalAlpha).endVertex();
                    builder.vertex(matrix, wx + 1.0F, y, wz).color(r, g, b, totalAlpha).endVertex();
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
