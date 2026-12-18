package io.jswale.utils.pdf.compress;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The library runs in applications on SLF4J 1.7 as well as 2.x: Maven keeps the application's version,
 * and the 2.x fluent API (log.atDebug()...) would fail there with a NoSuchMethodError.
 */
@DisplayName("SLF4J compatibility")
class Slf4jCompatibilityTest {

    @Test
    @DisplayName("No compiled class uses the SLF4J 2.x fluent API")
    void noFluentApi() throws Exception {
        final var classes = Path.of(PdfCompressor.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        try (final var files = Files.walk(classes)) {
            final var offenders = files.filter(path -> path.toString().endsWith(".class"))
                    .filter(path -> {
                        try {
                            final var bytes = new String(Files.readAllBytes(path), StandardCharsets.ISO_8859_1);
                            return bytes.contains("org/slf4j/spi/LoggingEventBuilder");
                        } catch (final java.io.IOException e) {
                            throw new IllegalStateException(e);
                        }
                    })
                    .map(path -> classes.relativize(path).toString())
                    .toList();
            assertThat(offenders).isEmpty();
        }
    }
}
