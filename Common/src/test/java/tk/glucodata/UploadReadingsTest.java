package tk.glucodata;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

/** Which readings reach the backend while one or two sensors are worn. */
public class UploadReadingsTest {
    private static final long T = 1_800_000_000_000L;
    private static final long MINUTE = 60_000L;
    private static final int OLD = 5;
    private static final int NEW = 6;

    private static void row(List<long[]> rows, long at, int mgDl, int sensor) {
        rows.add(new long[] {at, mgDl, 0L, sensor});
    }

    private static long[] flat(List<long[]> rows) {
        rows.sort((a, b) -> a[0] != b[0] ? Long.compare(a[0], b[0])
                : Long.compare(a[3], b[3]));
        long[] out = new long[rows.size() * 4];
        for (int i = 0; i < rows.size(); i++) {
            System.arraycopy(rows.get(i), 0, out, i * 4, 4);
        }
        return out;
    }

    private static List<Long> values(UploadReadings.Selection selection) {
        List<Long> values = new ArrayList<>();
        for (int i = 1; i < selection.triples.length; i += 3) {
            values.add(selection.triples[i]);
        }
        return values;
    }

    @Test
    public void oneSensorIsSentUnchanged() {
        List<long[]> rows = new ArrayList<>();
        for (int i = 0; i < 5; i++) row(rows, T + i * MINUTE, 100 + i, OLD);
        UploadReadings.Selection selection =
                UploadReadings.select(flat(rows), T - 1L, 100);
        assertEquals(List.of(100L, 101L, 102L, 103L, 104L), values(selection));
        assertFalse(selection.truncated);
    }

    @Test
    public void newerSensorWinsWhileBothReport() {
        // 24.12.2026: the expired sensor stuck near 50 mg/dL reported a few
        // seconds after or in the same second as the new one.
        List<long[]> rows = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            row(rows, T + i * MINUTE, 150, NEW);
            row(rows, T + i * MINUTE + (i % 2) * 5_000L, 50, OLD);
        }
        UploadReadings.Selection selection =
                UploadReadings.select(flat(rows), T - 1L, 1_000);
        assertEquals(30, selection.triples.length / 3);
        for (long value : values(selection)) assertEquals(150L, value);
    }

    @Test
    public void olderSensorIsSentBeforeTheNewOneStartsAndAfterItGoesSilent() {
        List<long[]> rows = new ArrayList<>();
        for (int i = 0; i < 60; i++) row(rows, T + i * MINUTE, 90, OLD);
        for (int i = 10; i < 20; i++) {
            row(rows, T + i * MINUTE + 1_000L, 150, NEW);
        }
        UploadReadings.Selection selection =
                UploadReadings.select(flat(rows), T - 1L, 1_000);
        long lastNew = T + 19 * MINUTE + 1_000L;
        int old = 0;
        int recent = 0;
        for (int i = 0; i < selection.triples.length; i += 3) {
            long at = selection.triples[i];
            if (selection.triples[i + 1] == 150L) {
                recent++;
                continue;
            }
            old++;
            assertTrue(at <= T + 10 * MINUTE
                    || at > lastNew + UploadReadings.OWNERSHIP_MS);
        }
        assertEquals(10, recent);
        assertTrue(old > 11);
    }

    @Test
    public void rowsBeforeTheCursorOnlyDecideOwnership() {
        List<long[]> rows = new ArrayList<>();
        row(rows, T - 5 * MINUTE, 150, NEW);
        row(rows, T + MINUTE, 50, OLD);
        UploadReadings.Selection selection =
                UploadReadings.select(flat(rows), T, 100);
        assertArrayEquals(new long[0], selection.triples);
    }

    @Test
    public void aFullNativePageIsNeverReportedAsTheEndOfHistory() {
        List<long[]> rows = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            row(rows, T + i * MINUTE, 50, OLD);
            row(rows, T + i * MINUTE, 150, NEW);
        }
        long[] all = flat(rows);
        long[] page = java.util.Arrays.copyOf(all, 41 * 4);
        UploadReadings.Selection selection =
                UploadReadings.select(page, T - 1L, 41);
        assertTrue(selection.truncated);
        // The half-read last second is left for the next page.
        assertEquals(20, selection.triples.length / 3);
        for (long value : values(selection)) assertEquals(150L, value);
    }

    @Test
    public void emptyNativeResultStaysEmpty() {
        assertEquals(0, UploadReadings.select(null, 0L, 10).triples.length);
        assertEquals(0,
                UploadReadings.select(new long[3], 0L, 10).triples.length);
    }

    @Test
    public void missedHistoryIsCaughtUpWithoutOpeningTheApp() {
        long uploaded = T + 60 * MINUTE;
        // Hours behind after an outage or a sensor change: due at once.
        assertTrue(UploadReadings.catchUpDue(T, uploaded, 5_000L, 0L));
        // Not again before the interval ends, and not for a short lag.
        assertFalse(UploadReadings.catchUpDue(T, uploaded, 5_000L, 6_000L));
        assertFalse(UploadReadings.catchUpDue(uploaded - 5 * MINUTE, uploaded,
                5_000L, 0L));
    }
}
