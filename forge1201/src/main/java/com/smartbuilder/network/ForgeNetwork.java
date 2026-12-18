package com.smartbuilder.network;

import com.smartbuilder.SmartBuilderMod;
import com.smartbuilder.data.BlueprintData;
import com.smartbuilder.data.BlueprintMaterialEditor;
import com.smartbuilder.data.MasterWandData;
import com.smartbuilder.data.MaterialSlotRule;
import com.smartbuilder.network.BlueprintTransfer.Slice;
import com.smartbuilder.network.CannonSupplyPayload.Report;
import com.smartbuilder.network.CannonSupplyPayload.Shortage;
import io.netty.buffer.Unpooled;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.ChunkPos;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.network.NetworkDirection;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.simple.SimpleChannel;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Function;

public final class ForgeNetwork {
    private static final String VERSION = "3";
    private static final int MAX_EDIT_DECOMPRESSED_BYTES = 2 * 1024 * 1024;
    private static final SimpleChannel CHANNEL = NetworkRegistry.newSimpleChannel(
            new ResourceLocation("smartbuilder", "main"), () -> VERSION, VERSION::equals, VERSION::equals);
    private static final BlueprintTransfer UPLOADS = new BlueprintTransfer();
    private static final BlueprintTransfer EDIT_UPLOADS = new BlueprintTransfer();
    private record EditSlice(Slice slice) {}
    private ForgeNetwork() {}

    public record Context(Player player) {
        // SimpleChannel.consumerMainThread already dispatched to the logical game thread.
        public void enqueueWork(Runnable task) { task.run(); }
    }

    private static final class Client {
        static Player player() { return net.minecraft.client.Minecraft.getInstance().player; }
    }

    private static <T> void register(int id, Class<T> type, NetworkDirection direction,
                                     BiConsumer<T, FriendlyByteBuf> encode, Function<FriendlyByteBuf, T> decode,
                                     BiConsumer<T, Context> handler) {
        CHANNEL.messageBuilder(type, id, direction).encoder(encode).decoder(decode)
                .consumerMainThread((message, context) -> {
                    Player player = direction == NetworkDirection.PLAY_TO_SERVER ? context.get().getSender() : Client.player();
                    if (player != null) handler.accept(message, new Context(player));
                }).add();
    }

    public static void register() {
        register(0, CannonActionPayload.class, NetworkDirection.PLAY_TO_SERVER,
                (p, b) -> b.writeBlockPos(p.pos()).writeVarInt(p.containerId()).writeVarInt(p.action()),
                b -> new CannonActionPayload(b.readBlockPos(), b.readVarInt(), b.readVarInt()), CannonActionPayload::handleOnServer);
        register(1, ToggleWandStylePayload.class, NetworkDirection.PLAY_TO_SERVER,
                (p, b) -> {}, b -> new ToggleWandStylePayload(), ToggleWandStylePayload::handleOnServer);
        register(2, SaveMasterWandPayload.class, NetworkDirection.PLAY_TO_SERVER,
                (p, b) -> {
                    b.writeBoolean(p.mainHand());
                    b.writeNbt((CompoundTag) MasterWandData.CODEC.encodeStart(NbtOps.INSTANCE, p.data()).result().orElseThrow());
                }, b -> new SaveMasterWandPayload(b.readBoolean(), MasterWandData.CODEC.parse(NbtOps.INSTANCE, b.readNbt()).result().orElseThrow()),
                SaveMasterWandPayload::handleOnServer);
        register(3, Slice.class, NetworkDirection.PLAY_TO_SERVER,
                (p, b) -> b.writeUUID(p.id()).writeVarInt(p.size()).writeVarInt(p.offset()).writeByteArray(p.bytes()),
                b -> new Slice(b.readUUID(), b.readVarInt(), b.readVarInt(), b.readByteArray(BlueprintTransfer.PART)),
                ForgeNetwork::receive);
        register(4, CannonProjectilePayload.class, NetworkDirection.PLAY_TO_CLIENT,
                (p, b) -> b.writeBlockPos(p.from()).writeBlockPos(p.to()),
                b -> new CannonProjectilePayload(b.readBlockPos(), b.readBlockPos()), CannonProjectilePayload::handleOnClient);
        register(5, CannonSupplyPayload.class, NetworkDirection.PLAY_TO_CLIENT,
                ForgeNetwork::writeReport, ForgeNetwork::readReport, CannonSupplyPayload::handleOnClient);
        register(6, EditSlice.class, NetworkDirection.PLAY_TO_SERVER,
                (p, b) -> b.writeUUID(p.slice().id()).writeVarInt(p.slice().size()).writeVarInt(p.slice().offset()).writeByteArray(p.slice().bytes()),
                b -> new EditSlice(new Slice(b.readUUID(), b.readVarInt(), b.readVarInt(), b.readByteArray(BlueprintTransfer.PART))),
                ForgeNetwork::receiveEdit);
        register(7, EditorTableActionPayload.class, NetworkDirection.PLAY_TO_SERVER,
                (p, b) -> b.writeBlockPos(p.pos()).writeVarInt(p.containerId()).writeVarInt(p.action()),
                b -> new EditorTableActionPayload(b.readBlockPos(), b.readVarInt(), b.readVarInt()),
                EditorTableActionPayload::handleOnServer);
        MinecraftForge.EVENT_BUS.addListener((TickEvent.ServerTickEvent event) -> {
            if (event.phase == TickEvent.Phase.END && event.getServer().getTickCount() % 100 == 0) {
                long now = System.nanoTime();
                UPLOADS.expire(now);
                EDIT_UPLOADS.expire(now);
            }
        });
        MinecraftForge.EVENT_BUS.addListener((PlayerEvent.PlayerLoggedOutEvent event) -> {
            if (event.getEntity() instanceof ServerPlayer player) {
                UPLOADS.cancel(player.getUUID());
                EDIT_UPLOADS.cancel(player.getUUID());
            }
        });
        MinecraftForge.EVENT_BUS.addListener((ServerStoppedEvent event) -> {
            UPLOADS.clear();
            EDIT_UPLOADS.clear();
        });
    }

