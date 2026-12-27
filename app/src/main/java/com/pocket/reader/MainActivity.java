package com.pocket.reader;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.text.InputType;
import android.util.LruCache;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import com.tom_roush.pdfbox.android.PDFBoxResourceLoader;

import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final int PICK = 1;
    private static final int RENDER_WIDTH = 1400;
    private static final int SLICE = 2048;
    private static final String[] THEMES = {"Light", "Sepia", "Dark"};

    // PdfRenderer is not thread safe: it is only touched on this one thread
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private PdfRenderer renderer;
    private final ExecutorService reader = Executors.newSingleThreadExecutor();
    private volatile BookInfo info;
    private volatile String opening;
    private final ArrayDeque<Integer> history = new ArrayDeque<>();
    private PageSlider slider;

    private static final class Rendered {
        final Bitmap[] slices;
        final List<RectF> areas = new ArrayList<>();
        final List<Integer> targets = new ArrayList<>();

        Rendered(Bitmap[] slices) { this.slices = slices; }
    }

    private LruCache<String, Rendered> cache;
    private SharedPreferences prefs;
    private ListView list;
    private View bar;
    private Button flowButton, themeButton, markButton, pageButton;

    private String book;
    private int pages = 0;
    private volatile int generation = 0;
    private volatile int current = 0;
    private int width = 0;
    private float zoom;
    private boolean flow;
    private int theme;

    private static final class Holder extends LinearLayout {
        TextView title;
        LinearLayout body;
        volatile String want;

        Holder(Activity a) {
            super(a);
            setOrientation(VERTICAL);
            title = new TextView(a);
            title.setGravity(Gravity.CENTER);
            title.setPadding(0, 16, 0, 8);
            body = new LinearLayout(a);
            body.setOrientation(VERTICAL);
            addView(title);
            addView(body);
        }
    }

    private final BaseAdapter adapter = new BaseAdapter() {
        @Override public int getCount() { return pages; }
        @Override public Object getItem(int i) { return i; }
        @Override public long getItemId(int i) { return i; }

        @Override public View getView(int page, View recycled, ViewGroup parent) {
            Holder h = recycled == null ? new Holder(MainActivity.this) : (Holder) recycled;
            h.title.setText("Page " + (page + 1));
            h.title.setTextColor(theme == 2 ? Color.LTGRAY : Color.GRAY);
            String key = key(page);
            h.want = key;
            Rendered ready = cache.get(key);
            if (ready != null) {
                show(h, ready);
            } else {
                h.body.removeAllViews();
                TextView wait = new TextView(MainActivity.this);
                wait.setText("Loading…");
                wait.setGravity(Gravity.CENTER);
                wait.setMinHeight(Math.max(600, list.getHeight()));
                h.body.addView(wait);
                load(page, h);
            }
            return h;
        }
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        PDFBoxResourceLoader.init(getApplicationContext());
        prefs = getSharedPreferences("reader", MODE_PRIVATE);
        zoom = prefs.getFloat("zoom", 1.5f);
        flow = prefs.getBoolean("flow", true);
        theme = prefs.getInt("theme", 0);
        cache = new LruCache<String, Rendered>((int) (Runtime.getRuntime().maxMemory() / 1024 / 3)) {
            @Override protected int sizeOf(String k, Rendered v) {
                int total = 0;
                for (Bitmap b : v.slices) total += b.getByteCount() / 1024;
                return total;
            }
        };

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);

        LinearLayout buttons = new LinearLayout(this);
        button(buttons, "Open", v -> pick());
        button(buttons, "Chapters", v -> showChapters());
        pageButton = button(buttons, "Page", v -> askPage());
        markButton = button(buttons, "☆", v -> toggleMark());
        button(buttons, "Saved", v -> showMarks());
        button(buttons, "A−", v -> setZoom(zoom - 0.25f));
        button(buttons, "A+", v -> setZoom(zoom + 0.25f));
        flowButton = button(buttons, "", v -> {
            flow = !flow;
            refresh();
        });
        themeButton = button(buttons, "", v -> {
            theme = (theme + 1) % THEMES.length;
            refresh();
        });
        HorizontalScrollView scroller = new HorizontalScrollView(this);
        scroller.addView(buttons);
        bar = scroller;
        root.addView(bar);

        list = new ListView(this);
        list.setDivider(null);
        list.setVerticalScrollBarEnabled(false);
        list.setAdapter(adapter);
        list.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override public void onScrollStateChanged(AbsListView v, int s) { }

            @Override public void onScroll(AbsListView v, int first, int visible, int total) {
                if (total == 0 || visible == 0) return;
                View top = v.getChildAt(0);
                int page = first;
                if (visible > 1 && top != null && top.getBottom() < v.getHeight() / 3) page++;
                if (page != current) {
                    current = page;
                    updateLabels();
                    prefs.edit().putInt("page:" + book, page).apply();
                    prefetch(page);
                }
            }
        });
        list.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (r - l != width) {
                width = r - l;
                v.post(this::refresh);
            }
        });

        FrameLayout frame = new FrameLayout(this);
        frame.addView(list);
        Button menu = new Button(this);
        menu.setText("☰");
        menu.setAlpha(0.7f);
        menu.setOnClickListener(v -> bar.setVisibility(
                bar.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE));
        frame.addView(menu, new FrameLayout.LayoutParams(140, 140, Gravity.BOTTOM | Gravity.END));
        slider = new PageSlider(this, p -> {
            slider.setVisibility(View.GONE);
            jump(p);
        });
        slider.setVisibility(View.GONE);
        frame.addView(slider, new FrameLayout.LayoutParams(
                (int) (120 * getResources().getDisplayMetrics().density), -1, Gravity.END));
        Button jumper = new Button(this);
        jumper.setText("⇕");
        jumper.setAlpha(0.7f);
        jumper.setOnClickListener(v -> {
            slider.set(current, pages);
            slider.setVisibility(slider.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE);
        });
        FrameLayout.LayoutParams above = new FrameLayout.LayoutParams(140, 140, Gravity.BOTTOM | Gravity.START);
        frame.addView(jumper, above);
        root.addView(frame, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root);
        refresh();

        String last = prefs.getString("uri", null);
        if (last != null) open(Uri.parse(last));
    }

    private Button button(LinearLayout parent, String text, View.OnClickListener action) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setOnClickListener(action);
        parent.addView(b);
        return b;
    }

    private void pick() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("application/pdf");
        startActivityForResult(i, PICK);
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        if (request != PICK || result != RESULT_OK || data == null) return;
        Uri uri = data.getData();
        try {
            getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (SecurityException ignored) {
            // the file still opens now, it just won't reopen by itself
        }
        open(uri);
    }

    private void open(Uri uri) {
        worker.execute(() -> {
            try {
                ParcelFileDescriptor fd = getContentResolver().openFileDescriptor(uri, "r");
                PdfRenderer next = new PdfRenderer(fd);
                if (renderer != null) renderer.close();
                renderer = next;
                int count = next.getPageCount();
                runOnUiThread(() -> {
                    book = uri.toString();
                    pages = count;
                    prefs.edit().putString("uri", book).apply();
                    int page = Math.min(prefs.getInt("page:" + book, 0), count - 1);
                    current = page;
                    cache.evictAll();
                    generation++;
                    adapter.notifyDataSetChanged();
                    list.setSelection(page);
                    updateLabels();
                    history.clear();
                    readInfo(uri);
                });
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(this,
                        "Could not open the PDF. Download it to your phone and try again.",
                        Toast.LENGTH_LONG).show());
            }
        });
    }

    private String key(int page) {
        return generation + ":" + page;
    }

    private void load(int page, Holder h) {
        String key = key(page);
        int w = width;
        float z = zoom;
        boolean f = flow;
        worker.execute(() -> {
            // skip pages that were scrolled past before their turn came
            if (!key.equals(h.want)) return;
            Rendered made = cache.get(key);
            if (made == null) made = build(page, w, z, f);
            if (made == null) return;
            cache.put(key, made);
            Rendered done = made;
            runOnUiThread(() -> {
                if (key.equals(h.want)) show(h, done);
            });
        });
    }

    private void prefetch(int page) {
        for (int step : new int[] {1, -1, 2}) {
            int p = page + step;
            if (p < 0 || p >= pages) continue;
            String key = key(p);
            int w = width;
            float z = zoom;
            boolean f = flow;
            int g = generation;
            worker.execute(() -> {
                if (g != generation || Math.abs(p - current) > 2 || cache.get(key) != null) return;
                Rendered made = build(p, w, z, f);
                if (made != null) cache.put(key, made);
            });
        }
    }

    /** Runs on the worker thread. */
    private Rendered build(int index, int w, float z, boolean reflow) {
        if (renderer == null || w <= 0 || index >= renderer.getPageCount()) return null;
        try {
            Bitmap src;
            try (PdfRenderer.Page page = renderer.openPage(index)) {
                int h = RENDER_WIDTH * page.getHeight() / page.getWidth();
                src = Bitmap.createBitmap(RENDER_WIDTH, h, Bitmap.Config.ARGB_8888);
                src.eraseColor(Color.WHITE);
                page.render(src, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
            }
            int sw = src.getWidth(), sh = src.getHeight();
            int[] px = new int[sw * sh];
            src.getPixels(px, 0, sw, 0, 0, sw, sh);
            darken(px);
            src.setPixels(px, 0, sw, 0, 0, sw, sh);
            Reflow.Result r = reflow ? Reflow.reflow(px, sw, sh, w, z) : Reflow.crop(px, sw, sh, w);

            int height = Math.max(1, r.height);
            Bitmap[] out = new Bitmap[(height + SLICE - 1) / SLICE];
            Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
            Rect from = new Rect();
            RectF to = new RectF();
            for (int i = 0; i < out.length; i++) {
                int top = i * SLICE;
                out[i] = Bitmap.createBitmap(w, Math.min(SLICE, height - top), Bitmap.Config.RGB_565);
                Canvas canvas = new Canvas(out[i]);
                canvas.drawColor(Color.WHITE);
                for (Reflow.Op op : r.ops) {
                    if (op.dy + op.dh < top || op.dy > top + SLICE) continue;
                    from.set(op.sx, op.sy, op.sx + op.sw, op.sy + op.sh);
                    to.set(op.dx, op.dy - top, op.dx + op.dw, op.dy - top + op.dh);
                    canvas.drawBitmap(src, from, to, paint);
                }
            }
            Rendered made = new Rendered(out);
            BookInfo book = info;
            if (book != null) {
                Paint mark = new Paint();
                mark.setColor(0xFF3366CC);
                for (BookInfo.Link link : book.links(index)) {
                    float l = link.left * sw, t = link.top * sh, right = link.right * sw, b = link.bottom * sh;
                    for (Reflow.Op op : r.ops) {
                        float x0 = Math.max(l, op.sx), x1 = Math.min(right, op.sx + op.sw);
                        float y0 = Math.max(t, op.sy), y1 = Math.min(b, op.sy + op.sh);
                        if (x1 - x0 < 3 || y1 - y0 < (b - t) / 2) continue;
                        float kx = op.dw / op.sw, ky = op.dh / op.sh;
                        RectF area = new RectF(op.dx + (x0 - op.sx) * kx, op.dy + (y0 - op.sy) * ky,
                                op.dx + (x1 - op.sx) * kx, op.dy + (y1 - op.sy) * ky);
                        made.areas.add(area);
                        made.targets.add(link.page);
                        for (int i = 0; i < out.length; i++) {
                            new Canvas(out[i]).drawRect(area.left, area.bottom - i * SLICE,
                                    area.right, area.bottom - i * SLICE + 2, mark);
                        }
                    }
                }
            }
            src.recycle();
            return made;
        } catch (Exception | OutOfMemoryError e) {
            cache.evictAll();
            return null;
        }
    }

    private static void darken(int[] px) {
        int[] curve = new int[256];
        for (int v = 0; v < 256; v++) curve[v] = v < 200 ? v * v / 200 : v;
        for (int i = 0; i < px.length; i++) {
            int c = px[i];
            px[i] = 0xFF000000 | curve[(c >> 16) & 255] << 16 | curve[(c >> 8) & 255] << 8 | curve[c & 255];
        }
    }

    /** Returns the page linked at this point, or -1. The nearest link within a fingertip wins. */
    private int linkAt(Rendered r, float x, float y) {
        float best = 14 * getResources().getDisplayMetrics().density;
        int target = -1;
        for (int i = 0; i < r.areas.size(); i++) {
            RectF a = r.areas.get(i);
            float dx = Math.max(0, Math.max(a.left - x, x - a.right));
            float dy = Math.max(0, Math.max(a.top - y, y - a.bottom));
            float d = (float) Math.hypot(dx, dy);
            if (d < best) {
                best = d;
                target = r.targets.get(i);
            }
        }
        return target;
    }

    private void jump(int page) {
        if (page < 0 || page >= pages) return;
        history.push(current);
        list.setSelection(page);
    }

    @Override public void onBackPressed() {
        if (history.isEmpty()) super.onBackPressed();
        else list.setSelection(history.pop());
    }

    private void show(Holder h, Rendered made) {
        h.body.removeAllViews();
        for (int n = 0; n < made.slices.length; n++) {
            Bitmap b = made.slices[n];
            int top = n * SLICE;
            ImageView image = new ImageView(this);
            image.setImageBitmap(b);
            image.setAdjustViewBounds(true);
            if (theme == 1) {
                image.setColorFilter(new PorterDuffColorFilter(0xFFEFE3C8, PorterDuff.Mode.MULTIPLY));
            } else if (theme == 2) {
                image.setColorFilter(new ColorMatrixColorFilter(new float[] {
                        -0.9f, 0, 0, 0, 255,
                        0, -0.9f, 0, 0, 255,
                        0, 0, -0.9f, 0, 255,
                        0, 0, 0, 1, 0}));
            }
            float[] at = new float[2];
            image.setOnTouchListener((v, e) -> {
                if (e.getAction() == MotionEvent.ACTION_DOWN) {
                    float k = b.getWidth() / (float) v.getWidth();
                    at[0] = e.getX() * k;
                    at[1] = e.getY() * k + top;
                }
                return false;
            });
            image.setOnClickListener(v -> jump(linkAt(made, at[0], at[1])));
            h.body.addView(image, new LinearLayout.LayoutParams(-1, -2));
        }
    }

    private void setZoom(float z) {
        zoom = Math.max(1f, Math.min(3.5f, z));
        refresh();
    }

    /** Saves the settings and redraws from the current page. */
    private void refresh() {
        prefs.edit().putFloat("zoom", zoom).putBoolean("flow", flow).putInt("theme", theme).apply();
        flowButton.setText(flow ? "Reflow: on" : "Reflow: off");
        themeButton.setText(THEMES[theme]);
        list.setBackgroundColor(theme == 0 ? Color.WHITE : theme == 1 ? 0xFFEFE3C8 : 0xFF1A1A1A);
        int page = current;
        generation++;
        cache.evictAll();
        adapter.notifyDataSetChanged();
        list.setSelection(page);
        updateLabels();
    }

    private Set<String> marks() {
        return new HashSet<>(prefs.getStringSet("marks:" + book, Collections.emptySet()));
    }

    private void updateLabels() {
        pageButton.setText(pages == 0 ? "Page" : (current + 1) + " / " + pages);
        markButton.setText(marks().contains(String.valueOf(current)) ? "★" : "☆");
    }

    private void toggleMark() {
        if (pages == 0) return;
        Set<String> m = marks();
        String p = String.valueOf(current);
        if (!m.remove(p)) m.add(p);
        prefs.edit().putStringSet("marks:" + book, m).apply();
        updateLabels();
    }

    private void showMarks() {
        List<Integer> saved = new ArrayList<>();
        for (String s : marks()) saved.add(Integer.parseInt(s));
        Collections.sort(saved);
        if (saved.isEmpty()) {
            Toast.makeText(this, "Tap ☆ to bookmark a page", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] names = new String[saved.size()];
        for (int i = 0; i < names.length; i++) names[i] = "Page " + (saved.get(i) + 1);
        new AlertDialog.Builder(this)
                .setTitle("Bookmarks")
                .setItems(names, (d, i) -> jump(saved.get(i)))
                .show();
    }

    private void showChapters() {
        if (pages == 0) return;
        BookInfo book = info;
        if (book == null || book.chapters.isEmpty()) {
            Toast.makeText(this, book == null ? "Still reading the chapter list, try again shortly"
                    : "This PDF has no chapter list", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] names = new String[book.chapters.size()];
        for (int i = 0; i < names.length; i++) {
            BookInfo.Chapter c = book.chapters.get(i);
            names[i] = (c.depth == 0 ? "" : c.depth == 1 ? "    " : "        ") + c.title + "  ·  " + (c.page + 1);
        }
        new AlertDialog.Builder(this)
                .setTitle("Chapters")
                .setItems(names, (d, i) -> jump(book.chapters.get(i).page))
                .show();
    }

    private void readInfo(Uri uri) {
        opening = uri.toString();
        BookInfo old = info;
        info = null;
        reader.execute(() -> {
            if (old != null) old.close();
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                BookInfo next = new BookInfo(in);
                runOnUiThread(() -> {
                    if (!uri.toString().equals(opening)) return;
                    info = next;
                    refresh();
                });
            } catch (Exception | OutOfMemoryError e) {
                runOnUiThread(() -> Toast.makeText(this,
                        "Chapters and links could not be read from this PDF", Toast.LENGTH_LONG).show());
            }
        });
    }

    private void askPage() {
        if (pages == 0) return;
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        new AlertDialog.Builder(this)
                .setTitle("Go to page")
                .setView(input)
                .setPositiveButton("Go", (d, w) -> {
                    try {
                        int p = Integer.parseInt(input.getText().toString());
                        jump(Math.max(1, Math.min(pages, p)) - 1);
                    } catch (NumberFormatException ignored) {
                    }
                })
                .show();
    }

    @Override protected void onDestroy() {
        worker.execute(() -> {
            if (renderer != null) renderer.close();
        });
        worker.shutdown();
        BookInfo old = info;
        reader.execute(() -> {
            if (old != null) old.close();
        });
        reader.shutdown();
        super.onDestroy();
    }
}
