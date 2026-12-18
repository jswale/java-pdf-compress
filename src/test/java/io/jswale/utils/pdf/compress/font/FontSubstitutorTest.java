package io.jswale.utils.pdf.compress.font;

import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSInteger;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDResources;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("FontSubstitutor")
class FontSubstitutorTest {

    private static PDDocument docWithFont(final String baseFontName) {
        final var doc = new PDDocument();
        final var page = new PDPage();
        doc.addPage(page);
        addFontToPage(page, "F1", baseFontName);
        return doc;
    }

    private static void addFontToPage(final PDPage page, final String resourceKey, final String baseFontName) {
        final var fontEntry = new COSDictionary();
        fontEntry.setItem(COSName.TYPE, COSName.FONT);
        fontEntry.setItem(COSName.SUBTYPE, COSName.getPDFName("TrueType"));
        fontEntry.setItem(COSName.BASE_FONT, COSName.getPDFName(baseFontName));

        final var fontsDict = new COSDictionary();
        fontsDict.setItem(COSName.getPDFName(resourceKey), fontEntry);

        final var resources = new PDResources();
        page.setResources(resources);
        resources.getCOSObject().setItem(COSName.FONT, fontsDict);
    }

    private static COSDictionary getFontFromPage(final PDPage page, final String resourceKey) {
        final var resources = page.getResources();
        assertThat(resources).as("page resources").isNotNull();
        final var fontsDict = resources.getCOSObject().getCOSDictionary(COSName.FONT);
        return (COSDictionary) fontsDict.getDictionaryObject(COSName.getPDFName(resourceKey));
    }

