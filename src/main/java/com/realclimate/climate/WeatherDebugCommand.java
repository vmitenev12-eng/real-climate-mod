package com.realclimate.climate;

import com.realclimate.RealClimate;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.GameRules;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/**
 * /rcweather: показывает, какую погоду видит мод в месте игрока (осадки и гроза, которые показываются ему) и код
 * WMO в якорной точке (по нему идёт общая погода сервера). Чтобы сравнить с прогнозом.
 */
@Mod.EventBusSubscriber(modid = RealClimate.MODID)
public final class WeatherDebugCommand {

    private WeatherDebugCommand() {
    }

    private static String describe(Integer code) {
        if (code == null) {
            return "данных нет (ещё грузится или нет сети)";
        }
        int c = code;
        String name;
        if (c == 0) {
            name = "ясно";
        } else if (c <= 3) {
            name = "малооблачно / переменная облачность / пасмурно";
        } else if (c <= 48) {
            name = "туман";
        } else if (c <= 57) {
            name = "морось";
        } else if (c <= 67) {
            name = "дождь";
        } else if (c <= 77) {
            name = "снег";
        } else if (c <= 82) {
            name = "ливень";
        } else if (c <= 86) {
            name = "снегопад";
        } else {
            name = "гроза";
        }
        return "WMO " + c + " (" + name + ")";
    }

    @SubscribeEvent
    public static void onRegister(RegisterCommandsEvent e) {
        e.getDispatcher().register(Commands.literal("rcweather").executes(ctx -> {
            ServerLevel lv = ctx.getSource().getLevel();
            double scale = ClimateConfig.scale();
            StringBuilder sb = new StringBuilder();
            if (ctx.getSource().getEntity() instanceof ServerPlayer p) {
                double lat = Geo.latitude(p.getZ(), scale);
                double lon = Geo.longitude(p.getX(), scale);
                double[] w = SkyWeatherService.now(lat, lon);
                if (w == null) {
                    sb.append(String.format(java.util.Locale.ROOT,
                            "Вы: %.2f°, %.2f° - данных пока нет", lat, lon));
                } else {
                    sb.append(String.format(java.util.Locale.ROOT,
                            "Вы: %.2f°, %.2f° - облачность %.0f%%, осадки в игре %.2f (0 нет, ~0.25 морось, ~0.75 дождь), гроза %.0f, %.1f°C",
                            lat, lon, w[0] * 100.0, w[6], w[7], w[5]));
                }
            }
            double aLat = Geo.latitude(lv.getSharedSpawnPos().getZ(), scale);
            double aLon = RealTimeService.anchorLongitudeNow();
            sb.append(String.format(java.util.Locale.ROOT,
                    "\nЯкорь (общая погода сервера): %.2f°, %.2f° - %s",
                    aLat, aLon, describe(WeatherService.weatherCode(aLat, aLon))));
            sb.append(String.format(java.util.Locale.ROOT,
                    "\nСервер: дождь=%b гроза=%b, ванильный цикл погоды=%b",
                    lv.isRaining(), lv.isThundering(),
                    lv.getGameRules().getBoolean(GameRules.RULE_WEATHER_CYCLE)));
            ctx.getSource().sendSuccess(() -> Component.literal(sb.toString()), false);
            return 1;
        }));
    }
}
