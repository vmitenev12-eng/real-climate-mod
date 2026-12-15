package com.realclimate.client;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.shaders.Uniform;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.realclimate.RealClimate;
import com.realclimate.climate.MoonService;
import com.realclimate.climate.SkyWeatherState;
import net.minecraft.client.Camera;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.material.FogType;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RegisterClientCommandsEvent;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.joml.Matrix4f;
import org.joml.Vector3f;

/**
 * Отдельные облака в мире (на абсолютных высотах y=215..310), с объёмным светом.
 * Рисуются набором сферических «оболочек» вокруг камеры от дальней к ближней на стадии AFTER_PARTICLES
 * с тестом глубины: рельеф закрывает облака железом, сквозь облака можно пройти. Купол на AFTER_SKY рисует
 * только закатные градиенты, почти прозрачные перистые и гало: солнце, луна и звёзды не перекрываются.
 *
 * В дождь небо плавно затягивается сплошным слоем облаков (параметр покрытия уходит за 1.0 до 2.0, шейдеры
 * превращают это в снижение порога шума). Уровень «затянутости» сглаживается по времени, чтобы
 * кратковременные скачки серверной погоды не давали моргания.
 *
 * Важно про смешивание: BlendMode майнкрафта помнит последний применённый режим и пропускает повторную установку.
 * Если после кадра вызвать RenderSystem.disableBlend(), то со второго кадра смешивание шейдера не включается и
 * всё рисуется без прозрачности (чёрное небо, чёрные облака). Поэтому смешивание задаётся явно перед каждым выводом.
 * /realclimate skydebug показывает состояние неба, skyreset сбрасывает сбои.
 */
@Mod.EventBusSubscriber(modid = RealClimate.MODID, value = Dist.CLIENT)
public final class CloudRenderer {
    static volatile ShaderInstance shader;

    private static final Logger LOGGER = LogManager.getLogger("real_climate");
    private static final int SEG = 32;
    private static final int RINGS = 12;
    private static final float RADIUS = 64.0F;
    private static final float EL_MIN = -12.0F;
    private static final float EL_MAX = 90.0F;
    private static final double WIND_VISUAL = 0.8D;
    private static final double WIND_MIN = 0.8D;
    private static final int SEG_S = 48;
    private static final int MAX_QUADS = 100000;
    private static final int MAX_RETRIES = 6;

    private static final float[] DOME = buildDome();
    private static final float[] TV = new float[DOME.length];
    private static final double[] AZ_S = new double[SEG_S + 1];
    private static final double[] AZ_C = new double[SEG_S + 1];

    static {
        for (int i = 0; i <= SEG_S; i++) {
            double a = 2.0D * Math.PI * i / SEG_S;
            AZ_S[i] = Math.sin(a);
            AZ_C[i] = Math.cos(a);
        }
    }

    private static boolean failed;
    private static boolean shellsFailed;
    private static int shellFailCount;
    private static long shellRetryAtMs;
    private static String lastError = "нет";
    private static int lastQuads;
    private static int domeFrames;
    private static int shellFrames;
    private static CloudStatus savedClouds;
    private static boolean overrodeClouds;
    private static double windX;
    private static double windZ;
    private static long lastNs;
    private static boolean smoothInit;
    private static float sCover = 0.3F;
    private static float sSoon = 0.3F;
    private static float sHum = 0.5F;
    private static float sTemp = 10.0F;
    private static float sWindMs = 3.0F;
    private static float sWindFrom = 270.0F;
    private static float sOver;

    private static boolean frameReady;
    private static boolean fHigh;
    private static double fCover;
    private static double fDensity;
    private static double fBase;
    private static double fThick;
    private static double fExt;
    private static double fStorm;
    private static double fCirrus;
    private static double fHalo;
    private static double fMoonW;
    private static double fTime;
    private static double fCamY;
    private static double fSkyR = 0.5D;
    private static double fSkyG = 0.6D;
    private static double fSkyB = 0.9D;
    private static final Vector3f F_SUN = new Vector3f(0.0F, 1.0F, 0.0F);
    private static final Vector3f F_MOON = new Vector3f(0.0F, -1.0F, 0.0F);
    private static double fRMax = 600.0D;

    private static float[] shellR = new float[0];
    private static double shellBuiltRMax = -1.0D;
    private static boolean shellBuiltHigh;
    private static float shellK = 0.06F;
    private static float shellM = 3.0F;

    private CloudRenderer() {
    }

