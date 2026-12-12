package com.smartbuilder.client;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import static org.junit.jupiter.api.Assertions.*;

class ReferenceImageTest {
    @Test void normalizesAttachmentsAndRejectsInvalidImages(@TempDir Path work) throws Exception {
        for (String format : new String[]{"jpg", "png"}) {
            Path file = work.resolve("reference." + format);
            assertTrue(ImageIO.write(new BufferedImage(2560, 960, BufferedImage.TYPE_INT_RGB), format, file.toFile()));
            byte[] bytes = Base64.getDecoder().decode(ReferenceImage.encode(file));
            assertEquals(0x89, bytes[0] & 255);
            var image = ImageIO.read(new ByteArrayInputStream(bytes));
            assertEquals(1280, image.getWidth());
            assertEquals(480, image.getHeight());
        }
        Path bad = Files.writeString(work.resolve("incorrect.png"), "not an image");
        assertThrows(IOException.class, () -> ReferenceImage.encode(bad));
    }
}
