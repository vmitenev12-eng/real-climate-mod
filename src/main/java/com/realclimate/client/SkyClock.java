package com.realclimate.client;

import com.realclimate.climate.ClimateConfig;
import com.realclimate.climate.Geo;
import com.realclimate.climate.MoonService;
import com.realclimate.climate.SolarService;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.Level;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/**
 * Клиент сам считает время суток неба по реальным часам и координатам игрока и выставляет его в начале
 * каждого кадра (последним среди подписчиков). Серверные пакеты времени при включённом небе игнорируются
 * (см. MixinClientPacketListener), поэтому никакое время с сервера не может на кадр подменить небо и вызвать мигание.
 */
@Mod.EventBusSubscriber(modid = "real_climate", value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class SkyClock {
    private static long cachedTime = -1L;
    private static long cachedAtMs;

    private SkyClock() {
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void onRenderTick(TickEvent.RenderTickEvent e) {
        if (e.phase != TickEvent.Phase.START || !SkySettings.enabled()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        ClientLevel lv = mc.level;
        if (lv == null || mc.player == null || lv.dimension() != Level.OVERWORLD) {
            return;
        }
        long now = System.currentTimeMillis();
        if (cachedTime < 0L || now - cachedAtMs > 250L) {
            double lat = Geo.latitude(mc.player.getZ(), ClimateConfig.scale());
            double lon = Geo.longitude(mc.player.getX(), ClimateConfig.scale());
            cachedTime = MoonService.dayTime(SolarService.skyTicks(lat, lon));
            cachedAtMs = now;
        }
        // отрицательное значение = «время стоит», клиент не прибавляет сам
        lv.setDayTime(-Math.max(1L, cachedTime));
    }
}
