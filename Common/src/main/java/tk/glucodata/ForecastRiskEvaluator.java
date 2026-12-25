package tk.glucodata;

import java.util.Collections;
import java.util.List;

/**
 * Pure policy layer for calibrated forecast threshold crossings.
 *
 * <p>The backend decides whether a model has enough prospective alert evidence.
 * This class only applies the user's local horizon/sensitivity preferences and
 * never converts the forecast into a treatment amount.</p>
 */
final class ForecastRiskEvaluator {
    static final int SENSITIVITY_EARLY = 0;
    static final int SENSITIVITY_BALANCED = 1;
    static final int SENSITIVITY_FEWER = 2;

    enum Direction { NONE, LOW, HIGH }

    static final class Policy {
        final boolean enabled;
        final boolean lowEnabled;
        final boolean highEnabled;
        final int lowHorizonMinutes;
        final int highHorizonMinutes;
        final int lowSensitivity;
        final int highSensitivity;
        /** Compatibility alias for callers that still provide one value. */
        final int sensitivity;
        /** The user's own alarm limits, or NaN for the fixed target. */
        final float lowLimitMgDl;
        final float highLimitMgDl;

        Policy(boolean enabled, boolean lowEnabled, boolean highEnabled,
                int lowHorizonMinutes, int highHorizonMinutes,
                int sensitivity) {
            this(enabled, lowEnabled, highEnabled, lowHorizonMinutes,
                    highHorizonMinutes, sensitivity, sensitivity);
        }

        Policy(boolean enabled, boolean lowEnabled, boolean highEnabled,
                int lowHorizonMinutes, int highHorizonMinutes,
                int lowSensitivity, int highSensitivity) {
            this(enabled, lowEnabled, highEnabled, lowHorizonMinutes,
                    highHorizonMinutes, lowSensitivity, highSensitivity,
                    Float.NaN, Float.NaN);
        }

        Policy(boolean enabled, boolean lowEnabled, boolean highEnabled,
                int lowHorizonMinutes, int highHorizonMinutes,
                int lowSensitivity, int highSensitivity,
                float lowLimitMgDl, float highLimitMgDl) {
            this.lowLimitMgDl = lowLimitMgDl;
            this.highLimitMgDl = highLimitMgDl;
            this.enabled = enabled;
            this.lowEnabled = lowEnabled;
            this.highEnabled = highEnabled;
            this.lowHorizonMinutes = clampHorizon(lowHorizonMinutes);
            this.highHorizonMinutes = clampHorizon(highHorizonMinutes);
            this.lowSensitivity = clampSensitivity(lowSensitivity);
            this.highSensitivity = clampSensitivity(highSensitivity);
            this.sensitivity = this.lowSensitivity;
        }
    }

    static final class Decision {
        final Direction direction;
        final String evidence;
        final long anchorMs;
        final long crossingAtMs;
        final int leadMinutes;
        final float currentMgDl;
        final float predictedMedianMgDl;
        final float intervalEdgeMgDl;
        final float targetMgDl;
        final String suppressionReason;
        private boolean headsLow;
        private boolean headsHigh;

        private Decision(Direction direction, String evidence, long anchorMs,
                long crossingAtMs, int leadMinutes, float currentMgDl,
                float predictedMedianMgDl, float intervalEdgeMgDl,
                float targetMgDl, String suppressionReason) {
            this.direction = direction;
            this.evidence = evidence == null ? "" : evidence;
            this.anchorMs = anchorMs;
            this.crossingAtMs = crossingAtMs;
            this.leadMinutes = leadMinutes;
            this.currentMgDl = currentMgDl;
            this.predictedMedianMgDl = predictedMedianMgDl;
            this.intervalEdgeMgDl = intervalEdgeMgDl;
            this.targetMgDl = targetMgDl;
            this.suppressionReason = suppressionReason == null
                    ? "" : suppressionReason;
        }

        static Decision none(String reason) {
            return new Decision(Direction.NONE, "", 0L, 0L, 0,
                    0f, 0f, 0f, 0f, reason);
        }

