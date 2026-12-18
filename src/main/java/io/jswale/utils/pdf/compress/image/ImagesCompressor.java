package io.jswale.utils.pdf.compress.image;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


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

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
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
                    compress(document, formXObject.getResources(), compressionQuality, targetDpi, convertToGreyscale, bilevel, pageWidthPt, pageHeightPt, effectiveDpiMap);
                }
                continue;
            }

            if (!(xobject instanceof final PDImageXObject imageXObject)) {
                continue;
            }

            final var dict = imageXObject.getCOSObject();
            final var cached = imageCache.get(dict);
            if (cached != null) {
                log.atTrace().log(() -> "Image " + name + " already processed, getting from cache");
                resources.put(name, cached);
                cachedImages++;
                continue;
            }
            totalImages++;

            // A stencil mask is a shape, and a colour-key /Mask matches exact colours: JPEG breaks both.
            if (imageXObject.isStencil() || dict.getDictionaryObject(COSName.MASK) != null) {
                imageCache.put(dict, imageXObject);
                continue;
            }

            final var originalSize = dict.getLength();
            try {
                final var precomputedDpi = effectiveDpiMap != null ? effectiveDpiMap.get(dict) : null;
                final var effectiveDpi = effectiveDpi(imageXObject.getWidth(), imageXObject.getHeight(), precomputedDpi, pageWidthPt, pageHeightPt);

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
                    log.atTrace().log(() -> "Skip image - Compression would increase file size");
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
        log.atDebug().log(() -> String.format("Image %s compressed from %d bytes to %d bytes (%.2f%% reduction)",
                name.getName(),
                originalSize,
                compressedSize,
                (1 - (compressedSize / (double) originalSize)) * 100));
    }

    private PDImageXObject getCompressedImage(final PDDocument document, final float compressionQuality, final boolean convertToGreyscale, final BufferedImage rgbImage) throws IOException {
        final var processedImage = convertToGreyscale ? ImageTransforms.convertToGreyscale(rgbImage) : rgbImage;
        try {
            return JPEGFactory.createFromByteArray(document, ImageTransforms.encodeJpeg(processedImage, compressionQuality));
        } catch (Exception e) {
            log.atTrace().log(() -> "JPEG compression failed, using lossless: " + e.getMessage());
            return LosslessFactory.createFromImage(document, processedImage);
        }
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
