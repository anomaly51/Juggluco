package tk.glucodata;

import android.app.KeyguardManager;
import android.app.NotificationManager;
import android.content.Context;
import android.media.AudioManager;
import android.os.Build;
import android.os.SystemClock;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Permanent record of every glucose alert: what rang, how loud, for how long
 * and what stopped it.
 *
 * <p>One JSON object per line in {@link #FILE_NAME}. Lines are only appended,
 * never rewritten. A ringing alarm writes a line when the player has really
 * started and another when it ends, so a ring without an end means that the
 * app itself was stopped. Writing must never delay or break an alarm: disk
 * work runs on its own thread and every entry point swallows its errors.</p>
 */
final class AlarmJournal {
    static final String FILE_NAME = "alarm_journal.jsonl";

    /** The alarm player started. */
    static final String RING = "ring";
    /** The end of the ring with the same id. */
    static final String END = "end";
    /** An alert was due but could not sound. */
    static final String FAILED = "failed";
    /** A single notification tone; Android plays it, so it is not proven. */
    static final String NOTICE = "notice";
    /** The old ringtone took over after the alarm player failed. */
    static final String FALLBACK = "fallback";
    /** The app process started. */
    static final String APP = "app";

    static final String BY_SCREEN = "screen";
    static final String BY_NOTIFICATION = "notification";
    static final String BY_VOLUME_KEYS = "volume_keys";
    static final String BY_SNOOZE = "snooze";
    static final String BY_RECOVERY = "recovered";
    static final String BY_REPLACEMENT = "replaced";
    static final String BY_TIMEOUT = "timeout";
    static final String BY_BLOCK = "blocked";

    static final String REASON_NOTIFICATIONS = "notifications_off";
    static final String REASON_SOUND = "sound_failed";

    /** A blocked alert is retried every minute; one line per half hour. */
    private static final long SAME_FAILURE_MS = 30L * 60_000L;

    private static final ExecutorService WRITER =
            Executors.newSingleThreadExecutor();

    private static Ring open;
    private static String lastFailure = "";
    private static long lastFailureAtMs;

    private AlarmJournal() {}

    private static final class Ring {
        String id;
        String token;
        long startedElapsedMs;
        int lowestVolume;
        int silentChecks;
    }

    /** One alert as the journal page shows it. */
    static final class Entry {
        String type = "";
        String id = "";
        String kind = "";
        long atMs;
        /** Zero while the alarm rings or when the app died during it. */
        long endMs;
        float mgDl = Float.NaN;
        float limitMgDl = Float.NaN;
        int volume = -1;
        int maxVolume = -1;
        int lowestVolume = -1;
        int silentChecks;
        int repeatMinutes;
        boolean locked;
        String device = "";
        String tone = "";
        String by = "";
        String reason = "";
        /** Rebuilt from phone logs, not written by the alarm itself. */
        boolean rebuilt;

        boolean sounded() {
            return RING.equals(type) || FALLBACK.equals(type)
                    || NOTICE.equals(type);
        }

        boolean low() {
            return kind.endsWith("low");
        }
    }

    static void appStarted(Context context) {
        try {
            JSONObject line = line(APP);
            line.put("version", BuildConfig.VERSION_CODE);
            append(context, line);
        } catch (Throwable error) {
            Log.stack("AlarmJournal", "appStarted", error);
        }
    }

    /** The player of this session is running. Repeated calls are one ring. */
    static synchronized void ringing(Context context,
            CriticalGlucoseAlarm.Session session) {
        if (context == null || session == null) return;
        if (open != null && open.token.equals(session.token)) return;
        try {
            Ring ring = new Ring();
            ring.token = session.token;
            ring.id = Long.toString(System.currentTimeMillis(), 36);
            ring.startedElapsedMs = SystemClock.elapsedRealtime();
            JSONObject line = line(RING);
            line.put("id", ring.id);
            line.put("kind", kind(session));
            Float reading = session.displayPayload == null
                    ? null : session.displayPayload.currentMgDl;
            if (reading != null) putMgDl(line, "mgdl", reading);
            describeAlert(line, session);
            ring.lowestVolume = describePhone(context, line);
            line.put("tone", session.soundToneId);
            line.put("device", CriticalAlarmAudioPlayer.outputDevice());
            open = ring;
            append(context, line);
        } catch (Throwable error) {
            Log.stack("AlarmJournal", "ringing", error);
        }
    }

    /** Called every two seconds while ringing, before volume is repaired. */
    static synchronized void check(Context context, String token,
            boolean playing) {
        if (open == null || !open.token.equals(token)) return;
        int volume = alarmVolume(context);
        if (volume >= 0) open.lowestVolume = Math.min(open.lowestVolume, volume);
        if (!playing || volume == 0) open.silentChecks++;
    }

    /** Must be called while the player still exists. */
    static synchronized void ended(Context context, String token, String by) {
        Ring ring = open;
        if (ring == null || !ring.token.equals(token)) return;
        open = null;
        try {
            int volume = alarmVolume(context);
            JSONObject line = line(END);
            line.put("id", ring.id);
            line.put("by", by);
            line.put("ms", SystemClock.elapsedRealtime()
                    - ring.startedElapsedMs);
            line.put("lowest_volume", volume < 0 ? ring.lowestVolume
                    : Math.min(ring.lowestVolume, volume));
            line.put("silent_checks", ring.silentChecks);
            line.put("device", CriticalAlarmAudioPlayer.outputDevice());
            append(context, line);
        } catch (Throwable error) {
            Log.stack("AlarmJournal", "ended", error);
        }
    }

    static void failed(Context context, CriticalGlucoseAlarm.Session session,
            String reason) {
        Float reading = session.displayPayload == null
                ? null : session.displayPayload.currentMgDl;
        failed(context, kind(session),
                reading == null ? Float.NaN : reading, reason);
    }

    static synchronized void failed(Context context, String kind, float mgDl,
            String reason) {
        try {
            long now = System.currentTimeMillis();
            String same = kind + reason;
            if (same.equals(lastFailure)
                    && Math.abs(now - lastFailureAtMs) < SAME_FAILURE_MS) return;
            lastFailure = same;
            lastFailureAtMs = now;
            JSONObject line = line(FAILED);
            line.put("kind", kind);
            line.put("reason", reason);
            putMgDl(line, "mgdl", mgDl);
            describePhone(context, line);
            append(context, line);
        } catch (Throwable error) {
            Log.stack("AlarmJournal", "failed", error);
        }
    }

    static void notice(Context context, boolean low, float mgDl,
            float limitMgDl, int leadMinutes) {
        try {
            JSONObject line = line(NOTICE);
            line.put("kind", low ? "forecast_low" : "forecast_high");
            putMgDl(line, "mgdl", mgDl);
            putMgDl(line, "limit", limitMgDl);
            line.put("lead_minutes", leadMinutes);
            describePhone(context, line);
            append(context, line);
        } catch (Throwable error) {
            Log.stack("AlarmJournal", "notice", error);
        }
    }

    static void fallback(Context context, int nativeKind, float mgDl) {
        try {
            JSONObject line = line(FALLBACK);
            line.put("kind", nativeKind == 0 ? "low" : nativeKind == 1 ? "high"
                    : nativeKind == 5 ? "very_low" : "very_high");
            putMgDl(line, "mgdl", mgDl);
            describePhone(context, line);
            append(context, line);
        } catch (Throwable error) {
            Log.stack("AlarmJournal", "fallback", error);
        }
    }

    static File file(Context context) {
        return new File(context.getApplicationContext().getFilesDir(),
                FILE_NAME);
    }

    /** Chronological alerts that started in the given time span. */
    static List<Entry> read(Context context, long fromMs, long toMs) {
        ArrayList<Entry> all = new ArrayList<>();
        File file = file(context);
        if (!file.exists()) return all;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8))) {
            for (String text; (text = reader.readLine()) != null; ) {
                addLine(all, text);
            }
        } catch (Throwable error) {
            Log.stack("AlarmJournal", "read", error);
        }
        ArrayList<Entry> result = new ArrayList<>();
        for (Entry entry : all) {
            if (entry.atMs >= fromMs && entry.atMs < toMs) result.add(entry);
        }
        result.sort((a, b) -> Long.compare(a.atMs, b.atMs));
        return result;
    }

    /** The ring that is sounding right now, or an empty string. */
    static synchronized String ringingId() {
        return open == null ? "" : open.id;
    }

    private static void addLine(List<Entry> entries, String text) {
        final JSONObject line;
        try {
            line = new JSONObject(text);
        } catch (JSONException torn) {
            // A line cut off by a dying process loses only itself.
            return;
        }
        String type = line.optString("type");
        if (END.equals(type)) {
            String id = line.optString("id");
            for (int i = entries.size() - 1; i >= 0; i--) {
                Entry ring = entries.get(i);
                if (!RING.equals(ring.type) || !ring.id.equals(id)) continue;
                ring.endMs = ring.atMs + Math.max(0L, line.optLong("ms"));
                ring.by = line.optString("by");
                ring.lowestVolume = line.optInt("lowest_volume", -1);
                ring.silentChecks = line.optInt("silent_checks");
                String device = line.optString("device");
                if (!device.isEmpty()) ring.device = device;
                return;
            }
            return;
        }
        Entry entry = new Entry();
        entry.type = type;
        entry.id = line.optString("id");
        entry.kind = line.optString("kind");
        entry.atMs = line.optLong("at");
        entry.mgDl = (float) line.optDouble("mgdl", Double.NaN);
        entry.limitMgDl = (float) line.optDouble("limit", Double.NaN);
        entry.volume = line.optInt("volume", -1);
        entry.maxVolume = line.optInt("max_volume", -1);
        entry.repeatMinutes = line.optInt("repeat_minutes");
        entry.locked = line.optBoolean("locked");
        entry.device = line.optString("device");
        entry.tone = line.optString("tone");
        entry.reason = line.optString("reason");
        entry.rebuilt = line.optBoolean("rebuilt");
        if (entry.atMs > 0L) entries.add(entry);
    }

    private static JSONObject line(String type) throws JSONException {
        long now = System.currentTimeMillis();
        return new JSONObject()
                .put("at", now)
                // For people and tools that read the file directly.
                .put("time", new java.text.SimpleDateFormat(
                        "yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                        .format(new java.util.Date(now)))
                .put("type", type);
    }

    static String kind(CriticalGlucoseAlarm.Session session) {
        if (session.test()) return "test";
        if (session.signalLoss()) return "signal_loss";
        String side = session.low() ? "low" : "high";
        if (!session.actual()) return "forecast_" + side;
        return session.priority
                >= CriticalAlarmEpisodePolicy.PRIORITY_ACTUAL_SEVERE
                ? "very_" + side : side;
    }

    /** The user's limit and repeat pause explain when the next one is due. */
    private static void describeAlert(JSONObject line,
            CriticalGlucoseAlarm.Session session) throws JSONException {
        if (session.test() || session.signalLoss()) return;
        try {
            float limit = session.low()
                    ? Natives.alarmlow() : Natives.alarmhigh();
            putMgDl(line, "limit",
                    Natives.getunit() == 1 ? limit * 18f : limit);
            if (session.actual()) {
                line.put("repeat_minutes",
                        Natives.readalarmsuspension(session.low() ? 0 : 1));
            }
        } catch (LinkageError | RuntimeException unavailable) {
            // The ring itself matters more than its settings.
        }
    }

    /** Adds the phone's sound state; returns the alarm volume. */
    private static int describePhone(Context context, JSONObject line)
            throws JSONException {
        int volume = alarmVolume(context);
        AudioManager audio = (AudioManager) context.getSystemService(
                Context.AUDIO_SERVICE);
        if (audio != null) {
            line.put("volume", volume);
            line.put("max_volume",
                    audio.getStreamMaxVolume(AudioManager.STREAM_ALARM));
            int ringer = audio.getRingerMode();
            line.put("ringer", ringer == AudioManager.RINGER_MODE_SILENT
                    ? "silent" : ringer == AudioManager.RINGER_MODE_VIBRATE
                    ? "vibrate" : "normal");
        }
        NotificationManager notifications = (NotificationManager)
                context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (notifications != null
                && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            line.put("do_not_disturb",
                    notifications.getCurrentInterruptionFilter()
                            > NotificationManager.INTERRUPTION_FILTER_ALL);
        }
        KeyguardManager keyguard = (KeyguardManager)
                context.getSystemService(Context.KEYGUARD_SERVICE);
        if (keyguard != null) line.put("locked", keyguard.isKeyguardLocked());
        return volume;
    }

    private static int alarmVolume(Context context) {
        try {
            AudioManager audio = (AudioManager) context.getSystemService(
                    Context.AUDIO_SERVICE);
            if (audio == null) return -1;
            return Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                    && audio.isStreamMute(AudioManager.STREAM_ALARM) ? 0
                    : audio.getStreamVolume(AudioManager.STREAM_ALARM);
        } catch (RuntimeException unavailable) {
            return -1;
        }
    }

    private static void putMgDl(JSONObject line, String key, float value)
            throws JSONException {
        if (Float.isFinite(value)) line.put(key, Math.round(value * 10d) / 10d);
    }

    private static void append(Context context, JSONObject line) {
        File file = file(context);
        byte[] bytes = (line + "\n").getBytes(StandardCharsets.UTF_8);
        WRITER.execute(() -> {
            try (FileOutputStream out = new FileOutputStream(file, true)) {
                out.write(bytes);
                out.getFD().sync();
            } catch (Throwable error) {
                Log.stack("AlarmJournal", "append", error);
            }
        });
    }

    /** Waits for lines written so far, so a reader sees them. */
    static void flush() {
        try {
            WRITER.submit(() -> {}).get(5, TimeUnit.SECONDS);
        } catch (Exception late) {
            Log.stack("AlarmJournal", "flush", late);
        }
    }

    static synchronized void resetForTest() {
        open = null;
        lastFailure = "";
        lastFailureAtMs = 0L;
    }
}