        boolean shouldNotify() {
            return direction != Direction.NONE;
        }

        /** No new warning, but one already given on this side still holds. */
        boolean stillHeadsTo(Direction side) {
            return side == Direction.LOW ? headsLow
                    : side == Direction.HIGH && headsHigh;
        }
    }

    private ForecastRiskEvaluator() {}

    static Decision evaluate(ForecastSnapshot forecast, Policy policy,
            long nowMs) {
        return evaluate(forecast, policy, nowMs, Collections.emptyList());
    }

    /** @param recent the phone's own readings, used with the user's limits */
    static Decision evaluate(ForecastSnapshot forecast, Policy policy,
            long nowMs, List<ForecastReading> recent) {
        if (policy == null || !policy.enabled) {
            return Decision.none("disabled");
        }
        if (forecast == null || !forecast.isAlertFresh(nowMs)) {
            return Decision.none("stale_or_missing_forecast");
        }
        // A graph may remain useful while the model is warming up, but live
        // delivery is intentionally stricter: only a completed ready forecast
        // can become a notification.
        if (!"ready".equalsIgnoreCase(forecast.status)) {
            return Decision.none("model_not_ready");
        }
        if (forecast.isTrendEstimate()) {
            return evaluateTrend(forecast, policy, nowMs, recent);
        }
        ForecastSnapshot.AlertAssessment assessment =
                forecast.alertAssessment;
        if (assessment == null || !assessment.deliveryEligible
                || !"eligible".equals(assessment.monitoringStatus)) {
            return Decision.none("model_not_alert_approved");
        }
        float current = forecast.basedOnGlucoseMgDl;
        // Current-threshold alarms remain local and independent. Predictive
        // notifications are only for a currently in-target reading.
        if (current < assessment.targetLowMgDl
                || current > assessment.targetHighMgDl) {
            return Decision.none("current_outside_personal_target");
        }

        ForecastSnapshot.ThresholdCrossing low = policy.lowEnabled
                ? accepted(assessment.lowPossible, assessment.lowLikely,
                        assessment.low, Direction.LOW,
                        policy.lowHorizonMinutes, policy.lowSensitivity,
                        forecast.basedOnReadingAtMs, nowMs) : null;
        ForecastSnapshot.ThresholdCrossing high = policy.highEnabled
                ? accepted(assessment.highPossible, assessment.highLikely,
                        assessment.high, Direction.HIGH,
                        policy.highHorizonMinutes, policy.highSensitivity,
                        forecast.basedOnReadingAtMs, nowMs) : null;
        if (low == null && high == null) {
            return Decision.none("no_crossing_in_selected_horizon");
        }

        ForecastSnapshot.ThresholdCrossing selected;
        Direction direction;
        if (prefer(low, high)) {
            selected = low;
            direction = Direction.LOW;
        } else {
            selected = high;
            direction = Direction.HIGH;
        }
        float target = direction == Direction.LOW
                ? assessment.targetLowMgDl : assessment.targetHighMgDl;
        return new Decision(direction, selected.evidence,
                forecast.basedOnReadingAtMs, selected.crossingAtMs,
                remainingLeadMinutes(selected, nowMs), current,
                selected.predictedMedianMgDl, selected.intervalEdgeMgDl,
                target, "");
    }

