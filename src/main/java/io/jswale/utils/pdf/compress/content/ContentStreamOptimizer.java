package io.jswale.utils.pdf.compress.content;

import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBoolean;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSFloat;
import org.apache.pdfbox.cos.COSInteger;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSNull;
import org.apache.pdfbox.cos.COSNumber;
import org.apache.pdfbox.cos.COSString;
import org.apache.pdfbox.pdfparser.PDFStreamParser;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

/**
 * Rewrites a page content stream in its most compact form: no comments, only the separators
 * the syntax needs, strings as literals, and numbers without the decimals nobody can see.
 *
 * <p>A coordinate keeps the decimals that move the drawing by at most {@value #MAX_ERROR_PT} pt
 * on the page: the current magnification (cm, and Tm inside text objects) is tracked so that a
 * value drawn 1000 times larger keeps 3 more decimals. Matrices, and the text state whose error
 * adds up from glyph to glyph or line to line (Tc, Tw, Tf, Td...), are only stripped of trailing
 * zeros; colour components keep 3 decimals (under 1/255).</p>
 *
 * <p>Graphics-state operators PDFBox does not know are kept as they are: the parser turns any
 * unknown token into an operator.</p>
 */
final class ContentStreamOptimizer {

    static final double MAX_ERROR_PT = 0.005;
    private static final int COLOUR_DECIMALS = 3;
    private static final int MAX_DECIMALS = 6;
    // Kept exact: matrices, and text state whose error adds up. Tc and Tw apply to every glyph or
    // space, Tf scales every glyph width, TD moves relative to the previous line; and a state
    // set before Tm is used under a magnification not known yet (a barcode drawn with ".13699 Tc"
    // rounded to ".14" drifted 3.6 pt over 100 glyphs).
    private static final Set<String> EXACT_OPERATORS = Set.of("cm", "Tm", "Tc", "Tw", "Tz", "TL", "Ts", "Tf", "TD", "\"");
    private static final Set<String> COLOUR_OPERATORS = Set.of("g", "G", "rg", "RG", "k", "K", "sc", "SC", "scn", "SCN");
    private static final Set<String> TEXT_SPACE_OPERATORS = Set.of("TJ", "Tj", "'");

    private ContentStreamOptimizer() {
    }

    /** The optimised content, or {@code content} itself when it cannot be rewritten or would not shrink. */
    static byte[] optimize(final byte[] content) {
        try {
            return optimize(content, PageContent.parse(content));
        } catch (final IOException | RuntimeException e) {
            return content;
        }
    }

    /** Same as {@link #optimize(byte[])}, with {@code content} already parsed into {@code tokens}. */
    static byte[] optimize(final byte[] content, final List<Object> tokens) {
        try {
            final var optimized = write(tokens);
            if (optimized.length >= content.length || !sameOperators(tokens, new PDFStreamParser(optimized))) {
                return content;
            }
            return optimized;
        } catch (final IOException | RuntimeException e) {
            return content;
        }
    }

    private static byte[] write(final List<Object> tokens) throws IOException {
        final var out = new ByteArrayOutputStream();
        final var operands = new ArrayList<Object>();
        final var saved = new ArrayDeque<Double>();
        var magnification = 1.0;
        var textMagnification = 1.0;
        var needSpace = false;
        // Td moves relative to the previous line: what rounding took from one move is given to the next,
        // so that line N is not N rounding errors away from where it was.
        final var residual = new BigDecimal[]{BigDecimal.ZERO, BigDecimal.ZERO};
        for (final var token : tokens) {
            if (!(token instanceof final Operator operator)) {
                operands.add(token);
                continue;
            }
            final var name = operator.getName();
            if ("BI".equals(name)) {
                // shortcut: inline images keep the page as is, rewrite their dictionary and data if a sample needs it.
                throw new IOException("inline image");
            }
            final int decimals;
            if (EXACT_OPERATORS.contains(name)) {
                decimals = -1;
            } else if (COLOUR_OPERATORS.contains(name)) {
                decimals = COLOUR_DECIMALS;
            } else {
                decimals = decimals(TEXT_SPACE_OPERATORS.contains(name) ? magnification * textMagnification : magnification);
            }
            if ("Td".equals(name) && operands.size() == 2 && operands.stream().allMatch(COSNumber.class::isInstance)) {
                for (var k = 0; k < 2; k++) {
                    final var exact = new BigDecimal(Float.toString(((COSNumber) operands.get(k)).floatValue())).add(residual[k]);
                    final var rounded = exact.setScale(Math.max(decimals, 0), RoundingMode.HALF_EVEN);
                    residual[k] = exact.subtract(rounded);
                    needSpace = writeText(format(rounded), out, needSpace);
                }
            } else {
                for (final var operand : operands) {
                    needSpace = writeToken(operand, decimals, out, needSpace);
                }
            }
            if (needSpace) {
                out.write(' ');
            }
            out.write(name.getBytes(StandardCharsets.ISO_8859_1));
            out.write('\n');
            needSpace = false;

            switch (name) {
                case "q" -> saved.push(magnification);
                case "Q" -> magnification = saved.isEmpty() ? magnification : saved.pop();
                case "cm" -> magnification *= norm(operands);
                case "BT" -> {
                    textMagnification = 1.0;
                    Arrays.fill(residual, BigDecimal.ZERO);
                }
                case "Tm" -> {
                    textMagnification = norm(operands);
                    Arrays.fill(residual, BigDecimal.ZERO);
                }
                default -> {
                }
            }
            operands.clear();
        }
        for (final var operand : operands) {
            needSpace = writeToken(operand, -1, out, needSpace);
        }
        return out.toByteArray();
    }

