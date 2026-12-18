package io.jswale.utils.pdf.compress.font;

import org.apache.fontbox.ttf.TTFParser;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("FontTableStripper")
class FontTableStripperTest {

    private static final String FONT = "/org/apache/pdfbox/resources/ttf/LiberationSans-Regular.ttf";

    private static byte[] font() throws Exception {
        try (final var in = PDDocument.class.getResourceAsStream(FONT)) {
            return in.readAllBytes();
        }
    }

    @Test
    @DisplayName("The name table is dropped, glyphs and checksum stay valid")
    void dropsNameTable() throws Exception {
        final var original = font();
        final var stripped = FontTableStripper.dropTables(original, FontTableStripper.UNUSED_TABLES);

        assertThat(stripped).isNotNull().hasSizeLessThan(original.length);
        // parsed as embedded in a PDF: PDFBox does not require the name table there
        final var ttf = new TTFParser(true).parse(new RandomAccessReadBuffer(stripped));
        final var reference = new TTFParser(true).parse(new RandomAccessReadBuffer(original));
        assertThat(ttf.getTableMap()).doesNotContainKey("name").hasSize(reference.getTableMap().size() - 1);
        assertThat(ttf.getNumberOfGlyphs()).isEqualTo(reference.getNumberOfGlyphs());
        assertThat(ttf.getGlyph().getGlyph(36).getPath().getBounds2D()).isEqualTo(reference.getGlyph().getGlyph(36).getPath().getBounds2D());

        final var buffer = ByteBuffer.wrap(stripped);
        var sum = 0;
        for (var i = 0; i < stripped.length; i += 4) {
            sum += buffer.getInt(i);
        }
        assertThat(sum).as("whole-file checksum").isEqualTo(0xB1B0AFBA);
    }

    @Test
    @DisplayName("Fonts without the tables, or not TrueType, are left as they are")
    void leavesOtherFontsAlone() throws Exception {
        assertThat(FontTableStripper.dropTables(font(), Set.of("zzzz"))).isNull();
        assertThat(FontTableStripper.dropTables("OTTO and some CFF data".getBytes(), FontTableStripper.UNUSED_TABLES)).isNull();
        final var truncated = java.util.Arrays.copyOf(font(), 400);
        assertThat(FontTableStripper.dropTables(truncated, FontTableStripper.UNUSED_TABLES)).isNull();
    }

    @Test
    @DisplayName("Embedded TrueType fonts of a document are stripped once")
    void stripsDocumentFonts() throws Exception {
        try (final var doc = new PDDocument(); final var in = PDDocument.class.getResourceAsStream(FONT)) {
            final var page = new PDPage();
            doc.addPage(page);
            page.setResources(new org.apache.pdfbox.pdmodel.PDResources());
            page.getResources().add(PDType0Font.load(doc, in, false));
            final var bytes = new java.io.ByteArrayOutputStream();
            doc.save(bytes);
            try (final var reloaded = org.apache.pdfbox.Loader.loadPDF(bytes.toByteArray())) {
                final var stripper = new FontTableStripper();
                assertThat(stripper.strip(reloaded)).isEqualTo(1);
                assertThat(stripper.getSavedBytes()).isPositive();
            }
        }
    }

