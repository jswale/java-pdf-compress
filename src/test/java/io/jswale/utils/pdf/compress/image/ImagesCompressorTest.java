package io.jswale.utils.pdf.compress.image;

import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSInteger;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.common.PDStream;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.pdmodel.graphics.image.JPEGFactory;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("ImagesCompressor")
class ImagesCompressorTest {

    private static final COSName IM0 = COSName.getPDFName("Im0");
    private static final COSName IM1 = COSName.getPDFName("Im1");
    private static final COSName FM0 = COSName.getPDFName("Fm0");
    private static final COSName FM1 = COSName.getPDFName("Fm1");

    /** 600x600 noise: large as lossless, so JPEG always wins. */
    private static BufferedImage noise(final int type) {
        final var image = new BufferedImage(600, 600, type);
        final var random = new Random(42);
        for (var x = 0; x < 600; x++) {
            for (var y = 0; y < 600; y++) {
                image.setRGB(x, y, random.nextInt());
            }
        }
        return image;
    }

    private static PDImageXObject compressSingle(final PDDocument doc, final PDImageXObject image) throws Exception {
        final var resources = new PDResources();
        resources.put(IM0, image);
        final var compressor = new ImagesCompressor();
        compressor.compress(doc, resources, 0.3f, 150, false, false, 612, 792, null);
        compressor.compress(doc, resources, 0.3f, 150, false, false, 612, 792, null);
        assertThat(compressor.getTotalImages()).as("second pass on the same resources is served from cache").isEqualTo(1);
        return (PDImageXObject) resources.getXObject(IM0);
    }

    @Test
    @DisplayName("Image is recompressed as JPEG")
    void imageIsRecompressed() throws Exception {
        try (final var doc = new PDDocument()) {
            final var image = LosslessFactory.createFromImage(doc, noise(BufferedImage.TYPE_INT_RGB));
            final var result = compressSingle(doc, image);
            assertThat(result.getCOSObject()).isNotSameAs(image.getCOSObject());
            assertThat(result.getCOSObject().getLength()).isLessThan(image.getCOSObject().getLength());
        }
    }

    @Test
    @DisplayName("Soft mask (transparency) is kept on the recompressed image")
    void softMaskIsKept() throws Exception {
        try (final var doc = new PDDocument()) {
            final var image = LosslessFactory.createFromImage(doc, noise(BufferedImage.TYPE_INT_ARGB));
            assertThat(image.getSoftMask()).isNotNull();

            final var result = compressSingle(doc, image);

            assertThat(result.getCOSObject()).isNotSameAs(image.getCOSObject());
            assertThat(result.getCOSObject().getItem(COSName.SMASK)).isSameAs(image.getCOSObject().getItem(COSName.SMASK));
        }
    }

    @Test
    @DisplayName("Stencil mask is left untouched")
    void stencilMaskIsUntouched() throws Exception {
        try (final var doc = new PDDocument()) {
            final var image = LosslessFactory.createFromImage(doc, noise(BufferedImage.TYPE_INT_RGB));
            image.getCOSObject().setBoolean(COSName.IMAGE_MASK, true);

            assertThat(compressSingle(doc, image).getCOSObject()).isSameAs(image.getCOSObject());
        }
    }

    @Test
    @DisplayName("Bilevel mode encodes a scanned page as black and white CCITT G4")
    void bilevelUsesCcitt() throws Exception {
        try (final var doc = new PDDocument()) {
            final var scan = new BufferedImage(1240, 1754, BufferedImage.TYPE_INT_RGB);
            final var g = scan.createGraphics();
            g.setColor(java.awt.Color.WHITE);
            g.fillRect(0, 0, scan.getWidth(), scan.getHeight());
            g.setColor(java.awt.Color.BLACK);
            g.setFont(new java.awt.Font(java.awt.Font.SERIF, java.awt.Font.PLAIN, 24));
            for (var line = 1; line < 60; line++) {
                g.drawString("Invoice line " + line + " - quantity 12 - amount 345.67 EUR", 100, 28 * line);
            }
            g.dispose();
            final var image = JPEGFactory.createFromImage(doc, scan, 0.9f);
            final var resources = new PDResources();
            resources.put(IM0, image);

            new ImagesCompressor().compress(doc, resources, 0.3f, 150, true, true, 612, 792, null);

            final var result = (PDImageXObject) resources.getXObject(IM0);
            assertThat(result.getCOSObject().getCOSName(COSName.FILTER)).isEqualTo(COSName.CCITTFAX_DECODE);
            assertThat(result.getBitsPerComponent()).isEqualTo(1);
            assertThat(result.getCOSObject().getLength()).isLessThan(image.getCOSObject().getLength());
        }
    }

