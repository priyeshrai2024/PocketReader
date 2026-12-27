package com.pocket.reader;

import com.tom_roush.pdfbox.io.MemoryUsageSetting;
import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.pdmodel.PDPage;
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle;
import com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionGoTo;
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotation;
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink;
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDDestination;
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDNamedDestination;
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageDestination;
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline;
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem;
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineNode;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/** Chapter list and in-book links, which Android's own PDF renderer doesn't expose. */
final class BookInfo {
    static final class Chapter {
        final String title;
        final int page, depth;

        Chapter(String title, int page, int depth) {
            this.title = title;
            this.page = page;
            this.depth = depth;
        }
    }

    /** A link's rectangle, as fractions of the page measured from the top left. */
    static final class Link {
        final float left, top, right, bottom;
        final int page;

        Link(float left, float top, float right, float bottom, int page) {
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
            this.page = page;
        }
    }

    private final PDDocument doc;
    final List<Chapter> chapters = new ArrayList<>();

    BookInfo(InputStream in) throws IOException {
        doc = PDDocument.load(in, MemoryUsageSetting.setupTempFileOnly());
        PDDocumentOutline outline = doc.getDocumentCatalog().getDocumentOutline();
        if (outline != null) walk(outline, 0);
    }

    private void walk(PDOutlineNode node, int depth) {
        for (PDOutlineItem item : node.children()) {
            try {
                PDPage page = item.findDestinationPage(doc);
                if (page != null) {
                    chapters.add(new Chapter(item.getTitle(), doc.getPages().indexOf(page), depth));
                }
            } catch (IOException ignored) {
                // a broken entry is skipped
            }
            if (depth < 2) walk(item, depth + 1);
        }
    }

    synchronized List<Link> links(int index) {
        List<Link> out = new ArrayList<>();
        try {
            PDPage page = doc.getPage(index);
            PDRectangle box = page.getCropBox();
            for (PDAnnotation a : page.getAnnotations()) {
                if (!(a instanceof PDAnnotationLink)) continue;
                PDAnnotationLink link = (PDAnnotationLink) a;
                PDDestination dest = link.getDestination();
                if (dest == null && link.getAction() instanceof PDActionGoTo) {
                    dest = ((PDActionGoTo) link.getAction()).getDestination();
                }
                if (dest instanceof PDNamedDestination) {
                    dest = doc.getDocumentCatalog().findNamedDestinationPage((PDNamedDestination) dest);
                }
                if (!(dest instanceof PDPageDestination)) continue;
                int target = ((PDPageDestination) dest).retrievePageNumber();
                if (target < 0) continue;
                PDRectangle r = a.getRectangle();
                out.add(new Link(
                        (r.getLowerLeftX() - box.getLowerLeftX()) / box.getWidth(),
                        (box.getUpperRightY() - r.getUpperRightY()) / box.getHeight(),
                        (r.getUpperRightX() - box.getLowerLeftX()) / box.getWidth(),
                        (box.getUpperRightY() - r.getLowerLeftY()) / box.getHeight(),
                        target));
            }
        } catch (Exception ignored) {
            // no links for this page
        }
        return out;
    }

    synchronized void close() {
        try {
            doc.close();
        } catch (IOException ignored) {
        }
    }
}
