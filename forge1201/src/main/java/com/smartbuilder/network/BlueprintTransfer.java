package com.smartbuilder.network;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** One ordered upload per player. Accessed only on the server thread. */
final class BlueprintTransfer {
    static final int PART = 24 * 1024;
    static final int LIMIT = 1_500_000 + 65536; // compact changes + title and NBT fields
    static final long TTL = TimeUnit.SECONDS.toNanos(30);
    record Slice(UUID id, int size, int offset, byte[] bytes) {}
    private final Map<UUID, Pending> pending = new HashMap<>();

    private static final class Pending {
        final UUID id;
        final byte[] data;
        int offset;
        long last;
        Pending(Slice first) { id = first.id(); data = new byte[first.size()]; }
    }

    static void send(byte[] data, Consumer<Slice> out) {
        if (data.length == 0 || data.length > LIMIT) throw new IllegalArgumentException("Invalid blueprint size: " + data.length);
        UUID id = UUID.randomUUID();
        for (int i = 0; i < data.length; i += PART) {
            out.accept(new Slice(id, data.length, i, Arrays.copyOfRange(data, i, Math.min(i + PART, data.length))));
        }
    }

    void expire(long now) { pending.values().removeIf(p -> now - p.last >= TTL); }
    void cancel(UUID player) { pending.remove(player); }
    void clear() { pending.clear(); }

    byte[] receive(UUID player, Slice s, long now) {
        Pending p = pending.remove(player);
        if (s.size() <= 0 || s.size() > LIMIT || s.offset() < 0 || s.offset() >= s.size()
                || s.bytes().length != Math.min(PART, s.size() - s.offset())) return null;
        if (s.offset() == 0) p = new Pending(s);
        else if (p == null || !p.id.equals(s.id()) || p.data.length != s.size() || p.offset != s.offset()
                || now - p.last >= TTL) return null;
        System.arraycopy(s.bytes(), 0, p.data, p.offset, s.bytes().length);
        p.offset += s.bytes().length;
        if (p.offset == p.data.length) return p.data;
        p.last = now;
        pending.put(player, p);
        return null;
    }

    static byte[] gzip(byte[] raw) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(baos)) {
            gzip.write(raw);
        }
        return baos.toByteArray();
    }

    static byte[] gunzip(byte[] compressed, int maxBytes) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            byte[] chunk = new byte[4096];
            int total = 0;
            int read;
            while ((read = gzip.read(chunk)) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new IOException("Compressed payload exceeded decompressed limit: " + maxBytes);
                }
                baos.write(chunk, 0, read);
            }
        }
        return baos.toByteArray();
    }
}
