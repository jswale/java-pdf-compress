package io.jswale.utils.pdf.compress.resource;

import io.jswale.utils.pdf.compress.Limits;
import io.jswale.utils.pdf.compress.content.PageContent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.contentstream.operator.OperatorName;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSStream;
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
 *
 * <p>Forms drawn by the page are read too when their names resolve in the page's dictionaries:
 * a form without /Resources uses those of the page, and some producers give a form the page's
 * /Resources, or its /Font dictionary, as is.</p>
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
    private static final List<COSName> SUB_DICTS = List.of(COSName.XOBJECT, COSName.FONT, COSName.EXT_G_STATE,
            COSName.COLORSPACE, COSName.SHADING, COSName.PATTERN);

    // Pages often share one /Resources dictionary (directly or inherited from the page tree):
    // a resource is kept when any page using that dictionary references it.
    private final PageContent reader;
    private final Map<COSDictionary, Map<COSName, Set<COSName>>> usedByResources = new IdentityHashMap<>();
    private final Set<COSDictionary> keptWhole = Collections.newSetFromMap(new IdentityHashMap<>());

    private int removedXObjects = 0;
    private int removedFonts = 0;
    private int removedExtGStates = 0;
    private int removedTotal = 0;

    public UnusedResourceCleaner() {
        this(new PageContent());
    }

    /** @param reader reads the forms drawn by the pages, against the document budget it shares with the caller */
    public UnusedResourceCleaner(final PageContent reader) {
        this.reader = reader;
    }

    public void cleanPage(final PDPage page) {
        cleanPages(List.of(page));
    }

    public void cleanPages(final Iterable<PDPage> pages) {
        for (final var page : pages) {
            try {
                final var content = reader.read(page);
                collect(page, content == null ? List.of() : PageContent.parse(content));
            } catch (final IOException e) {
                log.debug("Content stream not parsable, resources kept: {}", e.getMessage());
                keepAll(page);
            }
        }
        removeUnused();
    }

    /** Records the names used by the page, whose content is already parsed into {@code tokens} (empty when it has none). */
    public void collect(final PDPage page, final List<Object> tokens) {
        final var resources = page.getResources();
        if (resources == null) {
            return;
        }
        final var dict = resources.getCOSObject();
        final var used = usedByResources.computeIfAbsent(dict, k -> new HashMap<>());
        try {
            collectNames(tokens, dict, dict, used, Collections.newSetFromMap(new IdentityHashMap<>()), 0);
        } catch (final IOException e) {
            log.debug("Form content not parsable, resources kept: {}", e.getMessage());
            keptWhole.add(dict);
        }
    }

    /** Keeps every resource of the page: its content could not be read. */
    public void keepAll(final PDPage page) {
        final var resources = page.getResources();
        if (resources != null) {
            keptWhole.add(resources.getCOSObject());
        }
    }

    /** Removes what no collected page uses. */
    public void removeUnused() {
        usedByResources.forEach((cosDict, used) -> {
            if (keptWhole.contains(cosDict)) {
                return;
            }
            removedXObjects += removeUnusedFromSubDict(cosDict, COSName.XOBJECT, used, "XObject");
            removedFonts += removeUnusedFromSubDict(cosDict, COSName.FONT, used, "Font");
            removedExtGStates += removeUnusedFromSubDict(cosDict, COSName.EXT_G_STATE, used, "ExtGState");
            removeUnusedFromSubDict(cosDict, COSName.COLORSPACE, used, "ColorSpace");
            removeUnusedFromSubDict(cosDict, COSName.SHADING, used, "Shading");
            removeUnusedFromSubDict(cosDict, COSName.PATTERN, used, "Pattern");
        });
        usedByResources.clear();
        keptWhole.clear();
    }

    /**
     * Adds to {@code used} the names of {@code page} resources that {@code tokens} use. {@code scope} holds
     * the resources the tokens' names resolve in: the page's, or those of a form drawn by the page.
     */
    private void collectNames(final List<Object> tokens, final COSDictionary page, final COSDictionary scope,
                              final Map<COSName, Set<COSName>> used, final Set<COSStream> visitedForms, final int depth) throws IOException {
        for (var i = 0; i < tokens.size(); i++) {
            if (!(tokens.get(i) instanceof Operator operator)) {
                continue;
            }
            final var subDictKey = OPERATOR_TO_SUB_DICT.get(operator.getName());
            if (subDictKey != null) {
                final var name = precedingName(tokens, i);
                if (name == null) {
                    continue;
                }
                if (resolvesInPage(scope, page, subDictKey)) {
                    used.computeIfAbsent(subDictKey, k -> new HashSet<>()).add(name);
                }
                if (COSName.XOBJECT.equals(subDictKey)) {
                    collectForm(name, page, scope, used, visitedForms, depth);
                }
            } else if (OperatorName.BEGIN_INLINE_IMAGE.equals(operator.getName()) && operator.getImageParameters() != null
                    && resolvesInPage(scope, page, COSName.COLORSPACE)) {
                // An inline image may name a /ColorSpace resource: BI /CS /CS0 ... ID
                final var cs = operator.getImageParameters().getDictionaryObject(COSName.CS, COSName.COLORSPACE);
                if (cs instanceof COSName csName) {
                    used.computeIfAbsent(COSName.COLORSPACE, k -> new HashSet<>()).add(csName);
                }
            }
        }
    }

    /** Reads the form drawn as {@code name} when some of its names resolve in the page's dictionaries. */
    private void collectForm(final COSName name, final COSDictionary page, final COSDictionary scope,
                             final Map<COSName, Set<COSName>> used, final Set<COSStream> visitedForms, final int depth) throws IOException {
        final var xobjects = scope.getCOSDictionary(COSName.XOBJECT);
        if (xobjects == null || !(xobjects.getDictionaryObject(name) instanceof COSStream form)
                || !COSName.FORM.equals(form.getCOSName(COSName.SUBTYPE)) || !visitedForms.add(form)) {
            return;
        }
        final var own = form.getCOSDictionary(COSName.RESOURCES);
        final var formScope = own != null ? own : scope;
        if (SUB_DICTS.stream().noneMatch(key -> resolvesInPage(formScope, page, key))) {
            return; // its own namespace: nothing it uses belongs to the page
        }
        if (depth >= Limits.MAX_DEPTH) {
            throw new IOException("Forms nested deeper than " + Limits.MAX_DEPTH);
        }
        collectNames(PageContent.parse(reader.decode(form)), page, formScope, used, visitedForms, depth + 1);
    }

    /** Whether a name of category {@code key} used in {@code scope} is an entry of the page's sub-dictionary. */
    private static boolean resolvesInPage(final COSDictionary scope, final COSDictionary page, final COSName key) {
        if (scope == page) {
            return true;
        }
        final var subDict = scope.getCOSDictionary(key);
        return subDict != null && subDict == page.getCOSDictionary(key);
    }

    private static COSName precedingName(final List<Object> tokens, final int operatorIndex) {
        for (var j = operatorIndex - 1; j >= 0; j--) {
            final var prev = tokens.get(j);
            if (prev instanceof COSName cosName) {
                return cosName;
            }
            if (prev instanceof Operator) {
                break;
            }
        }
        return null;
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
            final var name = entry.getKey();
            // DefaultGray, DefaultRGB and DefaultCMYK apply to device colours without being named (PDF 32000 §8.6.5.6).
            final var implicit = COSName.COLORSPACE.equals(subDictKey) && name.getName().startsWith("Default");
            if (!implicit && !usedNames.contains(name)) {
                toRemove.add(name);
            }
        }

        for (final var name : toRemove) {
            subDict.removeItem(name);
            if (log.isDebugEnabled()) { log.debug("Removed unused " + category + ": " + name.getName()); }
        }

        removedTotal += toRemove.size();

        if (!toRemove.isEmpty()) {
            if (log.isDebugEnabled()) { log.debug("Removed " + toRemove.size() + " unused " + category + " resources"); }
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
