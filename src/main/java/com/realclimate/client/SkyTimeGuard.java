package com.realclimate.client;

import com.realclimate.RealClimate;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/**
 * Убирает мерцание неба. Сервер каждую секунду присылает игроку два пакета времени: ванильный (мировое время якоря) и
 * наш (личное время неба для широты и долготы игрока). Если клиент успевает отрисовать кадр между ними, небо на 1-2 кадра
 * показывает чужое время (почти чёрное или другая фаза луны). Личное время неба всегда меньше 8 суток (8 * 24000):
 * в нём номер дня задаёт фазу луны. Мировое время сервера гораздо больше. В начале каждого кадра, если клиентское время
 * оказалось «мировым», возвращаем последнее личное. Работает только при включённом реалистичном небе.
 */
@Mod.EventBusSubscriber(modid = RealClimate.MODID, value = Dist.CLIENT)
public final class SkyTimeGuard {
    private static final long PERSONAL_LIMIT = 8L * 24000L;
    /** Личные пакеты неба идут раз в секунду; если их не было дольше этого срока, защита не вмешивается. */
    private static final long FRESH_NANOS = 5_000_000_000L;
    private static long lastPersonal = -1L;
    private static long lastPersonalAt;

    private SkyTimeGuard() {
    }

    @SubscribeEvent
    public static void onRenderTick(TickEvent.RenderTickEvent e) {
        if (e.phase != TickEvent.Phase.START || !SkySettings.enabled()) {
            return;
        }
        ClientLevel level = Minecraft.getInstance().level;
        if (level == null) {
            lastPersonal = -1L;
            return;
        }
        long dayTime = level.getDayTime();
        if (dayTime < PERSONAL_LIMIT) {
            lastPersonal = dayTime;
            lastPersonalAt = System.nanoTime();
        } else if (lastPersonal >= 0L && System.nanoTime() - lastPersonalAt < FRESH_NANOS) {
            // отрицательное значение замораживает время на клиенте до следующего пакета
            level.setDayTime(-lastPersonal - 1L);
        }
    }
}
