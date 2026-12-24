package tk.glucodata;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

/** Forecast and activity semantics must not be altered by visual migration. */
public class ModernGlucoseChartForecastTest {
    @Test
    public void shortPeriodKeepsAThirdOfTheChartForMeasurements() {
        long now = 1_000_000_000L;
        long hour = 3_600_000L;
        List<ForecastSnapshot.Point> sixHours = Arrays.asList(
                point(now + 5L * 60_000L, 120f, 110f, 130f),
                point(now + 6L * hour, 150f, 100f, 200f));
        assertEquals(now + 6L * hour + 5L * 60_000L,
                ModernGlucoseChartView.viewEndWithForecastRoom(
                        now - 6L * hour, now + hour, now, sixHours));
        assertEquals(now + 3L * hour + 5L * 60_000L,
                ModernGlucoseChartView.viewEndWithForecastRoom(
                        now - hour - hour / 2L, now + hour, now, sixHours));
        assertEquals(now + 2L * hour + 5L * 60_000L,
                ModernGlucoseChartView.viewEndWithForecastRoom(
                        now - hour / 2L, now + hour, now, sixHours));
    }

    @Test
    public void liveChartWidensToFitTheForecast() {
        long now = 1_000_000_000L;
        long hour = 3_600_000L;
        List<ForecastSnapshot.Point> trend = Arrays.asList(
                point(now + 5L * 60_000L, 120f, 110f, 130f),
                point(now + 2L * hour, 150f, 100f, 200f));
        // Native view: now at 80% of an 8-hour window, 1.6 h of room.
        long start = now - 6L * hour - 24L * 60_000L;
        long end = now + 96L * 60_000L;
        assertEquals(now + 2L * hour + 5L * 60_000L,
                ModernGlucoseChartView.viewEndWithForecastRoom(
                        start, end, now, trend));
        // Enough room already, browsing history, or no trend: unchanged.
        assertEquals(now + 3L * hour,
                ModernGlucoseChartView.viewEndWithForecastRoom(
                        start, now + 3L * hour, now, trend));
        assertEquals(now - 2L * hour,
                ModernGlucoseChartView.viewEndWithForecastRoom(
                        now - 8L * hour, now - 2L * hour, now, trend));
        assertEquals(end, ModernGlucoseChartView.viewEndWithForecastRoom(
                start, end, now, Collections.emptyList()));
    }

    @Test
    public void shortTrendConnectsToLastReadingEvenBeforeFirstPredictedPoint() {
        long anchor = 1_800_000_000_000L;
        long minute = 60_000L;
        ForecastSnapshot trend = new ForecastSnapshot("ready", anchor, anchor,
                100f, 15, "trend-15-v1", 0f, Arrays.asList(
                        point(anchor + 5 * minute, 110f, 110f, 110f),
                        point(anchor + 10 * minute, 120f, 120f, 120f),
                        point(anchor + 15 * minute, 130f, 130f, 130f)),
                Collections.emptyList(), "", null);

        long left = anchor + minute;
        long right = anchor + 4 * minute;
        assertTrue(trend.isGraphUsable(left));
        assertTrue(ModernGlucoseChartView.clippedForecastPoints(
                trend.points, left, right).isEmpty());
        List<ForecastSnapshot.Point> clipped =
                ModernGlucoseChartView.clippedForecastPoints(trend.graphPoints(), left, right);
        assertEquals(2, clipped.size());
        assertEquals(102f, clipped.get(0).medianMgDl, .001f);
        assertEquals(108f, clipped.get(1).medianMgDl, .001f);
        assertEquals(3, trend.points.size());
        assertEquals(15 * minute, trend.graphPoints().get(3).atMs
                - trend.graphPoints().get(0).atMs);
    }

