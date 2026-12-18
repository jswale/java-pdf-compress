# pdf-compressor

Pure-Java PDF compression on top of [Apache PDFBox](https://pdfbox.apache.org/) 3.
Text stays vector and searchable: nothing is rasterised.

## Usage

```java
Map<Object, Object> summary = new PdfCompressor(new File("in.pdf"))
        .destination(new File("out.pdf")) // default: the source is replaced
        .compress();
```

| Option | Default | Effect |
|---|---|---|
| `compressImages` | `true` | Recompresses images as JPEG (optimised Huffman tables), downscaled to `imageTargetDpi`. A JPEG already at `imageCompressionQuality` or below, that needs no downscaling or greyscale, is kept as is: encoding it again would only lose quality |
| `imageCompressionQuality` | `0.3` | JPEG quality, `0.0` to `1.0` |
| `imageTargetDpi` | `150` | Images rendered above this resolution are downscaled |
| `imageToGreyscale` | `false` | Converts images to greyscale |
| `imageToBilevel` | `false` | Scanned documents: black and white CCITT G4 images (threshold computed per image). Grey areas and photos are lost |
| `compressFonts` | `true` | Replaces Arial, Times New Roman and Courier New (simple TrueType/Type1 fonts) with Helvetica, Times and Courier, which have the same glyph widths, strips the `name` table from the others. PDF/A files keep their embedded fonts |
| `removeAnnotations` | `false` | Removes annotations and the AcroForm |
| `removeMetadata` | `true` | Clears the document information; XMP is kept when the file declares output intents (PDF/A) |
| `reprotectEncrypted` | `false` | Compresses PDFs encrypted without an open password (permissions only), keeping their permissions under a new random owner password, the original one being unknown |
| `threshold` | none | Fails when the output is larger |
| `silent` | `false` | Keeps the source instead of failing when the output is not smaller (copied to `destination` when there is one) |

`compress()` returns a summary (sizes, duration, counts) and throws `PdfCompressionException`
when compression fails or its result is rejected. Signed PDFs are refused: rewriting the file
would invalidate the signature. Encrypted PDFs are refused too, unless they open without a
password and `reprotectEncrypted` is set.

The output is written to a temporary file next to the target, then moved over it atomically:
the source is never half written, and a replaced file keeps its permissions.

## Logging

The library logs through `slf4j-api` only, with the API of SLF4J 1.7 (a test checks it): it runs
in applications on SLF4J 1.7 or 2.x, whichever version Maven keeps. The application provides the
backend (Logback, Log4j 2...). PDFBox logs through `commons-logging`: add `jcl-over-slf4j` to route
its messages to the same place (Spring Boot already does).

## Hostile input

A small file can ask for a lot of work. Whatever is over one of the limits in `Limits` is left as
it is:
- page and form contents decoding to more than 64 MB, or holding more than 2 million tokens;
- more than 256 MB of content decoded for the whole document, forms counted each time a page draws
  them: the pages after that are kept as they are;
- images over 50 million pixels, including what a JPEG header or CCITT parameters declare, images
  whose data decodes beyond their declared size, and JPEG 2000 and JBIG2 images;
- embedded font files decoding to more than 64 MB;
- forms or objects nested more than 64 levels deep.

Streams are decoded with these bounds (PDFBox itself would decode a whole stream in memory first).
Identical streams and pages are shared only when their SHA-256 digests match.

## Pipeline

1. Font substitution with the standard 14 fonts, for Arial, Times New Roman and Courier New using a
   standard encoding only: other fonts (Calibri, Verdana...) are narrower or wider, their text would overlap.
2. Font table stripping: the `name` table of embedded TrueType fonts (unused by PDF readers).
3. Stream deduplication: identical images, forms and font files are shared.
4. Unused resource cleanup, per resources dictionary shared by several pages, including what the
   forms drawn by a page use from its resources. Default colour spaces are always kept.
5. Content compaction: minimal separators, and numbers rounded so that the drawing moves by at
   most 0.005 pt under the current transformation matrix. Steps 4 and 5 and the DPI analysis of
   step 6 read each page content once, and pages sharing a content and its resources only once.
6. Image recompression, at the resolution each image is actually drawn at. An image on a page that
   could not be read entirely is not downscaled.
7. In-place save, keeping document-level data (embedded files such as Factur-X XML,
   PDF/A output intents, outlines, structure tree).

## Build

```sh
mvn test
```

Requires Java 21.

## License

MIT, see [LICENSE](LICENSE).
