package io.jswale.utils.pdf.compress.content;

import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Merges each page's content streams into a single compacted FlateDecode stream, and makes pages
 * with identical content (template pages) share that stream. COSWriter only writes objects
 * reachable from the trailer, so the replaced streams are not written.
 */
public final class PageContentMerger {

    private final PDDocument document;
    // SHA-256 of the content: a 32-bit checksum can be forged so that a page shows another page's content.
    private final Map<String, COSStream> cache = new HashMap<>();

    public PageContentMerger(final PDDocument document) {
        this.document = document;
    }

    /** Merges every page whose content can be read; the others are left as they are. */
    public void mergeAll() {
        final var reader = new PageContent();
        for (final var page : document.getPages()) {
            try {
                final var content = reader.read(page);
                if (content != null) {
                    merge(page, content, PageContent.parse(content));
                }
            } catch (final IOException e) {
                // Unreadable or too large: the page keeps its content.
            }
        }
    }

    /** Replaces the page content with the compacted {@code content}, already parsed into {@code tokens}. */
    public void merge(final PDPage page, final byte[] content, final List<Object> tokens) throws IOException {
        final var key = sha256(content);
        var mergedStream = cache.get(key);
        if (mergedStream == null) {
            mergedStream = document.getDocument().createCOSStream();
            try (final var out = mergedStream.createOutputStream(COSName.FLATE_DECODE)) {
                out.write(ContentStreamOptimizer.optimize(content, tokens));
            }
            cache.put(key, mergedStream);
        }
        page.getCOSObject().setItem(COSName.CONTENTS, mergedStream);
    }

    /** Number of distinct content streams written so far. */
    public int getUniqueStreams() {
        return cache.size();
    }

    static String sha256(final byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every JVM provides SHA-256", e);
        }
    }
}