    /** Для теней мира: если небо уже рисовалось в этом кадре, параметры облаков актуальны. */
    public static boolean shadowDataReady() {
        return domeFrames > 0 && !failed;
    }

    /** Параметры облаков для тени на земле: {покрытие, плотность, основание, толщина, ослабление, ветер x, ветер z, время}. */
    public static double[] shadowParams() {
        return new double[] {fCover, fDensity, fBase, fThick, fExt, windX, windZ, fTime};
    }

    private static float[] buildDome() {
        float[] d = new float[(RINGS + 1) * (SEG + 1) * 3];
        int k = 0;
        for (int r = 0; r <= RINGS; r++) {
            double el = Math.toRadians(EL_MIN + (EL_MAX - EL_MIN) * r / RINGS);
            for (int s = 0; s <= SEG; s++) {
                double az = 2.0D * Math.PI * s / SEG;
                d[k++] = (float) (Math.cos(el) * Math.sin(az));
                d[k++] = (float) Math.sin(el);
                d[k++] = (float) (-Math.cos(el) * Math.cos(az));
            }
        }
        return d;
    }

    private static double clamp(double v, double lo, double hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static double smoothstep(double a, double b, double x) {
        double t = clamp((x - a) / (b - a), 0.0D, 1.0D);
        return t * t * (3.0D - 2.0D * t);
    }

    private static double lerp(double a, double b, double t) {
        return a + (b - a) * t;
    }

    /** Явное премультиплицированное смешивание, не полагаясь на кэш BlendMode шейдера. */
    private static void enablePremultBlend() {
        RenderSystem.enableBlend();
        RenderSystem.blendFuncSeparate(
                GlStateManager.SourceFactor.ONE, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA,
                GlStateManager.SourceFactor.ONE, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
    }

    @SubscribeEvent
    public static void onClientCommands(RegisterClientCommandsEvent e) {
        e.getDispatcher().register(Commands.literal("realclimate")
                .then(Commands.literal("skydebug").executes(ctx -> {
                    say(debugText());
                    return 1;
                }))
                .then(Commands.literal("skyreset").executes(ctx -> {
                    failed = false;
                    shellsFailed = false;
                    shellFailCount = 0;
                    lastError = "нет";
                    say("Небо: сбои сброшены");
                    return 1;
                })));
    }

    private static void say(String s) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            mc.player.displayClientMessage(Component.literal(s), false);
        }
    }

    private static String debugText() {
        Minecraft mc = Minecraft.getInstance();
        ClientLevel lv = mc.level;
        long dayTime = lv == null ? -1L : lv.getDayTime();
        double starB = lv == null ? -1.0D : lv.getStarBrightness(1.0F);
        String base = String.format(java.util.Locale.ROOT,
                "Небо: failed=%b shellsFailed=%b ошибка=%s | кадров купол=%d оболочек=%d квадов=%d оболочек=%d rMax=%.0f | покрытие=%.2f затянутость в дождь=%.2f слой y=%.0f..%.0f камера y=%.0f гроза=%.2f перистые=%.2f погода=%b",
                failed, shellsFailed, lastError, domeFrames, shellFrames, lastQuads, shellR.length,
                fRMax, fCover, sOver, fBase, fBase + fThick, fCamY, fStorm, fCirrus, SkyWeatherState.valid());
        String sky = String.format(java.util.Locale.ROOT,
                " || время суток (тики)=%d высота солнца=%.2f луны=%.2f яркость звёзд=%.2f цвет неба=%.2f/%.2f/%.2f SkyCapture=%b",
                dayTime % 24000L, F_SUN.y, F_MOON.y, starB, fSkyR, fSkyG, fSkyB, SkyCapture.ready());
        return base + sky;
    }

    @SubscribeEvent
    public static void onClientTick(TickEvent.ClientTickEvent e) {
        if (e.phase != TickEvent.Phase.END) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        boolean want = shader != null && !failed && SkySettings.enabled() && mc.level != null;
        try {
            if (want && !overrodeClouds) {
                savedClouds = mc.options.cloudStatus().get();
                if (savedClouds != CloudStatus.OFF) {
                    mc.options.cloudStatus().set(CloudStatus.OFF);
                }
                overrodeClouds = true;
            } else if (!want && overrodeClouds) {
                if (savedClouds != null && savedClouds != CloudStatus.OFF) {
                    mc.options.cloudStatus().set(savedClouds);
                }
                overrodeClouds = false;
            }
        } catch (Throwable t) {
            overrodeClouds = false;
        }
    }

