package io.jswale.utils.pdf.compress.font;

import io.jswale.utils.pdf.compress.Limits;
import io.jswale.utils.pdf.compress.content.PageContent;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSObject;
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
        final var fontFiles = new FontFiles();
        for (final var page : document.getPages()) {
            if (page.getResources() != null) {
                fontFiles.collect(page.getResources().getCOSObject(), 0);
            }
            if (page.getCOSObject().getDictionaryObject(COSName.ANNOTS) instanceof final COSArray annotations) {
                for (var i = 0; i < annotations.size(); i++) {
                    if (annotations.getObject(i) instanceof final COSDictionary annotation) {
                        fontFiles.collectAppearance(annotation.getDictionaryObject(COSName.AP), 0);
                    }
                }
            }
        }
        if (document.getDocumentCatalog().getCOSObject().getDictionaryObject(COSName.ACRO_FORM) instanceof final COSDictionary form) {
            fontFiles.collect(form.getCOSDictionary(COSName.DR), 0);
        }
        var stripped = 0;
        for (final var fontFile : fontFiles.found) {
            if (strip(fontFile)) {
                stripped++;
            }
        }
        return stripped;
    }

    private boolean strip(final COSStream fontFile) throws IOException {
        final byte[] font;
        try {
            font = PageContent.decode(fontFile, Limits.MAX_FONT_BYTES);
        } catch (final IOException e) {
            return false; // too large or broken: left as is
        }
        final var smaller = dropTables(font, UNUSED_TABLES);
        if (smaller == null) {
            return false;
        }
        // The new data is plain FlateDecode: parameters of the old filters (a predictor) would corrupt it.
        fontFile.removeItem(COSName.DECODE_PARMS);
        try (final var out = fontFile.createOutputStream(COSName.FLATE_DECODE)) {
            out.write(smaller);
        }
        fontFile.setInt(COSName.LENGTH1, smaller.length);
        savedBytes += font.length - smaller.length;
        return true;
    }

    /**
     * The FontFile2 streams of the fonts the document draws with: found through the resources, not by
     * loading every object of the file (a tagged PDF can hold 100,000 structure elements).
     */
    private static final class FontFiles {
        final Set<COSStream> found = Collections.newSetFromMap(new IdentityHashMap<>());
        private final Set<COSDictionary> visited = Collections.newSetFromMap(new IdentityHashMap<>());

        void collect(final COSDictionary resources, final int depth) {
            if (resources == null || depth > Limits.MAX_DEPTH || !visited.add(resources)) {
                return;
            }
            final var fonts = resources.getCOSDictionary(COSName.FONT);
            if (fonts != null) {
                for (final var value : fonts.getValues()) {
                    if (resolve(value) instanceof final COSDictionary font) {
                        addFontFile(font);
                        if (font.getDictionaryObject(COSName.DESCENDANT_FONTS) instanceof final COSArray descendants) {
                            for (var i = 0; i < descendants.size(); i++) {
                                if (descendants.getObject(i) instanceof final COSDictionary descendant) {
                                    addFontFile(descendant);
                                }
                            }
                        }
                        collect(font.getCOSDictionary(COSName.RESOURCES), depth + 1); // Type3 glyphs
                    }
                }
            }
            // Forms, and tiling patterns: both have content, so resources of their own.
            for (final var key : new COSName[]{COSName.XOBJECT, COSName.PATTERN}) {
                final var dict = resources.getCOSDictionary(key);
                if (dict != null) {
                    for (final var value : dict.getValues()) {
                        if (resolve(value) instanceof final COSStream stream) {
                            collect(stream.getCOSDictionary(COSName.RESOURCES), depth + 1);
                        }
                    }
                }
            }
        }

        /** An appearance dictionary: /N /R /D, each a form or a dictionary of forms by state. */
        void collectAppearance(final COSBase appearance, final int depth) {
            final var base = resolve(appearance);
            if (base instanceof final COSStream form) {
                collect(form.getCOSDictionary(COSName.RESOURCES), depth + 1);
            } else if (base instanceof final COSDictionary dict && depth < 2) {
                for (final var value : dict.getValues()) {
                    collectAppearance(value, depth + 1);
                }
            }
        }

        private void addFontFile(final COSDictionary font) {
            if (font.getDictionaryObject(COSName.FONT_DESC) instanceof final COSDictionary descriptor
                    && descriptor.getDictionaryObject(COSName.FONT_FILE2) instanceof final COSStream fontFile) {
                found.add(fontFile);
            }
        }

        private static COSBase resolve(final COSBase value) {
            return value instanceof final COSObject object ? object.getObject() : value;
        }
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
