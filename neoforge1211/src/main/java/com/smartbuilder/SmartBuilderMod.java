package com.smartbuilder;

import com.mojang.logging.LogUtils;
import com.smartbuilder.block.BlueprintCannonBlock;
import com.smartbuilder.block.BlueprintCannonBlockEntity;
import com.smartbuilder.block.BlueprintCannonMenu;
import com.smartbuilder.block.BlueprintEditorTableBlock;
import com.smartbuilder.block.BlueprintEditorTableBlockEntity;
import com.smartbuilder.block.BlueprintEditorTableMenu;
import com.smartbuilder.block.CreativeBlueprintCannonBlock;
import com.smartbuilder.config.SmartBuilderConfig;
import com.smartbuilder.data.BlueprintData;
import com.smartbuilder.data.MasterWandData;
import com.smartbuilder.data.WandSelectionData;
import com.smartbuilder.item.BlueprintItem;
import com.smartbuilder.item.BuilderWandItem;
import com.smartbuilder.item.MasterBuilderWandItem;
import com.smartbuilder.network.CannonActionPayload;
import com.smartbuilder.network.CannonProjectilePayload;
import com.smartbuilder.network.CannonSupplyPayload;
import com.smartbuilder.network.CreateBlueprintPayload;
import com.smartbuilder.network.EditorTableActionPayload;
import com.smartbuilder.network.SaveBlueprintEditPayload;
import com.smartbuilder.network.SaveMasterWandPayload;
import com.smartbuilder.network.ToggleWandStylePayload;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.CreativeModeTab;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Rarity;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.material.MapColor;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.common.extensions.IMenuTypeExtension;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;
import net.neoforged.neoforge.registries.DeferredBlock;
import net.neoforged.neoforge.registries.DeferredHolder;
import net.neoforged.neoforge.registries.DeferredItem;
import net.neoforged.neoforge.registries.DeferredRegister;
import org.slf4j.Logger;

@Mod(SmartBuilderMod.MODID)
public class SmartBuilderMod {

    public static final String MODID = "smartbuilder";
    public static final Logger LOGGER = LogUtils.getLogger();

    public static final DeferredRegister.Blocks BLOCKS = DeferredRegister.createBlocks(MODID);
    public static final DeferredRegister.Items ITEMS = DeferredRegister.createItems(MODID);
    public static final DeferredRegister<BlockEntityType<?>> BLOCK_ENTITIES =
            DeferredRegister.create(Registries.BLOCK_ENTITY_TYPE, MODID);
    public static final DeferredRegister<MenuType<?>> MENUS =
            DeferredRegister.create(Registries.MENU, MODID);
    public static final DeferredRegister.DataComponents DATA_COMPONENTS =
            DeferredRegister.createDataComponents(Registries.DATA_COMPONENT_TYPE, MODID);
    public static final DeferredRegister<CreativeModeTab> CREATIVE_TABS =
            DeferredRegister.create(Registries.CREATIVE_MODE_TAB, MODID);

    // Data Components
    public static final DeferredHolder<DataComponentType<?>, DataComponentType<WandSelectionData>> WAND_SELECTION =
            DATA_COMPONENTS.registerComponentType("wand_selection", builder ->
                    builder.persistent(WandSelectionData.CODEC).networkSynchronized(WandSelectionData.STREAM_CODEC));

    public static final DeferredHolder<DataComponentType<?>, DataComponentType<MasterWandData>> MASTER_WAND_DATA =
            DATA_COMPONENTS.registerComponentType("master_wand_data", builder ->
                    builder.persistent(MasterWandData.CODEC).networkSynchronized(MasterWandData.STREAM_CODEC));

    public static final DeferredHolder<DataComponentType<?>, DataComponentType<BlueprintData>> BLUEPRINT_DATA =
            DATA_COMPONENTS.registerComponentType("blueprint_data", builder ->
                    builder.persistent(BlueprintData.CODEC).networkSynchronized(BlueprintData.STREAM_CODEC));

