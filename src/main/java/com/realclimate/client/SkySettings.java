package com.realclimate.client;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.realclimate.RealClimate;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Properties;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RegisterClientCommandsEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.loading.FMLPaths;

/**
 * Переключатель графики неба (клиентская настройка, хранится в config/real_climate_sky.properties).
 * Команда в игре: /realclimate sky on | off | low | high | status. Для старых рендеров (GL4ES) и слабых телефонов:
 * "off" возвращает ванильное небо, "low" оставляет статичные текстуры солнца и луны без анимации.
 * Параметр JVM -Drealclimate.skytex=false тоже отключает всё.
 */
@Mod.EventBusSubscriber(modid = RealClimate.MODID, value = Dist.CLIENT)
public final class SkySettings {
    public static final int LOW = 0;
    public static final int HIGH = 1;
    private static boolean enabled = !"false".equalsIgnoreCase(System.getProperty("realclimate.skytex"));
    private static int quality = HIGH;
    private static boolean loaded;

    private SkySettings() {
    }

    private static File file() {
        return FMLPaths.CONFIGDIR.get().resolve("real_climate_sky.properties").toFile();
    }

    private static void load() {
        if (loaded) {
            return;
        }
        loaded = true;
        File f = file();
        if (!f.exists()) {
            return;
        }
        try (InputStream in = new FileInputStream(f)) {
            Properties p = new Properties();
            p.load(in);
            if (enabled) {
                enabled = !"false".equalsIgnoreCase(p.getProperty("realistic_sky", "true"));
            }
            quality = "low".equalsIgnoreCase(p.getProperty("quality", "high")) ? LOW : HIGH;
        } catch (Exception ignored) {
            // остаются значения по умолчанию
        }
    }

    private static void save() {
        try (OutputStream out = new FileOutputStream(file())) {
            Properties p = new Properties();
            p.setProperty("realistic_sky", Boolean.toString(enabled));
            p.setProperty("quality", quality == LOW ? "low" : "high");
            p.store(out, "Real Climate: realistic sky (on/off, quality low/high). Command: /realclimate sky ...");
        } catch (Exception ignored) {
            // не критично
        }
    }

    public static boolean enabled() {
        load();
        return enabled;
    }

    public static int quality() {
        load();
        return quality;
    }

    private static void say(String text) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            mc.player.sendSystemMessage(Component.literal(text));
        }
    }

    @SubscribeEvent
    public static void onCommands(RegisterClientCommandsEvent e) {
        e.getDispatcher().register(Commands.literal("realclimate")
                .then(Commands.literal("sky")
                        .then(Commands.argument("mode", StringArgumentType.word())
                                .executes(ctx -> {
                                    String m = StringArgumentType.getString(ctx, "mode").toLowerCase();
                                    load();
                                    switch (m) {
                                        case "on":
                                            enabled = true;
                                            save();
                                            say("Реалистичное небо: ВКЛ");
                                            break;
                                        case "off":
                                            enabled = false;
                                            save();
                                            CelestialTextures.restoreVanilla();
                                            say("Реалистичное небо: ВЫКЛ (ванильное небо)");
                                            break;
                                        case "low":
                                            quality = LOW;
                                            save();
                                            say("Качество неба: низкое (без анимации)");
                                            break;
                                        case "high":
                                            quality = HIGH;
                                            save();
                                            say("Качество неба: высокое");
                                            break;
                                        default:
                                            say("Небо: " + (enabled ? "ВКЛ" : "ВЫКЛ") + ", качество: "
                                                    + (quality == LOW ? "низкое" : "высокое")
                                                    + ". Команда: /realclimate sky on|off|low|high");
                                            break;
                                    }
                                    return 1;
                                }))));
    }
}