    @Test
    public void sixHourTrendIsAGraphUsableTrendEstimate() {
        long anchor = 1_800_000_000_000L;
        long minute = 60_000L;
        java.util.ArrayList<ForecastSnapshot.Point> points = new java.util.ArrayList<>();
        for (int step = 5; step <= 360; step += 5) {
            float value = 150f + step / 4f;
            points.add(point(anchor + step * minute, value, value - 10f, value + 10f));
        }
        ForecastSnapshot trend = new ForecastSnapshot("ready", anchor, anchor,
                150f, 360, "trend-360-v1", 0f, points,
                Collections.emptyList(), "", null);
        assertTrue(trend.isTrendEstimate());
        assertTrue(trend.isGraphUsable(anchor + minute));
        assertEquals(73, trend.graphPoints().size());
        assertEquals(360 * minute, trend.graphPoints().get(72).atMs - anchor);

        java.util.ArrayList<ForecastSnapshot.Point> gap = new java.util.ArrayList<>(points);
        gap.remove(7);
        org.junit.Assert.assertFalse(new ForecastSnapshot("ready", anchor, anchor,
                150f, 360, "trend-360-v1", 0f, gap,
                Collections.emptyList(), "", null).isGraphUsable(anchor + minute));
    }

    @Test
    public void forecastClipInterpolatesExactNowAndRightBoundaries() {
        List<ForecastSnapshot.Point> source = Arrays.asList(
                point(1_000L, 100f, 90f, 110f),
                point(2_000L, 120f, 100f, 140f),
                point(3_000L, 140f, 105f, 180f));

        List<ForecastSnapshot.Point> clipped =
                ModernGlucoseChartView.clippedForecastPoints(
                        source, 1_500L, 2_500L);

        assertEquals(3, clipped.size());
        assertEquals(1_500L, clipped.get(0).atMs);
        assertEquals(110f, clipped.get(0).medianMgDl, .0001f);
        assertEquals(2_000L, clipped.get(1).atMs);
        assertEquals(2_500L, clipped.get(2).atMs);
        assertEquals(130f, clipped.get(2).medianMgDl, .0001f);
    }

    @Test
    public void forecastClipNeverInventsDataOutsideBackendHorizon() {
        List<ForecastSnapshot.Point> source = Arrays.asList(
                point(1_000L, 100f, 90f, 110f),
                point(2_000L, 120f, 100f, 140f));

        assertTrue(ModernGlucoseChartView.clippedForecastPoints(
                source, 2_100L, 3_000L).isEmpty());
        assertTrue(ModernGlucoseChartView.clippedForecastPoints(
                source, 0L, 900L).isEmpty());
        assertTrue(ModernGlucoseChartView.clippedForecastPoints(
                Collections.singletonList(source.get(0)), 1_000L,
                2_000L).isEmpty());
    }

    @Test
    public void forecastKeepsFullValidatedConfidenceInterval() {
        List<ForecastSnapshot.Point> source = Arrays.asList(
                point(1_000L, 100f, 1f, 700f),
                point(2_000L, 120f, 2f, 800f));

        List<ForecastSnapshot.Point> clipped =
                ModernGlucoseChartView.clippedForecastPoints(
                        source, 1_000L, 2_000L);

        assertEquals(1f, clipped.get(0).lowMgDl, 0f);
        assertEquals(700f, clipped.get(0).highMgDl, 0f);
        assertEquals(800f, clipped.get(1).highMgDl, 0f);
    }

    @Test
    public void invalidForecastIntervalIsRejectedInsteadOfClamped() {
        List<ForecastSnapshot.Point> invalid = Arrays.asList(
                point(1_000L, 100f, 90f, 110f),
                point(2_000L, 120f, 130f, 140f));

        assertTrue(ModernGlucoseChartView.clippedForecastPoints(
                invalid, 1_000L, 2_000L).isEmpty());
    }

    @Test
    public void triangularActivityIsCausalAndPeaksAtBackendPeak() {
        ForecastSnapshot.Activity activity = new ForecastSnapshot.Activity(
                "rapid", ForecastSnapshot.Activity.KIND_RAPID, "NovoRapid",
                1_000L, 2_000L, 4_000L, 1f, .8f, null);

        assertEquals(0f, ModernGlucoseChartView.activityLevel(
                activity, 999L), 0f);
        assertEquals(0f, ModernGlucoseChartView.activityLevel(
                activity, 1_000L), 0f);
        assertEquals(.5f, ModernGlucoseChartView.activityLevel(
                activity, 1_500L), .0001f);
        assertEquals(1f, ModernGlucoseChartView.activityLevel(
                activity, 2_000L), .0001f);
        assertEquals(.5f, ModernGlucoseChartView.activityLevel(
                activity, 3_000L), .0001f);
        assertEquals(0f, ModernGlucoseChartView.activityLevel(
                activity, 4_000L), 0f);
    }

