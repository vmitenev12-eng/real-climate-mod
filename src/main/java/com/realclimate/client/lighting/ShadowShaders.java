package com.realclimate.client.lighting;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RegisterShadersEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/** Регистрация шейдера теней. Ошибка компиляции не роняет игру: тени мира просто не рисуются. */
@Mod.EventBusSubscriber(modid = "real_climate", bus = Mod.EventBusSubscriber.Bus.MOD, value = Dist.CLIENT)
public final class ShadowShaders {
    private static final Logger LOGGER = LogManager.getLogger("real_climate");

    private ShadowShaders() {
    }

    @SubscribeEvent
    public static void onRegisterShaders(RegisterShadersEvent e) {
        try {
            ShaderInstance s = new ShaderInstance(e.getResourceProvider(),
                    new ResourceLocation("real_climate", "rc_shadow"), DefaultVertexFormat.POSITION);
            e.registerShader(s, x -> WorldShadowRenderer.shader = x);
        } catch (Throwable t) {
            WorldShadowRenderer.shader = null;
            LOGGER.error("Тени мира: шейдер не загрузился, тени мира отключены", t);
        }
    }
}