    private static Decision evaluateTrend(ForecastSnapshot forecast,
            Policy policy, long nowMs, List<ForecastReading> recent) {
        ForecastSnapshot.AlertAssessment assessment = forecast.alertAssessment;
        float current = forecast.basedOnGlucoseMgDl;
        if (!"shadow".equals(assessment.monitoringStatus)
                || assessment.deliveryEligible
                || !assessment.suppressedReasons.contains("trend_advisory_only")) {
            return Decision.none("trend_not_available");
        }
        boolean ownLimits = policy.lowLimitMgDl < policy.highLimitMgDl;
        SensorTrend sensor = ownLimits
                ? SensorTrend.at(forecast.basedOnReadingAtMs, recent) : null;
        if (sensor != null) {
            return evaluateSensor(sensor, forecast.basedOnReadingAtMs, policy,
                    nowMs);
        }
        float lowTarget = ownLimits
                ? policy.lowLimitMgDl : assessment.targetLowMgDl;
        float highTarget = ownLimits
                ? policy.highLimitMgDl : assessment.targetHighMgDl;
        if (current < lowTarget || current > highTarget) {
            return Decision.none("trend_not_available");
        }
        ForecastSnapshot.ThresholdCrossing lowCrossing = ownLimits
                ? lineCrossing(forecast, lowTarget, Direction.LOW)
                : assessment.lowPossible;
        ForecastSnapshot.ThresholdCrossing highCrossing = ownLimits
                ? lineCrossing(forecast, highTarget, Direction.HIGH)
                : assessment.highPossible;
        int lowHorizon = Math.min(policy.lowHorizonMinutes,
                ForecastSnapshot.TREND_HORIZON_MINUTES);
        int highHorizon = Math.min(policy.highHorizonMinutes,
                ForecastSnapshot.TREND_HORIZON_MINUTES);
        ForecastSnapshot.ThresholdCrossing low = policy.lowEnabled
                ? valid(lowCrossing, Direction.LOW, "possible",
                        lowHorizon, forecast.basedOnReadingAtMs, nowMs) : null;
        ForecastSnapshot.ThresholdCrossing high = policy.highEnabled
                ? valid(highCrossing, Direction.HIGH, "possible",
                        highHorizon, forecast.basedOnReadingAtMs, nowMs) : null;
        boolean useLow = prefer(low, high);
        ForecastSnapshot.ThresholdCrossing crossing = useLow ? low : high;
        float target = useLow ? lowTarget : highTarget;
        if (crossing == null
                || crossing.leadMinutes > ForecastSnapshot.TREND_HORIZON_MINUTES
                || (useLow ? crossing.predictedMedianMgDl >= target
                           : crossing.predictedMedianMgDl <= target)) {
            return Decision.none("no_trend_crossing");
        }
        return new Decision(useLow ? Direction.LOW : Direction.HIGH,
                "possible", forecast.basedOnReadingAtMs, crossing.crossingAtMs,
                remainingLeadMinutes(crossing, nowMs), current,
                crossing.predictedMedianMgDl, crossing.intervalEdgeMgDl, target, "");
    }

    /** The user's own limits against the sensor itself, not the line. */
    private static Decision evaluateSensor(SensorTrend sensor, long anchorMs,
            Policy policy, long nowMs) {
        // The slope has one sign, so at most one side can be ahead.
        boolean low = sensor.slope < 0f;
        float limit = low ? policy.lowLimitMgDl : policy.highLimitMgDl;
        int lead = (low ? policy.lowEnabled : policy.highEnabled)
                ? sensor.minutesTo(limit, low, Math.min(
                        low ? policy.lowHorizonMinutes
                                : policy.highHorizonMinutes,
                        ForecastSnapshot.TREND_HORIZON_MINUTES)) : 0;
        long crossingAtMs = anchorMs + lead * 60_000L;
        Decision decision;
        if (lead == 0 || crossingAtMs <= nowMs) {
            decision = Decision.none("no_trend_crossing");
        } else {
            float value = sensor.current + sensor.slope * lead;
            decision = new Decision(low ? Direction.LOW : Direction.HIGH,
                    "possible", anchorMs, crossingAtMs,
                    (int) ((crossingAtMs - nowMs + 59_999L) / 60_000L),
                    sensor.current, value, value, limit, "");
        }
        decision.headsLow = sensor.headsTo(policy.lowLimitMgDl, true);
        decision.headsHigh = sensor.headsTo(policy.highLimitMgDl, false);
        return decision;
    }

