package com.realclimate.climate;

import com.realclimate.RealClimate;
import com.realclimate.network.ModMessages;
import com.realclimate.network.PacketSkyWeather;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/** Раз в 5 секунд и при входе шлёт каждому игроку живые данные неба и осадков для его широты и долготы. */
@Mod.EventBusSubscriber(modid = RealClimate.MODID)
public final class SkyWeatherSender {
    private SkyWeatherSender() {
    }

    private static void send(ServerPlayer p) {
        double lat = Geo.latitude(p.getZ(), ClimateConfig.scale());
        double lon = Geo.longitude(p.getX(), ClimateConfig.scale());
        double[] w = SkyWeatherService.now(lat, lon);
        PacketSkyWeather packet = w == null
                ? new PacketSkyWeather(-1.0F, 0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 0.0F)
                : new PacketSkyWeather((float) w[0], (float) w[1], (float) w[2], (float) w[3], (float) w[4], (float) w[5],
                        (float) w[6], (float) w[7]);
        ModMessages.sendToPlayer(p, packet);
    }

    @SubscribeEvent
    public static void onServerTick(TickEvent.ServerTickEvent e) {
        if (e.phase != TickEvent.Phase.END || e.getServer() == null || e.getServer().getTickCount() % 100 != 0) {
            return;
        }
        for (ServerPlayer p : e.getServer().getPlayerList().getPlayers()) {
            send(p);
        }
    }

    @SubscribeEvent
    public static void onLogin(PlayerEvent.PlayerLoggedInEvent e) {
        if (e.getEntity() instanceof ServerPlayer) {
            send((ServerPlayer) e.getEntity());
        }
    }
}