    private static void set4(String name, double a, double b, double c, double d) {
        Uniform u = shader.getUniform(name);
        if (u != null) {
            u.set((float) a, (float) b, (float) c, (float) d);
        }
    }

    private static void applyCommon(Matrix4f pose, Vec3 cam, double mode, double rMaxForShells) {
        Matrix4f inv = new Matrix4f(pose).invert();
        Uniform uInv = shader.getUniform("InvViewMat");
        if (uInv != null) {
            uInv.set(inv);
        }
        set4("uSun", F_SUN.x, F_SUN.y, F_SUN.z, 1.0D);
        set4("uMoon", F_MOON.x, F_MOON.y, F_MOON.z, fMoonW);
        set4("uCloud", fCover, fDensity, shellK, shellM);
        set4("uCloud2", fStorm, fCirrus, fHalo, fTime);
        set4("uWind", windX, windZ, 0.0D, 0.0D);
        set4("uQual", fHigh ? 14.0D : 8.0D, fHigh ? 4.0D : 3.0D, fHigh ? 1.0D : 0.0D, fHigh ? 2.0D : 1.0D);
        set4("uCam", cam.x, cam.y, cam.z, mode);
        set4("uLayer", fBase, fThick, rMaxForShells, fExt);
        set4("uSky", fSkyR, fSkyG, fSkyB, 1.0D);
    }

    private static void ensureShells(double rMax, boolean high) {
        if (Math.abs(rMax - shellBuiltRMax) < 1.0D && high == shellBuiltHigh && shellR.length > 0) {
            return;
        }
        double k = high ? 0.035D : 0.07D;
        double m = high ? 2.5D : 4.0D;
        double r = high ? 12.0D : 14.0D;
        float[] tmp = new float[160];
        int n = 0;
        while (r < rMax && n < tmp.length) {
            tmp[n++] = (float) r;
            r = r + r * k + m;
        }
        shellR = java.util.Arrays.copyOf(tmp, n);
        shellK = (float) k;
        shellM = (float) m;
        shellBuiltRMax = rMax;
        shellBuiltHigh = high;
    }

    @SubscribeEvent
    public static void onRender(RenderLevelStageEvent e) {
        RenderLevelStageEvent.Stage st = e.getStage();
        if (st == RenderLevelStageEvent.Stage.AFTER_SKY) {
            renderDome(e);
        } else if (st == RenderLevelStageEvent.Stage.AFTER_PARTICLES) {
            renderShells(e);
        }
    }

