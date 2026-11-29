package com.smartbuilder.data;

import net.minecraft.core.BlockPos;

public record SelectionBox(BlockPos min, BlockPos max) {

    public static SelectionBox of(BlockPos a, BlockPos b) {
        return new SelectionBox(
                new BlockPos(Math.min(a.getX(), b.getX()), Math.min(a.getY(), b.getY()), Math.min(a.getZ(), b.getZ())),
                new BlockPos(Math.max(a.getX(), b.getX()), Math.max(a.getY(), b.getY()), Math.max(a.getZ(), b.getZ()))
        );
    }

    public int sizeX() {
        return max.getX() - min.getX() + 1;
    }

    public int sizeY() {
        return max.getY() - min.getY() + 1;
    }

    public int sizeZ() {
        return max.getZ() - min.getZ() + 1;
    }

    public long volume() {
        return (long) sizeX() * sizeY() * sizeZ();
    }

    public boolean contains(BlockPos pos) {
        return pos.getX() >= min.getX() && pos.getX() <= max.getX()
                && pos.getY() >= min.getY() && pos.getY() <= max.getY()
                && pos.getZ() >= min.getZ() && pos.getZ() <= max.getZ();
    }

    public boolean containsBox(SelectionBox other) {
        return contains(other.min) && contains(other.max);
    }

    public SelectionBox union(SelectionBox other) {
        return new SelectionBox(
                new BlockPos(
                        Math.min(this.min.getX(), other.min.getX()),
                        Math.min(this.min.getY(), other.min.getY()),
                        Math.min(this.min.getZ(), other.min.getZ())
                ),
                new BlockPos(
                        Math.max(this.max.getX(), other.max.getX()),
                        Math.max(this.max.getY(), other.max.getY()),
                        Math.max(this.max.getZ(), other.max.getZ())
                )
        );
    }
}
