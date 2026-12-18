package io.jswale.utils.pdf.compress;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.RandomAccessReadMemoryMappedFile;
import io.jswale.utils.pdf.compress.content.PageContent;
import io.jswale.utils.pdf.compress.content.PageContentMerger;
import io.jswale.utils.pdf.compress.font.FontSubstitutor;
import io.jswale.utils.pdf.compress.font.FontTableStripper;
import io.jswale.utils.pdf.compress.image.ImageDpiAnalyzer;
import io.jswale.utils.pdf.compress.image.ImagesCompressor;
import io.jswale.utils.pdf.compress.resource.StreamDeduplicator;
import io.jswale.utils.pdf.compress.resource.UnusedResourceCleaner;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdfwriter.compress.CompressParameters;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentInformation;
import org.apache.pdfbox.pdmodel.encryption.AccessPermission;
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;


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
    public static final boolean DEFAULT_GREYSCALE_MODE = false;
    public static final boolean DEFAULT_BILEVEL_MODE = false;
    public static final boolean DEFAULT_COMPRESS_FONTS = true;
    public static final boolean DEFAULT_REMOVE_ANNOTATIONS = false;
    public static final boolean DEFAULT_REPROTECT_ENCRYPTED = false;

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
    private boolean reprotectEncrypted = DEFAULT_REPROTECT_ENCRYPTED;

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

    /**
     * Compresses PDFs encrypted without an open password (they only restrict printing, copying...):
     * the output keeps their permissions, under a new random owner password, since the original
     * one is unknown. PDFs that need a password to open are refused whatever this option says.
     */
    public PdfCompressor reprotectEncrypted(final boolean reprotectEncrypted) {
        this.reprotectEncrypted = reprotectEncrypted;
        return this;
    }

    public Map<Object, Object> compress() throws PdfCompressionException {
        final var startInstant = Instant.now();
        if (log.isDebugEnabled()) { log.debug("Compressing PDF: " + source.getAbsolutePath()); }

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
            throw e;
        } catch (final Exception | StackOverflowError e) {
            // A stack overflow comes from a hostile or broken file, not from the JVM: report it as such.
            log.error("Error compressing pdf: {}", e.toString(), e);
            throw new PdfCompressionException(e);
        } finally {
            // Gone once moved to the target; otherwise never left behind, even on an OutOfMemoryError.
            deleteQuietly(output);
        }
    }

    private PipelineStats compressPdfBox(final File input, final File output) throws IOException, PdfCompressionException {
        try (final var raFile = new RandomAccessReadMemoryMappedFile(input);
             final var sourceDoc = Loader.loadPDF(raFile)) {
            // Saving would drop the encryption, and rewriting the file breaks every signature.
            // Loaded without a password: an encrypted document here has no open password.
            final var protection = sourceDoc.isEncrypted() ? reprotection(sourceDoc) : null;
            if (!sourceDoc.getSignatureDictionaries().isEmpty()) {
                throw new PdfCompressionException("Signed PDF: compressing it would invalidate its signature");
            }
            // PDF/A (and so Factur-X / ZUGFeRD) declares an output intent, and requires every font to be embedded.
            final var pdfA = sourceDoc.getDocumentCatalog().getCOSObject().getItem(COSName.OUTPUT_INTENTS) != null;

            final var pageCount = sourceDoc.getNumberOfPages();

            // Step 1: Replace embedded fonts with standard PDF fonts (Helvetica, Times, Courier).
            // Eliminates per-page TrueType subsets — the main source of file bloat.
            var substitutedFonts = 0;
            if (compressFonts) {
                if (!pdfA) {
                    final var fontSubstitutor = new FontSubstitutor();
                    fontSubstitutor.substitute(sourceDoc);
                    substitutedFonts = fontSubstitutor.getSubstitutedFonts();
                    log.debug("Font substitution: {} fonts replaced", substitutedFonts);
                }

                final var fontTableStripper = new FontTableStripper();
                final var strippedFonts = fontTableStripper.strip(sourceDoc);
                log.debug("Font tables: {} embedded TrueType fonts stripped ({} saved)",
                    strippedFonts, displaySize(fontTableStripper.getSavedBytes()));
            }

            // Step 2: Remove annotations (comments, highlights, form fields) from each page.
            if (removeAnnotations) {
                for (final var page : sourceDoc.getPages()) {
                    page.setAnnotations(List.of());
                }
                log.debug("Annotations removed");
            }

            // Step 3: Pre-deduplication — redirect pages to shared COSStream objects.
            // This lets ImagesCompressor skip re-decoding/re-compressing the same image N times
            // via its image cache, and the DPI analysis key its results by the shared stream.
            // Runs whatever compressImages says: it also shares the embedded font files.
            final var deduplicator = new StreamDeduplicator();
            for (final var page : sourceDoc.getPages()) {
                deduplicator.deduplicateResources(page.getResources());
            }
            final var deduplicatedStreams = deduplicator.getDeduplicatedStreams();
            log.debug("Stream deduplication: {} duplicates removed ({} saved)",
                deduplicatedStreams, displaySize(deduplicator.getSavedBytes()));

            // Steps 4 and 5: remove the resources no content uses, and merge each page's content streams
            // (see PageContentMerger). The DPI analysis of step 6 follows the same content: it is read and
            // parsed once per page, and before the images, so that unused images are not recompressed.
            // The document is saved in place, not rebuilt: rebuilding dropped every catalog entry
            // (embedded files such as the Factur-X XML, PDF/A output intents, structure tree, outlines)
            // and the page attributes inherited from the page tree.
            // The per-page duplicates redirected by StreamDeduplicator are unreachable, so not written.
            final var reader = new PageContent();
            final var cleaner = new UnusedResourceCleaner(reader);
            final var contentMerger = new PageContentMerger(sourceDoc);
            final var dpiAnalyzer = new ImageDpiAnalyzer(reader);
            // Template pages: a content already read with the same resources teaches nothing new.
            final Map<COSBase, Set<COSDictionary>> readWith = new IdentityHashMap<>();
            final Map<COSBase, COSBase> replacedBy = new IdentityHashMap<>();
            for (final var page : sourceDoc.getPages()) {
                final var contents = page.getCOSObject().getDictionaryObject(COSName.CONTENTS);
                final var resources = page.getResources() == null ? null : page.getResources().getCOSObject();
                if (contents != null && !readWith.computeIfAbsent(contents, k -> Collections.newSetFromMap(new IdentityHashMap<>())).add(resources)) {
                    page.getCOSObject().setItem(COSName.CONTENTS, replacedBy.get(contents));
                    continue;
                }
                try {
                    final var content = reader.read(page);
                    final List<Object> tokens = content == null ? List.of() : PageContent.parse(content);
                    cleaner.collect(page, tokens);
                    if (compressImages) {
                        dpiAnalyzer.analyze(page, tokens);
                    }
                    if (content != null) {
                        contentMerger.merge(page, content, tokens);
                    }
                } catch (final IOException e) {
                    log.debug("Page content not readable, page kept as is: {}", e.getMessage());
                    cleaner.keepAll(page);
                    if (compressImages) {
                        dpiAnalyzer.neverDownscale(page);
                    }
                }
                if (contents != null) {
                    replacedBy.put(contents, page.getCOSObject().getDictionaryObject(COSName.CONTENTS));
                }
            }
            cleaner.removeUnused();
            if (log.isDebugEnabled()) { log.debug("Unused resource cleanup: " + cleaner.getRemovedTotal() + " resources removed"); }
            if (log.isDebugEnabled()) { log.debug("Content merge: " + pageCount + " pages, " + contentMerger.getUniqueStreams() + " unique content streams"); }

            var imageCount = 0;
            var imageSizeOriginal = 0L;
            var imageSizeCompressed = 0L;
            if (compressImages) {
                final var imageDpiMap = dpiAnalyzer.getMinEffectiveDpiMap();
                log.debug("Image DPI analysis: {} unique image streams analysed", imageDpiMap.size());

                // Step 6: Recompress images as JPEG with quality/DPI/greyscale settings.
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

            if (protection != null) {
                sourceDoc.protect(protection);
            }

            // Buffered: PDFBox writes much of the file a byte at a time, one system call each.
            try (final var os = new BufferedOutputStream(new FileOutputStream(output), 1 << 16)) {
                sourceDoc.save(os, CompressParameters.DEFAULT_COMPRESSION);
            }

            return new PipelineStats(pageCount, substitutedFonts, deduplicatedStreams, imageCount, imageSizeOriginal, imageSizeCompressed);
        }
    }

    private StandardProtectionPolicy reprotection(final PDDocument document) throws PdfCompressionException {
        if (!reprotectEncrypted) {
            throw new PdfCompressionException("Encrypted PDF: compressing it would remove its protection (see reprotectEncrypted)");
        }
        final var password = new byte[24];
        new SecureRandom().nextBytes(password);
        // The permissions granted without the owner password: those the file restricts.
        final var permissions = new AccessPermission(document.getCurrentAccessPermission().getPermissionBytes());
        final var policy = new StandardProtectionPolicy(HexFormat.of().formatHex(password), "", permissions);
        // RC4 40 bits is broken: at least AES 128.
        policy.setEncryptionKeyLength(Math.max(128, document.getEncryption().getLength()));
        return policy;
    }

    /**
     * Next to the target, so that the final move is atomic and never a copy across file systems
     * (a crash during such a copy would leave the source half written), and created like any new file
     * there rather than private to the owner, as {@link Files#createTempFile} would make it.
     */
    private File createTempFile() throws PdfCompressionException {
        final var directory = target().getAbsoluteFile().toPath().getParent();
        try {
            final var temp = Files.createFile(directory.resolve("." + target().getName() + "." + UUID.randomUUID() + ".tmp"));
            if (Files.exists(target().toPath()) && Files.getFileStore(temp).supportsFileAttributeView(PosixFileAttributeView.class)) {
                Files.setPosixFilePermissions(temp, Files.getPosixFilePermissions(target().toPath()));
            }
            return temp.toFile();
        } catch (final IOException e) {
            throw new PdfCompressionException("Failed to create temp file in " + directory, e);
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
            log.debug("Compression has generated a larger file. Original file kept.");
            if (!silent) {
                throw new PdfCompressionException("Compression has generated a larger file.");
            }
            if (destination != null && !isSameFile(source, destination)) {
                // The caller reads the destination: it gets the source, not what an earlier run left there.
                try {
                    Files.copy(source.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING);
                } catch (final IOException e) {
                    throw new PdfCompressionException("Error copying source to destination", e);
                }
            }
        } else {
            try {
                // Never delete the target first: without a destination it is the source file.
                moveAtomically(tempFile.toPath(), target().toPath());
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

    private static void moveAtomically(final Path from, final Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (final AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static boolean isSameFile(final File a, final File b) {
        try {
            return b.exists() && Files.isSameFile(a.toPath(), b.toPath());
        } catch (final IOException e) {
            return false;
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
