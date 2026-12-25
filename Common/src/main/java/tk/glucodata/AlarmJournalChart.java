package tk.glucodata;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.view.MotionEvent;
import android.view.View;

import androidx.core.content.ContextCompat;

import java.util.Calendar;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;

/** One day of glucose with a mark at every alert. */
final class AlarmJournalChart extends View {
    private static final long HOUR_MS = 60L * 60_000L;
    /** A longer pause between readings is shown as a gap in the line. */
    private static final long GAP_MS = 10L * 60_000L;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path line = new Path();
    private long[] readings = new long[0];
    private List<AlarmJournal.Entry> entries = Collections.emptyList();
    private long fromMs;
    private long toMs;
    private float lowMgDl = Float.NaN;
    private float highMgDl = Float.NaN;
    private Consumer<AlarmJournal.Entry> onSelect;

    AlarmJournalChart(Context context) {
        super(context);
        paint.setTypeface(Typeface.create("monospace", Typeface.NORMAL));
    }

    /** @param readings flat [timestampMs, mgDl, rateBits] rows. */
    void show(long[] readings, List<AlarmJournal.Entry> entries, long fromMs,
            long toMs, float lowMgDl, float highMgDl,
            Consumer<AlarmJournal.Entry> onSelect) {
        this.readings = readings;
        this.entries = entries;
        this.fromMs = fromMs;
        this.toMs = toMs;
        this.lowMgDl = lowMgDl;
        this.highMgDl = highMgDl;
        this.onSelect = onSelect;
        invalidate();
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        setMeasuredDimension(MeasureSpec.getSize(widthSpec),
                ClinicalUi.dp(getContext(), 230));
    }

    private float left() { return dp(34); }
    private float right() { return getWidth() - dp(12); }
    private float top() { return dp(14); }
    private float bottom() { return getHeight() - dp(40); }

    private float x(long atMs) {
        return left() + (right() - left())
                * (atMs - fromMs) / (float) Math.max(1L, toMs - fromMs);
    }

    private float y(float mgDl, float maximum) {
        float part = (mgDl - 36f) / (maximum - 36f);
        return bottom() - (bottom() - top())
                * Math.max(0f, Math.min(1f, part));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (toMs <= fromMs || getWidth() == 0) return;
        float maximum = 216f;
        for (int i = 0; i + 2 < readings.length; i += 3) {
            maximum = Math.max(maximum, readings[i + 1] + 18f);
        }
        drawGrid(canvas, maximum);
        drawLimit(canvas, lowMgDl, maximum, R.color.lifeprompt_glucose_low);
        drawLimit(canvas, highMgDl, maximum, R.color.lifeprompt_glucose_high);
        drawReadings(canvas, maximum);
        for (AlarmJournal.Entry entry : entries) drawEntry(canvas, entry, maximum);
    }

    private void drawGrid(Canvas canvas, float maximum) {
        int text = ClinicalUi.secondaryText(getContext());
        int grid = ContextCompat.getColor(getContext(),
                R.color.lifeprompt_outline_variant);
        paint.setStyle(Paint.Style.FILL);
        paint.setTextSize(dp(10));
        paint.setStrokeWidth(dp(1));
        for (float value = 72f; value < maximum; value += 72f) {
            float y = y(value, maximum);
            paint.setColor(grid);
            canvas.drawLine(left(), y, right(), y, paint);
            paint.setColor(text);
            paint.setTextAlign(Paint.Align.RIGHT);
            canvas.drawText(Applic.unit == 1
                    ? String.valueOf(Math.round(value / 18f))
                    : String.valueOf(Math.round(value)),
                    left() - dp(5), y + dp(3.5f), paint);
        }
        Calendar hour = Calendar.getInstance();
        hour.setTimeInMillis(fromMs);
        hour.set(Calendar.MINUTE, 0);
        hour.set(Calendar.SECOND, 0);
        hour.set(Calendar.MILLISECOND, 0);
        paint.setTextAlign(Paint.Align.CENTER);
        while (hour.getTimeInMillis() <= toMs) {
            long at = hour.getTimeInMillis();
            if (at >= fromMs && hour.get(Calendar.HOUR_OF_DAY) % 4 == 0) {
                float x = x(at);
                paint.setColor(grid);
                canvas.drawLine(x, top(), x, bottom(), paint);
                if (x > left() + dp(8) && x < right() - dp(8)) {
                    paint.setColor(text);
                    canvas.drawText(AlarmJournalText.clock(at), x,
                            getHeight() - dp(8), paint);
                }
            }
            hour.setTimeInMillis(at + HOUR_MS);
        }
    }

