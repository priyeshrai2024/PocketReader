package com.pocket.reader;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Splits a page image into lines and words, then rearranges them to fit a narrow screen. */
final class Reflow {
    /** Copy the source rectangle (sx, sy, sw, sh) to the destination (dx, dy, dw, dh). */
    static final class Op {
        int sx, sy, sw, sh;
        float dx, dy, dw, dh;

        Op(int sx, int sy, int sw, int sh, float k) {
            this.sx = sx;
            this.sy = sy;
            this.sw = sw;
            this.sh = sh;
            dw = sw * k;
            dh = sh * k;
        }

        /** Widens the source and destination together by up to 2 px sideways and 1 px up and down. */
        void grow(int w, int h) {
            float kx = dw / sw, ky = dh / sh;
            int l = Math.min(2, sx), t = Math.min(1, sy);
            int r = Math.min(2, w - sx - sw), b = Math.min(1, h - sy - sh);
            sx -= l;
            sy -= t;
            sw += l + r;
            sh += t + b;
            dx -= l * kx;
            dy -= t * ky;
            dw += (l + r) * kx;
            dh += (t + b) * ky;
        }
    }

    static final class Result {
        final List<Op> ops = new ArrayList<>();
        int height;
    }

    private static final class Line {
        int y, h, base, x0, x1;
        boolean[] cols;
    }

    private static boolean ink(int c) {
        return ((c >> 16) & 255) + ((c >> 8) & 255) + (c & 255) < 600;
    }