    // Blocks
    public static final DeferredBlock<Block> BLUEPRINT_CANNON_BLOCK = BLOCKS.register(
            "blueprint_cannon",
            () -> new BlueprintCannonBlock(BlockBehaviour.Properties.of()
                    .mapColor(MapColor.METAL)
                    .strength(3.5F, 6.0F)
                    .sound(SoundType.METAL)
                    .noOcclusion())
    );

    public static final DeferredBlock<Block> CREATIVE_BLUEPRINT_CANNON_BLOCK = BLOCKS.register(
            "creative_blueprint_cannon",
            () -> new CreativeBlueprintCannonBlock(BlockBehaviour.Properties.of()
                    .mapColor(MapColor.COLOR_PURPLE)
                    .strength(-1.0F, 3600000.0F)
                    .sound(SoundType.AMETHYST)
                    .lightLevel(state -> 8)
                    .noOcclusion())
    );

    public static final DeferredBlock<Block> BLUEPRINT_EDITOR_TABLE_BLOCK = BLOCKS.register(
            "blueprint_editor_table",
            () -> new BlueprintEditorTableBlock(BlockBehaviour.Properties.of()
                    .mapColor(MapColor.WOOD)
                    .strength(2.5F, 5.0F)
                    .sound(SoundType.WOOD))
    );

    // Items
    public static final DeferredItem<Item> BUILDER_WAND = ITEMS.register(
            "builder_wand",
            () -> new BuilderWandItem(new Item.Properties().stacksTo(1))
    );

    public static final DeferredItem<Item> MASTER_BUILDER_WAND = ITEMS.register(
            "master_builder_wand",
            () -> new MasterBuilderWandItem(new Item.Properties().stacksTo(1).rarity(Rarity.EPIC))
    );

    public static final DeferredItem<Item> BLUEPRINT = ITEMS.register(
            "blueprint",
            () -> new BlueprintItem(new Item.Properties().stacksTo(1))
    );

    public static final DeferredItem<BlockItem> BLUEPRINT_CANNON_ITEM = ITEMS.registerSimpleBlockItem(
            "blueprint_cannon",
            BLUEPRINT_CANNON_BLOCK
    );

    public static final DeferredItem<BlockItem> CREATIVE_BLUEPRINT_CANNON_ITEM = ITEMS.register(
            "creative_blueprint_cannon",
            () -> new BlockItem(CREATIVE_BLUEPRINT_CANNON_BLOCK.get(), new Item.Properties().rarity(Rarity.EPIC))
    );

    public static final DeferredItem<BlockItem> BLUEPRINT_EDITOR_TABLE_ITEM = ITEMS.registerSimpleBlockItem(
            "blueprint_editor_table",
            BLUEPRINT_EDITOR_TABLE_BLOCK
    );

    // Block Entities
    public static final DeferredHolder<BlockEntityType<?>, BlockEntityType<BlueprintCannonBlockEntity>> BLUEPRINT_CANNON_BE =
            BLOCK_ENTITIES.register("blueprint_cannon", () ->
                    BlockEntityType.Builder.of(
                            BlueprintCannonBlockEntity::new,
                            BLUEPRINT_CANNON_BLOCK.get(),
                            CREATIVE_BLUEPRINT_CANNON_BLOCK.get()
                    ).build(null));

    public static final DeferredHolder<BlockEntityType<?>, BlockEntityType<BlueprintEditorTableBlockEntity>> BLUEPRINT_EDITOR_TABLE_BE =
            BLOCK_ENTITIES.register("blueprint_editor_table", () ->
                    BlockEntityType.Builder.of(
                            BlueprintEditorTableBlockEntity::new,
                            BLUEPRINT_EDITOR_TABLE_BLOCK.get()
                    ).build(null));

    // Menus
    public static final DeferredHolder<MenuType<?>, MenuType<BlueprintCannonMenu>> BLUEPRINT_CANNON_MENU =
            MENUS.register("blueprint_cannon", () ->
                    IMenuTypeExtension.create(BlueprintCannonMenu::new));

    public static final DeferredHolder<MenuType<?>, MenuType<BlueprintEditorTableMenu>> BLUEPRINT_EDITOR_TABLE_MENU =
            MENUS.register("blueprint_editor_table", () ->
                    IMenuTypeExtension.create(BlueprintEditorTableMenu::new));

