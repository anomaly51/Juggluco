package tk.glucodata;

import java.util.ArrayList;
import java.util.Locale;

/**
 * The current glucose as the smoothed chart shows it. When the user turns on
 * "Сглаживание и фильтр помех", the big number, the notification and the
 * current low/high alarms use this value instead of the raw sensor reading.
 * Stored readings stay raw.
 */
final class SmoothedGlucose {
    static final long HISTORY_MS = 20L * 60_000L;
    static final long MAX_GAP_MS = 6L * 60_000L;
    static final long SAME_READING_MS = 30_000L;
    private static final int QUERY_LIMIT = 256;

    private SmoothedGlucose() {}

    static final class Current {
        /** Smoothed current glucose, mg/dL: shown and used for alarms. */
        final float shownMgDl;

        Current(float shownMgDl) {
            this.shownMgDl = shownMgDl;
        }
    }

    /**
     * Readings must be chronological and end with the current one. Returns
     * null when there is too little recent history to smooth.
     */
    static Current compute(long[] timesMs, float[] mgDl) {
        int n = timesMs == null || mgDl == null ? 0
                : Math.min(timesMs.length, mgDl.length);
        if (n < 3) return null;
        float shown = GlucoseNoiseFilter.despike(timesMs, mgDl)[n - 1];
        return finite(shown) ? new Current(shown) : null;
    }

    /**
     * Re-decides a phone's current low/high alarm from smoothed values given
     * in the user's display unit. Codes other than none/low/high/sensor limits
     * pass through unchanged.
     */
    static int alarmCode(int nativeCode, float shown,
            boolean hasLow, float low, boolean hasHigh, float high) {
        if (nativeCode != 0 && nativeCode != 4 && nativeCode != 5
                && nativeCode != 6 && nativeCode != 7) {
            return nativeCode;
        }
        if (hasLow && shown < low) return 7;
        if (hasHigh && shown > high) return 6;
        return 0;
    }

    /**
     * Smoothed value for a reading at {@code atMs}. {@code mgDl} is the new
     * raw value, or NaN to take it from stored history.
     */
    static Current forReading(long atMs, float mgDl) {
        final long[] raw;
        try {
            raw = UploadReadings.read(
                    Math.max(0L, atMs - HISTORY_MS - 1L), QUERY_LIMIT).triples;
        } catch (Throwable error) {
            return null;
        }
        ArrayList<long[]> rows = new ArrayList<>();
        if (raw != null) {
            for (int i = 0; i + 2 < raw.length; i += 3) {
                long at = raw[i];
                float value = (float) raw[i + 1];
                if (at > atMs + SAME_READING_MS || !finite(value) || value <= 0f)
                    continue;
                if (finite(mgDl) && Math.abs(at - atMs) <= SAME_READING_MS)
                    continue;
                rows.add(new long[] {at, Float.floatToIntBits(value)});
            }
        }
        if (finite(mgDl)) {
            rows.add(new long[] {atMs, Float.floatToIntBits(mgDl)});
        }
        rows.sort((a, b) -> Long.compare(a[0], b[0]));
        // Keep only the newest contiguous run.
        int start = rows.size() - 1;
        while (start > 0 && rows.get(start)[0] - rows.get(start - 1)[0]
                <= MAX_GAP_MS) {
            start--;
        }
        if (start < 0) return null;
        int n = rows.size() - start;
        long[] times = new long[n];
        float[] values = new float[n];
        for (int i = 0; i < n; i++) {
            long[] row = rows.get(start + i);
            times[i] = row[0];
            values[i] = Float.intBitsToFloat((int) row[1]);
        }
        return compute(times, values);
    }

    /** Text for the big number, in the user's unit. */
    static String format(float mgDl, int unit) {
        return unit == 1
                ? String.format(Locale.US, "%.1f", mgDl / Applic.mgdLmult)
                : String.format(Locale.US, "%.0f", mgDl);
    }

    private static boolean finite(float value) {
        return !Float.isNaN(value) && !Float.isInfinite(value);
    }
}
