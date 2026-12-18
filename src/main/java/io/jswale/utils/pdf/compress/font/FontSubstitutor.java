package io.jswale.utils.pdf.compress.font;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


import io.jswale.utils.pdf.compress.Limits;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Replaces embedded TrueType/Type1 fonts with standard PDF fonts (the 14 base fonts).
 * Standard fonts are natively supported by all PDF viewers — no embedding needed.
 * <p>
 * This is the main compression lever for PDFs generated with Arial/Times/Courier:
 * 64 per-page TrueType subsets (~20 KB each) become 2 minimal font references (~100 bytes each).
 * <p>
 * Only Arial, Times New Roman and Courier New are replaced, by Helvetica, Times and Courier: they have
 * the same glyph widths, so the text keeps its layout and only the glyph shapes change slightly.
 */
public class FontSubstitutor {

    private static final Logger log = LoggerFactory.getLogger(FontSubstitutor.class);

    // Maps lowercase base font names (without subset prefix) to PDF standard font names.
    // The 14 standard PDF fonts need no embedding and are supported by all viewers:
    //   Sans-serif : Helvetica, Helvetica-Bold, Helvetica-Oblique, Helvetica-BoldOblique
    //   Serif      : Times-Roman, Times-Bold, Times-Italic, Times-BoldItalic
    //   Monospace  : Courier, Courier-Bold, Courier-Oblique, Courier-BoldOblique
    //   Symbols    : Symbol, ZapfDingbats
    // Only fonts with the widths of their standard counterpart (the Liberation fonts are built on
    // that): the original widths are kept, so a narrower or wider font (Calibri, Verdana, Georgia...)
    // would draw Helvetica or Times glyphs overlapping or spaced out.
    private static final Map<String, String> SUBSTITUTIONS = Map.ofEntries(
            Map.entry("arial", "Helvetica"),
            Map.entry("arialmt", "Helvetica"),
            Map.entry("arialpsmt", "Helvetica"),
            Map.entry("arial,regular", "Helvetica"),
            Map.entry("arial-bold", "Helvetica-Bold"),
            Map.entry("arial,bold", "Helvetica-Bold"),
            Map.entry("arial-boldmt", "Helvetica-Bold"),
            Map.entry("arial-italic", "Helvetica-Oblique"),
            Map.entry("arial,italic", "Helvetica-Oblique"),
            Map.entry("arial-italicmt", "Helvetica-Oblique"),
            Map.entry("arial-bolditalic", "Helvetica-BoldOblique"),
            Map.entry("arial,bolditalic", "Helvetica-BoldOblique"),
            Map.entry("arial-bolditalicmt", "Helvetica-BoldOblique"),
            Map.entry("timesnewroman", "Times-Roman"),
            Map.entry("timesnewromanmt", "Times-Roman"),
            Map.entry("timesnewromanpsmt", "Times-Roman"),
            Map.entry("timesnewroman,regular", "Times-Roman"),
            Map.entry("timesnewroman-bold", "Times-Bold"),
            Map.entry("timesnewroman,bold", "Times-Bold"),
            Map.entry("timesnewromanps-boldmt", "Times-Bold"),
            Map.entry("timesnewroman-boldmt", "Times-Bold"),
            Map.entry("timesnewroman-italic", "Times-Italic"),
            Map.entry("timesnewroman,italic", "Times-Italic"),
            Map.entry("timesnewromanps-italicmt", "Times-Italic"),
            Map.entry("timesnewroman-italicmt", "Times-Italic"),
            Map.entry("timesnewroman-bolditalic", "Times-BoldItalic"),
            Map.entry("timesnewroman,bolditalic", "Times-BoldItalic"),
            Map.entry("timesnewromanps-bolditalicmt", "Times-BoldItalic"),
            Map.entry("timesnewroman-bolditalicmt", "Times-BoldItalic"),
            Map.entry("couriernew", "Courier"),
            Map.entry("couriernewmt", "Courier"),
            Map.entry("couriernewpsmt", "Courier"),
            Map.entry("couriernew,regular", "Courier"),
            Map.entry("couriernew-bold", "Courier-Bold"),
            Map.entry("couriernew,bold", "Courier-Bold"),
            Map.entry("couriernewps-boldmt", "Courier-Bold"),
            Map.entry("couriernew-boldmt", "Courier-Bold"),
            Map.entry("couriernew-italic", "Courier-Oblique"),
            Map.entry("couriernew,italic", "Courier-Oblique"),
            Map.entry("couriernewps-italicmt", "Courier-Oblique"),
            Map.entry("couriernew-italicmt", "Courier-Oblique"),
            Map.entry("couriernew-bolditalic", "Courier-BoldOblique"),
            Map.entry("couriernew,bolditalic", "Courier-BoldOblique"),
            Map.entry("couriernewps-bolditalicmt", "Courier-BoldOblique"),
            Map.entry("couriernew-bolditalicmt", "Courier-BoldOblique")
    );

