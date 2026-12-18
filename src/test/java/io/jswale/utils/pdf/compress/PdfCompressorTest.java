package io.jswale.utils.pdf.compress;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdfwriter.compress.CompressParameters;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentNameDictionary;
import org.apache.pdfbox.pdmodel.PDEmbeddedFilesNameTreeNode;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.common.PDMetadata;
import org.apache.pdfbox.pdmodel.encryption.AccessPermission;
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy;
import org.apache.pdfbox.pdmodel.interactive.digitalsignature.PDSignature;
import org.apache.pdfbox.pdmodel.interactive.form.PDSignatureField;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.common.PDStream;
import org.apache.pdfbox.pdmodel.common.filespecification.PDComplexFileSpecification;
import org.apache.pdfbox.pdmodel.common.filespecification.PDEmbeddedFile;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationText;
import org.apache.pdfbox.pdmodel.interactive.form.PDAcroForm;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("PdfCompressor")
class PdfCompressorTest {

    private static File samplePdf(final int index) {
        return new File(PdfCompressorTest.class.getResource("/pdf/sample" + index + ".pdf").getFile());
    }

    private static File tempOutputPdf() throws Exception {
        return java.nio.file.Files.createTempFile("test-compress", ".pdf").toFile();
    }

    @Test
    @DisplayName("Compression summary contains mandatory keys")
    void summaryContainsMandatoryKeys() throws Exception {
        final var output = tempOutputPdf();
        final var result = new PdfCompressor(samplePdf(1))
                .destination(output)
                .silent(true)
                .compress();

        assertThat(result).containsKey("source.path");
        assertThat(result).containsKey("source.size");
        assertThat(result).containsKey("compression.success");
        assertThat(result).containsKey("compression.duration");
        assertThat(result).containsKey("font.substituted");
        assertThat(result).containsKey("stream.deduplicated");
    }

    @Test
    @DisplayName("Successful compression summary contains target size and compression level")
    void successfulCompressionSummaryContainsTargetInfo() throws Exception {
        final var output = tempOutputPdf();
        final var result = new PdfCompressor(samplePdf(1))
                .destination(output)
                .silent(true)
                .compress();

        final var success = (Boolean) result.get("compression.success");
        if (Boolean.TRUE.equals(success)) {
            assertThat(result).containsKey("compression.level");
            assertThat(result).containsKey("target.size");
            assertThat(result).containsKey("target.path");
        }
    }

    @Test
    @DisplayName("Compressed output file is smaller than the input file")
    void compressedFileSmallerThanInput() throws Exception {
        final var source = samplePdf(1);
        final var output = tempOutputPdf();
        final var result = new PdfCompressor(source)
                .destination(output)
                .silent(true)
                .compress();

        final var success = (Boolean) result.get("compression.success");
        if (Boolean.TRUE.equals(success)) {
            final var originalSize = (Long) result.get("source.size");
            final var targetSize = (Long) result.get("target.size");
            assertThat(targetSize).isLessThan(originalSize);
        }
        // Whether or not compression helped, no exception should be thrown in silent mode
        assertThat(success).isNotNull();
    }

    @Test
    @DisplayName("Threshold exceeded throws PdfCompressionException when not in silent mode")
    void thresholdExceededThrowsPdfCompressionException() throws Exception {
        final var output = tempOutputPdf();
        assertThatThrownBy(() ->
                new PdfCompressor(samplePdf(1))
                        .destination(output)
                        .threshold(1L)   // 1 byte — always exceeded
                        .silent(false)
                        .compress()
        ).isInstanceOf(PdfCompressionException.class);
    }

    @Test
    @DisplayName("Threshold exceeded in silent mode does not throw and sets compression.success to false")
    void thresholdExceededInSilentModeDoesNotThrow() throws Exception {
        final var output = tempOutputPdf();
        final var result = new PdfCompressor(samplePdf(1))
                .destination(output)
                .threshold(1L)
                .silent(true)
                .compress();

        assertThat(result.get("compression.success")).isEqualTo(false);
    }

