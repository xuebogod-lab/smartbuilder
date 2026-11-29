package com.smartbuilder.data;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import io.netty.buffer.ByteBuf;
import net.minecraft.core.BlockPos;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;

import java.util.List;

public record BlueprintData(
        String title,
        BlockPos origin,
        int sizeX,
        int sizeY,
        int sizeZ,
        List<BlockChange> changes
) {

    public record BlockChange(int dx, int dy, int dz, String blockState) {

        public static final Codec<BlockChange> CODEC = RecordCodecBuilder.create(instance -> instance.group(
                Codec.INT.fieldOf("x").forGetter(BlockChange::dx),
                Codec.INT.fieldOf("y").forGetter(BlockChange::dy),
                Codec.INT.fieldOf("z").forGetter(BlockChange::dz),
                Codec.STRING.fieldOf("state").forGetter(BlockChange::blockState)
        ).apply(instance, BlockChange::new));

        public static final StreamCodec<ByteBuf, BlockChange> STREAM_CODEC = StreamCodec.composite(
                ByteBufCodecs.VAR_INT, BlockChange::dx,
                ByteBufCodecs.VAR_INT, BlockChange::dy,
                ByteBufCodecs.VAR_INT, BlockChange::dz,
                ByteBufCodecs.STRING_UTF8, BlockChange::blockState,
                BlockChange::new
        );

        public BlockPos worldPos(BlockPos origin) {
            return origin.offset(dx, dy, dz);
        }
    }

    public static final BlueprintData EMPTY = new BlueprintData(
            "Empty Blueprint",
            BlockPos.ZERO,
            0, 0, 0,
            List.of()
    );

    public static final Codec<BlueprintData> CODEC = RecordCodecBuilder.create(instance -> instance.group(
            Codec.STRING.optionalFieldOf("title", "AI Blueprint").forGetter(BlueprintData::title),
            BlockPos.CODEC.fieldOf("origin").forGetter(BlueprintData::origin),
            Codec.INT.fieldOf("size_x").forGetter(BlueprintData::sizeX),
            Codec.INT.fieldOf("size_y").forGetter(BlueprintData::sizeY),
            Codec.INT.fieldOf("size_z").forGetter(BlueprintData::sizeZ),
            BlockChange.CODEC.listOf().fieldOf("changes").forGetter(BlueprintData::changes)
    ).apply(instance, BlueprintData::new));

    public static final StreamCodec<ByteBuf, BlueprintData> STREAM_CODEC = StreamCodec.composite(
            ByteBufCodecs.STRING_UTF8, BlueprintData::title,
            BlockPos.STREAM_CODEC, BlueprintData::origin,
            ByteBufCodecs.VAR_INT, BlueprintData::sizeX,
            ByteBufCodecs.VAR_INT, BlueprintData::sizeY,
            ByteBufCodecs.VAR_INT, BlueprintData::sizeZ,
            BlockChange.STREAM_CODEC.apply(ByteBufCodecs.list()), BlueprintData::changes,
            BlueprintData::new
    );

    public SelectionBox toSelectionBox() {
        return new SelectionBox(origin, origin.offset(Math.max(0, sizeX - 1), Math.max(0, sizeY - 1), Math.max(0, sizeZ - 1)));
    }
}
