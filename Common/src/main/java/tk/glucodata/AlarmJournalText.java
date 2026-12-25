package tk.glucodata;

import android.content.Context;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Turns journal entries into plain sentences for the page and for sharing. */
final class AlarmJournalText {
    private AlarmJournalText() {}

    static String title(Context context, AlarmJournal.Entry entry) {
        String name = context.getString(name(entry));
        return Float.isFinite(entry.mgDl)
                ? name + " · " + glucose(entry.mgDl) : name;
    }

    /** Did it ring, for how long, and what stopped it. */
    static String result(Context context, AlarmJournal.Entry entry,
            String ringingId) {
        switch (entry.type) {
            case AlarmJournal.FAILED:
                return context.getString(AlarmJournal.REASON_NOTIFICATIONS
                        .equals(entry.reason)
                        ? R.string.alarm_journal_failed_notifications
                        : R.string.alarm_journal_failed_sound);
            case AlarmJournal.NOTICE:
                return context.getString(R.string.alarm_journal_notice);
            case AlarmJournal.FALLBACK:
                return context.getString(R.string.alarm_journal_fallback);
            case AlarmJournal.APP:
                return "";
            default:
                break;
        }
        if (entry.endMs <= 0L) {
            return context.getString(entry.id.equals(ringingId)
                    ? R.string.alarm_journal_ringing
                    : R.string.alarm_journal_interrupted);
        }
        String rang = context.getString(R.string.alarm_journal_rang,
                duration(context, entry.endMs - entry.atMs));
        int stop = stopped(entry.by);
        return stop == 0 ? rang : rang + " " + context.getString(stop);
    }

    static String details(Context context, AlarmJournal.Entry entry) {
        StringBuilder text = new StringBuilder();
        if (!entry.tone.isEmpty()) {
            CharSequence tone = CriticalAlarmSoundCatalog.label(context,
                    entry.tone);
            if (tone.length() > 0) add(text, context.getString(
                    R.string.alarm_journal_tone, tone));
        }
        if (entry.volume >= 0 && entry.maxVolume > 0) {
            add(text, context.getString(R.string.alarm_journal_volume,
                    entry.volume, entry.maxVolume));
            if (entry.lowestVolume >= 0 && entry.lowestVolume < entry.volume) {
                add(text, context.getString(
                        R.string.alarm_journal_lowest_volume,
                        entry.lowestVolume));
            }
        }
        int device = device(entry.device);
        if (device != 0) add(text, context.getString(device));
        if (entry.locked) {
            add(text, context.getString(R.string.alarm_journal_locked));
        }
        if (entry.silentChecks > 0) {
            // Checked every two seconds.
            add(text, context.getString(R.string.alarm_journal_silent,
                    duration(context, entry.silentChecks * 2_000L)));
        }
        if (Float.isFinite(entry.limitMgDl)) {
            add(text, context.getString(R.string.alarm_journal_limit,
                    glucose(entry.limitMgDl)));
        }
        if (entry.repeatMinutes > 0) {
            add(text, context.getString(R.string.alarm_journal_repeat,
                    entry.repeatMinutes));
        }
        if (entry.rebuilt) {
            add(text, context.getString(R.string.alarm_journal_rebuilt));
        }
        return text.toString();
    }

    /** The whole period as text, readable in any messenger. */
    static String share(Context context, List<AlarmJournal.Entry> entries,
            long fromMs, long toMs, String ringingId) {
        StringBuilder text = new StringBuilder(context.getString(
                R.string.alarm_journal_title)).append('\n')
                .append(moment(fromMs)).append(" – ").append(moment(toMs))
                .append("\n");
        if (entries.isEmpty()) {
            text.append('\n').append(context.getString(
                    R.string.alarm_journal_empty));
        }
        for (AlarmJournal.Entry entry : entries) {
            text.append('\n').append(moment(entry.atMs)).append("  ")
                    .append(title(context, entry)).append('\n');
            String result = result(context, entry, ringingId);
            if (!result.isEmpty()) text.append(result).append('\n');
            String details = details(context, entry);
            if (!details.isEmpty()) text.append(details).append('\n');
        }
        return text.toString();
    }

    static String moment(long atMs) {
        return new SimpleDateFormat("d MMM HH:mm", Locale.getDefault())
                .format(new Date(atMs));
    }

    static String clock(long atMs) {
        return new SimpleDateFormat("HH:mm", Locale.getDefault())
                .format(new Date(atMs));
    }

    static String duration(Context context, long ms) {
        long seconds = Math.max(1L, Math.round(ms / 1000d));
        if (seconds < 60L) {
            return context.getString(R.string.alarm_journal_seconds, seconds);
        }
        return seconds % 60L == 0L || seconds >= 600L
                ? context.getString(R.string.alarm_journal_minutes,
                        Math.round(seconds / 60d))
                : context.getString(R.string.alarm_journal_minutes_seconds,
                        seconds / 60L, seconds % 60L);
    }

    static String glucose(float mgDl) {
        return Applic.unit == 1
                ? String.format(Locale.getDefault(), "%.1f", mgDl / 18f)
                : String.valueOf(Math.round(mgDl));
    }

    private static void add(StringBuilder text, String part) {
        if (text.length() > 0) text.append(" · ");
        text.append(part);
    }

    private static int name(AlarmJournal.Entry entry) {
        if (AlarmJournal.APP.equals(entry.type)) {
            return R.string.alarm_journal_app_started;
        }
        switch (entry.kind) {
            case "low": return R.string.alarm_journal_low;
            case "very_low": return R.string.alarm_journal_very_low;
            case "high": return R.string.alarm_journal_high;
            case "very_high": return R.string.alarm_journal_very_high;
            case "forecast_low": return R.string.alarm_journal_forecast_low;
            case "forecast_high": return R.string.alarm_journal_forecast_high;
            case "signal_loss": return R.string.alarm_journal_signal_loss;
            default: return R.string.alarm_journal_test;
        }
    }

    private static int stopped(String by) {
        switch (by) {
            case AlarmJournal.BY_SCREEN: return R.string.alarm_journal_by_screen;
            case AlarmJournal.BY_NOTIFICATION:
                return R.string.alarm_journal_by_notification;
            case AlarmJournal.BY_VOLUME_KEYS:
                return R.string.alarm_journal_by_volume;
            case AlarmJournal.BY_SNOOZE: return R.string.alarm_journal_by_snooze;
            case AlarmJournal.BY_RECOVERY:
                return R.string.alarm_journal_by_recovery;
            case AlarmJournal.BY_REPLACEMENT:
                return R.string.alarm_journal_by_replacement;
            case AlarmJournal.BY_TIMEOUT:
                return R.string.alarm_journal_by_timeout;
            case AlarmJournal.BY_BLOCK: return R.string.alarm_journal_by_block;
            default: return 0;
        }
    }

    private static int device(String device) {
        switch (device) {
            case "speaker": return R.string.alarm_journal_speaker;
            case "earpiece": return R.string.alarm_journal_earpiece;
            case "bluetooth": return R.string.alarm_journal_bluetooth;
            case "headphones": return R.string.alarm_journal_headphones;
            default: return 0;
        }
    }
}