    @Test
    @DisplayName("compressFonts=false results in zero font substitutions")
    void compressFontsFalseResultsInZeroSubstitutions() throws Exception {
        final var output = tempOutputPdf();
        final var result = new PdfCompressor(samplePdf(1))
                .destination(output)
                .compressFonts(false)
                .silent(true)
                .compress();

        assertThat(result.get("font.substituted")).isEqualTo(0);
    }

    @Test
    @DisplayName("source.path in summary matches input file path")
    void sourcePathInSummaryMatchesInput() throws Exception {
        final var source = samplePdf(1);
        final var output = tempOutputPdf();
        final var result = new PdfCompressor(source)
                .destination(output)
                .silent(true)
                .compress();

        assertThat(result.get("source.path")).isEqualTo(source.getAbsolutePath());
    }

    @Test
    @DisplayName("stream.deduplicated is non-negative")
    void streamDeduplicatedIsNonNegative() throws Exception {
        final var output = tempOutputPdf();
        final var result = new PdfCompressor(samplePdf(1))
                .destination(output)
                .silent(true)
                .compress();

        final var deduped = (Integer) result.get("stream.deduplicated");
        assertThat(deduped).isGreaterThanOrEqualTo(0);
    }

    @Test
    @DisplayName("compressImages=true adds image statistics to summary")
    void compressImagesTrueAddsImageStats() throws Exception {
        final var output = tempOutputPdf();
        final var result = new PdfCompressor(samplePdf(1))
                .destination(output)
                .compressImages(true)
                .silent(true)
                .compress();

        assertThat(result).containsKey("image.count");
        assertThat(result).containsKey("image.size.original");
        assertThat(result).containsKey("image.size.compressed");
    }

    @Test
    @DisplayName("compressImages=false omits image statistics from summary")
    void compressImagesFalseOmitsImageStats() throws Exception {
        final var output = tempOutputPdf();
        final var result = new PdfCompressor(samplePdf(1))
                .destination(output)
                .compressImages(false)
                .silent(true)
                .compress();

        assertThat(result).doesNotContainKey("image.count");
        assertThat(result).doesNotContainKey("image.size.original");
        assertThat(result).doesNotContainKey("image.size.compressed");
    }

    @Test
    @DisplayName("Compression runs without error on all sample PDFs")
    void compressionRunsWithoutErrorOnAllSamples() throws Exception {
        for (var i = 1; i <= 5; i++) {
            final var output = tempOutputPdf();
            final var result = new PdfCompressor(samplePdf(i))
                    .destination(output)
                    .silent(true)
                    .compress();

            assertThat(result).containsKey("compression.success");
        }
    }

    private static void addContent(final PDDocument doc, final PDPage page, final String... parts) throws Exception {
        final var contents = new COSArray();
        for (final var part : parts) {
            final var stream = new PDStream(doc, new ByteArrayInputStream(part.getBytes(StandardCharsets.US_ASCII)));
            contents.add(stream.getCOSObject());
        }
        page.getCOSObject().setItem(COSName.CONTENTS, contents);
    }

    /** A page drawing a 600x600 noisy image: large enough for compression to always win. */
    private static File compressibleDocument(final Consumer<PDDocument> customizer) throws Exception {
        return compressibleDocument(customizer, CompressParameters.DEFAULT_COMPRESSION);
    }

    private static File compressibleDocument(final Consumer<PDDocument> customizer, final CompressParameters compression) throws Exception {
        final var file = tempOutputPdf();
        try (final var doc = new PDDocument()) {
            final var page = new PDPage();
            doc.addPage(page);
            final var image = new BufferedImage(600, 600, BufferedImage.TYPE_INT_RGB);
            final var random = new Random(42);
            for (var x = 0; x < 600; x++) {
                for (var y = 0; y < 600; y++) {
                    image.setRGB(x, y, random.nextInt(0xFFFFFF));
                }
            }
            page.setResources(new PDResources());
            page.getResources().put(COSName.getPDFName("Im0"), LosslessFactory.createFromImage(doc, image));
            addContent(doc, page, "q 300 0 0 300 0 0 cm /Im0 Do Q");
            customizer.accept(doc);
            doc.save(file, compression);
        }
        return file;
    }

