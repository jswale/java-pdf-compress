package io.jswale.utils.pdf.compress.resource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSObject;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.graphics.PDXObject;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.CRC32;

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
    private final Map<COSDictionary, Long> structuralHashCache = new IdentityHashMap<>();
    private final Set<COSDictionary> hashInProgress = Collections.newSetFromMap(new IdentityHashMap<>());
    private static final long CYCLE_HASH = 0x5EEDL;

    private int totalStreams = 0;
    private int deduplicatedStreams = 0;
    private long savedBytes = 0;

    public void deduplicateResources(final PDResources resources) {
        if (resources == null) return;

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
                    deduplicateResources(formXObject.getResources());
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
                log.atTrace().log(() -> "Deduplicated XObject '" + name.getName() + "' (" + streamSize + " bytes)");
            }
        } else {
            streamCache.put(hash, stream);
        }
    }

    private String computeStreamHash(final COSStream stream) {
        try {
            return structuralHash(stream) + ":" + stream.getLength();
        } catch (final IOException e) {
            log.trace("Failed to hash stream: {}", e.getMessage());
            return null;
        }
    }

    /**
     * Hash of what an object resolves to, independent of object numbers: two page copies of the
     * same form (/Resources 69 0 R vs 223 0 R) hash equal, while forms with the same content but
     * different resources, or images with different /SMask, do not.
     */
    private long structuralHash(final COSBase value) throws IOException {
        final var base = value instanceof COSObject object ? object.getObject() : value;
        if (base == null) {
            return 0;
        }
        if (base instanceof COSDictionary dict) {
            final var cached = structuralHashCache.get(dict);
            if (cached != null) {
                return cached;
            }
            if (!hashInProgress.add(dict)) {
                return CYCLE_HASH;
            }
            var hash = 17L;
            for (final var entry : dict.entrySet()) {
                // Order-independent: equal dictionaries may list their keys in a different order
                hash += crc(entry.getKey().getName().getBytes(StandardCharsets.UTF_8)) * 31 + structuralHash(entry.getValue());
            }
            if (dict instanceof COSStream stream) {
                hash = hash * 31 + rawContentCrc(stream);
            }
            hashInProgress.remove(dict);
            structuralHashCache.put(dict, hash);
            return hash;
        }
        if (base instanceof COSArray array) {
            var hash = 19L;
            for (var i = 0; i < array.size(); i++) {
                hash = hash * 31 + structuralHash(array.get(i));
            }
            return hash;
        }
        return crc(base.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static long rawContentCrc(final COSStream stream) throws IOException {
        try (final var is = stream.createRawInputStream()) {
            final var crc = new CRC32();
            final var buffer = new byte[8192];
            int bytesRead;
            while ((bytesRead = is.read(buffer)) != -1) {
                crc.update(buffer, 0, bytesRead);
            }
            return crc.getValue();
        }
    }

    private static long crc(final byte[] bytes) {
        final var crc = new CRC32();
        crc.update(bytes);
        return crc.getValue();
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
