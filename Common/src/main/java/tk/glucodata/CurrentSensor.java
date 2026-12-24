package tk.glucodata;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Decides whose readings are "the" glucose while two sensors are worn.
 *
 * <p>During a sensor change the old sensor may keep reporting, often far from
 * the new one. The number, the notification, the alarms and everything sent on
 * follow one sensor: the most recently started one that reported within
 * {@link UploadReadings#OWNERSHIP_MS}. This is the same rule the chart and the
 * uploads use. When the newer sensor falls silent the older one takes over.
 */
final class CurrentSensor {
    private static final String PREFS = "current_sensor_v1";
    private static final String SERIAL = "serial";
    private static final String STARTED_MS = "started_ms";
    private static final String SEEN_MS = "seen_ms";

    private static boolean restored;
    private static String serial = "";
    private static long startedMs;
    private static long seenMs;

    private CurrentSensor() {}

    /**
     * Records a reading and tells whether it should be used. A sensor without
     * a known start is always used: a doubtful reading must not be hidden.
     */
    static synchronized boolean accepts(Context context, String readingSerial,
            long readingStartedMs, long atMs) {
        if (readingSerial == null || readingStartedMs <= 0L) return true;
        SharedPreferences preferences = context == null ? null
                : context.getApplicationContext().getSharedPreferences(PREFS,
                        Context.MODE_PRIVATE);
        if (!restored && preferences != null) {
            // After a restart the old sensor may well report first.
            serial = preferences.getString(SERIAL, "");
            startedMs = preferences.getLong(STARTED_MS, 0L);
            seenMs = preferences.getLong(SEEN_MS, 0L);
            restored = true;
        }
        boolean superseded = !readingSerial.equals(serial)
                && startedMs > readingStartedMs
                && Math.abs(atMs - seenMs) <= UploadReadings.OWNERSHIP_MS;
        if (superseded) return false;
        serial = readingSerial;
        startedMs = readingStartedMs;
        seenMs = atMs;
        if (preferences != null) {
            preferences.edit().putString(SERIAL, serial)
                    .putLong(STARTED_MS, startedMs)
                    .putLong(SEEN_MS, seenMs).apply();
        }
        return true;
    }

    static synchronized void resetForTest() {
        restored = false;
        serial = "";
        startedMs = 0L;
        seenMs = 0L;
    }
}
