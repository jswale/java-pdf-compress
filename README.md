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
| `compressImages` | `true` | Recompresses images as JPEG (optimised Huffman tables), downscaled to `imageTargetDpi` |
| `imageCompressionQuality` | `0.3` | JPEG quality, `0.0` to `1.0` |
| `imageTargetDpi` | `150` | Images rendered above this resolution are downscaled |
| `imageToGreyscale` | `true` | Converts images to greyscale |
| `imageToBilevel` | `false` | Scanned documents: black and white CCITT G4 images (threshold computed per image). Grey areas and photos are lost |
| `compressFonts` | `true` | Replaces simple TrueType/Type1 fonts with the standard 14 fonts, strips the `name` table from the others |
| `removeAnnotations` | `false` | Removes annotations and the AcroForm |
| `removeMetadata` | `true` | Clears the document information; XMP is kept when the file declares output intents (PDF/A) |
| `threshold` | none | Fails when the output is larger |
| `silent` | `false` | Keeps the source instead of failing when the output is not smaller |

`compress()` returns a summary (sizes, duration, counts) and throws `PdfCompressionException`
when compression fails or its result is rejected.

## Pipeline

1. Font substitution with the standard 14 fonts, for fonts using a standard encoding only.
2. Font table stripping: the `name` table of embedded TrueType fonts (unused by PDF readers).
3. Stream deduplication: identical images, forms and font files are shared.
4. Image recompression, at the resolution each image is actually drawn at.
5. Unused resource cleanup, per resources dictionary shared by several pages.
6. Content compaction: minimal separators, and numbers rounded so that the drawing moves by at
   most 0.005 pt under the current transformation matrix.
7. In-place save, keeping document-level data (embedded files such as Factur-X XML,
   PDF/A output intents, outlines, structure tree).

## Build

```sh
mvn test
```

Requires Java 21.

## License

MIT, see [LICENSE](LICENSE).