    @Test
    @DisplayName("Content stream parts are merged with a separator between them")
    void contentPartsMergedWithSeparator() throws Exception {
        final var source = compressibleDocument(doc -> {
            try {
                addContent(doc, doc.getPage(0), "q 300 0 0 300 0 0 cm /Im0 Do Q", "q Q");
            } catch (final Exception e) {
                throw new IllegalStateException(e);
            }
        });
        final var output = tempOutputPdf();
        new PdfCompressor(source).destination(output).compress();

        try (final var doc = Loader.loadPDF(output); final var in = doc.getPage(0).getContents()) {
            assertThat(new String(in.readAllBytes(), StandardCharsets.US_ASCII)).contains("Q\nq Q");
        }
    }

    @Test
    @DisplayName("Document-level data is kept: embedded files, output intents, XMP metadata, outlines")
    void documentLevelDataIsKept() throws Exception {
        final var source = compressibleDocument(doc -> {
            try {
                final var embedded = new PDEmbeddedFile(doc, new ByteArrayInputStream("<Invoice/>".getBytes(StandardCharsets.UTF_8)));
                final var spec = new PDComplexFileSpecification();
                spec.setFile("factur-x.xml");
                spec.setEmbeddedFile(embedded);
                final var tree = new PDEmbeddedFilesNameTreeNode();
                tree.setNames(Map.of("factur-x.xml", spec));
                final var names = new PDDocumentNameDictionary(doc.getDocumentCatalog());
                names.setEmbeddedFiles(tree);
                doc.getDocumentCatalog().setNames(names);

                doc.getDocumentCatalog().getCOSObject().setItem(COSName.OUTPUT_INTENTS, new COSArray());
                doc.getDocumentCatalog().setMetadata(new PDMetadata(doc, new ByteArrayInputStream("<x:xmpmeta/>".getBytes(StandardCharsets.UTF_8))));
                doc.getDocumentCatalog().setDocumentOutline(new PDDocumentOutline());
            } catch (final Exception e) {
                throw new IllegalStateException(e);
            }
        });
        final var output = tempOutputPdf();
        new PdfCompressor(source).destination(output).compress();

        try (final var doc = Loader.loadPDF(output)) {
            final var catalog = doc.getDocumentCatalog();
            final var files = catalog.getNames().getEmbeddedFiles().getNames();
            assertThat(files).containsKey("factur-x.xml");
            assertThat(new String(files.get("factur-x.xml").getEmbeddedFile().toByteArray(), StandardCharsets.UTF_8)).isEqualTo("<Invoice/>");
            assertThat(catalog.getCOSObject().containsKey(COSName.OUTPUT_INTENTS)).isTrue();
            assertThat(catalog.getMetadata()).as("PDF/A needs its XMP metadata").isNotNull();
            assertThat(catalog.getDocumentOutline()).isNotNull();
        }
    }

    @Test
    @DisplayName("Page attributes inherited from the page tree are kept")
    void inheritedPageAttributesAreKept() throws Exception {
        final var source = compressibleDocument(doc -> {
            final var page = doc.getPage(0).getCOSObject();
            final var root = doc.getDocumentCatalog().getPages().getCOSObject();
            root.setItem(COSName.RESOURCES, page.getItem(COSName.RESOURCES));
            root.setItem(COSName.MEDIA_BOX, new PDRectangle(200, 300).getCOSArray());
            page.removeItem(COSName.RESOURCES);
            page.removeItem(COSName.MEDIA_BOX);
        });
        final var output = tempOutputPdf();
        new PdfCompressor(source).destination(output).compress();

        try (final var doc = Loader.loadPDF(output)) {
            final var page = doc.getPage(0);
            assertThat(page.getMediaBox().getWidth()).isEqualTo(200);
            assertThat(page.getResources().getXObject(COSName.getPDFName("Im0"))).isNotNull();
        }
    }

