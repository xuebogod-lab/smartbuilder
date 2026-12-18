package com.smartbuilder.compat.jei;

import com.smartbuilder.SmartBuilderMod;
import com.smartbuilder.block.BlueprintEditorTableScreen;
import com.smartbuilder.data.BlueprintMaterialEditor;
import mezz.jei.api.IModPlugin;
import mezz.jei.api.JeiPlugin;
import mezz.jei.api.constants.VanillaTypes;
import mezz.jei.api.gui.handlers.IGhostIngredientHandler;
import mezz.jei.api.gui.handlers.IGuiContainerHandler;
import mezz.jei.api.ingredients.ITypedIngredient;
import mezz.jei.api.registration.IGuiHandlerRegistration;
import net.minecraft.client.renderer.Rect2i;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

@JeiPlugin
public class SmartBuilderJeiPlugin implements IModPlugin {

    private static final ResourceLocation UID =
            ResourceLocation.fromNamespaceAndPath(SmartBuilderMod.MODID, "jei_plugin");

    @Override
    public ResourceLocation getPluginUid() {
        return UID;
    }

    @Override
    public void registerGuiHandlers(IGuiHandlerRegistration registration) {
        registration.addGuiContainerHandler(BlueprintEditorTableScreen.class, new IGuiContainerHandler<>() {
            @Override
            public List<Rect2i> getGuiExtraAreas(BlueprintEditorTableScreen screen) {
                return screen.getExtraGuiAreas();
            }
        });

        registration.addGhostIngredientHandler(BlueprintEditorTableScreen.class, new IGhostIngredientHandler<>() {
            @Override
            public <I> List<Target<I>> getTargetsTyped(
                    BlueprintEditorTableScreen gui,
                    ITypedIngredient<I> ingredient,
                    boolean doStart
            ) {
                if (!gui.isEditorMode()) {
                    return List.of();
                }
                Optional<ItemStack> stackOpt = ingredient.getIngredient(VanillaTypes.ITEM_STACK);
                if (stackOpt.isEmpty() || BlueprintMaterialEditor.resolveBlockFromItem(stackOpt.get()) == null) {
                    return List.of();
                }
                List<BlueprintEditorTableScreen.MaterialDropZone> zones = gui.getVisibleMaterialDropZones();
                List<Target<I>> targets = new ArrayList<>(zones.size());
                for (BlueprintEditorTableScreen.MaterialDropZone zone : zones) {
                    targets.add(new Target<>() {
                        @Override
                        public Rect2i getArea() {
                            return zone.area();
                        }

                        @Override
                        public void accept(I value) {
                            if (value instanceof ItemStack dropped) {
                                gui.applyJeiDrop(zone.originalBlockId(), dropped);
                            }
                        }
                    });
                }
                return targets;
            }

            @Override
            public void onComplete() {
            }
        });
    }
}
