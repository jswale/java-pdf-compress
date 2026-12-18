package io.jswale.utils.pdf.compress.image;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("ImageTransforms")
class ImageTransformsTest {

    private static BufferedImage filled(final int width, final int height, final int type, final Color color) {
        final var image = new BufferedImage(width, height, type);
        final var g = image.createGraphics();
        g.setColor(color);
        g.fillRect(0, 0, width, height);
        g.dispose();
        return image;
    }

    @Test
    @DisplayName("Bilevel threshold follows the scan: pale text on a grey page is kept")
    void otsuThreshold() {
        final var pale = new long[256];
        pale[170] = 1_000;  // pale ink: a fixed 50% threshold would whiten it
        pale[235] = 50_000; // greyish paper
        assertThat(ImageTransforms.otsuThreshold(pale)).isBetween(170, 234);

        final var dark = new long[256];
        dark[20] = 1_000;   // ink
        dark[100] = 50_000; // dark paper: a fixed 50% threshold would blacken the page
        assertThat(ImageTransforms.otsuThreshold(dark)).isBetween(20, 99);

        final var blank = new long[256];
        blank[255] = 10_000;
        assertThat(ImageTransforms.otsuThreshold(blank)).isZero();
    }

    @Test
    @DisplayName("Transparent pixels are painted on white when converting to RGB")
    void convertToRgbFlattensOnWhite() {
        final var transparent = new BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB);
        final var rgb = ImageTransforms.convertToRGB(transparent);
        assertThat(rgb.getType()).isEqualTo(BufferedImage.TYPE_INT_RGB);
        assertThat(rgb.getRGB(0, 0) & 0xFFFFFF).isEqualTo(0xFFFFFF);
    }

    @Test
    @DisplayName("Opaque images are returned as is by RGB conversion")
    void convertToRgbKeepsOpaqueImage() {
        final var grey = filled(4, 4, BufferedImage.TYPE_BYTE_GRAY, Color.GRAY);
        assertThat(ImageTransforms.convertToRGB(grey)).isSameAs(grey);
        final var rgb = filled(4, 4, BufferedImage.TYPE_INT_RGB, Color.RED);
        assertThat(ImageTransforms.convertToRGB(rgb)).isSameAs(rgb);
    }

    @Test
    @DisplayName("Greyscale conversion gives a single-band image")
    void convertToGreyscale() {
        final var grey = ImageTransforms.convertToGreyscale(filled(3, 2, BufferedImage.TYPE_INT_RGB, Color.WHITE));
        assertThat(grey.getType()).isEqualTo(BufferedImage.TYPE_BYTE_GRAY);
        assertThat(grey.getWidth()).isEqualTo(3);
        assertThat(grey.getHeight()).isEqualTo(2);
        assertThat(grey.getRaster().getSample(0, 0, 0)).isEqualTo(255);
    }

    @Test
    @DisplayName("Bilevel conversion separates ink from paper")
    void toBilevel() {
        final var image = filled(10, 10, BufferedImage.TYPE_INT_RGB, Color.WHITE);
        final var g = image.createGraphics();
        g.setColor(Color.BLACK);
        g.fillRect(0, 0, 5, 10);
        g.dispose();

        final var bilevel = ImageTransforms.toBilevel(image);

        assertThat(bilevel.getType()).isEqualTo(BufferedImage.TYPE_BYTE_BINARY);
        assertThat(bilevel.getRaster().getSample(0, 0, 0)).isZero();
        assertThat(bilevel.getRaster().getSample(9, 0, 0)).isEqualTo(1);
    }

    @Test
    @DisplayName("Images at or below the target DPI are not downscaled")
    void noDownscaleBelowTarget() {
        final var image = filled(100, 100, BufferedImage.TYPE_INT_RGB, Color.WHITE);
        assertThat(ImageTransforms.downscaleIfNeeded(image, 150, 150, true)).isSameAs(image);
        assertThat(ImageTransforms.downscaleIfNeeded(image, 150, 72, false)).isSameAs(image);
    }

    @Test
    @DisplayName("A reduction under 10% is not worth a downscale")
    void noDownscaleForSmallGain() {
        final var image = filled(100, 100, BufferedImage.TYPE_INT_RGB, Color.WHITE);
        assertThat(ImageTransforms.downscaleIfNeeded(image, 150, 160, true)).isSameAs(image);
    }

    @Test
    @DisplayName("Images above the target DPI are downscaled, keeping greyscale")
    void downscalesToTargetDpi() {
        final var rgb = ImageTransforms.downscaleIfNeeded(filled(300, 200, BufferedImage.TYPE_INT_RGB, Color.WHITE), 150, 300, true);
        assertThat(rgb.getWidth()).isEqualTo(150);
        assertThat(rgb.getHeight()).isEqualTo(100);
        assertThat(rgb.getType()).isEqualTo(BufferedImage.TYPE_INT_RGB);

        final var grey = ImageTransforms.downscaleIfNeeded(filled(300, 200, BufferedImage.TYPE_BYTE_GRAY, Color.WHITE), 150, 300, false);
        assertThat(grey.getType()).isEqualTo(BufferedImage.TYPE_BYTE_GRAY);
    }

    @Test
    @DisplayName("JPEG encoding produces a readable image; lower quality is smaller")
    void encodeJpeg() throws Exception {
        final var image = new BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB);
        for (var x = 0; x < 64; x++) {
            for (var y = 0; y < 64; y++) {
                image.setRGB(x, y, (x * 4) << 16 | (y * 4) << 8 | (x + y));
            }
        }
        final var high = ImageTransforms.encodeJpeg(image, 0.95f);
        final var low = ImageTransforms.encodeJpeg(image, 0.1f);

        assertThat(low.length).isLessThan(high.length);
        final var decoded = ImageIO.read(new ByteArrayInputStream(low));
        assertThat(decoded.getWidth()).isEqualTo(64);
        assertThat(decoded.getHeight()).isEqualTo(64);
    }
}
