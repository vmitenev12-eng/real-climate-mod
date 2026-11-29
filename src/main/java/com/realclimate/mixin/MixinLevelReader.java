package com.realclimate.mixin;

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
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelRenderer.class)
public class MixinLevelRenderer {

    @Inject(
        method = "renderSky",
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
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) {
            return;
        }
        double lat = Geo.latitude(mc.player.getZ(), ClimateConfig.scale());
        double decl = SolarService.declination(LocalDate.now());
        // В северном полушарии (lat > decl) солнце наклоняется к югу (-Z после поворота YP(-90))
        float tiltDegrees = (float) (lat - decl);
        poseStack.mulPose(Axis.ZP.rotationDegrees(-tiltDegrees));
    }
}
