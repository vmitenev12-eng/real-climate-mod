package com.realclimate.network;

import com.realclimate.climate.SkyWeatherState;
import java.util.function.Supplier;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.network.NetworkEvent;

/** Сервер -> клиент: облачность, влажность, ветер и температура точки игрока (cloud < 0 означает «данных нет»). */
public class PacketSkyWeather {
    private final float cloud;
    private final float soon;
    private final float humidity;
    private final float windMs;
    private final float windFrom;
    private final float tempC;

    public PacketSkyWeather(float cloud, float soon, float humidity, float windMs, float windFrom, float tempC) {
        this.cloud = cloud;
        this.soon = soon;
        this.humidity = humidity;
        this.windMs = windMs;
        this.windFrom = windFrom;
        this.tempC = tempC;
    }

    public static void encode(PacketSkyWeather m, FriendlyByteBuf buf) {
        buf.writeFloat(m.cloud);
        buf.writeFloat(m.soon);
        buf.writeFloat(m.humidity);
        buf.writeFloat(m.windMs);
        buf.writeFloat(m.windFrom);
        buf.writeFloat(m.tempC);
    }

    public static PacketSkyWeather decode(FriendlyByteBuf buf) {
        return new PacketSkyWeather(buf.readFloat(), buf.readFloat(), buf.readFloat(),
                buf.readFloat(), buf.readFloat(), buf.readFloat());
    }

    public static void handle(PacketSkyWeather m, Supplier<NetworkEvent.Context> ctx) {
        NetworkEvent.Context c = ctx.get();
        c.enqueueWork(() -> SkyWeatherState.apply(m.cloud, m.soon, m.humidity, m.windMs, m.windFrom, m.tempC));
        c.setPacketHandled(true);
    }
}
