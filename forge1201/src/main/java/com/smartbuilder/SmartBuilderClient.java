package com.smartbuilder;

import com.smartbuilder.ai.BlockSurfaceColorIndex;
import com.smartbuilder.block.BlueprintCannonScreen;
import com.smartbuilder.block.BlueprintEditorTableScreen;
import com.smartbuilder.client.ClientBlockTextureSampler;
import com.smartbuilder.client.ForgeModConfigScreen;
import com.smartbuilder.client.PonderSessionState;
import com.smartbuilder.client.SelectionRenderer;
import com.smartbuilder.item.BuilderWandItem;
import com.smartbuilder.network.ToggleWandStylePayload;
import com.smartbuilder.platform.PlatformBridge;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;
import net.minecraftforge.client.ConfigScreenHandler;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.RegisterClientReloadListenersEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.entity.player.PlayerInteractEvent;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent;

public class SmartBuilderClient {
    @SuppressWarnings("removal")
    static void init(IEventBus modEventBus) {
        modEventBus.addListener(SmartBuilderClient::registerScreens);
        modEventBus.addListener(SmartBuilderClient::registerReloadListeners);
        MinecraftForge.EVENT_BUS.addListener(SelectionRenderer::onRenderLevelStage);
        MinecraftForge.EVENT_BUS.addListener(SmartBuilderClient::onLeftClickEmpty);
        MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.event.TickEvent.ClientTickEvent event) -> {
            if (event.phase == net.minecraftforge.event.TickEvent.Phase.END) {
                com.smartbuilder.client.ClientMaterialLibrary.tick();
                com.smartbuilder.ai.mcp.LocalMcpServer.tickSyncWithConfig();
            }
        });
        MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.event.TickEvent.RenderTickEvent event) -> {
            if (event.phase == net.minecraftforge.event.TickEvent.Phase.END) PonderSessionState.processActivePendingCapture();
        });
        MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.event.TagsUpdatedEvent event) -> com.smartbuilder.client.ClientMaterialLibrary.invalidate());
        MinecraftForge.EVENT_BUS.addListener((ClientPlayerNetworkEvent.LoggingOut event) -> {
            com.smartbuilder.client.ClientMaterialLibrary.invalidate();
            PonderSessionState.clearActiveSession();
        });

        // Enable the "Config" button in Minecraft's Mods menu (full client + common config GUI)
        ModLoadingContext.get().registerExtensionPoint(ConfigScreenHandler.ConfigScreenFactory.class, () ->
                new ConfigScreenHandler.ConfigScreenFactory((mc, parent) -> new ForgeModConfigScreen(parent)));

        // Wire client-only resource-pack BakedModel texture color sampler
        BlockSurfaceColorIndex.setClientSampler(
                ClientBlockTextureSampler::sample,
                ClientBlockTextureSampler::clearCache
        );
    }

    private static void onLeftClickEmpty(PlayerInteractEvent.LeftClickEmpty event) {
        if (event.getEntity().isShiftKeyDown() && event.getItemStack().getItem() instanceof BuilderWandItem) {
            PlatformBridge.sendToServer(new ToggleWandStylePayload());
        }
    }

    private static void registerScreens(FMLClientSetupEvent event) {
        event.enqueueWork(() -> {
            net.minecraft.client.gui.screens.MenuScreens.register(SmartBuilderMod.BLUEPRINT_CANNON_MENU.get(), BlueprintCannonScreen::new);
            net.minecraft.client.gui.screens.MenuScreens.register(SmartBuilderMod.BLUEPRINT_EDITOR_TABLE_MENU.get(), BlueprintEditorTableScreen::new);
        });
    }

    private static void registerReloadListeners(RegisterClientReloadListenersEvent event) {
        event.registerReloadListener((ResourceManagerReloadListener) rm ->
                BlockSurfaceColorIndex.invalidateOnResourceReload());
    }
}
