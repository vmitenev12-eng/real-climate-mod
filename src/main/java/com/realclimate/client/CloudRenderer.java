package com.realclimate.client;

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
import net.minecraft.client.CloudStatus;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.joml.Matrix4f;
import org.joml.Vector3f;

/**
 * Процедурные объёмные облака и атмосфера одним проходом по небу после солнца и луны (поэтому облака честно их перекрывают).
 * Шейдер rc_clouds рэймарчит слой облаков по шуму (fbm, «пухлость», рваные края, высотной профиль) с освещением от солнца
 * или луны, серебряной каймой по краям (прямое рассеяние) и перистыми облаками наверху. Параметры берутся
 * из живой погоды Open-Meteo (облачность, влажность, ветер, прогноз на ближайшие часы) и ванильных дождя и грозы.
 * Закатный градиент, горизонтальная дымка и редкое гало тоже считаются в шейдере.
 * Выключается /realclimate sky off, качество /realclimate sky low|high. Ванильные облака на время работы отключаются.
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
    /** Ускорение ветра для глаза: реальный ветер у облаков на этой дальности почти незаметен. */
    private static final double WIND_VISUAL = 25.0D;

    private static final float[] DOME = buildDome();
    private static final float[] TV = new float[DOME.length];

    private static boolean failed;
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

    private CloudRenderer() {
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

    @SubscribeEvent
    public static void onRender(RenderLevelStageEvent e) {
        if (e.getStage() != RenderLevelStageEvent.Stage.AFTER_SKY || failed || shader == null || !SkySettings.enabled()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        ClientLevel lv = mc.level;
        if (lv == null || mc.player == null) {
            return;
        }
        try {
            float pt = e.getPartialTick();
            long nowNs = System.nanoTime();
            double dt = lastNs == 0L ? 0.016D : Math.min(0.25D, (nowNs - lastNs) / 1.0e9D);
            lastNs = nowNs;

            // --- погода: целевые значения и плавное приближение (без рывков при новом пакете)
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

            // --- ветер: куда дует (метеорологическое направление «откуда» + 180), смещение накапливается по времени
            double to = Math.toRadians(sWindFrom + 180.0D);
            double speedKm = Math.max(1.0D, sWindMs) * 0.001D * WIND_VISUAL;
            windX += Math.sin(to) * speedKm * dt;
            windZ += -Math.cos(to) * speedKm * dt;

            // --- тип облачности
            double eff = Math.max(sCover, 0.85D * sSoon);
            if (rain > 0.01F) {
                eff = Math.max(eff, 0.75D + 0.25D * rain);
            }
            double thick = smoothstep(0.55D, 0.92D, eff);
            double baseKm = lerp(1.7D, 0.75D, thick);
            double thickKm = lerp(1.25D, 2.1D, thick);
            double density = lerp(0.95D, 1.45D, thick);
            double storm = clamp(Math.max(rain * 0.8D, thunder) + thick * 0.22D, 0.0D, 1.0D);
            double cirrus = clamp(1.0D - eff * 1.35D, 0.0D, 1.0D) * 0.85D * (0.4D + 0.6D * sHum);
            double coverage = clamp(Math.pow(eff, 0.85D) + 0.30D * thick, 0.0D, 1.0D);
            double halo = (sTemp < -10.0F && sHum > 0.7F && eff < 0.75D)
                    ? Math.min(1.0D, (-10.0D - sTemp) / 15.0D) * 0.8D : 0.0D;

            // --- направления на солнце и луну (из матриц, которыми небо рисует сами диски)
            Vector3f sun;
            Vector3f moon;
            if (SkyCapture.ready()) {
                sun = SkyCapture.sunDir();
                moon = SkyCapture.moonDir();
            } else {
                float a = lv.getSunAngle(pt);
                sun = new Vector3f(-(float) Math.sin(a), (float) Math.cos(a), 0.0F);
                moon = new Vector3f(sun).negate();
            }
            double ph = MoonService.phase(System.currentTimeMillis());
            double moonLit = (1.0D - Math.cos(2.0D * Math.PI * ph)) * 0.5D;

            boolean high = SkySettings.quality() == SkySettings.HIGH;

            // --- униформы
            Matrix4f pose = e.getPoseStack().last().pose();
            Matrix4f inv = new Matrix4f(pose).invert();
            Uniform uInv = shader.getUniform("InvViewMat");
            if (uInv != null) {
                uInv.set(inv);
            }
            set4("uSun", sun.x, sun.y, sun.z, 1.0D);
            set4("uMoon", moon.x, moon.y, moon.z, 0.10D + 0.55D * moonLit);
            set4("uCloud", coverage, density, baseKm, thickKm);
            set4("uCloud2", storm, cirrus, halo, (nowNs / 1.0e9D) % 3600.0D);
            set4("uWind", windX, windZ, 0.0D, 0.0D);
            set4("uQual", high ? 18.0D : 9.0D, high ? 4.0D : 2.0D, high ? 1.0D : 0.0D, high ? 2.0D : 1.0D);

            // --- купол в координатах вида: вершины преобразованы матрицей вида на процессоре (как у ванильных дисков)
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
            RenderSystem.enableCull();
            RenderSystem.depthMask(true);
            RenderSystem.enableDepthTest();
            RenderSystem.disableBlend();
            RenderSystem.defaultBlendFunc();
        } catch (Throwable t) {
            failed = true;
            LOGGER.error("Небо: облака отключены из-за ошибки рендера", t);
            try {
                RenderSystem.enableCull();
                RenderSystem.depthMask(true);
                RenderSystem.enableDepthTest();
                RenderSystem.disableBlend();
            } catch (Throwable ignored) {
                // состояние восстановится на следующем кадре
            }
        }
    }
}
