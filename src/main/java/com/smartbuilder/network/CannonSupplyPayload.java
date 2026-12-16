package com.smartbuilder.network;

import com.smartbuilder.SmartBuilderMod;
import com.smartbuilder.block.BlueprintCannonMenu;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Item;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.handling.IPayloadContext;

import java.util.List;

public record CannonSupplyPayload(int containerId, int offset, Report report) implements CustomPacketPayload {
    private static final int ROWS_PER_PACKET = 1024;
    public static final Report EMPTY = new Report(0, false, false, 0, List.of());

    public record Shortage(Item item, int available, int needed) {
// @neo
        private static final StreamCodec<RegistryFriendlyByteBuf, Shortage> CODEC = StreamCodec.composite(
                ByteBufCodecs.registry(Registries.ITEM), Shortage::item,
                ByteBufCodecs.VAR_INT, Shortage::available,
                ByteBufCodecs.VAR_INT, Shortage::needed,
                Shortage::new);
// @forge
// @end
    }

    public record Report(int faces, boolean scanning, boolean unloaded, int shortageTypes, List<Shortage> shortages) {
// @neo
        private static final StreamCodec<RegistryFriendlyByteBuf, Report> CODEC = StreamCodec.composite(
                ByteBufCodecs.VAR_INT, Report::faces,
                ByteBufCodecs.BOOL, Report::scanning,
                ByteBufCodecs.BOOL, Report::unloaded,
                ByteBufCodecs.VAR_INT, Report::shortageTypes,
                Shortage.CODEC.apply(ByteBufCodecs.list(ROWS_PER_PACKET)), Report::shortages,
                Report::new);

// @forge
// @end
        public Report withShortages(List<Shortage> rows) {
            return new Report(faces, scanning, unloaded, shortageTypes, rows);
        }
    }

// @neo
    public static final Type<CannonSupplyPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(SmartBuilderMod.MODID, "cannon_supply"));
    public static final StreamCodec<RegistryFriendlyByteBuf, CannonSupplyPayload> STREAM_CODEC = StreamCodec.composite(
            ByteBufCodecs.VAR_INT, CannonSupplyPayload::containerId,
            ByteBufCodecs.VAR_INT, CannonSupplyPayload::offset,
            Report.CODEC, CannonSupplyPayload::report,
            CannonSupplyPayload::new);

    @Override
    public Type<CannonSupplyPayload> type() {
        return TYPE;
    }

// @forge
// @end
    public static void send(ServerPlayer player, int containerId, Report report) {
        var shortages = report.shortages();
        int offset = 0;
        // Send an empty report too, so the client can clear a previously populated list.
        do {
            int end = Math.min(offset + ROWS_PER_PACKET, shortages.size());
            var page = report.withShortages(shortages.subList(offset, end));
            PacketDistributor.sendToPlayer(player, new CannonSupplyPayload(containerId, offset, page));
            offset = end;
        } while (offset < shortages.size());
    }

    public static void handleOnClient(CannonSupplyPayload payload, IPayloadContext context) {
        context.enqueueWork(() -> {
            if (context.player().containerMenu instanceof BlueprintCannonMenu menu && menu.containerId == payload.containerId()) {
                menu.receiveSupplyReport(payload.offset(), payload.report());
            }
        });
    }
}
