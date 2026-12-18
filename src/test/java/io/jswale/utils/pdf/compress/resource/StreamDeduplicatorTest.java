package io.jswale.utils.pdf.compress.resource;

import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSInteger;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("StreamDeduplicator")
class StreamDeduplicatorTest {

    private static void initResources(final PDPage page) {
        page.setResources(new PDResources());
    }

    /** Creates a solid-colour 4x4 BufferedImage. */
    private static BufferedImage solidImage(final int rgb) {
        final var img = new BufferedImage(4, 4, BufferedImage.TYPE_INT_RGB);
        for (var x = 0; x < 4; x++) {
            for (var y = 0; y < 4; y++) {
                img.setRGB(x, y, rgb);
            }
        }
        return img;
    }

    @Test
    @DisplayName("Identical images on two pages are deduplicated")
    void identicalImagesAcrossPagesAreDeduplicated() throws Exception {
        try (final var doc = new PDDocument()) {
            final var page1 = new PDPage();
            final var page2 = new PDPage();
            doc.addPage(page1);
            doc.addPage(page2);
            initResources(page1);
            initResources(page2);

            final var redImage = solidImage(0xFF0000);
            final var img1 = LosslessFactory.createFromImage(doc, redImage);
            final var img2 = LosslessFactory.createFromImage(doc, redImage);

            page1.getResources().put(org.apache.pdfbox.cos.COSName.getPDFName("Im1"), img1);
            page2.getResources().put(org.apache.pdfbox.cos.COSName.getPDFName("Im1"), img2);

            final var deduplicator = new StreamDeduplicator();
            deduplicator.deduplicateResources(page1.getResources());
            deduplicator.deduplicateResources(page2.getResources());

            assertThat(deduplicator.getDeduplicatedStreams()).isGreaterThan(0);
            assertThat(deduplicator.getSavedBytes()).isGreaterThan(0);
        }
    }

    @Test
    @DisplayName("Distinct images are not deduplicated")
    void distinctImagesAreNotDeduplicated() throws Exception {
        try (final var doc = new PDDocument()) {
            final var page1 = new PDPage();
            final var page2 = new PDPage();
            doc.addPage(page1);
            doc.addPage(page2);

            initResources(page1);
            initResources(page2);

            final var img1 = LosslessFactory.createFromImage(doc, solidImage(0xFF0000));
            final var img2 = LosslessFactory.createFromImage(doc, solidImage(0x0000FF));

            page1.getResources().put(org.apache.pdfbox.cos.COSName.getPDFName("Im1"), img1);
            page2.getResources().put(org.apache.pdfbox.cos.COSName.getPDFName("Im1"), img2);

            final var deduplicator = new StreamDeduplicator();
            deduplicator.deduplicateResources(page1.getResources());
            deduplicator.deduplicateResources(page2.getResources());

            assertThat(deduplicator.getDeduplicatedStreams()).isEqualTo(0);
            assertThat(deduplicator.getSavedBytes()).isEqualTo(0);
        }
    }

    @Test
    @DisplayName("totalStreams counts every XObject visited")
    void totalStreamsCountsEveryXObjectVisited() throws Exception {
        try (final var doc = new PDDocument()) {
            final var page = new PDPage();
            doc.addPage(page);
            initResources(page);

            page.getResources().put(org.apache.pdfbox.cos.COSName.getPDFName("Im1"),
                    LosslessFactory.createFromImage(doc, solidImage(0xFF0000)));
            page.getResources().put(org.apache.pdfbox.cos.COSName.getPDFName("Im2"),
                    LosslessFactory.createFromImage(doc, solidImage(0x00FF00)));

            final var deduplicator = new StreamDeduplicator();
            deduplicator.deduplicateResources(page.getResources());

            assertThat(deduplicator.getTotalStreams()).isEqualTo(2);
        }
    }

    @Test
    @DisplayName("deduplicatedStreams counter reflects the number of replaced references")
    void deduplicatedStreamsCounterIsAccurate() throws Exception {
        try (final var doc = new PDDocument()) {
            // Three pages, same image on all three → 2 duplicates
            final var page1 = new PDPage();
            final var page2 = new PDPage();
            final var page3 = new PDPage();
            doc.addPage(page1);
            doc.addPage(page2);
            doc.addPage(page3);
            initResources(page1);
            initResources(page2);
            initResources(page3);

            final var blueImage = solidImage(0x0000FF);
            page1.getResources().put(org.apache.pdfbox.cos.COSName.getPDFName("Im1"),
                    LosslessFactory.createFromImage(doc, blueImage));
            page2.getResources().put(org.apache.pdfbox.cos.COSName.getPDFName("Im1"),
                    LosslessFactory.createFromImage(doc, blueImage));
            page3.getResources().put(org.apache.pdfbox.cos.COSName.getPDFName("Im1"),
                    LosslessFactory.createFromImage(doc, blueImage));

            final var deduplicator = new StreamDeduplicator();
            deduplicator.deduplicateResources(page1.getResources());
            deduplicator.deduplicateResources(page2.getResources());
            deduplicator.deduplicateResources(page3.getResources());

            assertThat(deduplicator.getDeduplicatedStreams()).isEqualTo(2);
            assertThat(deduplicator.getSavedBytes()).isGreaterThan(0);
        }
    }

