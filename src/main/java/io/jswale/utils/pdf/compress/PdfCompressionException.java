package io.jswale.utils.pdf.compress;

/** The compression failed, or its result was rejected (larger than the source or than the threshold). */
public class PdfCompressionException extends Exception {

    public PdfCompressionException(final String message) {
        super(message);
    }

    public PdfCompressionException(final String message, final Throwable cause) {
        super(message, cause);
    }

    public PdfCompressionException(final Throwable cause) {
        super(cause);
    }
}
