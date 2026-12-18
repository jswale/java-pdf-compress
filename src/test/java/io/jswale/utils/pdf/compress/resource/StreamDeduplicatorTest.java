package io.jswale.utils.pdf.compress.resource;

import io.jswale.utils.pdf.compress.Crc32Forgery;
import io.jswale.utils.pdf.compress.Limits;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSStream;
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
import java.util.List;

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

    private static COSStream rawGreyImage(final PDDocument doc, final int width, final int height, final byte[] data) throws Exception {
        final var stream = doc.getDocument().createCOSStream();
        try (final var out = stream.createRawOutputStream()) {
            out.write(data);
        }
        stream.setItem(COSName.TYPE, COSName.XOBJECT);
        stream.setItem(COSName.SUBTYPE, COSName.IMAGE);
        stream.setInt(COSName.WIDTH, width);
        stream.setInt(COSName.HEIGHT, height);
        stream.setInt(COSName.BITS_PER_COMPONENT, 8);
        stream.setItem(COSName.COLORSPACE, COSName.DEVICEGRAY);
        return stream;
    }

    /** Runs the deduplicator on two pages, each holding one image as Im0; returns the second page's image. */
    private static COSBase dedupTwo(final PDDocument doc, final COSStream first, final COSStream second) {
        final var deduplicator = new StreamDeduplicator();
        for (final var image : new COSStream[]{first, second}) {
            final var resources = new PDResources();
            final var xobjects = new COSDictionary();
            xobjects.setItem(COSName.getPDFName("Im0"), image);
            resources.getCOSObject().setItem(COSName.XOBJECT, xobjects);
            deduplicator.deduplicateResources(resources);
            if (image == second) {
                return xobjects.getDictionaryObject(COSName.getPDFName("Im0"));
            }
        }
        throw new IllegalStateException();
    }

    @Test
    @DisplayName("Two different images with the same CRC32 are not merged")
    void crcCollisionNotMerged() throws Exception {
        final var first = "1111111111112222".getBytes(StandardCharsets.US_ASCII);
        final var second = Crc32Forgery.forge("999999999999".getBytes(StandardCharsets.US_ASCII), Crc32Forgery.crc32(first));
        try (final var doc = new PDDocument()) {
            final var image = rawGreyImage(doc, 4, 4, second);
            assertThat(dedupTwo(doc, rawGreyImage(doc, 4, 4, first), image)).isSameAs(image);
        }
    }

    @Test
    @DisplayName("Same bytes with Width and Height swapped are different images")
    void swappedDimensionsNotMerged() throws Exception {
        final var data = new byte[32];
        for (var i = 0; i < data.length; i++) {
            data[i] = (byte) (i * 8);
        }
        try (final var doc = new PDDocument()) {
            final var image = rawGreyImage(doc, 8, 4, data);
            assertThat(dedupTwo(doc, rawGreyImage(doc, 4, 8, data), image)).isSameAs(image);
        }
    }

    @Test
    @DisplayName("Equal images listing their keys in another order are merged")
    void keyOrderIgnored() throws Exception {
        final var data = new byte[16];
        try (final var doc = new PDDocument()) {
            final var first = rawGreyImage(doc, 4, 4, data);
            final var second = doc.getDocument().createCOSStream();
            try (final var out = second.createRawOutputStream()) {
                out.write(data);
            }
            for (final var key : List.of(COSName.COLORSPACE, COSName.BITS_PER_COMPONENT, COSName.HEIGHT, COSName.WIDTH, COSName.SUBTYPE, COSName.TYPE)) {
                second.setItem(key, first.getItem(key));
            }
            assertThat(dedupTwo(doc, first, second)).isSameAs(first);
        }
    }

    @Test
    @DisplayName("Deeply nested forms are followed up to the limit, without overflowing the stack")
    void deepNestingStopsAtLimit() throws Exception {
        try (final var doc = new PDDocument()) {
            final var top = new PDResources();
            var parent = top.getCOSObject();
            for (var i = 0; i < 5_000; i++) {
                final var form = doc.getDocument().createCOSStream();
                form.setItem(COSName.TYPE, COSName.XOBJECT);
                form.setItem(COSName.SUBTYPE, COSName.FORM);
                final var xobjects = new COSDictionary();
                xobjects.setItem(COSName.getPDFName("Fm0"), form);
                parent.setItem(COSName.XOBJECT, xobjects);
                final var resources = new COSDictionary();
                form.setItem(COSName.RESOURCES, resources);
                parent = resources;
            }
            final var deduplicator = new StreamDeduplicator();
            deduplicator.deduplicateResources(top);
            assertThat(deduplicator.getTotalStreams()).isBetween(1, Limits.MAX_DEPTH + 1);
        }
    }

    @Test
    @org.junit.jupiter.api.Timeout(10)
    @DisplayName("Arrays that each hold the next one twice are hashed once each, not 2^60 times")
    void sharedArraysHashedOnce() throws Exception {
        COSBase next = COSInteger.ONE;
        for (var i = 0; i < 60; i++) {
            final var array = new COSArray();
            array.add(next);
            array.add(next);
            next = array;
        }
        try (final var doc = new PDDocument()) {
            final var first = rawGreyImage(doc, 4, 4, new byte[16]);
            first.setItem(COSName.getPDFName("Foo"), next);
            final var second = rawGreyImage(doc, 4, 4, new byte[16]);
            second.setItem(COSName.getPDFName("Foo"), next);
            assertThat(dedupTwo(doc, first, second)).isSameAs(first);
        }
    }

    @Test
    @DisplayName("An object too deep to hash does not later hash like a cycle, equal to any other")
    void failedHashNotLeftInProgress() throws Exception {
        try (final var doc = new PDDocument()) {
            final var masks = new COSStream[2];
            for (var m = 0; m < 2; m++) {
                masks[m] = rawGreyImage(doc, 4, 4, new byte[]{(byte) m});
                COSBase deep = COSInteger.get(m);
                for (var i = 0; i <= Limits.MAX_DEPTH; i++) {
                    final var array = new COSArray();
                    array.add(deep);
                    deep = array;
                }
                masks[m].setItem(COSName.getPDFName("Foo"), deep);
            }
            final var first = rawGreyImage(doc, 4, 4, new byte[16]);
            first.setItem(COSName.SMASK, masks[0]);
            final var second = rawGreyImage(doc, 4, 4, new byte[16]);
            second.setItem(COSName.SMASK, masks[1]);

            final var deduplicator = new StreamDeduplicator();
            final var resources = new PDResources();
            final var xobjects = new COSDictionary();
            xobjects.setItem(COSName.getPDFName("M0"), masks[0]);
            xobjects.setItem(COSName.getPDFName("M1"), masks[1]);
            xobjects.setItem(COSName.getPDFName("Im0"), first);
            xobjects.setItem(COSName.getPDFName("Im1"), second);
            resources.getCOSObject().setItem(COSName.XOBJECT, xobjects);
            deduplicator.deduplicateResources(resources);

            assertThat(xobjects.getDictionaryObject(COSName.getPDFName("Im1"))).isSameAs(second);
        }
    }
}
