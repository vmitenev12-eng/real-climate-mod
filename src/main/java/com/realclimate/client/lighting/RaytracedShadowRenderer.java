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
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.common.Mod;
import org.joml.Matrix4f;
import org.joml.Vector3f;

@Mod.EventBusSubscriber(modid = "real_climate", value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class RaytracedShadowRenderer {

    private static final double MAX_SHADOW_DISTANCE = 48.0D;
    private static final double MAX_RAY_TRACE_DIST = 44.0D;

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

    private static final List<LightPortal> CACHED_LIGHT_PORTALS = new ArrayList<>(48);
    private static long lastPortalScanTick = -1L;

    private RaytracedShadowRenderer() {}

    @SubscribeEvent
    public static void onRenderLevelStage(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_ENTITIES) {
            return;
        }
        if (ModList.get().isLoaded("oculus") || ModList.get().isLoaded("iris")) {
            return;
        }

        float partialTick = event.getPartialTick();
        CelestialLightVector.LightState light = CelestialLightVector.compute(partialTick);
        if (!light.isActive()) {
            return;
        }

        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || mc.player == null) {
            return;
        }

        Camera camera = event.getCamera();
        Vec3 camPos = camera.getPosition();
        PoseStack poseStack = event.getPoseStack();

        poseStack.pushPose();
        poseStack.translate(-camPos.x, -camPos.y, -camPos.z);
        Matrix4f matrix = poseStack.last().pose();

        renderDirectionalShadows(level, mc.player, camPos, matrix, light, partialTick);
        renderVolumetricLightShafts(level, camPos, camera, matrix, light, partialTick);

        poseStack.popPose();
    }
        private static void renderDirectionalShadows(
        ClientLevel level, Entity viewer, Vec3 camPos, Matrix4f matrix,
        CelestialLightVector.LightState light, float partialTick
    ) {
        Vector3f toLight = light.toLightDir;
        float safeY = Math.max(0.18F, toLight.y);
        float projScaleX = -toLight.x / safeY;
        float projScaleZ = -toLight.z / safeY;

        float baseShadowAlpha = Mth.clamp(light.intensity * (light.isSun ? 0.44F : 0.24F), 0.0F, 0.48F);
        if (Float.compare(baseShadowAlpha, 0.02F) != 1) {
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
        RenderSystem.blendFuncSeparate(
            GlStateManager.SourceFactor.SRC_ALPHA,
            GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA,
            GlStateManager.SourceFactor.ONE,
            GlStateManager.DestFactor.ZERO
        );
        RenderSystem.depthMask(false);
        RenderSystem.disableCull();
        RenderSystem.enablePolygonOffset();
        RenderSystem.polygonOffset(-1.5F, -4.0F);
        RenderSystem.setShader(GameRenderer::getPositionColorShader);

        boolean hasVertices = false;
        try {
            builder.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);

            AABB searchBox = new AABB(camPos, camPos).inflate(MAX_SHADOW_DISTANCE);
            for (Entity entity : level.getEntities(null, searchBox)) {
                if (entity == viewer && Minecraft.getInstance().options.getCameraType().isFirstPerson()) {
                    continue;
                }
                if (entity.isInvisible()) {
                    continue;
                }
                double distSq = entity.distanceToSqr(camPos);
                if (Double.compare(distSq, MAX_SHADOW_DISTANCE * MAX_SHADOW_DISTANCE) == 1) {
                    continue;
                }

                float distFade = 1.0F - Mth.clamp((float) (Math.sqrt(distSq) / MAX_SHADOW_DISTANCE), 0.0F, 1.0F);
                float alpha = baseShadowAlpha * distFade;
                if (Float.compare(alpha, 0.015F) != 1) {
                    continue;
                }

                AABB box = entity.getBoundingBoxForCulling();
                double lerpX = Mth.lerp(partialTick, entity.xOld, entity.getX()) - entity.getX();
                double lerpY = Mth.lerp(partialTick, entity.yOld, entity.getY()) - entity.getY();
                double lerpZ = Mth.lerp(partialTick, entity.zOld, entity.getZ()) - entity.getZ();
                box = box.move(lerpX, lerpY, lerpZ);

                if (isOccludedByTerrain(level, new Vec3(entity.getX(), box.maxY + 0.2D, entity.getZ()), toLight, 24.0D)) {
                    alpha *= 0.30F;
                }

                if (emitSoftBoxShadow(level, builder, matrix, box, projScaleX, projScaleZ, alpha)) {
                    hasVertices = true;
                }
            }

            BlockPos centerPos = BlockPos.containing(camPos);
            int miniRadius = 18;
            BlockPos.MutableBlockPos mPos = new BlockPos.MutableBlockPos();
            for (int dx = -miniRadius; dx <= miniRadius; dx++) {
                for (int dy = -6; dy <= 10; dy++) {
                    for (int dz = -miniRadius; dz <= miniRadius; dz++) {
                        mPos.set(centerPos.getX() + dx, centerPos.getY() + dy, centerPos.getZ() + dz);
                        BlockState state = level.getBlockState(mPos);
                        if (state.isAir() || !state.getFluidState().isEmpty() || state.getBlock() instanceof LeavesBlock) {
                            continue;
                        }
                        boolean isMini = MiniBlockIntegration.isLikelyMiniBlock(state);
                        if (!isMini && state.isCollisionShapeFullBlock(level, mPos)) {
                            continue;
                        }
                        VoxelShape shape = state.getShape(level, mPos);
                        if (shape.isEmpty()) {
                            continue;
                        }
                        double shapeHeight = shape.max(Direction.Axis.Y) - shape.min(Direction.Axis.Y);
                        if (!isMini && Double.compare(shapeHeight, 0.28D) == -1) {
                            continue;
                        }
                        int skyLight = level.getBrightness(LightLayer.SKY, mPos.above());
                        if (skyLight != 15 && skyLight != 14 && skyLight != 13 && skyLight != 12 && skyLight != 11 && skyLight != 10) {
                            continue;
                        }

                        double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
                        float fade = 1.0F - Mth.clamp((float) (dist / miniRadius), 0.0F, 1.0F);
                        float alpha = baseShadowAlpha * 0.85F * fade;
                        if (Float.compare(alpha, 0.02F) != 1) {
                            continue;
                        }

                        for (AABB subBox : shape.toAabbs()) {
                            if (Double.compare(subBox.getYsize(), 0.15D) == -1) {
                                continue;
                            }
                            AABB worldBox = subBox.move(mPos.getX(), mPos.getY(), mPos.getZ());
                            if (emitSoftBoxShadow(level, builder, matrix, worldBox, projScaleX, projScaleZ, alpha)) {
                                hasVertices = true;
                            }
                        }
                    }
                }
            }

            if (hasVertices) {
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
            RenderSystem.disableBlend();
        }
    }
    private static boolean emitSoftBoxShadow(
        ClientLevel level, BufferBuilder builder, Matrix4f matrix,
        AABB box, float projScaleX, float projScaleZ, float alpha
    ) {
        double centerX = (box.minX + box.maxX) * 0.5D;
        double centerZ = (box.minZ + box.maxZ) * 0.5D;
        double h = box.getYsize();

        double midShiftX = projScaleX * (h * 0.5D);
        double midShiftZ = projScaleZ * (h * 0.5D);
        double groundY = findGroundY(level, centerX + midShiftX, box.minY + 0.45D, centerZ + midShiftZ);
        if (Double.isNaN(groundY)) {
            return false;
        }

        float y = (float) (groundY + 0.015D);
        float bottomHeight = (float) Math.max(0.0D, box.minY - groundY);
        float topHeight = (float) Math.max(0.05D, box.maxY - groundY);

        float bShiftX = projScaleX * bottomHeight;
        float bShiftZ = projScaleZ * bottomHeight;
        float tShiftX = projScaleX * topHeight;
        float tShiftZ = projScaleZ * topHeight;

        float minX = (float) Math.min(box.minX + bShiftX, box.minX + tShiftX);
        float maxX = (float) Math.max(box.maxX + bShiftX, box.maxX + tShiftX);
        float minZ = (float) Math.min(box.minZ + bShiftZ, box.minZ + tShiftZ);
        float maxZ = (float) Math.max(box.maxZ + bShiftZ, box.maxZ + tShiftZ);

        // Добавляем плавную полутень по периметру (размытие зависит от высоты объекта над землёй)
        float penumbra = Mth.clamp(0.14F + topHeight * 0.045F, 0.14F, 0.45F);
        float oMinX = minX - penumbra;
        float oMaxX = maxX + penumbra;
        float oMinZ = minZ - penumbra;
        float oMaxZ = maxZ + penumbra;

        float sr = 0.04F;
        float sg = 0.06F;
        float sb = 0.13F;

        // 1. Внутреннее ядро тени
        builder.vertex(matrix, minX, y, minZ).color(sr, sg, sb, alpha).endVertex();
        builder.vertex(matrix, minX, y, maxZ).color(sr, sg, sb, alpha).endVertex();
        builder.vertex(matrix, maxX, y, maxZ).color(sr, sg, sb, alpha).endVertex();
        builder.vertex(matrix, maxX, y, minZ).color(sr, sg, sb, alpha).endVertex();

        // 2. Внешняя мягкая полутень (растворяется в 0.0 на краях)
        builder.vertex(matrix, oMinX, y, oMinZ).color(sr, sg, sb, 0.0F).endVertex();
        builder.vertex(matrix, oMinX, y, oMaxZ).color(sr, sg, sb, 0.0F).endVertex();
        builder.vertex(matrix, minX, y, maxZ).color(sr, sg, sb, alpha).endVertex();
        builder.vertex(matrix, minX, y, minZ).color(sr, sg, sb, alpha).endVertex();

        builder.vertex(matrix, maxX, y, minZ).color(sr, sg, sb, alpha).endVertex();
        builder.vertex(matrix, maxX, y, maxZ).color(sr, sg, sb, alpha).endVertex();
        builder.vertex(matrix, oMaxX, y, oMaxZ).color(sr, sg, sb, 0.0F).endVertex();
        builder.vertex(matrix, oMaxX, y, oMinZ).color(sr, sg, sb, 0.0F).endVertex();

        builder.vertex(matrix, minX, y, oMinZ).color(sr, sg, sb, 0.0F).endVertex();
        builder.vertex(matrix, minX, y, minZ).color(sr, sg, sb, alpha).endVertex();
        builder.vertex(matrix, maxX, y, minZ).color(sr, sg, sb, alpha).endVertex();
        builder.vertex(matrix, maxX, y, oMinZ).color(sr, sg, sb, 0.0F).endVertex();

        builder.vertex(matrix, minX, y, maxZ).color(sr, sg, sb, alpha).endVertex();
        builder.vertex(matrix, minX, y, oMaxZ).color(sr, sg, sb, 0.0F).endVertex();
        builder.vertex(matrix, maxX, y, oMaxZ).color(sr, sg, sb, 0.0F).endVertex();
        builder.vertex(matrix, maxX, y, maxZ).color(sr, sg, sb, alpha).endVertex();
        return true;
    }

    private static double findGroundY(ClientLevel level, double x, double startY, double z) {
        int bx = Mth.floor(x);
        int bz = Mth.floor(z);
        int startBy = Mth.floor(startY);
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos(bx, startBy, bz);

        for (int dy = 0; dy <= 16; dy++) {
            pos.setY(startBy - dy);
            BlockState state = level.getBlockState(pos);
            // Пропускаем воздух, жидкости и листву деревьев, чтобы тени не прыгали на макушки елей
            if (state.isAir() || !state.getFluidState().isEmpty() || state.getBlock() instanceof LeavesBlock) {
                continue;
            }
            VoxelShape shape = state.getCollisionShape(level, pos);
            if (!shape.isEmpty()) {
                double top = pos.getY() + shape.max(Direction.Axis.Y);
                if (Double.compare(top, startY + 0.35D) != 1) {
                    return top;
                }
            }
        }
        return Double.NaN;
    }

    private static void renderVolumetricLightShafts(
        ClientLevel level, Vec3 camPos, Camera camera, Matrix4f matrix,
        CelestialLightVector.LightState light, float partialTick
    ) {
        Vector3f camLook = camera.getLookVector();
        // Рассеяние Ми: лучи видны только когда игрок смотрит в сторону светила или сбоку от проёма
        float lookDotSun = camLook.dot(light.toLightDir);
        float viewCone = Mth.clamp((lookDotSun + 0.35F) / 1.15F, 0.0F, 1.0F);
        if (Float.compare(viewCone, 0.04F) != 1) {
            return;
        }

        // Наиболее выраженные лучи на рассвете, закате и в лесу/помещениях
        float angleFactor = 1.0F - Mth.clamp(Math.abs(light.toLightDir.y - 0.36F) / 0.64F, 0.0F, 0.72F);
        float baseRayAlpha = light.intensity * angleFactor * viewCone * (light.isSun ? 0.13F : 0.07F);
        if (Float.compare(baseRayAlpha, 0.01F) != 1) {
            return;
        }

        long gameTick = level.getGameTime();
        if (gameTick - lastPortalScanTick >= 6L || Long.compare(gameTick, lastPortalScanTick) == -1) {
            lastPortalScanTick = gameTick;
            scanLightPortals(level, camPos, light.toLightDir, light.rayDir);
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

        float timeSec = (gameTick + partialTick) * 0.05F;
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
                if (Float.compare(distToCam, 1.5F) == -1) {
                    continue;
                }

                Vector3f side = new Vector3f(rayDir).cross(toCam);
                if (Float.compare(side.lengthSquared(), 1e-5F) == -1) {
                    continue;
                }
                side.normalize();

                // Лёгкий перелив света при движении камеры и смене угла обзора
                float shimmer = 0.82F + 0.18F * Mth.sin(timeSec * 1.4F + portal.seed + distToCam * 0.35F);
                float peakAlpha = Mth.clamp(baseRayAlpha * shimmer, 0.0F, 0.22F);
                if (Float.compare(peakAlpha, 0.008F) != 1) {
                    continue;
                }

                float len = portal.maxLength;
                float midLen = len * 0.22F;
                float wTop = portal.halfWidth;
                float wMid = wTop * 1.18F;
                float wBot = wTop * 1.48F;

                float x0 = (float) origin.x;
                float y0 = (float) origin.y;
                float z0 = (float) origin.z;

                float xm = x0 + rayDir.x * midLen;
                float ym = y0 + rayDir.y * midLen;
                float zm = z0 + rayDir.z * midLen;

                float x1 = x0 + rayDir.x * len;
                float y1 = y0 + rayDir.y * len;
                float z1 = z0 + rayDir.z * len;

                // Мягкий профиль: 0.0 по краям и у истока -> мягкое ядро в центре -> 0.0 у земли
                // Верхний переход (от 0.0 к ядру peakAlpha)
                emitSoftBeamSegment(builder, matrix, x0, y0, z0, xm, ym, zm, side, wTop, wMid, light.r, light.g, light.b, 0.0F, peakAlpha);
                // Нижний переход (от ядра peakAlpha к 0.0 у земли)
                emitSoftBeamSegment(builder, matrix, xm, ym, zm, x1, y1, z1, side, wMid, wBot, light.r, light.g, light.b, peakAlpha, 0.0F);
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

    private static void emitSoftBeamSegment(
        BufferBuilder builder, Matrix4f matrix,
        float x0, float y0, float z0, float x1, float y1, float z1,
        Vector3f side, float w0, float w1,
        float r, float g, float b, float a0, float a1
    ) {
        // Левое крыло (от 0.0 на краю до центрального ядра)
        builder.vertex(matrix, x0, y0, z0).color(r, g, b, a0).endVertex();
        builder.vertex(matrix, x0 + side.x * w0, y0 + side.y * w0, z0 + side.z * w0).color(r, g, b, 0.0F).endVertex();
        builder.vertex(matrix, x1 + side.x * w1, y1 + side.y * w1, z1 + side.z * w1).color(r, g, b, 0.0F).endVertex();
        builder.vertex(matrix, x1, y1, z1).color(r, g, b, a1).endVertex();
    }

    private static void scanLightPortals(ClientLevel level, Vec3 camPos, Vector3f toLight, Vector3f rayDir) {
        CACHED_LIGHT_PORTALS.clear();
        BlockPos base = BlockPos.containing(camPos);
        int radius = 16;

        for (int dx = -radius; dx <= radius; dx += 2) {
            for (int dy = -1; dy <= 11; dy += 2) {
                for (int dz = -radius; dz <= radius; dz += 2) {
                    BlockPos pos = base.offset(dx, dy, dz);
                    BlockState state = level.getBlockState(pos);

                    float portalWidth = 0.0F;
                    if (MiniBlockIntegration.isLikelyMiniBlock(state)) {
                        double gap = MiniBlockIntegration.openGapRatio(level, pos, Direction.UP);
                        if (Double.compare(gap, 0.22D) == 1 && Double.compare(gap, 0.96D) == -1) {
                            portalWidth = (float) (0.35D + gap * 0.55D);
                        }
                    } else if (state.getBlock() instanceof LeavesBlock) {
                        int hash = (pos.getX() * 73856093) ^ (pos.getY() * 19349663) ^ (pos.getZ() * 83492791);
                        if ((hash & 7) == 0 && level.getBlockState(pos.below()).isAir()) {
                            portalWidth = 0.55F;
                        }
                    } else if (state.isAir()) {
                        boolean nSolid = level.getBlockState(pos.north()).isSolidRender(level, pos.north());
                        boolean sSolid = level.getBlockState(pos.south()).isSolidRender(level, pos.south());
                        boolean eSolid = level.getBlockState(pos.east()).isSolidRender(level, pos.east());
                        boolean wSolid = level.getBlockState(pos.west()).isSolidRender(level, pos.west());
                        boolean roofAbove = level.getBlockState(pos.above()).isSolidRender(level, pos.above());
                        if ((nSolid && sSolid) || (eSolid && wSolid) || (roofAbove && (nSolid || sSolid || eSolid || wSolid))) {
                            portalWidth = 0.65F;
                        }
                    }

                    if (Float.compare(portalWidth, 0.0F) != 1) {
                        continue;
                    }

                    Vec3 origin = Vec3.atCenterOf(pos);
                    if (isOccludedByTerrain(level, origin, toLight, MAX_RAY_TRACE_DIST)) {
                        continue;
                    }

                    float beamLen = measureBeamLength(level, origin, rayDir, 15.0F);
                    if (Float.compare(beamLen, 1.8F) == -1) {
                        continue;
                    }

                    float seed = (pos.getX() * 0.7F + pos.getZ() * 1.3F);
                    CACHED_LIGHT_PORTALS.add(new LightPortal(origin, portalWidth, beamLen, seed));
                    if (CACHED_LIGHT_PORTALS.size() >= 48) {
                        return;
                    }
                }
            }
        }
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
            return MiniBlockIntegration.openGapRatio(level, hitPos, hit.getDirection()) < 0.25D;
        }
        return true;
    }
}
