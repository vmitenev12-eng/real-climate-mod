package com.realclimate.mixin;

import com.realclimate.client.SkySettings;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundSetTimePacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientPacketListener.class)
public class MixinClientPacketListener {

    @Inject(method = "handleSetTime", at = @At("HEAD"), cancellable = true)
    private void realclimate$ignoreVanillaTime(ClientboundSetTimePacket packet, CallbackInfo ci) {
        if (SkySettings.enabled() && packet.shouldTickDayTime()) {
            ci.cancel();
        }
    }
}