    @Test
    @DisplayName("Destination equal to the source replaces it with the compressed file")
    void destinationEqualToSourceReplacesIt() throws Exception {
        final var source = compressibleDocument(doc -> { });
        final var originalSize = source.length();

        final var result = new PdfCompressor(source).destination(source).compress();

        assertThat(result.get("compression.success")).isEqualTo(true);
        assertThat(source).exists();
        assertThat(source.length()).isLessThan(originalSize);
        try (final var doc = Loader.loadPDF(source)) {
            assertThat(doc.getNumberOfPages()).isEqualTo(1);
        }
    }

    private static Consumer<PDDocument> unchanged() {
        return doc -> { };
    }

    @Test
    @DisplayName("Image options are applied: bilevel output is CCITT")
    void imageOptionsApplied() throws Exception {
        final var source = compressibleDocument(unchanged());
        final var output = tempOutputPdf();
        new PdfCompressor(source).destination(output)
                .imageCompressionQuality(0.5f)
                .imageTargetDpi(72)
                .imageToGreyscale(false)
                .imageToBilevel(true)
                .compress();

        try (final var doc = Loader.loadPDF(output)) {
            final var image = (PDImageXObject) doc.getPage(0).getResources().getXObject(COSName.getPDFName("Im0"));
            assertThat(image.getCOSObject().getCOSName(COSName.FILTER)).isEqualTo(COSName.CCITTFAX_DECODE);
            assertThat(image.getWidth()).isLessThan(600);
        }
    }

    @Test
    @DisplayName("removeAnnotations drops page annotations and the AcroForm")
    void annotationsRemoved() throws Exception {
        final var source = compressibleDocument(doc -> {
            doc.getPage(0).setAnnotations(List.of(new PDAnnotationText()));
            doc.getDocumentCatalog().setAcroForm(new PDAcroForm(doc));
        });
        final var output = tempOutputPdf();
        new PdfCompressor(source).destination(output).removeAnnotations(true).compress();

        try (final var doc = Loader.loadPDF(output)) {
            assertThat(doc.getPage(0).getAnnotations()).isEmpty();
            assertThat(doc.getDocumentCatalog().getAcroForm()).isNull();
        }
    }

    @Test
    @DisplayName("Annotations and document information are kept by default / when asked")
    void annotationsAndInfoKept() throws Exception {
        final var source = compressibleDocument(doc -> {
            doc.getPage(0).setAnnotations(List.of(new PDAnnotationText()));
            doc.getDocumentInformation().setTitle("Kept title");
        });
        final var output = tempOutputPdf();
        new PdfCompressor(source).destination(output).removeMetadata(false).compress();

        try (final var doc = Loader.loadPDF(output)) {
            assertThat(doc.getPage(0).getAnnotations()).hasSize(1);
            assertThat(doc.getDocumentInformation().getTitle()).isEqualTo("Kept title");
        }
    }

    @Test
    @DisplayName("Document information is cleared by default")
    void infoRemovedByDefault() throws Exception {
        final var source = compressibleDocument(doc -> doc.getDocumentInformation().setTitle("Secret title"));
        final var output = tempOutputPdf();
        new PdfCompressor(source).destination(output).compress();

        try (final var doc = Loader.loadPDF(output)) {
            assertThat(doc.getDocumentInformation().getTitle()).isNull();
        }
    }

    @Test
    @DisplayName("A file that is not a PDF fails with PdfCompressionException, the destination untouched")
    void invalidSourceThrows() throws Exception {
        final var source = tempOutputPdf();
        java.nio.file.Files.writeString(source.toPath(), "not a pdf");
        final var output = tempOutputPdf();
        java.nio.file.Files.delete(output.toPath());

        assertThatThrownBy(() -> new PdfCompressor(source).destination(output).compress())
                .isInstanceOf(PdfCompressionException.class)
                .hasCauseInstanceOf(java.io.IOException.class);
        assertThat(output).doesNotExist();
    }

