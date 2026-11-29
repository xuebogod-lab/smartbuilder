package com.smartbuilder;

import com.smartbuilder.block.BlueprintCannonScreen;
import com.smartbuilder.client.SelectionRenderer;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.client.event.RegisterMenuScreensEvent;
import net.neoforged.neoforge.client.gui.ConfigurationScreen;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;
import net.neoforged.neoforge.common.NeoForge;

@Mod(value = SmartBuilderMod.MODID, dist = Dist.CLIENT)
public class SmartBuilderClient {

    public SmartBuilderClient(IEventBus modEventBus, ModContainer modContainer) {
        modEventBus.addListener(this::registerScreens);
        NeoForge.EVENT_BUS.addListener(SelectionRenderer::onRenderLevelStage);

        // Enable the "Config" button in Minecraft's Mods menu
        modContainer.registerExtensionPoint(IConfigScreenFactory.class, ConfigurationScreen::new);
    }

    private void registerScreens(RegisterMenuScreensEvent event) {
        event.register(SmartBuilderMod.BLUEPRINT_CANNON_MENU.get(), BlueprintCannonScreen::new);
    }
}