    private static List<Line> findLines(int[] px, int w, int h) {
        int[] rows = new int[h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                if (ink(px[y * w + x])) rows[y]++;
            }
        }
        List<Line> lines = new ArrayList<>();
        for (int y = 0; y < h; y++) {
            if (rows[y] == 0) continue;
            int end = y, max = 0;
            while (end + 1 < h && rows[end + 1] > 0) end++;
            Line l = new Line();
            l.y = y;
            l.h = end - y + 1;
            l.cols = new boolean[w];
            l.x0 = w;
            for (int k = y; k <= end; k++) {
                max = Math.max(max, rows[k]);
                for (int x = 0; x < w; x++) {
                    if (ink(px[k * w + x])) {
                        l.cols[x] = true;
                        l.x0 = Math.min(l.x0, x);
                        l.x1 = Math.max(l.x1, x + 1);
                    }
                }
            }
            l.base = end;
            while (l.base > y && rows[l.base] < max * 0.35f) l.base--;
            lines.add(l);
            y = end;
        }
        return lines;
    }

    private static List<int[]> words(Line l, float gap) {
        List<int[]> out = new ArrayList<>();
        int start = l.x0, last = l.x0;
        for (int x = l.x0; x < l.x1; x++) {
            if (!l.cols[x]) continue;
            if (x - last > gap) {
                out.add(new int[] {start, last + 1});
                start = x;
            }
            last = x;
        }
        out.add(new int[] {start, last + 1});
        return out;
    }

    /** Page as printed, with the white margins trimmed, fitted to the width. */
    static Result crop(int[] px, int w, int h, int width) {
        Result r = new Result();
        List<Line> lines = findLines(px, w, h);
        if (lines.isEmpty()) return r;
        int x0 = w, x1 = 0, y0 = lines.get(0).y;
        Line end = lines.get(lines.size() - 1);
        for (Line l : lines) {
            x0 = Math.min(x0, l.x0);
            x1 = Math.max(x1, l.x1);
        }
        int pad = width / 40;
        float k = (width - 2f * pad) / (x1 - x0);
        Op op = new Op(x0, y0, x1 - x0, end.y + end.h - y0, k);
        op.dx = pad;
        op.dy = pad;
        r.ops.add(op);
        r.height = (int) Math.ceil(op.dh) + 2 * pad;
        return r;
    }

    static Result reflow(int[] px, int w, int h, int width, float zoom) {
        Result r = new Result();
        List<Line> lines = findLines(px, w, h);
        if (lines.isEmpty()) return r;
        int[] heights = new int[lines.size()];
        for (int i = 0; i < heights.length; i++) heights[i] = lines.get(i).h;
        Arrays.sort(heights);
        int med = heights[heights.length / 2];

        // the running header is kept, but on its own line so it doesn't join a paragraph
        Line first = lines.get(0);
        boolean header = lines.size() > 1 && first.h < med * 1.4f
                && lines.get(1).y - first.y - first.h > med * 0.6f
                && words(first, w * 0.1f).size() > 1;

        int left = w, right = 0;
        for (Line l : lines) {
            left = Math.min(left, l.x0);
            right = Math.max(right, l.x1);
        }
        int textW = right - left;
        int pad = width / 40;
        float maxW = width - 2f * pad;
        float k = maxW / textW * zoom;

        Flow flow = new Flow(r, pad, maxW, med * k * 0.3f, med * k * 0.45f);
        boolean inParagraph = false;
        int prevEnd = -1;
        for (Line l : lines) {
            int gapBefore = prevEnd < 0 ? med * 2 : l.y - prevEnd;
            prevEnd = l.y + l.h;
            boolean isShort = l.x1 - left < textW * 0.8f;
            boolean heading = isShort && !(header && l == first) && (l.h > med * 1.2f
                    || (gapBefore > med * 0.9f && l.x0 - left < textW * 0.02f));
            boolean indented = l.x0 - left > textW * 0.09f;
            boolean isLong = l.x1 - l.x0 > textW * 0.85f;

            if ((header && l == first) || heading || l.h > med * 2.2f || (indented && !isLong)) {
                // headings, equations and figures stay in one piece
                flow.endLine();
                inParagraph = false;
                int sw = l.x1 - l.x0;
                Op op = new Op(l.x0, l.y, sw, l.h, Math.min(k, maxW / sw));
                flow.block(op, !heading);
                continue;
            }
            if (!inParagraph || l.x0 - left > textW * 0.02f) flow.endParagraph();
            inParagraph = true;
            for (int[] word : words(l, Math.max(2, med * 0.2f))) {
                Op op = new Op(word[0], l.y, word[1] - word[0], l.h, Math.min(k, maxW / (word[1] - word[0])));
                flow.word(op, (l.base - l.y + 1) * (op.dh / l.h));
            }
            if (l.x1 - left < textW * 0.85f) inParagraph = false;
        }
        flow.endLine();
        r.height = (int) Math.ceil(flow.y) + pad;
        for (Op op : r.ops) op.grow(w, h);
        return r;
    }

    /** Places words left to right, aligned on a common baseline. */
    private static final class Flow {
        private final Result out;
        private final float pad, maxW, space, gap;
        private final List<Op> line = new ArrayList<>();
        private final List<Float> ascents = new ArrayList<>();
        private float x;
        float y;

        Flow(Result out, float pad, float maxW, float space, float gap) {
            this.out = out;
            this.pad = pad;
            this.maxW = maxW;
            this.space = space;
            this.gap = gap;
            y = pad;
        }

        void word(Op op, float ascent) {
            if (!line.isEmpty() && x + op.dw > maxW) endLine();
            op.dx = pad + x;
            x += op.dw + space;
            line.add(op);
            ascents.add(ascent);
        }

        void endLine() {
            if (line.isEmpty()) return;
            float up = 0, down = 0;
            for (int i = 0; i < line.size(); i++) {
                up = Math.max(up, ascents.get(i));
                down = Math.max(down, line.get(i).dh - ascents.get(i));
            }
            for (int i = 0; i < line.size(); i++) {
                line.get(i).dy = y + up - ascents.get(i);
                out.ops.add(line.get(i));
            }
            y += up + down + gap;
            line.clear();
            ascents.clear();
            x = 0;
        }

        void endParagraph() {
            endLine();
            if (y > pad) y += gap;
        }

        void block(Op op, boolean centred) {
            y += gap;
            op.dx = pad + (centred ? Math.max(0, (maxW - op.dw) / 2) : 0);
            op.dy = y;
            out.ops.add(op);
            y += op.dh + gap * 2;
        }
    }
}
