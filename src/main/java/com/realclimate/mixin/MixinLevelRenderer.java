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
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Slice;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelRenderer.class)
public class MixinLevelRenderer {

    /**
     * Защита матрицы: сохраняем исходное положение камеры до отрисовки неба,
     * чтобы мир и горизонт никогда не заваливались набок.
     */
    @Inject(method = "renderSky", at = @At("HEAD"))
    private void realclimate$pushSkyMatrix(
        PoseStack poseStack, Matrix4f projectionMatrix, float partialTick,
        Camera camera, boolean isFoggy, Runnable skyFogSetup, CallbackInfo ci
    ) {
        poseStack.pushPose();
    }

    /**
     * Наклоняем плоскость светил строго перед захватом матрицы солнца (SUN_LOCATION).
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
     * Приглушаем пересвет луны на дневном/вечернем небе, чтобы кратеры оставались видны.
     */
    @Inject(
        method = "renderSky",
        at = @At(
            value = "FIELD",
            target = "Lnet/minecraft/client/renderer/LevelRenderer;MOON_LOCATION:Lnet/minecraft/resources/ResourceLocation;"
        )
    )
    private void realclimate$toneMoon(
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
        float sunHeight = Mth.cos(mc.level.getTimeOfDay(partialTick) * ((float) Math.PI * 2F));
        float daylight = Mth.clamp(sunHeight * 2.0F + 0.5F, 0.0F, 1.0F);
        float tone = Mth.lerp(daylight, 1.0F, 0.45F);
        RenderSystem.setShaderColor(tone, tone, tone, 1.0F);
    }

    /**
     * Восстанавливаем матрицу камеры и белый цвет шейдера после завершения отрисовки неба.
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