    private static final Set<COSName> STANDARD_ENCODINGS = Set.of(
            COSName.WIN_ANSI_ENCODING, COSName.MAC_ROMAN_ENCODING, COSName.STANDARD_ENCODING);
    // FontDescriptor /Flags bit 3: the font uses its own glyph set, not the standard Latin one
    private static final int SYMBOLIC_FLAG = 1 << 2;

    // Original font → replacement: a font dictionary shared by several pages is replaced by one dictionary
    private final Map<COSDictionary, COSDictionary> replacements = new IdentityHashMap<>();

    private int substitutedFonts = 0;

    public void substitute(final PDDocument document) {
        final Set<COSStream> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        for (final var page : document.getPages()) {
            processResources(page.getResources(), visited, 0);
        }
        if (log.isDebugEnabled()) { log.debug("Font substitution complete: " + substitutedFonts + " fonts substituted"); }
    }

    private void processResources(final PDResources resources, final Set<COSStream> visited, final int depth) {
        if (resources == null || depth > Limits.MAX_DEPTH) return;

        substituteInFontDict(resources);

        // Recurse into Form XObjects (stamps, templates, headers/footers)
        for (final var name : resources.getXObjectNames()) {
            try {
                final var xobj = resources.getXObject(name);
                if (xobj instanceof PDFormXObject form && form.getResources() != null
                    && visited.add(form.getCOSObject())) {
                    processResources(form.getResources(), visited, depth + 1);
                }
            } catch (Exception e) {
                log.trace("Error accessing XObject {}: {}", name, e.getMessage());
            }
        }
    }

    private void substituteInFontDict(final PDResources resources) {
        final var fontDict = resources.getCOSObject().getCOSDictionary(COSName.FONT);
        if (fontDict == null) return;

        for (final var fontKey : fontDict.keySet()) {
            final var fontObj = fontDict.getDictionaryObject(fontKey);
            if (!(fontObj instanceof COSDictionary font)) continue;

            final var baseFontObj = font.getDictionaryObject(COSName.BASE_FONT);
            if (!(baseFontObj instanceof COSName baseFontCosName)) continue;

            final var baseName = stripSubsetPrefix(baseFontCosName.getName());
            final var standardFont = SUBSTITUTIONS.get(baseName.toLowerCase());

            if (standardFont != null && isSubstitutable(font)) {
                fontDict.setItem(fontKey, replacement(font, standardFont));
                substitutedFonts++;
                if (log.isTraceEnabled()) { log.trace("Substituted '" + baseName + "' → '" + standardFont + "'"); }
            }
        }
    }

    // Subset fonts have a 6-char random prefix followed by '+' (e.g., "PGNVMS+ArialMT" → "ArialMT")
    private String stripSubsetPrefix(final String name) {
        final var plus = name.indexOf('+');
        return plus >= 0 ? name.substring(plus + 1) : name;
    }

    /**
     * A standard font only reads 1-byte codes through a standard encoding. Composite fonts
     * (Type0: 2-byte glyph ids), Type3, custom /Differences and symbolic fonts (codes are glyph
     * specific) would render as garbage once substituted.
     */
    private static boolean isSubstitutable(final COSDictionary font) {
        final var subtype = font.getCOSName(COSName.SUBTYPE);
        if (!COSName.TRUE_TYPE.equals(subtype) && !COSName.TYPE1.equals(subtype)) {
            return false;
        }
        final var encoding = font.getDictionaryObject(COSName.ENCODING);
        if (encoding != null && !STANDARD_ENCODINGS.contains(encoding)) {
            return false;
        }
        final var descriptor = font.getCOSDictionary(COSName.FONT_DESC);
        return descriptor == null || (descriptor.getInt(COSName.FLAGS, 0) & SYMBOLIC_FLAG) == 0;
    }

    private COSDictionary replacement(final COSDictionary font, final String standardFontName) {
        return replacements.computeIfAbsent(font, original -> {
            final var dict = new COSDictionary();
            dict.setItem(COSName.TYPE, COSName.FONT);
            dict.setItem(COSName.SUBTYPE, COSName.TYPE1);
            dict.setItem(COSName.BASE_FONT, COSName.getPDFName(standardFontName));
            // Keep the original encoding: the content stream codes were written for it.
            // Without one, the standard font uses its built-in encoding, as the original did.
            dict.setItem(COSName.ENCODING, original.getCOSName(COSName.ENCODING));
            // Keep the original glyph widths: readers place each glyph with them, so the text keeps
            // its layout (Calibri is narrower than Helvetica: without them, columns overflow).
            for (final var key : List.of(COSName.FIRST_CHAR, COSName.LAST_CHAR, COSName.WIDTHS)) {
                dict.setItem(key, original.getItem(key));
            }
            return dict;
        });
    }

    public int getSubstitutedFonts() {
        return substitutedFonts;
    }
}
