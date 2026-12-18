package io.jswale.utils.pdf.compress.content;

import io.jswale.utils.pdf.compress.Limits;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.filter.FilterFactory;
import org.apache.pdfbox.pdfparser.PDFStreamParser;
import org.apache.pdfbox.pdmodel.PDPage;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Reads content streams with a bound on their decoded size. PDFBox decodes a whole stream in memory
 * before returning its first byte, so a 1 MB file can hold a content of several GB: the filters are
 * applied here instead, and decoding stops as soon as {@link Limits#MAX_CONTENT_BYTES} is passed.
 *
 * <p>An instance also counts what it decodes against {@link Limits#MAX_DOCUMENT_CONTENT_BYTES}: one
 * content or form drawn by thousands of pages is read again for each of them.</p>
 */
public final class PageContent {

    // Each decode also costs as much as 4 KB of content: a tiny form drawn millions of times is not free.
    private static final int DECODE_COST = 4096;

    private long remaining = Limits.MAX_DOCUMENT_CONTENT_BYTES;

    /**
     * The decoded content of the page, its parts separated by a newline; {@code null} when the page has none.
     *
     * @throws IOException when the content cannot be decoded, is larger than {@link Limits#MAX_CONTENT_BYTES},
     *                     or the document budget is spent
     */
    public byte[] read(final PDPage page) throws IOException {
        final var contents = page.getCOSObject().getDictionaryObject(COSName.CONTENTS);
        if (contents instanceof COSStream stream) {
            return decode(stream);
        }
        if (!(contents instanceof COSArray array)) {
            return null;
        }
        final var max = max();
        final var out = new ByteArrayOutputStream();
        try {
            for (int i = 0; i < array.size(); i++) {
                if (array.getObject(i) instanceof COSStream stream) {
                    charge(DECODE_COST);
                    decode(stream, max - out.size(), out);
                    // A content array is one stream split at token boundaries: "Q" + "q" must not become "Qq".
                    out.write('\n');
                }
            }
        } finally {
            charge(out.size());
        }
        return out.size() > 0 ? out.toByteArray() : null;
    }

    /** The decoded form or page content stream, counted against the document budget. */
    public byte[] decode(final COSStream stream) throws IOException {
        final var max = max();
        charge(DECODE_COST);
        final var out = new ByteArrayOutputStream();
        try {
            decode(stream, max, out);
        } finally {
            // What was decoded before a failure counts too: else a bomb is decoded again by every page.
            charge(out.size());
        }
        return out.toByteArray();
    }

    private long max() throws IOException {
        if (remaining <= 0) {
            throw new IOException("Document content larger than " + Limits.MAX_DOCUMENT_CONTENT_BYTES + " bytes");
        }
        return Math.min(Limits.MAX_CONTENT_BYTES, remaining);
    }

    private void charge(final long bytes) {
        remaining -= bytes;
    }

    /** The tokens of a content stream, or an IOException past {@link Limits#MAX_CONTENT_TOKENS}. */
    public static List<Object> parse(final byte[] content) throws IOException {
        final var parser = new PDFStreamParser(content);
        final var tokens = new ArrayList<>();
        Object token;
        while ((token = parser.parseNextToken()) != null) {
            if (tokens.size() == Limits.MAX_CONTENT_TOKENS) {
                throw new IOException("Content stream with more than " + Limits.MAX_CONTENT_TOKENS + " tokens");
            }
            tokens.add(token);
        }
        return tokens;
    }

    /** The decoded stream, or an IOException as soon as it gets larger than {@code max} bytes. */
    public static byte[] decode(final COSStream stream, final long max) throws IOException {
        final var out = new ByteArrayOutputStream();
        decode(stream, max, out);
        return out.toByteArray();
    }

    /** Writes the decoded stream to {@code sink}, or throws an IOException as soon as it gets larger than {@code max} bytes. */
    public static void decode(final COSStream stream, final long max, final OutputStream sink) throws IOException {
        byte[] data;
        try (final var raw = stream.createRawInputStream()) {
            data = raw.readNBytes((int) Math.max(0, Math.min(max + 1, Integer.MAX_VALUE - 8)));
        }
        if (data.length > max) {
            throw new IOException("Stream larger than " + max + " bytes");
        }
        final var filters = stream.getFilters();
        final var count = filters instanceof COSArray array ? array.size() : filters instanceof COSName ? 1 : 0;
        if (count == 0) {
            sink.write(data);
            return;
        }
        for (int i = 0; i < count; i++) {
            final var name = filters instanceof COSArray array ? array.getName(i) : ((COSName) filters).getName();
            if (name == null) {
                throw new IOException("Invalid filter in " + filters);
            }
            // Only the last filter writes to the sink: the others feed the next one.
            final var stage = i == count - 1 ? null : new ByteArrayOutputStream();
            final var out = new BoundedOutputStream(stage != null ? stage : sink, max);
            try {
                FilterFactory.INSTANCE.getFilter(name).decode(new ByteArrayInputStream(data), out, stream, i);
            } catch (final BoundExceededException e) {
                throw new IOException(e.getMessage(), e);
            }
            if (stage != null) {
                data = stage.toByteArray();
            }
        }
    }

    private static final class BoundedOutputStream extends FilterOutputStream {
        private final long max;
        private long count;

        BoundedOutputStream(final OutputStream out, final long max) {
            super(out);
            this.max = max;
        }

        @Override
        public void write(final int b) throws IOException {
            check(1);
            out.write(b);
        }

        @Override
        public void write(final byte[] b, final int off, final int len) throws IOException {
            check(len);
            out.write(b, off, len);
        }

        private void check(final int len) {
            count += len;
            if (count > max) {
                throw new BoundExceededException(max);
            }
        }
    }

    // Unchecked: some filters catch the IOException of the output stream, and go on decoding.
    private static final class BoundExceededException extends RuntimeException {
        BoundExceededException(final long max) {
            super("Stream larger than " + max + " bytes");
        }
    }
}
