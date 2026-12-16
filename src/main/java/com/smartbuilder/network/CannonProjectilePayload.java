package com.smartbuilder.network;

import com.smartbuilder.SmartBuilderMod;
import io.netty.buffer.ByteBuf;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.network.handling.IPayloadContext;

public record CannonProjectilePayload(BlockPos from, BlockPos to) implements CustomPacketPayload {

// @neo
    public static final Type<CannonProjectilePayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(SmartBuilderMod.MODID, "cannon_projectile"));

    public static final StreamCodec<ByteBuf, CannonProjectilePayload> STREAM_CODEC = StreamCodec.composite(
            BlockPos.STREAM_CODEC, CannonProjectilePayload::from,
            BlockPos.STREAM_CODEC, CannonProjectilePayload::to,
            CannonProjectilePayload::new
    );

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }

// @forge
// @end
    public static void handleOnClient(CannonProjectilePayload payload, IPayloadContext context) {
        context.enqueueWork(() -> {
            if (context.player() == null) return;
            Level level = context.player().level();
            if (level == null || !level.isClientSide()) return;

            double sx = payload.from().getX() + 0.5;
            double sy = payload.from().getY() + 1.05;
            double sz = payload.from().getZ() + 0.5;
            double tx = payload.to().getX() + 0.5;
            double ty = payload.to().getY() + 0.5;
            double tz = payload.to().getZ() + 0.5;

            double dist = Math.sqrt((tx - sx) * (tx - sx) + (ty - sy) * (ty - sy) + (tz - sz) * (tz - sz));
            double arcHeight = Math.min(18.0, Math.max(3.5, dist * 0.25));
            int steps = Math.min(36, Math.max(12, (int) (dist * 1.4)));

            // Muzzle puff
            level.addParticle(ParticleTypes.CLOUD, sx, sy, sz, 0, 0.08, 0);

            // Parabolic arc particles
            for (int i = 0; i <= steps; i++) {
                double t = (double) i / steps;
                double x = sx + (tx - sx) * t;
                double z = sz + (tz - sz) * t;
                double y = sy + (ty - sy) * t + 4.0 * arcHeight * t * (1.0 - t);
                level.addParticle(ParticleTypes.END_ROD, x, y, z, 0, 0.01, 0);
            }

            // Arrival spark
            level.addParticle(ParticleTypes.HAPPY_VILLAGER, tx, ty + 0.3, tz, 0, 0.05, 0);
        });
    }
}