    private static void renderDome(RenderLevelStageEvent e) {
        frameReady = false;
        if (failed || shader == null || !SkySettings.enabled()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        ClientLevel lv = mc.level;
        if (lv == null || mc.player == null || lv.dimension() != Level.OVERWORLD) {
            return;
        }
        try {
            float pt = e.getPartialTick();
            long nowNs = System.nanoTime();
            double dt = lastNs == 0L ? 0.016D : Math.min(0.25D, (nowNs - lastNs) / 1.0e9D);
            lastNs = nowNs;

            float rain = lv.getRainLevel(pt);
            float thunder = lv.getThunderLevel(pt);
            float tCover;
            float tSoon;
            float tHum;
            float tTemp;
            float tWindMs;
            float tWindFrom;
            if (SkyWeatherState.valid()) {
                tCover = SkyWeatherState.cloud();
                tSoon = SkyWeatherState.soon();
                tHum = SkyWeatherState.humidity();
                tTemp = SkyWeatherState.tempC();
                tWindMs = SkyWeatherState.windMs();
                tWindFrom = SkyWeatherState.windFrom();
            } else {
                tCover = 0.30F;
                tSoon = 0.30F;
                tHum = 0.55F;
                tTemp = 10.0F;
                tWindMs = 3.0F;
                tWindFrom = 270.0F;
            }
            if (!smoothInit) {
                sCover = tCover;
                sSoon = tSoon;
                sHum = tHum;
                sTemp = tTemp;
                sWindMs = tWindMs;
                sWindFrom = tWindFrom;
                smoothInit = true;
            }
            float k = (float) Math.min(1.0D, dt / 8.0D);
            sCover += (tCover - sCover) * k;
            sSoon += (tSoon - sSoon) * k;
            sHum += (tHum - sHum) * k;
            sTemp += (tTemp - sTemp) * k;
            sWindMs += (tWindMs - sWindMs) * k;
            float dAng = ((tWindFrom - sWindFrom + 540.0F) % 360.0F) - 180.0F;
            sWindFrom = (sWindFrom + dAng * k + 360.0F) % 360.0F;

            // Затянутость в дождь: плавно (около 5 с), чтобы мелкие скачки погоды не моргали
            float overT = (float) smoothstep(0.05D, 0.60D, Math.max(rain, 0.8F * thunder));
            sOver += (overT - sOver) * (float) Math.min(1.0D, dt / 5.0D);

            double to = Math.toRadians(sWindFrom + 180.0D);
            double speed = Math.max(WIND_MIN, sWindMs * WIND_VISUAL);
            windX = (windX + Math.sin(to) * speed * dt) % 100000.0D;
            windZ = (windZ - Math.cos(to) * speed * dt) % 100000.0D;

            double eff = Math.max(sCover, 0.85D * sSoon);
            if (rain > 0.01F) {
                eff = Math.max(eff, 0.55D + 0.35D * rain);
            }
            double thick = smoothstep(0.55D, 0.92D, eff);
            thick = Math.max(thick, 0.85D * sOver);
            fBase = lerp(240.0D, 214.0D, thick);
            fThick = lerp(46.0D, 96.0D, thick);
            fDensity = 1.0D + 0.45D * sOver;
            fExt = lerp(0.034D, 0.050D, thick);
            fStorm = clamp(Math.max(rain * 0.8D, thunder) + thick * 0.22D + 0.12D * sOver, 0.0D, 1.0D);
            fCirrus = clamp(1.0D - eff * 1.35D, 0.0D, 1.0D) * 0.85D * (0.4D + 0.6D * sHum);
            double cov = clamp(Math.pow(eff, 0.9D) + 0.12D * thick, 0.0D, 1.0D);
            // 0..1 - обычное покрытие, до 2.0 - сплошная дождевая облачность (шейдеры снижают порог шума)
            fCover = cov * (1.0D - sOver) + 2.0D * sOver;
            fHalo = (sTemp < -10.0F && sHum > 0.7F && eff < 0.75D)
                    ? Math.min(1.0D, (-10.0D - sTemp) / 15.0D) * 0.8D : 0.0D;

            if (SkyCapture.ready()) {
                F_SUN.set(SkyCapture.sunDir());
                F_MOON.set(SkyCapture.moonDir());
            } else {
                float a = lv.getSunAngle(pt);
                F_SUN.set(-(float) Math.sin(a), (float) Math.cos(a), 0.0F);
                F_MOON.set(F_SUN).negate();
            }
            double ph = MoonService.phase(System.currentTimeMillis());
            double moonLit = (1.0D - Math.cos(2.0D * Math.PI * ph)) * 0.5D;
            fMoonW = 0.10D + 0.55D * moonLit;
            fTime = (nowNs / 1.0e9D) % 3600.0D;
            fHigh = SkySettings.quality() == SkySettings.HIGH;

            double rMax = 360.0D;
            try {
                rMax = clamp(mc.gameRenderer.getDepthFar() * 0.82D, 160.0D, 640.0D);
            } catch (Throwable ignored) {
                // остаётся значение по умолчанию
            }
            fRMax = rMax;
            ensureShells(rMax, fHigh);
            frameReady = true;

            if (shellsFailed && shellFailCount < MAX_RETRIES && System.currentTimeMillis() >= shellRetryAtMs) {
                shellsFailed = false;
            }

            Vec3 cp = e.getCamera().getPosition();
            fCamY = cp.y;
            try {
                Vec3 sc = lv.getSkyColor(cp, pt);
                fSkyR = sc.x;
                fSkyG = sc.y;
                fSkyB = sc.z;
            } catch (Throwable ignored) {
                // остаётся прошлый цвет неба
            }
            Matrix4f pose = e.getPoseStack().last().pose();
            applyCommon(pose, cp, 0.0D, rMax);

            for (int i = 0; i < DOME.length; i += 3) {
                Vector3f v = new Vector3f(DOME[i] * RADIUS, DOME[i + 1] * RADIUS, DOME[i + 2] * RADIUS);
                pose.transformPosition(v);
                TV[i] = v.x;
                TV[i + 1] = v.y;
                TV[i + 2] = v.z;
            }

            RenderSystem.setShader(() -> shader);
            RenderSystem.disableDepthTest();
            RenderSystem.depthMask(false);
            RenderSystem.disableCull();
            enablePremultBlend();
            BufferBuilder bb = Tesselator.getInstance().getBuilder();
            bb.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION);
            for (int r = 0; r < RINGS; r++) {
                for (int s = 0; s < SEG; s++) {
                    int a = (r * (SEG + 1) + s) * 3;
                    int b = (r * (SEG + 1) + s + 1) * 3;
                    int c = ((r + 1) * (SEG + 1) + s + 1) * 3;
                    int d = ((r + 1) * (SEG + 1) + s) * 3;
                    bb.vertex(TV[a], TV[a + 1], TV[a + 2]).endVertex();
                    bb.vertex(TV[b], TV[b + 1], TV[b + 2]).endVertex();
                    bb.vertex(TV[c], TV[c + 1], TV[c + 2]).endVertex();
                    bb.vertex(TV[d], TV[d + 1], TV[d + 2]).endVertex();
                }
            }
            BufferUploader.drawWithShader(bb.end());
            restoreState();
            domeFrames++;
        } catch (Throwable t) {
            failed = true;
            frameReady = false;
            lastError = "купол: " + t;
            LOGGER.error("Небо: облака отключены из-за ошибки рендера", t);
            restoreState();
        }
    }

