package io.jswale.utils.pdf.compress;

/**
 * Bounds on the work a single input file can ask for, so that a hostile PDF (decompression bomb,
 * huge declared image, deeply nested forms) cannot exhaust the heap or the stack: whatever is
 * over a limit is left as it is.
 */
public final class Limits {

    /** Decoded size of one page content (or one form content) that is still rewritten. */
    public static final long MAX_CONTENT_BYTES = 64L << 20;
    /** Tokens of one content that are still parsed: each costs up to ~80 bytes of heap. */
    public static final int MAX_CONTENT_TOKENS = 2_000_000;
    /** Content decoded for the whole document, forms read again for each page that draws them included. */
    public static final long MAX_DOCUMENT_CONTENT_BYTES = 256L << 20;
    /** Decoded size of one embedded font file that is still rewritten. */
    public static final long MAX_FONT_BYTES = 64L << 20;
    /** Pixels of one image that is still decoded: an A4 page scanned at 600 DPI is 35 million. */
    public static final long MAX_IMAGE_PIXELS = 50_000_000L;
    /** Nesting of forms inside forms, and of dictionaries inside dictionaries, that is still followed. */
    public static final int MAX_DEPTH = 64;

    private Limits() {
    }
}