    // Creative Tab
    public static final DeferredHolder<CreativeModeTab, CreativeModeTab> SMARTBUILDER_TAB = CREATIVE_TABS.register(
            "smartbuilder_tab",
            () -> CreativeModeTab.builder()
                    .title(Component.translatable("itemGroup.smartbuilder"))
                    .icon(() -> BUILDER_WAND.get().getDefaultInstance())
                    .displayItems((params, output) -> {
                        output.accept(BUILDER_WAND.get());
                        output.accept(MASTER_BUILDER_WAND.get());
                        output.accept(BLUEPRINT_CANNON_ITEM.get());
                        output.accept(CREATIVE_BLUEPRINT_CANNON_ITEM.get());
                        output.accept(BLUEPRINT_EDITOR_TABLE_ITEM.get());
                        output.accept(BLUEPRINT.get());
                    })
                    .build()
    );

    public SmartBuilderMod(IEventBus modEventBus, ModContainer modContainer) {
        BLOCKS.register(modEventBus);
        ITEMS.register(modEventBus);
        BLOCK_ENTITIES.register(modEventBus);
        MENUS.register(modEventBus);
        DATA_COMPONENTS.register(modEventBus);
        CREATIVE_TABS.register(modEventBus);

        modContainer.registerConfig(ModConfig.Type.CLIENT, SmartBuilderConfig.CLIENT_SPEC);
        modContainer.registerConfig(ModConfig.Type.COMMON, SmartBuilderConfig.COMMON_SPEC);

        modEventBus.addListener(this::registerPayloads);
        modEventBus.addListener(this::registerCapabilities);

        NeoForge.EVENT_BUS.addListener(this::onLeftClickBlock);
    }

    private void registerPayloads(RegisterPayloadHandlersEvent event) {
        PayloadRegistrar registrar = event.registrar("4");
        registrar.playToServer(
                CreateBlueprintPayload.TYPE,
                CreateBlueprintPayload.STREAM_CODEC,
                CreateBlueprintPayload::handleOnServer
        );
        registrar.playToServer(
                CannonActionPayload.TYPE,
                CannonActionPayload.STREAM_CODEC,
                CannonActionPayload::handleOnServer
        );
        registrar.playToServer(
                ToggleWandStylePayload.TYPE,
                ToggleWandStylePayload.STREAM_CODEC,
                ToggleWandStylePayload::handleOnServer
        );
        registrar.playToServer(
                SaveMasterWandPayload.TYPE,
                SaveMasterWandPayload.STREAM_CODEC,
                SaveMasterWandPayload::handleOnServer
        );
        registrar.playToServer(
                SaveBlueprintEditPayload.TYPE,
                SaveBlueprintEditPayload.STREAM_CODEC,
                SaveBlueprintEditPayload::handleOnServer
        );
        registrar.playToServer(
                EditorTableActionPayload.TYPE,
                EditorTableActionPayload.STREAM_CODEC,
                EditorTableActionPayload::handleOnServer
        );
        registrar.playToClient(
                CannonSupplyPayload.TYPE,
                CannonSupplyPayload.STREAM_CODEC,
                CannonSupplyPayload::handleOnClient
        );
        registrar.playToClient(
                CannonProjectilePayload.TYPE,
                CannonProjectilePayload.STREAM_CODEC,
                CannonProjectilePayload::handleOnClient
        );
    }

    private void registerCapabilities(RegisterCapabilitiesEvent event) {
        event.registerBlockEntity(
                Capabilities.ItemHandler.BLOCK,
                BLUEPRINT_CANNON_BE.get(),
                (be, side) -> be.getExternalItemHandler()
        );
    }

    private void onLeftClickBlock(PlayerInteractEvent.LeftClickBlock event) {
        if (event.getItemStack().getItem() instanceof BuilderWandItem wand) {
            event.setCanceled(true);
            if (!event.getLevel().isClientSide()) {
                if (event.getEntity().isShiftKeyDown()) {
                    wand.toggleSoloMode(event.getEntity(), event.getItemStack());
                } else {
                    wand.setCorner1(event.getEntity(), event.getItemStack(), event.getPos());
                }
            }
        }
    }
}
