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
import com.smartbuilder.item.BlueprintItem;
import com.smartbuilder.item.BuilderWandItem;
import com.smartbuilder.item.MasterBuilderWandItem;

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
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.common.extensions.IForgeMenuType;
import net.minecraftforge.event.entity.player.PlayerInteractEvent;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.registries.DeferredRegister;
import net.minecraftforge.registries.RegistryObject;
import com.smartbuilder.network.ForgeNetwork;
import org.slf4j.Logger;

@Mod(SmartBuilderMod.MODID)
public class SmartBuilderMod {

    public static final String MODID = "smartbuilder";
    public static final Logger LOGGER = LogUtils.getLogger();

    public static final DeferredRegister<Block> BLOCKS = DeferredRegister.create(Registries.BLOCK, MODID);
    public static final DeferredRegister<Item> ITEMS = DeferredRegister.create(Registries.ITEM, MODID);
    public static final DeferredRegister<BlockEntityType<?>> BLOCK_ENTITIES =
            DeferredRegister.create(Registries.BLOCK_ENTITY_TYPE, MODID);
    public static final DeferredRegister<MenuType<?>> MENUS =
            DeferredRegister.create(Registries.MENU, MODID);
    public static final DeferredRegister<CreativeModeTab> CREATIVE_TABS =
            DeferredRegister.create(Registries.CREATIVE_MODE_TAB, MODID);

    // Blocks
    public static final RegistryObject<Block> BLUEPRINT_CANNON_BLOCK = BLOCKS.register(
            "blueprint_cannon",
            () -> new BlueprintCannonBlock(BlockBehaviour.Properties.of()
                    .mapColor(MapColor.METAL)
                    .strength(3.5F, 6.0F)
                    .sound(SoundType.METAL)
                    .noOcclusion())
    );

    public static final RegistryObject<Block> CREATIVE_BLUEPRINT_CANNON_BLOCK = BLOCKS.register(
            "creative_blueprint_cannon",
            () -> new CreativeBlueprintCannonBlock(BlockBehaviour.Properties.of()
                    .mapColor(MapColor.COLOR_PURPLE)
                    .strength(-1.0F, 3600000.0F)
                    .sound(SoundType.AMETHYST)
                    .lightLevel(state -> 8)
                    .noOcclusion())
    );

    public static final RegistryObject<Block> BLUEPRINT_EDITOR_TABLE_BLOCK = BLOCKS.register(
            "blueprint_editor_table",
            () -> new BlueprintEditorTableBlock(BlockBehaviour.Properties.of()
                    .mapColor(MapColor.WOOD)
                    .strength(2.5F, 5.0F)
                    .sound(SoundType.WOOD))
    );

    // Items
    public static final RegistryObject<Item> BUILDER_WAND = ITEMS.register(
            "builder_wand",
            () -> new BuilderWandItem(new Item.Properties().stacksTo(1))
    );

    public static final RegistryObject<Item> MASTER_BUILDER_WAND = ITEMS.register(
            "master_builder_wand",
            () -> new MasterBuilderWandItem(new Item.Properties().stacksTo(1).rarity(Rarity.EPIC))
    );

    public static final RegistryObject<Item> BLUEPRINT = ITEMS.register(
            "blueprint",
            () -> new BlueprintItem(new Item.Properties().stacksTo(1))
    );

    public static final RegistryObject<BlockItem> BLUEPRINT_CANNON_ITEM = ITEMS.register(
            "blueprint_cannon",
            () -> new BlockItem(BLUEPRINT_CANNON_BLOCK.get(), new Item.Properties())
    );

    public static final RegistryObject<BlockItem> CREATIVE_BLUEPRINT_CANNON_ITEM = ITEMS.register(
            "creative_blueprint_cannon",
            () -> new BlockItem(CREATIVE_BLUEPRINT_CANNON_BLOCK.get(), new Item.Properties().rarity(Rarity.EPIC))
    );

    public static final RegistryObject<BlockItem> BLUEPRINT_EDITOR_TABLE_ITEM = ITEMS.register(
            "blueprint_editor_table",
            () -> new BlockItem(BLUEPRINT_EDITOR_TABLE_BLOCK.get(), new Item.Properties())
    );

    // Block Entities
    public static final RegistryObject<BlockEntityType<BlueprintCannonBlockEntity>> BLUEPRINT_CANNON_BE =
            BLOCK_ENTITIES.register("blueprint_cannon", () ->
                    BlockEntityType.Builder.of(
                            BlueprintCannonBlockEntity::new,
                            BLUEPRINT_CANNON_BLOCK.get(),
                            CREATIVE_BLUEPRINT_CANNON_BLOCK.get()
                    ).build(null));

    public static final RegistryObject<BlockEntityType<BlueprintEditorTableBlockEntity>> BLUEPRINT_EDITOR_TABLE_BE =
            BLOCK_ENTITIES.register("blueprint_editor_table", () ->
                    BlockEntityType.Builder.of(
                            BlueprintEditorTableBlockEntity::new,
                            BLUEPRINT_EDITOR_TABLE_BLOCK.get()
                    ).build(null));

    // Menus
    public static final RegistryObject<MenuType<BlueprintCannonMenu>> BLUEPRINT_CANNON_MENU =
            MENUS.register("blueprint_cannon", () ->
                    IForgeMenuType.create(BlueprintCannonMenu::new));

    public static final RegistryObject<MenuType<BlueprintEditorTableMenu>> BLUEPRINT_EDITOR_TABLE_MENU =
            MENUS.register("blueprint_editor_table", () ->
                    IForgeMenuType.create(BlueprintEditorTableMenu::new));

    // Creative Tab
    public static final RegistryObject<CreativeModeTab> SMARTBUILDER_TAB = CREATIVE_TABS.register(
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

    @SuppressWarnings("removal")
    public SmartBuilderMod() {
        var modEventBus = FMLJavaModLoadingContext.get().getModEventBus();
        BLOCKS.register(modEventBus);
        ITEMS.register(modEventBus);
        BLOCK_ENTITIES.register(modEventBus);
        MENUS.register(modEventBus);
        CREATIVE_TABS.register(modEventBus);

        ModLoadingContext.get().registerConfig(ModConfig.Type.CLIENT, SmartBuilderConfig.CLIENT_SPEC);
        ModLoadingContext.get().registerConfig(ModConfig.Type.COMMON, SmartBuilderConfig.COMMON_SPEC);

        ForgeNetwork.register();
        MinecraftForge.EVENT_BUS.addListener(this::onLeftClickBlock);
        if (net.minecraftforge.fml.loading.FMLEnvironment.dist.isClient()) SmartBuilderClient.init(modEventBus);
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
