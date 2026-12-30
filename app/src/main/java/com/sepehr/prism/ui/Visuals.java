package com.sepehr.prism.ui;

import android.content.Context;
import android.graphics.*;
import android.view.View;
import com.sepehr.prism.engine.Segment;
import java.util.*;

/** Segment map (dot grid) + speed sparkline + progress, Noir style. */
public final class Visuals {
    private Visuals() {}

    public static final class SegmentMapView extends View {
        private final Theme th;
        private List<Segment> segments = new ArrayList<>();
        private long total = -1;
        public SegmentMapView(Context ctx, Theme th) { super(ctx); this.th = th; }
        public void setData(List<Segment> segs, long total) {
            this.segments = segs; this.total = total; invalidate();
        }
        @Override protected void onMeasure(int w, int h) {
            setMeasuredDimension(MeasureSpec.getSize(w), Ui.dp(getContext(), 72));
        }
        @Override protected void onDraw(Canvas canvas) {
            float density = Ui.density(getContext());
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            // Dot grid like the reference home artwork: downloaded = lime,
            // in-flight segment = white, remaining = dark gray.
            int cols = 28, rows = 5;
            float cellW = (float) getWidth() / cols;
            float cellH = (float) getHeight() / rows;
            float r = Math.min(cellW, cellH) * 0.32f;
            double doneFrac = 0;
            if (total > 0) {
                long done = 0;
                for (Segment sg : segments) done += Math.max(0, sg.pos - sg.start);
                doneFrac = (double) done / total;
            }
            int cells = cols * rows;
            for (int i = 0; i < cells; i++) {
                int cx = i % cols, cy = i / cols;
                double frac = (i + 0.5) / cells;
                if (total > 0 && frac <= doneFrac) p.setColor(th.accentSolid);
                else if (total > 0 && frac <= doneFrac + 1.0 / cells)
                    p.setColor(th.dark ? Color.WHITE : Color.BLACK);
                else p.setColor(th.dark ? 0xFF2A2A2A : 0xFFD8D8D4);
                canvas.drawCircle((cx + 0.5f) * cellW, (cy + 0.5f) * cellH, r, p);
            }
        }
    }

    public static final class SpeedGraphView extends View {
        private final Theme th;
        private final Deque<Long> samples = new ArrayDeque<>();
        public SpeedGraphView(Context ctx, Theme th) { super(ctx); this.th = th; }
        public void push(long bps) {
            samples.addLast(bps);
            while (samples.size() > 60) samples.removeFirst(); // last 60 s (upstream)
            invalidate();
        }
        public long peak() { long m = 0; for (long s : samples) m = Math.max(m, s); return m; }
        public long average() {
            if (samples.isEmpty()) return 0;
            long sum = 0; for (long s : samples) sum += s;
            return sum / samples.size();
        }
        @Override protected void onMeasure(int w, int h) {
            setMeasuredDimension(MeasureSpec.getSize(w), Ui.dp(getContext(), 72));
        }
        @Override protected void onDraw(Canvas canvas) {
            float density = Ui.density(getContext());
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            if (samples.size() < 2) {
                p.setColor(th.trackBg);
                p.setStrokeWidth(2 * density);
                canvas.drawLine(0, getHeight() - 4 * density,
                        getWidth(), getHeight() - 4 * density, p);
                return;
            }
            long max = Math.max(peak(), 1);
            Path path = new Path();
            Path fill = new Path();
            int i = 0;
            for (long s : samples) {
                float x = (float) i / 59f * getWidth();
                float y = getHeight() - (float) s / max * (getHeight() - density * 8) - density * 4;
                if (i == 0) { path.moveTo(x, y); fill.moveTo(x, getHeight()); fill.lineTo(x, y); }
                else { path.lineTo(x, y); fill.lineTo(x, y); }
                i++;
            }
            fill.lineTo((float) (i - 1) / 59f * getWidth(), getHeight());
            fill.close();
            p.setColor(Theme.withAlpha(th.accentSolid, 0.16f));
            canvas.drawPath(fill, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(2 * density);
            p.setColor(th.accentSolid);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
            canvas.drawPath(path, p);
        }
    }

    /** Thin progress bar with accent gradient fill (tokens --progress-fill). */
    public static final class ProgressBarView extends View {
        private final Theme th;
        private double fraction;
        private int color;
        public ProgressBarView(Context ctx, Theme th) { super(ctx); this.th = th; this.color = th.accent; }
        public void setFraction(double f, int color) { fraction = f; this.color = color; invalidate(); }
        @Override protected void onMeasure(int w, int h) {
            setMeasuredDimension(MeasureSpec.getSize(w), Ui.dp(getContext(), 8));
        }
        @Override protected void onDraw(Canvas canvas) {
            float density = Ui.density(getContext());
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setColor(th.trackBg);
            canvas.drawRoundRect(new RectF(0, 0, getWidth(), getHeight()), 4 * density, 4 * density, p);
            float w = (float) (getWidth() * Math.max(0, Math.min(1, fraction)));
            if (w > 0) {
                p.setColor(color);
                canvas.drawRoundRect(new RectF(0, 0, Math.max(w, 8 * density), getHeight()),
                        4 * density, 4 * density, p);
            }
        }
    }
}
