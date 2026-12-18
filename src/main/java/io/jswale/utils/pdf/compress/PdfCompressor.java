package io.jswale.utils.pdf.compress;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.RandomAccessReadMemoryMappedFile;
import io.jswale.utils.pdf.compress.content.PageContentMerger;
import io.jswale.utils.pdf.compress.font.FontSubstitutor;
import io.jswale.utils.pdf.compress.font.FontTableStripper;
import io.jswale.utils.pdf.compress.image.ImageDpiAnalyzer;
import io.jswale.utils.pdf.compress.image.ImagesCompressor;
import io.jswale.utils.pdf.compress.resource.StreamDeduplicator;
import io.jswale.utils.pdf.compress.resource.UnusedResourceCleaner;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdfwriter.compress.CompressParameters;
import org.apache.pdfbox.pdmodel.PDDocumentInformation;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;


/**
 * Compresses a PDF file without rasterising it: the pipeline steps are described in the README.
 *
 * <pre>{@code
 * Map<Object, Object> summary = new PdfCompressor(source).destination(target).compress();
 * }</pre>
 */
public class PdfCompressor {

    private static final Logger log = LoggerFactory.getLogger(PdfCompressor.class);

    public static final float DEFAULT_IMAGE_COMPRESSION_QUALITY = 0.3f;
    public static final int DEFAULT_IMAGE_TARGET_DPI = 150;
    public static final boolean DEFAULT_SILENT_MODE = false;
    public static final boolean DEFAULT_COMPRESS_IMAGE = true;
    public static final boolean DEFAULT_GREYSCALE_MODE = true;
    public static final boolean DEFAULT_BILEVEL_MODE = false;
    public static final boolean DEFAULT_COMPRESS_FONTS = true;
    public static final boolean DEFAULT_REMOVE_ANNOTATIONS = false;

    private final File source;

    private float imageCompressionQuality = DEFAULT_IMAGE_COMPRESSION_QUALITY;
    private int imageTargetDpi = DEFAULT_IMAGE_TARGET_DPI;
    private boolean silent = DEFAULT_SILENT_MODE;
    private File destination;
    private Long threshold;
    private boolean compressImages = DEFAULT_COMPRESS_IMAGE;
    private boolean imageToGreyscale = DEFAULT_GREYSCALE_MODE;
    // Scanned documents: images become black and white, encoded as CCITT G4 (grey areas and photos are lost).
    private boolean imageToBilevel = DEFAULT_BILEVEL_MODE;
    private boolean compressFonts = DEFAULT_COMPRESS_FONTS;
    private boolean removeAnnotations = DEFAULT_REMOVE_ANNOTATIONS;
    private boolean removeMetadata = true;

    private record PipelineStats(int pageCount, int substitutedFonts, int deduplicatedStreams, int imageCount,
                                 long imageSizeOriginal, long imageSizeCompressed) {
    }

    /** @param source the PDF to compress; it is also the destination unless {@link #destination(File)} is set */
    public PdfCompressor(final File source) {
        this.source = source;
    }
    public PdfCompressor imageCompressionQuality(final float imageCompressionQuality) {
        this.imageCompressionQuality = imageCompressionQuality;
        return this;
    }

    public PdfCompressor imageTargetDpi(final int imageTargetDpi) {
        this.imageTargetDpi = imageTargetDpi;
        return this;
    }

    public PdfCompressor silent(final boolean silent) {
        this.silent = silent;
        return this;
    }

    public PdfCompressor destination(final File destination) {
        this.destination = destination;
        return this;
    }

    public PdfCompressor threshold(final Long threshold) {
        this.threshold = threshold;
        return this;
    }

    public PdfCompressor compressImages(final boolean compressImages) {
        this.compressImages = compressImages;
        return this;
    }

    public PdfCompressor imageToGreyscale(final boolean imageToGreyscale) {
        this.imageToGreyscale = imageToGreyscale;
        return this;
    }

    public PdfCompressor imageToBilevel(final boolean imageToBilevel) {
        this.imageToBilevel = imageToBilevel;
        return this;
    }

    public PdfCompressor compressFonts(final boolean compressFonts) {
        this.compressFonts = compressFonts;
        return this;
    }

    public PdfCompressor removeAnnotations(final boolean removeAnnotations) {
        this.removeAnnotations = removeAnnotations;
        return this;
    }

    public PdfCompressor removeMetadata(final boolean removeMetadata) {
        this.removeMetadata = removeMetadata;
        return this;
    }

    public Map<Object, Object> compress() throws PdfCompressionException {
        final var startInstant = Instant.now();
        log.atDebug().log(() -> "Compressing PDF: " + source.getAbsolutePath());

        File output = null;
        try {
            output = createTempFile();

            final var stats = compressPdfBox(source, output);

            final var originalSize = source.length();
            final var compressedSize = output.length();
            final var compressed = finalize(compressedSize, originalSize, output);

            final var summary = getSummary(startInstant, originalSize, compressed, compressedSize, stats);
            printSummary(summary);

            return summary;
        } catch (final PdfCompressionException e) {
            deleteQuietly(output);
            throw e;
        } catch (final Exception e) {
            deleteQuietly(output);
            log.error("Error compressing pdf: {}", e.getMessage(), e);
            throw new PdfCompressionException(e);
        }
    }

