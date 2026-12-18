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
 * Trade-off: Arial → Helvetica, Times New Roman → Times, etc.
 * Glyph shapes are nearly identical but metrics differ slightly, which may cause minor text reflow.
 */
public class FontSubstitutor {

    private static final Logger log = LoggerFactory.getLogger(FontSubstitutor.class);

    // Maps lowercase base font names (without subset prefix) to PDF standard font names.
    // The 14 standard PDF fonts need no embedding and are supported by all viewers:
    //   Sans-serif : Helvetica, Helvetica-Bold, Helvetica-Oblique, Helvetica-BoldOblique
    //   Serif      : Times-Roman, Times-Bold, Times-Italic, Times-BoldItalic
    //   Monospace  : Courier, Courier-Bold, Courier-Oblique, Courier-BoldOblique
    //   Symbols    : Symbol, ZapfDingbats
    private static final Map<String, String> SUBSTITUTIONS = Map.ofEntries(
            // ── Arial → Helvetica (metrically very close) ──────────────────────────────
            Map.entry("arialmt", "Helvetica"),
            Map.entry("arial", "Helvetica"),
            Map.entry("arial-boldmt", "Helvetica-Bold"),
            Map.entry("arial-bold", "Helvetica-Bold"),
            Map.entry("arial-italicmt", "Helvetica-Oblique"),
            Map.entry("arial-bolditalicmt", "Helvetica-BoldOblique"),
            Map.entry("arial-narrowmt", "Helvetica"),
            Map.entry("arial-narrow", "Helvetica"),
            // ── Calibri → Helvetica (dominant font in Office 2007+ documents) ─────────
            Map.entry("calibri", "Helvetica"),
            Map.entry("calibri-bold", "Helvetica-Bold"),
            Map.entry("calibri-italic", "Helvetica-Oblique"),
            Map.entry("calibri-bolditalic", "Helvetica-BoldOblique"),
            Map.entry("calibri,bold", "Helvetica-Bold"),
            Map.entry("calibri,italic", "Helvetica-Oblique"),
            Map.entry("calibri,bolditalic", "Helvetica-BoldOblique"),
            // ── Tahoma → Helvetica (Windows UI font, common in older Office docs) ─────
            Map.entry("tahoma", "Helvetica"),
            Map.entry("tahoma-bold", "Helvetica-Bold"),
            Map.entry("tahoma,bold", "Helvetica-Bold"),
            // ── Verdana → Helvetica (wider metrics, slight reflow risk) ───────────────
            Map.entry("verdana", "Helvetica"),
            Map.entry("verdana-bold", "Helvetica-Bold"),
            Map.entry("verdana-italic", "Helvetica-Oblique"),
            Map.entry("verdana-bolditalic", "Helvetica-BoldOblique"),
            // ── Trebuchet MS → Helvetica ───────────────────────────────────────────────
            Map.entry("trebuchetms", "Helvetica"),
            Map.entry("trebuchetms-bold", "Helvetica-Bold"),
            Map.entry("trebuchetms-italic", "Helvetica-Oblique"),
            Map.entry("trebuchetms-bolditalic", "Helvetica-BoldOblique"),
            // ── Century Gothic → Helvetica (geometric sans, slightly wider) ───────────
            Map.entry("centurygothic", "Helvetica"),
            Map.entry("centurygothic-bold", "Helvetica-Bold"),
            Map.entry("centurygothic-italic", "Helvetica-Oblique"),
            Map.entry("centurygothic-bolditalic", "Helvetica-BoldOblique"),
            // ── Times New Roman → Times ────────────────────────────────────────────────
            Map.entry("timesnewromanpsmt", "Times-Roman"),
            Map.entry("timesnewromanps-boldmt", "Times-Bold"),
            Map.entry("timesnewromanps-italicmt", "Times-Italic"),
            Map.entry("timesnewromanps-bolditalicmt", "Times-BoldItalic"),
            Map.entry("timesnewroman", "Times-Roman"),
            Map.entry("timesnewroman,bold", "Times-Bold"),
            Map.entry("timesnewroman,italic", "Times-Italic"),
            Map.entry("timesnewroman,bolditalic", "Times-BoldItalic"),
            // ── Georgia → Times (designed for screen but metrically close to Times) ───
            Map.entry("georgia", "Times-Roman"),
            Map.entry("georgia-bold", "Times-Bold"),
            Map.entry("georgia-italic", "Times-Italic"),
            Map.entry("georgia-bolditalic", "Times-BoldItalic"),
            // ── Cambria → Times (Office 2007+ serif, designed to pair with Calibri) ───
            Map.entry("cambria", "Times-Roman"),
            Map.entry("cambria-bold", "Times-Bold"),
            Map.entry("cambria-italic", "Times-Italic"),
            Map.entry("cambria-bolditalic", "Times-BoldItalic"),
            Map.entry("cambria,bold", "Times-Bold"),
            Map.entry("cambria,italic", "Times-Italic"),
            // ── Palatino / Book Antiqua → Times (classic serif, close metrics) ────────
            Map.entry("palatinolinotype", "Times-Roman"),
            Map.entry("palatinolinotype-bold", "Times-Bold"),
            Map.entry("palatinolinotype-italic", "Times-Italic"),
            Map.entry("palatinolinotype-bolditalic", "Times-BoldItalic"),
            Map.entry("palatino", "Times-Roman"),
            Map.entry("bookantiqua", "Times-Roman"),
            Map.entry("bookantiqua-bold", "Times-Bold"),
            // ── Garamond → Times (old-style serif, slightly lighter weight) ────────────
            Map.entry("garamond", "Times-Roman"),
            Map.entry("garamond-bold", "Times-Bold"),
            Map.entry("garamond-italic", "Times-Italic"),
            // ── Courier New → Courier ──────────────────────────────────────────────────
            Map.entry("couriernew", "Courier"),
            Map.entry("couriernew,bold", "Courier-Bold"),
            Map.entry("couriernew,italic", "Courier-Oblique"),
            Map.entry("couriernew,bolditalic", "Courier-BoldOblique"),
            // ── Other monospace fonts → Courier ────────────────────────────────────────
            Map.entry("consolas", "Courier"),
            Map.entry("consolas-bold", "Courier-Bold"),
            Map.entry("consolas-italic", "Courier-Oblique"),
            Map.entry("consolas-bolditalic", "Courier-BoldOblique"),
            Map.entry("lucidaconsole", "Courier"),
            Map.entry("monaco", "Courier"),
            Map.entry("menlo", "Courier"),
            Map.entry("menlo-regular", "Courier"),
            Map.entry("menlo-bold", "Courier-Bold")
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
        log.atDebug().log(() -> "Font substitution complete: " + substitutedFonts + " fonts substituted");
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
                log.atTrace().log(() -> "Substituted '" + baseName + "' → '" + standardFont + "'");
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
