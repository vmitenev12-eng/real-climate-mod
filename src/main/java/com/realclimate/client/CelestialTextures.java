package com.realclimate.client;

import com.mojang.blaze3d.platform.NativeImage;
import com.realclimate.RealClimate;
import java.io.InputStream;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.renderer.texture.SimpleTexture;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/**
 * Солнце и луна из ваших вырезанных фото (assets/real_climate/textures/celestial: moon.png, sun.png).
 * Подмена ванильных текстур делается сразу при запуске (в меню), без F3+T. Пока файлов нет в моде, остаются ванильные.
 * Луна: фазы строятся тёмной маской тени поверх чёткой текстуры, прозрачность берётся из вашего вырезанного альфа-канала
 * (без ореола). Солнце: ваши лучи, которые «играют» (две копии с лёгким поворотом и пульсацией), цвет по прозрачности.
 * Качество «низкое» оставляет статичные текстуры. Включение и выключение: /realclimate sky on|off|low|high.
 */
@Mod.EventBusSubscriber(modid = RealClimate.MODID, value = Dist.CLIENT)
public final class CelestialTextures {
    private static final ResourceLocation SUN = new ResourceLocation("textures/environment/sun.png");
    private static final ResourceLocation MOON = new ResourceLocation("textures/environment/moon_phases.png");
    private static final String MOON_RES = "/assets/real_climate/textures/celestial/moon.png";
    private static final String SUN_RES = "/assets/real_climate/textures/celestial/sun.png";
    private static final int SUN_SIZE = 256;
    private static final int MOON_CELL = 256;
    /** Доля клетки, занимаемая диском луны; остальное — запас по краям. */
    private static final double DISC = 0.94D;
    private static final double[] TINT = {1.0D, 0.962D, 0.915D};

    private static DynamicTexture sunTex;
    private static DynamicTexture moonTex;
    private static float[] sunAlpha;
    private static int sunN;
    private static boolean failed;
    private static boolean active;

    private CelestialTextures() {
    }

