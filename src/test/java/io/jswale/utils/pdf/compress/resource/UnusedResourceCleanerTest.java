package io.jswale.utils.pdf.compress.resource;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.common.PDStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("UnusedResourceCleaner")
class UnusedResourceCleanerTest {

    private static File samplePdf(final int index) {
        return new File(UnusedResourceCleanerTest.class.getResource("/pdf/sample" + index + ".pdf").getFile());
    }

    private static PDResources initResources(final PDPage page) {
        final var resources = new PDResources();
        page.setResources(resources);
        return resources;
    }

    @Test
    @DisplayName("Font declared in resources but unreferenced in empty content stream is removed")
    void unreferencedFontInEmptyPageIsRemoved() throws Exception {
        try (final var doc = new PDDocument()) {
            final var page = new PDPage();
            doc.addPage(page);

            final var fontEntry = new COSDictionary();
            fontEntry.setItem(COSName.TYPE, COSName.FONT);
            fontEntry.setItem(COSName.BASE_FONT, COSName.getPDFName("Helvetica"));
            fontEntry.setItem(COSName.SUBTYPE, COSName.getPDFName("Type1"));

            final var fontsDict = new COSDictionary();
            fontsDict.setItem(COSName.getPDFName("F1"), fontEntry);
            initResources(page).getCOSObject().setItem(COSName.FONT, fontsDict);

            final var cleaner = new UnusedResourceCleaner();
            cleaner.cleanPage(page);

            assertThat(cleaner.getRemovedFonts()).isEqualTo(1);
            assertThat(cleaner.getRemovedTotal()).isGreaterThanOrEqualTo(1);
        }
    }

    @Test
    @DisplayName("Multiple unreferenced fonts in empty page are all removed")
    void multipleUnreferencedFontsAreAllRemoved() throws Exception {
        try (final var doc = new PDDocument()) {
            final var page = new PDPage();
            doc.addPage(page);

            final var fontsDict = new COSDictionary();
            for (final var name : new String[]{"F1", "F2", "F3"}) {
                final var fontEntry = new COSDictionary();
                fontEntry.setItem(COSName.TYPE, COSName.FONT);
                fontEntry.setItem(COSName.BASE_FONT, COSName.getPDFName("Helvetica"));
                fontEntry.setItem(COSName.SUBTYPE, COSName.getPDFName("Type1"));
                fontsDict.setItem(COSName.getPDFName(name), fontEntry);
            }
            initResources(page).getCOSObject().setItem(COSName.FONT, fontsDict);

            final var cleaner = new UnusedResourceCleaner();
            cleaner.cleanPage(page);

            assertThat(cleaner.getRemovedFonts()).isEqualTo(3);
        }
    }

    @Test
    @DisplayName("Page with no resources is handled without error")
    void pageWithNullResourcesHandledGracefully() throws Exception {
        final var page = new PDPage();
        // No resources set; getResources() returns a default empty PDResources

        final var cleaner = new UnusedResourceCleaner();
        cleaner.cleanPage(page);

        assertThat(cleaner.getRemovedTotal()).isEqualTo(0);
    }

    @Test
    @DisplayName("removedTotal is non-negative after cleaning a real sample PDF")
    void realSamplePdfCleanedWithoutError() throws Exception {
        try (final var doc = Loader.loadPDF(samplePdf(1))) {
            final var cleaner = new UnusedResourceCleaner();
            for (final var page : doc.getPages()) {
                cleaner.cleanPage(page);
            }
            assertThat(cleaner.getRemovedTotal()).isGreaterThanOrEqualTo(0);
        }
    }

    @Test
    @DisplayName("Cleaner accumulates removedTotal across multiple pages")
    void removedTotalAccumulatesAcrossPages() throws Exception {
        try (final var doc = new PDDocument()) {
            // Two pages each with one unreferenced font
            for (var i = 0; i < 2; i++) {
                final var page = new PDPage();
                doc.addPage(page);

                final var fontEntry = new COSDictionary();
                fontEntry.setItem(COSName.TYPE, COSName.FONT);
                fontEntry.setItem(COSName.BASE_FONT, COSName.getPDFName("Courier"));
                fontEntry.setItem(COSName.SUBTYPE, COSName.getPDFName("Type1"));

                final var fontsDict = new COSDictionary();
                fontsDict.setItem(COSName.getPDFName("F1"), fontEntry);
                initResources(page).getCOSObject().setItem(COSName.FONT, fontsDict);
            }

            final var cleaner = new UnusedResourceCleaner();
            for (final var page : doc.getPages()) {
                cleaner.cleanPage(page);
            }

            assertThat(cleaner.getRemovedFonts()).isEqualTo(2);
            assertThat(cleaner.getRemovedTotal()).isGreaterThanOrEqualTo(2);
        }
    }

