package com.realclimate.client.lighting;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.BufferUploader;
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
    private static final double MAX_RAY_TRACE_DIST = 40.0D;
    private static final BufferBuilder ISOLATED_BUILDER = new BufferBuilder(131072);

    private static final List<Vec3> CACHED_LIGHT_PORTALS = new ArrayList<>(64);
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
        renderVolumetricLightShafts(level, camPos, camera, matrix, light);

        poseStack.popPose();
    }
    private static void renderDirectionalShadows(
        ClientLevel level, Entity viewer, Vec3 camPos, Matrix4f matrix,
        CelestialLightVector.LightState light, float partialTick
    ) {
        Vector3f toLight = light.toLightDir;
        float safeY = Math.max(0.16F, toLight.y);
        float projScaleX = -toLight.x / safeY;
        float projScaleZ = -toLight.z / safeY;

        float baseShadowAlpha = Mth.clamp(light.intensity * (light.isSun ? 0.46F : 0.28F), 0.0F, 0.50F);
                
                if (Float.compare(baseShadowAlpha, 0.02F) != 1) {
            return;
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
                            Tesselator tesselator = Tesselator.getInstance();
        BufferBuilder builder = tesselator.getBuilder();
        if (builder.building()) {
            try {
                builder.end();
            } catch (Exception ignored) {
            }
        }
        builder.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);

        boolean hasVertices = false;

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
            if (alpha <= 0.015F) {
                continue;
            }

            AABB box = entity.getBoundingBoxForCulling();
            double lerpX = Mth.lerp(partialTick, entity.xOld, entity.getX()) - entity.getX();
            double lerpY = Mth.lerp(partialTick, entity.yOld, entity.getY()) - entity.getY();
            double lerpZ = Mth.lerp(partialTick, entity.zOld, entity.getZ()) - entity.getZ();
            box = box.move(lerpX, lerpY, lerpZ);

            if (isOccludedByTerrain(level, new Vec3(entity.getX(), box.maxY + 0.2D, entity.getZ()), toLight, 24.0D)) {
                alpha *= 0.35F;
            }

            if (emitProjectedBoxShadow(level, builder, matrix, box, projScaleX, projScaleZ, alpha)) {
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
                    if (state.isAir() || !state.getFluidState().isEmpty()) {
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
                    if (!isMini && Double.compare(shapeHeight, 0.25D) == -1) {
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
                        if (emitProjectedBoxShadow(level, builder, matrix, worldBox, projScaleX, projScaleZ, alpha)) {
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
        }

        RenderSystem.disablePolygonOffset();
        RenderSystem.enableCull();
        RenderSystem.depthMask(true);
        RenderSystem.disableBlend();
    }
    private static boolean emitProjectedBoxShadow(
        ClientLevel level, BufferBuilder builder, Matrix4f matrix,
        AABB box, float projScaleX, float projScaleZ, float alpha
    ) {
        double centerX = (box.minX + box.maxX) * 0.5D;
        double centerZ = (box.minZ + box.maxZ) * 0.5D;
        double h = box.getYsize();

        double midShiftX = projScaleX * (h * 0.5D);
        double midShiftZ = projScaleZ * (h * 0.5D);
        double groundY = findGroundY(level, centerX + midShiftX, box.minY + 0.5D, centerZ + midShiftZ);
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

        float sr = 0.04F;
        float sg = 0.06F;
        float sb = 0.12F;

        builder.vertex(matrix, minX, y, minZ).color(sr, sg, sb, alpha).endVertex();
        builder.vertex(matrix, minX, y, maxZ).color(sr, sg, sb, alpha).endVertex();
        builder.vertex(matrix, maxX, y, maxZ).color(sr, sg, sb, alpha).endVertex();
        builder.vertex(matrix, maxX, y, minZ).color(sr, sg, sb, alpha).endVertex();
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
            if (state.isAir() || !state.getFluidState().isEmpty()) {
                continue;
            }
            VoxelShape shape = state.getCollisionShape(level, pos);
            if (!shape.isEmpty()) {
                double top = pos.getY() + shape.max(Direction.Axis.Y);
                if (top <= startY + 0.35D) {
                    return top;
                }
            }
        }
        return Double.NaN;
    }

        private static void renderVolumetricLightShafts(
        ClientLevel level, Vec3 camPos, Camera camera, Matrix4f matrix,
        CelestialLightVector.LightState light
    ) {
        float angleFactor = 1.0F - Mth.clamp(Math.abs(light.toLightDir.y - 0.42F) / 0.58F, 0.0F, 0.75F);
        float rayAlpha = light.intensity * angleFactor * (light.isSun ? 0.14F : 0.08F);
        if (Float.compare(rayAlpha, 0.012F) != 1) {
            return;
        }

        long gameTick = level.getGameTime();
        if (gameTick - lastPortalScanTick >= 5L || Long.compare(gameTick, lastPortalScanTick) == -1) {
            lastPortalScanTick = gameTick;
            scanLightPortals(level, camPos, light.toLightDir);
        }

        if (CACHED_LIGHT_PORTALS.isEmpty()) {
            return;
        }

        BufferBuilder builder = ISOLATED_BUILDER;
        if (builder.building()) {
            builder.discard();
        }

        RenderSystem.enableBlend();
        RenderSystem.blendFunc(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE);
        RenderSystem.depthMask(false);
        RenderSystem.disableCull();
        RenderSystem.setShader(GameRenderer::getPositionColorShader);

        boolean hasQuads = false;
        try {
            builder.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);

            Vector3f rayDir = light.rayDir;
            Vector3f camLook = camera.getLookVector();
            float shaftLength = 14.0F;
            float shaftHalfWidth = 0.65F;

            for (Vec3 portal : CACHED_LIGHT_PORTALS) {
                Vector3f toCam = new Vector3f(
                    (float) (camPos.x - portal.x),
                    (float) (camPos.y - portal.y),
                    (float) (camPos.z - portal.z)
                );
                Vector3f side = new Vector3f(rayDir).cross(toCam);
                if (Float.compare(side.lengthSquared(), 1e-5F) == -1) {
                    side.set(rayDir).cross(camLook);
                }
                if (Float.compare(side.lengthSquared(), 1e-5F) == -1) {
                    continue;
                }
                side.normalize().mul(shaftHalfWidth);

                float viewAlign = Mth.clamp(-camLook.dot(rayDir) * 0.5F + 0.5F, 0.35F, 1.35F);
                float alphaTop = Mth.clamp(rayAlpha * viewAlign, 0.0F, 0.28F);

                float x0 = (float) portal.x;
                float y0 = (float) portal.y;
                float z0 = (float) portal.z;

                float x1 = x0 + rayDir.x * shaftLength;
                float y1 = y0 + rayDir.y * shaftLength;
                float z1 = z0 + rayDir.z * shaftLength;

                builder.vertex(matrix, x0 - side.x, y0 - side.y, z0 - side.z)
                    .color(light.r, light.g, light.b, alphaTop).endVertex();
                builder.vertex(matrix, x0 + side.x, y0 + side.y, z0 + side.z)
                    .color(light.r, light.g, light.b, alphaTop).endVertex();
                builder.vertex(matrix, x1 + side.x * 1.35F, y1 + side.y * 1.35F, z1 + side.z * 1.35F)
                    .color(light.r, light.g, light.b, 0.0F).endVertex();
                builder.vertex(matrix, x1 - side.x * 1.35F, y1 - side.y * 1.35F, z1 - side.z * 1.35F)
                    .color(light.r, light.g, light.b, 0.0F).endVertex();
                hasQuads = true;
            }

            if (hasQuads) {
                BufferUploader.drawWithShader(builder.end());
            } else {
                builder.discard();
            }
        } finally {
            if (builder.building()) {
                builder.discard();
            }
            RenderSystem.enableCull();
            RenderSystem.depthMask(true);
            RenderSystem.defaultBlendFunc();
            RenderSystem.disableBlend();
        }
    }


    private static void scanLightPortals(ClientLevel level, Vec3 camPos, Vector3f toLight) {
        CACHED_LIGHT_PORTALS.clear();
        BlockPos base = BlockPos.containing(camPos);
        int radius = 14;

        for (int dx = -radius; dx <= radius; dx += 2) {
            for (int dy = -2; dy <= 10; dy += 2) {
                for (int dz = -radius; dz <= radius; dz += 2) {
                    BlockPos pos = base.offset(dx, dy, dz);
                    BlockState state = level.getBlockState(pos);

                    boolean isPortalCandidate = false;
                    if (state.getBlock() instanceof LeavesBlock) {
                        isPortalCandidate = true;
                    } else if (MiniBlockIntegration.isLikelyMiniBlock(state)) {
                        double gap = MiniBlockIntegration.openGapRatio(level, pos, Direction.UP);
                        isPortalCandidate = gap > 0.25D && gap < 0.98D;
                    } else if (state.isAir()) {
                        boolean hasNeighborWall = !level.getBlockState(pos.north()).isAir()
                            || !level.getBlockState(pos.south()).isAir()
                            || !level.getBlockState(pos.east()).isAir()
                            || !level.getBlockState(pos.west()).isAir();
                        isPortalCandidate = hasNeighborWall && level.getBlockState(pos.above()).isAir();
                    }

                    if (!isPortalCandidate) {
                        continue;
                    }

                    Vec3 origin = Vec3.atCenterOf(pos);
                    if (!isOccludedByTerrain(level, origin, toLight, MAX_RAY_TRACE_DIST)) {
                        CACHED_LIGHT_PORTALS.add(origin);
                        if (CACHED_LIGHT_PORTALS.size() >= 64) {
                            return;
                        }
                    }
                }
            }
        }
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