    @Test
    @DisplayName("Sizes are displayed in the largest whole unit")
    void displaySize() {
        assertThat(PdfCompressor.displaySize(12)).isEqualTo("12 bytes");
        assertThat(PdfCompressor.displaySize(1024)).isEqualTo("1 KB");
        assertThat(PdfCompressor.displaySize(5L * 1024 * 1024 + 1)).isEqualTo("5 MB");
        assertThat(PdfCompressor.displaySize(3L << 30)).isEqualTo("3 GB");
    }

    @Test
    @DisplayName("PdfCompressionException keeps message and cause")
    void exceptionConstructors() {
        final var cause = new IllegalStateException("boom");
        assertThat(new PdfCompressionException("msg")).hasMessage("msg").hasNoCause();
        assertThat(new PdfCompressionException("msg", cause)).hasMessage("msg").hasCause(cause);
        assertThat(new PdfCompressionException(cause)).hasCause(cause);
    }

    /** Temporary files the compressor left next to {@code target}. */
    private static List<java.nio.file.Path> leftovers(final File target) throws Exception {
        try (final var files = java.nio.file.Files.list(target.getAbsoluteFile().getParentFile().toPath())) {
            return files.filter(p -> p.getFileName().toString().startsWith("." + target.getName() + ".")).toList();
        }
    }

    @Test
    @DisplayName("An encrypted PDF is refused: saving would drop its protection")
    void encryptedRefused() throws Exception {
        final var source = compressibleDocument(doc -> {
            final var permissions = new AccessPermission();
            permissions.setCanPrint(false);
            try {
                doc.protect(new StandardProtectionPolicy("owner-secret", "", permissions));
            } catch (final java.io.IOException e) {
                throw new IllegalStateException(e);
            }
        });
        final var output = tempOutputPdf();

        assertThatThrownBy(() -> new PdfCompressor(source).destination(output).silent(true).compress())
                .isInstanceOf(PdfCompressionException.class).hasMessageContaining("Encrypted");
        assertThat(leftovers(output)).isEmpty();
    }

    @Test
    @DisplayName("With reprotectEncrypted, a PDF encrypted without open password is compressed and keeps its permissions")
    void encryptedReprotected() throws Exception {
        final var source = compressibleDocument(doc -> {
            final var permissions = new AccessPermission();
            permissions.setCanPrint(false);
            try {
                doc.protect(new StandardProtectionPolicy("owner-secret", "", permissions));
            } catch (final java.io.IOException e) {
                throw new IllegalStateException(e);
            }
        });
        final var output = tempOutputPdf();

        final var summary = new PdfCompressor(source).destination(output).reprotectEncrypted(true).compress();

        assertThat(summary.get("compression.success")).isEqualTo(true);
        try (final var doc = Loader.loadPDF(output)) {
            assertThat(doc.isEncrypted()).isTrue();
            assertThat(doc.getEncryption().getLength()).isGreaterThanOrEqualTo(128);
            assertThat(doc.getCurrentAccessPermission().canPrint()).isFalse();
            assertThat(doc.getCurrentAccessPermission().canExtractContent()).isTrue();
        }
        assertThatThrownBy(() -> Loader.loadPDF(output, "owner-secret").close())
                .as("the original owner password is not kept: it is unknown")
                .isInstanceOf(org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException.class);
    }

    @Test
    @DisplayName("A PDF that needs a password to open is refused, even with reprotectEncrypted")
    void openPasswordRefused() throws Exception {
        final var source = compressibleDocument(doc -> {
            try {
                doc.protect(new StandardProtectionPolicy("owner-secret", "user-secret", new AccessPermission()));
            } catch (final java.io.IOException e) {
                throw new IllegalStateException(e);
            }
        });

        assertThatThrownBy(() -> new PdfCompressor(source).destination(tempOutputPdf()).reprotectEncrypted(true).compress())
                .isInstanceOf(PdfCompressionException.class);
    }

