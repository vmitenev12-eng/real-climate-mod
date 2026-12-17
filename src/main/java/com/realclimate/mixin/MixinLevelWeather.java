package com.realclimate.mixin;

import com.realclimate.climate.ClientWeatherOverride;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * На клиенте уровни дождя и грозы отдаём из погоды в точке игрока (ClientWeatherOverride), а не из ванильных
 * пакетов сервера. Всё, что читает getRainLevel/getThunderLevel (капли, звуки дождя, тёмное небо, туман,
 * наши облака), получает единые значения. На сервере (isClientSide = false) ничего не меняется.
 */
@Mixin(Level.class)
public abstract class MixinLevelWeather {

    @Shadow
    @Final
    public boolean isClientSide;

    @Inject(method = "getRainLevel", at = @At("HEAD"), cancellable = true)
    private void realclimate$rainLevel(float partialTick, CallbackInfoReturnable<Float> cir) {
        if (this.isClientSide && ClientWeatherOverride.active) {
            cir.setReturnValue(ClientWeatherOverride.rain);
        }
    }

    @Inject(method = "getThunderLevel", at = @At("HEAD"), cancellable = true)
    private void realclimate$thunderLevel(float partialTick, CallbackInfoReturnable<Float> cir) {
        if (this.isClientSide && ClientWeatherOverride.active) {
            cir.setReturnValue(ClientWeatherOverride.thunder);
        }
    }
}
