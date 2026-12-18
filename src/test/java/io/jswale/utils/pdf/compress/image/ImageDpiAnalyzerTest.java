package io.jswale.utils.pdf.compress.image;

import org.junit.jupiter.api.Timeout;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.common.PDStream;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.IdentityHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

@DisplayName("ImageDpiAnalyzer")
class ImageDpiAnalyzerTest {

    private static final COSName IM0 = COSName.getPDFName("Im0");
    private static final COSName FM0 = COSName.getPDFName("Fm0");

    private static PDImageXObject image(final PDDocument doc, final int width, final int height) throws Exception {
        return LosslessFactory.createFromImage(doc, new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB));
    }

    private static PDPage page(final PDDocument doc, final PDResources resources, final String content) throws Exception {
        final var page = new PDPage();
        doc.addPage(page);
        page.setResources(resources);
        final var stream = new PDStream(doc, new ByteArrayInputStream(content.getBytes(StandardCharsets.US_ASCII)));
        page.getCOSObject().setItem(COSName.CONTENTS, stream.getCOSObject());
        return page;
    }

    private static boolean hasImage(final COSDictionary resources) {
        return ImageDpiAnalyzer.hasImage(resources, Collections.newSetFromMap(new IdentityHashMap<>()));
    }

    @Test
    @DisplayName("Effective DPI comes from the CTM the image is drawn with")
    void dpiFromCtm() throws Exception {
        try (final var doc = new PDDocument()) {
            final var image = image(doc, 300, 150);
            final var resources = new PDResources();
            resources.put(IM0, image);
            // 300 px over 144 pt (2 inches) = 150 DPI; 150 px over 36 pt (0.5 inch) = 300 DPI: the minimum wins.
            final var page = page(doc, resources, "q 144 0 0 36 0 0 cm /Im0 Do Q");

            final var analyzer = new ImageDpiAnalyzer();
            analyzer.analyzePage(page);

            assertThat(analyzer.getMinEffectiveDpiMap().get(image.getCOSObject())).isCloseTo(150f, within(0.01f));
        }
    }

    @Test
    @DisplayName("An image drawn twice keeps its lowest DPI")
    void minimumAcrossOccurrences() throws Exception {
        try (final var doc = new PDDocument()) {
            final var image = image(doc, 300, 300);
            final var resources = new PDResources();
            resources.put(IM0, image);
            final var analyzer = new ImageDpiAnalyzer();
            analyzer.analyzePage(page(doc, resources, "q 72 0 0 72 0 0 cm /Im0 Do Q"));    // 300 DPI
            analyzer.analyzePage(page(doc, resources, "q 288 0 0 288 0 0 cm /Im0 Do Q"));  // 75 DPI

            assertThat(analyzer.getMinEffectiveDpiMap().get(image.getCOSObject())).isCloseTo(75f, within(0.01f));
        }
    }

    @Test
    @DisplayName("Images drawn inside a form XObject are analysed with the combined CTM")
    void imageInsideForm() throws Exception {
        try (final var doc = new PDDocument()) {
            final var image = image(doc, 200, 200);
            final var form = new PDFormXObject(new PDStream(doc, new ByteArrayInputStream(
                    "q 1 0 0 1 0 0 cm /Im0 Do Q".getBytes(StandardCharsets.US_ASCII))));
            form.setResources(new PDResources());
            form.getResources().put(IM0, image);
            form.setBBox(new org.apache.pdfbox.pdmodel.common.PDRectangle(0, 0, 1, 1));
            final var resources = new PDResources();
            resources.put(FM0, form);
            final var page = page(doc, resources, "q 144 0 0 144 0 0 cm /Fm0 Do Q");

            final var analyzer = new ImageDpiAnalyzer();
            analyzer.analyzePage(page);

            assertThat(analyzer.getMinEffectiveDpiMap().get(image.getCOSObject())).isCloseTo(100f, within(0.01f));
        }
    }

    @Test
    @DisplayName("Pages without images or resources are skipped")
    void pagesWithoutImagesAreSkipped() throws Exception {
        try (final var doc = new PDDocument()) {
            final var analyzer = new ImageDpiAnalyzer();
            final var noResources = new PDPage();
            doc.addPage(noResources);
            noResources.getCOSObject().removeItem(COSName.RESOURCES);
            analyzer.analyzePage(noResources);
            analyzer.analyzePage(page(doc, new PDResources(), "q Q"));

            assertThat(analyzer.getMinEffectiveDpiMap()).isEmpty();
        }
    }

    @Test
    @DisplayName("A degenerate CTM (zero size) records nothing")
    void zeroSizeCtmIgnored() throws Exception {
        try (final var doc = new PDDocument()) {
            final var resources = new PDResources();
            resources.put(IM0, image(doc, 10, 10));
            final var analyzer = new ImageDpiAnalyzer();
            analyzer.analyzePage(page(doc, resources, "q 0 0 0 0 0 0 cm /Im0 Do Q"));

            assertThat(analyzer.getMinEffectiveDpiMap()).isEmpty();
        }
    }

    @Test
    @DisplayName("hasImage finds images directly or through nested forms, and survives cycles")
    void hasImage() throws Exception {
        try (final var doc = new PDDocument()) {
            assertThat(hasImage(null)).isFalse();
            assertThat(hasImage(new COSDictionary())).isFalse();

            final var direct = new PDResources();
            direct.put(IM0, image(doc, 1, 1));
            assertThat(hasImage(direct.getCOSObject())).isTrue();

            final var form = new PDFormXObject(new PDStream(doc));
            form.setResources(direct);
            final var viaForm = new PDResources();
            viaForm.put(FM0, form);
            assertThat(hasImage(viaForm.getCOSObject())).isTrue();

            // A form whose resources point back to itself, without any image.
            final var cyclic = new PDFormXObject(new PDStream(doc));
            final var cyclicResources = new PDResources();
            cyclicResources.put(FM0, cyclic);
            cyclic.setResources(cyclicResources);
            assertThat(hasImage(cyclicResources.getCOSObject())).isFalse();

            // Non-stream entries are ignored.
            final var xobjects = new COSDictionary();
            xobjects.setItem(IM0, new COSDictionary());
            final var odd = new COSDictionary();
            odd.setItem(COSName.XOBJECT, xobjects);
            assertThat(hasImage(odd)).isFalse();
        }
    }

    private static PDFormXObject form(final PDDocument doc, final String content, final COSName name, final org.apache.pdfbox.pdmodel.graphics.PDXObject drawn) throws Exception {
        final var form = new PDFormXObject(new PDStream(doc, new ByteArrayInputStream(content.getBytes(StandardCharsets.US_ASCII))));
        form.setResources(new PDResources());
        form.getResources().put(name, drawn);
        form.setBBox(new org.apache.pdfbox.pdmodel.common.PDRectangle(0, 0, 1, 1));
        return form;
    }

    @Test
    @Timeout(10)
    @DisplayName("Forms that each draw the next one 100 times, 6 levels deep, are not expanded 10^12 times")
    void billionLaughs() throws Exception {
        try (final var doc = new PDDocument()) {
            final var image = image(doc, 300, 300);
            org.apache.pdfbox.pdmodel.graphics.PDXObject next = image;
            for (var level = 0; level < 6; level++) {
                next = form(doc, "/N Do ".repeat(100), COSName.getPDFName("N"), next);
            }
            final var resources = new PDResources();
            resources.put(FM0, (PDFormXObject) next);
            final var analyzer = new ImageDpiAnalyzer();
            analyzer.analyzePage(page(doc, resources, "q 72 0 0 72 0 0 cm /Fm0 Do Q"));

            assertThat(analyzer.getMinEffectiveDpiMap().get(image.getCOSObject())).isCloseTo(300f, within(0.01f));
        }
    }

    @Test
    @DisplayName("An image inside a form that cannot be read is never downscaled")
    void unreadableFormNeverDownscales() throws Exception {
        try (final var doc = new PDDocument()) {
            final var image = image(doc, 300, 300);
            final var form = form(doc, "/Im0 Do", IM0, image);
            form.getCOSObject().setItem(COSName.FILTER, COSName.getPDFName("NoSuchDecode"));
            final var resources = new PDResources();
            resources.put(FM0, form);
            final var analyzer = new ImageDpiAnalyzer();
            analyzer.analyzePage(page(doc, resources, "q 72 0 0 72 0 0 cm /Fm0 Do Q"));

            assertThat(analyzer.getMinEffectiveDpiMap().get(image.getCOSObject())).isZero();
        }
    }

    @Test
    @DisplayName("An image on a page whose content cannot be read is never downscaled")
    void unreadablePageNeverDownscales() throws Exception {
        try (final var doc = new PDDocument()) {
            final var image = image(doc, 300, 300);
            final var resources = new PDResources();
            resources.put(IM0, image);
            final var page = page(doc, resources, "q 72 0 0 72 0 0 cm /Im0 Do Q");
            page.getCOSObject().getCOSStream(COSName.CONTENTS).setItem(COSName.FILTER, COSName.getPDFName("NoSuchDecode"));
            final var analyzer = new ImageDpiAnalyzer();
            analyzer.analyzePage(page);

            assertThat(analyzer.getMinEffectiveDpiMap().get(image.getCOSObject())).isZero();
        }
    }
}