    @Test
    @DisplayName("Images inside a form XObject are recompressed, the form once even if shared")
    void formXObjectRecursion() throws Exception {
        try (final var doc = new PDDocument()) {
            final var image = LosslessFactory.createFromImage(doc, noise(BufferedImage.TYPE_INT_RGB));
            final var form = new PDFormXObject(new PDStream(doc));
            form.setResources(new PDResources());
            form.getResources().put(IM0, image);
            final var resources = new PDResources();
            resources.put(FM0, form);
            resources.put(FM1, form);

            final var compressor = new ImagesCompressor();
            compressor.compress(doc, resources, 0.3f, 150, false, false, 612, 792, null);

            assertThat(compressor.getTotalImages()).isEqualTo(1);
            assertThat(form.getResources().getXObject(IM0).getCOSObject()).isNotSameAs(image.getCOSObject());
            assertThat(compressor.getOriginalSizeSum()).isGreaterThan(compressor.getCompressedSizeSum());
        }
    }

    @Test
    @DisplayName("The same image under two names is compressed once, the second from cache")
    void sameImageTwiceUsesCache() throws Exception {
        try (final var doc = new PDDocument()) {
            final var image = LosslessFactory.createFromImage(doc, noise(BufferedImage.TYPE_INT_RGB));
            final var resources = new PDResources();
            resources.put(IM0, image);
            resources.put(IM1, image);

            final var compressor = new ImagesCompressor();
            compressor.compress(doc, resources, 0.3f, 150, false, false, 612, 792, null);

            assertThat(compressor.getTotalImages()).isEqualTo(1);
            assertThat(compressor.getCachedImages()).isEqualTo(1);
            assertThat(resources.getXObject(IM0).getCOSObject()).isSameAs(resources.getXObject(IM1).getCOSObject());
        }
    }

    @Test
    @DisplayName("A colour-key masked image is left untouched")
    void colourKeyMaskIsUntouched() throws Exception {
        try (final var doc = new PDDocument()) {
            final var image = LosslessFactory.createFromImage(doc, noise(BufferedImage.TYPE_INT_RGB));
            final var mask = new COSArray();
            mask.add(COSInteger.ZERO);
            mask.add(COSInteger.ONE);
            image.getCOSObject().setItem(COSName.MASK, mask);

            assertThat(compressSingle(doc, image).getCOSObject()).isSameAs(image.getCOSObject());
        }
    }

    @Test
    @DisplayName("An image that would not get smaller is kept")
    void notSmallerIsKept() throws Exception {
        try (final var doc = new PDDocument()) {
            // A flat image is a few bytes as Flate: any JPEG header is larger.
            final var flat = new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB);
            final var image = LosslessFactory.createFromImage(doc, flat);
            final var resources = new PDResources();
            resources.put(IM0, image);

            final var compressor = new ImagesCompressor();
            compressor.compress(doc, resources, 0.95f, 150, false, false, 612, 792, null);

            assertThat(resources.getXObject(IM0).getCOSObject()).isSameAs(image.getCOSObject());
            assertThat(compressor.getCompressedSizeSum()).isZero();
        }
    }

    @Test
    @DisplayName("Greyscale mode compresses, and a precomputed DPI drives the downscale")
    void greyscaleWithPrecomputedDpi() throws Exception {
        try (final var doc = new PDDocument()) {
            final var image = LosslessFactory.createFromImage(doc, noise(BufferedImage.TYPE_INT_RGB));
            final var resources = new PDResources();
            resources.put(IM0, image);

            new ImagesCompressor().compress(doc, resources, 0.3f, 150, true, false, 0, 0,
                    Map.of(image.getCOSObject(), 600f));

            final var result = (PDImageXObject) resources.getXObject(IM0);
            assertThat(result.getWidth()).isEqualTo(150);
            assertThat(result.getColorSpace().getNumberOfComponents()).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("Effective DPI: precomputed value first, else full-page estimate, else unknown")
    void effectiveDpi() {
        assertThat(ImagesCompressor.effectiveDpi(600, 600, 42f, 612, 792)).isEqualTo(42);
        assertThat(ImagesCompressor.effectiveDpi(1224, 792, null, 612, 792)).isEqualTo(144);
        assertThat(ImagesCompressor.effectiveDpi(600, 600, null, 0, 792)).isZero();
        assertThat(ImagesCompressor.effectiveDpi(600, 600, null, 612, 0)).isZero();
    }
}
