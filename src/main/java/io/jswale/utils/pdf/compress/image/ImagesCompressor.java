package io.jswale.utils.pdf.compress.image;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


import io.jswale.utils.pdf.compress.Limits;
import io.jswale.utils.pdf.compress.content.PageContent;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.graphics.PDXObject;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.pdmodel.graphics.image.CCITTFactory;
import org.apache.pdfbox.pdmodel.graphics.image.JPEGFactory;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class ImagesCompressor {

    private static final Logger log = LoggerFactory.getLogger(ImagesCompressor.class);

    // Source image stream → replacement (or itself when not worth it). Keyed by identity:
    // StreamDeduplicator already made identical images share one COSStream. The replacement is
    // also mapped to itself, so a resources dictionary shared by several pages is not compressed twice.
    private final Map<COSStream, PDImageXObject> imageCache = new IdentityHashMap<>();
    // Visited guard for Form XObjects: shared forms must only be processed once.
    private final Set<COSStream> visitedFormXObjects = Collections.newSetFromMap(new IdentityHashMap<>());

    // Track compression stats
    private int totalImages = 0;
    private int cachedImages = 0;
    private long originalSizeSum = 0;
    private long compressedSizeSum = 0;

    public void compress(final PDDocument document, final PDResources resources, final float compressionQuality, final int targetDpi, final boolean convertToGreyscale, final boolean bilevel, final float pageWidthPt, final float pageHeightPt, final Map<COSStream, Float> effectiveDpiMap) throws IOException {
        compress(document, resources, compressionQuality, targetDpi, convertToGreyscale, bilevel, pageWidthPt, pageHeightPt, effectiveDpiMap, 0);
    }

    private void compress(final PDDocument document, final PDResources resources, final float compressionQuality, final int targetDpi, final boolean convertToGreyscale, final boolean bilevel, final float pageWidthPt, final float pageHeightPt, final Map<COSStream, Float> effectiveDpiMap, final int depth) throws IOException {
        if (resources == null || depth > Limits.MAX_DEPTH) {
            return;
        }
        final var names = new ArrayList<COSName>();
        resources.getXObjectNames().forEach(names::add);
        for (final var name : names) {
            final PDXObject xobject;
            try {
                xobject = resources.getXObject(name);
            } catch (Exception e) {
                log.warn("Error getting XObject: {}", e.getMessage());
                continue;
            }

            // Recurse into Form XObjects (stamps, annotations, etc.)
            if (xobject instanceof PDFormXObject formXObject) {
                if (formXObject.getResources() != null && visitedFormXObjects.add(formXObject.getCOSObject())) {
                    compress(document, formXObject.getResources(), compressionQuality, targetDpi, convertToGreyscale, bilevel, pageWidthPt, pageHeightPt, effectiveDpiMap, depth + 1);
                }
                continue;
            }

            if (!(xobject instanceof final PDImageXObject imageXObject)) {
                continue;
            }

            final var dict = imageXObject.getCOSObject();
            final var cached = imageCache.get(dict);
            if (cached != null) {
                if (log.isTraceEnabled()) { log.trace("Image " + name + " already processed, getting from cache"); }
                resources.put(name, cached);
                cachedImages++;
                continue;
            }
            totalImages++;

            // A stencil mask is a shape, and a colour-key /Mask matches exact colours: JPEG breaks both.
            // PDFBox decodes the whole image in memory: one larger than the limit is left as is.
            if (imageXObject.isStencil() || dict.getDictionaryObject(COSName.MASK) != null
                    || (long) imageXObject.getWidth() * imageXObject.getHeight() > Limits.MAX_IMAGE_PIXELS
                    || !decodable(imageXObject)) {
                imageCache.put(dict, imageXObject);
                continue;
            }

            final var originalSize = dict.getLength();
            try {
                final var precomputedDpi = effectiveDpiMap != null ? effectiveDpiMap.get(dict) : null;
                final var effectiveDpi = effectiveDpi(imageXObject.getWidth(), imageXObject.getHeight(), precomputedDpi, pageWidthPt, pageHeightPt);
                if (!bilevel && alreadyCompressed(imageXObject, effectiveDpi, targetDpi, convertToGreyscale, compressionQuality)) {
                    imageCache.put(dict, imageXObject);
                    continue;
                }

                // Decode without the soft mask (kept as is below) and, for images far above the
                // target, at a reduced resolution: a 600 DPI A4 scan no longer needs ~100 MB of heap.
                // Subsample to at least twice the target so the bicubic downscale still sets the quality.
                final var subsampling = effectiveDpi > 0 ? Math.max(1, (int) (effectiveDpi / (2.0 * targetDpi))) : 1;
                final var decoded = imageXObject.getOpaqueImage(null, subsampling);

                var rgbImage = ImageTransforms.convertToRGB(decoded);
                rgbImage = ImageTransforms.downscaleIfNeeded(rgbImage, targetDpi, effectiveDpi / subsampling, precomputedDpi != null);

                var compressedImage = bilevel
                        ? CCITTFactory.createFromImage(document, ImageTransforms.toBilevel(rgbImage))
                        : getCompressedImage(document, compressionQuality, convertToGreyscale, rgbImage);
                if (!bilevel && compressedImage.getCOSObject().getLength() >= originalSize && convertToGreyscale) {
                    // JPEG didn't win; small images (logos, icons) compressed as FlateDecode often beat JPEG.
                    compressedImage = LosslessFactory.createFromImage(document, ImageTransforms.convertToGreyscale(rgbImage));
                }
                final var compressedSize = compressedImage.getCOSObject().getLength();

                if (compressedSize < originalSize) {
                    // The soft mask may have a different resolution than its image (PDF 32000 §11.6.5.3)
                    compressedImage.getCOSObject().setItem(COSName.SMASK, dict.getItem(COSName.SMASK));
                    finalizeCompressed(resources, name, dict, compressedImage, compressedSize, originalSize);
                } else {
                    imageCache.put(dict, imageXObject);
                    if (log.isTraceEnabled()) { log.trace("Skip image - Compression would increase file size"); }
                }
            } catch (Exception e) {
                imageCache.put(dict, imageXObject);
                log.error("Failed to compress image {}: {}", totalImages, e.getMessage(), e);
            }
        }
    }

    private void finalizeCompressed(final PDResources resources, final COSName name, final COSStream source, final PDImageXObject compressedImage, final long compressedSize, final long originalSize) {
        resources.put(name, compressedImage);
        imageCache.put(source, compressedImage);
        imageCache.put(compressedImage.getCOSObject(), compressedImage);

        compressedSizeSum += compressedSize;
        originalSizeSum += originalSize;

        if (log.isTraceEnabled()) {
            log.trace("Output filter: {}", compressedImage.getCOSObject().getItem(COSName.FILTER));
        }
        if (log.isDebugEnabled()) { log.debug(String.format("Image %s compressed from %d bytes to %d bytes (%.2f%% reduction)",
                name.getName(),
                originalSize,
                compressedSize,
                (1 - (compressedSize / (double) originalSize)) * 100)); }
    }

    private PDImageXObject getCompressedImage(final PDDocument document, final float compressionQuality, final boolean convertToGreyscale, final BufferedImage rgbImage) throws IOException {
        final var processedImage = convertToGreyscale ? ImageTransforms.convertToGreyscale(rgbImage) : rgbImage;
        try {
            return JPEGFactory.createFromByteArray(document, ImageTransforms.encodeJpeg(processedImage, compressionQuality));
        } catch (Exception e) {
            if (log.isTraceEnabled()) { log.trace("JPEG compression failed, using lossless: " + e.getMessage()); }
            return LosslessFactory.createFromImage(document, processedImage);
        }
    }


    /**
     * Whether PDFBox decodes the image within {@link Limits#MAX_IMAGE_PIXELS}: it decodes the whole stream
     * whatever /Width and /Height say, so 1 MB of FlateDecode data can expand to 1 GB, and a JPEG header
     * can declare 4 billion pixels. The other filters are decoded once here, into nothing, to measure them.
     */
    static boolean decodable(final PDImageXObject image) {
        final var stream = image.getCOSObject();
        try {
            final var filters = image.getStream().getFilters();
            if (filters.contains(COSName.JPX_DECODE) || filters.contains(COSName.JBIG2_DECODE)) {
                return false; // already compact, and decoded by plug-ins this check cannot bound
            }
            final var last = filters.isEmpty() ? null : filters.get(filters.size() - 1);
            if (COSName.DCT_DECODE.equals(last)) {
                return filters.size() == 1 && jpegPixels(stream) <= Limits.MAX_IMAGE_PIXELS;
            }
            if (COSName.CCITTFAX_DECODE.equals(last)) {
                return filters.size() == 1 && ccittPixels(stream, image.getHeight()) <= Limits.MAX_IMAGE_PIXELS;
            }
            final var rowBytes = ((long) image.getWidth() * image.getColorSpace().getNumberOfComponents() * image.getBitsPerComponent() + 7) / 8;
            // Twice the size needed: some producers pad the data.
            PageContent.decode(stream, 2 * rowBytes * image.getHeight() + 1024, OutputStream.nullOutputStream());
            return true;
        } catch (final IOException | RuntimeException e) {
            if (log.isTraceEnabled()) { log.trace("Image left as is: " + e.getMessage()); }
            return false;
        }
    }

    /**
     * A JPEG already at the target quality or below, that needs neither downscaling nor greyscale:
     * encoding it again would only lose quality, on every run over the same file.
     */
    static boolean alreadyCompressed(final PDImageXObject image, final double effectiveDpi, final int targetDpi,
                                     final boolean greyscale, final float quality) throws IOException {
        if (!List.of(COSName.DCT_DECODE).equals(image.getStream().getFilters())
                || effectiveDpi * 0.9 > targetDpi
                || greyscale && image.getColorSpace().getNumberOfComponents() > 1) {
            return false;
        }
        try (final var in = image.getCOSObject().createRawInputStream()) {
            final var estimated = jpegQuality(in.readNBytes(1 << 16));
            return estimated > 0 && estimated <= Math.round(quality * 100) + 5;
        }
    }

    // IJG standard luminance quantisation table (JPEG standard, annex K): quality 50.
    private static final int LUMINANCE_SUM = java.util.stream.IntStream.of(
            16, 11, 10, 16, 24, 40, 51, 61, 12, 12, 14, 19, 26, 58, 60, 55, 14, 13, 16, 24, 40, 57, 69, 56,
            14, 17, 22, 29, 51, 87, 80, 62, 18, 22, 37, 56, 68, 109, 103, 77, 24, 35, 55, 64, 81, 104, 113, 92,
            49, 64, 78, 87, 103, 121, 120, 101, 72, 92, 95, 98, 112, 100, 103, 99).sum();

    /**
     * IJG quality (1 to 100) a JPEG was encoded with, from the scale of its luminance table against the
     * standard one; -1 when no table is found in {@code header}.
     */
    static int jpegQuality(final byte[] header) {
        var i = 2; // after SOI
        while (i + 4 <= header.length && (header[i] & 0xFF) == 0xFF) {
            final var marker = header[i + 1] & 0xFF;
            final var length = (header[i + 2] & 0xFF) << 8 | header[i + 3] & 0xFF;
            if (marker == 0xDA) {
                return -1; // image data: no luminance table before it
            }
            if (marker == 0xDB) {
                for (var p = i + 4; p < i + 2 + length && p < header.length; ) {
                    final var wide = (header[p] & 0xF0) != 0;
                    final var size = wide ? 128 : 64;
                    if (p + 1 + size > header.length) {
                        return -1;
                    }
                    if ((header[p] & 0x0F) == 0) {
                        long sum = 0;
                        for (var k = 0; k < 64; k++) {
                            sum += wide ? (header[p + 1 + 2 * k] & 0xFF) << 8 | header[p + 2 + 2 * k] & 0xFF : header[p + 1 + k] & 0xFF;
                        }
                        final var scale = sum * 100.0 / LUMINANCE_SUM;
                        return (int) Math.max(1, Math.min(100, Math.round(scale <= 100 ? (200 - scale) / 2 : 5000 / scale)));
                    }
                    p += 1 + size;
                }
            }
            i += 2 + length;
        }
        return -1;
    }

    /** Pixels the JPEG header declares, read without decoding the image. */
    private static long jpegPixels(final COSStream stream) throws IOException {
        try (final var in = stream.createRawInputStream(); final var iis = ImageIO.createImageInputStream(in)) {
            final var readers = ImageIO.getImageReaders(iis);
            if (!readers.hasNext()) {
                throw new IOException("Not a JPEG");
            }
            final var reader = readers.next();
            try {
                reader.setInput(iis);
                return (long) reader.getWidth(0) * reader.getHeight(0);
            } finally {
                reader.dispose();
            }
        }
    }

    /** Pixels PDFBox allocates for a CCITT image: /Columns of the parameters by the rows. */
    private static long ccittPixels(final COSStream stream, final int height) {
        var parms = stream.getDictionaryObject(COSName.DECODE_PARMS, COSName.DP);
        if (parms instanceof final COSArray array) {
            parms = array.getObject(0);
        }
        final var dict = parms instanceof final COSDictionary d ? d : new COSDictionary();
        return (long) dict.getInt(COSName.COLUMNS, 1728) * Math.max(dict.getInt(COSName.ROWS, 0), height);
    }

    /**
     * DPI the image is rendered at, 0 when unknown. Without the CTM-derived value, assume the
     * image spans the full page: real images are smaller, so the actual DPI is higher (conservative).
     */
    static double effectiveDpi(final int pixelWidth, final int pixelHeight, final Float precomputedEffectiveDpi, final float pageWidthPt, final float pageHeightPt) {
        if (precomputedEffectiveDpi != null) {
            return precomputedEffectiveDpi;
        }
        if (pageWidthPt > 0 && pageHeightPt > 0) {
            return Math.max(pixelWidth / (pageWidthPt / 72.0), pixelHeight / (pageHeightPt / 72.0));
        }
        return 0;
    }


    public int getTotalImages() {
        return totalImages;
    }

    public int getCachedImages() {
        return cachedImages;
    }

    public long getOriginalSizeSum() {
        return originalSizeSum;
    }

    public long getCompressedSizeSum() {
        return compressedSizeSum;
    }
}
