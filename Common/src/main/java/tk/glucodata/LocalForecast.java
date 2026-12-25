package tk.glucodata;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The drawn forecast, computed from the phone's own readings.
 *
 * <p>It starts at the newest reading, follows the direction of the last 15
 * minutes, fades out and stays level: no meal, insulin or usual level is
 * assumed. Computing it here moves the line, and the early warning that comes
 * with it, at the very moment a reading arrives and also without a network.
 * The backend draws the same line for the web page ({@code trend_forecast.py}):
 * change both together.</p>
 */
final class LocalForecast {
    private static final long MINUTE_MS = 60_000L;
    private static final double FADE_MINUTES = 15d;
    private static final double SPREAD_MG_DL = 48d;
    private static final double SPREAD_MINUTES = 65d;

    private LocalForecast() {}

    /** Null when the readings are old or too few to show a direction. */
    static ForecastSnapshot from(List<ForecastReading> recent, long nowMs) {
        ForecastReading newest = null;
        if (recent != null) {
            for (ForecastReading reading : recent) {
                if (reading != null && reading.measuredAtMs <= nowMs
                        && (newest == null || reading.measuredAtMs
                        > newest.measuredAtMs)) newest = reading;
            }
        }
        if (newest == null || nowMs - newest.measuredAtMs
                > ForecastSnapshot.MAX_TREND_AGE_MS) return null;
        long anchorMs = newest.measuredAtMs;
        ArrayList<ForecastReading> past = new ArrayList<>(recent);
        past.removeIf(reading -> reading == null
                || reading.measuredAtMs > anchorMs);
        SensorTrend trend = SensorTrend.at(anchorMs, past);
        if (trend == null) return null;

        ArrayList<ForecastSnapshot.Point> points = new ArrayList<>();
        for (int minutes = ForecastSnapshot.TREND_STEP_MINUTES;
                minutes <= ForecastSnapshot.LONG_TREND_HORIZON_MINUTES;
                minutes += ForecastSnapshot.TREND_STEP_MINUTES) {
            double value = clamp(trend.current + trend.slope * FADE_MINUTES
                    * (1d - Math.exp(-minutes / FADE_MINUTES)));
            double spread = SPREAD_MG_DL
                    * (1d - Math.exp(-minutes / SPREAD_MINUTES));
            points.add(new ForecastSnapshot.Point(
                    anchorMs + minutes * MINUTE_MS, (float) value,
                    (float) clamp(value - spread),
                    (float) clamp(value + spread)));
        }
        return new ForecastSnapshot("ready", nowMs, anchorMs, trend.current,
                ForecastSnapshot.LONG_TREND_HORIZON_MINUTES,
                ForecastSnapshot.LONG_TREND_MODEL, 0f, points,
                Collections.emptyList(), "",
                advisory(trend.current, anchorMs, points));
    }

    /** For phones without always-on alerts, which use the default limits. */
    private static ForecastSnapshot.AlertAssessment advisory(float current,
            long anchorMs, List<ForecastSnapshot.Point> points) {
        float lowLimit = ForecastSnapshot.AlertAssessment
                .DEFAULT_TARGET_LOW_MG_DL;
        float highLimit = ForecastSnapshot.AlertAssessment
                .DEFAULT_TARGET_HIGH_MG_DL;
        ForecastSnapshot.ThresholdCrossing low = null;
        ForecastSnapshot.ThresholdCrossing high = null;
        if (current >= lowLimit && current <= highLimit) {
            for (ForecastSnapshot.Point point : points) {
                int lead = (int) ((point.atMs - anchorMs) / MINUTE_MS);
                if (lead > ForecastSnapshot.TREND_HORIZON_MINUTES) break;
                float value = point.medianMgDl;
                if (value < lowLimit) {
                    low = new ForecastSnapshot.ThresholdCrossing("low",
                            "possible", point.atMs, lead, value, value);
                    break;
                }
                if (value > highLimit) {
                    high = new ForecastSnapshot.ThresholdCrossing("high",
                            "possible", point.atMs, lead, value, value);
                    break;
                }
            }
        }
        return new ForecastSnapshot.AlertAssessment("shadow", false, lowLimit,
                highLimit, lowLimit / 18f, highLimit / 18f,
                Collections.singletonList("trend_advisory_only"), low, high);
    }

    private static double clamp(double mgDl) {
        return Math.max(20d, Math.min(600d, mgDl));
    }
}
