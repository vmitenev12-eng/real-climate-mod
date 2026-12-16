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
 * /rcweather: показывает, какую погоду видит мод (код WMO из Open-Meteo) в якорной точке мира и в месте игрока,
 * что из этого выводится (дождь/гроза) и что сейчас реально идёт в игре. Чтобы сравнить с прогнозом.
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
        return "WMO " + c + " (" + name + ") -> дождь=" + RealTimeService.wantsRain(c)
                + " гроза=" + RealTimeService.wantsThunder(c);
    }

    @SubscribeEvent
    public static void onRegister(RegisterCommandsEvent e) {
        e.getDispatcher().register(Commands.literal("rcweather").executes(ctx -> {
            ServerLevel lv = ctx.getSource().getLevel();
            double scale = ClimateConfig.scale();
            double aLat = Geo.latitude(lv.getSharedSpawnPos().getZ(), scale);
            double aLon = RealTimeService.anchorLongitudeNow();
            StringBuilder sb = new StringBuilder();
            sb.append(String.format(java.util.Locale.ROOT,
                    "Якорь (по нему идёт погода всего мира): %.2f°, %.2f° - %s",
                    aLat, aLon, describe(WeatherService.weatherCode(aLat, aLon))));
            if (ctx.getSource().getEntity() instanceof ServerPlayer p) {
                double lat = Geo.latitude(p.getZ(), scale);
                double lon = Geo.longitude(p.getX(), scale);
                sb.append(String.format(java.util.Locale.ROOT,
                        "\nВы: %.2f°, %.2f° - %s", lat, lon, describe(WeatherService.weatherCode(lat, lon))));
            }
            sb.append(String.format(java.util.Locale.ROOT,
                    "\nСейчас в игре: дождь=%b гроза=%b, ванильный цикл погоды=%b",
                    lv.isRaining(), lv.isThundering(),
                    lv.getGameRules().getBoolean(GameRules.RULE_WEATHER_CYCLE)));
            ctx.getSource().sendSuccess(() -> Component.literal(sb.toString()), false);
            return 1;
        }));
    }
}
