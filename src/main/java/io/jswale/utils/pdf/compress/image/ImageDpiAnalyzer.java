package io.jswale.utils.pdf.compress.image;

import io.jswale.utils.pdf.compress.Limits;
import io.jswale.utils.pdf.compress.content.PageContent;
import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.contentstream.operator.OperatorName;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSNumber;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.util.Matrix;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Follows the Current Transformation Matrix (CTM) through page content streams to find the size each
 * image is drawn at, and so its effective DPI.
 *
 * <p>Results are a COSStream → minEffectiveDpi map. The DPI value is the minimum across all occurrences
 * on all pages analysed, so that an image is only downscaled when it is safe for every occurrence.
 * An image on a page that could not be read entirely gets 0: it is never downscaled.</p>
 *
 * <p>Forms are read with the {@link PageContent} budget each time they are drawn: forms that draw each
 * other 100 times over 6 levels would otherwise be expanded 10^12 times.</p>
 */
public class ImageDpiAnalyzer {

    private static final Logger log = LoggerFactory.getLogger(ImageDpiAnalyzer.class);

    private final PageContent reader;
    // COSStream identity → minimum effective DPI observed across all Do invocations
    private final Map<COSStream, Float> minEffectiveDpiMap = new HashMap<>();

    public ImageDpiAnalyzer() {
        this(new PageContent());
    }

    /** @param reader reads the forms drawn by the pages, against the document budget it shares with the caller */
    public ImageDpiAnalyzer(final PageContent reader) {
        this.reader = reader;
    }

    /** Reads the page content and analyses it. */
    public void analyzePage(final PDPage page) {
        if (!hasImage(page)) {
            return;
        }
        try {
            final var content = reader.read(page);
            analyze(page, content == null ? List.of() : PageContent.parse(content));
        } catch (final IOException e) {
            log.trace("Page content not readable: {}", e.getMessage());
            neverDownscale(page);
        }
    }

    /** Marks the images of a page whose content could not be read: they are never downscaled. */
    public void neverDownscale(final PDPage page) {
        if (page.getResources() != null) {
            neverDownscale(page.getResources().getCOSObject(), Collections.newSetFromMap(new IdentityHashMap<>()), 0);
        }
    }

    /** Analyses the page, whose content is already parsed into {@code tokens}. */
    public void analyze(final PDPage page, final List<Object> tokens) {
        if (!hasImage(page)) {
            return;
        }
        final var resources = page.getResources().getCOSObject();
        final var found = new HashMap<COSStream, Float>();
        try {
            walk(tokens, resources, new Matrix(), found, new HashSet<>(), 0);
            found.forEach((image, dpi) -> minEffectiveDpiMap.merge(image, dpi, Math::min));
        } catch (final IOException e) {
            log.trace("Form content not readable: {}", e.getMessage());
            neverDownscale(resources, Collections.newSetFromMap(new IdentityHashMap<>()), 0);
        }
    }

    public Map<COSStream, Float> getMinEffectiveDpiMap() {
        return minEffectiveDpiMap;
    }

    private static boolean hasImage(final PDPage page) {
        // Following the CTM is the costly part: skip pages that draw no image XObject.
        final var resources = page.getResources();
        return resources != null && hasImage(resources.getCOSObject(), Collections.newSetFromMap(new IdentityHashMap<>()));
    }

    /** Whether the resources, or those of a form they hold, declare an image XObject. */
    static boolean hasImage(final COSDictionary resources, final Set<COSDictionary> visited) {
        return hasImage(resources, visited, 0);
    }

    private static boolean hasImage(final COSDictionary resources, final Set<COSDictionary> visited, final int depth) {
        if (resources == null || depth > Limits.MAX_DEPTH || !visited.add(resources)) {
            return false;
        }
        final var xobjects = resources.getCOSDictionary(COSName.XOBJECT);
        if (xobjects == null) {
            return false;
        }
        for (final var key : xobjects.keySet()) {
            if (xobjects.getDictionaryObject(key) instanceof final COSStream stream) {
                final var subtype = stream.getCOSName(COSName.SUBTYPE);
                if (COSName.IMAGE.equals(subtype)
                        || COSName.FORM.equals(subtype) && hasImage(stream.getCOSDictionary(COSName.RESOURCES), visited, depth + 1)) {
                    return true;
                }
            }
        }
        return false;
    }