    @Test
    @DisplayName("ArialMT is substituted with Helvetica")
    void arialMtSubstitutedToHelvetica() throws Exception {
        try (final var doc = docWithFont("ArialMT")) {
            final var substitutor = new FontSubstitutor();
            substitutor.substitute(doc);

            final var font = getFontFromPage(doc.getPage(0), "F1");
            assertThat(font.getNameAsString(COSName.BASE_FONT)).isEqualTo("Helvetica");
            assertThat(font.getNameAsString(COSName.SUBTYPE)).isEqualTo("Type1");
            assertThat(substitutor.getSubstitutedFonts()).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("Subset prefix ABCDEF+ArialMT is stripped and ArialMT is substituted")
    void subsetPrefixIsStrippedBeforeSubstitution() throws Exception {
        try (final var doc = docWithFont("ABCDEF+ArialMT")) {
            final var substitutor = new FontSubstitutor();
            substitutor.substitute(doc);

            final var font = getFontFromPage(doc.getPage(0), "F1");
            assertThat(font.getNameAsString(COSName.BASE_FONT)).isEqualTo("Helvetica");
            assertThat(substitutor.getSubstitutedFonts()).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("Fonts narrower or wider than their standard counterpart are kept: Helvetica glyphs would overlap")
    void otherMetricsKept() throws Exception {
        for (final var name : java.util.List.of("Calibri", "Verdana-Bold", "Georgia", "Consolas", "ArialNarrow")) {
            try (final var doc = docWithFont(name)) {
                final var substitutor = new FontSubstitutor();
                substitutor.substitute(doc);

                assertThat(getFontFromPage(doc.getPage(0), "F1").getNameAsString(COSName.BASE_FONT)).as(name).isEqualTo(name);
                assertThat(substitutor.getSubstitutedFonts()).isZero();
            }
        }
    }

    @Test
    @DisplayName("PostScript and Windows names of the same family are substituted alike")
    void nameVariants() throws Exception {
        for (final var entry : java.util.Map.of("Arial,BoldItalic", "Helvetica-BoldOblique", "TimesNewRomanPS-BoldMT", "Times-Bold",
                "CourierNewPSMT", "Courier", "CourierNewPS-ItalicMT", "Courier-Oblique").entrySet()) {
            try (final var doc = docWithFont(entry.getKey())) {
                new FontSubstitutor().substitute(doc);
                assertThat(getFontFromPage(doc.getPage(0), "F1").getNameAsString(COSName.BASE_FONT)).as(entry.getKey()).isEqualTo(entry.getValue());
            }
        }
    }

    @Test
    @DisplayName("TimesNewRomanPSMT is substituted with Times-Roman")
    void timesNewRomanSubstitutedToTimesRoman() throws Exception {
        try (final var doc = docWithFont("TimesNewRomanPSMT")) {
            final var substitutor = new FontSubstitutor();
            substitutor.substitute(doc);

            final var font = getFontFromPage(doc.getPage(0), "F1");
            assertThat(font.getNameAsString(COSName.BASE_FONT)).isEqualTo("Times-Roman");
            assertThat(substitutor.getSubstitutedFonts()).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("CourierNew is substituted with Courier")
    void courierNewSubstitutedToCourier() throws Exception {
        try (final var doc = docWithFont("CourierNew")) {
            final var substitutor = new FontSubstitutor();
            substitutor.substitute(doc);

            final var font = getFontFromPage(doc.getPage(0), "F1");
            assertThat(font.getNameAsString(COSName.BASE_FONT)).isEqualTo("Courier");
            assertThat(substitutor.getSubstitutedFonts()).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("Unknown font is not substituted and counter stays at zero")
    void unknownFontIsNotSubstituted() throws Exception {
        try (final var doc = docWithFont("SomeObscureFont")) {
            final var substitutor = new FontSubstitutor();
            substitutor.substitute(doc);

            final var font = getFontFromPage(doc.getPage(0), "F1");
            assertThat(font.getNameAsString(COSName.BASE_FONT)).isEqualTo("SomeObscureFont");
            assertThat(substitutor.getSubstitutedFonts()).isEqualTo(0);
        }
    }

    @Test
    @DisplayName("Multiple fonts across pages are all counted in substitutedFonts")
    void multipleFontsAcrossPagesAllCounted() throws Exception {
        try (final var doc = new PDDocument()) {
            final var page1 = new PDPage();
            doc.addPage(page1);
            addFontToPage(page1, "F1", "ArialMT");

            final var page2 = new PDPage();
            doc.addPage(page2);
            addFontToPage(page2, "F2", "TimesNewRomanPSMT");

            final var substitutor = new FontSubstitutor();
            substitutor.substitute(doc);

            assertThat(substitutor.getSubstitutedFonts()).isEqualTo(2);
        }
    }

    @Test
    @DisplayName("Arial-BoldMT is substituted with Helvetica-Bold")
    void arialBoldSubstitutedToHelveticaBold() throws Exception {
        try (final var doc = docWithFont("Arial-BoldMT")) {
            final var substitutor = new FontSubstitutor();
            substitutor.substitute(doc);

            final var font = getFontFromPage(doc.getPage(0), "F1");
            assertThat(font.getNameAsString(COSName.BASE_FONT)).isEqualTo("Helvetica-Bold");
            assertThat(substitutor.getSubstitutedFonts()).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("Substituted font dictionary has Type1 subtype set")
    void substitutedFontHasType1Subtype() throws Exception {
        try (final var doc = docWithFont("CourierNew")) {
            final var substitutor = new FontSubstitutor();
            substitutor.substitute(doc);

            final var font = getFontFromPage(doc.getPage(0), "F1");
            assertThat(font.getNameAsString(COSName.SUBTYPE)).isEqualTo("Type1");
        }
    }

    @Test
    @DisplayName("Page with no font dictionary is handled without error")
    void pageWithNoFontDictionaryIsHandledGracefully() throws Exception {
        try (final var doc = new PDDocument()) {
            doc.addPage(new PDPage()); // empty page, no fonts
            final var substitutor = new FontSubstitutor();
            substitutor.substitute(doc);

            assertThat(substitutor.getSubstitutedFonts()).isEqualTo(0);
        }
    }

    private static COSDictionary fontEntry(final String subtype, final String baseFont) {
        final var font = new COSDictionary();
        font.setItem(COSName.TYPE, COSName.FONT);
        font.setItem(COSName.SUBTYPE, COSName.getPDFName(subtype));
        font.setItem(COSName.BASE_FONT, COSName.getPDFName(baseFont));
        return font;
    }

    private static int substituteSingle(final COSDictionary font) throws Exception {
        try (final var doc = new PDDocument()) {
            final var page = new PDPage();
            doc.addPage(page);
            final var fontsDict = new COSDictionary();
            fontsDict.setItem(COSName.getPDFName("F1"), font);
            page.setResources(new PDResources());
            page.getResources().getCOSObject().setItem(COSName.FONT, fontsDict);
            final var substitutor = new FontSubstitutor();
            substitutor.substitute(doc);
            return substitutor.getSubstitutedFonts();
        }
    }

    @Test
    @DisplayName("Type0 (CID, 2-byte codes) font is not substituted")
    void type0FontIsNotSubstituted() throws Exception {
        final var font = fontEntry("Type0", "ABCDEF+ArialMT");
        font.setItem(COSName.ENCODING, COSName.IDENTITY_H);
        assertThat(substituteSingle(font)).isZero();
    }

    @Test
    @DisplayName("Symbolic TrueType font is not substituted")
    void symbolicFontIsNotSubstituted() throws Exception {
        final var font = fontEntry("TrueType", "ABCDEF+ArialMT");
        final var descriptor = new COSDictionary();
        descriptor.setInt(COSName.FLAGS, 4);
        font.setItem(COSName.FONT_DESC, descriptor);
        assertThat(substituteSingle(font)).isZero();
    }

    @Test
    @DisplayName("Font with a /Differences encoding is not substituted")
    void differencesEncodingIsNotSubstituted() throws Exception {
        final var font = fontEntry("TrueType", "ArialMT");
        final var encoding = new COSDictionary();
        encoding.setItem(COSName.DIFFERENCES, new org.apache.pdfbox.cos.COSArray());
        font.setItem(COSName.ENCODING, encoding);
        assertThat(substituteSingle(font)).isZero();
    }

    @Test
    @DisplayName("Original standard encoding is kept on the substituted font")
    void originalEncodingIsKept() throws Exception {
        try (final var doc = docWithFont("ArialMT")) {
            final var page = doc.getPage(0);
            final var original = getFontFromPage(page, "F1");
            original.setItem(COSName.ENCODING, COSName.MAC_ROMAN_ENCODING);
            new FontSubstitutor().substitute(doc);

            final var font = getFontFromPage(page, "F1");
            assertThat(font.getNameAsString(COSName.BASE_FONT)).isEqualTo("Helvetica");
            assertThat(font.getCOSName(COSName.ENCODING)).isEqualTo(COSName.MAC_ROMAN_ENCODING);
        }
    }

    @Test
    @DisplayName("Glyph widths of the original font are kept, so the text keeps its layout")
    void widthsAreKept() throws Exception {
        try (final var doc = docWithFont("ArialMT")) {
            final var original = getFontFromPage(doc.getPage(0), "F1");
            final var widths = new COSArray();
            widths.add(COSInteger.get(226));
            widths.add(COSInteger.get(507));
            original.setInt(COSName.FIRST_CHAR, 32);
            original.setInt(COSName.LAST_CHAR, 33);
            original.setItem(COSName.WIDTHS, widths);

            new FontSubstitutor().substitute(doc);

            final var font = getFontFromPage(doc.getPage(0), "F1");
            assertThat(font.getNameAsString(COSName.BASE_FONT)).isEqualTo("Helvetica");
            assertThat(font.getInt(COSName.FIRST_CHAR)).isEqualTo(32);
            assertThat(font.getInt(COSName.LAST_CHAR)).isEqualTo(33);
            assertThat(font.getDictionaryObject(COSName.WIDTHS)).isSameAs(widths);
        }
    }

    @Test
    @DisplayName("A font shared by two pages gets one replacement; two fonts get two")
    void oneReplacementPerOriginalFont() throws Exception {
        try (final var doc = docWithFont("ArialMT")) {
            final var second = new PDPage();
            doc.addPage(second);
            second.setResources(doc.getPage(0).getResources());
            final var third = new PDPage();
            doc.addPage(third);
            addFontToPage(third, "F1", "ArialMT");

            new FontSubstitutor().substitute(doc);

            assertThat(getFontFromPage(second, "F1")).isSameAs(getFontFromPage(doc.getPage(0), "F1"));
            assertThat(getFontFromPage(third, "F1")).isNotSameAs(getFontFromPage(doc.getPage(0), "F1"));
        }
    }
}