    /** First whole minute at which the drawn line is past the user's limit. */
    private static ForecastSnapshot.ThresholdCrossing lineCrossing(
            ForecastSnapshot forecast, float limit, Direction direction) {
        long anchorMs = forecast.basedOnReadingAtMs;
        long fromMs = anchorMs;
        float from = forecast.basedOnGlucoseMgDl;
        boolean low = direction == Direction.LOW;
        for (ForecastSnapshot.Point point : forecast.points) {
            if (point.atMs <= fromMs) continue;
            if (fromMs - anchorMs
                    >= ForecastSnapshot.TREND_HORIZON_MINUTES * 60_000L) break;
            float to = point.medianMgDl;
            if (low ? to < limit : to > limit) {
                double part = (limit - from) / (double) (to - from);
                double atMs = fromMs - anchorMs + part * (point.atMs - fromMs);
                int lead = Math.max(1, (int) Math.ceil(atMs / 60_000d - .01));
                return new ForecastSnapshot.ThresholdCrossing(
                        low ? "low" : "high", "possible",
                        anchorMs + lead * 60_000L, lead, to, to);
            }
            fromMs = point.atMs;
            from = to;
        }
        return null;
    }

    private static ForecastSnapshot.ThresholdCrossing accepted(
            ForecastSnapshot.ThresholdCrossing possible,
            ForecastSnapshot.ThresholdCrossing likely,
            ForecastSnapshot.ThresholdCrossing legacy, Direction direction,
            int horizon, int sensitivity, long anchorMs, long nowMs) {
        possible = valid(possible, direction, "possible", horizon, anchorMs,
                nowMs);
        likely = valid(likely, direction, "likely", horizon, anchorMs, nowMs);
        if (possible == null && likely == null && legacy != null) {
            if ("possible".equals(legacy.evidence)) {
                possible = valid(legacy, direction, "possible", horizon,
                        anchorMs, nowMs);
            } else if ("likely".equals(legacy.evidence)) {
                likely = valid(legacy, direction, "likely", horizon,
                        anchorMs, nowMs);
            }
        }
        if (sensitivity != SENSITIVITY_EARLY) {
            if (likely == null || (sensitivity == SENSITIVITY_FEWER
                    && remainingLeadMinutes(likely, nowMs) > 30)) return null;
            return likely;
        }
        if (possible == null) return likely;
        if (likely == null) return possible;
        if (likely.crossingAtMs <= possible.crossingAtMs) return likely;
        return possible;
    }

    private static ForecastSnapshot.ThresholdCrossing valid(
            ForecastSnapshot.ThresholdCrossing crossing, Direction direction,
            String evidence, int horizon, long anchorMs, long nowMs) {
        int remainingLead = remainingLeadMinutes(crossing, nowMs);
        if (crossing == null || !evidence.equals(crossing.evidence)
                || !direction.name().equalsIgnoreCase(crossing.direction)
                || crossing.leadMinutes <= 0
                || remainingLead <= 0 || remainingLead > horizon
                || crossing.crossingAtMs != anchorMs
                + crossing.leadMinutes * 60_000L) return null;
        return crossing;
    }

    private static boolean prefer(ForecastSnapshot.ThresholdCrossing low,
            ForecastSnapshot.ThresholdCrossing high) {
        if (low == null) return false;
        if (high == null) return true;
        if (low.crossingAtMs != high.crossingAtMs) {
            return low.crossingAtMs < high.crossingAtMs;
        }
        boolean lowLikely = "likely".equals(low.evidence);
        boolean highLikely = "likely".equals(high.evidence);
        if (lowLikely != highLikely) return lowLikely;
        // When an extremely wide band points both ways, low takes priority.
        return true;
    }

    private static int clampHorizon(int value) {
        return Math.max(10, Math.min(60, value));
    }

    private static int clampSensitivity(int value) {
        return Math.max(SENSITIVITY_EARLY,
                Math.min(SENSITIVITY_FEWER, value));
    }

    private static int remainingLeadMinutes(
            ForecastSnapshot.ThresholdCrossing crossing, long nowMs) {
        if (crossing == null || crossing.crossingAtMs <= nowMs) return 0;
        long remainingMs = crossing.crossingAtMs - nowMs;
        return (int) Math.min(Integer.MAX_VALUE,
                (remainingMs + 59_999L) / 60_000L);
    }
}
