package io.jswale.utils.pdf.compress.content;

import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.CRC32;

/**
 * Merges each page's content streams into a single compacted FlateDecode stream, and makes pages
 * with identical content (template pages) share that stream. COSWriter only writes objects
 * reachable from the trailer, so the replaced streams are not written.
 */
public final class PageContentMerger {

    private final Map<String, COSStream> cache = new HashMap<>();

    public void merge(final PDDocument document) throws IOException {
        for (final var page : document.getPages()) {
            final var contentBytes = readContents(page);
            if (contentBytes == null) continue;
            final var crc = new CRC32();
            crc.update(contentBytes);
            final var cacheKey = crc.getValue() + ":" + contentBytes.length;
            var mergedStream = cache.get(cacheKey);
            if (mergedStream == null) {
                mergedStream = document.getDocument().createCOSStream();
                try (final var out = mergedStream.createOutputStream(COSName.FLATE_DECODE)) {
                    out.write(ContentStreamOptimizer.optimize(contentBytes));
                }
                cache.put(cacheKey, mergedStream);
            }
            page.getCOSObject().setItem(COSName.CONTENTS, mergedStream);
        }
    }

    /** Number of distinct content streams written so far. */
    public int getUniqueStreams() {
        return cache.size();
    }

    // Read each COSStream directly instead of page.getContents(), which routes through
    // COSArrayInputStream and logs EOF as ERROR at each sub-stream boundary.
    static byte[] readContents(final PDPage page) throws IOException {
        final var contentsObj = page.getCOSObject().getDictionaryObject(COSName.CONTENTS);
        if (contentsObj instanceof COSStream cosStream) {
            try (final var s = cosStream.createInputStream()) {
                return s.readAllBytes();
            }
        }
        if (!(contentsObj instanceof COSArray contentsArray)) {
            return null;
        }
        final var baos = new ByteArrayOutputStream();
        for (int i = 0; i < contentsArray.size(); i++) {
            if (contentsArray.getObject(i) instanceof COSStream cosStream) {
                try (final var s = cosStream.createInputStream()) {
                    s.transferTo(baos);
                }
                // A content array is one stream split at token boundaries: "Q" + "q" must not become "Qq".
                baos.write('\n');
            }
        }
        return baos.size() > 0 ? baos.toByteArray() : null;
    }
}
