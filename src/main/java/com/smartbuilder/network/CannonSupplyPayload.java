package com.smartbuilder.network;

import com.smartbuilder.SmartBuilderMod;
import com.smartbuilder.block.BlueprintCannonMenu;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.neoforged.neoforge.network.handling.IPayloadContext;

import java.util.List;

public record CannonSupplyPayload(int containerId, Report report) implements CustomPacketPayload {
    public static final int MAX_ROWS = 5;
    public static final Report EMPTY = new Report(0, false, false, 0, List.of());

    public record Shortage(Item item, int available, int needed) {
        private static final StreamCodec<RegistryFriendlyByteBuf, Shortage> CODEC = StreamCodec.composite(
                ByteBufCodecs.registry(Registries.ITEM), Shortage::item,
                ByteBufCodecs.VAR_INT, Shortage::available,
                ByteBufCodecs.VAR_INT, Shortage::needed,
                Shortage::new);
    }

    public record Report(int faces, boolean scanning, boolean unloaded, int shortageTypes, List<Shortage> shortages) {
        private static final StreamCodec<RegistryFriendlyByteBuf, Report> CODEC = StreamCodec.composite(
                ByteBufCodecs.VAR_INT, Report::faces,
                ByteBufCodecs.BOOL, Report::scanning,
                ByteBufCodecs.BOOL, Report::unloaded,
                ByteBufCodecs.VAR_INT, Report::shortageTypes,
                Shortage.CODEC.apply(ByteBufCodecs.list(MAX_ROWS)), Report::shortages,
                Report::new);
    }

    public static final Type<CannonSupplyPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(SmartBuilderMod.MODID, "cannon_supply"));
    public static final StreamCodec<RegistryFriendlyByteBuf, CannonSupplyPayload> STREAM_CODEC = StreamCodec.composite(
            ByteBufCodecs.VAR_INT, CannonSupplyPayload::containerId,
            Report.CODEC, CannonSupplyPayload::report,
            CannonSupplyPayload::new);

    @Override
    public Type<CannonSupplyPayload> type() {
        return TYPE;
    }

    public static void handleOnClient(CannonSupplyPayload payload, IPayloadContext context) {
        context.enqueueWork(() -> {
            if (context.player().containerMenu instanceof BlueprintCannonMenu menu && menu.containerId == payload.containerId()) {
                menu.setSupplyReport(payload.report());
            }
        });
    }
}