    @Test
    public void sampledActivityUsesBackendCurveInsideItsWindow() {
        List<ForecastSnapshot.ActivityPoint> points = Arrays.asList(
                new ForecastSnapshot.ActivityPoint(1_000L, 0f, 0f, 0f),
                new ForecastSnapshot.ActivityPoint(2_000L, 0f, 0f, .8f),
                new ForecastSnapshot.ActivityPoint(3_000L, 0f, 0f, .2f));
        ForecastSnapshot.Activity activity = new ForecastSnapshot.Activity(
                "meal", ForecastSnapshot.Activity.KIND_MEAL, "Meal",
                1_000L, 2_000L, 4_000L, 1f, .8f, null,
                null, "", "", null, points);

        assertEquals(.4f, ModernGlucoseChartView.activityLevel(
                activity, 1_500L), .0001f);
        assertEquals(.5f, ModernGlucoseChartView.activityLevel(
                activity, 2_500L), .0001f);
        assertEquals(0f, ModernGlucoseChartView.activityLevel(
                activity, 4_000L), 0f);
    }

    @Test
    public void zoneBoundariesBelongToTarget() {
        assertEquals(ModernGlucoseChartView.Zone.LOW,
                ModernGlucoseChartView.zone(69f, 70f, 180f));
        assertEquals(ModernGlucoseChartView.Zone.TARGET,
                ModernGlucoseChartView.zone(70f, 70f, 180f));
        assertEquals(ModernGlucoseChartView.Zone.TARGET,
                ModernGlucoseChartView.zone(180f, 70f, 180f));
        assertEquals(ModernGlucoseChartView.Zone.HIGH,
                ModernGlucoseChartView.zone(181f, 70f, 180f));
    }

    @Test
    public void confidenceRibbonAndBoundariesRemainVisible() {
        int nearLow = ModernGlucoseChartView.forecastRibbonNearAlpha(0f);
        int nearHigh = ModernGlucoseChartView.forecastRibbonNearAlpha(1f);
        int farLow = ModernGlucoseChartView.forecastRibbonFarAlpha(0f);
        int farHigh = ModernGlucoseChartView.forecastRibbonFarAlpha(1f);
        int boundaryLow = ModernGlucoseChartView.forecastBoundaryAlpha(0f);
        int boundaryHigh = ModernGlucoseChartView.forecastBoundaryAlpha(1f);

        assertTrue(nearLow >= 30);
        assertTrue(farLow >= 20);
        assertTrue(boundaryLow >= 80);
        assertTrue(nearHigh > nearLow);
        assertTrue(farHigh > farLow);
        assertTrue(boundaryHigh > boundaryLow);
        assertEquals(nearLow,
                ModernGlucoseChartView.forecastRibbonNearAlpha(-1f));
        assertEquals(boundaryHigh,
                ModernGlucoseChartView.forecastBoundaryAlpha(2f));
    }

    @Test
    public void manualForecastDashPhaseContinuesAcrossShortSamples() {
        float phase = ModernGlucoseChartView.nextDashPhase(
                0f, 5f, 7f, 5f);
        assertEquals(5f, phase, 0f);
        phase = ModernGlucoseChartView.nextDashPhase(
                phase, 4f, 7f, 5f);
        assertEquals(9f, phase, 0f);
        phase = ModernGlucoseChartView.nextDashPhase(
                phase, 4f, 7f, 5f);
        assertEquals(1f, phase, 0f);
    }

    private static ForecastSnapshot.Point point(long time, float median,
            float low, float high) {
        return new ForecastSnapshot.Point(time, median, low, high);
    }
}
