package io.jswale.utils.pdf.compress;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end check on the sample PDFs with default settings: the output must render the same
 * text on the same pages, and stay within the size reached when this test was written.
 */
@DisplayName("PdfCompressor on sample PDFs")
class PdfCompressorSamplesTest {

    // Output size reached for sample1..sample5 (a 5% margin is allowed for PDFBox upgrades).
    // sample4 keeps its Georgia fonts: Times, narrower, would space its text differently.
    private static final long[] MAX_OUTPUT_SIZE = {4_116_939, 131_944, 92_479, 25_501, 124_418};

    @Test
    @DisplayName("Output keeps every page, its size and its text, and stays compressed")
    void outputKeepsPagesAndText() throws Exception {
        for (var index = 1; index <= 5; index++) {
            final var source = new File(getClass().getResource("/pdf/sample" + index + ".pdf").getFile());
            final var output = java.nio.file.Files.createTempFile("test-compress", ".pdf").toFile();
            final var result = new PdfCompressor(source).destination(output).silent(true).compress();

            assertThat(result.get("compression.success")).as("sample%d compressed", index).isEqualTo(true);
            assertThat(output.length()).as("sample%d size", index).isLessThanOrEqualTo(MAX_OUTPUT_SIZE[index - 1] * 105 / 100);
            try (final var in = Loader.loadPDF(source); final var out = Loader.loadPDF(output)) {
                assertThat(out.getNumberOfPages()).as("sample%d pages", index).isEqualTo(in.getNumberOfPages());
                for (var i = 0; i < in.getNumberOfPages(); i++) {
                    assertThat(out.getPage(i).getMediaBox().toString()).isEqualTo(in.getPage(i).getMediaBox().toString());
                }
                assertThat(text(out)).as("sample%d text", index).isEqualTo(text(in));
            }
        }
    }

    private static String text(final PDDocument document) throws IOException {
        return new PDFTextStripper().getText(document);
    }
}