    private static void writeBlueprintEdits(SaveBlueprintEditPayload p, FriendlyByteBuf b) {
        b.writeBlockPos(p.pos()).writeVarInt(p.containerId());
        Map<String, MaterialSlotRule> map = p.rules();
        b.writeVarInt(Math.min(map.size(), BlueprintMaterialEditor.MAX_RULES));
        int written = 0;
        for (Map.Entry<String, MaterialSlotRule> entry : map.entrySet()) {
            if (written++ >= BlueprintMaterialEditor.MAX_RULES) break;
            b.writeUtf(entry.getKey(), 128);
            MaterialSlotRule rule = entry.getValue();
            b.writeVarInt(rule.mode().ordinal());
            int candCount = Math.min(rule.candidates().size(), MaterialSlotRule.MAX_CANDIDATES_PER_SLOT);
            b.writeVarInt(candCount);
            for (int i = 0; i < candCount; i++) {
                b.writeUtf(rule.candidates().get(i), 128);
            }
        }
    }

    private static SaveBlueprintEditPayload readBlueprintEdits(FriendlyByteBuf b) {
        var pos = b.readBlockPos();
        int containerId = b.readVarInt();
        int count = b.readVarInt();
        if (count < 0 || count > BlueprintMaterialEditor.MAX_RULES) {
            throw new IllegalArgumentException("Invalid blueprint material rules size: " + count);
        }
        Map<String, MaterialSlotRule> map = new LinkedHashMap<>(Math.min(count, 256));
        for (int i = 0; i < count; i++) {
            String key = b.readUtf(128);
            MaterialSlotRule.SlotMode mode = MaterialSlotRule.SlotMode.byOrdinal(b.readVarInt());
            int candCount = b.readVarInt();
            if (candCount < 0 || candCount > MaterialSlotRule.MAX_CANDIDATES_PER_SLOT) {
                throw new IllegalArgumentException("Invalid candidate count: " + candCount);
            }
            var cands = new ArrayList<String>(candCount);
            for (int j = 0; j < candCount; j++) {
                cands.add(b.readUtf(128));
            }
            map.put(key, new MaterialSlotRule(mode, cands));
        }
        return new SaveBlueprintEditPayload(pos, containerId, map);
    }

    private static void writeReport(CannonSupplyPayload p, FriendlyByteBuf b) {
        Report r = p.report();
        b.writeVarInt(p.containerId()).writeVarInt(p.offset()).writeVarInt(r.faces());
        b.writeBoolean(r.scanning());
        b.writeBoolean(r.unloaded());
        b.writeVarInt(r.shortageTypes()).writeVarInt(r.shortages().size());
        for (Shortage s : r.shortages()) {
            b.writeVarInt(BuiltInRegistries.ITEM.getId(s.item())).writeVarInt(s.available()).writeVarInt(s.needed());
        }
    }

