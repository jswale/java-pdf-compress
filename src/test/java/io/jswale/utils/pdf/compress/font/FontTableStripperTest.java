package io.jswale.utils.pdf.compress.font;

import org.apache.fontbox.ttf.TTFParser;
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
}
