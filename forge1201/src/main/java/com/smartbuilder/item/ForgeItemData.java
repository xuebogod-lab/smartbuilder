package com.smartbuilder.item;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.smartbuilder.data.BlueprintData;
import net.minecraft.nbt.Tag;
import com.mojang.serialization.Codec;
import net.minecraft.nbt.NbtOps;
import net.minecraft.world.item.ItemStack;

public final class ForgeItemData {
    private ForgeItemData() {}

    // Cannon scans span multiple ticks and use reference identity. A write replaces the
    // whole subtag. Identity keys therefore expire with the old item, even on reload.
    private static final Cache<Tag, BlueprintData> BLUEPRINTS = CacheBuilder.newBuilder().weakKeys().weakValues().build();

    public static BlueprintData blueprint(Tag encoded) {
        if (encoded == null) return BlueprintData.EMPTY;
        return BLUEPRINTS.asMap().computeIfAbsent(encoded, tag ->
                BlueprintData.CODEC.parse(NbtOps.INSTANCE, tag).result().orElse(BlueprintData.EMPTY));
    }

    public static BlueprintData blueprint(ItemStack stack) {
        var root = stack.getTag();
        return root == null ? BlueprintData.EMPTY : blueprint(root.get("BLUEPRINT_DATA"));
    }

    public static <T> T read(ItemStack stack, String key, Codec<T> codec, T fallback) {
        var tag = stack.getTag();
        if (tag == null || !tag.contains(key)) return fallback;
        return codec.parse(NbtOps.INSTANCE, tag.get(key)).result().orElse(fallback);
    }
    public static <T> void write(ItemStack stack, String key, Codec<T> codec, T value) {
        var encoded = codec.encodeStart(NbtOps.INSTANCE, value).result().orElseThrow();
        stack.getOrCreateTag().put(key, encoded);
    }
}
