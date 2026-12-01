package com.realclimate.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.realclimate.client.SkyCapture;
import net.minecraft.client.Camera;
import net.minecraft.client.renderer.LevelRenderer;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Только наблюдает: копирует матрицы в SkyCapture (вид, солнце, луна) и ничего не меняет в рендере.
 * Снимок луны берётся ПОСЛЕ чтения текстуры луны, то есть после всех поворотов других миксинов
 * (они вставляются ДО этого поля). require = 0: если цель не найдена, игра не падает, облака берут запасное направление.
 */
@Mixin(LevelRenderer.class)
public abstract class MixinSkyCapture {
    @Inject(method = "renderSky", at = @At("HEAD"), require = 0)
    private void realclimate$captureView(PoseStack poseStack, Matrix4f projectionMatrix, float partialTick,
                                         Camera camera, boolean isFoggy, Runnable skyFogSetup, CallbackInfo ci) {
        SkyCapture.setView(poseStack.last().pose());
    }

    @Inject(
            method = "renderSky",
            at = @At(
                    value = "FIELD",
                    target = "Lnet/minecraft/client/renderer/LevelRenderer;SUN_LOCATION:Lnet/minecraft/resources/ResourceLocation;",
                    shift = At.Shift.AFTER),
            require = 0)
    private void realclimate$captureSun(PoseStack poseStack, Matrix4f projectionMatrix, float partialTick,
                                        Camera camera, boolean isFoggy, Runnable skyFogSetup, CallbackInfo ci) {
        SkyCapture.setSun(poseStack.last().pose());
    }

    @Inject(
            method = "renderSky",
            at = @At(
                    value = "FIELD",
                    target = "Lnet/minecraft/client/renderer/LevelRenderer;MOON_LOCATION:Lnet/minecraft/resources/ResourceLocation;",
                    shift = At.Shift.AFTER),
            require = 0)
    private void realclimate$captureMoon(PoseStack poseStack, Matrix4f projectionMatrix, float partialTick,
                                         Camera camera, boolean isFoggy, Runnable skyFogSetup, CallbackInfo ci) {
        SkyCapture.setMoon(poseStack.last().pose());
    }
}
