package com.realclimate.mixin;

import com.realclimate.client.SkySettings;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundSetTimePacket;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientPacketListener.class)
public class MixinClientPacketListener {

    /**
     * Время суток считает сам клиент (SkyClock), поэтому любые серверные пакеты времени (в том числе «замороженные»
     * отрицательные) не должны менять день. Игровое время (gameTime) принимаем, оно нужно анимациям.
     */
    @Inject(method = "handleSetTime", at = @At("HEAD"), cancellable = true)
    private void realclimate$ignoreVanillaTime(ClientboundSetTimePacket packet, CallbackInfo ci) {
        if (!SkySettings.enabled()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.level.dimension() != Level.OVERWORLD) {
            return;
        }
        mc.level.setGameTime(packet.getGameTime());
        ci.cancel();
    }
}
