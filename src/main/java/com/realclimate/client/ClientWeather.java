package com.realclimate.client;

import com.realclimate.RealClimate;
import com.realclimate.climate.ClientWeatherOverride;
import com.realclimate.climate.SkyWeatherState;
import net.minecraft.client.Minecraft;
import net.minecraft.world.level.Level;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/**
 * Погода в точке игрока: интенсивность осадков (морось, дождь, ливень) и гроза берутся из данных сервера по этой широте и долготе
 * и плавно (~6 с) подменяют ванильные уровни дождя и грозы на клиенте (через MixinLevelWeather). Поэтому
 * серверная «общая» погода и случайные смены ванильного цикла не мешают и не моргают. Нет данных или
 * небо выключен (/realclimate sky off) - работает ванильная погода.
 */
@Mod.EventBusSubscriber(modid = RealClimate.MODID, value = Dist.CLIENT)
public final class ClientWeather {
    private static float sRain;
    private static float sThunder;
    private static boolean init;
    private static long lastNs;

    private ClientWeather() {
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onRenderTick(TickEvent.RenderTickEvent e) {
        if (e.phase != TickEvent.Phase.START) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        boolean want = SkySettings.enabled() && SkyWeatherState.valid() && mc.level != null
                && mc.level.dimension() == Level.OVERWORLD;
        if (!want) {
            ClientWeatherOverride.active = false;
            init = false;
            lastNs = 0L;
            return;
        }
        long now = System.nanoTime();
        double dt = lastNs == 0L ? 0.016D : Math.min(0.25D, (now - lastNs) / 1.0e9D);
        lastNs = now;
        float tr = Math.max(0.0F, Math.min(1.0F, SkyWeatherState.rain()));
        float tt = Math.max(0.0F, Math.min(1.0F, SkyWeatherState.thunder()));
        if (!init) {
            sRain = tr;
            sThunder = tt;
            init = true;
        } else {
            float k = (float) Math.min(1.0D, dt / 6.0D);
            sRain += (tr - sRain) * k;
            sThunder += (tt - sThunder) * k;
        }
        ClientWeatherOverride.rain = sRain;
        ClientWeatherOverride.thunder = sThunder * sRain;
        ClientWeatherOverride.active = true;
    }
}
