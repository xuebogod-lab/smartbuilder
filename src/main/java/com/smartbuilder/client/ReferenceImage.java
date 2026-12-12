package com.smartbuilder.client;

import javax.imageio.ImageIO;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;

final class ReferenceImage {
    private ReferenceImage() {}

    static String encode(Path path) throws IOException {
        if (!Files.isRegularFile(path) || Files.size(path) > 32L * 1024 * 1024) {
            throw new IOException("Image exceeds 32 MiB or is not a file");
        }
        try (var input = ImageIO.createImageInputStream(path.toFile())) {
            if (input == null) throw new IOException("Cannot open image");
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw new IOException("Not an image");
            var reader = readers.next();
            try {
                if (!reader.getFormatName().matches("(?i)png|jpe?g")) throw new IOException("Expected PNG or JPEG");
                reader.setInput(input, true, true);
                int w = reader.getWidth(0), h = reader.getHeight(0);
                if (w <= 0 || h <= 0 || (long) w * h > 64_000_000L) throw new IOException("Image exceeds 64 MP");
                int edge = Math.max(w, h);
                int sample = Math.max(1, edge / 1280);
                var params = reader.getDefaultReadParam();
                params.setSourceSubsampling(sample, sample, 0, 0);
                var source = reader.read(0, params);
                double scale = Math.min(1.0, 1280.0 / edge);
                var image = new BufferedImage(Math.max(1, (int) Math.round(w * scale)),
                        Math.max(1, (int) Math.round(h * scale)), BufferedImage.TYPE_INT_ARGB);
                var g = image.createGraphics();
                try {
                    g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                    g.drawImage(source, 0, 0, image.getWidth(), image.getHeight(), null);
                } finally {
                    g.dispose();
                }
                var bytes = new ByteArrayOutputStream();
                ImageIO.write(image, "png", bytes);
                return Base64.getEncoder().encodeToString(bytes.toByteArray());
            } finally {
                reader.dispose();
            }
        }
    }
}