    @Test
    @DisplayName("The rewritten font drops /DecodeParms: the old predictor would corrupt it")
    void decodeParmsDropped() throws Exception {
        final var bytes = new java.io.ByteArrayOutputStream();
        try (final var doc = new PDDocument()) {
            final var fontFile = doc.getDocument().createCOSStream();
            try (final var out = fontFile.createOutputStream(COSName.FLATE_DECODE)) {
                out.write(font());
            }
            final var parms = new COSDictionary();
            parms.setInt(COSName.PREDICTOR, 1); // no-op predictor: the source font still reads fine
            fontFile.setItem(COSName.DECODE_PARMS, parms);
            final var descriptor = new COSDictionary();
            descriptor.setItem(COSName.TYPE, COSName.FONT_DESC);
            descriptor.setItem(COSName.FONT_FILE2, fontFile);
            final var page = new PDPage();
            doc.addPage(page);
            page.getCOSObject().setItem(COSName.getPDFName("Descriptor"), descriptor);
            final var font = new COSDictionary();
            font.setItem(COSName.TYPE, COSName.FONT);
            font.setItem(COSName.SUBTYPE, COSName.TRUE_TYPE);
            font.setItem(COSName.FONT_DESC, descriptor);
            final var fonts = new COSDictionary();
            fonts.setItem(COSName.getPDFName("F1"), font);
            page.setResources(new org.apache.pdfbox.pdmodel.PDResources());
            page.getResources().getCOSObject().setItem(COSName.FONT, fonts);
            doc.save(bytes);
        }
        try (final var reloaded = org.apache.pdfbox.Loader.loadPDF(bytes.toByteArray())) {
            assertThat(new FontTableStripper().strip(reloaded)).isEqualTo(1);
            final var descriptor = reloaded.getPage(0).getCOSObject().getCOSDictionary(COSName.getPDFName("Descriptor"));
            final var fontFile = descriptor.getCOSStream(COSName.FONT_FILE2);
            assertThat(fontFile.getItem(COSName.DECODE_PARMS)).isNull();
            try (final var in = fontFile.createInputStream()) {
                assertThat(new TTFParser(true).parse(new RandomAccessReadBuffer(in.readAllBytes())).getTableMap()).doesNotContainKey("name");
            }
        }
    }

    @Test
    @DisplayName("A font file decoding beyond the limit is left as is, not read into the heap")
    void fontBombLeftAsIs() throws Exception {
        final var bytes = new java.io.ByteArrayOutputStream();
        try (final var doc = new PDDocument()) {
            final var fontFile = doc.getDocument().createCOSStream();
            try (final var out = fontFile.createOutputStream(COSName.FLATE_DECODE)) {
                final var chunk = new byte[1 << 20];
                for (var i = 0; i <= io.jswale.utils.pdf.compress.Limits.MAX_FONT_BYTES >> 20; i++) {
                    out.write(chunk);
                }
            }
            final var descriptor = new COSDictionary();
            descriptor.setItem(COSName.TYPE, COSName.FONT_DESC);
            descriptor.setItem(COSName.FONT_FILE2, fontFile);
            final var page = new PDPage();
            doc.addPage(page);
            page.getCOSObject().setItem(COSName.getPDFName("Descriptor"), descriptor);
            final var font = new COSDictionary();
            font.setItem(COSName.TYPE, COSName.FONT);
            font.setItem(COSName.SUBTYPE, COSName.TRUE_TYPE);
            font.setItem(COSName.FONT_DESC, descriptor);
            final var fonts = new COSDictionary();
            fonts.setItem(COSName.getPDFName("F1"), font);
            page.setResources(new org.apache.pdfbox.pdmodel.PDResources());
            page.getResources().getCOSObject().setItem(COSName.FONT, fonts);
            doc.save(bytes);
        }
        try (final var reloaded = org.apache.pdfbox.Loader.loadPDF(bytes.toByteArray())) {
            assertThat(new FontTableStripper().strip(reloaded)).isZero();
        }
    }

    @Test
    @DisplayName("A font used only by an annotation appearance, through a form, is found and stripped")
    void fontInAnnotationAppearance() throws Exception {
        final var bytes = new java.io.ByteArrayOutputStream();
        try (final var doc = new PDDocument(); final var in = PDDocument.class.getResourceAsStream(FONT)) {
            final var page = new PDPage();
            doc.addPage(page);
            final var inner = new org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject(doc);
            inner.setResources(new org.apache.pdfbox.pdmodel.PDResources());
            inner.getResources().add(PDType0Font.load(doc, in, false));
            final var appearance = new org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject(doc);
            appearance.setResources(new org.apache.pdfbox.pdmodel.PDResources());
            appearance.getResources().add(inner);
            final var annotation = new org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationText();
            final var ap = new org.apache.pdfbox.pdmodel.interactive.annotation.PDAppearanceDictionary();
            ap.setNormalAppearance(new org.apache.pdfbox.pdmodel.interactive.annotation.PDAppearanceStream(appearance.getCOSObject()));
            annotation.setAppearance(ap);
            page.setAnnotations(java.util.List.of(annotation));
            doc.save(bytes);
        }
        try (final var reloaded = org.apache.pdfbox.Loader.loadPDF(bytes.toByteArray())) {
            assertThat(new FontTableStripper().strip(reloaded)).isEqualTo(1);
        }
    }
}
