package com.realclimate.client.lighting;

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
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.Level;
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
 * Тени всего мира от солнца и луны по направлению, каким их рисует небо. Поле высот из блоков хранится в координатах мира
 * (ShadowField), приёмник тени - сетка поверх земли вокруг камеры, а сама тень считается в шейдере трассировкой луча
 * от точки к светилу по этому полю, через коробки сущностей и через облака. Смещение игрока не меняет тени.
 * Команды: /realclimate shadows on|off, /realclimate shadowdebug.
 */
@Mod.EventBusSubscriber(modid = "real_climate", value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class WorldShadowRenderer {
    public static volatile ShaderInstance shader;

    private static final Logger LOGGER = LogManager.getLogger("real_climate");
    private static final int MAX_QUADS = 40000;
    private static final int MAX_BOXES = 24;
    private static final float[] BOXES = new float[MAX_BOXES * 6];

    private static boolean failed;
    private static boolean userOn = true;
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
                            say("Тени мира: ВЫКЛ (включается старый расчёт теней)");
                            return 1;
                        })))
                .then(Commands.literal("shadowdebug").executes(ctx -> {
                    say(String.format(java.util.Locale.ROOT,
                            "Тени: активны=%b сбой=%b ошибка=%s шейдер=%b | кадров=%d квадов=%d сущностей=%d снято чанков=%d | свет: %s сила=%.2f высота источника=%.2f",
                            isActive(), failed, lastError, shader != null, frames, lastQuads, lastBoxes,
                            ShadowField.sampledChunks(), lastIsSun ? "солнце" : "луна", lastIntensity, lastLightY));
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

    @SubscribeEvent
    public static void onStage(RenderLevelStageEvent e) {
        if (e.getStage() != RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS) {
            return;
        }
        if (!isActive()) {
            return;
        }
        if (ModList.get().isLoaded("oculus") || ModList.get().isLoaded("iris")) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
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

    private static void render(RenderLevelStageEvent e, Minecraft mc, ClientLevel lv) {
        float pt = e.getPartialTick();
        Vec3 cp = e.getCamera().getPosition();

        int viewChunks = Math.max(4, Math.min(10, mc.options.getEffectiveRenderDistance()));
        ShadowField.update(lv, cp.x, cp.z, lv.getGameTime(), viewChunks, 4);

        if (!SkyCapture.ready() || !CloudRenderer.shadowDataReady()) {
            return;
        }

        // --- свет: солнце или луна по направлению, каким их рисует небо
        Vector3f sd = SkyCapture.sunDir();
        Vector3f md = SkyCapture.moonDir();
        float rain = lv.getRainLevel(pt);
        float thunder = lv.getThunderLevel(pt);
        double weather = clamp(1.0D - 0.72D * rain - 0.25D * thunder, 0.10D, 1.0D);
        double sunI = smoothstep(-0.02D, 0.14D, sd.y) * weather;
        double ph = MoonService.phase(System.currentTimeMillis());
        double moonLit = (1.0D - Math.cos(2.0D * Math.PI * ph)) * 0.5D;
        double moonI = smoothstep(0.02D, 0.25D, md.y) * (0.10D + 0.55D * moonLit) * 0.55D * weather;
        boolean useSun = sunI >= moonI;
        Vector3f light = useSun ? sd : md;
        double intensity = Math.max(sunI, moonI);
        lastIntensity = intensity;
        lastIsSun = useSun;
        lastLightY = light.y;
        if (intensity < 0.03D || light.y < 0.02F) {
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
        set4("uLight", light.x, light.y, light.z, intensity);
        set4("uShadow", useSun ? 0.62D : 0.40D, 80.0D, 36.0D, nBoxes);
        Uniform ub = shader.getUniform("uBoxes");
        if (ub != null) {
            ub.set(BOXES);
        }
        double[] cl = CloudRenderer.shadowParams();
        set4("uCloud", cl[0], cl[1], 0.0D, 0.0D);
        set4("uCloud2", 0.0D, 0.0D, 0.0D, cl[7]);
        set4("uWind", cl[5], cl[6], 0.0D, 0.0D);
        set4("uLayer", cl[2], cl[3], 0.0D, cl[4]);
        shader.setSampler("HeightMap", ShadowField.textureId());

        // --- сетка-приёмник над поверхностью земли (по одной клетке на столбец)
        Tesselator tess = Tesselator.getInstance();
        BufferBuilder bb = tess.getBuilder();
        bb.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION);
        Vector3f tmp = new Vector3f();
        int ix0 = (int) Math.floor(cp.x);
        int iz0 = (int) Math.floor(cp.z);
        int r2 = radius * radius;
        int quads = 0;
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
        lastQuads = quads;
        BufferBuilder.RenderedBuffer rb = bb.end();
        if (quads == 0) {
            rb.release();
            return;
        }

        RenderSystem.setShader(() -> shader);
        RenderSystem.enableDepthTest();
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
