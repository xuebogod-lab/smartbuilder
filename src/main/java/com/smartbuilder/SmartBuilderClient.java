package com.smartbuilder;

import com.smartbuilder.block.BlueprintCannonScreen;
import com.smartbuilder.client.SelectionRenderer;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.client.event.RegisterMenuScreensEvent;
import net.neoforged.neoforge.common.NeoForge;

@Mod(value = SmartBuilderMod.MODID, dist = Dist.CLIENT)
public class SmartBuilderClient {

    public SmartBuilderClient(IEventBus modEventBus) {
        modEventBus.addListener(this::registerScreens);
        NeoForge.EVENT_BUS.addListener(SelectionRenderer::onRenderLevelStage);
    }

    private void registerScreens(RegisterMenuScreensEvent event) {
        event.register(SmartBuilderMod.BLUEPRINT_CANNON_MENU.get(), BlueprintCannonScreen::new);
    }
}
