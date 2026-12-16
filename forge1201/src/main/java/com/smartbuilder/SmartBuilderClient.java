package com.smartbuilder;

import com.smartbuilder.ai.BlockSurfaceColorIndex;
import com.smartbuilder.block.BlueprintCannonScreen;
import com.smartbuilder.client.AiProviderConfigScreen;
import com.smartbuilder.client.ClientBlockTextureSampler;
import com.smartbuilder.client.SelectionRenderer;
import com.smartbuilder.item.BuilderWandItem;
import com.smartbuilder.network.ToggleWandStylePayload;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;
import net.minecraftforge.client.ConfigScreenHandler;
import net.minecraftforge.client.event.RegisterClientReloadListenersEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.entity.player.PlayerInteractEvent;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent;
import com.smartbuilder.network.ForgeNetwork;

public class SmartBuilderClient {
    static void init(FMLJavaModLoadingContext context) {
        var modEventBus = context.getModEventBus();
        modEventBus.addListener(SmartBuilderClient::registerScreens);
        modEventBus.addListener(SmartBuilderClient::registerReloadListeners);
        MinecraftForge.EVENT_BUS.addListener(SelectionRenderer::onRenderLevelStage);
        MinecraftForge.EVENT_BUS.addListener(SmartBuilderClient::onLeftClickEmpty);

        // Enable the "Config" button in Minecraft's Mods menu
        context.registerExtensionPoint(ConfigScreenHandler.ConfigScreenFactory.class, () ->
                new ConfigScreenHandler.ConfigScreenFactory((mc, parent) -> new AiProviderConfigScreen(parent)));

        // Wire client-only resource-pack BakedModel texture color sampler
        BlockSurfaceColorIndex.setClientSampler(
                ClientBlockTextureSampler::sample,
                ClientBlockTextureSampler::clearCache
        );
    }

    private static void onLeftClickEmpty(PlayerInteractEvent.LeftClickEmpty event) {
        if (event.getEntity().isShiftKeyDown() && event.getItemStack().getItem() instanceof BuilderWandItem) {
            ForgeNetwork.sendToServer(new ToggleWandStylePayload());
        }
    }

    private static void registerScreens(FMLClientSetupEvent event) {
        event.enqueueWork(() -> net.minecraft.client.gui.screens.MenuScreens.register(SmartBuilderMod.BLUEPRINT_CANNON_MENU.get(), BlueprintCannonScreen::new));
    }

    private static void registerReloadListeners(RegisterClientReloadListenersEvent event) {
        event.registerReloadListener((ResourceManagerReloadListener) rm ->
                BlockSurfaceColorIndex.invalidateOnResourceReload());
    }
}
