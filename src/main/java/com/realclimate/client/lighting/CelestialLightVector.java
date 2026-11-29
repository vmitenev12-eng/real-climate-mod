package com.realclimate.client.lighting;

import com.realclimate.client.SkySettings;
import com.realclimate.climate.ClimateConfig;
import com.realclimate.climate.Geo;
import com.realclimate.climate.SolarService;
import java.time.LocalDate;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.util.Mth;
import org.joml.Vector3f;

public final class CelestialLightVector {

    private static final double SYNODIC_MONTH = 29.530588853D;
    private static final long KNOWN_NEW_MOON_MS = 947182440000L;

    public static final class LightState {
        public final Vector3f toLightDir;
        public final Vector3f rayDir;
        public final float intensity;
        public final float r;
        public final float g;
        public final float b;
        public final boolean isSun;
        public final float elevationDeg;

        public LightState(
            Vector3f toLightDir, float intensity,
            float r, float g, float b, boolean isSun, float elevationDeg
        ) {
            this.toLightDir = toLightDir;
            this.rayDir = new Vector3f(toLightDir).negate();
            this.intensity = intensity;
            this.r = r;
            this.g = g;
            this.b = b;
            this.isSun = isSun;
            this.elevationDeg = elevationDeg;
        }

        public boolean isActive() {
            return Float.compare(intensity, 0.02F) == 1 && Float.compare(toLightDir.y, 0.02F) == 1;
        }
    }

    private static final LightState INACTIVE = new LightState(
        new Vector3f(0.0F, 1.0F, 0.0F), 0.0F, 0.0F, 0.0F, 0.0F, true, -90.0F
    );

    private CelestialLightVector() {}

    public static LightState compute(float partialTick) {
        if (!SkySettings.enabled()) {
            return INACTIVE;
        }
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || mc.player == null) {
            return INACTIVE;
        }

        double lat = Geo.latitude(mc.player.getZ(), ClimateConfig.scale());
        double decl = SolarService.declination(LocalDate.now());
        float tiltRad = (float) Math.toRadians(lat - decl);

        float sunAngle = level.getSunAngle(partialTick);
        Vector3f sunDir = computeBodyDirection(sunAngle, tiltRad);

        float rain = level.getRainLevel(partialTick);
        float thunder = level.getThunderLevel(partialTick);
        float weatherAttenuation = Mth.clamp(1.0F - rain * 0.72F - thunder * 0.25F, 0.05F, 1.0F);

        if (Float.compare(sunDir.y, -0.05F) == 1) {
            float heightFactor = Mth.clamp((sunDir.y + 0.05F) / 0.35F, 0.0F, 1.0F);
            float intensity = Mth.clamp(heightFactor * weatherAttenuation, 0.0F, 1.0F);

            float sunsetMix = 1.0F - Mth.clamp(sunDir.y / 0.28F, 0.0F, 1.0F);
            float r = Mth.lerp(sunsetMix, 1.00F, 1.00F);
            float g = Mth.lerp(sunsetMix, 0.96F, 0.64F);
            float b = Mth.lerp(sunsetMix, 0.88F, 0.34F);

            float elevDeg = (float) Math.toDegrees(Math.asin(Mth.clamp(sunDir.y, -1.0F, 1.0F)));
            return new LightState(sunDir, intensity, r, g, b, true, elevDeg);
        }

        double daysSinceNew = (System.currentTimeMillis() - KNOWN_NEW_MOON_MS) / 86_400_000.0D;
        double phase = ((daysSinceNew % SYNODIC_MONTH) + SYNODIC_MONTH) % SYNODIC_MONTH / SYNODIC_MONTH;

        float illumination = (float) (0.5D * (1.0D - Math.cos(2.0D * Math.PI * phase)));
        if (Float.compare(illumination, 0.15F) == -1) {
            return INACTIVE;
        }

        float elongationRad = (float) ((phase - 0.5D) * Math.PI * 2.0D);
        float moonAngle = sunAngle + (float) Math.PI + elongationRad;
        Vector3f moonDir = computeBodyDirection(moonAngle, tiltRad);

        if (Float.compare(moonDir.y, 0.03F) == 1) {
            float moonHeight = Mth.clamp(moonDir.y / 0.35F, 0.0F, 1.0F);
            float intensity = Mth.clamp(moonHeight * illumination * 0.34F * weatherAttenuation, 0.0F, 0.35F);
            float elevDeg = (float) Math.toDegrees(Math.asin(Mth.clamp(moonDir.y, -1.0F, 1.0F)));
            return new LightState(moonDir, intensity, 0.62F, 0.74F, 0.96F, false, elevDeg);
        }

        return INACTIVE;
    }

    private static Vector3f computeBodyDirection(float angleRad, float tiltRad) {
        // Согласовано с матрицами неба LevelRenderer:
        // Восток = +X (рассвет, angle < 0), Запад = -X (закат, angle > 0), Юг = +Z (при положительном tilt)
        float sinA = Mth.sin(angleRad);
        float cosA = Mth.cos(angleRad);
        float sinT = Mth.sin(tiltRad);
        float cosT = Mth.cos(tiltRad);

        float x = -sinA;
        float y = cosA * cosT;
        float z = cosA * sinT;

        return new Vector3f(x, y, z).normalize();
    }
}