    private static void restoreState() {
        try {
            RenderSystem.enableCull();
            RenderSystem.depthMask(true);
            RenderSystem.enableDepthTest();
            RenderSystem.disableBlend();
            RenderSystem.defaultBlendFunc();
        } catch (Throwable ignored) {
            // состояние восстановится на следующем кадре
        }
    }

    private static void vtx(BufferBuilder bb, Matrix4f pose, Vector3f tmp, double r, double ce, double se, int s) {
        tmp.set((float) (ce * AZ_S[s] * r), (float) (se * r), (float) (-ce * AZ_C[s] * r));
        pose.transformPosition(tmp);
        bb.vertex(tmp.x, tmp.y, tmp.z).endVertex();
    }

    private static void renderShells(RenderLevelStageEvent e) {
        if (!frameReady) {
            return;
        }
        frameReady = false;
        if (failed || shellsFailed || shader == null || fCover < 0.02D || shellR.length == 0) {
            return;
        }
        Camera camera = e.getCamera();
        if (camera.getFluidInCamera() != FogType.NONE) {
            return;
        }
        try {
            Vec3 cp = camera.getPosition();
            Matrix4f pose = e.getPoseStack().last().pose();
            applyCommon(pose, cp, 1.0D, fRMax);

            double h0 = fBase;
            double h1 = fBase + fThick;
            Vector3f tmp = new Vector3f();
            BufferBuilder bb = Tesselator.getInstance().getBuilder();
            bb.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION);
            int quads = 0;
            for (int i = shellR.length - 1; i >= 0 && quads < MAX_QUADS; i--) {
                double r = shellR[i];
                double lo = (h0 - cp.y) / r;
                double hi = (h1 - cp.y) / r;
                if (lo >= 0.9999D || hi <= -0.9999D) {
                    continue;
                }
                double e0 = Math.asin(Math.max(-1.0D, lo));
                double e1 = Math.asin(Math.min(1.0D, hi));
                double span = e1 - e0;
                if (span <= 1.0e-6D) {
                    continue;
                }
                int rows = Math.max(1, (int) Math.ceil(Math.toDegrees(span) / 9.0D));
                for (int rr = 0; rr < rows; rr++) {
                    double ea = e0 + span * rr / rows;
                    double eb = e0 + span * (rr + 1) / rows;
                    double cea = Math.cos(ea);
                    double sea = Math.sin(ea);
                    double ceb = Math.cos(eb);
                    double seb = Math.sin(eb);
                    for (int s = 0; s < SEG_S; s++) {
                        vtx(bb, pose, tmp, r, cea, sea, s);
                        vtx(bb, pose, tmp, r, cea, sea, s + 1);
                        vtx(bb, pose, tmp, r, ceb, seb, s + 1);
                        vtx(bb, pose, tmp, r, ceb, seb, s);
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
            RenderSystem.enableDepthTest();
            RenderSystem.depthMask(false);
            RenderSystem.disableCull();
            enablePremultBlend();
            BufferUploader.drawWithShader(rb);
            restoreState();
            shellFrames++;
        } catch (Throwable t) {
            shellsFailed = true;
            shellFailCount++;
            shellRetryAtMs = System.currentTimeMillis() + 3000L;
            lastError = "оболочки: " + t;
            LOGGER.error("Небо: объёмные облака в мире дали сбой (попытка " + shellFailCount + ")", t);
            restoreState();
        }
    }
}
