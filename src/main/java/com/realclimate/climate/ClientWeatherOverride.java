package com.realclimate.climate;

/**
 * Клиентская «подмена» погоды: когда активна, ванильные getRainLevel/getThunderLevel возвращают значения из этого класса
 * (погода в точке игрока из Open-Meteo, сглаженная по времени). Чистое хранилище, без клиентских классов.
 */
public final class ClientWeatherOverride {
    public static volatile boolean active;
    public static volatile float rain;
    public static volatile float thunder;

    private ClientWeatherOverride() {
    }
}