    private void drawLimit(Canvas canvas, float mgDl, float maximum,
            int color) {
        if (!Float.isFinite(mgDl)) return;
        paint.setColor(ContextCompat.getColor(getContext(), color));
        paint.setAlpha(150);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(dp(1));
        paint.setPathEffect(new DashPathEffect(
                new float[] {dp(5), dp(4)}, 0f));
        float y = y(mgDl, maximum);
        canvas.drawLine(left(), y, right(), y, paint);
        paint.setPathEffect(null);
        paint.setAlpha(255);
    }

    private void drawReadings(Canvas canvas, float maximum) {
        line.reset();
        long previous = Long.MIN_VALUE;
        for (int i = 0; i + 2 < readings.length; i += 3) {
            long at = readings[i];
            if (at < fromMs || at > toMs) continue;
            float x = x(at);
            float y = y(readings[i + 1], maximum);
            if (previous == Long.MIN_VALUE || at - previous > GAP_MS) {
                line.moveTo(x, y);
            } else {
                line.lineTo(x, y);
            }
            previous = at;
        }
        paint.setColor(ClinicalUi.primaryText(getContext()));
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(dp(2));
        paint.setStrokeJoin(Paint.Join.ROUND);
        canvas.drawPath(line, paint);
    }

    /** Filled: it rang. Ring with a cross: it did not. Bar: how long. */
    private void drawEntry(Canvas canvas, AlarmJournal.Entry entry,
            float maximum) {
        if (AlarmJournal.APP.equals(entry.type)) return;
        float x = x(entry.atMs);
        int color = ContextCompat.getColor(getContext(), color(entry));
        float value = Float.isFinite(entry.mgDl) ? entry.mgDl
                : nearestReading(entry.atMs);
        float y = Float.isFinite(value) ? y(value, maximum) : top() + dp(8);
        paint.setColor(color);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(dp(1));
        canvas.drawLine(x, y, x, bottom() + dp(8), paint);
        float radius = dp(6);
        paint.setStyle(Paint.Style.FILL);
        if (!entry.sounded()) {
            paint.setColor(ClinicalUi.window(getContext()));
            canvas.drawCircle(x, y, radius, paint);
            paint.setColor(color);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(2));
            canvas.drawCircle(x, y, radius, paint);
            float arm = dp(3);
            canvas.drawLine(x - arm, y - arm, x + arm, y + arm, paint);
            canvas.drawLine(x - arm, y + arm, x + arm, y - arm, paint);
            return;
        }
        canvas.drawCircle(x, y, radius, paint);
        float end = entry.endMs > entry.atMs
                ? x(Math.min(entry.endMs, toMs)) : x;
        canvas.drawRect(x - dp(1.5f), bottom() + dp(8),
                Math.max(x + dp(1.5f), end), bottom() + dp(15), paint);
    }

    static int color(AlarmJournal.Entry entry) {
        return entry.low() ? R.color.lifeprompt_glucose_low
                : entry.kind.endsWith("high") ? R.color.lifeprompt_glucose_high
                : R.color.lifeprompt_secondary;
    }

    private float nearestReading(long atMs) {
        float value = Float.NaN;
        long best = GAP_MS;
        for (int i = 0; i + 2 < readings.length; i += 3) {
            long distance = Math.abs(readings[i] - atMs);
            if (distance < best) {
                best = distance;
                value = readings[i + 1];
            }
        }
        return value;
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) return true;
        if (event.getActionMasked() != MotionEvent.ACTION_UP) return false;
        AlarmJournal.Entry nearest = null;
        float best = dp(24);
        for (AlarmJournal.Entry entry : entries) {
            float distance = Math.abs(x(entry.atMs) - event.getX());
            if (!AlarmJournal.APP.equals(entry.type) && distance <= best) {
                best = distance;
                nearest = entry;
            }
        }
        if (nearest != null && onSelect != null) onSelect.accept(nearest);
        performClick();
        return true;
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }

    private float dp(float value) {
        return value * getResources().getDisplayMetrics().density;
    }
}
