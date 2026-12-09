package tk.glucodata;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

public class GlucoseNoiseFilterTest {
    private static final long MINUTE = 60_000L;

    @Test
    public void removesIsolatedJumpsAndShortBursts() {
        long[] times = new long[30];
        float[] values = new float[30];
        for (int index = 0; index < 30; index++) {
            times[index] = index * MINUTE;
            values[index] = 180f;
        }
        values[8] = 540f;
        values[15] = 480f;
        values[16] = 470f;
        values[17] = 60f;
        for (float value : GlucoseNoiseFilter.despike(times, values)) {
            assertEquals(180f, value, 1f);
        }
    }

    @Test
    public void keepsSustainedLow() {
        long[] times = new long[40];
        float[] values = new float[40];
        for (int index = 0; index < 40; index++) {
            times[index] = index * MINUTE;
            values[index] = index >= 15 && index < 27 ? 50f : 150f;
        }
        float minimum = Float.MAX_VALUE;
        for (float value : GlucoseNoiseFilter.despike(times, values)) {
            minimum = Math.min(minimum, value);
        }
        assertTrue(minimum < 60f);
    }

    @Test
    public void matchesBackendAndWebFilterOnSharedFixture() {
        long[] times = new long[9];
        for (int index = 0; index < 9; index++) times[index] = index * MINUTE;
        float[] values = {100f, 102f, 400f, 106f, 108f, 40f, 112f, 114f, 116f};
        float[] expected = {107.667f, 107.773f, 107.87f, 107.951f, 108.028f,
                108.126f, 108.268f, 108.454f, 108.666f};
        float[] actual = GlucoseNoiseFilter.despike(times, values);
        for (int index = 0; index < expected.length; index++) {
            assertEquals(expected[index], actual[index], .002f);
        }
    }

    @Test
    public void filtersEachSensorSeriesSeparatelyAndKeepsMetadata() {
        List<ModernGlucoseChartView.Reading> readings = new ArrayList<>();
        for (int index = 0; index < 10; index++) {
            readings.add(new ModernGlucoseChartView.Reading(index * MINUTE, 100f, 1f,
                    ModernGlucoseChartView.SOURCE_STREAM, 1));
            readings.add(new ModernGlucoseChartView.Reading(index * MINUTE + 1L, 200f, -1f,
                    ModernGlucoseChartView.SOURCE_HISTORY, 2));
        }
        List<ModernGlucoseChartView.Reading> smoothed = GlucoseNoiseFilter.smooth(readings);
        assertEquals(readings.size(), smoothed.size());
        for (ModernGlucoseChartView.Reading reading : smoothed) {
            assertEquals(reading.seriesId == 1 ? 100f : 200f, reading.mgDl, .001f);
            assertEquals(reading.seriesId == 1 ? 1f : -1f, reading.rateMgDlPerMinute, .001f);
        }
        for (int index = 1; index < smoothed.size(); index++) {
            assertTrue(smoothed.get(index - 1).atMs <= smoothed.get(index).atMs);
        }
    }
}
