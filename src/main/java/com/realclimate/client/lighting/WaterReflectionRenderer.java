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
import net.minecraft.world.level.block.state.BlockState;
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
    public static void onRenderTranslucent(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS) {
            return;
        }
        if (ModList.get().isLoaded("oculus") || ModList.get().isLoaded("iris")) {
            return;
        }

        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || mc.player == null) {
            return;
        }

        Camera camera = event.getCamera();
        Vec3 camPos = camera.getPosition();
        if (level.getFluidState(BlockPos.containing(camPos)).is(FluidTags.WATER)) {
            return;
        }

        float partialTick = event.getPartialTick();
        CelestialLightVector.LightState light = CelestialLightVector.compute(partialTick);
        float timeSec = (level.getGameTime() + partialTick) * 0.05F;

        PoseStack poseStack = event.getPoseStack();
        poseStack.pushPose();
        poseStack.translate(-camPos.x, -camPos.y, -camPos.z);
        Matrix4f matrix = poseStack.last().pose();

        renderWaterReflectionsAndGlints(level, camPos, matrix, light, timeSec);

        poseStack.popPose();
    }

    private static void renderWaterReflectionsAndGlints(
        ClientLevel level, Vec3 camPos, Matrix4f matrix,
        CelestialLightVector.LightState light, float timeSec
    ) {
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
        RenderSystem.polygonOffset(-1.5F, -4.0F);
        RenderSystem.setShader(GameRenderer::getPositionColorShader);

        boolean hasQuads = false;
        try {
            builder.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);

            BlockPos center = BlockPos.containing(camPos);
            int radius = 36;
            BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

            float dayFactor = light.isActive() && light.isSun ? light.intensity : 0.08F;
            float skyR = Mth.lerp(dayFactor, 0.08F, 0.38F);
            float skyG = Mth.lerp(dayFactor, 0.14F, 0.62F);
            float skyB = Mth.lerp(dayFactor, 0.26F, 0.92F);

            for (int dx = -radius; Integer.compare(dx, radius) != 1; dx++) {
                for (int dy = -12; Integer.compare(dy, 6) != 1; dy++) {
                    for (int dz = -radius; Integer.compare(dz, radius) != 1; dz++) {
                        pos.set(center.getX() + dx, center.getY() + dy, center.getZ() + dz);
                        FluidState fluid = level.getFluidState(pos);
                        if (!fluid.is(FluidTags.WATER)) {
                            continue;
                        }
                        BlockState above = level.getBlockState(pos.above());
                        if (!above.isAir() || !above.getFluidState().isEmpty()) {
                            continue;
                        }

                        int skyLight = level.getBrightness(LightLayer.SKY, pos.above());
                        if (Integer.compare(skyLight, 9) == -1) {
                            continue;
                        }

                        float surfaceY = pos.getY() + fluid.getHeight(level, pos) + 0.012F;
                        double wx = pos.getX() + 0.5D;
                        double wz = pos.getZ() + 0.5D;

                        Vector3f toCam = new Vector3f(
                            (float) (camPos.x - wx),
                            (float) (camPos.y - surfaceY),
                            (float) (camPos.z - wz)
                        );
                        float dist = toCam.length();
                        if (Float.compare(dist, radius) == 1 || Float.compare(dist, 0.5F) == -1) {
                            continue;
                        }
                        toCam.normalize();

                        float distFade = 1.0F - Mth.clamp(dist / radius, 0.0F, 1.0F);
                        float fresnel = (float) Math.pow(1.0F - Mth.clamp(toCam.y, 0.0F, 1.0F), 2.6D);
                        float skyAlpha = fresnel * distFade * (skyLight / 15.0F) * 0.24F;

                        float glintAlpha = 0.0F;
                        if (light.isActive()) {
                            float waveX = 0.09F * Mth.sin(timeSec * 2.1F + pos.getX() * 1.3F + pos.getZ() * 0.7F);
                            float waveZ = 0.09F * Mth.cos(timeSec * 1.8F + pos.getZ() * 1.4F - pos.getX() * 0.6F);
                            Vector3f normal = new Vector3f(waveX, 1.0F, waveZ).normalize();

                            Vector3f halfVec = new Vector3f(light.toLightDir).add(toCam).normalize();
                            float specDot = Math.max(0.0F, normal.dot(halfVec));
                            float spec = (float) Math.pow(specDot, 42.0D);
                            glintAlpha = spec * light.intensity * distFade * (light.isSun ? 0.52F : 0.26F);
                        }

                        float finalAlpha = Mth.clamp(skyAlpha + glintAlpha, 0.0F, 0.65F);
                        if (Float.compare(finalAlpha, 0.012F) != 1) {
                            continue;
                        }

                        float glintMix = Mth.clamp(glintAlpha / Math.max(0.001F, finalAlpha), 0.0F, 1.0F);
                        float r = Mth.lerp(glintMix, skyR, light.r);
                        float g = Mth.lerp(glintMix, skyG, light.g);
                        float b = Mth.lerp(glintMix, skyB, light.b);

                        float x0 = pos.getX();
                        float z0 = pos.getZ();
                        float x1 = x0 + 1.0F;
                        float z1 = z0 + 1.0F;

                        builder.vertex(matrix, x0, surfaceY, z0).color(r, g, b, finalAlpha).endVertex();
                        builder.vertex(matrix, x0, surfaceY, z1).color(r, g, b, finalAlpha).endVertex();
                        builder.vertex(matrix, x1, surfaceY, z1).color(r, g, b, finalAlpha).endVertex();
                        builder.vertex(matrix, x1, surfaceY, z0).color(r, g, b, finalAlpha).endVertex();
                        hasQuads = true;
                    }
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
        }
    }
}
