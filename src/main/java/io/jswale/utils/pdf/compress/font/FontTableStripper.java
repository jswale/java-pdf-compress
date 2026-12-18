package io.jswale.utils.pdf.compress.font;

import io.jswale.utils.pdf.compress.Limits;
import io.jswale.utils.pdf.compress.content.PageContent;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.pdmodel.PDDocument;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/**
 * Removes tables a PDF reader never uses from the embedded TrueType fonts (FontFile2).
 * The {@code name} table (family names, copyright, licence text) is not among the tables
 * PDF 32000 §9.9 requires; glyph outlines and ids are left untouched.
 */
public final class FontTableStripper {

    static final Set<String> UNUSED_TABLES = Set.of("name");

    private long savedBytes;

    /** Rewrites each embedded TrueType of the document once, and returns the number of fonts rewritten. */
    public int strip(final PDDocument document) throws IOException {
        final var done = Collections.newSetFromMap(new IdentityHashMap<COSStream, Boolean>());
        var stripped = 0;
        for (final var key : document.getDocument().getXrefTable().keySet()) {
            final var object = document.getDocument().getObjectFromPool(key).getObject();
            if (!(object instanceof final COSDictionary descriptor) || !COSName.FONT_DESC.equals(descriptor.getCOSName(COSName.TYPE))) {
                continue;
            }
            final var fontFile = descriptor.getCOSStream(COSName.FONT_FILE2);
            if (fontFile == null || !done.add(fontFile)) {
                continue;
            }
            final byte[] font;
            try {
                font = PageContent.decode(fontFile, Limits.MAX_FONT_BYTES);
            } catch (final IOException e) {
                continue; // too large or broken: left as is
            }
            final var smaller = dropTables(font, UNUSED_TABLES);
            if (smaller == null) {
                continue;
            }
            // The new data is plain FlateDecode: parameters of the old filters (a predictor) would corrupt it.
            fontFile.removeItem(COSName.DECODE_PARMS);
            try (final var out = fontFile.createOutputStream(COSName.FLATE_DECODE)) {
                out.write(smaller);
            }
            fontFile.setInt(COSName.LENGTH1, smaller.length);
            savedBytes += font.length - smaller.length;
            stripped++;
        }
        return stripped;
    }

    public long getSavedBytes() {
        return savedBytes;
    }

    private record Table(String tag, int checksum, int offset, int length) {
    }

    /**
     * The font without the given tables, or {@code null} when none of them is present or the
     * font is not a well-formed TrueType (then it is left as is).
     */
    static byte[] dropTables(final byte[] font, final Set<String> drop) {
        if (font.length < 12) {
            return null;
        }
        final var in = ByteBuffer.wrap(font);
        final var version = in.getInt(0);
        if (version != 0x00010000 && version != 0x74727565) { // 'true': Apple TrueType
            return null;
        }
        final var numTables = in.getShort(4) & 0xFFFF;
        if (12L + 16L * numTables > font.length) {
            return null;
        }
        final var keep = new ArrayList<Table>();
        for (int i = 0; i < numTables; i++) {
            final var entry = 12 + 16 * i;
            final var table = new Table(new String(font, entry, 4, StandardCharsets.ISO_8859_1),
                    in.getInt(entry + 4), in.getInt(entry + 8), in.getInt(entry + 12));
            if (table.offset < 0 || table.length < 0 || (long) table.offset + table.length > font.length) {
                return null;
            }
            if (!drop.contains(table.tag)) {
                keep.add(table);
            }
        }
        if (keep.size() == numTables || keep.isEmpty()) {
            return null;
        }

        final var n = keep.size();
        final var headerLength = 12 + 16 * n;
        var total = headerLength;
        for (final var table : keep) {
            total += (table.length + 3) & ~3;
        }
        final var out = ByteBuffer.allocate(total);
        final var searchEntries = Integer.highestOneBit(n);
        out.putInt(version).putShort((short) n).putShort((short) (searchEntries * 16))
                .putShort((short) Integer.numberOfTrailingZeros(searchEntries)).putShort((short) ((n - searchEntries) * 16));
        var offset = headerLength;
        var headOffset = -1;
        for (final var table : keep) {
            out.put(table.tag.getBytes(StandardCharsets.ISO_8859_1)).putInt(table.checksum).putInt(offset).putInt(table.length);
            if ("head".equals(table.tag) && table.length >= 12) {
                headOffset = offset;
            }
            offset += (table.length + 3) & ~3;
        }
        for (final var table : keep) {
            out.put(font, table.offset, table.length);
            out.position((out.position() + 3) & ~3);
        }

        // head.checkSumAdjustment covers the whole file, which changed.
        if (headOffset >= 0) {
            out.putInt(headOffset + 8, 0);
            var sum = 0;
            for (int i = 0; i < total; i += 4) {
                sum += out.getInt(i);
            }
            out.putInt(headOffset + 8, 0xB1B0AFBA - sum);
        }
        return out.array();
    }
}