    private PipelineStats compressPdfBox(final File input, final File output) throws IOException {
        try (final var raFile = new RandomAccessReadMemoryMappedFile(input);
             final var sourceDoc = Loader.loadPDF(raFile)) {
            sourceDoc.setAllSecurityToBeRemoved(true);

            final var pageCount = sourceDoc.getNumberOfPages();

            // Step 1: Replace embedded fonts with standard PDF fonts (Helvetica, Times, Courier).
            // Eliminates per-page TrueType subsets — the main source of file bloat.
            var substitutedFonts = 0;
            if (compressFonts) {
                final var fontSubstitutor = new FontSubstitutor();
                fontSubstitutor.substitute(sourceDoc);
                substitutedFonts = fontSubstitutor.getSubstitutedFonts();
                log.debug("Font substitution: {} fonts replaced", substitutedFonts);

                final var fontTableStripper = new FontTableStripper();
                final var strippedFonts = fontTableStripper.strip(sourceDoc);
                log.debug("Font tables: {} embedded TrueType fonts stripped ({} saved)",
                    strippedFonts, displaySize(fontTableStripper.getSavedBytes()));
            }

            // Step 2: Remove annotations (comments, highlights, form fields) from each page.
            if (removeAnnotations) {
                for (final var page : sourceDoc.getPages()) {
                    page.setAnnotations(java.util.List.of());
                }
                log.atDebug().log(() -> "Annotations removed");
            }

            // Step 3: Pre-deduplication — redirect pages to shared COSStream objects.
            // This lets ImagesCompressor skip re-decoding/re-compressing the same image N times
            // via its image cache.
            // Runs whatever compressImages says: it also shares the embedded font files.
            final var deduplicator = new StreamDeduplicator();
            for (final var page : sourceDoc.getPages()) {
                deduplicator.deduplicateResources(page.getResources());
            }
            final var deduplicatedStreams = deduplicator.getDeduplicatedStreams();
            log.debug("Stream deduplication: {} duplicates removed ({} saved)",
                deduplicatedStreams, displaySize(deduplicator.getSavedBytes()));

            var imageCount = 0;
            var imageSizeOriginal = 0L;
            var imageSizeCompressed = 0L;
            if (compressImages) {
                // Step 3b: Analyse effective DPI per image stream from the content stream CTM.
                // After pre-deduplication, pages share the same COSStream objects, so the
                // analyser keys match what ImagesCompressor will see.
                final var dpiAnalyzer = new ImageDpiAnalyzer();
                for (final var page : sourceDoc.getPages()) {
                    dpiAnalyzer.analyzePage(page);
                }
                final var imageDpiMap = dpiAnalyzer.getMinEffectiveDpiMap();
                log.debug("Image DPI analysis: {} unique image streams analysed", imageDpiMap.size());

                // Step 3c: Recompress images as JPEG with quality/DPI/greyscale settings.
                // ImagesCompressor caches by stream identity, so deduplicated images are only recompressed once.
                final var imagesCompressor = new ImagesCompressor();
                for (final var page : sourceDoc.getPages()) {
                    final var box = page.getMediaBox();
                    final var pageWidth = box != null ? box.getWidth() : 0f;
                    final var pageHeight = box != null ? box.getHeight() : 0f;
                    imagesCompressor.compress(sourceDoc, page.getResources(), imageCompressionQuality, imageTargetDpi, imageToGreyscale, imageToBilevel, pageWidth, pageHeight, imageDpiMap);
                }
                imageCount = imagesCompressor.getTotalImages();
                imageSizeOriginal = imagesCompressor.getOriginalSizeSum();
                imageSizeCompressed = imagesCompressor.getCompressedSizeSum();
                log.debug("Image recompression: {} images processed, {} → {}",
                    imageCount,
                    displaySize(imageSizeOriginal),
                    displaySize(imageSizeCompressed));
            }

            // Step 4: Remove resources declared in the page dict but never referenced
            // in the content stream (fonts, XObjects, ExtGState, etc.).
            final var cleaner = new UnusedResourceCleaner();
            cleaner.cleanPages(sourceDoc.getPages());
            log.atDebug().log(() -> "Unused resource cleanup: " + cleaner.getRemovedTotal() + " resources removed");

            // Step 5: Merge each page's content streams (see PageContentMerger). The document is saved in place, not rebuilt: rebuilding
            // dropped every catalog entry (embedded files such as the Factur-X XML, PDF/A output intents,
            // structure tree, outlines) and the page attributes inherited from the page tree.
            // The per-page duplicates redirected by StreamDeduplicator are unreachable, so not written.
            final var contentMerger = new PageContentMerger();
            contentMerger.merge(sourceDoc);
            log.atDebug().log(() -> "Content merge: " + pageCount + " pages, " + contentMerger.getUniqueStreams() + " unique content streams");

            final var catalog = sourceDoc.getDocumentCatalog();
            if (removeAnnotations) {
                // Form fields are widget annotations: without them the AcroForm points to nothing.
                catalog.setAcroForm(null);
            }

            if (removeMetadata) {
                sourceDoc.setDocumentInformation(new PDDocumentInformation());
                // PDF/A (and so Factur-X / ZUGFeRD) requires the XMP metadata: keep it when an output intent is declared.
                if (catalog.getCOSObject().getItem(COSName.OUTPUT_INTENTS) == null) {
                    catalog.setMetadata(null);
                }
            }

            try (final var os = new FileOutputStream(output)) {
                sourceDoc.save(os, CompressParameters.DEFAULT_COMPRESSION);
            }

            return new PipelineStats(pageCount, substitutedFonts, deduplicatedStreams, imageCount, imageSizeOriginal, imageSizeCompressed);
        }
    }

