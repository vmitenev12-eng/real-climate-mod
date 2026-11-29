package com.realclimate.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import com.realclimate.client.SkySettings;
import com.realclimate.climate.ClimateConfig;
import com.realclimate.climate.Geo;
import com.realclimate.climate.SolarService;
import java.time.LocalDate;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.util.Mth;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelRenderer.class)
public class MixinLevelRenderer {

    @Unique
    private static final double SYNODIC_MONTH = 29.530588853D;
    @Unique
    private static final long KNOWN_NEW_MOON_MS = 947182440000L; // 6 января 2000, 18:14 UTC

    /**
     * 1. Сдвигаем оранжевый градиент заката/рассвета по горизонту точно под азимут солнца.
     */
    @Inject(
        method = "renderSky",
        at = @At(
            value = "INVOKE",
            target = "Lcom/mojang/blaze3d/vertex/PoseStack;mulPose(Lorg/joml/Quaternionf;)V",
            ordinal = 2,
            shift = At.Shift.AFTER
        )
    )
    private void realclimate$alignSunsetGlow(
        PoseStack poseStack, Matrix4f projectionMatrix, float partialTick,
        Camera camera, boolean isFoggy, Runnable skyFogSetup, CallbackInfo ci
    ) {
        if (!SkySettings.enabled()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) {
            return;
        }
        double latRad = Math.toRadians(Geo.latitude(mc.player.getZ(), ClimateConfig.scale()));
        double declRad = Math.toRadians(SolarService.declination(LocalDate.now()));
        double cosLat = Math.cos(latRad);
        if (Math.abs(cosLat) < 1e-4) {
            return;
        }
        // Смещение азимута восхода/заката от строгого востока/запада
        double sinAzimuth = Mth.clamp(Math.sin(declRad) / cosLat, -1.0D, 1.0D);
        float azimuthShift = (float) Math.toDegrees(Math.asin(sinAzimuth));

        boolean isSunset = Mth.sin(mc.level.getSunAngle(partialTick)) >= 0.0F;
        poseStack.mulPose(Axis.ZP.rotationDegrees(isSunset ? -azimuthShift : azimuthShift));
    }

    /**
     * 2. Наклоняем плоскость движения светил в зависимости от широты игрока и склонения солнца.
     */
    @Inject(
        method = "renderSky",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/multiplayer/ClientLevel;getTimeOfDay(F)F",
            ordinal = 0
        )
    )
    private void realclimate$tiltCelestialAxis(
        PoseStack poseStack, Matrix4f projectionMatrix, float partialTick,
        Camera camera, boolean isFoggy, Runnable skyFogSetup, CallbackInfo ci
    ) {
        if (!SkySettings.enabled()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) {
            return;
        }
        double lat = Geo.latitude(mc.player.getZ(), ClimateConfig.scale());
        double decl = SolarService.declination(LocalDate.now());
        float tiltDegrees = (float) (lat - decl);
        poseStack.mulPose(Axis.ZP.rotationDegrees(-tiltDegrees));
    }

    /**
     * 3. Ставим луну на реальный угол от солнца (чтобы она бывала видна днем)
     * и приглушаем её яркость на светлом небе, чтобы не выжигались кратеры.
     */
    @Inject(
        method = "renderSky",
        at = @At(
            value = "INVOKE",
            target = "Lcom/mojang/blaze3d/systems/RenderSystem;setShaderTexture(ILnet/minecraft/resources/ResourceLocation;)V",
            ordinal = 1,
            shift = At.Shift.AFTER
        )
    )
    private void realclimate$positionAndToneMoon(
        PoseStack poseStack, Matrix4f projectionMatrix, float partialTick,
        Camera camera, boolean isFoggy, Runnable skyFogSetup, CallbackInfo ci
    ) {
        if (!SkySettings.enabled()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            return;
        }

        // Реальная фаза луны от 0.0 (новолуние) до 1.0 (0.5 = полнолуние)
        double daysSinceNew = (System.currentTimeMillis() - KNOWN_NEW_MOON_MS) / 86_400_000.0D;
        double phase = ((daysSinceNew % SYNODIC_MONTH) + SYNODIC_MONTH) % SYNODIC_MONTH / SYNODIC_MONTH;

        // В ванилле луна нарисована на 180° напротив солнца (как в полнолуние 0.5).
        // Сдвигаем её на реальную разницу фаз, чтобы в четвертях она висела на дневном небе.
        float elongationDeg = (float) -((phase - 0.5D) * 360.0D);
        poseStack.mulPose(Axis.XP.rotationDegrees(elongationDeg));

        // Приглушаем луну днем/в сумерках, чтобы аддитивное смешивание не превращало её в белый круг
        float sunHeight = Mth.cos(mc.level.getTimeOfDay(partialTick) * ((float) Math.PI * 2F));
        float daylight = Mth.clamp(sunHeight * 2.0F + 0.5F, 0.0F, 1.0F);
        float moonBrightness = Mth.lerp(daylight, 1.0F, 0.42F);
        RenderSystem.setShaderColor(moonBrightness, moonBrightness, moonBrightness, 1.0F);
    }
}
