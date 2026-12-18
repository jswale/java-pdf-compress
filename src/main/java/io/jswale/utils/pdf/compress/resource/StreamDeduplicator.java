package io.jswale.utils.pdf.compress.resource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSObject;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.cos.COSString;
import io.jswale.utils.pdf.compress.Limits;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.graphics.PDXObject;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Deduplicates streams across page resources: Form XObjects, Image XObjects,
 * embedded font file streams (FontFile/FontFile2/FontFile3), CIDToGIDMap, and ToUnicode maps.
 * When the same stream is embedded multiple times (once per page), all references
 * are redirected to the first occurrence. The shared cloner in step 5 then preserves
 * that sharing so COSWriter writes each unique stream only once in the output file.
 */
public class StreamDeduplicator {

    private static final Logger log = LoggerFactory.getLogger(StreamDeduplicator.class);

    private static final COSName FONT_DESCRIPTOR  = COSName.getPDFName("FontDescriptor");
    private static final COSName FONT_FILE         = COSName.getPDFName("FontFile");
    private static final COSName FONT_FILE2        = COSName.getPDFName("FontFile2");
    private static final COSName FONT_FILE3        = COSName.getPDFName("FontFile3");
    private static final COSName DESCENDANT_FONTS  = COSName.getPDFName("DescendantFonts");
    private static final COSName CID_TO_GID_MAP    = COSName.getPDFName("CIDToGIDMap");
    private static final COSName TO_UNICODE        = COSName.getPDFName("ToUnicode");

    private final Map<String, COSStream> streamCache = new HashMap<>();
    private final Set<COSStream> visitedForms = Collections.newSetFromMap(new IdentityHashMap<>());
    // Arrays too: indirect arrays that each hold the next one twice would otherwise be hashed 2^depth times.
    private final Map<COSBase, byte[]> digestCache = new IdentityHashMap<>();
    private final Set<COSBase> digestInProgress = Collections.newSetFromMap(new IdentityHashMap<>());
    private static final byte[] CYCLE_DIGEST = {'c', 'y', 'c', 'l', 'e'};

    private int totalStreams = 0;
    private int deduplicatedStreams = 0;
    private long savedBytes = 0;

    public void deduplicateResources(final PDResources resources) {
        deduplicateResources(resources, 0);
    }

    private void deduplicateResources(final PDResources resources, final int depth) {
        if (resources == null || depth > Limits.MAX_DEPTH) return;

        // Deduplicate embedded font file streams (/Font → /FontDescriptor → /FontFile2 etc.)
        // Each page often embeds its own copy of the same font; sharing the streams saves MBs.
        final var fontDict = resources.getCOSObject().getCOSDictionary(COSName.FONT);
        if (fontDict != null) {
            deduplicateFontFileStreams(fontDict);
        }

        // Work on the /XObject sub-dictionary directly
        final var xobjectDict = resources.getCOSObject().getCOSDictionary(COSName.XOBJECT);
        if (xobjectDict == null) return;

        // Snapshot keys to avoid ConcurrentModificationException while updating values
        final var names = new ArrayList<COSName>();
        resources.getXObjectNames().forEach(names::add);

        for (final var name : names) {
            final PDXObject xobject;
            try {
                xobject = resources.getXObject(name);
            } catch (final Exception e) {
                log.trace("Error getting XObject {}: {}", name, e.getMessage());
                continue;
            }

            if (xobject instanceof final PDFormXObject formXObject) {
                deduplicateStream(xobjectDict, name, formXObject.getCOSObject());
                // Recurse into nested resources (visited guard prevents infinite loops on cyclic forms)
                if (formXObject.getResources() != null && visitedForms.add(formXObject.getCOSObject())) {
                    deduplicateResources(formXObject.getResources(), depth + 1);
                }
            } else if (xobject instanceof final PDImageXObject imageXObject) {
                deduplicateStream(xobjectDict, name, imageXObject.getCOSObject());
            }
        }
    }

    private void deduplicateFontFileStreams(final COSDictionary fontResourceDict) {
        for (final var fontKey : fontResourceDict.keySet()) {
            final var fontObj = fontResourceDict.getDictionaryObject(fontKey);
            if (!(fontObj instanceof COSDictionary fontCosDict)) continue;

            // Simple fonts: fontEntry → /FontDescriptor → /FontFile2
            deduplicateFontFileInDescriptor(fontCosDict);

            // /ToUnicode stream on the main font dict (present on Type0 and simple fonts)
            final var toUniObj = fontCosDict.getDictionaryObject(TO_UNICODE);
            if (toUniObj instanceof COSStream toUniStream) {
                deduplicateStream(fontCosDict, TO_UNICODE, toUniStream);
            }

            // Composite fonts (Type0): fontEntry → /DescendantFonts[0] → /FontDescriptor + /CIDToGIDMap
            final var descendantsObj = fontCosDict.getDictionaryObject(DESCENDANT_FONTS);
            if (descendantsObj instanceof COSArray descendants) {
                for (int i = 0; i < descendants.size(); i++) {
                    final var cidFontObj = descendants.getObject(i);
                    if (cidFontObj instanceof COSDictionary cidFont) {
                        deduplicateFontFileInDescriptor(cidFont);
                        // /CIDToGIDMap: maps CIDs → GIDs, typically a binary stream
                        final var cidToGidObj = cidFont.getDictionaryObject(CID_TO_GID_MAP);
                        if (cidToGidObj instanceof COSStream cidToGidStream) {
                            deduplicateStream(cidFont, CID_TO_GID_MAP, cidToGidStream);
                        }
                    }
                }
            }
        }
    }

