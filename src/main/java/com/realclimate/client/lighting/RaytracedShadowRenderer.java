package com.realclimate.client.lighting;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.realclimate.climate.MiniBlockIntegration;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.common.Mod;
import org.joml.Matrix4f;
import org.joml.Vector3f;

/**
 * Только объёмные лучи света («просветы»). Старые тени-пятна (квадраты под блоками и круги под сущностями) удалены:
 * все тени теперь считает WorldShadowRenderer.
 */
@Mod.EventBusSubscriber(modid = "real_climate", value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class RaytracedShadowRenderer {

    private static final double MAX_RAY_TRACE_DIST = 96.0D;

    private static final class LightPortal {
        final Vec3 origin;
        final float halfWidth;
        final float maxLength;
        final float seed;

        LightPortal(Vec3 origin, float halfWidth, float maxLength, float seed) {
            this.origin = origin;
            this.halfWidth = halfWidth;
            this.maxLength = maxLength;
            this.seed = seed;
        }
    }

    private static final List<LightPortal> CACHED_LIGHT_PORTALS = new ArrayList<>(160);
    private static long lastPortalScanTick = -1L;

    private RaytracedShadowRenderer() {}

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
        if (level == null || mc.player == null) {
            return;
        }

        float partialTick = event.getPartialTick();
        CelestialLightVector.LightState light = CelestialLightVector.compute(partialTick);
        if (!light.isActive()) {
            return;
        }

        Camera camera = event.getCamera();
        Vec3 camPos = camera.getPosition();
        PoseStack poseStack = event.getPoseStack();

        int renderChunks = mc.options.getEffectiveRenderDistance();
        double maxShadowDist = Mth.clamp(renderChunks * 14.0D, 48.0D, 192.0D);

        poseStack.pushPose();
        poseStack.translate(-camPos.x, -camPos.y, -camPos.z);
        Matrix4f matrix = poseStack.last().pose();
        renderVolumetricLightShafts(level, camPos, camera, matrix, light, maxShadowDist, partialTick);
        poseStack.popPose();
    }

    private static void renderVolumetricLightShafts(
        ClientLevel level, Vec3 camPos, Camera camera, Matrix4f matrix,
        CelestialLightVector.LightState light, double maxShadowDist, float partialTick
    ) {
        BlockPos camBlock = BlockPos.containing(camPos);
        int camSky = level.getBrightness(LightLayer.SKY, camBlock);
        boolean underwater = Minecraft.getInstance().player != null && Minecraft.getInstance().player.isUnderWater();
        if (!underwater && Integer.compare(camSky, 6) == -1) {
            return;
        }

        Vector3f camLook = camera.getLookVector();
        float lookDotSun = camLook.dot(light.toLightDir);
        float viewCone = Mth.clamp((lookDotSun + 0.85F) / 1.65F, 0.42F, 1.0F);

        float effectiveIntensity = Math.max(light.intensity, light.isSun ? 0.58F : 0.28F);
        float baseRayAlpha = effectiveIntensity * viewCone * (light.isSun ? 0.115F : 0.065F);
        if (underwater) {
            baseRayAlpha *= 0.65F;
        }
        if (Float.compare(baseRayAlpha, 0.010F) != 1) {
            return;
        }

        long gameTick = level.getGameTime();
        if (gameTick - lastPortalScanTick >= 10L || Long.compare(gameTick, lastPortalScanTick) == -1) {
            lastPortalScanTick = gameTick;
            scanLightPortals(level, camPos, light.toLightDir, light.rayDir, maxShadowDist, underwater);
        }

        if (CACHED_LIGHT_PORTALS.isEmpty()) {
            return;
        }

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
        RenderSystem.setShader(GameRenderer::getPositionColorShader);

        float timeSec = (gameTick + partialTick) * 0.04F;
        float r = underwater ? Mth.lerp(0.45F, light.r, 0.42F) : light.r;
        float g = underwater ? Mth.lerp(0.45F, light.g, 0.86F) : light.g;
        float b = underwater ? Mth.lerp(0.45F, light.b, 0.96F) : light.b;

        boolean hasQuads = false;
        try {
            builder.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);

            Vector3f rayDir = light.rayDir;
            for (LightPortal portal : CACHED_LIGHT_PORTALS) {
                Vec3 origin = portal.origin;
                Vector3f toCam = new Vector3f(
                    (float) (camPos.x - origin.x),
                    (float) (camPos.y - origin.y),
                    (float) (camPos.z - origin.z)
                );
                float distToCam = toCam.length();
                float nearFade = Mth.clamp((distToCam - 1.5F) / 4.0F, 0.0F, 1.0F);
                float farFade = 1.0F - Mth.clamp(distToCam / (float) maxShadowDist, 0.0F, 1.0F);
                if (Float.compare(nearFade * farFade, 0.05F) != 1) {
                    continue;
                }

                Vector3f side = new Vector3f(rayDir).cross(toCam);
                if (Float.compare(side.lengthSquared(), 1e-5F) == -1) {
                    continue;
                }
                side.normalize();

                float shimmer = 0.86F + 0.14F * Mth.sin(timeSec + portal.seed + distToCam * 0.22F);
                float peakAlpha = Mth.clamp(baseRayAlpha * shimmer * nearFade * farFade, 0.0F, 0.115F);
                if (Float.compare(peakAlpha, 0.006F) != 1) {
                    continue;
                }

                float len = portal.maxLength;
                float midLen = len * 0.42F;
                float wTop = portal.halfWidth;
                float wMid = wTop * 1.45F;
                float wBot = wTop * 2.05F;

                float x0 = (float) origin.x;
                float y0 = (float) origin.y;
                float z0 = (float) origin.z;

                float xm = x0 + rayDir.x * midLen;
                float ym = y0 + rayDir.y * midLen;
                float zm = z0 + rayDir.z * midLen;

                float x1 = x0 + rayDir.x * len;
                float y1 = y0 + rayDir.y * len;
                float z1 = z0 + rayDir.z * len;

                emitFullBeamSegment(builder, matrix, x0, y0, z0, xm, ym, zm, side, wTop, wMid, r, g, b, 0.0F, peakAlpha);
                emitFullBeamSegment(builder, matrix, xm, ym, zm, x1, y1, z1, side, wMid, wBot, r, g, b, peakAlpha, 0.0F);
                hasQuads = true;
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
            RenderSystem.enableCull();
            RenderSystem.depthMask(true);
            RenderSystem.defaultBlendFunc();
            RenderSystem.disableBlend();
        }
    }

    private static void emitFullBeamSegment(
        BufferBuilder builder, Matrix4f matrix,
        float x0, float y0, float z0, float x1, float y1, float z1,
        Vector3f side, float w0, float w1,
        float r, float g, float b, float a0, float a1
    ) {
        builder.vertex(matrix, x0 - side.x * w0, y0 - side.y * w0, z0 - side.z * w0).color(r, g, b, 0.0F).endVertex();
        builder.vertex(matrix, x0, y0, z0).color(r, g, b, a0).endVertex();
        builder.vertex(matrix, x1, y1, z1).color(r, g, b, a1).endVertex();
        builder.vertex(matrix, x1 - side.x * w1, y1 - side.y * w1, z1 - side.z * w1).color(r, g, b, 0.0F).endVertex();

        builder.vertex(matrix, x0, y0, z0).color(r, g, b, a0).endVertex();
        builder.vertex(matrix, x0 + side.x * w0, y0 + side.y * w0, z0 + side.z * w0).color(r, g, b, 0.0F).endVertex();
        builder.vertex(matrix, x1 + side.x * w1, y1 + side.y * w1, z1 + side.z * w1).color(r, g, b, 0.0F).endVertex();
        builder.vertex(matrix, x1, y1, z1).color(r, g, b, a1).endVertex();
    }

    private static void scanLightPortals(
        ClientLevel level, Vec3 camPos, Vector3f toLight, Vector3f rayDir, double maxShadowDist, boolean underwater
    ) {
        CACHED_LIGHT_PORTALS.clear();
        int radius = Mth.clamp((int) (maxShadowDist * 0.55D), 24, 64);
        int baseX = Mth.floor(camPos.x) & ~3;
        int baseY = Mth.floor(camPos.y) & ~1;
        int baseZ = Mth.floor(camPos.z) & ~3;

        if (underwater) {
            for (int dx = -24; dx <= 24; dx += 4) {
                for (int dz = -24; dz <= 24; dz += 4) {
                    BlockPos surface = findWaterSurface(level, baseX + dx, baseY, baseZ + dz);
                    if (surface == null) {
                        continue;
                    }
                    int sky = level.getBrightness(LightLayer.SKY, surface.above());
                    if (Integer.compare(sky, 11) == -1) {
                        continue;
                    }
                    int hash = ((baseX + dx) * 73856093) ^ ((baseZ + dz) * 83492791);
                    if ((hash & 3) != 0) {
                        continue;
                    }
                    Vec3 origin = Vec3.atCenterOf(surface);
                    float beamLen = measureBeamLength(level, origin, rayDir, 11.0F);
                    if (Float.compare(beamLen, 2.5F) == 1) {
                        CACHED_LIGHT_PORTALS.add(new LightPortal(origin, 1.35F, beamLen, (baseX + dx) * 0.5F));
                    }
                    if (CACHED_LIGHT_PORTALS.size() >= 64) {
                        return;
                    }
                }
            }
            return;
        }

        for (int dx = -radius; dx <= radius; dx += 4) {
            for (int dy = -20; dy <= 22; dy += 2) {
                for (int dz = -radius; dz <= radius; dz += 4) {
                    int wx = baseX + dx;
                    int wy = baseY + dy;
                    int wz = baseZ + dz;
                    BlockPos pos = new BlockPos(wx, wy, wz);
                    BlockState state = level.getBlockState(pos);

                    int sky = level.getBrightness(LightLayer.SKY, pos);
                    if (Integer.compare(sky, 8) == -1) {
                        continue;
                    }

                    float portalWidth = 0.0F;
                    if (MiniBlockIntegration.isLikelyMiniBlock(state)) {
                        double gap = MiniBlockIntegration.openGapRatio(level, pos, Direction.UP);
                        if (Double.compare(gap, 0.20D) == 1 && Double.compare(gap, 0.96D) == -1) {
                            portalWidth = (float) (0.75D + gap * 0.85D);
                        }
                    } else if (state.getBlock() instanceof LeavesBlock) {
                        int hash = (wx * 73856093) ^ (wy * 19349663) ^ (wz * 83492791);
                        if ((hash & 1) == 0 && level.getBlockState(pos.below()).isAir()) {
                            portalWidth = 1.25F;
                        }
                    } else if (state.isAir()) {
                        BlockState n = level.getBlockState(pos.north());
                        BlockState s = level.getBlockState(pos.south());
                        BlockState e = level.getBlockState(pos.east());
                        BlockState w = level.getBlockState(pos.west());

                        boolean nearCanopy = (n.getBlock() instanceof LeavesBlock)
                            || (s.getBlock() instanceof LeavesBlock)
                            || (e.getBlock() instanceof LeavesBlock)
                            || (w.getBlock() instanceof LeavesBlock);

                        boolean nSolid = n.isSolidRender(level, pos.north());
                        boolean sSolid = s.isSolidRender(level, pos.south());
                        boolean eSolid = e.isSolidRender(level, pos.east());
                        boolean wSolid = w.isSolidRender(level, pos.west());
                        boolean roofAbove = level.getBlockState(pos.above()).isSolidRender(level, pos.above());

                        int hash = (wx * 297121507) ^ (wy * 1618033) ^ (wz * 433494437);
                        if (nearCanopy && (hash & 1) == 0) {
                            portalWidth = 1.40F;
                        } else if ((nSolid && sSolid) || (eSolid && wSolid) || (roofAbove && (nSolid || sSolid || eSolid || wSolid))) {
                            portalWidth = 1.15F;
                        }
                    }

                    if (Float.compare(portalWidth, 0.0F) != 1) {
                        continue;
                    }

                    Vec3 origin = Vec3.atCenterOf(pos);
                    if (isOccludedByTerrain(level, origin, toLight, MAX_RAY_TRACE_DIST)) {
                        continue;
                    }

                    float beamLen = measureBeamLength(level, origin, rayDir, 24.0F);
                    if (Float.compare(beamLen, 2.5F) == -1) {
                        continue;
                    }

                    float seed = (wx * 0.7F + wz * 1.3F);
                    CACHED_LIGHT_PORTALS.add(new LightPortal(origin, portalWidth, beamLen, seed));
                    if (CACHED_LIGHT_PORTALS.size() >= 140) {
                        return;
                    }
                }
            }
        }
    }

    private static BlockPos findWaterSurface(ClientLevel level, int x, int startY, int z) {
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos(x, startY, z);
        for (int dy = 0; dy <= 16; dy++) {
            pos.setY(startY + dy);
            if (level.getFluidState(pos).isEmpty()) {
                if (dy > 0) {
                    return pos.below().immutable();
                }
                return null;
            }
        }
        return null;
    }

    private static float measureBeamLength(ClientLevel level, Vec3 start, Vector3f rayDir, float maxLen) {
        Vec3 end = start.add(rayDir.x * maxLen, rayDir.y * maxLen, rayDir.z * maxLen);
        ClipContext ctx = new ClipContext(start, end, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, null);
        BlockHitResult hit = level.clip(ctx);
        if (hit.getType() == HitResult.Type.MISS) {
            return maxLen;
        }
        return (float) start.distanceTo(hit.getLocation());
    }

    private static boolean isOccludedByTerrain(ClientLevel level, Vec3 start, Vector3f toLight, double maxDist) {
        Vec3 end = start.add(toLight.x * maxDist, toLight.y * maxDist, toLight.z * maxDist);
        ClipContext ctx = new ClipContext(
            start, end,
            ClipContext.Block.VISUAL,
            ClipContext.Fluid.NONE,
            null
        );
        BlockHitResult hit = level.clip(ctx);
        if (hit.getType() == HitResult.Type.MISS) {
            return false;
        }
        BlockPos hitPos = hit.getBlockPos();
        BlockState hitState = level.getBlockState(hitPos);
        if (hitState.getBlock() instanceof LeavesBlock) {
            return false;
        }
        if (MiniBlockIntegration.isLikelyMiniBlock(hitState)) {
            return Double.compare(MiniBlockIntegration.openGapRatio(level, hitPos, hit.getDirection()), 0.25D) == -1;
        }
        return true;
    }
}
