package tk.glucodata;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.Ringtone;
import android.os.Build;

/**
 * "Alerts always on": an opt-in mode in which the low, high and forecast
 * alerts cannot stay switched off, whatever turned them off.
 *
 * <p>The current low/high switches live in the native settings, which other
 * screens and imports also write. They are therefore put back before every
 * reading is judged, rather than guarded in one screen.</p>
 */
final class MandatoryAlerts {
    static final int FALLBACK_SECONDS = 180;
    private static final String KEY = "mandatory_alerts";

    private MandatoryAlerts() {}

    static boolean enabled(Context context) {
        return context != null && preferences(context).getBoolean(KEY, false);
    }

    static void setEnabled(Context context, boolean enabled) {
        preferences(context).edit().putBoolean(KEY, enabled).apply();
        if (enabled) restoreSwitches();
    }

    /** Turns the current low/high alerts back on; true if one was off. */
    static boolean restoreSwitches() {
        if (Natives.hasalarmlow() && Natives.hasalarmhigh()) return false;
        Natives.setalarms(Natives.alarmlow(), Natives.alarmhigh(), true, true,
                false, Natives.hasalarmloss());
        return true;
    }

    /**
     * The alarm code for a reading in the user's unit. A reading that arrives
     * with the switches off is judged again, so even that one is not missed.
     */
    static int alarmCode(Context context, int nativeCode, float glucose) {
        if (!enabled(context) || !restoreSwitches()) return nativeCode;
        return SmoothedGlucose.alarmCode(
                SuperGattCallback.unifiedPhoneAlarmCode(nativeCode, false),
                glucose, true, Natives.alarmlow(), true, Natives.alarmhigh());
    }

    /**
     * The user's own low or high alarm limit, which the forecast is compared
     * with in this mode. NaN keeps the fixed target.
     */
    static float limitMgDl(Context context, boolean low) {
        if (!enabled(context)) return Float.NaN;
        try {
            float limit = low ? Natives.alarmlow() : Natives.alarmhigh();
            return Natives.getunit() == 1 ? limit * 18f : limit;
        } catch (Throwable unavailable) {
            return Float.NaN;
        }
    }

    /** Alarm volume and repetition for the plain-ringtone fallback. */
    static void makeAudible(Context context, Ringtone ring) {
        CriticalAlarmAudioReliability.ensureAudibleAlarmVolume(context, 100);
        if (ring == null) return;
        ring.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            ring.setLooping(true);
        }
    }

    private static SharedPreferences preferences(Context context) {
        return context.getApplicationContext().getSharedPreferences(
                CriticalAlertPreferences.PREFS_NAME, Context.MODE_PRIVATE);
    }
}