    @Test
    @DisplayName("A signed PDF is refused: rewriting it would invalidate the signature")
    void signedRefused() throws Exception {
        final var source = compressibleDocument(doc -> {
            final var form = new PDAcroForm(doc);
            doc.getDocumentCatalog().setAcroForm(form);
            final var field = new PDSignatureField(form);
            try {
                field.setValue(new PDSignature());
            } catch (final java.io.IOException e) {
                throw new IllegalStateException(e);
            }
            form.getFields().add(field);
        });

        assertThatThrownBy(() -> new PdfCompressor(source).destination(tempOutputPdf()).compress())
                .isInstanceOf(PdfCompressionException.class).hasMessageContaining("Signed");
    }

    @Test
    @DisplayName("PDF/A: embedded fonts are not replaced by standard ones (PDF/A requires them embedded)")
    void pdfAKeepsEmbeddedFonts() throws Exception {
        final var source = compressibleDocument(doc -> {
            final var font = new COSDictionary();
            font.setItem(COSName.TYPE, COSName.FONT);
            font.setItem(COSName.SUBTYPE, COSName.TRUE_TYPE);
            font.setItem(COSName.BASE_FONT, COSName.getPDFName("ArialMT"));
            font.setItem(COSName.ENCODING, COSName.WIN_ANSI_ENCODING);
            final var fonts = new COSDictionary();
            fonts.setItem(COSName.getPDFName("F1"), font);
            doc.getPage(0).getResources().getCOSObject().setItem(COSName.FONT, fonts);
            doc.getDocumentCatalog().getCOSObject().setItem(COSName.OUTPUT_INTENTS, new COSArray());
        });
        final var output = tempOutputPdf();

        final var summary = new PdfCompressor(source).destination(output).compress();

        assertThat(summary.get("font.substituted")).isEqualTo(0);
    }

    @Test
    @DisplayName("Silent mode without gain: the destination receives the source, not what was there before")
    void silentModeCopiesSourceToDestination() throws Exception {
        final var once = tempOutputPdf();
        new PdfCompressor(compressibleDocument(unchanged())).destination(once).compress();
        final var output = tempOutputPdf();
        java.nio.file.Files.writeString(output.toPath(), "content of another document");

        final var summary = new PdfCompressor(once).destination(output).silent(true).compressImages(false).compress();

        assertThat(summary.get("compression.success")).isEqualTo(false);
        assertThat(output).hasSameBinaryContentAs(once);
        assertThat(leftovers(output)).isEmpty();
    }

    @Test
    @DisplayName("Compressing in place keeps the file permissions, and leaves no temporary file")
    void inPlaceKeepsPermissions() throws Exception {
        final var source = compressibleDocument(unchanged());
        org.junit.jupiter.api.Assumptions.assumeTrue(source.toPath().getFileSystem().supportedFileAttributeViews().contains("posix"));
        final var permissions = java.nio.file.attribute.PosixFilePermissions.fromString("rw-r-----");
        java.nio.file.Files.setPosixFilePermissions(source.toPath(), permissions);

        final var summary = new PdfCompressor(source).compress();

        assertThat(summary.get("compression.success")).isEqualTo(true);
        assertThat(java.nio.file.Files.getPosixFilePermissions(source.toPath())).isEqualTo(permissions);
        assertThat(leftovers(source)).isEmpty();
    }

    @Test
    @DisplayName("A page whose content decodes beyond the limit is kept as is, the rest is compressed")
    void decompressionBombPageKept() throws Exception {
        final var source = compressibleDocument(doc -> {
            try {
                final var stream = doc.getDocument().createCOSStream();
                try (final var out = stream.createOutputStream(COSName.FLATE_DECODE)) {
                    final var chunk = new byte[1 << 20];
                    java.util.Arrays.fill(chunk, (byte) ' ');
                    for (var i = 0; i <= Limits.MAX_CONTENT_BYTES >> 20; i++) {
                        out.write(chunk);
                    }
                }
                final var page = new PDPage();
                page.getCOSObject().setItem(COSName.CONTENTS, stream);
                doc.addPage(page);
            } catch (final java.io.IOException e) {
                throw new IllegalStateException(e);
            }
        });
        final var output = tempOutputPdf();

        final var summary = new PdfCompressor(source).destination(output).compress();

        assertThat(summary.get("compression.success")).isEqualTo(true);
        try (final var doc = Loader.loadPDF(output)) {
            assertThat(doc.getNumberOfPages()).isEqualTo(2);
        }
    }

