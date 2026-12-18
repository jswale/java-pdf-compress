package io.jswale.utils.pdf.compress.image;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.plugins.jpeg.JPEGImageWriteParam;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.awt.Color;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

/** Pixel-level operations on decoded images: colour conversion, downscaling, binarisation, JPEG encoding. */
final class ImageTransforms {

    private static final Logger log = LoggerFactory.getLogger(ImageTransforms.class);

    private ImageTransforms() {
    }

    /**
     * Baseline JPEG with Huffman tables computed for this image instead of the standard ones:
     * lossless, and 5 to 20% smaller than {@link JPEGFactory#createFromImage}.
     */
    static byte[] encodeJpeg(final BufferedImage image, final float quality) throws IOException {
        final var writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        try {
            final var param = (JPEGImageWriteParam) writer.getDefaultWriteParam();
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(quality);
            param.setOptimizeHuffmanTables(true);
            final var bos = new ByteArrayOutputStream();
            try (final var ios = new MemoryCacheImageOutputStream(bos)) {
                writer.setOutput(ios);
                writer.write(null, new IIOImage(image, null, null), param);
            }
            return bos.toByteArray();
        } finally {
            writer.dispose();
        }
    }

    static BufferedImage downscaleIfNeeded(final BufferedImage image, final int targetDpi, final double effectiveDpi, final boolean fromCtm) {
        if (effectiveDpi <= targetDpi) {
            return image;
        }

        final var pixelWidth = image.getWidth();
        final var pixelHeight = image.getHeight();
        final var scale = targetDpi / effectiveDpi;
        final var newWidth = Math.max(1, (int) (pixelWidth * scale));
        final var newHeight = Math.max(1, (int) (pixelHeight * scale));

        // Only downscale if we achieve meaningful reduction (at least 10%)
        if (newWidth >= pixelWidth * 0.9 && newHeight >= pixelHeight * 0.9) {
            return image;
        }

        if (log.isDebugEnabled()) { log.debug(String.format("Downscaling image from %dx%d to %dx%d (effective DPI: %.0f → target: %d, %s)",
                pixelWidth, pixelHeight, newWidth, newHeight, effectiveDpi, targetDpi,
                fromCtm ? "CTM" : "page-estimate")); }

        final var imageType = image.getType() == BufferedImage.TYPE_BYTE_GRAY
                ? BufferedImage.TYPE_BYTE_GRAY : BufferedImage.TYPE_INT_RGB;
        final var scaledImage = new BufferedImage(newWidth, newHeight, imageType);
        final var g2d = scaledImage.createGraphics();
        try {
            g2d.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g2d.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g2d.drawImage(image, 0, 0, newWidth, newHeight, null);
        } finally {
            g2d.dispose();
        }

        return scaledImage;
    }

    static BufferedImage convertToRGB(final BufferedImage image) {
        if (image.getType() == BufferedImage.TYPE_INT_RGB || !image.getColorModel().hasAlpha()) {
            return image;
        }

        // Paint the image on a white background
        final var rgbImage = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_RGB);
        final var g = rgbImage.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, image.getWidth(), image.getHeight());
        g.drawImage(image, 0, 0, null);
        g.dispose();

        return rgbImage;
    }

    /** Black up to the Otsu threshold of the image, white above: the input CCITT G4 needs. */
    static BufferedImage toBilevel(final BufferedImage image) {
        final var grey = convertToGreyscale(image).getRaster();
        final var width = image.getWidth();
        final var height = image.getHeight();
        final var histogram = new long[256];
        for (var y = 0; y < height; y++) {
            for (var x = 0; x < width; x++) {
                histogram[grey.getSample(x, y, 0)]++;
            }
        }
        final var threshold = otsuThreshold(histogram);
        final var bilevel = new BufferedImage(width, height, BufferedImage.TYPE_BYTE_BINARY);
        final var out = bilevel.getRaster();
        for (var y = 0; y < height; y++) {
            for (var x = 0; x < width; x++) {
                out.setSample(x, y, 0, grey.getSample(x, y, 0) <= threshold ? 0 : 1);
            }
        }
        return bilevel;
    }

    /**
     * Grey level that best splits ink from paper (Otsu: largest variance between the two classes),
     * so pale or dark scans keep their text where a fixed 50% would lose it or blacken the page.
     * A uniform image gives 0: only pure black stays black.
     */
    static int otsuThreshold(final long[] histogram) {
        long total = 0;
        double sum = 0;
        for (var i = 0; i < 256; i++) {
            total += histogram[i];
            sum += (double) i * histogram[i];
        }
        long below = 0;
        double sumBelow = 0;
        double bestVariance = 0;
        var best = 0;
        for (var t = 0; t < 256; t++) {
            below += histogram[t];
            sumBelow += (double) t * histogram[t];
            final var above = total - below;
            if (below == 0 || above == 0) {
                continue;
            }
            final var meanDiff = sumBelow / below - (sum - sumBelow) / above;
            final var variance = (double) below * above * meanDiff * meanDiff;
            if (variance > bestVariance) {
                bestVariance = variance;
                best = t;
            }
        }
        return best;
    }

    static BufferedImage convertToGreyscale(final BufferedImage originalImage) {
        final var greyscaleImage = new BufferedImage(
                originalImage.getWidth(),
                originalImage.getHeight(),
                BufferedImage.TYPE_BYTE_GRAY
        );

        final var g2d = greyscaleImage.createGraphics();
        g2d.drawImage(originalImage, 0, 0, null);
        g2d.dispose();

        return greyscaleImage;
    }
}
