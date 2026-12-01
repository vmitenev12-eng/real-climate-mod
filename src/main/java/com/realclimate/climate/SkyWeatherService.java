package com.realclimate.climate;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Живые данные для неба из Open-Meteo (ключ не нужен): облачность, прогноз облачности на ближайшие часы, влажность,
 * ветер у земли и температура. Запросы идут в фоновом потоке и кэшируются на 15 минут: тик сервера никогда не ждёт
 * сеть. Пока данных нет или интернет недоступен (или выключен online_weather), now() возвращает null,
 * и клиент рисует небо по ванильной погоде.
 */
public final class SkyWeatherService {
    private static final long TTL_MS = 15L * 60_000L;
    private static final long RETRY_MS = 60_000L;
    private static final Map<Long, Entry> CACHE = new ConcurrentHashMap<>();
    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "realclimate-skyweather");
        t.setDaemon(true);
        return t;
    });
    private static volatile HttpClient http;

    private SkyWeatherService() {
    }

    private static final class Entry {
        final double lat;
        final double lon;
        volatile long fetchedAt;
        volatile boolean loading;
        volatile boolean has;
        volatile double cloud;
        volatile double soon;
        volatile double humidity;
        volatile double windMs;
        volatile double windFrom;
        volatile double tempC;

        Entry(double lat, double lon) {
            this.lat = lat;
            this.lon = lon;
        }
    }

    private static boolean enabled() {
        try {
            return ClimateConfig.WEATHER_ONLINE.get();
        } catch (Throwable t) {
            return true;
        }
    }

    private static Entry entry(double lat, double lon) {
        double la = Math.round(lat * 2.0) / 2.0;
        double lo = Math.round(lon * 2.0) / 2.0;
        long key = (Math.round(la * 2.0) + 360L) * 2048L + (Math.round(lo * 2.0) + 720L);
        Entry e = CACHE.computeIfAbsent(key, k -> new Entry(la, lo));
        long now = System.currentTimeMillis();
        if (enabled() && !e.loading && now - e.fetchedAt > TTL_MS) {
            e.loading = true;
            e.fetchedAt = now;
            EXEC.submit(() -> load(e));
        }
        return e;
    }

    private static void load(Entry e) {
        try {
            if (http == null) {
                http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            }
            String url = String.format(Locale.ROOT,
                    "https://api.open-meteo.com/v1/forecast?latitude=%.2f&longitude=%.2f"
                            + "&current=temperature_2m,cloud_cover,relative_humidity_2m,wind_speed_10m,wind_direction_10m"
                            + "&hourly=cloud_cover&wind_speed_unit=ms&timezone=auto&forecast_days=2",
                    e.lat, e.lon);
            HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10)).build();
            String body = http.send(req, HttpResponse.BodyHandlers.ofString()).body();
            JsonObject root = JsonParser.parseString(body).getAsJsonObject();
            JsonObject cur = root.getAsJsonObject("current");
            double cloud = cur.get("cloud_cover").getAsDouble() / 100.0;
            double soon = cloud;
            JsonObject hourly = root.getAsJsonObject("hourly");
            JsonArray times = hourly.getAsJsonArray("time");
            JsonArray cc = hourly.getAsJsonArray("cloud_cover");
            String nowHour = cur.get("time").getAsString().substring(0, 13);
            int idx = -1;
            for (int i = 0; i < times.size(); i++) {
                if (times.get(i).getAsString().startsWith(nowHour)) {
                    idx = i;
                    break;
                }
            }
            if (idx >= 0) {
                double sum = 0.0;
                int n = 0;
                for (int k = 1; k <= 3 && idx + k < cc.size(); k++) {
                    if (!cc.get(idx + k).isJsonNull()) {
                        sum += cc.get(idx + k).getAsDouble();
                        n++;
                    }
                }
                if (n > 0) {
                    soon = sum / n / 100.0;
                }
            }
            e.cloud = cloud;
            e.soon = soon;
            e.humidity = cur.get("relative_humidity_2m").getAsDouble() / 100.0;
            e.windMs = cur.get("wind_speed_10m").getAsDouble();
            e.windFrom = cur.get("wind_direction_10m").getAsDouble();
            e.tempC = cur.get("temperature_2m").getAsDouble();
            e.has = true;
            e.fetchedAt = System.currentTimeMillis();
        } catch (Throwable t) {
            e.fetchedAt = System.currentTimeMillis() - TTL_MS + RETRY_MS;
        } finally {
            e.loading = false;
        }
    }

    /** {облачность 0..1, облачность через 1-3 часа 0..1, влажность 0..1, ветер м/с, откуда дует (градусы), температура °C} или null. */
    public static double[] now(double lat, double lon) {
        Entry e = entry(lat, lon);
        if (!e.has) {
            return null;
        }
        return new double[]{e.cloud, e.soon, e.humidity, e.windMs, e.windFrom, e.tempC};
    }

    public static void clear() {
        CACHE.clear();
    }
}
