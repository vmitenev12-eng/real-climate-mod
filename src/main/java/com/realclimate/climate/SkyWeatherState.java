package com.realclimate.climate;

/** Клиентская копия живых данных неба (приходят пакетом PacketSkyWeather). Чистое хранилище без клиентских классов. */
public final class SkyWeatherState {
    private static volatile boolean valid;
    private static volatile float cloud;
    private static volatile float soon;
    private static volatile float humidity;
    private static volatile float windMs;
    private static volatile float windFrom;
    private static volatile float tempC;
    private static volatile float rain;
    private static volatile float thunder;
    private static volatile long atMs;

    private SkyWeatherState() {
    }

    public static void apply(float cloudV, float soonV, float humidityV, float windMsV, float windFromV, float tempV,
                             float rainV, float thunderV) {
        if (cloudV < 0.0F) {
            valid = false;
            return;
        }
        cloud = cloudV;
        soon = soonV;
        humidity = humidityV;
        windMs = windMsV;
        windFrom = windFromV;
        tempC = tempV;
        rain = rainV;
        thunder = thunderV;
        atMs = System.currentTimeMillis();
        valid = true;
    }

    /** Данные есть и свежие (сервер шлёт раз в 5 секунд). */
    public static boolean valid() {
        return valid && System.currentTimeMillis() - atMs < 120_000L;
    }

    public static float cloud() {
        return cloud;
    }

    public static float soon() {
        return soon;
    }

    public static float humidity() {
        return humidity;
    }

    public static float windMs() {
        return windMs;
    }

    public static float windFrom() {
        return windFrom;
    }

    public static float tempC() {
        return tempC;
    }

    /** Интенсивность осадков в точке игрока, 0..1 (морось ~0.25, дождь ~0.75, ливень до 1). */
    public static float rain() {
        return rain;
    }

    /** Гроза в точке игрока, 0..1. */
    public static float thunder() {
        return thunder;
    }
}