    /** Decimals so that rounding moves the drawing by at most MAX_ERROR_PT at this magnification. */
    static int decimals(final double magnification) {
        final var d = (int) Math.ceil(Math.log10(magnification * 0.5 / MAX_ERROR_PT) - 1e-9);
        return Math.max(0, Math.min(MAX_DECIMALS, d));
    }

    /** Largest stretch a matrix [a b c d e f] applies to a length; 1 when the operands are not a matrix. */
    private static double norm(final List<Object> operands) {
        if (operands.size() != 6 || !operands.stream().allMatch(COSNumber.class::isInstance)) {
            return 1.0;
        }
        final double a = ((COSNumber) operands.get(0)).floatValue();
        final double b = ((COSNumber) operands.get(1)).floatValue();
        final double c = ((COSNumber) operands.get(2)).floatValue();
        final double d = ((COSNumber) operands.get(3)).floatValue();
        final var norm = Math.max(Math.hypot(a, b), Math.hypot(c, d));
        return norm > 0 && Double.isFinite(norm) ? norm : 1.0;
    }

    /** Writes one token; returns whether it ended with a regular character, so the next regular token needs a space. */
    private static boolean writeToken(final Object token, final int decimals, final ByteArrayOutputStream out, final boolean needSpace) throws IOException {
        if (token instanceof final COSString string) {
            writeLiteral(string.getBytes(), out);
            return false;
        }
        if (token instanceof final COSName name) {
            name.writePDF(out);
            return true;
        }
        if (token instanceof final COSArray array) {
            out.write('[');
            var space = false;
            for (int i = 0; i < array.size(); i++) {
                space = writeToken(array.get(i), decimals, out, space);
            }
            out.write(']');
            return false;
        }
        if (token instanceof final COSDictionary dictionary) {
            out.write('<');
            out.write('<');
            var space = false;
            for (final var entry : dictionary.entrySet()) {
                space = writeToken(entry.getKey(), -1, out, space);
                space = writeToken(entry.getValue(), -1, out, space);
            }
            out.write('>');
            out.write('>');
            return false;
        }
        final String text;
        if (token instanceof final COSInteger integer) {
            text = Long.toString(integer.longValue());
        } else if (token instanceof final COSFloat number) {
            text = formatNumber(number.floatValue(), decimals);
        } else if (token instanceof final COSBoolean bool) {
            text = Boolean.toString(bool.getValue());
        } else if (token == COSNull.NULL) {
            text = "null";
        } else {
            throw new IOException("Unsupported content token: " + token);
        }
        return writeText(text, out, needSpace);
    }

    private static boolean writeText(final String text, final ByteArrayOutputStream out, final boolean needSpace) throws IOException {
        if (needSpace) {
            out.write(' ');
        }
        out.write(text.getBytes(StandardCharsets.ISO_8859_1));
        return true;
    }

    /** Shortest form of the value rounded to {@code decimals} (-1: exact): "0.50" → ".5", "-0.25" → "-.25", "2.0" → "2". */
    static String formatNumber(final float value, final int decimals) {
        var number = new BigDecimal(Float.toString(value));
        if (decimals >= 0 && number.scale() > decimals) {
            number = number.setScale(decimals, RoundingMode.HALF_EVEN);
        }
        return format(number);
    }

    /** "0.50" → ".5", "-0.25" → "-.25", "2.0" → "2". */
    private static String format(final BigDecimal number) {
        if (number.signum() == 0) {
            return "0";
        }
        final var text = number.stripTrailingZeros().toPlainString();
        if (text.startsWith("0.")) {
            return text.substring(1);
        }
        if (text.startsWith("-0.")) {
            return "-" + text.substring(2);
        }
        return text;
    }

    private static void writeLiteral(final byte[] bytes, final ByteArrayOutputStream out) {
        out.write('(');
        for (final var b : bytes) {
            if (b == '(' || b == ')' || b == '\\') {
                out.write('\\');
                out.write(b);
            } else if (b == '\r') {
                // a bare CR in a literal string is read as an end of line, i.e. LF
                out.write('\\');
                out.write('r');
            } else {
                out.write(b);
            }
        }
        out.write(')');
    }

    /** Compared token by token as they are parsed: a second token list would double the heap needed. */
    private static boolean sameOperators(final List<Object> expected, final PDFStreamParser actual) throws IOException {
        for (final var a : expected) {
            final var b = actual.parseNextToken();
            if (b == null || (a instanceof final Operator op ? !(b instanceof final Operator other && op.getName().equals(other.getName()))
                    : a.getClass() != b.getClass() && !(a instanceof COSNumber && b instanceof COSNumber))) {
                return false;
            }
        }
        return actual.parseNextToken() == null;
    }
}
