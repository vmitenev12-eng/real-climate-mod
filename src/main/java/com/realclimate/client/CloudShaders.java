package com.realclimate.client;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.realclimate.RealClimate;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RegisterShadersEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/** Регистрация шейдера облаков. Ошибка компиляции (например, на старом рендере) не роняет игру: облака просто выключаются. */
@Mod.EventBusSubscriber(modid = RealClimate.MODID, bus = Mod.EventBusSubscriber.Bus.MOD, value = Dist.CLIENT)
public final class CloudShaders {
    private static final Logger LOGGER = LogManager.getLogger("real_climate");

    private CloudShaders() {
    }

    @SubscribeEvent
    public static void onRegisterShaders(RegisterShadersEvent e) {
        try {
            ShaderInstance shader = new ShaderInstance(e.getResourceProvider(),
                    new ResourceLocation(RealClimate.MODID, "rc_clouds"), DefaultVertexFormat.POSITION);
            e.registerShader(shader, s -> CloudRenderer.shader = s);
        } catch (Throwable t) {
            CloudRenderer.shader = null;
            LOGGER.error("Небо: шейдер облаков не загрузился, облака отключены (остаются ванильные)", t);
        }
    }
}
