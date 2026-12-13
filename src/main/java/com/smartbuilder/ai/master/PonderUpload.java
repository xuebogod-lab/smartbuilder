package com.smartbuilder.ai.master;

import com.smartbuilder.ai.SmartBuilderDebugLog;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.stream.MemoryCacheImageOutputStream;

/** Encode a transport copy only; the project and workspace keep the original PNG. */
final class PonderUpload {
    private PonderUpload() {}

    static String encode(String png, boolean detail) {
        if (png == null || !png.startsWith("iVBORw0KGgo") || png.length() < 65536) return png;
        try {
            byte[] bytes = Base64.getDecoder().decode(png);
            BufferedImage src = ImageIO.read(new ByteArrayInputStream(bytes));
            if (src == null) return png;
            double ratio = detail ? 1 : Math.min(1.0, 1280.0 / Math.max(src.getWidth(), src.getHeight()));
            int w = Math.max(1, (int) Math.round(src.getWidth() * ratio));
            int h = Math.max(1, (int) Math.round(src.getHeight() * ratio));
            var rgb = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = rgb.createGraphics();
            try {
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                g.drawImage(src, 0, 0, w, h, null);
            } finally {
                g.dispose();
            }
            var writer = ImageIO.getImageWritersByFormatName("jpeg").next();
            var buffer = new ByteArrayOutputStream();
            try (var stream = new MemoryCacheImageOutputStream(buffer)) {
                writer.setOutput(stream);
                var options = writer.getDefaultWriteParam();
                options.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                options.setCompressionQuality(detail ? 0.95f : 0.9f);
                writer.write(null, new javax.imageio.IIOImage(rgb, null, null), options);
            } finally {
                writer.dispose();
            }
            if (buffer.size() >= bytes.length) return png;
            SmartBuilderDebugLog.logInfo("Ponder upload PNG " + bytes.length + " -> JPEG " + buffer.size()
                    + " bytes (" + w + "x" + h + ")");
            return Base64.getEncoder().encodeToString(buffer.toByteArray());
        } catch (IOException | RuntimeException error) {
            SmartBuilderDebugLog.logError("Ponder upload conversion failed; using original PNG", error);
            return png;
        }
    }
}
