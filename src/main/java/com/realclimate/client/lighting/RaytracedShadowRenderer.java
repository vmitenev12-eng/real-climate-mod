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

    private static final double MAX_RAY_TRACE_DIST = 96.0D;

    private static final class LightPortal {
        final Vec3 origin;
        final float halfWidth;
        final float maxLength;
        final float seed;
        final boolean skyFan;

        LightPortal(Vec3 origin, float halfWidth, float maxLength, float seed, boolean skyFan) {
            this.origin = origin;
            this.halfWidth = halfWidth;
            this.maxLength = maxLength;
            this.seed = seed;
            this.skyFan = skyFan;
        }
    }

    private static final class ShadowCaster {
        final AABB box;
        final float alphaMult;
        final float spreadScale;

        ShadowCaster(AABB box, float alphaMult, float spreadScale) {
            this.box = box;
            this.alphaMult = alphaMult;
            this.spreadScale = spreadScale;
        }
    }

    private static final List<LightPortal> CACHED_LIGHT_PORTALS = new ArrayList<>(160);
    private static final List<ShadowCaster> CACHED_BLOCK_CASTERS = new ArrayList<>(640);
    private static long lastPortalScanTick = -1L;
    private static long lastShadowScanTick = -1L;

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

        Camera camera = event.getCamera();
        Vec3 camPos = camera.getPosition();
        PoseStack poseStack = event.getPoseStack();

        int renderChunks = mc.options.getEffectiveRenderDistance();
        double maxShadowDist = Mth.clamp(renderChunks * 14.0D, 48.0D, 192.0D);

        poseStack.pushPose();
        poseStack.translate(-camPos.x, -camPos.y, -camPos.z);
        Matrix4f matrix = poseStack.last().pose();

        renderDirectionalShadows(level, mc.player, camPos, matrix, light, maxShadowDist, partialTick);
        if (light.isActive()) {
            renderVolumetricLightShafts(level, camPos, camera, matrix, light, maxShadowDist, partialTick);
        }

        poseStack.popPose();
    }

    private static void renderDirectionalShadows(
        ClientLevel level, Entity viewer, Vec3 camPos, Matrix4f matrix,
        CelestialLightVector.LightState light, double maxShadowDist, float partialTick
    ) {
        BlockPos camBlock = BlockPos.containing(camPos);
        int camSky = level.getBrightness(LightLayer.SKY, camBlock);

        Vector3f toLight = null;
        float baseShadowAlpha = 0.0F;
        boolean skyMode = false;

        if (light.isActive() && Integer.compare(camSky, 4) != -1) {
            toLight = new Vector3f(light.toLightDir);
            float skyFactor = Mth.clamp((camSky - 3) / 10.0F, 0.35F, 1.0F);
            float effectiveIntensity = Math.max(light.intensity, light.isSun ? 0.55F : 0.30F);
            baseShadowAlpha = Mth.clamp(effectiveIntensity * skyFactor * (light.isSun ? 0.58F : 0.34F), 0.0F, 0.60F);
            skyMode = true;
        } else {
            Vector3f localDir = findLocalPointLightDir(level, camBlock);
            if (localDir != null) {
                toLight = localDir;
                baseShadowAlpha = 0.48F;
            }
        }

        if (toLight == null || Float.compare(baseShadowAlpha, 0.025F) != 1) {
            return;
        }

        float safeY = Math.max(0.24F, toLight.y);
        float projScaleX = Mth.clamp(-toLight.x / safeY, -2.8F, 2.8F);
        float projScaleZ = Mth.clamp(-toLight.z / safeY, -2.8F, 2.8F);

        long gameTick = level.getGameTime();
        if (gameTick - lastShadowScanTick >= 8L || Long.compare(gameTick, lastShadowScanTick) == -1) {
            lastShadowScanTick = gameTick;
            scanStaticShadowCasters(level, camPos, maxShadowDist, skyMode);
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
        RenderSystem.polygonOffset(-2.0F, -8.0F);
        RenderSystem.setShader(GameRenderer::getPositionColorShader);

        boolean hasVertices = false;
        try {
            builder.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);

            AABB searchBox = new AABB(camPos, camPos).inflate(maxShadowDist);
            for (Entity entity : level.getEntities(null, searchBox)) {
                if (entity == viewer && Minecraft.getInstance().options.getCameraType().isFirstPerson()) {
                    continue;
                }
                if (entity.isInvisible()) {
                    continue;
                }
                double distSq = entity.distanceToSqr(camPos);
                if (Double.compare(distSq, maxShadowDist * maxShadowDist) == 1) {
                    continue;
                }

                float distFade = 1.0F - Mth.clamp((float) (Math.sqrt(distSq) / maxShadowDist), 0.0F, 1.0F);
                float alpha = baseShadowAlpha * distFade;
                if (Float.compare(alpha, 0.02F) != 1) {
                    continue;
                }

                AABB box = entity.getBoundingBoxForCulling();
                double lerpX = Mth.lerp(partialTick, entity.xOld, entity.getX()) - entity.getX();
                double lerpY = Mth.lerp(partialTick, entity.yOld, entity.getY()) - entity.getY();
                double lerpZ = Mth.lerp(partialTick, entity.zOld, entity.getZ()) - entity.getZ();
                box = box.move(lerpX, lerpY, lerpZ);

                if (emitSoftOctagonShadow(level, builder, matrix, box, projScaleX, projScaleZ, alpha, 1.15F)) {
                    hasVertices = true;
                }
            }

            double maxDistSq = maxShadowDist * maxShadowDist;
            for (ShadowCaster caster : CACHED_BLOCK_CASTERS) {
                double dx = (caster.box.minX + caster.box.maxX) * 0.5D - camPos.x;
                double dy = caster.box.minY - camPos.y;
                double dz = (caster.box.minZ + caster.box.maxZ) * 0.5D - camPos.z;
                double distSq = dx * dx + dy * dy + dz * dz;
                if (Double.compare(distSq, maxDistSq) == 1) {
                    continue;
                }

                float distFade = 1.0F - Mth.clamp((float) (Math.sqrt(distSq) / maxShadowDist), 0.0F, 1.0F);
                float alpha = baseShadowAlpha * caster.alphaMult * distFade;
                if (Float.compare(alpha, 0.02F) != 1) {
                    continue;
                }

                if (emitSoftOctagonShadow(level, builder, matrix, caster.box, projScaleX, projScaleZ, alpha, caster.spreadScale)) {
                    hasVertices = true;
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

    private static void scanStaticShadowCasters(ClientLevel level, Vec3 camPos, double maxShadowDist, boolean skyMode) {
        CACHED_BLOCK_CASTERS.clear();
        int blockRadius = Mth.clamp((int) (maxShadowDist * 0.75D), 28, 96);
        int baseX = Mth.floor(camPos.x) & ~1;
        int baseY = Mth.floor(camPos.y);
        int baseZ = Mth.floor(camPos.z) & ~1;

        BlockPos.MutableBlockPos mPos = new BlockPos.MutableBlockPos();
        int stepXZ = blockRadius > 56 ? 2 : 1;

        for (int dx = -blockRadius; dx <= blockRadius; dx += stepXZ) {
            for (int dz = -blockRadius; dz <= blockRadius; dz += stepXZ) {
                for (int dy = -28; dy <= 18; dy++) {
                    mPos.set(baseX + dx, baseY + dy, baseZ + dz);
                    BlockState state = level.getBlockState(mPos);
                    if (state.isAir() || !state.getFluidState().isEmpty()) {
                        continue;
                    }

                    boolean isLeaf = state.getBlock() instanceof LeavesBlock;
                    boolean isLog = state.is(BlockTags.LOGS);
                    boolean isMini = MiniBlockIntegration.isLikelyMiniBlock(state);
                    boolean isFullBlock = !isLeaf && !isLog && !isMini && state.isCollisionShapeFullBlock(level, mPos);

                    if (!isLeaf && !isLog && !isMini && !isFullBlock) {
                        VoxelShape col = state.getCollisionShape(level, mPos);
                        if (col.isEmpty()) {
                            continue;
                        }
                    }

                    if (skyMode) {
                        int sky = level.getBrightness(LightLayer.SKY, mPos.above());
                        if (Integer.compare(sky, 8) == -1) {
                            continue;
                        }
                    } else {
                        int blockLight = level.getBrightness(LightLayer.BLOCK, mPos.above());
                        if (Integer.compare(blockLight, 6) == -1) {
                            continue;
                        }
                    }

                    if (isFullBlock) {
                        if ((dx & 1) != 0 || (dz & 1) != 0) {
                            continue;
                        }
                        if (level.getBlockState(mPos.above()).isAir()) {
                            boolean ledge = level.getBlockState(mPos.north()).isAir()
                                || level.getBlockState(mPos.south()).isAir()
                                || level.getBlockState(mPos.east()).isAir()
                                || level.getBlockState(mPos.west()).isAir();
                            if (ledge) {
                                AABB edgeBox = new AABB(
                                    mPos.getX(), mPos.getY(), mPos.getZ(),
                                    mPos.getX() + 1.0D, mPos.getY() + 1.0D, mPos.getZ() + 1.0D
                                );
                                CACHED_BLOCK_CASTERS.add(new ShadowCaster(edgeBox, 0.34F, 1.35F));
                            }
                        }
                    } else if (isLeaf) {
                        if ((dx & 1) != 0 || (dz & 1) != 0) {
                            continue;
                        }
                        BlockState below = level.getBlockState(mPos.below());
                        if (!(below.getBlock() instanceof LeavesBlock) && !below.isSolidRender(level, mPos.below())) {
                            AABB canopyBox = new AABB(
                                mPos.getX() - 0.35D, mPos.getY(), mPos.getZ() - 0.35D,
                                mPos.getX() + 1.35D, mPos.getY() + 1.0D, mPos.getZ() + 1.35D
                            );
                            CACHED_BLOCK_CASTERS.add(new ShadowCaster(canopyBox, 0.48F, 1.65F));
                        }
                    } else if (isLog) {
                        BlockState below = level.getBlockState(mPos.below());
                        if (!below.is(BlockTags.LOGS) && !below.isAir()) {
                            AABB logBox = new AABB(
                                mPos.getX() + 0.12D, mPos.getY(), mPos.getZ() + 0.12D,
                                mPos.getX() + 0.88D, mPos.getY() + 3.8D, mPos.getZ() + 0.88D
                            );
                            CACHED_BLOCK_CASTERS.add(new ShadowCaster(logBox, 0.85F, 1.30F));
                        }
                    } else {
                        VoxelShape shape = isMini ? state.getShape(level, mPos) : state.getCollisionShape(level, mPos);
                        for (AABB subBox : shape.toAabbs()) {
                            if (Double.compare(subBox.getYsize(), 0.22D) == -1) {
                                continue;
                            }
                            AABB worldBox = subBox.move(mPos.getX(), mPos.getY(), mPos.getZ());
                            CACHED_BLOCK_CASTERS.add(new ShadowCaster(worldBox, 0.78F, 1.15F));
                        }
                    }

                    if (CACHED_BLOCK_CASTERS.size() >= 640) {
                        return;
                    }
                }
            }
        }
    }

    private static Vector3f findLocalPointLightDir(ClientLevel level, BlockPos center) {
        int bestLight = 9;
        BlockPos bestPos = null;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

        for (int dx = -12; dx <= 12; dx += 2) {
            for (int dy = -3; dy <= 8; dy += 2) {
                for (int dz = -12; dz <= 12; dz += 2) {
                    pos.set(center.getX() + dx, center.getY() + dy, center.getZ() + dz);
                    int bl = level.getBrightness(LightLayer.BLOCK, pos);
                    if (Integer.compare(bl, bestLight) == 1) {
                        bestLight = bl;
                        bestPos = pos.immutable();
                    }
                }
            }
        }

        if (bestPos == null) {
            return null;
        }
        float vx = (bestPos.getX() - center.getX());
        float vy = Math.max(2.5F, bestPos.getY() - center.getY());
        float vz = (bestPos.getZ() - center.getZ());
        Vector3f dir = new Vector3f(vx, vy, vz);
        if (Float.compare(dir.lengthSquared(), 1e-4F) == -1) {
            return null;
        }
        return dir.normalize();
    }

    private static boolean emitSoftOctagonShadow(
        ClientLevel level, BufferBuilder builder, Matrix4f matrix,
        AABB box, float projScaleX, float projScaleZ, float alpha, float spreadScale
    ) {
        double baseX = (box.minX + box.maxX) * 0.5D;
        double baseZ = (box.minZ + box.maxZ) * 0.5D;
        double h = box.getYsize();

        double midShiftX = projScaleX * (h * 0.45D);
        double midShiftZ = projScaleZ * (h * 0.45D);
        double groundY = findGroundY(level, baseX + midShiftX, box.minY + 0.55D, baseZ + midShiftZ);
        if (Double.isNaN(groundY)) {
            return false;
        }

        float y = (float) (groundY + 0.042D);
        float bottomHeight = (float) Math.max(0.0D, box.minY - groundY);
        float topHeight = (float) Math.max(0.08D, box.maxY - groundY);

        float bShiftX = projScaleX * bottomHeight;
        float bShiftZ = projScaleZ * bottomHeight;
        float tShiftX = projScaleX * topHeight;
        float tShiftZ = projScaleZ * topHeight;

        float cx = (float) (baseX + (bShiftX + tShiftX) * 0.5F);
        float cz = (float) (baseZ + (bShiftZ + tShiftZ) * 0.5F);

        float stretchX = Math.abs(tShiftX - bShiftX) * 0.48F;
        float stretchZ = Math.abs(tShiftZ - bShiftZ) * 0.48F;
        float penumbra = Mth.clamp(0.32F + topHeight * 0.06F, 0.32F, 0.90F);

        float rx = ((float) (box.getXsize() * 0.5D) + stretchX + penumbra) * spreadScale;
        float rz = ((float) (box.getZsize() * 0.5D) + stretchZ + penumbra) * spreadScale;

        float inRx = rx * 0.50F;
        float inRz = rz * 0.50F;
        float d = 0.7071F;

        float sr = 0.02F;
        float sg = 0.03F;
        float sb = 0.08F;

        builder.vertex(matrix, cx - inRx, y, cz - inRz * d).color(sr, sg, sb, alpha).endVertex();
        builder.vertex(matrix, cx - inRx * d, y, cz + inRz).color(sr, sg, sb, alpha).endVertex();
        builder.vertex(matrix, cx + inRx, y, cz + inRz * d).color(sr, sg, sb, alpha).endVertex();
        builder.vertex(matrix, cx + inRx * d, y, cz - inRz).color(sr, sg, sb, alpha).endVertex();

        float[] ix = {cx - inRx, cx - inRx * d, cx + inRx * d, cx + inRx, cx + inRx * d, cx - inRx * d};
        float[] iz = {cz, cz + inRz, cz + inRz, cz, cz - inRz, cz - inRz};
        float[] ox = {cx - rx, cx - rx * d, cx + rx * d, cx + rx, cx + rx * d, cx - rx * d};
        float[] oz = {cz, cz + rz, cz + rz, cz, cz - rz, cz - rz};

        for (int i = 0; i < 6; i++) {
            int next = (i + 1) % 6;
            builder.vertex(matrix, ox[i], y, oz[i]).color(sr, sg, sb, 0.0F).endVertex();
            builder.vertex(matrix, ox[next], y, oz[next]).color(sr, sg, sb, 0.0F).endVertex();
            builder.vertex(matrix, ix[next], y, iz[next]).color(sr, sg, sb, alpha).endVertex();
            builder.vertex(matrix, ix[i], y, iz[i]).color(sr, sg, sb, alpha).endVertex();
        }
        return true;
    }

    private static double findGroundY(ClientLevel level, double x, double startY, double z) {
        int bx = Mth.floor(x);
        int bz = Mth.floor(z);
        int startBy = Mth.floor(startY);
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos(bx, startBy, bz);

        for (int dy = 0; dy <= 24; dy++) {
            pos.setY(startBy - dy);
            BlockState state = level.getBlockState(pos);
            if (state.isAir() || !state.getFluidState().isEmpty() || state.getBlock() instanceof LeavesBlock) {
                continue;
            }
            VoxelShape shape = state.getCollisionShape(level, pos);
            if (!shape.isEmpty()) {
                double top = pos.getY() + shape.max(Direction.Axis.Y);
                if (Double.compare(top, startY + 0.45D) != 1) {
                    return top;
                }
            }
        }
        return Double.NaN;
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
        float viewCone = Mth.clamp((lookDotSun + 0.78F) / 1.58F, 0.35F, 1.0F);

        float lowSunBoost = 1.0F - Mth.clamp(light.toLightDir.y / 0.45F, 0.0F, 0.55F);
        float effectiveIntensity = Math.max(light.intensity, light.isSun ? 0.55F : 0.25F);
        float baseRayAlpha = effectiveIntensity * lowSunBoost * viewCone * (light.isSun ? 0.165F : 0.085F);
        if (underwater) {
            baseRayAlpha *= 0.65F;
        }
        if (Float.compare(baseRayAlpha, 0.012F) != 1) {
            return;
        }

        long gameTick = level.getGameTime();
        if (gameTick - lastPortalScanTick >= 10L || Long.compare(gameTick, lastPortalScanTick) == -1) {
            lastPortalScanTick = gameTick;
            scanLightPortals(level, camPos, light.toLightDir, light.rayDir, maxShadowDist, underwater);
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
                float nearFade = Mth.clamp((distToCam - 1.2F) / 3.5F, 0.0F, 1.0F);
                float farFade = 1.0F - Mth.clamp(distToCam / (float) maxShadowDist, 0.0F, 1.0F);
                if (Float.compare(nearFade * farFade, 0.04F) != 1) {
                    continue;
                }

                Vector3f side = new Vector3f(rayDir).cross(toCam);
                if (Float.compare(side.lengthSquared(), 1e-5F) == -1) {
                    continue;
                }
                side.normalize();

                float shimmer = 0.88F + 0.12F * Mth.sin(timeSec + portal.seed + distToCam * 0.22F);
                float peakAlpha = Mth.clamp(baseRayAlpha * shimmer * nearFade * farFade, 0.0F, 0.18F);
                if (Float.compare(peakAlpha, 0.008F) != 1) {
                    continue;
                }

                float len = portal.maxLength;
                float midLen = len * 0.38F;
                float wTop = portal.halfWidth;
                float wMid = wTop * 1.45F;
                float wBot = wTop * 2.15F;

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

            if (!underwater && light.isSun && Float.compare(lookDotSun, 0.15F) == 1) {
                float horizonFactor = 1.0F - Mth.clamp(light.toLightDir.y / 0.42F, 0.0F, 1.0F);
                float fanAlpha = Mth.clamp(lookDotSun * (0.045F + 0.095F * horizonFactor), 0.0F, 0.14F);
                if (Float.compare(fanAlpha, 0.008F) == 1) {
                    Vector3f right = new Vector3f(light.toLightDir).cross(new Vector3f(0.0F, 1.0F, 0.0F));
                    if (Float.compare(right.lengthSquared(), 1e-4F) == -1) {
                        right.set(1.0F, 0.0F, 0.0F);
                    }
                    right.normalize();
                    Vector3f up = new Vector3f(right).cross(light.toLightDir).normalize();

                    float dist = 42.0F;
                    float cx = (float) (camPos.x + light.toLightDir.x * dist);
                    float cy = (float) (camPos.y + light.toLightDir.y * dist);
                    float cz = (float) (camPos.z + light.toLightDir.z * dist);

                    int fanCount = 11;
                    for (int i = 0; i < fanCount; i++) {
                        float ang = (float) (i * Math.PI * 2.0D / fanCount + timeSec * 0.12F);
                        float dx = right.x * Mth.cos(ang) + up.x * Mth.sin(ang);
                        float dy = right.y * Mth.cos(ang) + up.y * Mth.sin(ang);
                        float dz = right.z * Mth.cos(ang) + up.z * Mth.sin(ang);

                        float px = -dy;
                        float py = dx;
                        float pz = dz * 0.25F;
                        Vector3f perp = new Vector3f(px, py, pz);
                        if (Float.compare(perp.lengthSquared(), 1e-4F) == -1) {
                            perp.set(right);
                        }
                        perp.normalize();

                        float rayLen = 26.0F + 6.0F * Mth.sin(i * 1.9F + timeSec);
                        float ex = cx + dx * rayLen;
                        float ey = cy + dy * rayLen;
                        float ez = cz + dz * rayLen;

                        float pulse = 0.72F + 0.28F * Mth.sin(timeSec * 1.4F + i * 1.7F);
                        emitFullBeamSegment(
                            builder, matrix, cx, cy, cz, ex, ey, ez,
                            perp, 1.4F, 4.8F, r, g, b, fanAlpha * pulse, 0.0F
                        );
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
                        CACHED_LIGHT_PORTALS.add(new LightPortal(origin, 1.35F, beamLen, (baseX + dx) * 0.5F, false));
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
                    if (Integer.compare(sky, 9) == -1) {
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
                        if ((hash & 3) == 0 && level.getBlockState(pos.below()).isAir()) {
                            portalWidth = 1.30F;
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
                            portalWidth = 1.45F;
                        } else if ((nSolid && sSolid) || (eSolid && wSolid) || (roofAbove && (nSolid || sSolid || eSolid || wSolid))) {
                            portalWidth = 1.20F;
                        }
                    }

                    if (Float.compare(portalWidth, 0.0F) != 1) {
                        continue;
                    }

                    Vec3 origin = Vec3.atCenterOf(pos);
                    if (isOccludedByTerrain(level, origin, toLight, MAX_RAY_TRACE_DIST)) {
                        continue;
                    }

                    float beamLen = measureBeamLength(level, origin, rayDir, 28.0F);
                    if (Float.compare(beamLen, 3.0F) == -1) {
                        continue;
                    }

                    float seed = (wx * 0.7F + wz * 1.3F);
                    CACHED_LIGHT_PORTALS.add(new LightPortal(origin, portalWidth, beamLen, seed, false));
                    if (CACHED_LIGHT_PORTALS.size() >= 128) {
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
