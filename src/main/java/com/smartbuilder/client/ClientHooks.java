package com.smartbuilder.client;

import com.smartbuilder.data.MasterWandData;
import com.smartbuilder.data.SelectionBox;
import net.minecraft.client.Minecraft;
import net.minecraft.world.InteractionHand;

public final class ClientHooks {

    private ClientHooks() {}

    public static void openPonderPreviewScreen(SelectionBox outerBox, SelectionBox innerBox, boolean soloMode, boolean masterMode) {
        Minecraft.getInstance().setScreen(new PonderPreviewScreen(outerBox, innerBox, soloMode, masterMode));
    }

    public static void openMasterWandConfigScreen(InteractionHand hand, MasterWandData data) {
        Minecraft.getInstance().setScreen(new MasterWandConfigScreen(hand, data));
    }
}
