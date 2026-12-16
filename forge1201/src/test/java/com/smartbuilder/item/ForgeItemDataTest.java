package com.smartbuilder.item;

import com.smartbuilder.data.BlueprintData;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.NbtOps;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class ForgeItemDataTest {
    @Test void scanningKeepsIdentityUntilBlueprintIsReplaced() {
        var original = new BlueprintData("A", BlockPos.ZERO, 1, 1, 1,
                List.of(new BlueprintData.BlockChange(0, 0, 0, "minecraft:stone")));
        var encoded = BlueprintData.CODEC.encodeStart(NbtOps.INSTANCE, original).result().orElseThrow();
        var first = ForgeItemData.blueprint(encoded);
        assertEquals(original, first);
        assertSame(first, ForgeItemData.blueprint(encoded));
        assertNotSame(first, ForgeItemData.blueprint(encoded.copy()));
    }
}
