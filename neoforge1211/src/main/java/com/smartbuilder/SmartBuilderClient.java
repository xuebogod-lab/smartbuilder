package com.smartbuilder;

import com.smartbuilder.ai.BlockSurfaceColorIndex;
import com.smartbuilder.block.BlueprintCannonScreen;
import com.smartbuilder.block.BlueprintEditorTableScreen;
import com.smartbuilder.client.AiProviderConfigScreen;
import com.smartbuilder.client.ClientBlockTextureSampler;
import com.smartbuilder.client.PonderSessionState;
import com.smartbuilder.client.SelectionRenderer;
import com.smartbuilder.item.BuilderWandItem;
import com.smartbuilder.network.ToggleWandStylePayload;
import com.smartbuilder.platform.PlatformBridge;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.RegisterClientReloadListenersEvent;
import net.neoforged.neoforge.client.event.RegisterMenuScreensEvent;
import net.neoforged.neoforge.client.gui.ConfigurationScreen;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;

@Mod(value = SmartBuilderMod.MODID, dist = Dist.CLIENT)
public class SmartBuilderClient {

    public SmartBuilderClient(IEventBus modEventBus, ModContainer modContainer) {
        modEventBus.addListener(this::registerScreens);
        modEventBus.addListener(this::registerReloadListeners);
        NeoForge.EVENT_BUS.addListener(SelectionRenderer::onRenderLevelStage);
        NeoForge.EVENT_BUS.addListener(this::onLeftClickEmpty);
        NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.client.event.ClientTickEvent.Post event) -> {
            com.smartbuilder.client.ClientMaterialLibrary.tick();
            com.smartbuilder.ai.mcp.LocalMcpServer.tickSyncWithConfig();
        });
        NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.client.event.RenderFrameEvent.Post event) -> {
            PonderSessionState.processActivePendingCapture();
        });
        NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.TagsUpdatedEvent event) -> com.smartbuilder.client.ClientMaterialLibrary.invalidate());
        NeoForge.EVENT_BUS.addListener((ClientPlayerNetworkEvent.LoggingOut event) -> {
            com.smartbuilder.client.ClientMaterialLibrary.invalidate();
            PonderSessionState.clearActiveSession();
        });

        // Enable the "Config" button in Minecraft's Mods menu
        modContainer.registerExtensionPoint(IConfigScreenFactory.class, (container, parent) ->
                new ConfigurationScreen(container, parent, AiProviderConfigScreen::configSection));

        // Wire client-only resource-pack BakedModel texture color sampler
        BlockSurfaceColorIndex.setClientSampler(
                ClientBlockTextureSampler::sample,
                ClientBlockTextureSampler::clearCache
        );
    }

    private void onLeftClickEmpty(PlayerInteractEvent.LeftClickEmpty event) {
        if (event.getEntity().isShiftKeyDown() && event.getItemStack().getItem() instanceof BuilderWandItem) {
            PlatformBridge.sendToServer(new ToggleWandStylePayload());
        }
    }

    private void registerScreens(RegisterMenuScreensEvent event) {
        event.register(SmartBuilderMod.BLUEPRINT_CANNON_MENU.get(), BlueprintCannonScreen::new);
        event.register(SmartBuilderMod.BLUEPRINT_EDITOR_TABLE_MENU.get(), BlueprintEditorTableScreen::new);
    }

    private void registerReloadListeners(RegisterClientReloadListenersEvent event) {
        event.registerReloadListener((ResourceManagerReloadListener) rm ->
                BlockSurfaceColorIndex.invalidateOnResourceReload());
    }
}