    private File createTempFile() throws PdfCompressionException {
        try {
            return Files.createTempFile("compress-pass", ".pdf").toFile();
        } catch (final IOException e) {
            throw new PdfCompressionException("Failed to create temp file", e);
        }
    }

    private boolean finalize(final long compressedSize, final long originalSize, final File tempFile) throws PdfCompressionException {
        var compressed = compressedSize < originalSize;

        if (threshold != null && compressedSize > threshold) {
            if (!silent) {
                throw new PdfCompressionException("Compressed file size (" + compressedSize + ") is larger than allowed (" + threshold + ").");
            }
            compressed = false;
        }

        if (!compressed) {
            deleteQuietly(tempFile);
            log.atDebug().log(() -> " -> Compression has generated a larger file. Original file kept.");
            if (!silent) {
                throw new PdfCompressionException("Compression has generated a larger file.");
            }
        } else {
            try {
                // Never delete the target first: without a destination it is the source file.
                Files.move(tempFile.toPath(), target().toPath(), StandardCopyOption.REPLACE_EXISTING);
            } catch (final IOException e) {
                throw new PdfCompressionException("Error moving file to destination", e);
            }
        }
        return compressed;
    }

    private void printSummary(final LinkedHashMap<Object, Object> summary) {
        if (log.isInfoEnabled()) {
            final var width = summary.keySet().stream().mapToInt(key -> key.toString().length()).max().orElse(0);
            final var text = new StringBuilder("Pdf Compression");
            summary.forEach((key, value) -> text.append(System.lineSeparator())
                    .append(String.format("  %-" + width + "s  %s", key, value)));
            log.info(text.toString());
        }
    }

    private File target() {
        return destination != null ? destination : source;
    }

    private static void deleteQuietly(final File file) {
        if (file != null) {
            try {
                Files.deleteIfExists(file.toPath());
            } catch (final IOException e) {
                log.warn("Could not delete {}: {}", file, e.getMessage());
            }
        }
    }

    /** Size rounded down to the largest whole unit: "4 MB", "512 KB", "12 bytes". */
    static String displaySize(final long bytes) {
        final String[] units = {"GB", "MB", "KB"};
        for (var i = 0; i < units.length; i++) {
            final var unit = 1L << (10 * (units.length - i));
            if (bytes >= unit) {
                return bytes / unit + " " + units[i];
            }
        }
        return bytes + " bytes";
    }

    private LinkedHashMap<Object, Object> getSummary(final Instant startInstant, final long originalSize, final boolean compressed, final long compressedSize, final PipelineStats stats) {
        final var duration = Duration.between(startInstant, Instant.now());

        final var summary = new LinkedHashMap<Object, Object>();
        summary.put("source.path", source.getAbsolutePath());
        summary.put("source.pages", stats.pageCount());
        summary.put("source.size", originalSize);
        summary.put("source.size.pretty", displaySize(originalSize));
        summary.put("compression.success", compressed);
        final var durationMs = duration.toMillis() % 1000;
        final var durationS = duration.getSeconds();
        summary.put("compression.duration", (durationS > 0 ? durationS + "s " : "") + durationMs + "ms");

        if (compressed) {
            summary.put("compression.level", String.format("%.2f%%", (1 - (compressedSize / (double) originalSize)) * 100));
            summary.put("target.path", target().getAbsolutePath());
            summary.put("target.size", compressedSize);
            summary.put("target.size.pretty", displaySize(compressedSize));
        }

        summary.put("font.substituted", stats.substitutedFonts());
        summary.put("stream.deduplicated", stats.deduplicatedStreams());
        if (compressImages) {
            summary.put("image.count", stats.imageCount());
            summary.put("image.size.original", stats.imageSizeOriginal());
            summary.put("image.size.compressed", stats.imageSizeCompressed());
        }

        return summary;
    }
}
