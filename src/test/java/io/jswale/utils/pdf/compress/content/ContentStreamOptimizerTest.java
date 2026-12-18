package io.jswale.utils.pdf.compress.content;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("ContentStreamOptimizer")
class ContentStreamOptimizerTest {

    private static String optimize(final String content) {
        return new String(ContentStreamOptimizer.optimize(content.getBytes(StandardCharsets.ISO_8859_1)), StandardCharsets.ISO_8859_1);
    }

    @Test
    @DisplayName("Numbers are written in their shortest form")
    void formatNumber() {
        assertThat(ContentStreamOptimizer.formatNumber(0.5f, -1)).isEqualTo(".5");
        assertThat(ContentStreamOptimizer.formatNumber(-0.25f, -1)).isEqualTo("-.25");
        assertThat(ContentStreamOptimizer.formatNumber(2.0f, -1)).isEqualTo("2");
        assertThat(ContentStreamOptimizer.formatNumber(595.2756f, 2)).isEqualTo("595.28");
        assertThat(ContentStreamOptimizer.formatNumber(0.001f, 2)).isEqualTo("0");
        assertThat(ContentStreamOptimizer.formatNumber(-0.001f, 2)).isEqualTo("0");
    }

    @Test
    @DisplayName("Decimals kept grow with the magnification")
    void decimals() {
        assertThat(ContentStreamOptimizer.decimals(1)).isEqualTo(2);
        assertThat(ContentStreamOptimizer.decimals(1000)).isEqualTo(5);
        assertThat(ContentStreamOptimizer.decimals(0.01)).isZero();
    }

    @Test
    @DisplayName("Separators are minimal and coordinates rounded under the current matrix")
    void compactsAndRounds() {
        final var content = "q 1 0 0 1 0 0 cm\n0.123456 0.5 m 100.004 200.0 l S Q\n"
                + "q 1000 0 0 1000 0 0 cm 0.123456 0.5 m S Q\n"
                + "BT /F1 12 Tf 0.3333 0.6667 0.1 rg 1 0 0 1 72.123456 700 Tm [(Hello) -250.5 (W\\(o\\)rld)] TJ ET\n";
        assertThat(optimize(content)).isEqualTo("q\n1 0 0 1 0 0 cm\n.12 .5 m\n100 200 l\nS\nQ\n"
                + "q\n1000 0 0 1000 0 0 cm\n.12346 .5 m\nS\nQ\n"
                + "BT\n/F1 12 Tf\n.333 .667 .1 rg\n1 0 0 1 72.12346 700 Tm\n[(Hello)-250.5(W\\(o\\)rld)]TJ\nET\n");
    }

    @Test
    @DisplayName("Hex strings become literals, binary bytes are kept")
    void hexStrings() {
        assertThat(optimize("BT <0028002900ff0d> Tj ET")).isEqualTo("BT\n(\0\\(\0\\)\0\u00ff\\r)Tj\nET\n");
    }

    @Test
    @DisplayName("Content with an inline image is left as is")
    void inlineImageUntouched() {
        final var content = "q  10 0 0 10 0 0 cm BI /W 1 /H 1 /BPC 8 /CS /G ID \u0080 EI Q   ";
        assertThat(optimize(content)).isEqualTo(content);
    }

    @Test
    @DisplayName("Content that would not shrink is left as is")
    void notShrunkUntouched() {
        assertThat(optimize("q\nQ\n")).isEqualTo("q\nQ\n");
    }

    @Test
    @DisplayName("Text state whose error adds up glyph after glyph, or line after line, is kept exact")
    void cumulativeTextStateKeptExact() {
        final var content = "BT .13699 Tc 1.23456 Tw 9.87654 TL 0 -12.34567 Td 1.5 -2.25 TD /F1 11.98765 Tf 12 0 0 39.6 79.6153 32.8628 Tm (a) Tj ET\n"
                .getBytes(StandardCharsets.US_ASCII);
        final var optimized = new String(ContentStreamOptimizer.optimize(content), StandardCharsets.US_ASCII);
        for (final var exact : java.util.List.of(".13699 Tc", "1.23456 Tw", "9.87654 TL", "1.5 -2.25 TD", "11.98765 Tf")) {
            assertThat(optimized).contains(exact);
        }
    }

    @Test
    @DisplayName("Rounding of successive Td moves does not add up: the 100th line stays within the error bound")
    void tdRoundingDoesNotDrift() {
        final var content = ("BT /F1 1 Tf " + "0 -12.34567 Td (a) Tj ".repeat(100) + "ET\n").getBytes(StandardCharsets.US_ASCII);
        final var optimized = new String(ContentStreamOptimizer.optimize(content), StandardCharsets.US_ASCII);
        var y = java.math.BigDecimal.ZERO;
        final var matcher = java.util.regex.Pattern.compile("0 (-?[\\d.]+) Td").matcher(optimized);
        var moves = 0;
        while (matcher.find()) {
            y = y.add(new java.math.BigDecimal(matcher.group(1).replace("-.", "-0.")));
            moves++;
        }
        assertThat(moves).isEqualTo(100);
        assertThat(optimized).as("rounded").doesNotContain("12.34567");
        assertThat(y.subtract(new java.math.BigDecimal("-1234.567")).abs()).isLessThanOrEqualTo(new java.math.BigDecimal("0.005"));
    }
}