    private void neverDownscale(final COSDictionary resources, final Set<COSDictionary> visited, final int depth) {
        if (resources == null || depth > Limits.MAX_DEPTH || !visited.add(resources)) {
            return;
        }
        final var xobjects = resources.getCOSDictionary(COSName.XOBJECT);
        if (xobjects == null) {
            return;
        }
        for (final var key : xobjects.keySet()) {
            if (xobjects.getDictionaryObject(key) instanceof final COSStream stream) {
                final var subtype = stream.getCOSName(COSName.SUBTYPE);
                if (COSName.IMAGE.equals(subtype)) {
                    minEffectiveDpiMap.put(stream, 0f);
                } else if (COSName.FORM.equals(subtype)) {
                    // A form without /Resources uses those of the page, already visited.
                    neverDownscale(stream.getCOSDictionary(COSName.RESOURCES), visited, depth + 1);
                }
            }
        }
    }

    /** A form drawn with these resources at this size: drawn again elsewhere, it finds the same DPIs. */
    private record FormDraw(COSStream form, COSDictionary resources, float a, float b, float c, float d) {
    }

    private void walk(final List<Object> tokens, final COSDictionary resources, final Matrix initialCtm,
                      final Map<COSStream, Float> found, final Set<FormDraw> drawn, final int depth) throws IOException {
        final var saved = new ArrayDeque<Matrix>();
        var ctm = initialCtm;
        for (var i = 0; i < tokens.size(); i++) {
            if (!(tokens.get(i) instanceof final Operator operator)) {
                continue;
            }
            switch (operator.getName()) {
                case OperatorName.SAVE -> saved.push(ctm);
                case OperatorName.RESTORE -> ctm = saved.isEmpty() ? ctm : saved.pop();
                case OperatorName.CONCAT -> {
                    final var matrix = matrix(tokens, i);
                    if (matrix != null) {
                        ctm = matrix.multiply(ctm);
                    }
                }
                case OperatorName.DRAW_OBJECT -> {
                    if (i > 0 && tokens.get(i - 1) instanceof final COSName name) {
                        draw(name, resources, ctm, found, drawn, depth);
                    }
                }
                default -> {
                }
            }
        }
    }

    private void draw(final COSName name, final COSDictionary resources, final Matrix ctm,
                      final Map<COSStream, Float> found, final Set<FormDraw> drawn, final int depth) throws IOException {
        final var xobjects = resources.getCOSDictionary(COSName.XOBJECT);
        if (xobjects == null || !(xobjects.getDictionaryObject(name) instanceof final COSStream xobject)) {
            return;
        }
        final var subtype = xobject.getCOSName(COSName.SUBTYPE);
        if (COSName.IMAGE.equals(subtype)) {
            final var dpi = effectiveDpi(xobject.getInt(COSName.WIDTH), xobject.getInt(COSName.HEIGHT), ctm);
            if (dpi > 0) {
                found.merge(xobject, dpi, Math::min);
            }
        } else if (COSName.FORM.equals(subtype)
                && drawn.add(new FormDraw(xobject, resources, ctm.getScaleX(), ctm.getShearY(), ctm.getShearX(), ctm.getScaleY()))) {
            if (depth >= Limits.MAX_DEPTH) {
                throw new IOException("Forms nested deeper than " + Limits.MAX_DEPTH);
            }
            final var own = xobject.getCOSDictionary(COSName.RESOURCES);
            final var formCtm = Matrix.createMatrix(xobject.getDictionaryObject(COSName.MATRIX)).multiply(ctm);
            walk(PageContent.parse(reader.decode(xobject)), own != null ? own : resources, formCtm, found, drawn, depth + 1);
        }
    }

    /**
     * The image's unit square is mapped to the page by the CTM: column (a, b) is the drawn width,
     * column (c, d) the drawn height. The lower DPI of the two axes, 0 when the image is not drawn.
     */
    static float effectiveDpi(final int width, final int height, final Matrix ctm) {
        final var drawnWidthPt = Math.hypot(ctm.getScaleX(), ctm.getShearY());
        final var drawnHeightPt = Math.hypot(ctm.getShearX(), ctm.getScaleY());
        if (width <= 0 || height <= 0 || !(drawnWidthPt > 0) || !(drawnHeightPt > 0)) {
            return 0;
        }
        return (float) Math.min(width / (drawnWidthPt / 72.0), height / (drawnHeightPt / 72.0));
    }

    /** The matrix operands of the operator at {@code index}, or {@code null} when they are not 6 numbers. */
    private static Matrix matrix(final List<Object> tokens, final int index) {
        if (index < 6) {
            return null;
        }
        final var values = new float[6];
        for (var j = 0; j < 6; j++) {
            if (!(tokens.get(index - 6 + j) instanceof final COSNumber number)) {
                return null;
            }
            values[j] = number.floatValue();
        }
        return new Matrix(values[0], values[1], values[2], values[3], values[4], values[5]);
    }
}
