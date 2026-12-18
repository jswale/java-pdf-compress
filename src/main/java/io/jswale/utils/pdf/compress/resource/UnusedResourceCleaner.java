package io.jswale.utils.pdf.compress.resource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.contentstream.operator.OperatorName;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdfparser.PDFStreamParser;
import org.apache.pdfbox.pdmodel.PDPage;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Removes resources (XObjects, fonts, ExtGState, color spaces, shadings, patterns)
 * that are declared in a page's PDResources but never actually referenced
 * in the page's content stream. Once these references are removed, COSWriter
 * will naturally exclude the orphaned objects from the output file.
 */
public class UnusedResourceCleaner {

    private static final Logger log = LoggerFactory.getLogger(UnusedResourceCleaner.class);

    private static final Map<String, COSName> OPERATOR_TO_SUB_DICT = Map.of(
            OperatorName.DRAW_OBJECT, COSName.XOBJECT,
            OperatorName.SET_FONT_AND_SIZE, COSName.FONT,
            OperatorName.SET_GRAPHICS_STATE_PARAMS, COSName.EXT_G_STATE,
            OperatorName.STROKING_COLORSPACE, COSName.COLORSPACE,
            OperatorName.NON_STROKING_COLORSPACE, COSName.COLORSPACE,
            OperatorName.SHADING_FILL, COSName.SHADING,
            OperatorName.NON_STROKING_COLOR_N, COSName.PATTERN,
            OperatorName.STROKING_COLOR_N, COSName.PATTERN
    );

    private int removedXObjects = 0;
    private int removedFonts = 0;
    private int removedExtGStates = 0;
    private int removedTotal = 0;

    public void cleanPage(final PDPage page) {
        cleanPages(List.of(page));
    }

    /**
     * Pages often share one /Resources dictionary (directly or inherited from the page tree):
     * a resource is kept when any page using that dictionary references it.
     */
    public void cleanPages(final Iterable<PDPage> pages) {
        final Map<COSDictionary, Map<COSName, Set<COSName>>> usedByResources = new IdentityHashMap<>();
        final Set<COSDictionary> unparsable = Collections.newSetFromMap(new IdentityHashMap<>());
        for (final var page : pages) {
            final var resources = page.getResources();
            if (resources == null) {
                continue;
            }
            final var used = usedByResources.computeIfAbsent(resources.getCOSObject(), k -> new HashMap<>());
            try {
                // Only the page's own content stream is scanned. Form XObjects have their own resource
                // namespace, so their names must not be mixed into the page-level used-sets.
                collectUsedNames(page, used);
            } catch (final IOException e) {
                log.debug("Content stream not parsable, resources kept: {}", e.getMessage());
                unparsable.add(resources.getCOSObject());
            }
        }

        usedByResources.forEach((cosDict, used) -> {
            if (unparsable.contains(cosDict)) {
                return;
            }
            removedXObjects += removeUnusedFromSubDict(cosDict, COSName.XOBJECT, used, "XObject");
            removedFonts += removeUnusedFromSubDict(cosDict, COSName.FONT, used, "Font");
            removedExtGStates += removeUnusedFromSubDict(cosDict, COSName.EXT_G_STATE, used, "ExtGState");
            removeUnusedFromSubDict(cosDict, COSName.COLORSPACE, used, "ColorSpace");
            removeUnusedFromSubDict(cosDict, COSName.SHADING, used, "Shading");
            removeUnusedFromSubDict(cosDict, COSName.PATTERN, used, "Pattern");
        });
    }

    private void collectUsedNames(final PDPage page, final Map<COSName, Set<COSName>> used) throws IOException {
        if (page.getCOSObject().getItem(COSName.CONTENTS) == null) {
            return;
        }

        final var tokens = new PDFStreamParser(page).parse();
        for (var i = 0; i < tokens.size(); i++) {
            if (!(tokens.get(i) instanceof Operator operator)) {
                continue;
            }
            final var subDictKey = OPERATOR_TO_SUB_DICT.get(operator.getName());
            if (subDictKey != null) {
                addPrecedingName(tokens, i, used.computeIfAbsent(subDictKey, k -> new HashSet<>()));
            } else if (OperatorName.BEGIN_INLINE_IMAGE.equals(operator.getName()) && operator.getImageParameters() != null) {
                // An inline image may name a /ColorSpace resource: BI /CS /CS0 ... ID
                final var params = operator.getImageParameters();
                final var cs = params.getDictionaryObject(COSName.CS, COSName.COLORSPACE);
                if (cs instanceof COSName csName) {
                    used.computeIfAbsent(COSName.COLORSPACE, k -> new HashSet<>()).add(csName);
                }
            }
        }
    }

    private void addPrecedingName(final List<Object> tokens, final int operatorIndex, final Set<COSName> target) {
        // Walk backwards to find COSName operand(s)
        for (var j = operatorIndex - 1; j >= 0; j--) {
            final var prev = tokens.get(j);
            if (prev instanceof COSName cosName) {
                target.add(cosName);
                return;
            }
            if (prev instanceof Operator) {
                break;
            }
        }
    }

    private int removeUnusedFromSubDict(final COSDictionary resourcesDict,
                                        final COSName subDictKey,
                                        final Map<COSName, Set<COSName>> used,
                                        final String category) {
        final var usedNames = used.getOrDefault(subDictKey, Set.of());
        final var subDict = resourcesDict.getCOSDictionary(subDictKey);
        if (subDict == null) {
            return 0;
        }

        final var toRemove = new ArrayList<COSName>();
        for (final var entry : subDict.entrySet()) {
            if (!usedNames.contains(entry.getKey())) {
                toRemove.add(entry.getKey());
            }
        }

        for (final var name : toRemove) {
            subDict.removeItem(name);
            log.atDebug().log(() -> "Removed unused " + category + ": " + name.getName());
        }

        removedTotal += toRemove.size();

        if (!toRemove.isEmpty()) {
            log.atDebug().log(() -> "Removed " + toRemove.size() + " unused " + category + " resources");
        }

        return toRemove.size();
    }

    public int getRemovedXObjects() {
        return removedXObjects;
    }

    public int getRemovedFonts() {
        return removedFonts;
    }

    public int getRemovedExtGStates() {
        return removedExtGStates;
    }

    public int getRemovedTotal() {
        return removedTotal;
    }
}
