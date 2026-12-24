package tk.glucodata;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * Chooses which stored CGM rows go to the backend.
 *
 * <p>During a sensor change two sensors report side by side and may disagree
 * widely. The backend keeps a single glucose line, so every moment belongs to
 * one sensor: the newest one that reported within {@link #OWNERSHIP_MS}. The
 * rule only looks back in time, so live and history uploads agree.
 */
final class UploadReadings {
    /** An older sensor takes over again after this much silence. */
    static final long OWNERSHIP_MS = 15L * 60_000L;
    /** Catch-up starts once history is this far behind the live upload. */
    static final long CATCH_UP_LAG_MS = 10L * 60_000L;
    static final long CATCH_UP_INTERVAL_MS = 10L * 60_000L;

    private static final int COLUMNS = 4;

    private UploadReadings() {}

    static final class Selection {
        /** Flat [timestampMs, mgDl, rateBits] rows after the cursor. */
        final long[] triples;
        /** The native page was full, so newer rows may exist. */
        final boolean truncated;

        Selection(long[] triples, boolean truncated) {
            this.triples = triples;
            this.truncated = truncated;
        }
    }

    /** Reads rows after the cursor plus the look-back that decides ownership. */
    static Selection read(long afterMs, int limit) {
        long from = Math.max(0L, afterMs - OWNERSHIP_MS - 1L);
        return select(Natives.sensorReadings(from, limit), afterMs, limit);
    }

    /** @param raw rows of {@link Natives#sensorReadings}. */
    static Selection select(long[] raw, long afterMs, int limit) {
        int rows = raw == null ? 0 : raw.length / COLUMNS;
        boolean truncated = rows > 0 && rows >= limit;
        if (truncated) {
            // The page may end in the middle of a second shared by sensors.
            long cut = raw[(rows - 1) * COLUMNS];
            while (rows > 0 && raw[(rows - 1) * COLUMNS] == cut) rows--;
        }
        long[] out = new long[rows * 3];
        int size = 0;
        Map<Long, Long> lastSeen = new HashMap<>();
        int start = 0;
        while (start < rows) {
            long at = raw[start * COLUMNS];
            int end = start;
            while (end < rows && raw[end * COLUMNS] == at) {
                lastSeen.put(raw[end * COLUMNS + 3], at);
                end++;
            }
            // Rows of one second are ordered by sensor, newest sensor last.
            int newest = (end - 1) * COLUMNS;
            if (at > afterMs && owns(lastSeen, raw[newest + 3], at)) {
                System.arraycopy(raw, newest, out, size, 3);
                size += 3;
            }
            start = end;
        }
        return new Selection(Arrays.copyOf(out, size), truncated);
    }

    private static boolean owns(Map<Long, Long> lastSeen, long sensor,
            long at) {
        for (Map.Entry<Long, Long> other : lastSeen.entrySet()) {
            if (other.getKey() > sensor
                    && at - other.getValue() <= OWNERSHIP_MS) return false;
        }
        return true;
    }

    /** Whether stored history should be sent now, right after a live upload. */
    static boolean catchUpDue(long cursorMs, long uploadedAtMs,
            long nowElapsedMs, long notBeforeElapsedMs) {
        return uploadedAtMs - cursorMs > CATCH_UP_LAG_MS
                && nowElapsedMs >= notBeforeElapsedMs;
    }
}
