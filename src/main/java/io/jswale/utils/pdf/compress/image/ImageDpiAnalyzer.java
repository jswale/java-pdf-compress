package io.jswale.utils.pdf.compress.image;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


import org.apache.pdfbox.contentstream.PDFStreamEngine;
import org.apache.pdfbox.contentstream.operator.DrawObject;
import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.contentstream.operator.state.Concatenate;
import org.apache.pdfbox.contentstream.operator.state.Restore;
import org.apache.pdfbox.contentstream.operator.state.Save;
import org.apache.pdfbox.contentstream.operator.state.SetGraphicsStateParameters;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.graphics.PDXObject;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;

import java.io.IOException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.HashMap;
import java.util.List;
import java.util.Map;


/**
 * Parses page content streams to determine the actual rendered size of each image
 * by reading the Current Transformation Matrix (CTM) at each {@code Do} operator
 * invocation, then computes the effective DPI at which the image appears on the page.
 *
 * <p>Results are a COSStream → minEffectiveDpi map. The DPI value is the minimum
 * across all occurrences across all pages analysed, ensuring downscaling is only
 * applied when it is safe for every occurrence on every page.</p>
 */
public class ImageDpiAnalyzer extends PDFStreamEngine {

    private static final Logger log = LoggerFactory.getLogger(ImageDpiAnalyzer.class);

    // COSStream identity → minimum effective DPI observed across all Do invocations
    private final Map<COSStream, Float> minEffectiveDpiMap = new HashMap<>();

    public ImageDpiAnalyzer() {
        addOperator(new Save(this));
        addOperator(new Restore(this));
        addOperator(new Concatenate(this));
        addOperator(new SetGraphicsStateParameters(this));
        addOperator(new DrawObject(this)); // handles form recursion
    }

    public void analyzePage(final PDPage page) {
        // Parsing the content is the costly part of the pipeline: skip pages that draw no image XObject.
        final var resources = page.getResources();
        if (resources == null || !hasImage(resources.getCOSObject(), Collections.newSetFromMap(new IdentityHashMap<>()))) {
            return;
        }
        try {
            processPage(page);
        } catch (final IOException e) {
            log.trace("Error analysing page content stream: {}", e.getMessage());
        }
    }

    /** Whether the resources, or those of a form they hold, declare an image XObject. */
    static boolean hasImage(final COSDictionary resources, final Set<COSDictionary> visited) {
        if (resources == null || !visited.add(resources)) {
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
                        || COSName.FORM.equals(subtype) && hasImage(stream.getCOSDictionary(COSName.RESOURCES), visited)) {
                    return true;
                }
            }
        }
        return false;
    }

    public Map<COSStream, Float> getMinEffectiveDpiMap() {
        return minEffectiveDpiMap;
    }

    @Override
    protected void processOperator(final Operator operator, final List<COSBase> operands) throws IOException {
        if ("Do".equals(operator.getName()) && !operands.isEmpty() && operands.get(0) instanceof final COSName name) {
            try {
                final PDXObject xobject = getResources().getXObject(name);
                if (xobject instanceof final PDImageXObject image) {
                    final var ctm = getGraphicsState().getCurrentTransformationMatrix();
                    // In PDF, an image's unit square is mapped to the page by the CTM.
                    // Column (1,0) → (a, b): rendered width vector.
                    // Column (0,1) → (c, d): rendered height vector.
                    final var a = ctm.getScaleX();
                    final var b = ctm.getShearY();
                    final var c = ctm.getShearX();
                    final var d = ctm.getScaleY();
                    final var renderedWidthPt  = Math.sqrt((double) a * a + (double) b * b);
                    final var renderedHeightPt = Math.sqrt((double) c * c + (double) d * d);

                    if (renderedWidthPt > 0 && renderedHeightPt > 0) {
                        final var effectiveDpiX = (float) (image.getWidth()  / (renderedWidthPt  / 72.0));
                        final var effectiveDpiY = (float) (image.getHeight() / (renderedHeightPt / 72.0));
                        // Min across both axes: if either axis is below target we must not downscale
                        final var effectiveDpi = Math.min(effectiveDpiX, effectiveDpiY);
                        // Track minimum across all pages: only downscale when ALL occurrences exceed target
                        minEffectiveDpiMap.merge(image.getCOSObject(), effectiveDpi, Math::min);
                        log.atTrace().log(() -> String.format(
                                "Image '%s': %dx%d px, rendered %.1fx%.1f pt → effectiveDpi=%.1f",
                                name.getName(), image.getWidth(), image.getHeight(),
                                renderedWidthPt, renderedHeightPt, effectiveDpi));
                    }
                }
            } catch (final IOException e) {
                log.trace("Error getting XObject '{}': {}", name.getName(), e.getMessage());
            }
        }
        // Call super so registered operators (Save/Restore/Concatenate) maintain CTM state,
        // and DrawObject handles form XObject recursion.
        super.processOperator(operator, operands);
    }
}
