package tk.glucodata;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Display-only suppression of CGM sensor artefacts.
 *
 * Glucose cannot move by several mmol/L within a minute. A rolling +-7 minute
 * median removes short bursts of bad readings and a narrow Gaussian average
 * (sigma 2 minutes) removes the remaining jitter. Excursions longer than the
 * window are kept, so a real low or high is never hidden. Stored readings,
 * alarms and uploads are untouched. Keep the constants in step with
 * backend/app/glucose_filter.py and pwa/src/glucoseFilter.ts.
 */
final class GlucoseNoiseFilter {
    static final long MINUTE_MS = 60_000L;
    static final long MEDIAN_HALF_WINDOW_MS = 7L * MINUTE_MS;
    static final long SIGMA_MS = 2L * MINUTE_MS;
    static final long GAUSSIAN_RADIUS_MS = 3L * SIGMA_MS;
    /** Extra history to load before a visible window so its edge is filtered well. */
    static final long LEAD_IN_MS = MEDIAN_HALF_WINDOW_MS + GAUSSIAN_RADIUS_MS;

    private GlucoseNoiseFilter() {}

    static float[] despike(long[] timesMs, float[] values) {
        int count = values.length;
        if (count != timesMs.length) {
            throw new IllegalArgumentException("times and values differ in length");
        }
        if (count < 3) return values.clone();

        float[] medians = new float[count];
        float[] scratch = new float[count];
        int left = 0;
        int right = 0;
        for (int index = 0; index < count; index++) {
            long at = timesMs[index];
            while (timesMs[left] < at - MEDIAN_HALF_WINDOW_MS) left++;
            while (right + 1 < count
                    && timesMs[right + 1] <= at + MEDIAN_HALF_WINDOW_MS) right++;
            int size = right - left + 1;
            System.arraycopy(values, left, scratch, 0, size);
            Arrays.sort(scratch, 0, size);
            int middle = size >> 1;
            medians[index] = (size & 1) == 1 ? scratch[middle]
                    : (scratch[middle - 1] + scratch[middle]) / 2f;
        }

        float[] smoothed = new float[count];
        double twoSigmaSquared = 2.0 * SIGMA_MS * SIGMA_MS;
        left = 0;
        right = 0;
        for (int index = 0; index < count; index++) {
            long at = timesMs[index];
            while (timesMs[left] < at - GAUSSIAN_RADIUS_MS) left++;
            while (right + 1 < count
                    && timesMs[right + 1] <= at + GAUSSIAN_RADIUS_MS) right++;
            double weighted = 0.0;
            double total = 0.0;
            for (int other = left; other <= right; other++) {
                double offset = timesMs[other] - at;
                double weight = Math.exp(-(offset * offset) / twoSigmaSquared);
                weighted += weight * medians[other];
                total += weight;
            }
            smoothed[index] = (float) (weighted / total);
        }
        return smoothed;
    }

    /**
     * Returns chart readings (sorted by time) with filtered values. Each sensor
     * series is filtered on its own so overlapping sensors never blend.
     */
    static List<ModernGlucoseChartView.Reading> smooth(
            List<ModernGlucoseChartView.Reading> readings) {
        if (readings == null || readings.size() < 3) {
            return readings == null ? Collections.emptyList() : readings;
        }
        java.util.LinkedHashMap<Integer, ArrayList<ModernGlucoseChartView.Reading>> series =
                new java.util.LinkedHashMap<>();
        for (ModernGlucoseChartView.Reading reading : readings) {
            series.computeIfAbsent(reading.seriesId, key -> new ArrayList<>())
                    .add(reading);
        }
        ArrayList<ModernGlucoseChartView.Reading> merged = new ArrayList<>(readings.size());
        for (ArrayList<ModernGlucoseChartView.Reading> group : series.values()) {
            merged.addAll(smoothSeries(group));
        }
        merged.sort((left, right) -> Long.compare(left.atMs, right.atMs));
        return Collections.unmodifiableList(merged);
    }

    private static List<ModernGlucoseChartView.Reading> smoothSeries(
            List<ModernGlucoseChartView.Reading> readings) {
        int count = readings.size();
        if (count < 3) return readings;
        long[] times = new long[count];
        float[] values = new float[count];
        for (int index = 0; index < count; index++) {
            times[index] = readings.get(index).atMs;
            values[index] = readings.get(index).mgDl;
        }
        float[] filtered = despike(times, values);
        ArrayList<ModernGlucoseChartView.Reading> result = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            ModernGlucoseChartView.Reading reading = readings.get(index);
            result.add(new ModernGlucoseChartView.Reading(reading.atMs,
                    filtered[index], reading.rateMgDlPerMinute,
                    reading.sourceKind, reading.seriesId));
        }
        return result;
    }
}
