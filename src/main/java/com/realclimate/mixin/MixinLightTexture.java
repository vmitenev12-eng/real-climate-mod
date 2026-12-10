package com.realclimate.mixin;

import com.mojang.blaze3d.platform.NativeImage;
import com.realclimate.client.lighting.WorldShadowRenderer;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraftforge.fml.ModList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Родные «тени» майнкрафта - это уровни небесного света в каждом блоке: под деревьями и возле стен они падают
 * ступенями по квадратам 15, 14, 13... Мы выравниваем карту освещения: уровни от ~8 и выше становятся равными
 * 15 (плавный переход между 5 и 9), а настоящая тёмнота (пещеры, закрытые помещения) остаётся.
 * Тени от деревьев, зданий и облаков теперь рисует только наша система. Работает только пока активны тени мира.
 */
@Mixin(LightTexture.class)
public abstract class MixinLightTexture {

    @Shadow
    private boolean updateLightTexture;
    @Shadow
    private NativeImage lightPixels;
    @Shadow
    private DynamicTexture lightTexture;

    @Unique
    private boolean realclimate$wasDirty;

    @Inject(method = "updateLightTexture", at = @At("HEAD"))
    private void realclimate$markDirty(float partialTick, CallbackInfo ci) {
        // карта пересчитывается не каждый вызов; правим только свежую, иначе освещение «сползало» бы к максимуму
        this.realclimate$wasDirty = this.updateLightTexture;
    }

    @Inject(method = "updateLightTexture", at = @At("TAIL"))
    private void realclimate$flattenSkyShade(float partialTick, CallbackInfo ci) {
        if (!this.realclimate$wasDirty) {
            return;
        }
        this.realclimate$wasDirty = false;
        if (!WorldShadowRenderer.isActive()
                || ModList.get().isLoaded("oculus") || ModList.get().isLoaded("iris")) {
            return;
        }
        for (int sky = 0; sky < 15; sky++) {
            float x = (sky - 5.0F) / 4.0F;
            x = x < 0.0F ? 0.0F : (x > 1.0F ? 1.0F : x);
            float w = x * x * (3.0F - 2.0F * x);
            if (w <= 0.0F) {
                continue;
            }
            for (int block = 0; block < 16; block++) {
                int a = this.lightPixels.getPixelRGBA(block, sky);
                int b = this.lightPixels.getPixelRGBA(block, 15);
                this.lightPixels.setPixelRGBA(block, sky, realclimate$mix(a, b, w));
            }
        }
        this.lightTexture.upload();
    }

    @Unique
    private static int realclimate$mix(int a, int b, float t) {
        int r = (int) ((a & 255) + ((b & 255) - (a & 255)) * t);
        int g = (int) (((a >> 8) & 255) + (((b >> 8) & 255) - ((a >> 8) & 255)) * t);
        int bl = (int) (((a >> 16) & 255) + (((b >> 16) & 255) - ((a >> 16) & 255)) * t);
        int al = (int) (((a >>> 24) & 255) + (((b >>> 24) & 255) - ((a >>> 24) & 255)) * t);
        return (al << 24) | (bl << 16) | (g << 8) | r;
    }
}
