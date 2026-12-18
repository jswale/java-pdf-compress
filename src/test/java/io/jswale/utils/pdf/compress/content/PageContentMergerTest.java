package io.jswale.utils.pdf.compress.content;

import io.jswale.utils.pdf.compress.Crc32Forgery;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("PageContentMerger")
class PageContentMergerTest {

    private static COSStream stream(final PDDocument doc, final String content) throws Exception {
        return new PDStream(doc, new ByteArrayInputStream(content.getBytes(StandardCharsets.US_ASCII))).getCOSObject();
    }

    private static PDPage page(final PDDocument doc, final String... parts) throws Exception {
        final var page = new PDPage();
        doc.addPage(page);
        final var contents = new COSArray();
        for (final var part : parts) {
            contents.add(stream(doc, part));
        }
        page.getCOSObject().setItem(COSName.CONTENTS, contents);
        return page;
    }

    private static String contents(final PDPage page) throws Exception {
        try (final var in = page.getContents()) {
            return new String(in.readAllBytes(), StandardCharsets.US_ASCII);
        }
    }

    @Test
    @DisplayName("A content array becomes one FlateDecode stream, parts separated")
    void mergesArrayIntoOneStream() throws Exception {
        try (final var doc = new PDDocument()) {
            final var page = page(doc, "q", "Q");

            new PageContentMerger(doc).mergeAll();

            final var merged = page.getCOSObject().getDictionaryObject(COSName.CONTENTS);
            assertThat(merged).isInstanceOf(COSStream.class);
            assertThat(((COSStream) merged).getFilters().toString()).contains("FlateDecode");
            assertThat(contents(page)).startsWith("q\nQ"); // each part is followed by a separator
        }
    }

    @Test
    @DisplayName("Pages with identical content share one stream")
    void identicalPagesShareStream() throws Exception {
        try (final var doc = new PDDocument()) {
            final var first = page(doc, "q 1 0 0 1 0 0 cm Q");
            final var second = page(doc, "q 1 0 0 1 0 0 cm Q");
            final var third = page(doc, "q Q");

            final var merger = new PageContentMerger(doc);
            merger.mergeAll();

            assertThat(merger.getUniqueStreams()).isEqualTo(2);
            assertThat(first.getCOSObject().getDictionaryObject(COSName.CONTENTS))
                    .isSameAs(second.getCOSObject().getDictionaryObject(COSName.CONTENTS))
                    .isNotSameAs(third.getCOSObject().getDictionaryObject(COSName.CONTENTS));
        }
    }

    @Test
    @DisplayName("Pages without content, or with an empty content array, are left alone")
    void pagesWithoutContentUntouched() throws Exception {
        try (final var doc = new PDDocument()) {
            final var blank = new PDPage();
            doc.addPage(blank);
            final var emptyArray = page(doc);
            emptyArray.getCOSObject().getCOSArray(COSName.CONTENTS).add(COSName.A); // not a stream

            final var merger = new PageContentMerger(doc);
            merger.mergeAll();

            assertThat(merger.getUniqueStreams()).isZero();
            assertThat(blank.getCOSObject().getItem(COSName.CONTENTS)).isNull();
            assertThat(emptyArray.getCOSObject().getDictionaryObject(COSName.CONTENTS)).isInstanceOf(COSArray.class);
        }
    }

    @Test
    @DisplayName("A single content stream is read as is")
    void readsSingleStream() throws Exception {
        try (final var doc = new PDDocument()) {
            final var page = new PDPage();
            page.getCOSObject().setItem(COSName.CONTENTS, stream(doc, "q Q"));

            assertThat(new String(new PageContent().read(page), StandardCharsets.US_ASCII)).isEqualTo("q Q");
        }
    }

    @Test
    @DisplayName("Two different pages with the same CRC32 and length keep their own content")
    void crcCollisionDoesNotSwapPages() throws Exception {
        final var first = "0 0 m 500 500 l S\n%0000".getBytes(StandardCharsets.ISO_8859_1);
        // Same length, other drawing, last 4 bytes (in a comment) chosen to collide.
        var second = Crc32Forgery.forge("0 0 m 100 700 l S\n%".getBytes(StandardCharsets.ISO_8859_1), Crc32Forgery.crc32(first));
        assertThat(second).hasSameSizeAs(first);
        try (final var doc = new PDDocument()) {
            final var page1 = new PDPage();
            final var page2 = new PDPage();
            doc.addPage(page1);
            doc.addPage(page2);
            page1.getCOSObject().setItem(COSName.CONTENTS, rawStream(doc, first));
            page2.getCOSObject().setItem(COSName.CONTENTS, rawStream(doc, second));

            new PageContentMerger(doc).mergeAll();

            assertThat(contents(page2)).contains("100 700").doesNotContain("500 500");
        }
    }

    private static COSStream rawStream(final PDDocument doc, final byte[] data) throws Exception {
        final var stream = doc.getDocument().createCOSStream();
        try (final var out = stream.createRawOutputStream()) {
            out.write(data);
        }
        return stream;
    }
}
