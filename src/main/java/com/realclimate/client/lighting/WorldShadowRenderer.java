package com.realclimate.client.lighting;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.shaders.Uniform;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.realclimate.client.CloudRenderer;
import com.realclimate.client.SkyCapture;
import com.realclimate.client.SkySettings;
import com.realclimate.climate.MoonService;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RegisterClientCommandsEvent;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.common.Mod;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.joml.Matrix4f;
import org.joml.Vector3f;

/**
 * Тени всего мира от солнца/луны и от ближайших точечных источников света (факелы, лава, лампы). Три источника данных:
 * поле высот мира (ShadowField, дальние тени), локальная 3D-сетка блоков (VoxelGrid, пещеры, помещения, факелы) и
 * коробки сущностей. Два режима «приёмника»: mesh (сетка над землёй, проверенный) и depth (по буферу глубины кадра:
 * тени ложатся на стены, склоны, транспорт и мобов, без «плавающих» плоскостей).
 * Команды: /realclimate shadows on|off|mesh|depth, /realclimate shadowdebug.
 */
@Mod.EventBusSubscriber(modid = "real_climate", value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class WorldShadowRenderer {
    public static volatile ShaderInstance shader;

    private static final Logger LOGGER = LogManager.getLogger("real_climate");
    private static final int MAX_QUADS = 40000;
    private static final int MAX_BOXES = 24;
    private static final int MAX_LIGHTS = 4;
    private static final float[] BOXES = new float[MAX_BOXES * 6];
    private static final float[] LIGHTS = new float[MAX_LIGHTS * 4];

    private static final double[] LIGHT_POS = new double[MAX_LIGHTS * 4];
    private static int lightCount;
    private static long lightScanTick = -1000L;
    private static Vec3 lightScanPos = Vec3.ZERO;

    private static boolean failed;
    private static boolean userOn = true;
    private static boolean depthMode;
    private static boolean vanillaShadowsWereOn;
    private static String lastError = "нет";
    private static int lastQuads;
    private static int lastBoxes;
    private static double lastIntensity;
    private static boolean lastIsSun = true;
    private static float lastLightY;
    private static int frames;

    private WorldShadowRenderer() {
    }

    public static boolean isActive() {
        return shader != null && !failed && userOn && SkySettings.enabled();
    }

    private static double clamp(double v, double lo, double hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static double smoothstep(double a, double b, double x) {
        double t = clamp((x - a) / (b - a), 0.0D, 1.0D);
        return t * t * (3.0D - 2.0D * t);
    }

    @SubscribeEvent
    public static void onClientCommands(RegisterClientCommandsEvent e) {
        e.getDispatcher().register(Commands.literal("realclimate")
                .then(Commands.literal("shadows")
                        .then(Commands.literal("on").executes(ctx -> {
                            userOn = true;
                            failed = false;
                            say("Тени мира: ВКЛ");
                            return 1;
                        }))
                        .then(Commands.literal("off").executes(ctx -> {
                            userOn = false;
                            say("Тени мира: ВЫКЛ");
                            return 1;
                        }))
                        .then(Commands.literal("mesh").executes(ctx -> {
                            depthMode = false;
                            failed = false;
                            say("Тени: режим «mesh» (сетка над землёй)");
                            return 1;
                        }))
                        .then(Commands.literal("depth").executes(ctx -> {
                            depthMode = true;
                            failed = false;
                            say("Тени: режим «depth» (по буферу глубины). Если экран потемнел или поломался: /realclimate shadows mesh");
                            return 1;
                        })))
                .then(Commands.literal("shadowdebug").executes(ctx -> {
                    say(String.format(java.util.Locale.ROOT,
                            "Тени: активны=%b режим=%s сбой=%b ошибка=%s шейдер=%b | кадров=%d квадов=%d сущностей=%d источников света=%d сетка блоков=%b снято чанков=%d | свет: %s сила=%.2f высота источника=%.2f",
                            isActive(), depthMode ? "depth" : "mesh", failed, lastError, shader != null, frames, lastQuads,
                            lastBoxes, lightCount, VoxelGrid.ready(), ShadowField.sampledChunks(),
                            lastIsSun ? "солнце" : "луна", lastIntensity, lastLightY));
                    return 1;
                })));
    }

    private static void say(String s) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            mc.player.displayClientMessage(Component.literal(s), false);
        }
    }

    private static void set4(String name, double a, double b, double c, double d) {
        Uniform u = shader.getUniform(name);
        if (u != null) {
            u.set((float) a, (float) b, (float) c, (float) d);
        }
    }

    /** Ванильные круглые тени под сущностями мешают нашим: выключаем, пока наша система работает, и возвращаем потом. */
    private static void syncVanillaShadows(Minecraft mc, boolean active) {
        try {
            if (active) {
                if (mc.options.entityShadows().get()) {
                    mc.options.entityShadows().set(false);
                    vanillaShadowsWereOn = true;
                }
            } else if (vanillaShadowsWereOn) {
                mc.options.entityShadows().set(true);
                vanillaShadowsWereOn = false;
            }
        } catch (Throwable ignored) {
            // не критично
        }
    }

    @SubscribeEvent
    public static void onStage(RenderLevelStageEvent e) {
        if (e.getStage() != RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        boolean shaderPackLoaded = ModList.get().isLoaded("oculus") || ModList.get().isLoaded("iris");
        syncVanillaShadows(mc, isActive() && !shaderPackLoaded);
        if (!isActive() || shaderPackLoaded) {
            return;
        }
        ClientLevel lv = mc.level;
        if (lv == null || mc.player == null || lv.dimension() != Level.OVERWORLD) {
            return;
        }
        try {
            render(e, mc, lv);
        } catch (Throwable t) {
            failed = true;
            lastError = String.valueOf(t);
            LOGGER.error("Тени мира отключены из-за ошибки", t);
            restore();
        }
    }

    private static void restore() {
        try {
            RenderSystem.enableDepthTest();
            RenderSystem.enableCull();
            RenderSystem.depthMask(true);
            RenderSystem.disableBlend();
            RenderSystem.defaultBlendFunc();
        } catch (Throwable ignored) {
            // состояние восстановится на следующем кадре
        }
    }

    /** Сущности рядом с камерой (включая игрока, мобов и транспорт из любых модов) → коробки относительно камеры. */
    private static int collectBoxes(ClientLevel lv, Vec3 cp, float pt) {
        double range = 56.0D;
        AABB search = new AABB(cp, cp).inflate(range);
        List<Entity> list = new ArrayList<>();
        for (Entity en : lv.getEntities((Entity) null, search)) {
            if (en.isInvisible() || en.isSpectator() || en instanceof ItemEntity || en.isRemoved()) {
                continue;
            }
            AABB b = en.getBoundingBox();
            if (b.getXsize() < 0.15D || b.getYsize() < 0.15D) {
                continue;
            }
            list.add(en);
        }
        list.sort((a, b) -> Double.compare(a.distanceToSqr(cp), b.distanceToSqr(cp)));
        int n = 0;
        for (Entity en : list) {
            if (n >= MAX_BOXES) {
                break;
            }
            double lx = net.minecraft.util.Mth.lerp(pt, en.xOld, en.getX()) - en.getX();
            double ly = net.minecraft.util.Mth.lerp(pt, en.yOld, en.getY()) - en.getY();
            double lz = net.minecraft.util.Mth.lerp(pt, en.zOld, en.getZ()) - en.getZ();
            AABB b = en.getBoundingBox().move(lx, ly, lz);
            int o = n * 6;
            BOXES[o] = (float) (b.minX - cp.x);
            BOXES[o + 1] = (float) (b.minY - cp.y);
            BOXES[o + 2] = (float) (b.minZ - cp.z);
            BOXES[o + 3] = (float) (b.maxX - cp.x);
            BOXES[o + 4] = (float) (b.maxY - cp.y);
            BOXES[o + 5] = (float) (b.maxZ - cp.z);
            n++;
        }
        for (int i = n * 6; i < BOXES.length; i++) {
            BOXES[i] = 0.0F;
        }
        return n;
    }

    /** Ищем блоки, которые светятся (факелы, лава, лампы, костры), и берём ближайшие с минимальным расстоянием друг от друга. */
    private static void scanLights(ClientLevel lv, Vec3 cp) {
        List<double[]> found = new ArrayList<>();
        int cx = (int) Math.floor(cp.x);
        int cy = (int) Math.floor(cp.y);
        int cz = (int) Math.floor(cp.z);
        BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();
        outer:
        for (int dx = -20; dx <= 20; dx++) {
            for (int dz = -20; dz <= 20; dz++) {
                for (int dy = -8; dy <= 14; dy++) {
                    mp.set(cx + dx, cy + dy, cz + dz);
                    BlockState st = lv.getBlockState(mp);
                    int em = st.getLightEmission();
                    if (em < 7) {
                        continue;
                    }
                    found.add(new double[] {cx + dx + 0.5D, cy + dy + 0.5D, cz + dz + 0.5D, em / 15.0D});
                    if (found.size() >= 600) {
                        break outer;
                    }
                }
            }
        }
        found.sort((a, b) -> {
            double da = (a[0] - cp.x) * (a[0] - cp.x) + (a[1] - cp.y) * (a[1] - cp.y) + (a[2] - cp.z) * (a[2] - cp.z);
            double db = (b[0] - cp.x) * (b[0] - cp.x) + (b[1] - cp.y) * (b[1] - cp.y) + (b[2] - cp.z) * (b[2] - cp.z);
            return Double.compare(da, db);
        });
        int n = 0;
        for (double[] f : found) {
            if (n >= MAX_LIGHTS) {
                break;
            }
            boolean tooClose = false;
            for (int i = 0; i < n; i++) {
                double dx = f[0] - LIGHT_POS[i * 4];
                double dy = f[1] - LIGHT_POS[i * 4 + 1];
                double dz = f[2] - LIGHT_POS[i * 4 + 2];
                if (dx * dx + dy * dy + dz * dz < 9.0D) {
                    tooClose = true;
                    break;
                }
            }
            if (tooClose) {
                continue;
            }
            System.arraycopy(f, 0, LIGHT_POS, n * 4, 4);
            n++;
        }
        lightCount = n;
    }

    private static void render(RenderLevelStageEvent e, Minecraft mc, ClientLevel lv) {
        float pt = e.getPartialTick();
        Vec3 cp = e.getCamera().getPosition();

        int viewChunks = Math.max(4, Math.min(10, mc.options.getEffectiveRenderDistance()));
        ShadowField.update(lv, cp.x, cp.z, lv.getGameTime(), viewChunks, 4);

        long gt = lv.getGameTime();
        VoxelGrid.update(lv, cp.x, cp.y, cp.z, gt);
        if (gt - lightScanTick >= 10L || gt < lightScanTick || cp.distanceToSqr(lightScanPos) > 25.0D) {
            lightScanTick = gt;
            lightScanPos = cp;
            scanLights(lv, cp);
        }

        // --- небесный свет: солнце или луна по направлению, каким их рисует небо
        boolean sky = SkyCapture.ready() && CloudRenderer.shadowDataReady();
        Vector3f light = new Vector3f(0.0F, 1.0F, 0.0F);
        double intensity = 0.0D;
        boolean useSun = true;
        if (sky) {
            Vector3f sd = SkyCapture.sunDir();
            Vector3f md = SkyCapture.moonDir();
            float rain = lv.getRainLevel(pt);
            float thunder = lv.getThunderLevel(pt);
            double weather = clamp(1.0D - 0.72D * rain - 0.25D * thunder, 0.10D, 1.0D);
            double sunI = smoothstep(-0.02D, 0.14D, sd.y) * weather;
            double ph = MoonService.phase(System.currentTimeMillis());
            double moonLit = (1.0D - Math.cos(2.0D * Math.PI * ph)) * 0.5D;
            double moonI = smoothstep(0.02D, 0.25D, md.y) * (0.10D + 0.55D * moonLit) * 0.55D * weather;
            useSun = sunI >= moonI;
            light = new Vector3f(useSun ? sd : md);
            intensity = Math.max(sunI, moonI);
        }
        lastIntensity = intensity;
        lastIsSun = useSun;
        lastLightY = light.y;
        boolean celestial = sky && intensity >= 0.03D && light.y >= 0.02F;
        if (!celestial && lightCount == 0) {
            return;
        }

        Matrix4f pose = e.getPoseStack().last().pose();
        int radius = Math.max(40, Math.min(72, viewChunks * 16));

        // --- униформы
        Matrix4f inv = new Matrix4f(pose).invert();
        Uniform uInv = shader.getUniform("InvViewMat");
        if (uInv != null) {
            uInv.set(inv);
        }
        double mx = ((cp.x % 512.0D) + 512.0D) % 512.0D;
        double mz = ((cp.z % 512.0D) + 512.0D) % 512.0D;
        int nBoxes = collectBoxes(lv, cp, pt);
        lastBoxes = nBoxes;
        set4("uCamMod", mx, cp.y, mz, radius);
        set4("uCamAbs", cp.x, cp.y, cp.z, 0.0D);
        set4("uLight", celestial ? light.x : 0.0D, celestial ? light.y : 1.0D, celestial ? light.z : 0.0D, celestial ? intensity : 0.0D);
        set4("uShadow", useSun ? 0.62D : 0.40D, 80.0D, 36.0D, nBoxes);
        Uniform ub = shader.getUniform("uBoxes");
        if (ub != null) {
            ub.set(BOXES);
        }
        for (int i = 0; i < MAX_LIGHTS; i++) {
            if (i < lightCount) {
                LIGHTS[i * 4] = (float) (LIGHT_POS[i * 4] - cp.x);
                LIGHTS[i * 4 + 1] = (float) (LIGHT_POS[i * 4 + 1] - cp.y);
                LIGHTS[i * 4 + 2] = (float) (LIGHT_POS[i * 4 + 2] - cp.z);
                LIGHTS[i * 4 + 3] = (float) LIGHT_POS[i * 4 + 3];
            } else {
                LIGHTS[i * 4] = 0.0F;
                LIGHTS[i * 4 + 1] = 0.0F;
                LIGHTS[i * 4 + 2] = 0.0F;
                LIGHTS[i * 4 + 3] = 0.0F;
            }
        }
        Uniform ul = shader.getUniform("uLights");
        if (ul != null) {
            ul.set(LIGHTS);
        }

        // глубоко под землёй (пещера) тень от неба не добавляет тёмноты поверх родного освещения
        int skyAtCam = lv.getBrightness(LightLayer.SKY, BlockPos.containing(cp));
        double skyK = 0.30D + 0.70D * smoothstep(2.0D, 10.0D, skyAtCam);

        double[] cl = sky ? CloudRenderer.shadowParams() : new double[8];
        set4("uCloud", cl[0], cl[1], 0.0D, 0.0D);
        set4("uCloud2", lightCount, 0.0D, 0.0D, cl[7]);
        set4("uWind", cl[5], cl[6], 0.0D, 0.0D);
        set4("uLayer", cl[2], cl[3], skyK, cl[4]);
        if (VoxelGrid.ready()) {
            set4("uVoxOrg", VoxelGrid.originX() - cp.x, VoxelGrid.originY() - cp.y, VoxelGrid.originZ() - cp.z, 1.0D);
        } else {
            set4("uVoxOrg", 0.0D, 0.0D, 0.0D, 0.0D);
        }
        shader.setSampler("HeightMap", ShadowField.textureId());
        shader.setSampler("VoxelMap", VoxelGrid.textureId());

        Tesselator tess = Tesselator.getInstance();
        BufferBuilder bb = tess.getBuilder();
        bb.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION);
        int quads = 0;

        if (depthMode) {
            // --- режим по буферу глубины: один полноэкранный прямоугольник
            RenderTarget rt = mc.getMainRenderTarget();
            Uniform uip = shader.getUniform("InvProjMat");
            if (uip != null) {
                uip.set(new Matrix4f(e.getProjectionMatrix()).invert());
            }
            set4("uScreen", 1.0D, rt.width, rt.height, 0.0D);
            shader.setSampler("DepthMap", rt.getDepthTextureId());
            bb.vertex(-1.0D, -1.0D, 0.0D).endVertex();
            bb.vertex(1.0D, -1.0D, 0.0D).endVertex();
            bb.vertex(1.0D, 1.0D, 0.0D).endVertex();
            bb.vertex(-1.0D, 1.0D, 0.0D).endVertex();
            quads = 1;
        } else {
            // --- сетка-приёмник над поверхностью земли (по одной клетке на столбец)
            set4("uScreen", 0.0D, 1.0D, 1.0D, 0.0D);
            shader.setSampler("DepthMap", ShadowField.textureId());
            Vector3f tmp = new Vector3f();
            int ix0 = (int) Math.floor(cp.x);
            int iz0 = (int) Math.floor(cp.z);
            int r2 = radius * radius;
            for (int dz = -radius; dz <= radius && quads < MAX_QUADS; dz++) {
                for (int dx = -radius; dx <= radius; dx++) {
                    int d2 = dx * dx + dz * dz;
                    if (d2 > r2) {
                        continue;
                    }
                    int wx = ix0 + dx;
                    int wz = iz0 + dz;
                    float g = ShadowField.ground(wx, wz);
                    if (Float.isNaN(g)) {
                        continue;
                    }
                    double dist = Math.sqrt(d2);
                    float y = (float) (g + 0.02D + 0.0007D * dist - cp.y);
                    float x0 = (float) (wx - cp.x);
                    float z0 = (float) (wz - cp.z);
                    put(bb, pose, tmp, x0, y, z0);
                    put(bb, pose, tmp, x0 + 1.0F, y, z0);
                    put(bb, pose, tmp, x0 + 1.0F, y, z0 + 1.0F);
                    put(bb, pose, tmp, x0, y, z0 + 1.0F);
                    quads++;
                }
            }
        }
        lastQuads = quads;
        BufferBuilder.RenderedBuffer rb = bb.end();
        if (quads == 0) {
            rb.release();
            return;
        }

        RenderSystem.setShader(() -> shader);
        if (depthMode) {
            RenderSystem.disableDepthTest();
        } else {
            RenderSystem.enableDepthTest();
        }
        RenderSystem.depthMask(false);
        RenderSystem.disableCull();
        RenderSystem.enableBlend();
        RenderSystem.blendFuncSeparate(
                GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA,
                GlStateManager.SourceFactor.ONE, GlStateManager.DestFactor.ZERO);
        BufferUploader.drawWithShader(rb);
        restore();
        frames++;
    }

    private static void put(BufferBuilder bb, Matrix4f pose, Vector3f tmp, float x, float y, float z) {
        tmp.set(x, y, z);
        pose.transformPosition(tmp);
        bb.vertex(tmp.x, tmp.y, tmp.z).endVertex();
    }
}
