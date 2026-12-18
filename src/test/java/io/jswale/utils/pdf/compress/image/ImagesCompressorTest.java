package io.jswale.utils.pdf.compress.image;

import java.util.List;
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

    @Test
    @DisplayName("An image declared larger than the pixel limit is left as is, not decoded")
    void hugeImageNotDecoded() throws Exception {
        try (final var doc = new PDDocument()) {
            final var stream = doc.getDocument().createCOSStream();
            // A valid white 8000x6500 image: 52 MB decoded, a few KB compressed. Below the limit it would be recompressed.
            try (final var out = stream.createOutputStream(COSName.FLATE_DECODE)) {
                final var row = new byte[8_000];
                java.util.Arrays.fill(row, (byte) 0xFF);
                for (var y = 0; y < 6_500; y++) {
                    out.write(row);
                }
            }
            stream.setItem(COSName.TYPE, COSName.XOBJECT);
            stream.setItem(COSName.SUBTYPE, COSName.IMAGE);
            stream.setInt(COSName.WIDTH, 8_000);
            stream.setInt(COSName.HEIGHT, 6_500);
            stream.setInt(COSName.BITS_PER_COMPONENT, 8);
            stream.setItem(COSName.COLORSPACE, COSName.DEVICEGRAY);
            assertThat(8_000L * 6_500).isGreaterThan(io.jswale.utils.pdf.compress.Limits.MAX_IMAGE_PIXELS);
            final var resources = new PDResources();
            resources.getCOSObject().setItem(COSName.XOBJECT, new org.apache.pdfbox.cos.COSDictionary());
            resources.getCOSObject().getCOSDictionary(COSName.XOBJECT).setItem(IM0, stream);

            new ImagesCompressor().compress(doc, resources, 0.3f, 150, true, false, 612, 792, null);

            assertThat(resources.getCOSObject().getCOSDictionary(COSName.XOBJECT).getDictionaryObject(IM0)).isSameAs(stream);
        }
    }

    private static PDImageXObject greyImage(final PDDocument doc, final int width, final int height, final byte[] data, final COSName filter) throws Exception {
        final var stream = doc.getDocument().createCOSStream();
        try (final var out = filter != null ? stream.createOutputStream(filter) : stream.createRawOutputStream()) {
            out.write(data);
        }
        stream.setItem(COSName.TYPE, COSName.XOBJECT);
        stream.setItem(COSName.SUBTYPE, COSName.IMAGE);
        stream.setInt(COSName.WIDTH, width);
        stream.setInt(COSName.HEIGHT, height);
        stream.setInt(COSName.BITS_PER_COMPONENT, 8);
        stream.setItem(COSName.COLORSPACE, COSName.DEVICEGRAY);
        return new PDImageXObject(new org.apache.pdfbox.pdmodel.common.PDStream(stream), null);
    }

    @Test
    @DisplayName("An image whose data decodes far beyond its declared size is not handed to PDFBox")
    void flateBombNotDecodable() throws Exception {
        try (final var doc = new PDDocument()) {
            assertThat(ImagesCompressor.decodable(greyImage(doc, 100, 100, new byte[100 * 100], COSName.FLATE_DECODE))).isTrue();
            assertThat(ImagesCompressor.decodable(greyImage(doc, 100, 100, new byte[1 << 20], COSName.FLATE_DECODE))).isFalse();
        }
    }

    @Test
    @DisplayName("A JPEG whose header declares more pixels than the limit is not decoded")
    void jpegHeaderChecked() throws Exception {
        final var out = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new BufferedImage(16, 16, BufferedImage.TYPE_BYTE_GRAY), "jpeg", out);
        final var jpeg = out.toByteArray();
        try (final var doc = new PDDocument()) {
            final var small = greyImage(doc, 16, 16, jpeg, null);
            small.getCOSObject().setItem(COSName.FILTER, COSName.DCT_DECODE);
            assertThat(ImagesCompressor.decodable(small)).isTrue();

            // SOF0 marker: FF C0, length (2 bytes), precision (1 byte), then height and width.
            for (var i = 0; i < jpeg.length - 1; i++) {
                if ((jpeg[i] & 0xFF) == 0xFF && (jpeg[i + 1] & 0xFF) == 0xC0) {
                    jpeg[i + 5] = jpeg[i + 6] = jpeg[i + 7] = jpeg[i + 8] = (byte) 0xFF; // 65535 x 65535
                    break;
                }
            }
            final var huge = greyImage(doc, 16, 16, jpeg, null);
            huge.getCOSObject().setItem(COSName.FILTER, COSName.DCT_DECODE);
            assertThat(ImagesCompressor.decodable(huge)).isFalse();
        }
    }

    @Test
    @DisplayName("CCITT columns, JPEG 2000 and JBIG2 images are not decoded")
    void otherCodecsChecked() throws Exception {
        try (final var doc = new PDDocument()) {
            final var ccitt = greyImage(doc, 16, 16, new byte[8], null);
            ccitt.getCOSObject().setItem(COSName.FILTER, COSName.CCITTFAX_DECODE);
            final var parms = new org.apache.pdfbox.cos.COSDictionary();
            parms.setInt(COSName.COLUMNS, 16);
            ccitt.getCOSObject().setItem(COSName.DECODE_PARMS, parms);
            assertThat(ImagesCompressor.decodable(ccitt)).isTrue();
            parms.setInt(COSName.COLUMNS, Integer.MAX_VALUE);
            assertThat(ImagesCompressor.decodable(ccitt)).isFalse();

            for (final var filter : List.of(COSName.JPX_DECODE, COSName.JBIG2_DECODE)) {
                final var image = greyImage(doc, 16, 16, new byte[8], null);
                image.getCOSObject().setItem(COSName.FILTER, filter);
                assertThat(ImagesCompressor.decodable(image)).as(filter.getName()).isFalse();
            }
        }
    }

    private static byte[] jpeg(final BufferedImage image, final float quality) throws Exception {
        final var out = new java.io.ByteArrayOutputStream();
        final var writer = javax.imageio.ImageIO.getImageWritersByFormatName("jpeg").next();
        final var params = writer.getDefaultWriteParam();
        params.setCompressionMode(javax.imageio.ImageWriteParam.MODE_EXPLICIT);
        params.setCompressionQuality(quality);
        try (final var ios = javax.imageio.ImageIO.createImageOutputStream(out)) {
            writer.setOutput(ios);
            writer.write(null, new javax.imageio.IIOImage(image, null, null), params);
        }
        writer.dispose();
        return out.toByteArray();
    }

    @Test
    @DisplayName("The JPEG quality is read back from the quantisation table")
    void jpegQualityEstimated() throws Exception {
        // Below ~15 the table saturates at 255 and the estimate reads a bit high: still far below the target.
        assertThat(ImagesCompressor.jpegQuality(jpeg(noise(BufferedImage.TYPE_INT_RGB), 0.1f))).isBetween(8, 20);
        for (final var quality : new int[]{30, 50, 75, 90}) {
            assertThat(ImagesCompressor.jpegQuality(jpeg(noise(BufferedImage.TYPE_INT_RGB), quality / 100f)))
                    .as("quality %d", quality).isBetween(quality - 2, quality + 2);
        }
        assertThat(ImagesCompressor.jpegQuality(new byte[]{(byte) 0xFF, (byte) 0xD8})).isEqualTo(-1);
    }

    @Test
    @DisplayName("A JPEG already at the target quality and resolution is kept: encoding it again only loses quality")
    void compressedJpegKept() throws Exception {
        try (final var doc = new PDDocument()) {
            final var low = JPEGFactory.createFromByteArray(doc, jpeg(noise(BufferedImage.TYPE_INT_RGB), 0.3f));
            assertThat(compressSingleKept(doc, low)).isSameAs(low.getCOSObject());
            final var high = JPEGFactory.createFromByteArray(doc, jpeg(noise(BufferedImage.TYPE_INT_RGB), 0.9f));
            assertThat(compressSingleKept(doc, high)).isNotSameAs(high.getCOSObject());
        }
    }

    private static Object compressSingleKept(final PDDocument doc, final PDImageXObject image) throws Exception {
        final var resources = new PDResources();
        resources.put(IM0, image);
        // drawn at 72 DPI: no downscale
        new ImagesCompressor().compress(doc, resources, 0.3f, 150, false, false, 600, 600, null);
        return resources.getCOSObject().getCOSDictionary(COSName.XOBJECT).getDictionaryObject(IM0);
    }
}
