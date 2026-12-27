package com.pocket.reader;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.MotionEvent;
import android.view.View;

import java.util.function.IntConsumer;

/** Vertical page slider on the right edge. It jumps only when the finger is lifted. */
final class PageSlider extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final IntConsumer onPick;
    private int pages = 1, page = 0;

    PageSlider(Context context, IntConsumer onPick) {
        super(context);
        this.onPick = onPick;
    }

    void set(int current, int total) {
        page = current;
        pages = Math.max(1, total);
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        float d = getResources().getDisplayMetrics().density;
        float x = getWidth() - 20 * d, top = 24 * d, span = getHeight() - 48 * d;
        float y = top + (pages > 1 ? span * page / (pages - 1) : 0);
        paint.setColor(0x66808080);
        canvas.drawRoundRect(x - 3 * d, top, x + 3 * d, top + span, 3 * d, 3 * d, paint);
        paint.setColor(0xFF3366CC);
        canvas.drawCircle(x, y, 14 * d, paint);
        String label = String.valueOf(page + 1);
        paint.setTextSize(20 * d);
        float w = paint.measureText(label);
        canvas.drawRoundRect(x - 40 * d - w, y - 18 * d, x - 20 * d, y + 18 * d, 8 * d, 8 * d, paint);
        paint.setColor(0xFFFFFFFF);
        canvas.drawText(label, x - 30 * d - w, y + 7 * d, paint);
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        float d = getResources().getDisplayMetrics().density;
        float f = (e.getY() - 24 * d) / (getHeight() - 48 * d);
        page = Math.round(Math.max(0, Math.min(1, f)) * (pages - 1));
        invalidate();
        if (e.getAction() == MotionEvent.ACTION_UP) onPick.accept(page);
        return true;
    }
}
