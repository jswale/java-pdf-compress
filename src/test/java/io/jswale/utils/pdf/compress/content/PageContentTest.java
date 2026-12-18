package io.jswale.utils.pdf.compress.content;

import io.jswale.utils.pdf.compress.Limits;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("PageContent")
class PageContentTest {

    private static COSStream encoded(final PDDocument doc, final byte[] data, final COSName... filters) throws IOException {
        final var stream = doc.getDocument().createCOSStream();
        final var array = new COSArray();
        for (final var filter : filters) {
            array.add(filter);
        }
        try (final var out = stream.createOutputStream(array)) {
            out.write(data);
        }
        return stream;
    }

    /** A Flate stream that decodes to {@code size} spaces: a few hundred KB on disk. */
    static COSStream bomb(final PDDocument doc, final long size) throws IOException {
        final var stream = doc.getDocument().createCOSStream();
        try (final var out = stream.createOutputStream(COSName.FLATE_DECODE)) {
            final var chunk = new byte[1 << 20];
            Arrays.fill(chunk, (byte) ' ');
            for (var written = 0L; written < size; written += chunk.length) {
                out.write(chunk, 0, (int) Math.min(chunk.length, size - written));
            }
        }
        return stream;
    }

    @Test
    @DisplayName("Chained filters are applied in order")
    void decodesFilterChain() throws Exception {
        try (final var doc = new PDDocument()) {
            final var data = "q 1 0 0 1 0 0 cm Q".getBytes(StandardCharsets.US_ASCII);
            final var stream = encoded(doc, data, COSName.ASCII_HEX_DECODE, COSName.FLATE_DECODE);
            assertThat(PageContent.decode(stream, 1000)).isEqualTo(data);
            assertThat(PageContent.decode(encoded(doc, data), 1000)).as("no filter").isEqualTo(data);
        }
    }

    @Test
    @DisplayName("Decoding stops as soon as the bound is passed (decompression bomb)")
    void boundStopsDecoding() throws Exception {
        try (final var doc = new PDDocument()) {
            final var stream = bomb(doc, 10_000);
            assertThat(PageContent.decode(stream, 10_000)).hasSize(10_000);
            assertThatThrownBy(() -> PageContent.decode(stream, 9_999)).isInstanceOf(IOException.class);
        }
    }

    @Test
    @DisplayName("A page content larger than the limit is refused without being decoded in memory")
    void pageOverLimitRefused() throws Exception {
        try (final var doc = new PDDocument()) {
            final var page = new PDPage();
            page.getCOSObject().setItem(COSName.CONTENTS, bomb(doc, Limits.MAX_CONTENT_BYTES + 1));
            assertThatThrownBy(() -> new PageContent().read(page)).isInstanceOf(IOException.class);
        }
    }

    @Test
    @DisplayName("An unknown filter is an IOException, not a crash")
    void unknownFilter() throws Exception {
        try (final var doc = new PDDocument()) {
            final var stream = encoded(doc, new byte[]{1, 2, 3});
            stream.setItem(COSName.FILTER, COSName.getPDFName("NoSuchDecode"));
            assertThatThrownBy(() -> PageContent.decode(stream, 1000)).isInstanceOf(IOException.class);
        }
    }

    @Test
    @DisplayName("A content with more tokens than the limit is refused before it fills the heap")
    void tooManyTokens() throws Exception {
        assertThat(PageContent.parse("q ".repeat(10).getBytes(StandardCharsets.US_ASCII))).hasSize(10);
        final var content = "q ".repeat(Limits.MAX_CONTENT_TOKENS + 1).getBytes(StandardCharsets.US_ASCII);
        assertThatThrownBy(() -> PageContent.parse(content)).isInstanceOf(IOException.class);
    }

    @Test
    @DisplayName("What a refused bomb decoded counts against the document budget: it is not decoded again for every page")
    void refusedBombSpendsBudget() throws Exception {
        try (final var doc = new PDDocument()) {
            final var bomb = bomb(doc, Limits.MAX_CONTENT_BYTES + 1);
            final var reader = new PageContent();
            for (var i = 0; i < Limits.MAX_DOCUMENT_CONTENT_BYTES / Limits.MAX_CONTENT_BYTES; i++) {
                assertThatThrownBy(() -> reader.decode(bomb)).isInstanceOf(IOException.class);
            }
            assertThatThrownBy(() -> reader.decode(encoded(doc, new byte[]{'q'})))
                    .isInstanceOf(IOException.class).hasMessageContaining("Document content");
            assertThat(new PageContent().decode(encoded(doc, new byte[]{'q'}))).containsExactly('q');
        }
    }
}