    private void deduplicateFontFileInDescriptor(final COSDictionary fontDict) {
        final var descriptorObj = fontDict.getDictionaryObject(FONT_DESCRIPTOR);
        if (!(descriptorObj instanceof COSDictionary descriptor)) return;

        for (final var fileKey : List.of(FONT_FILE, FONT_FILE2, FONT_FILE3)) {
            final var fontFileObj = descriptor.getDictionaryObject(fileKey);
            if (fontFileObj instanceof COSStream fontStream) {
                deduplicateStream(descriptor, fileKey, fontStream);
                return; // Only one font file per descriptor
            }
        }
    }

    private void deduplicateStream(final COSDictionary xobjectDict, final COSName name, final COSStream stream) {
        totalStreams++;
        final var hash = computeStreamHash(stream);
        if (hash == null) return;

        if (streamCache.containsKey(hash)) {
            final var cached = streamCache.get(hash);
            if (cached != stream) {
                final var streamSize = stream.getLength();
                xobjectDict.setItem(name, cached);
                deduplicatedStreams++;
                savedBytes += streamSize;
                if (log.isTraceEnabled()) { log.trace("Deduplicated XObject '" + name.getName() + "' (" + streamSize + " bytes)"); }
            }
        } else {
            streamCache.put(hash, stream);
        }
    }

    private String computeStreamHash(final COSStream stream) {
        try {
            return HexFormat.of().formatHex(digest(stream, 0));
        } catch (final IOException e) {
            log.trace("Failed to hash stream: {}", e.getMessage());
            return null;
        }
    }

    /**
     * SHA-256 of what an object resolves to, independent of object numbers: two page copies of the
     * same form (/Resources 69 0 R vs 223 0 R) hash equal, while forms with the same content but
     * different resources, or images with different /SMask, do not. A weaker hash would let a crafted
     * file swap one image for another: equal digests are taken as equal streams.
     */
    private byte[] digest(final COSBase value, final int depth) throws IOException {
        if (depth > Limits.MAX_DEPTH) {
            throw new IOException("Objects nested deeper than " + Limits.MAX_DEPTH);
        }
        final var base = value instanceof COSObject object ? object.getObject() : value;
        if (!(base instanceof COSDictionary) && !(base instanceof COSArray)) {
            return digestValue(base);
        }
        final var cached = digestCache.get(base);
        if (cached != null) {
            return cached;
        }
        if (!digestInProgress.add(base)) {
            return CYCLE_DIGEST;
        }
        try {
            final var result = digestContainer(base, depth);
            digestCache.put(base, result);
            return result;
        } finally {
            // Also on failure: left in progress, the object would later hash as a cycle, equal to any other.
            digestInProgress.remove(base);
        }
    }

    private byte[] digestContainer(final COSBase base, final int depth) throws IOException {
        final var md = sha256();
        if (base instanceof COSDictionary dict) {
            md.update((byte) '<');
            // Keys sorted: equal dictionaries may list them in a different order.
            final var keys = new ArrayList<>(dict.keySet());
            keys.sort(Comparator.comparing(COSName::getName));
            for (final var key : keys) {
                md.update(key.getName().getBytes(StandardCharsets.UTF_8));
                md.update((byte) 0);
                md.update(digest(dict.getItem(key), depth + 1));
            }
            if (dict instanceof COSStream stream) {
                md.update((byte) 'S');
                try (final var in = stream.createRawInputStream()) {
                    final var buffer = new byte[8192];
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        md.update(buffer, 0, read);
                    }
                }
            }
        } else {
            final var array = (COSArray) base;
            md.update((byte) '[');
            for (var i = 0; i < array.size(); i++) {
                md.update(digest(array.get(i), depth + 1));
            }
        }
        return md.digest();
    }

    private static byte[] digestValue(final COSBase base) {
        final var md = sha256();
        if (base == null) {
            md.update((byte) 'n');
        } else if (base instanceof COSString string) {
            md.update((byte) '(');
            md.update(string.getBytes());
        } else {
            // Names, numbers, booleans, null: their type and text identify them.
            md.update(base.getClass().getSimpleName().getBytes(StandardCharsets.UTF_8));
            md.update((byte) 0);
            md.update(base.toString().getBytes(StandardCharsets.UTF_8));
        }
        return md.digest();
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every JVM provides SHA-256", e);
        }
    }

    public int getTotalStreams() {
        return totalStreams;
    }

    public int getDeduplicatedStreams() {
        return deduplicatedStreams;
    }

    public long getSavedBytes() {
        return savedBytes;
    }
}