    @SubscribeEvent
    public static void onClientTick(TickEvent.ClientTickEvent e) {
        if (e.phase != TickEvent.Phase.END || failed || !SkySettings.enabled()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        try {
            TextureManager tm = mc.getTextureManager();
            if (sunTex == null || moonTex == null || sunTex.getPixels() == null || moonTex.getPixels() == null) {
                build();
            }
            if (tm.getTexture(SUN) != sunTex) {
                tm.register(SUN, sunTex);
            }
            if (tm.getTexture(MOON) != moonTex) {
                tm.register(MOON, moonTex);
            }
            active = true;
            if (SkySettings.quality() == SkySettings.HIGH && mc.level != null && sunVisible(mc)) {
                renderSun(sunTex.getPixels(), System.nanoTime() / 1.0e9D);
                sunTex.upload();
            }
        } catch (Throwable t) {
            failed = true;
        }
    }

    /** Возвращает ванильные текстуры (при выключении через команду). */
    public static void restoreVanilla() {
        if (!active) {
            return;
        }
        try {
            TextureManager tm = Minecraft.getInstance().getTextureManager();
            tm.register(SUN, new SimpleTexture(SUN));
            tm.register(MOON, new SimpleTexture(MOON));
        } catch (Throwable ignored) {
            // останется текущая текстура до перезапуска
        }
        sunTex = null;
        moonTex = null;
        active = false;
    }

    private static boolean sunVisible(Minecraft mc) {
        float tod = mc.level.getTimeOfDay(1.0F);
        return tod < 0.30F || tod > 0.70F;
    }

    private static void build() throws Exception {
        NativeImage moonSrc = load(MOON_RES);
        NativeImage sunSrc = load(SUN_RES);
        try {
            int n = sunSrc.getWidth();
            sunN = n;
            sunAlpha = new float[n * n];
            for (int y = 0; y < n; y++) {
                for (int x = 0; x < n; x++) {
                    sunAlpha[y * n + x] = ((sunSrc.getPixelRGBA(x, y) >>> 24) & 255) / 255.0F;
                }
            }
            NativeImage sun = new NativeImage(NativeImage.Format.RGBA, SUN_SIZE, SUN_SIZE, true);
            renderSun(sun, 0.0D);
            sunTex = new DynamicTexture(sun);
            moonTex = new DynamicTexture(makeMoon(moonSrc, MOON_CELL));
        } finally {
            moonSrc.close();
            sunSrc.close();
        }
        sunTex.setFilter(true, false);
        moonTex.setFilter(true, false);
    }

    private static NativeImage load(String res) throws Exception {
        try (InputStream in = CelestialTextures.class.getResourceAsStream(res)) {
            if (in == null) {
                throw new IllegalStateException("нет файла " + res);
            }
            return NativeImage.read(NativeImage.Format.RGBA, in);
        }
    }

    private static double clamp(double v, double lo, double hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static double smooth(double t) {
        t = clamp(t, 0.0D, 1.0D);
        return t * t * (3.0D - 2.0D * t);
    }

    private static int abgr(int a, int r, int g, int b) {
        return (a & 255) << 24 | (b & 255) << 16 | (g & 255) << 8 | (r & 255);
    }

    /** Билинейная выборка канала (0 — яркость, 1 — прозрачность) исходной луны, координаты в долях 0..1. */
    private static double sampleMoon(NativeImage img, double u, double v, int channel) {
        double x = clamp(u * (img.getWidth() - 1), 0.0D, img.getWidth() - 1.001D);
        double y = clamp(v * (img.getHeight() - 1), 0.0D, img.getHeight() - 1.001D);
        int x0 = (int) x;
        int y0 = (int) y;
        double fx = x - x0;
        double fy = y - y0;
        int sh = channel == 0 ? 0 : 24;
        double a = ((img.getPixelRGBA(x0, y0) >>> sh) & 255) * (1 - fx) + ((img.getPixelRGBA(x0 + 1, y0) >>> sh) & 255) * fx;
        double b = ((img.getPixelRGBA(x0, y0 + 1) >>> sh) & 255) * (1 - fx) + ((img.getPixelRGBA(x0 + 1, y0 + 1) >>> sh) & 255) * fx;
        return (a * (1 - fy) + b * fy) / 255.0D;
    }

    /** Атлас фаз 4x2 (как ванильный moon_phases.png): индекс 0 — полнолуние, 4 — новолуние. */
    private static NativeImage makeMoon(NativeImage src, int cell) {
        NativeImage img = new NativeImage(NativeImage.Format.RGBA, cell * 4, cell * 2, true);
        for (int idx = 0; idx < 8; idx++) {
            int col = idx % 4;
            int row = idx / 4;
            double p = ((idx + 4) % 8) / 8.0D;
            double cosT = Math.cos(2.0D * Math.PI * p);
            for (int py = 0; py < cell; py++) {
                for (int px = 0; px < cell; px++) {
                    double x = ((px + 0.5D) / cell * 2.0D - 1.0D) / DISC;
                    double y = ((py + 0.5D) / cell * 2.0D - 1.0D) / DISC;
                    if (x * x + y * y >= 1.12D) {
                        continue;
                    }
                    double u = x * 0.5D + 0.5D;
                    double v = y * 0.5D + 0.5D;
                    if (u < 0.0D || u > 1.0D || v < 0.0D || v > 1.0D) {
                        continue;
                    }
                    double alpha = sampleMoon(src, u, v, 1);
                    if (alpha <= 0.003D) {
                        continue;
                    }
                    double luma = sampleMoon(src, u, v, 0);
                    double c = cosT * Math.sqrt(Math.max(0.0D, 1.0D - y * y));
                    double d = p < 0.5D ? x - c : -c - x;
                    double lit = smooth(d / 0.06D + 0.5D);
                    double shade = 0.04D + 0.96D * lit;
                    int r = (int) Math.round(clamp(luma * TINT[0] * shade, 0.0D, 1.0D) * 255.0D);
                    int g = (int) Math.round(clamp(luma * TINT[1] * shade, 0.0D, 1.0D) * 255.0D);
                    int b = (int) Math.round(clamp(luma * TINT[2] * shade, 0.0D, 1.0D) * 255.0D);
                    img.setPixelRGBA(col * cell + px, row * cell + py,
                            abgr((int) Math.round(clamp(alpha, 0.0D, 1.0D) * 255.0D), r, g, b));
                }
            }
        }
        return img;
    }

    private static double sampleSun(double u, double v) {
        int n = sunN;
        double x = (u + 1.0D) * 0.5D * (n - 1);
        double y = (v + 1.0D) * 0.5D * (n - 1);
        if (x < 0.0D || y < 0.0D || x >= n - 1 || y >= n - 1) {
            return 0.0D;
        }
        int x0 = (int) x;
        int y0 = (int) y;
        double fx = x - x0;
        double fy = y - y0;
        double a = sunAlpha[y0 * n + x0] * (1 - fx) + sunAlpha[y0 * n + x0 + 1] * fx;
        double b = sunAlpha[(y0 + 1) * n + x0] * (1 - fx) + sunAlpha[(y0 + 1) * n + x0 + 1] * fx;
        return a * (1 - fy) + b * fy;
    }

    /** Кадр солнца: две копии ваших лучей с разным поворотом и пульсацией дают живое мерцание. */
    private static void renderSun(NativeImage dst, double t) {
        int n = dst.getWidth();
        double th1 = 0.09D * Math.sin(0.9D * t);
        double s1 = 1.0D + 0.02D * Math.sin(1.7D * t);
        double th2 = -0.07D * Math.sin(0.6D * t + 1.3D);
        double s2 = 1.0D + 0.025D * Math.sin(1.1D * t + 0.6D);
        double c1 = Math.cos(-th1);
        double n1 = Math.sin(-th1);
        double c2 = Math.cos(-th2);
        double n2 = Math.sin(-th2);
        double pulse = 0.94D + 0.06D * Math.sin(2.3D * t + 0.4D);
        for (int py = 0; py < n; py++) {
            double y = (py + 0.5D) / n * 2.0D - 1.0D;
            for (int px = 0; px < n; px++) {
                double x = (px + 0.5D) / n * 2.0D - 1.0D;
                double a = sampleSun((c1 * x - n1 * y) / s1, (n1 * x + c1 * y) / s1)
                        + sampleSun((c2 * x - n2 * y) / s2, (n2 * x + c2 * y) / s2);
                a = clamp(0.62D * a, 0.0D, 1.0D) * pulse;
                double k = clamp((1.0D - a) * 0.9D, 0.0D, 0.6D);
                int g = (int) Math.round(255.0D - (255.0D - 205.0D) * k);
                int b = (int) Math.round(255.0D - (255.0D - 130.0D) * k);
                dst.setPixelRGBA(px, py, abgr((int) Math.round(a * 255.0D), 255, g, b));
            }
        }
    }
}
