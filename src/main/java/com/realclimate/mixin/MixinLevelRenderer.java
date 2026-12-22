package com.realclimate.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import com.realclimate.client.RealStarField;
import com.realclimate.client.SkyCapture;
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
import org.joml.Vector3f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Slice;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelRenderer.class)
public class MixinLevelRenderer {

    @Unique
    private static final double SYNODIC_MONTH = 29.530588853D;
    @Unique
    private static final long KNOWN_NEW_MOON_MS = 947182440000L;

    @Unique
    private static float realclimate$getTiltDegrees() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) {
            return 0.0F;
        }
        double lat = Geo.latitude(mc.player.getZ(), ClimateConfig.scale());
        double decl = SolarService.declination(LocalDate.now());
        return (float) (lat - decl);
    }

    /**
     * 1. Изолируем матрицу неба на входе, чтобы мир и камера никогда не наклонялись.
     */
    @Inject(method = "renderSky", at = @At("HEAD"))
    private void realclimate$pushSkyMatrix(
        PoseStack poseStack, Matrix4f projectionMatrix, float partialTick,
        Camera camera, boolean isFoggy, Runnable skyFogSetup, CallbackInfo ci
    ) {
        poseStack.pushPose();
    }

    /**
     * 2. Поворачиваем оранжевый градиент заката/рассвета по горизонту точно под точку касания солнца.
     */
    @Inject(
        method = "renderSky",
        slice = @Slice(
            from = @At(
                value = "INVOKE",
                target = "Lnet/minecraft/client/renderer/DimensionSpecialEffects;getSunriseColor(FF)[F"
            ),
            to = @At(
                value = "INVOKE",
                target = "Lnet/minecraft/client/multiplayer/ClientLevel;getTimeOfDay(F)F",
                ordinal = 1
            )
        ),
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
        if (mc.level == null) {
            return;
        }
        float tilt = realclimate$getTiltDegrees();
        boolean isSunrise = Mth.sin(mc.level.getSunAngle(partialTick)) < 0.0F;
        poseStack.mulPose(Axis.ZP.rotationDegrees(isSunrise ? tilt : -tilt));
    }

    /**
     * 3. Наклоняем плоскость светил строго один раз до вращения по времени суток.
     */
    @Inject(
        method = "renderSky",
        slice = @Slice(
            from = @At(
                value = "INVOKE",
                target = "Lnet/minecraft/client/multiplayer/ClientLevel;getTimeOfDay(F)F",
                ordinal = 1
            ),
            to = @At(
                value = "FIELD",
                target = "Lnet/minecraft/client/renderer/LevelRenderer;SUN_LOCATION:Lnet/minecraft/resources/ResourceLocation;"
            )
        ),
        at = @At(
            value = "INVOKE",
            target = "Lcom/mojang/blaze3d/vertex/PoseStack;mulPose(Lorg/joml/Quaternionf;)V",
            ordinal = 0,
            shift = At.Shift.AFTER
        )
    )
    private void realclimate$tiltCelestialPath(
        PoseStack poseStack, Matrix4f projectionMatrix, float partialTick,
        Camera camera, boolean isFoggy, Runnable skyFogSetup, CallbackInfo ci
    ) {
        if (!SkySettings.enabled()) {
            return;
        }
        poseStack.mulPose(Axis.ZP.rotationDegrees(-realclimate$getTiltDegrees()));
    }

    /**
     * 4. Плавно гасим солнце, когда оно уходит за горизонт, чтобы его лучи не светили из-под земли ночью.
     */
    @Inject(
        method = "renderSky",
        at = @At(
            value = "FIELD",
            target = "Lnet/minecraft/client/renderer/LevelRenderer;SUN_LOCATION:Lnet/minecraft/resources/ResourceLocation;"
        )
    )
    private void realclimate$fadeSunBelowHorizon(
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
        float sunCos = Mth.cos(mc.level.getSunAngle(partialTick));
        float sunAlpha = Mth.clamp((sunCos + 0.06F) / 0.14F, 0.0F, 1.0F);
        RenderSystem.setShaderColor(sunAlpha, sunAlpha, sunAlpha, sunAlpha);
    }

    /**
     * 5. Ставим луну на реальный угловой отрыв от солнца (чтобы она появлялась днем в четвертях)
     * и делаем её днём бледной и полупрозрачной: смешивание у неба аддитивное, поэтому яркость и непрозрачность
     * снижаются вместе. Рядом с солнцем луна ещё бледнее: её засвечивает ореол солнца.
     */
    @Inject(
        method = "renderSky",
        at = @At(
            value = "FIELD",
            target = "Lnet/minecraft/client/renderer/LevelRenderer;MOON_LOCATION:Lnet/minecraft/resources/ResourceLocation;"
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

        double daysSinceNew = (System.currentTimeMillis() - KNOWN_NEW_MOON_MS) / 86_400_000.0D;
        double phase = ((daysSinceNew % SYNODIC_MONTH) + SYNODIC_MONTH) % SYNODIC_MONTH / SYNODIC_MONTH;
        float elongationDeg = (float) -((phase - 0.5D) * 360.0D);
        poseStack.mulPose(Axis.XP.rotationDegrees(elongationDeg));
        // Разворачиваем диск вокруг его оси, чтобы освещённый край смотрел в сторону солнца (вдоль пути светил),
        // а не поперёк него, как у ванильной текстуры. Центр диска при этом не сдвигается.
        poseStack.mulPose(Axis.YP.rotationDegrees(-90.0F));

        float sunHeight = Mth.cos(mc.level.getTimeOfDay(partialTick) * ((float) Math.PI * 2F));
        float daylight = Mth.clamp(sunHeight * 2.0F + 0.5F, 0.0F, 1.0F);

        // Днём луна видна слабо и слегка голубовато, как в жизни
        float tone = Mth.lerp(daylight, 1.0F, 0.30F);
        float alpha = Mth.lerp(daylight, 1.0F, 0.55F);

        // Рядом с солнцем (меньше ~35 градусов) луна ещё бледнее: её перебивает свет солнца
        float wash = 1.0F;
        if (daylight > 0.05F && SkyCapture.ready()) {
            Vector3f s = SkyCapture.sunDir();
            Vector3f m = SkyCapture.moonDir();
            float sepDeg = (float) Math.toDegrees(Math.acos(Mth.clamp(s.dot(m), -1.0F, 1.0F)));
            float k = Mth.clamp((sepDeg - 6.0F) / 29.0F, 0.0F, 1.0F);
            wash = Mth.lerp(k * k * (3.0F - 2.0F * k), Mth.lerp(daylight, 1.0F, 0.35F), 1.0F);
        }
        tone *= wash;
        RenderSystem.setShaderColor(tone * 0.92F, tone * 0.96F, tone, alpha);
    }

    /**
     * 6. Рисуем реальную небесную сферу BSC5 (9 096 звезд) напрямую через Tesselator.
     */
    @Inject(
        method = "renderSky",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/multiplayer/ClientLevel;getStarBrightness(F)F"
        )
    )
    private void realclimate$renderRealStars(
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
        float starAlpha = Mth.clamp(mc.level.getStarBrightness(partialTick) * 2.0F, 0.0F, 1.0F);
        if (starAlpha > 0.01F) {
            double lat = Geo.latitude(mc.player.getZ(), ClimateConfig.scale());
            double lon = Geo.longitude(mc.player.getX(), ClimateConfig.scale());

            PoseStack cleanStack = new PoseStack();
            cleanStack.mulPose(Axis.XP.rotationDegrees(camera.getXRot()));
            cleanStack.mulPose(Axis.YP.rotationDegrees(camera.getYRot() + 180.0F));
            RealStarField.render(cleanStack, lat, lon, starAlpha);
        }
    }

    /**
     * 7. Скрываем ванильные случайные звезды, обнуляя цвет шейдера перед starBuffer.
     */
    @Inject(
        method = "renderSky",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/multiplayer/ClientLevel;getStarBrightness(F)F",
            shift = At.Shift.AFTER
        )
    )
    private void realclimate$hideVanillaStars(
        PoseStack poseStack, Matrix4f projectionMatrix, float partialTick,
        Camera camera, boolean isFoggy, Runnable skyFogSetup, CallbackInfo ci
    ) {
        if (SkySettings.enabled()) {
            RenderSystem.setShaderColor(0.0F, 0.0F, 0.0F, 0.0F);
        }
    }

    /**
     * 8. Восстанавливаем матрицу и белый цвет шейдера после завершения рендера неба.
     */
    @Inject(method = "renderSky", at = @At("RETURN"))
    private void realclimate$popSkyMatrix(
        PoseStack poseStack, Matrix4f projectionMatrix, float partialTick,
        Camera camera, boolean isFoggy, Runnable skyFogSetup, CallbackInfo ci
    ) {
        RenderSystem.setShaderColor(1.0F, 1.0F, 1.0F, 1.0F);
        poseStack.popPose();
    }
}
