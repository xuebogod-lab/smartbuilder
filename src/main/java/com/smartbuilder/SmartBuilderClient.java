package com.smartbuilder;

import com.smartbuilder.block.BlueprintCannonScreen;
import com.smartbuilder.client.SelectionRenderer;
import com.smartbuilder.item.BuilderWandItem;
import com.smartbuilder.network.ToggleWandStylePayload;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.client.event.RegisterMenuScreensEvent;
import net.neoforged.neoforge.client.gui.ConfigurationScreen;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.network.PacketDistributor;

@Mod(value = SmartBuilderMod.MODID, dist = Dist.CLIENT)
public class SmartBuilderClient {

    public SmartBuilderClient(IEventBus modEventBus, ModContainer modContainer) {
        modEventBus.addListener(this::registerScreens);
        NeoForge.EVENT_BUS.addListener(SelectionRenderer::onRenderLevelStage);
        NeoForge.EVENT_BUS.addListener(this::onLeftClickEmpty);

        // Enable the "Config" button in Minecraft's Mods menu
        modContainer.registerExtensionPoint(IConfigScreenFactory.class, ConfigurationScreen::new);
    }

    private void onLeftClickEmpty(PlayerInteractEvent.LeftClickEmpty event) {
        if (event.getEntity().isShiftKeyDown() && event.getItemStack().getItem() instanceof BuilderWandItem) {
            PacketDistributor.sendToServer(new ToggleWandStylePayload());
        }
    }

    private void registerScreens(RegisterMenuScreensEvent event) {
        event.register(SmartBuilderMod.BLUEPRINT_CANNON_MENU.get(), BlueprintCannonScreen::new);
    }
}