    @Test
    @DisplayName("XObject declared but unreferenced in empty content stream is removed")
    void unreferencedXObjectInEmptyPageIsRemoved() throws Exception {
        try (final var doc = new PDDocument()) {
            final var page = new PDPage();
            doc.addPage(page);

            final var xobjEntry = new COSDictionary();
            xobjEntry.setItem(COSName.TYPE, COSName.XOBJECT);
            xobjEntry.setItem(COSName.SUBTYPE, COSName.getPDFName("Image"));

            final var xobjDict = new COSDictionary();
            xobjDict.setItem(COSName.getPDFName("Im1"), xobjEntry);
            initResources(page).getCOSObject().setItem(COSName.XOBJECT, xobjDict);

            final var cleaner = new UnusedResourceCleaner();
            cleaner.cleanPage(page);

            assertThat(cleaner.getRemovedXObjects()).isEqualTo(1);
        }
    }

    private static void setContent(final PDDocument doc, final PDPage page, final String content) throws Exception {
        page.setContents(new org.apache.pdfbox.pdmodel.common.PDStream(doc,
                new java.io.ByteArrayInputStream(content.getBytes(java.nio.charset.StandardCharsets.US_ASCII))));
    }

    @Test
    @DisplayName("Resources shared by several pages keep what any of them uses")
    void sharedResourcesKeepFontsOfEveryPage() throws Exception {
        try (final var doc = new PDDocument()) {
            final var shared = new PDResources();
            final var fontsDict = new COSDictionary();
            for (final var key : new String[]{"F1", "F2", "F3"}) {
                final var font = new COSDictionary();
                font.setItem(COSName.TYPE, COSName.FONT);
                fontsDict.setItem(COSName.getPDFName(key), font);
            }
            shared.getCOSObject().setItem(COSName.FONT, fontsDict);

            final var page1 = new PDPage();
            final var page2 = new PDPage();
            doc.addPage(page1);
            doc.addPage(page2);
            page1.setResources(shared);
            page2.setResources(shared);
            setContent(doc, page1, "BT /F1 12 Tf (a) Tj ET");
            setContent(doc, page2, "BT /F2 12 Tf (b) Tj ET");

            final var cleaner = new UnusedResourceCleaner();
            cleaner.cleanPages(doc.getPages());

            assertThat(fontsDict.keySet()).containsExactlyInAnyOrder(COSName.getPDFName("F1"), COSName.getPDFName("F2"));
            assertThat(cleaner.getRemovedFonts()).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("Colour space named by an inline image is kept")
    void inlineImageColorSpaceIsKept() throws Exception {
        try (final var doc = new PDDocument()) {
            final var page = new PDPage();
            doc.addPage(page);
            final var colorSpaces = new COSDictionary();
            colorSpaces.setItem(COSName.getPDFName("CS0"), COSName.DEVICERGB);
            initResources(page).getCOSObject().setItem(COSName.COLORSPACE, colorSpaces);
            setContent(doc, page, "q 10 0 0 10 0 0 cm BI /W 1 /H 1 /BPC 8 /CS /CS0 ID \u0000\u0000\u0000 EI Q");

            new UnusedResourceCleaner().cleanPage(page);

            assertThat(colorSpaces.containsKey(COSName.getPDFName("CS0"))).isTrue();
        }
    }

    private static final COSName F1 = COSName.getPDFName("F1");
    private static final COSName F2 = COSName.getPDFName("F2");
    private static final COSName FM0 = COSName.getPDFName("Fm0");

    /** A page drawing form Fm0, the form showing text in F1; the page declares F1 and an unused F2. */
    private static PDFormXObject pageWithTextForm(final PDDocument doc) throws Exception {
        final var page = new PDPage();
        doc.addPage(page);
        final var resources = initResources(page);
        resources.put(F1, new PDType1Font(Standard14Fonts.FontName.HELVETICA));
        resources.put(F2, new PDType1Font(Standard14Fonts.FontName.COURIER));
        setContent(doc, page, "q /Fm0 Do Q");
        final var form = new PDFormXObject(new PDStream(doc, new ByteArrayInputStream(
                "BT /F1 12 Tf (Hello) Tj ET".getBytes(StandardCharsets.US_ASCII))));
        form.setBBox(new PDRectangle(0, 0, 100, 100));
        resources.put(FM0, form);
        return form;
    }

    private static COSDictionary pageFonts(final PDDocument doc) {
        return doc.getPage(0).getResources().getCOSObject().getCOSDictionary(COSName.FONT);
    }

    @Test
    @DisplayName("A form without /Resources uses the page's: its fonts are kept")
    void formWithoutResourcesKeepsPageFonts() throws Exception {
        try (final var doc = new PDDocument()) {
            pageWithTextForm(doc).getCOSObject().removeItem(COSName.RESOURCES);

            new UnusedResourceCleaner().cleanPages(doc.getPages());

            assertThat(pageFonts(doc).keySet()).containsExactly(F1);
        }
    }

    @Test
    @DisplayName("A form given the page's /Resources dictionary keeps what it uses")
    void formSharingPageResourcesKeepsFonts() throws Exception {
        try (final var doc = new PDDocument()) {
            pageWithTextForm(doc).getCOSObject().setItem(COSName.RESOURCES, doc.getPage(0).getResources().getCOSObject());

            new UnusedResourceCleaner().cleanPages(doc.getPages());

            assertThat(pageFonts(doc).keySet()).containsExactly(F1);
        }
    }

    @Test
    @DisplayName("A form sharing only the page's /Font dictionary keeps the fonts it uses")
    void formSharingFontDictionaryKeepsFonts() throws Exception {
        try (final var doc = new PDDocument()) {
            final var form = pageWithTextForm(doc);
            final var own = new COSDictionary();
            own.setItem(COSName.FONT, pageFonts(doc));
            form.getCOSObject().setItem(COSName.RESOURCES, own);

            new UnusedResourceCleaner().cleanPages(doc.getPages());

            assertThat(pageFonts(doc).keySet()).containsExactly(F1);
        }
    }

    @Test
    @DisplayName("A form with its own resources does not keep the page's fonts")
    void formWithOwnResourcesIgnored() throws Exception {
        try (final var doc = new PDDocument()) {
            final var form = pageWithTextForm(doc);
            form.setResources(new PDResources());
            form.getResources().put(F1, new PDType1Font(Standard14Fonts.FontName.HELVETICA));

            new UnusedResourceCleaner().cleanPages(doc.getPages());

            assertThat(pageFonts(doc).keySet()).isEmpty();
            assertThat(doc.getPage(0).getResources().getCOSObject().getCOSDictionary(COSName.XOBJECT).keySet()).containsExactly(FM0);
        }
    }

    @Test
    @DisplayName("A form that cannot be read keeps every page resource")
    void unreadableFormKeepsEverything() throws Exception {
        try (final var doc = new PDDocument()) {
            final var form = pageWithTextForm(doc);
            form.getCOSObject().removeItem(COSName.RESOURCES);
            form.getCOSObject().setItem(COSName.FILTER, COSName.getPDFName("NoSuchDecode"));

            new UnusedResourceCleaner().cleanPages(doc.getPages());

            assertThat(pageFonts(doc).keySet()).containsExactlyInAnyOrder(F1, F2);
        }
    }

    @Test
    @DisplayName("Default colour spaces apply without being named: they are kept")
    void defaultColourSpacesKept() throws Exception {
        try (final var doc = new PDDocument()) {
            final var page = new PDPage();
            doc.addPage(page);
            initResources(page);
            setContent(doc, page, "1 0 0 rg 0 0 10 10 re f");
            final var colourSpaces = new COSDictionary();
            colourSpaces.setItem(COSName.getPDFName("DefaultRGB"), COSName.DEVICERGB);
            colourSpaces.setItem(COSName.getPDFName("DefaultGray"), COSName.DEVICEGRAY);
            colourSpaces.setItem(COSName.getPDFName("CS0"), COSName.DEVICECMYK);
            page.getResources().getCOSObject().setItem(COSName.COLORSPACE, colourSpaces);

            new UnusedResourceCleaner().cleanPage(page);

            assertThat(colourSpaces.keySet()).extracting(COSName::getName).containsExactlyInAnyOrder("DefaultRGB", "DefaultGray");
        }
    }
}
