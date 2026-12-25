package tk.glucodata;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;

/** One phone that uses the owner's server, as the server describes it. */
final class AdminUser {
    static final long MINUTE_MS = 60_000L;
    static final long HOUR_MS = 60L * MINUTE_MS;
    static final long DAY_MS = 24L * HOUR_MS;
    /** Older glucose is still shown, but no longer as the current value. */
    static final long FRESH_MS = 15L * MINUTE_MS;

    final String id;
    final String name;
    final String linkName;
    final boolean owner;
    final long seenAtMs;
    final int versionCode;
    final long updatedAtMs;
    final long readingAtMs;
    final float mgDl;
    /** mg/dL per minute, NaN when unknown. */
    final float trend;
    /** Last 24 hours up to the newest reading, as [timestampMs, mgDl, 0]. */
    final long[] readings;

    AdminUser(JSONObject json) {
        id = json.optString("id");
        name = json.optString("name");
        linkName = json.optString("link_name");
        owner = json.optBoolean("owner");
        seenAtMs = json.optLong("seen_at_ms");
        versionCode = json.optInt("version_code");
        updatedAtMs = json.optLong("updated_at_ms");
        JSONObject reading = json.optJSONObject("reading");
        readingAtMs = reading == null ? 0L : reading.optLong("measured_at_ms");
        mgDl = reading == null ? Float.NaN
                : (float) reading.optDouble("glucose_mg_dl");
        trend = reading == null ? Float.NaN
                : (float) reading.optDouble("trend_mg_dl_min");
        JSONArray points = json.optJSONArray("points");
        readings = new long[points == null ? 0 : points.length() * 3];
        for (int i = 0; points != null && i < points.length(); i++) {
            JSONArray point = points.optJSONArray(i);
            if (point == null) continue;
            readings[i * 3] = point.optLong(0);
            readings[i * 3 + 1] = Math.round(point.optDouble(1, 0d));
        }
    }

    static List<AdminUser> list(JSONObject response) {
        JSONArray values = response.optJSONArray("users");
        if (values == null) return Collections.emptyList();
        List<AdminUser> users = new ArrayList<>();
        for (int i = 0; i < values.length(); i++) {
            JSONObject value = values.optJSONObject(i);
            if (value != null) users.add(new AdminUser(value));
        }
        return users;
    }

    String title(Context context) {
        String shown = name.isEmpty() ? linkName : name;
        return owner ? shown + " · " + context.getString(R.string.admin_you)
                : shown;
    }

    boolean hasReading() {
        return readingAtMs > 0L && Float.isFinite(mgDl);
    }

    boolean fresh(long nowMs) {
        return hasReading() && nowMs - readingAtMs < FRESH_MS;
    }

    String glucose() {
        return hasReading() ? AlarmJournalText.glucose(mgDl) : "—";
    }

    String arrow(long nowMs) {
        if (!fresh(nowMs) || !Float.isFinite(trend)) return "";
        return trend >= 2f ? "↑" : trend >= 1f ? "↗" : trend <= -2f ? "↓"
                : trend <= -1f ? "↘" : "→";
    }

    String version(Context context, long nowMs) {
        if (versionCode <= 0) {
            return context.getString(R.string.admin_version_unknown);
        }
        String version = context.getString(R.string.admin_version, versionCode);
        return updatedAtMs <= 0L ? version : version + " · "
                + context.getString(R.string.admin_updated,
                        ago(context, updatedAtMs, nowMs));
    }

    String seen(Context context, long nowMs) {
        return seenAtMs <= 0L ? context.getString(R.string.admin_never_seen)
                : context.getString(R.string.admin_seen,
                        ago(context, seenAtMs, nowMs));
    }

    String measured(Context context, long nowMs) {
        return hasReading() ? context.getString(R.string.admin_measured,
                ago(context, readingAtMs, nowMs))
                : context.getString(R.string.admin_no_glucose);
    }

    static String ago(Context context, long atMs, long nowMs) {
        long passed = Math.max(0L, nowMs - atMs);
        if (passed < MINUTE_MS) return context.getString(R.string.admin_now);
        if (passed < HOUR_MS) return context.getString(
                R.string.admin_minutes_ago, passed / MINUTE_MS);
        if (passed < DAY_MS) return context.getString(
                R.string.admin_hours_ago, passed / HOUR_MS);
        if (passed < 31L * DAY_MS) return context.getString(
                R.string.admin_days_ago, passed / DAY_MS);
        return DateFormat.getDateInstance(DateFormat.MEDIUM)
                .format(new Date(atMs));
    }
}