    private static CannonSupplyPayload readReport(FriendlyByteBuf b) {
        int container = b.readVarInt(), offset = b.readVarInt(), faces = b.readVarInt();
        boolean scanning = b.readBoolean(), unloaded = b.readBoolean();
        int total = b.readVarInt(), count = b.readVarInt();
        if (count < 0 || count > 1024) throw new IllegalArgumentException("Invalid supply page");
        var rows = new ArrayList<Shortage>(count);
        for (int i = 0; i < count; i++) rows.add(new Shortage(BuiltInRegistries.ITEM.byId(b.readVarInt()), b.readVarInt(), b.readVarInt()));
        return new CannonSupplyPayload(container, offset, new Report(faces, scanning, unloaded, total, rows));
    }

    public static void sendToServer(Object payload) { CHANNEL.sendToServer(payload); }

    public static void sendToServer(SaveBlueprintEditPayload payload) {
        byte[] compressed = encodeCompressedBlueprintEdits(payload);
        BlueprintTransfer.send(compressed, slice -> CHANNEL.sendToServer(new EditSlice(slice)));
    }

    static byte[] encodeCompressedBlueprintEdits(SaveBlueprintEditPayload payload) {
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            writeBlueprintEdits(payload, buf);
            byte[] raw = new byte[buf.readableBytes()];
            buf.readBytes(raw);
            return BlueprintTransfer.gzip(raw);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to compress blueprint edit payload", e);
        } finally {
            buf.release();
        }
    }

    static SaveBlueprintEditPayload decodeCompressedBlueprintEdits(byte[] compressed) throws IOException {
        byte[] raw = BlueprintTransfer.gunzip(compressed, MAX_EDIT_DECOMPRESSED_BYTES);
        var buf = new FriendlyByteBuf(Unpooled.wrappedBuffer(raw));
        try {
            SaveBlueprintEditPayload payload = readBlueprintEdits(buf);
            if (buf.isReadable()) {
                throw new IOException("Trailing bytes in blueprint edit payload");
            }
            return payload;
        } finally {
            buf.release();
        }
    }

    private static void receiveEdit(EditSlice part, Context context) {
        byte[] bytes = EDIT_UPLOADS.receive(context.player().getUUID(), part.slice(), System.nanoTime());
        if (bytes == null) return;
        SaveBlueprintEditPayload payload;
        try {
            payload = decodeCompressedBlueprintEdits(bytes);
        } catch (IOException | RuntimeException invalid) {
            SmartBuilderMod.LOGGER.warn("Invalid blueprint edit upload from {}", context.player().getUUID());
            return;
        }
        SaveBlueprintEditPayload.handleOnServer(payload, context);
    }

    public static void sendToServer(CreateBlueprintPayload payload) {
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            buf.writeNbt((CompoundTag) BlueprintData.CODEC.encodeStart(NbtOps.INSTANCE, payload.blueprint()).result().orElseThrow());
            byte[] bytes = new byte[buf.readableBytes()];
            buf.readBytes(bytes);
            BlueprintTransfer.send(bytes, CHANNEL::sendToServer);
        } finally { buf.release(); }
    }

    private static void receive(Slice part, Context context) {
        byte[] bytes = UPLOADS.receive(context.player().getUUID(), part, System.nanoTime());
        if (bytes == null) return;
        var buf = new FriendlyByteBuf(Unpooled.wrappedBuffer(bytes));
        BlueprintData data;
        try {
            CompoundTag tag = buf.readNbt();
            if (tag == null || buf.isReadable() || !tag.contains("packed_changes", 7)) return;
            data = BlueprintData.CODEC.parse(NbtOps.INSTANCE, tag).result().orElseThrow();
        } catch (RuntimeException invalid) {
            SmartBuilderMod.LOGGER.warn("Invalid blueprint upload from {}", context.player().getUUID());
            return;
        } finally { buf.release(); }
        CreateBlueprintPayload.handleOnServer(new CreateBlueprintPayload(data), context);
    }

    public static void sendToPlayer(ServerPlayer player, Object payload) {
        CHANNEL.send(PacketDistributor.PLAYER.with(() -> player), payload);
    }

    public static void sendToPlayersTrackingChunk(ServerLevel level, ChunkPos pos, Object payload) {
        CHANNEL.send(PacketDistributor.TRACKING_CHUNK.with(() -> level.getChunk(pos.x, pos.z)), payload);
    }
}