    @Test
    @DisplayName("Page with no XObject dictionary is handled without error")
    void pageWithNoXObjectsHandledGracefully() throws Exception {
        try (final var doc = new PDDocument()) {
            final var page = new PDPage();
            doc.addPage(page);
            // No XObjects added — resources dict has no /XObject sub-dict

            final var deduplicator = new StreamDeduplicator();
            deduplicator.deduplicateResources(page.getResources());

            assertThat(deduplicator.getTotalStreams()).isEqualTo(0);
            assertThat(deduplicator.getDeduplicatedStreams()).isEqualTo(0);
        }
    }

    @Test
    @DisplayName("Null resources argument is handled without error")
    void nullResourcesHandledGracefully() {
        final var deduplicator = new StreamDeduplicator();
        deduplicator.deduplicateResources(null);

        assertThat(deduplicator.getTotalStreams()).isEqualTo(0);
        assertThat(deduplicator.getDeduplicatedStreams()).isEqualTo(0);
    }

    @Test
    @DisplayName("Forms with the same content but different resources are not deduplicated")
    void formsWithDifferentResourcesAreNotDeduplicated() throws Exception {
        try (final var doc = new PDDocument()) {
            final var page1 = new PDPage();
            final var page2 = new PDPage();
            doc.addPage(page1);
            doc.addPage(page2);
            initResources(page1);
            initResources(page2);

            final var imName = org.apache.pdfbox.cos.COSName.getPDFName("Im0");
            final var formName = org.apache.pdfbox.cos.COSName.getPDFName("Fm0");
            final var colours = new int[]{0xFF0000, 0x00FF00};
            final var pages = new PDPage[]{page1, page2};
            for (var i = 0; i < 2; i++) {
                final var form = new org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject(doc);
                try (final var out = form.getCOSObject().createOutputStream()) {
                    out.write("/Im0 Do".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                }
                form.setResources(new PDResources());
                form.getResources().put(imName, LosslessFactory.createFromImage(doc, solidImage(colours[i])));
                pages[i].getResources().put(formName, form);
            }

            final var deduplicator = new StreamDeduplicator();
            deduplicator.deduplicateResources(page1.getResources());
            deduplicator.deduplicateResources(page2.getResources());

            assertThat(deduplicator.getDeduplicatedStreams()).isZero();
            assertThat(page1.getResources().getXObject(formName).getCOSObject())
                    .isNotSameAs(page2.getResources().getXObject(formName).getCOSObject());
        }
    }

    /** A Type0 font dictionary as found on one page, with its own copies of every stream. */
    private static COSDictionary type0Font(final PDDocument doc, final byte[] fontBytes, final byte[] cidToGid) throws Exception {
        final var fontFile = doc.getDocument().createCOSStream();
        try (final var out = fontFile.createOutputStream()) {
            out.write(fontBytes);
        }
        final var descriptor = new COSDictionary();
        descriptor.setItem(COSName.TYPE, COSName.FONT_DESC);
        descriptor.setItem(COSName.FONT_FILE2, fontFile);
        // A self reference: the structural hash must not loop on it.
        fontFile.setItem(COSName.getPDFName("Self"), fontFile);
        final var cidToGidStream = doc.getDocument().createCOSStream();
        try (final var out = cidToGidStream.createOutputStream()) {
            out.write(cidToGid);
        }
        final var cidFont = new COSDictionary();
        cidFont.setItem(COSName.FONT_DESC, descriptor);
        cidFont.setItem(COSName.CID_TO_GID_MAP, cidToGidStream);
        final var widths = new COSArray();
        widths.add(COSInteger.get(1));
        widths.add(COSInteger.get(500));
        cidToGidStream.setItem(COSName.getPDFName("Widths"), widths); // arrays take part in the hash
        final var descendants = new COSArray();
        descendants.add(cidFont);
        descendants.add(COSName.A); // not a dictionary: ignored
        final var font = new COSDictionary();
        font.setItem(COSName.SUBTYPE, COSName.TYPE0);
        font.setItem(COSName.DESCENDANT_FONTS, descendants);
        return font;
    }

    @Test
    @DisplayName("Type0 font files and CIDToGIDMap streams are shared across pages")
    void type0FontStreamsAreDeduplicated() throws Exception {
        try (final var doc = new PDDocument()) {
            final var fontBytes = "fake truetype".getBytes(StandardCharsets.US_ASCII);
            final var cidToGid = new byte[]{0, 1, 0, 2};
            final var deduplicator = new StreamDeduplicator();
            final var fonts = new COSDictionary[2];
            for (var i = 0; i < 2; i++) {
                fonts[i] = type0Font(doc, fontBytes, cidToGid);
                final var resources = new PDResources();
                final var fontDict = new COSDictionary();
                fontDict.setItem(COSName.getPDFName("F1"), fonts[i]);
                fontDict.setItem(COSName.getPDFName("F2"), COSName.A); // not a font dictionary: ignored
                resources.getCOSObject().setItem(COSName.FONT, fontDict);
                deduplicator.deduplicateResources(resources);
            }

            assertThat(deduplicator.getDeduplicatedStreams()).isEqualTo(2);
            final var first = cidFont(fonts[0]);
            final var second = cidFont(fonts[1]);
            assertThat(second.getDictionaryObject(COSName.CID_TO_GID_MAP)).isSameAs(first.getDictionaryObject(COSName.CID_TO_GID_MAP));
            assertThat(second.getCOSDictionary(COSName.FONT_DESC).getDictionaryObject(COSName.FONT_FILE2))
                    .isSameAs(first.getCOSDictionary(COSName.FONT_DESC).getDictionaryObject(COSName.FONT_FILE2));
        }
    }

    private static COSDictionary cidFont(final COSDictionary type0) {
        return (COSDictionary) type0.getCOSArray(COSName.DESCENDANT_FONTS).getObject(0);
    }
}
