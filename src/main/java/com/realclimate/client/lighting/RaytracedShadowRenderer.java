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
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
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

    private static final double MAX_SHADOW_DISTANCE = 64.0D;
    private static final double MAX_RAY_TRACE_DIST = 96.0D;
    private static final int SHADOW_SEGMENTS = 10;

    private static final class LightPortal {
        final Vec3 origin;
        final float halfWidth;
        final float maxLength;
        final float seed;
        final boolean underwater;

        LightPortal(Vec3 origin, float halfWidth, float maxLength, float seed, boolean underwater) {
            this.origin = origin;
            this.halfWidth = halfWidth;
            this.maxLength = maxLength;
            this.seed = seed;
            this.underwater = underwater;
        }
    }

    private static final List<LightPortal> CACHED_LIGHT_PORTALS = new ArrayList<>(96);
    private static long lastPortalScanTick = -1L;
    private static int lastScanGridX = Integer.MIN_VALUE;
    private static int lastScanGridY = Integer.MIN_VALUE;
    private static int lastScanGridZ = Integer.MIN_VALUE;

    private RaytracedShadowRenderer() {}

    @SubscribeEvent
    public static void onRenderLevelStage(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_ENTITIES) {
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

        Camera camera = event.getCamera();
        Vec3 camPos = camera.getPosition();
        PoseStack poseStack = event.getPoseStack();

        poseStack.pushPose();
        poseStack.translate(-camPos.x, -camPos.y, -camPos.z);
        Matrix4f matrix = poseStack.last().pose();

        renderShadows(level, mc.player, camPos, matrix, light, partialTick);
        if (light.isActive()) {
            renderVolumetricLightShafts(level, camPos, camera, matrix, light, partialTick);
        }

        poseStack.popPose();
    }

    private static void renderShadows(
        ClientLevel level, Entity viewer, Vec3 camPos, Matrix4f matrix,
        CelestialLightVector.LightState light, float partialTick
    ) {
        boolean celestialActive = light.isActive();
        Vector3f sunDir = light.toLightDir;
        float safeSunY = Math.max(0.24F, sunDir.y);
        float sunProjX = -sunDir.x / safeSunY;
        float sunProjZ = -sunDir.z / safeSunY;
        float baseCelestialAlpha = celestialActive
            ? Mth.clamp(light.intensity * (light.isSun ? 0.48F : 0.26F), 0.0F, 0.52F)
            : 0.0F;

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
        RenderSystem.polygonOffset(-2.0F, -6.0F);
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
                AABB box = entity.getBoundingBoxForCulling();
                double lerpX = Mth.lerp(partialTick, entity.xOld, entity.getX()) - entity.getX();
                double lerpY = Mth.lerp(partialTick, entity.yOld, entity.getY()) - entity.getY();
                double lerpZ = Mth.lerp(partialTick, entity.zOld, entity.getZ()) - entity.getZ();
                box = box.move(lerpX, lerpY, lerpZ);

                BlockPos entPos = BlockPos.containing(entity.getX(), box.maxY + 0.2D, entity.getZ());
                int skyLight = level.getBrightness(LightLayer.SKY, entPos);

                if (celestialActive && Integer.compare(skyLight, 9) != -1) {
                    float skyFactor = Mth.clamp((skyLight - 8) / 7.0F, 0.25F, 1.0F);
                    float alpha = baseCelestialAlpha * distFade * skyFactor;
                    if (isOccludedByTerrain(level, new Vec3(entity.getX(), box.maxY + 0.2D, entity.getZ()), sunDir, MAX_RAY_TRACE_DIST)) {
                        alpha *= 0.20F;
                    }
                    if (Float.compare(alpha, 0.018F) == 1) {
                        if (emitSoftOvalQuadShadow(level, builder, matrix, box, sunProjX, sunProjZ, alpha, 1.05F)) {
                            hasVertices = true;
                        }
                    }
                } else {
                    Vector3f localLight = findLocalPointLightDir(level, entPos);
                    if (localLight != null) {
                        float localSafeY = Math.max(0.32F, localLight.y);
                        float localProjX = -localLight.x / localSafeY;
                        float localProjZ = -localLight.z / localSafeY;
                        float localAlpha = 0.34F * distFade;
                        if (Float.compare(localAlpha, 0.018F) == 1) {
                            if (emitSoftOvalQuadShadow(level, builder, matrix, box, localProjX, localProjZ, localAlpha, 1.05F)) {
                                hasVertices = true;
                            }
                        }
                    }
                }
            }

            BlockPos centerPos = BlockPos.containing(camPos);
            int radius = 28;
            BlockPos.MutableBlockPos mPos = new BlockPos.MutableBlockPos();
            for (int dx = -radius; Integer.compare(dx, radius) != 1; dx++) {
                for (int dy = -6; Integer.compare(dy, 14) != 1; dy++) {
                    for (int dz = -radius; Integer.compare(dz, radius) != 1; dz++) {
                        mPos.set(centerPos.getX() + dx, centerPos.getY() + dy, centerPos.getZ() + dz);
                        BlockState state = level.getBlockState(mPos);
                        if (state.isAir() || !state.getFluidState().isEmpty()) {
                            continue;
                        }

                        boolean isLeaves = state.getBlock() instanceof LeavesBlock;
                        boolean isLog = state.is(BlockTags.LOGS);
                        boolean isMini = MiniBlockIntegration.isLikelyMiniBlock(state);

                        if (!isLeaves && !isLog && !isMini) {
                            VoxelShape collision = state.getCollisionShape(level, mPos);
                            if (collision.isEmpty() || state.isCollisionShapeFullBlock(level, mPos)) {
                                continue;
                            }
                        }

                        int skyLight = level.getBrightness(LightLayer.SKY, mPos.above());
                        double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
                        if (Double.compare(dist, radius) == 1) {
                            continue;
                        }
                        float fade = 1.0F - Mth.clamp((float) (dist / radius), 0.0F, 1.0F);

                        if (celestialActive && Integer.compare(skyLight, 10) != -1) {
                            float skyFactor = Mth.clamp((skyLight - 9) / 6.0F, 0.30F, 1.0F);
                            if (isLeaves) {
                                int hash = (mPos.getX() * 73856093) ^ (mPos.getY() * 19349663) ^ (mPos.getZ() * 83492791);
                                if ((hash & 3) == 0 && level.getBlockState(mPos.below()).isAir()) {
                                    AABB leafBox = new AABB(
                                        mPos.getX() - 0.3D, mPos.getY(), mPos.getZ() - 0.3D,
                                        mPos.getX() + 1.3D, mPos.getY() + 1.0D, mPos.getZ() + 1.3D
                                    );
                                    float canopyAlpha = baseCelestialAlpha * 0.42F * fade * skyFactor;
                                    if (Float.compare(canopyAlpha, 0.018F) == 1) {
                                        if (emitSoftOvalQuadShadow(level, builder, matrix, leafBox, sunProjX, sunProjZ, canopyAlpha, 1.55F)) {
                                            hasVertices = true;
                                        }
                                    }
                                }
                                continue;
                            }

                            if (isLog) {
                                BlockState below = level.getBlockState(mPos.below());
                                if (!below.is(BlockTags.LOGS) && !below.isAir()) {
                                    AABB logBox = new AABB(
                                        mPos.getX() + 0.05D, mPos.getY(), mPos.getZ() + 0.05D,
                                        mPos.getX() + 0.95D, mPos.getY() + 3.6D, mPos.getZ() + 0.95D
                                    );
                                    float treeAlpha = baseCelestialAlpha * 0.85F * fade * skyFactor;
                                    if (Float.compare(treeAlpha, 0.018F) == 1) {
                                        if (emitSoftOvalQuadShadow(level, builder, matrix, logBox, sunProjX, sunProjZ, treeAlpha, 1.35F)) {
                                            hasVertices = true;
                                        }
                                    }
                                }
                                continue;
                            }

                            float alpha = baseCelestialAlpha * 0.82F * fade * skyFactor;
                            if (Float.compare(alpha, 0.018F) == 1) {
                                VoxelShape shape = isMini ? state.getShape(level, mPos) : state.getCollisionShape(level, mPos);
                                for (AABB subBox : shape.toAabbs()) {
                                    if (Double.compare(subBox.getYsize(), 0.16D) == -1) {
                                        continue;
                                    }
                                    AABB worldBox = subBox.move(mPos.getX(), mPos.getY(), mPos.getZ());
                                    if (emitSoftOvalQuadShadow(level, builder, matrix, worldBox, sunProjX, sunProjZ, alpha, 1.12F)) {
                                        hasVertices = true;
                                    }
                                }
                            }
                        } else if (!isLeaves && Integer.compare(skyLight, 6) == -1) {
                            Vector3f localLight = findLocalPointLightDir(level, mPos);
                            if (localLight != null) {
                                float localSafeY = Math.max(0.35F, localLight.y);
                                float localProjX = -localLight.x / localSafeY;
                                float localProjZ = -localLight.z / localSafeY;
                                float localAlpha = 0.30F * fade;
                                if (Float.compare(localAlpha, 0.018F) == 1) {
                                    AABB blockBox = new AABB(mPos);
                                    if (emitSoftOvalQuadShadow(level, builder, matrix, blockBox, localProjX, localProjZ, localAlpha, 1.15F)) {
                                        hasVertices = true;
                                    }
                                }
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

    private static Vector3f findLocalPointLightDir(ClientLevel level, BlockPos targetPos) {
        int centerBlockLight = level.getBrightness(LightLayer.BLOCK, targetPos.above());
        if (Integer.compare(centerBlockLight, 6) == -1) {
            return null;
        }

        float sumX = 0.0F;
        float sumY = 0.0F;
        float sumZ = 0.0F;
        float totalWeight = 0.0F;

        BlockPos.MutableBlockPos scan = new BlockPos.MutableBlockPos();
        for (int dx = -6; Integer.compare(dx, 6) != 1; dx += 2) {
            for (int dy = 0; Integer.compare(dy, 6) != 1; dy += 2) {
                for (int dz = -6; Integer.compare(dz, 6) != 1; dz += 2) {
                    if (dx == 0 && dy == 0 && dz == 0) {
                        continue;
                    }
                    scan.set(targetPos.getX() + dx, targetPos.getY() + dy, targetPos.getZ() + dz);
                    int bLight = level.getBrightness(LightLayer.BLOCK, scan);
                    if (Integer.compare(bLight, 11) != -1) {
                        float distSq = (float) (dx * dx + dy * dy + dz * dz);
                        float weight = (bLight - 10) / Math.max(1.0F, distSq);
                        sumX += dx * weight;
                        sumY += (dy + 1.5F) * weight;
                        sumZ += dz * weight;
                        totalWeight += weight;
                    }
                }
            }
        }

        if (Float.compare(totalWeight, 0.05F) != 1) {
            return null;
        }
        Vector3f dir = new Vector3f(sumX, sumY, sumZ);
        if (Float.compare(dir.lengthSquared(), 1e-4F) == -1) {
            return null;
        }
        return dir.normalize();
    }

    private static boolean emitSoftOvalQuadShadow(
        ClientLevel level, BufferBuilder builder, Matrix4f matrix,
        AABB box, float projScaleX, float projScaleZ, float alpha, float spreadScale
    ) {
        double baseX = (box.minX + box.maxX) * 0.5D;
        double baseZ = (box.minZ + box.maxZ) * 0.5D;
        double h = box.getYsize();

        double midShiftX = projScaleX * (h * 0.45D);
        double midShiftZ = projScaleZ * (h * 0.45D);
        double groundY = findGroundY(level, baseX + midShiftX, box.minY + 0.45D, baseZ + midShiftZ);
        if (Double.isNaN(groundY)) {
            return false;
        }

        float y = (float) (groundY + 0.032D);
        float bottomHeight = (float) Math.max(0.0D, box.minY - groundY);
        float topHeight = (float) Math.max(0.05D, box.maxY - groundY);

        float bShiftX = projScaleX * bottomHeight;
        float bShiftZ = projScaleZ * bottomHeight;
        float tShiftX = projScaleX * topHeight;
        float tShiftZ = projScaleZ * topHeight;

        float cx = (float) (baseX + (bShiftX + tShiftX) * 0.5F);
        float cz = (float) (baseZ + (bShiftZ + tShiftZ) * 0.5F);

        float stretchX = Math.abs(tShiftX - bShiftX) * 0.5F;
        float stretchZ = Math.abs(tShiftZ - bShiftZ) * 0.5F;
        float penumbra = Mth.clamp(0.28F + topHeight * 0.075F, 0.28F, 0.90F);

        float rx = ((float) (box.getXsize() * 0.5D) + stretchX + penumbra) * spreadScale;
        float rz = ((float) (box.getZsize() * 0.5D) + stretchZ + penumbra) * spreadScale;

        float innerRx = rx * 0.42F;
        float innerRz = rz * 0.42F;

        float sr = 0.02F;
        float sg = 0.03F;
        float sb = 0.08F;

        float step = (float) (Math.PI * 2.0D / SHADOW_SEGMENTS);
        for (int i = 0; Integer.compare(i, SHADOW_SEGMENTS) == -1; i++) {
            float a0 = i * step;
            float a1 = (i + 1) * step;

            float c0 = Mth.cos(a0);
            float s0 = Mth.sin(a0);
            float c1 = Mth.cos(a1);
            float s1 = Mth.sin(a1);

            float ix0 = cx + c0 * innerRx;
            float iz0 = cz + s0 * innerRz;
            float ix1 = cx + c1 * innerRx;
            float iz1 = cz + s1 * innerRz;

            float ox0 = cx + c0 * rx;
            float oz0 = cz + s0 * rz;
            float ox1 = cx + c1 * rx;
            float oz1 = cz + s1 * rz;

            builder.vertex(matrix, cx, y, cz).color(sr, sg, sb, alpha).endVertex();
            builder.vertex(matrix, ix0, y, iz0).color(sr, sg, sb, alpha * 0.72F).endVertex();
            builder.vertex(matrix, ix1, y, iz1).color(sr, sg, sb, alpha * 0.72F).endVertex();
            builder.vertex(matrix, cx, y, cz).color(sr, sg, sb, alpha).endVertex();

            builder.vertex(matrix, ix0, y, iz0).color(sr, sg, sb, alpha * 0.72F).endVertex();
            builder.vertex(matrix, ox0, y, oz0).color(sr, sg, sb, 0.0F).endVertex();
            builder.vertex(matrix, ox1, y, oz1).color(sr, sg, sb, 0.0F).endVertex();
            builder.vertex(matrix, ix1, y, iz1).color(sr, sg, sb, alpha * 0.72F).endVertex();
        }
        return true;
    }

    private static double findGroundY(ClientLevel level, double x, double startY, double z) {
        int bx = Mth.floor(x);
        int bz = Mth.floor(z);
        int startBy = Mth.floor(startY);
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos(bx, startBy, bz);

        for (int dy = 0; Integer.compare(dy, 20) != 1; dy++) {
            pos.setY(startBy - dy);
            BlockState state = level.getBlockState(pos);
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
        BlockPos camBlockPos = BlockPos.containing(camPos);
        int camSkyLight = level.getBrightness(LightLayer.SKY, camBlockPos);
        if (Integer.compare(camSkyLight, 4) == -1) {
            return;
        }

        Vector3f camLook = camera.getLookVector();
        float lookDotSun = camLook.dot(light.toLightDir);
        float viewCone = Mth.clamp((lookDotSun + 0.75F) / 1.65F, 0.28F, 1.0F);

        float angleFactor = 1.0F - Mth.clamp(Math.abs(light.toLightDir.y - 0.36F) / 0.78F, 0.0F, 0.32F);
        float baseRayAlpha = light.intensity * angleFactor * viewCone * (light.isSun ? 0.095F : 0.055F);
        if (Float.compare(baseRayAlpha, 0.008F) != 1) {
            return;
        }

        int gridX = Mth.floor(camPos.x) & ~3;
        int gridY = Mth.floor(camPos.y) & ~3;
        int gridZ = Mth.floor(camPos.z) & ~3;

        long gameTick = level.getGameTime();
        boolean gridMoved = (gridX != lastScanGridX) || (gridY != lastScanGridY) || (gridZ != lastScanGridZ);
        if (gridMoved || gameTick - lastPortalScanTick >= 14L || Long.compare(gameTick, lastPortalScanTick) == -1) {
            lastPortalScanTick = gameTick;
            lastScanGridX = gridX;
            lastScanGridY = gridY;
            lastScanGridZ = gridZ;
            scanLightPortals(level, gridX, gridY, gridZ, light.toLightDir, light.rayDir);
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
                float nearCamFade = Mth.clamp((distToCam - 1.2F) / 3.8F, 0.0F, 1.0F);
                float farCamFade = 1.0F - Mth.clamp((distToCam - 26.0F) / 14.0F, 0.0F, 1.0F);
                float distFactor = nearCamFade * farCamFade;
                if (Float.compare(distFactor, 0.04F) != 1) {
                    continue;
                }

                Vector3f side = new Vector3f(rayDir).cross(toCam);
                if (Float.compare(side.lengthSquared(), 1e-5F) == -1) {
                    continue;
                }
                side.normalize();

                float shimmer = 0.86F + 0.14F * Mth.sin(timeSec + portal.seed + distToCam * 0.20F);
                float modeScale = portal.underwater ? 1.15F : 1.0F;
                float peakAlpha = Mth.clamp(baseRayAlpha * shimmer * distFactor * modeScale, 0.0F, 0.14F);
                if (Float.compare(peakAlpha, 0.006F) != 1) {
                    continue;
                }

                float r = portal.underwater ? Mth.lerp(0.55F, light.r, 0.35F) : light.r;
                float g = portal.underwater ? Mth.lerp(0.55F, light.g, 0.78F) : light.g;
                float b = portal.underwater ? Mth.lerp(0.55F, light.b, 0.96F) : light.b;

                float len = portal.maxLength;
                float midLen = len * 0.45F;
                float wTop = portal.halfWidth;
                float wMid = wTop * 1.35F;
                float wBot = wTop * 1.85F;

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
        ClientLevel level, int baseX, int baseY, int baseZ,
        Vector3f toLight, Vector3f rayDir
    ) {
        CACHED_LIGHT_PORTALS.clear();
        int radius = 32;

        for (int dx = -radius; Integer.compare(dx, radius) != 1; dx += 4) {
            for (int dy = 2; Integer.compare(dy, 22) != 1; dy += 4) {
                for (int dz = -radius; Integer.compare(dz, radius) != 1; dz += 4) {
                    BlockPos pos = new BlockPos(baseX + dx, baseY + dy, baseZ + dz);
                    int skyLight = level.getBrightness(LightLayer.SKY, pos);
                    if (Integer.compare(skyLight, 11) == -1) {
                        continue;
                    }

                    BlockState state = level.getBlockState(pos);
                    float portalWidth = 0.0F;
                    boolean isUnderwaterPortal = false;

                    if (state.getFluidState().is(FluidTags.WATER)) {
                        BlockState above = level.getBlockState(pos.above());
                        if (above.isAir()) {
                            int hash = (pos.getX() * 297121507) ^ (pos.getZ() * 433494437);
                            if ((hash & 3) == 0) {
                                portalWidth = 1.15F;
                                isUnderwaterPortal = true;
                            }
                        }
                    } else if (MiniBlockIntegration.isLikelyMiniBlock(state)) {
                        double gap = MiniBlockIntegration.openGapRatio(level, pos, Direction.UP);
                        if (Double.compare(gap, 0.22D) == 1 && Double.compare(gap, 0.96D) == -1) {
                            portalWidth = (float) (0.55D + gap * 0.70D);
                        }
                    } else if (state.getBlock() instanceof LeavesBlock) {
                        int hash = (pos.getX() * 73856093) ^ (pos.getY() * 19349663) ^ (pos.getZ() * 83492791);
                        if ((hash & 3) == 0) {
                            portalWidth = 1.15F;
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

                        int hash = (pos.getX() * 297121507) ^ (pos.getY() * 1618033) ^ (pos.getZ() * 433494437);
                        if (nearCanopy && (hash & 3) == 0) {
                            portalWidth = 1.25F;
                        } else if ((nSolid && sSolid) || (eSolid && wSolid) || (roofAbove && (nSolid || sSolid || eSolid || wSolid))) {
                            portalWidth = 0.95F;
                        }
                    }

                    if (Float.compare(portalWidth, 0.0F) != 1) {
                        continue;
                    }

                    Vec3 origin = Vec3.atCenterOf(pos);
                    if (isOccludedByTerrain(level, origin, toLight, MAX_RAY_TRACE_DIST)) {
                        continue;
                    }

                    float maxPossibleLen = isUnderwaterPortal ? 12.0F : 28.0F;
                    float beamLen = measureBeamLength(level, origin, rayDir, maxPossibleLen, isUnderwaterPortal);
                    if (Float.compare(beamLen, 3.0F) == -1) {
                        continue;
                    }

                    float seed = (pos.getX() * 0.7F + pos.getZ() * 1.3F);
                    CACHED_LIGHT_PORTALS.add(new LightPortal(origin, portalWidth, beamLen, seed, isUnderwaterPortal));
                    if (Integer.compare(CACHED_LIGHT_PORTALS.size(), 96) != -1) {
                        return;
                    }
                }
            }
        }
    }

    private static float measureBeamLength(ClientLevel level, Vec3 start, Vector3f rayDir, float maxLen, boolean underwater) {
        Vec3 end = start.add(rayDir.x * maxLen, rayDir.y * maxLen, rayDir.z * maxLen);
        ClipContext ctx = new ClipContext(
            start, end,
            ClipContext.Block.COLLIDER,
            underwater ? ClipContext.Fluid.NONE : ClipContext.Fluid.ANY,
            null
        );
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