    @Test
    @DisplayName("Thousands of nested forms end in a result or a PdfCompressionException, never a StackOverflowError")
    void deeplyNestedFormsDoNotCrash() throws Exception {
        final var source = compressibleDocument(doc -> {
            var parent = doc.getPage(0).getResources().getCOSObject();
            for (var i = 0; i < 3_000; i++) {
                final var form = doc.getDocument().createCOSStream();
                try (final var out = form.createRawOutputStream()) {
                    out.write("/Fm0 Do".getBytes(StandardCharsets.US_ASCII));
                } catch (final java.io.IOException e) {
                    throw new IllegalStateException(e);
                }
                form.setItem(COSName.TYPE, COSName.XOBJECT);
                form.setItem(COSName.SUBTYPE, COSName.FORM);
                final var xobjects = parent.getCOSDictionary(COSName.XOBJECT) != null ? parent.getCOSDictionary(COSName.XOBJECT) : new COSDictionary();
                xobjects.setItem(COSName.getPDFName("Fm0"), form);
                parent.setItem(COSName.XOBJECT, xobjects);
                final var resources = new COSDictionary();
                form.setItem(COSName.RESOURCES, resources);
                parent = resources;
            }
        }, CompressParameters.NO_COMPRESSION); // PDFBox's own object-stream writer recurses too deep for this fixture
        final var output = tempOutputPdf();

        try {
            new PdfCompressor(source).destination(output).compress();
        } catch (final PdfCompressionException e) {
            // acceptable: the file is refused, not the JVM thread lost
        }
        assertThat(leftovers(output)).isEmpty();
    }

    @Test
    @DisplayName("Pages sharing one content and one resources dictionary all get the one merged content")
    void templatePagesShareMergedContent() throws Exception {
        final var source = compressibleDocument(doc -> {
            final var first = doc.getPage(0).getCOSObject();
            for (var i = 0; i < 2; i++) {
                final var page = new PDPage();
                page.getCOSObject().setItem(COSName.CONTENTS, first.getItem(COSName.CONTENTS));
                page.getCOSObject().setItem(COSName.RESOURCES, first.getItem(COSName.RESOURCES));
                doc.addPage(page);
            }
        });
        final var output = tempOutputPdf();

        new PdfCompressor(source).destination(output).compress();

        try (final var doc = Loader.loadPDF(output)) {
            final var contents = doc.getPage(0).getCOSObject().getDictionaryObject(COSName.CONTENTS);
            assertThat(contents).isInstanceOf(org.apache.pdfbox.cos.COSStream.class);
            for (var i = 1; i < 3; i++) {
                assertThat(doc.getPage(i).getCOSObject().getDictionaryObject(COSName.CONTENTS)).isSameAs(contents);
            }
        }
    }

    @Test
    @DisplayName("An image no content draws is removed before the images are recompressed")
    void unusedImageNotRecompressed() throws Exception {
        final var source = compressibleDocument(doc -> {
            try {
                doc.getPage(0).getResources().put(COSName.getPDFName("Im1"),
                        LosslessFactory.createFromImage(doc, new BufferedImage(300, 300, BufferedImage.TYPE_INT_RGB)));
            } catch (final java.io.IOException e) {
                throw new IllegalStateException(e);
            }
        });

        final var summary = new PdfCompressor(source).destination(tempOutputPdf()).compress();

        assertThat(summary.get("image.count")).isEqualTo(1);
    }
}
