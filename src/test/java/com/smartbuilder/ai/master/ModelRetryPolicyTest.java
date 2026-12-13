package com.smartbuilder.ai.master;

import com.smartbuilder.ai.OpenAiArchitectClient.HttpFailure;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Base64;
import java.util.Random;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ModelRetryPolicyTest {
    @Test
    void delayRespectsServerLimitsAndRetryCap() {
        var limited = new HttpFailure(429, null, "slow down");
        for (int n = 1; n <= 10; n++) {
            assertEquals(Math.min(120000L, 15000L << (n - 1)), ModelRetryPolicy.httpDelayMs(limited, n, 0));
        }
        assertEquals(-1, ModelRetryPolicy.httpDelayMs(limited, 11, 0));
        for (int code : new int[]{500, 502, 503, 504}) {
            assertEquals(2000L, ModelRetryPolicy.httpDelayMs(new HttpFailure(code, "bad", ""), 1, 0));
            assertEquals(60000L, ModelRetryPolicy.httpDelayMs(new HttpFailure(code, null, ""), 10, 0));
        }
        for (int code : new int[]{400, 401, 403, 404, 413}) {
            assertEquals(-1, ModelRetryPolicy.httpDelayMs(new HttpFailure(code, "12", ""), 1, 0));
        }
        assertEquals(180000L, ModelRetryPolicy.httpDelayMs(new HttpFailure(429, "180", ""), 1, 0));
        assertEquals(45000L, ModelRetryPolicy.httpDelayMs(new HttpFailure(503,
                "Thu, 1 Jan 1970 00:01:00 GMT", ""), 1, 15000L));
    }

    @Test
    void overviewShrinksButDetailRetainsResolution() throws Exception {
        var image = new BufferedImage(1920, 1200, BufferedImage.TYPE_INT_RGB);
        var random = new Random(7);
        for (int y = 0; y < 1200; y++) {
            for (int x = 0; x < 1920; x++) image.setRGB(x, y, random.nextInt());
        }
        var buffer = new ByteArrayOutputStream();
        ImageIO.write(image, "png", buffer);
        String source = Base64.getEncoder().encodeToString(buffer.toByteArray());
        for (boolean detail : new boolean[]{true, false}) {
            String upload = PonderUpload.encode(source, detail);
            assertTrue(upload.startsWith("/9j/"));
            assertTrue(upload.length() < source.length());
            var result = ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode(upload)));
            assertEquals(detail ? 1920 : 1280, result.getWidth());
            assertEquals(detail ? 1200 : 800, result.getHeight());
        }
        assertEquals(source, Base64.getEncoder().encodeToString(buffer.toByteArray()));
        assertEquals("test", PonderUpload.encode("test", false));
    }
}
