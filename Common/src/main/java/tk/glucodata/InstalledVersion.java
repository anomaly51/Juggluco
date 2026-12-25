package tk.glucodata;

import android.content.Context;

import java.net.HttpURLConnection;

/** Tells the user's own server which app version runs and since when. */
final class InstalledVersion {
    private static volatile String updatedAtMs;

    private InstalledVersion() {}

    static void describe(HttpURLConnection connection) {
        connection.setRequestProperty("X-Juggluco-Version",
                String.valueOf(BuildConfig.VERSION_CODE));
        String updated = updatedAtMs();
        if (updated != null) {
            connection.setRequestProperty("X-Juggluco-Updated", updated);
        }
    }

    /** An update restarts the process, so the time cannot change under us. */
    private static String updatedAtMs() {
        Context context = Applic.app;
        if (updatedAtMs == null && context != null) {
            try {
                updatedAtMs = String.valueOf(context.getPackageManager()
                        .getPackageInfo(context.getPackageName(), 0)
                        .lastUpdateTime);
            } catch (Exception unavailable) {
                return null;
            }
        }
        return updatedAtMs;
    }
}
