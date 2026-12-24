package tk.glucodata;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.view.ContextThemeWrapper;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.ImageButton;
import android.widget.LinearLayout;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.TimeZone;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, application = Application.class)
public class ForecastAndroidContractTest {
    @Test
    public void liveAndHistoryUseOneImmutableTimestampIdentity()
            throws Exception {
        long at = 1_800_000_000_000L;
        ForecastReading live = ForecastReading.live("sensor", 3, at,
                120, 1.25f);
        ForecastReading history = ForecastReading.historical(at, 120,
                1.25f);

        assertEquals("cgm-1800000000000", live.readingId);
        assertEquals(live.readingId, history.readingId);
        JSONObject liveJson = live.toJson();
        assertEquals(at, liveJson.getLong("measured_at_ms"));
        assertEquals(120, liveJson.getInt("glucose_mg_dl"));
        assertEquals("sensor", liveJson.getString("sensor_id"));
        assertEquals("3", liveJson.getString("sensor_generation"));
        assertTrue(liveJson.has("quality"));
        assertEquals(live.utcOffsetMinutes,
                liveJson.getInt("utc_offset_minutes"));
        assertEquals(history.utcOffsetMinutes,
                history.toJson().getInt("utc_offset_minutes"));
        assertFalse(history.toJson().has("quality"));
    }

    @Test
    public void readingOffsetsFollowEachSampleAcrossDstWhileBatchStaysCompatible()
            throws Exception {
        TimeZone original = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"));
            ForecastReading beforeTransition = ForecastReading.historical(
                    Instant.parse("2026-03-08T06:30:00Z").toEpochMilli(),
                    118, .2f);
            ForecastReading afterTransition = ForecastReading.historical(
                    Instant.parse("2026-03-08T07:30:00Z").toEpochMilli(),
                    121, .3f);
            JSONObject body = ForecastApiClient.readingsBody(Arrays.asList(
                    beforeTransition, afterTransition), true);
            JSONArray values = body.getJSONArray("readings");

            assertEquals(-300,
                    values.getJSONObject(0).getInt("utc_offset_minutes"));
            assertEquals(-240,
                    values.getJSONObject(1).getInt("utc_offset_minutes"));
            assertEquals(-300, body.getInt("utc_offset_minutes"));
            assertTrue(body.getBoolean("backfill_complete"));

            JSONObject oldBackendBody = ForecastApiClient.readingsBody(
                    Arrays.asList(beforeTransition, afterTransition), true,
                    false);
            assertEquals(-300,
                    oldBackendBody.getInt("utc_offset_minutes"));
            assertFalse(oldBackendBody.getJSONArray("readings")
                    .getJSONObject(0).has("utc_offset_minutes"));
            assertFalse(oldBackendBody.getJSONArray("readings")
                    .getJSONObject(1).has("utc_offset_minutes"));
        } finally {
            TimeZone.setDefault(original);
        }
    }

    @Test
    public void forecastParserSortsBandsAndAllowsFreshColdStart() throws Exception {
        long now = System.currentTimeMillis();
        JSONArray points = new JSONArray()
                .put(new JSONObject().put("at_ms", now + 10 * 60_000L)
                        .put("median_mg_dl", 126).put("low_mg_dl", 150)
                        .put("high_mg_dl", 100))
                .put(new JSONObject().put("at_ms", now + 5 * 60_000L)
                        .put("median_mg_dl", 121).put("low_mg_dl", 110)
                        .put("high_mg_dl", 137));
        ForecastSnapshot forecast = ForecastSnapshot.fromJson(new JSONObject()
                .put("status", "cold_start")
                .put("generated_at_ms", now)
                .put("based_on_reading_at_ms", now)
                .put("horizon_minutes", 120)
                .put("confidence", 0.42)
                .put("points", points));

        assertEquals(2, forecast.points.size());
        assertTrue(forecast.points.get(0).atMs < forecast.points.get(1).atMs);
        assertEquals(100f, forecast.points.get(1).lowMgDl, 0f);
        assertEquals(150f, forecast.points.get(1).highMgDl, 0f);
        assertTrue(forecast.isGraphUsable(now));

        ForecastSnapshot lowConfidence = new ForecastSnapshot(
                "low_confidence", now, now, 120, "v1", .1f,
                forecast.points, forecast.activities, "uncertain");
        assertFalse(lowConfidence.isGraphUsable(now));
        assertTrue(new ForecastSnapshot("ready", now,
                now - ForecastSnapshot.MAX_GRAPH_AGE_MS, 120, "v1", .8f,
                forecast.points, forecast.activities, "")
                .isGraphUsable(now));
        assertFalse(new ForecastSnapshot("ready", now,
                now - ForecastSnapshot.MAX_GRAPH_AGE_MS - 1L, 120, "v1",
                .8f, forecast.points, forecast.activities, "")
                .isGraphUsable(now));
    }

    @Test
    public void activityParserPreservesBackendProfileAndExactAnchorPoints()
            throws Exception {
        long anchor = 1_800_000_000_000L;
        JSONArray activityPoints = new JSONArray();
        for (int index = 0; index < 25; index++) {
            activityPoints.put(new JSONObject()
                    .put("at_ms", anchor + index * 5L * 60_000L)
                    .put("minutes_from_anchor", index * 5)
                    .put("contribution_mg_dl", -index * .75)
                    .put("activity", index <= 8
                            ? index / 8.0 : (24 - index) / 16.0));
        }
        // An event-relative point without the required absolute timestamp must
        // never be guessed onto the chart.
        activityPoints.put(new JSONObject()
                .put("minutes_from_anchor", 125)
                .put("contribution_mg_dl", -4)
                .put("activity", .2));
        JSONObject rapid = new JSONObject()
                .put("event_id", "rapid-1")
                .put("kind", "rapid_insulin")
                .put("label", "NovoRapid")
                .put("start_ms", anchor - 30L * 60_000L)
                .put("peak_ms", anchor + 40L * 60_000L)
                .put("end_ms", anchor + 210L * 60_000L)
                .put("strength", .8)
                .put("confidence", .77)
                .put("amount", 4.5)
                .put("unit", "U")
                .put("profile_source", "personalized")
                .put("profile_confidence", .84)
                .put("points", activityPoints);

        ForecastSnapshot parsed = ForecastSnapshot.fromJson(new JSONObject()
                .put("status", "learning")
                .put("generated_at_ms", anchor)
                .put("based_on_reading_at_ms", anchor)
                .put("horizon_minutes", 120)
                .put("confidence", .6)
                .put("activities", new JSONArray().put(rapid)));

        assertEquals(1, parsed.activities.size());
        ForecastSnapshot.Activity factor = parsed.activities.get(0);
        assertEquals(ForecastSnapshot.Activity.KIND_RAPID, factor.kind);
        assertEquals("rapid-1", factor.eventId);
        assertEquals("NovoRapid", factor.label);
        assertNotNull(factor.amount);
        assertEquals(4.5f, factor.amount.floatValue(), 0f);
        assertEquals("U", factor.unit);
        assertEquals("personalized", factor.profileSource);
        assertNotNull(factor.profileConfidence);
        assertEquals(.84f, factor.profileConfidence.floatValue(), .0001f);
        assertEquals(25, factor.points.size());
        assertEquals(anchor, factor.points.get(0).atMs);
        assertEquals(0f, factor.points.get(0).minutesFromAnchor, 0f);
        assertEquals(anchor + 120L * 60_000L,
                factor.points.get(24).atMs);
        assertEquals(120f, factor.points.get(24).minutesFromAnchor, 0f);
    }

    @Test
    public void activityParserPreservesEffectiveActionRangesAndLegacyFallback()
            throws Exception {
        long start = 1_800_000_000_000L;
        long onset = start + 8L * 60_000L;
        long peak = start + 55L * 60_000L;
        long end = start + 210L * 60_000L;
        JSONObject ranged = new JSONObject()
                .put("event_id", "rapid-ranged")
                .put("kind", "rapid_insulin")
                .put("start_ms", start)
                .put("onset_ms", onset)
                .put("peak_ms", peak)
                .put("peak_low_ms", peak - 12L * 60_000L)
                .put("peak_high_ms", peak + 18L * 60_000L)
                .put("end_ms", end)
                .put("end_low_ms", end - 25L * 60_000L)
                .put("end_high_ms", end + 35L * 60_000L)
                .put("confidence", .72)
                .put("attribution_confidence", .64)
                .put("identifiability", "medium")
                .put("action_model", "contextual_counterfactual")
                .put("overlap_count", 2);
        ForecastSnapshot.Activity factor = parseActivity(ranged, start);

        assertEquals(Long.valueOf(onset), factor.onsetMs);
        assertEquals(Long.valueOf(peak - 12L * 60_000L), factor.peakLowMs);
        assertEquals(Long.valueOf(peak + 18L * 60_000L), factor.peakHighMs);
        assertEquals(Long.valueOf(end - 25L * 60_000L), factor.endLowMs);
        assertEquals(Long.valueOf(end + 35L * 60_000L), factor.endHighMs);
        assertEquals(.64f, factor.attributionConfidence, .0001f);
        assertEquals("medium", factor.identifiability);
        assertEquals("contextual_counterfactual", factor.actionModel);
        assertEquals(2, factor.overlapCount);
        assertTrue(factor.hasEstimatedActionWindow());

        JSONObject legacy = new JSONObject()
                .put("event_id", "legacy")
                .put("kind", "rapid_insulin")
                .put("start_ms", start)
                .put("peak_ms", peak)
                .put("end_ms", end);
        ForecastSnapshot.Activity fallback = parseActivity(legacy, start);
        assertEquals(0, fallback.overlapCount);
        assertFalse(fallback.hasEstimatedActionWindow());
        assertEquals(start, fallback.effectiveOnsetMs());
        assertEquals(peak, fallback.effectivePeakLowMs());
        assertEquals(peak, fallback.effectivePeakHighMs());
        assertEquals(end, fallback.effectiveEndLowMs());
        assertEquals(end, fallback.effectiveEndHighMs());
    }

    @Test
    public void nativeProjectionKeepsSimultaneousFactorIdentityAndRanges() {
        long start = 1_800_000_000_000L;
        ForecastSnapshot.Activity rapidA = rangedActivity("rapid-a",
                ForecastSnapshot.Activity.KIND_RAPID, "NovoRapid A", start,
                start + 8L * 60_000L, start + 45L * 60_000L,
                start + 3L * 60L * 60_000L, .81f,
                "personalized_kernel");
        ForecastSnapshot.Activity rapidB = rangedActivity("rapid-b",
                ForecastSnapshot.Activity.KIND_RAPID, "NovoRapid B", start,
                start + 10L * 60_000L, start + 58L * 60_000L,
                start + 4L * 60L * 60_000L, .72f,
                "contextual_counterfactual");
        ForecastSnapshot.Activity basal = rangedActivity("basal-a",
                ForecastSnapshot.Activity.KIND_LONG, "Tresiba", start,
                start + 2L * 60L * 60_000L,
                start + 9L * 60L * 60_000L,
                start + 42L * 60L * 60_000L, .43f, "basal_depot");
        ForecastSnapshot forecast = new ForecastSnapshot("learning", start,
                start, 120, "ranged-v1", .6f, Collections.emptyList(),
                Arrays.asList(rapidA, rapidB, basal), "experimental");

        ForecastRepository.NativeActivityProjection projection =
                ForecastRepository.nativeActivityProjection(forecast);

        assertEquals(3, projection.identityHashes.length);
        assertTrue(projection.identityHashes[0]
                != projection.identityHashes[1]);
        assertTrue(projection.identityHashes[0]
                != projection.identityHashes[2]);
        assertTrue(projection.identityHashes[1]
                != projection.identityHashes[2]);
        assertEquals(rapidA.onsetMs.longValue(), projection.onsetsMs[0]);
        assertEquals(rapidB.peakLowMs.longValue(),
                projection.peakLowsMs[1]);
        assertEquals(basal.peakHighMs.longValue(),
                projection.peakHighsMs[2]);
        assertEquals(basal.endLowMs.longValue(), projection.endLowsMs[2]);
        assertEquals(basal.endHighMs.longValue(), projection.endHighsMs[2]);
        assertEquals(.81f, projection.attributionConfidences[0], .0001f);
        assertEquals(.72f, projection.attributionConfidences[1], .0001f);
        assertEquals(.43f, projection.attributionConfidences[2], .0001f);
        assertEquals(2, projection.overlapCounts[0]);
        assertEquals(2, projection.overlapCounts[1]);
        assertEquals(2, projection.overlapCounts[2]);
    }

    @Test
    public void nativeActivityProjectionFlattensOnlyCausalNonparametricSamples() {
        long anchor = 1_800_000_000_000L;
        ArrayList<ForecastSnapshot.ActivityPoint> rapidPoints = new ArrayList<>();
        rapidPoints.add(new ForecastSnapshot.ActivityPoint(
                anchor - 5L * 60_000L, -5f, -2f, .72f));
        rapidPoints.add(new ForecastSnapshot.ActivityPoint(
                anchor, 0f, 0f, .14f));
        rapidPoints.add(new ForecastSnapshot.ActivityPoint(
                anchor + 5L * 60_000L, 5f, -8f, .91f));
        // JNI stores second-resolution graph time; a duplicate second must not
        // create a zero-width interpolation segment.
        rapidPoints.add(new ForecastSnapshot.ActivityPoint(
                anchor + 5L * 60_000L + 100L, 5f, -9f, .40f));
        rapidPoints.add(new ForecastSnapshot.ActivityPoint(
                anchor + 10L * 60_000L, 10f, -11f, .33f));
        ForecastSnapshot.Activity rapid = new ForecastSnapshot.Activity(
                "rapid-context", ForecastSnapshot.Activity.KIND_RAPID,
                "NovoRapid", anchor - 20L * 60_000L,
                anchor + 35L * 60_000L, anchor + 4L * 60L * 60_000L,
                .8f, .75f, null, 4f, "U", "personalized", .8f,
                rapidPoints);
        ForecastSnapshot.Activity longInsulin = new ForecastSnapshot.Activity(
                "long-fallback", ForecastSnapshot.Activity.KIND_LONG,
                "Tresiba", anchor - 4L * 60L * 60_000L,
                anchor + 8L * 60L * 60_000L,
                anchor + 42L * 60L * 60_000L,
                .3f, .5f, null, 12f, "U", "population_prior", .3f,
                Collections.emptyList());
        ForecastSnapshot forecast = new ForecastSnapshot("learning", anchor,
                anchor, 120, "context-v1", .6f, Collections.emptyList(),
                Arrays.asList(rapid, longInsulin), "experimental");

        ForecastRepository.NativeActivityProjection projection =
                ForecastRepository.nativeActivityProjection(forecast);

        assertEquals(2, projection.kinds.length);
        assertEquals(ForecastSnapshot.Activity.KIND_RAPID,
                projection.kinds[0]);
        assertEquals(ForecastSnapshot.Activity.KIND_LONG,
                projection.kinds[1]);
        assertEquals(3, projection.sampleCounts[0]);
        assertEquals(0, projection.sampleCounts[1]);
        assertEquals(3, projection.sampleTimesMs.length);
        assertEquals(anchor, projection.sampleTimesMs[0]);
        assertEquals(anchor + 5L * 60_000L, projection.sampleTimesMs[1]);
        assertEquals(anchor + 10L * 60_000L, projection.sampleTimesMs[2]);
        assertEquals(.14f, projection.sampleLevels[0], 0f);
        assertEquals(.91f, projection.sampleLevels[1], 0f);
        assertEquals(.33f, projection.sampleLevels[2], 0f);
    }

    @Test
    public void forecastDisplayConvertsCanonicalMgDlOnlyAtTheUiBoundary() {
        assertEquals(18d,
                ForecastDetailsPage.displayGlucoseDelta(18d, 0), 0d);
        assertEquals(1d,
                ForecastDetailsPage.displayGlucoseDelta(18d, 1), .0001d);
        assertEquals(-2d,
                ForecastDetailsPage.displayGlucoseDelta(-36d, 1), .0001d);
    }

    @Test
    public void structuredAmountIsShownOnlyInTheBadgeNotTheFactorTitle() {
        ForecastSnapshot.Activity tresiba = new ForecastSnapshot.Activity(
                "long-1", ForecastSnapshot.Activity.KIND_LONG,
                "Tresiba \u00b7 10 U", 1L, 2L, 3L, .4f, .8f, null,
                10f, "U", "personalized", .8f,
                Collections.emptyList());
        String insulinName = ForecastDetailsPage.structuredFactorName(tresiba);
        assertEquals("Tresiba", insulinName);
        assertEquals("Tresiba", ForecastDetailsPage.composeFactorLabel(
                ForecastSnapshot.Activity.KIND_LONG, "Tresiba",
                insulinName));

        ForecastSnapshot.Activity meal = new ForecastSnapshot.Activity(
                "meal-1", ForecastSnapshot.Activity.KIND_MEAL,
                "Buckwheat \u00b7 45 g carbs", 1L, 2L, 3L, .4f, .8f,
                .3f, 45f, "g", "nutrient_estimate", .7f,
                Collections.emptyList());
        String mealName = ForecastDetailsPage.structuredFactorName(meal);
        assertEquals("Buckwheat", mealName);
        assertEquals("Meal \u2014 Buckwheat",
                ForecastDetailsPage.composeFactorLabel(
                        ForecastSnapshot.Activity.KIND_MEAL, "Meal",
                        mealName));
    }

    @Test
    public void nativeTriplesDecodePackedTrendWithoutInventingQuality() {
        long timestamp = 1_800_000_000_000L;
        float trend = -1.75f;
        long[] raw = {timestamp, 112,
                Float.floatToIntBits(trend) & 0xffffffffL};
        ForecastReading reading = ForecastRepository
                .decodeNativeReadings(raw).get(0);

        assertEquals(timestamp, reading.measuredAtMs);
        assertEquals(112, reading.glucoseMgDl);
        assertEquals(trend, reading.trendMgDlMin, 0f);
        assertEquals(null, reading.quality);
    }

    @Test
    public void invalidNativeRowsCannotRejectAnEntireBackendBatch() {
        long timestamp = 1_800_000_000_000L;
        long[] raw = {
                timestamp, 12, Float.floatToIntBits(0f) & 0xffffffffL,
                timestamp + 60_000L, 118,
                Float.floatToIntBits(45f) & 0xffffffffL
        };

        java.util.ArrayList<ForecastReading> readings =
                ForecastRepository.decodeNativeReadings(raw);
        assertEquals(1, readings.size());
        assertEquals(118, readings.get(0).glucoseMgDl);
        assertEquals(null, readings.get(0).trendMgDlMin);
    }

    @Test
    public void liveSyncSelectsOnlyTheExactNativeHistorySample() {
        long wanted = 1_800_000_000_000L;
        long[] raw = {
                wanted, 119, Float.floatToIntBits(.5f) & 0xffffffffL,
                wanted + 60_000L, 121,
                Float.floatToIntBits(.75f) & 0xffffffffL
        };
        ArrayList<ForecastReading> decoded =
                ForecastRepository.decodeNativeReadings(raw);

        ForecastReading exact = ForecastRepository.exactReading(decoded,
                wanted);
        assertNotNull(exact);
        assertEquals(119, exact.glucoseMgDl);
        assertEquals(null, ForecastRepository.exactReading(decoded,
                wanted - 1L));
    }

    @Test
    public void liveTimestampResolutionSurvivesTheJniSecondBoundary() {
        long callbackSecond = 1_800_000_000_000L;
        assertEquals(callbackSecond, ForecastRepository
                .canonicalReadingTimestamp(callbackSecond + 987L));
        assertEquals(callbackSecond, ForecastRepository
                .canonicalReadingTimestamp(callbackSecond));
        assertEquals(0L, ForecastRepository.canonicalReadingTimestamp(0L));

        ForecastReading prior = ForecastReading.historical(
                callbackSecond - 1_000L, 117, .1f);
        ForecastReading following = ForecastReading.historical(
                callbackSecond + 1_000L, 119, .2f);
        ForecastReading tieWinner = ForecastRepository.nearestReading(
                Arrays.asList(prior, following), callbackSecond, 2_000L);
        assertNotNull(tieWinner);
        // Java captures time immediately before the JNI parser. On an exact
        // tie, prefer the later native second and preserve its real identity.
        assertEquals(following.measuredAtMs, tieWinner.measuredAtMs);
        assertEquals(following.readingId, tieWinner.readingId);

        ForecastReading inclusiveBoundary = ForecastReading.historical(
                callbackSecond + 2_000L, 121, .3f);
        assertSame(inclusiveBoundary, ForecastRepository.nearestReading(
                Collections.singletonList(inclusiveBoundary), callbackSecond,
                2_000L));
        ForecastReading outsideBoundary = ForecastReading.historical(
                callbackSecond + 2_001L, 122, .4f);
        assertEquals(null, ForecastRepository.nearestReading(
                Collections.singletonList(outsideBoundary), callbackSecond,
                2_000L));
    }

    @Test
    public void liveRetryBackoffIsBoundedAndDeterministic() {
        assertEquals(1_000L, ForecastRepository.liveRetryDelayMs(-1));
        assertEquals(1_000L, ForecastRepository.liveRetryDelayMs(0));
        assertEquals(2_000L, ForecastRepository.liveRetryDelayMs(1));
        assertEquals(4_000L, ForecastRepository.liveRetryDelayMs(2));
        assertEquals(32_000L, ForecastRepository.liveRetryDelayMs(5));
        assertEquals(60_000L, ForecastRepository.liveRetryDelayMs(6));
        assertEquals(60_000L, ForecastRepository.liveRetryDelayMs(100));
    }

    @Test
    public void backendIdentityIncludesUrlTokenAndGeneration() {
        IntakeRepository.BackendIdentity identity =
                new IntakeRepository.BackendIdentity(
                        "https://one.example", "token-a", 7L);
        assertTrue(identity.sameAs(new IntakeRepository.BackendIdentity(
                "https://one.example/", "token-a", 7L)));
        assertFalse(identity.sameAs(new IntakeRepository.BackendIdentity(
                "https://two.example", "token-a", 7L)));
        assertFalse(identity.sameAs(new IntakeRepository.BackendIdentity(
                "https://one.example", "token-b", 7L)));
        assertFalse(identity.sameAs(new IntakeRepository.BackendIdentity(
                "https://one.example", "token-a", 8L)));
    }

    @Test
    public void staleBackendIdentityCannotRunAnAcknowledgement() {
        IntakeRepository repository = IntakeRepository.get(
                RuntimeEnvironment.getApplication());
        IntakeRepository.BackendIdentity current =
                repository.backendIdentity();
        boolean[] acknowledged = {false};
        assertTrue(repository.runIfCurrentBackend(current,
                () -> acknowledged[0] = true));
        assertTrue(acknowledged[0]);

        IntakeRepository.BackendIdentity stale =
                new IntakeRepository.BackendIdentity(current.url,
                        current.token, current.generation - 1L);
        acknowledged[0] = false;
        assertFalse(repository.runIfCurrentBackend(stale,
                () -> acknowledged[0] = true));
        assertFalse(acknowledged[0]);
    }

    @Test
    public void configurationListenerRegistrationReturnsItsAtomicSnapshot() {
        IntakeRepository repository = IntakeRepository.get(
                RuntimeEnvironment.getApplication());
        IntakeRepository.BackendIdentity original =
                repository.backendIdentity();
        boolean[] notified = {false};
        Runnable listener = () -> notified[0] = true;
        IntakeRepository.BackendIdentity registered =
                repository.registerConfigurationListener(listener);
        assertTrue(registered.sameAs(repository.backendIdentity()));
        try {
            assertTrue(repository.configure(
                    "http://127.0.0.1:8765/atomic-listener-test",
                    original.token + "-listener-test"));
            assertTrue(notified[0]);
            assertFalse(registered.sameAs(repository.backendIdentity()));
        } finally {
            repository.removeConfigurationListener(listener);
            repository.configure(original.url, original.token);
        }
    }

    @Test
    public void historyLookaheadAndOverlapCutoffAreDeterministic() {
        long first = 1_800_000_000_000L;
        long[] raw = new long[1_001 * 3];
        for (int row = 0; row < 1_001; row++) {
            int index = row * 3;
            raw[index] = first + row * 60_000L;
            raw[index + 1] = 100 + row % 20;
            raw[index + 2] = Float.floatToIntBits(.25f) & 0xffffffffL;
        }

        ForecastRepository.HistoryUpload full =
                ForecastRepository.prepareHistoryUpload(raw, first - 1L,
                        Long.MAX_VALUE);
        assertEquals(1_000, full.readings.size());
        assertFalse(full.complete);
        assertEquals(first + 999L * 60_000L, full.cursorMs);

        ForecastRepository.HistoryUpload exactMultiple =
                ForecastRepository.prepareHistoryUpload(
                        Arrays.copyOf(raw, 1_000 * 3), first - 1L,
                        Long.MAX_VALUE);
        assertEquals(1_000, exactMultiple.readings.size());
        assertTrue(exactMultiple.complete);
        assertEquals(first + 999L * 60_000L,
                exactMultiple.cursorMs);

        long cutoff = first + 2L * 60_000L;
        ForecastRepository.HistoryUpload stable =
                ForecastRepository.prepareHistoryUpload(raw, first - 1L,
                        cutoff);
        assertEquals(3, stable.readings.size());
        assertTrue(stable.complete);
        assertEquals(cutoff, stable.cursorMs);

        long now = first + 10L * 60_000L;
        assertEquals(Long.MAX_VALUE,
                ForecastRepository.stableHistoryCutoff(now, 1));
        assertEquals(now - 6L * 60L * 1000L,
                ForecastRepository.stableHistoryCutoff(now, 2));
    }

    @Test
    public void serverInstanceChangeForcesReplayButMissingOldFieldDoesNot() {
        assertFalse(ForecastRepository.serverInstanceChanged("", ""));
        assertFalse(ForecastRepository.serverInstanceChanged(
                "instance-a", null));
        assertFalse(ForecastRepository.serverInstanceChanged(
                "instance-a", "instance-a"));
        assertTrue(ForecastRepository.serverInstanceChanged(
                "", "instance-a"));
        assertTrue(ForecastRepository.serverInstanceChanged(
                "instance-a", "instance-b"));
    }

    @Test
    public void forecastPublicationKeysAreLexicographicAndNonDecreasing() {
        assertTrue(ForecastRepository.isForecastKeyMonotonic(
                Long.MIN_VALUE, Long.MIN_VALUE, 0L, 0L));
        assertFalse(ForecastRepository.isForecastKeyMonotonic(
                2_000L, 100L, 1_999L, Long.MAX_VALUE));
        assertFalse(ForecastRepository.isForecastKeyMonotonic(
                2_000L, 100L, 2_000L, 99L));
        assertTrue(ForecastRepository.isForecastKeyMonotonic(
                2_000L, 100L, 2_000L, 100L));
        assertTrue(ForecastRepository.isForecastKeyMonotonic(
                2_000L, 100L, 2_000L, 101L));
        assertTrue(ForecastRepository.isForecastKeyMonotonic(
                2_000L, Long.MAX_VALUE, 2_001L, 0L));
    }

    @Test
    public void liveOmitsAndHistoryDeclaresBackfillBoundary() throws Exception {
        ForecastReading reading = ForecastReading.historical(
                1_800_000_000_000L, 118, .25f);
        JSONObject live = ForecastApiClient.readingsBody(
                Collections.singletonList(reading), null);
        JSONObject partial = ForecastApiClient.readingsBody(
                Collections.singletonList(reading), false);
        JSONObject complete = ForecastApiClient.readingsBody(
                Collections.emptyList(), true);

        assertFalse(live.has("backfill_complete"));
        assertFalse(partial.getBoolean("backfill_complete"));
        assertTrue(complete.getBoolean("backfill_complete"));
        assertEquals(0, complete.getJSONArray("readings").length());
    }

    @Test
    public void statusParserToleratesNestedAndUnknownFields() throws Exception {
        ForecastModelStatus status = ForecastModelStatus.fromJson(
                new JSONObject().put("status", "learning")
                        .put("server_instance_id", "server-test-id")
                        .put("future_field", true)
                        .put("training", new JSONObject()
                                .put("state", "frozen")
                                .put("mode", "manual")
                                .put("automatic_enabled", false)
                                .put("data_changed_since_training", true)
                                .put("sample_count", 90)
                                .put("minimum_samples", 120))
                        .put("data", new JSONObject()
                                .put("reading_count", 555)
                                .put("days_covered", 4.5)
                                .put("confirmed_meals", 7))
                        .put("accuracy", new JSONObject()
                                .put("mae_30_mg_dl", 12.25)
                                .put("mae_7d_mg_dl", 18.5)
                                .put("mae_30d_mg_dl", 20.75)));

        assertEquals("learning", status.status);
        assertEquals("server-test-id", status.serverInstanceId);
        assertEquals("frozen", status.trainingState);
        assertEquals("manual", status.trainingMode);
        assertEquals(Boolean.FALSE, status.automaticTrainingEnabled);
        assertEquals(Boolean.TRUE, status.dataChangedSinceTraining);
        assertEquals(90L, status.sampleCount);
        assertEquals(555L, status.readingCount);
        assertEquals(4.5, status.daysCovered, 0d);
        assertEquals(12.25, status.mae30, 0d);
        assertEquals(18.5, status.mae7d, 0d);
        assertEquals(20.75, status.mae30d, 0d);
    }

    @Test
    public void statusParserKeepsLegacyTrainingPayloadCompatible()
            throws Exception {
        ForecastModelStatus status = ForecastModelStatus.fromJson(
                new JSONObject().put("training_state", "trained")
                        .put("last_trained_at_ms", 1234L));

        assertEquals("trained", status.trainingState);
        assertEquals("", status.trainingMode);
        assertEquals(null, status.automaticTrainingEnabled);
        assertEquals(null, status.dataChangedSinceTraining);
        assertEquals(1234L, status.lastTrainedAtMs);
    }

    @Test
    public void forecastDetailsHasNoMobileTrainingControl() throws Exception {
        String details = source("ForecastDetailsPage.java");

        assertFalse(details.contains("/v1/forecast/train"));
        assertFalse(details.contains("repository.train"));
        assertFalse(details.contains("api.train"));
    }

    @Test
    public void forecastFullPageIsAccessible() {
        Context context = new ContextThemeWrapper(
                RuntimeEnvironment.getApplication(),
                R.style.AppTheme_ClinicalDark);
        View page = LayoutInflater.from(context).inflate(
                R.layout.modern_forecast_details, null, false);
        View close = page.findViewById(R.id.forecast_details_close);
        ImageButton refresh = page.findViewById(
                R.id.forecast_details_refresh);
        View loading = page.findViewById(R.id.forecast_details_loading);
        View refreshContainer = page.findViewById(
                R.id.forecast_details_refresh_container);
        assertNotNull(close);
        assertNotNull(refresh);
        assertNotNull(refresh.getDrawable());
        assertNotNull(loading);
        assertEquals(View.GONE, loading.getVisibility());
        assertTrue(loading.getContentDescription().length() > 0);
        assertSame(refreshContainer, refresh.getParent());
        assertSame(refreshContainer, loading.getParent());
        assertTrue(refreshContainer.getLayoutParams().height
                >= dp(context, 48));
        assertNotNull(page.findViewById(R.id.forecast_details_accuracy_7d));
        assertNotNull(page.findViewById(R.id.forecast_details_accuracy_30d));
        assertNotNull(page.findViewById(R.id.forecast_details_conditional));
        assertTrue(page.findViewById(R.id.forecast_details_factors)
                instanceof LinearLayout);
        assertTrue(page.findViewById(R.id.forecast_details_trajectory)
                instanceof ForecastTrajectoryView);
        assertEquals(View.GONE, page.findViewById(
                R.id.forecast_details_factors_body).getVisibility());
        assertEquals(View.GONE, page.findViewById(
                R.id.forecast_details_model_body).getVisibility());
        assertTrue(page.findViewById(R.id.forecast_details_factors_toggle)
                .getMinimumHeight() >= dp(context, 48));
        assertTrue(page.findViewById(R.id.forecast_details_model_toggle)
                .getMinimumHeight() >= dp(context, 48));
    }

    @Test
    public void forecastTrajectoryDrawsMedianAndUncertaintyFromBackendPoints() {
        Context context = new ContextThemeWrapper(
                RuntimeEnvironment.getApplication(),
                R.style.AppTheme_ClinicalDark);
        long anchor = 1_800_000_000_000L;
        ArrayList<ForecastSnapshot.Point> points = new ArrayList<>();
        points.add(new ForecastSnapshot.Point(anchor, 126f, 116f, 136f));
        points.add(new ForecastSnapshot.Point(anchor + 60L * 60_000L,
                104f, 82f, 129f));
        points.add(new ForecastSnapshot.Point(anchor + 120L * 60_000L,
                91f, 64f, 124f));
        ForecastSnapshot forecast = new ForecastSnapshot("ready", anchor,
                anchor, 126f, 120, "test", .72f, points,
                Collections.emptyList(), "",
                ForecastSnapshot.AlertAssessment.unavailable());
        ForecastTrajectoryView chart = new ForecastTrajectoryView(context);
        chart.setForecast(forecast, 1);
        chart.setContentDescription("Forecast trajectory");
        int width = dp(context, 320);
        int height = dp(context, 196);
        chart.measure(View.MeasureSpec.makeMeasureSpec(width,
                        View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height,
                        View.MeasureSpec.EXACTLY));
        chart.layout(0, 0, width, height);
        Bitmap bitmap = Bitmap.createBitmap(width, height,
                Bitmap.Config.ARGB_8888);
        chart.draw(new Canvas(bitmap));

        assertEquals(3, chart.sourcePointCount());
        assertEquals("Forecast trajectory",
                chart.getContentDescription().toString());
        bitmap.recycle();
    }

    @Test
    public void forecastCrossingCountdownUsesAbsoluteCrossingTime() {
        long now = 1_800_000_000_000L;
        ForecastSnapshot.ThresholdCrossing lowPossible =
                new ForecastSnapshot.ThresholdCrossing("low", "possible",
                        now + 5L * 60_000L, 41, 74f, 72f);
        ForecastSnapshot.ThresholdCrossing highLikely =
                new ForecastSnapshot.ThresholdCrossing("high", "likely",
                        now + 3L * 60_000L, 52, 164f, 166f);
        ForecastSnapshot.AlertAssessment assessment =
                new ForecastSnapshot.AlertAssessment("eligible", true,
                        75.6f, 162f, 4.2f, 9f, Collections.emptyList(),
                        null, null, lowPossible, null, null, highLikely);

        ForecastSnapshot.ThresholdCrossing selected =
                ForecastDetailsPage.earliestFutureCrossing(assessment, now,
                        now + 120L * 60_000L);

        assertSame(highLikely, selected);
        assertEquals(3, ForecastDetailsPage.remainingMinutes(selected, now));
        assertEquals(2, ForecastDetailsPage.remainingMinutes(selected,
                now + 60_001L));
        assertNull(ForecastDetailsPage.earliestFutureCrossing(assessment,
                now, now + 2L * 60_000L));
        assertNull(ForecastDetailsPage.earliestFutureCrossing(assessment,
                now + 6L * 60_000L, now + 120L * 60_000L));
    }

    @Test
    public void trajectorySegmentsEveryClinicalGlucoseZone() {
        assertEquals(ForecastTrajectoryView.ZONE_LOW,
                ForecastTrajectoryView.zoneForMgDl(75.5f));
        assertEquals(ForecastTrajectoryView.ZONE_TARGET,
                ForecastTrajectoryView.zoneForMgDl(75.6f));
        assertEquals(ForecastTrajectoryView.ZONE_TARGET,
                ForecastTrajectoryView.zoneForMgDl(162f));
        assertEquals(ForecastTrajectoryView.ZONE_HIGH,
                ForecastTrajectoryView.zoneForMgDl(162.1f));

        float from = 60f;
        float to = 180f;
        float[] cuts = ForecastTrajectoryView.splitFractions(from, to);
        assertEquals(4, cuts.length);
        assertEquals(0f, cuts[0], 0f);
        assertEquals(1f, cuts[cuts.length - 1], 0f);
        int[] expectedZones = {
                ForecastTrajectoryView.ZONE_LOW,
                ForecastTrajectoryView.ZONE_TARGET,
                ForecastTrajectoryView.ZONE_HIGH
        };
        for (int index = 1; index < cuts.length; index++) {
            float middle = (cuts[index - 1] + cuts[index]) * .5f;
            float value = from + (to - from) * middle;
            assertEquals(expectedZones[index - 1],
                    ForecastTrajectoryView.zoneForMgDl(value));
        }

        assertEquals(2,
                ForecastTrajectoryView.splitFractions(100f, 140f).length);
        assertEquals(4,
                ForecastTrajectoryView.splitFractions(180f, 60f).length);
    }

    @Test
    public void factorMiniChartConsumesAbsoluteBackendPointsAndDraws() {
        Context context = new ContextThemeWrapper(
                RuntimeEnvironment.getApplication(),
                R.style.AppTheme_ClinicalDark);
        long anchor = 1_800_000_000_000L;
        ArrayList<ForecastSnapshot.ActivityPoint> points = new ArrayList<>();
        points.add(new ForecastSnapshot.ActivityPoint(anchor, 0f, 0f, 0f));
        points.add(new ForecastSnapshot.ActivityPoint(anchor + 30L * 60_000L,
                30f, -12f, 1f));
        points.add(new ForecastSnapshot.ActivityPoint(anchor + 120L * 60_000L,
                120f, -4f, .2f));
        ForecastSnapshot.Activity factor = new ForecastSnapshot.Activity(
                "rapid-1", ForecastSnapshot.Activity.KIND_RAPID,
                "NovoRapid", anchor - 20L * 60_000L,
                anchor + 30L * 60_000L, anchor + 180L * 60_000L,
                .8f, .75f, null, 3f, "U", "personalized", .8f,
                points);
        ForecastActivityMiniChart chart =
                new ForecastActivityMiniChart(context);
        chart.setFactor(factor);
        chart.setContentDescription("NovoRapid activity profile");
        int width = dp(context, 320);
        int height = dp(context, 84);
        chart.measure(View.MeasureSpec.makeMeasureSpec(width,
                        View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height,
                        View.MeasureSpec.EXACTLY));
        chart.layout(0, 0, width, height);
        Bitmap bitmap = Bitmap.createBitmap(width, height,
                Bitmap.Config.ARGB_8888);
        chart.draw(new Canvas(bitmap));

        assertEquals(3, chart.sourcePointCount());
        assertEquals(width, chart.getMeasuredWidth());
        assertEquals(height, chart.getMeasuredHeight());
        assertTrue(chart.getContentDescription().length() > 0);
    }

    @Test
    public void everyLocalBleFamilyUsesTheCommonNonblockingLiveHook()
            throws Exception {
        String common = source("SuperGattCallback.java");
        String handler = between(common,
                "protected void handleGlucoseResult",
                "public void searchforDeviceAddress");
        assertTrue(handler.contains(
                "ForecastRepository.enqueueLiveReading(Applic.app"));
        assertTrue(handler.contains(
                "ForecastRepository.canonicalReadingTimestamp"));
        assertTrue(handler.indexOf("enqueueLiveReading")
                < handler.indexOf("dowithglucose"));
        assertFalse(handler.contains("uploadReadings"));
        assertFalse(handler.contains("currentForecast"));
        assertFalse(handler.contains("forecastStatus"));

        String[][] sensorFamilies = {
                {"main", "Libre2GattCallback.java"},
                {"libre3", "Libre3GattCallback.java"},
                {"dex", "DexGattCallback.java"},
                {"dex", "AidexXGattCallback.java"},
                {"dex", "AirGattCallback.java"},
                {"dex", "AccuGattCallback.java"},
                {"mobileSi", "SiGattCallback.java"},
                {"mobileSi", "Si3GattCallback.java"}
        };
        for (String[] family : sensorFamilies) {
            String implementation = variantSource(family[0], family[1]);
            assertTrue(family[1],
                    implementation.contains("extends SuperGattCallback"));
            assertTrue(family[1],
                    implementation.contains("handleGlucoseResult("));
        }
    }

    @Test
    public void delayedAccuAndLegacySiUseThePersistedNativeTimestamp()
            throws Exception {
        String accu = variantSource("dex", "AccuGattCallback.java");
        assertTrue(accu.contains("long[] persistedTimeMs={timmsec}"));
        assertTrue(accu.contains(
                "accuProcessData(dataptr, value,persistedTimeMs)"));
        assertTrue(accu.contains(
                "handleGlucoseResult(res,persistedTimeMs[0])"));
        String accuNative = cppPathSource("accu", "java.cpp");
        assertTrue(accuNative.contains("*persistedTime=eventTime"));
        assertTrue(accuNative.contains(
                "SetLongArrayRegion(persistedTimeMs,0,1"));

        String si = variantSource("mobileSi", "SiGattCallback.java");
        assertTrue(si.contains("long[] persistedTimeMs={timmsec}"));
        assertTrue(si.contains(
                "SIprocessData(dataptr, value,persistedTimeMs)"));
        assertTrue(si.contains(
                "handleGlucoseResult(res,persistedTimeMs[0])"));
        String siNative = cppPathSource("sibionics", "process.cpp");
        assertTrue(siNative.contains("*persistedTime=eventTime"));
        String siBridge = cppPathSource("sibionics", "start.cpp");
        assertTrue(siBridge.contains(
                "SetLongArrayRegion(persistedTimeMs,0,1"));
    }

    @Test
    public void failedOrUncommittedLiveRowsRemainPendingForRetry()
            throws Exception {
        String repository = source("ForecastRepository.java");
        String delivery = between(repository, "LiveUpload recordLiveReading",
                "private void refresh");
        String notCommitted = between(delivery,
                "ForecastReading reading = nearestNativeReading",
                "if (generation != configurationGeneration)");
        assertTrue(notCommitted.contains("if (reading == null)"));
        assertTrue(notCommitted.contains("return null"));
        String networkFailure = between(delivery,
                "api.uploadReadings(Collections.singletonList(reading))",
                "return new LiveUpload");
        assertTrue(networkFailure.contains("catch (Exception error)"));
        assertTrue(networkFailure.contains("return null"));

        String drain = between(repository,
                "private static long drainLiveReadings",
                "private static long nextLiveRetryDelayMs");
        assertTrue(drain.contains(
                "if (uploaded == null) return nextLiveRetryDelayMs()"));
        assertTrue(drain.indexOf("recordLiveReading(measuredAtMs")
                < drain.indexOf(
                        "LIVE_PENDING_MS.compareAndSet(measuredAtMs, 0L)"));
        assertTrue(drain.indexOf("if (uploaded == null)")
                < drain.indexOf("clearPersistedLivePending(measuredAtMs)"));
        assertTrue(repository.contains("restoreLivePending()"));
        assertTrue(repository.contains("LIVE_RETRY_MAX_MS = 60_000L"));
    }

    @Test
    public void networkReconnectImmediatelyWakesOnlyPendingLiveDelivery()
            throws Exception {
        String applic = source("Applic.java");
        String onAvailable = between(applic,
                "public void onAvailable(@NonNull Network network)",
                "public void onUnavailable");
        assertTrue(onAvailable.contains(
                "ForecastRepository.retryPendingLiveReading(Applic.app)"));

        String repository = source("ForecastRepository.java");
        String reconnect = between(repository,
                "static void retryPendingLiveReading",
                "/** Native stream timestamps have one-second precision");
        assertTrue(reconnect.contains("LIVE_PENDING_MS.get() <= 0L"));
        assertTrue(reconnect.contains("LIVE_PENDING_TIMESTAMP_MS"));
        assertTrue(reconnect.contains("return;"));
        assertTrue(reconnect.contains("LIVE_RETRY_ATTEMPT.set(0)"));
        assertTrue(reconnect.contains("restoreLivePending()"));
        assertTrue(reconnect.contains("scheduleLiveDrain(application, 0L)"));
        assertFalse(reconnect.contains("uploadReadings"));
        assertFalse(reconnect.contains("backendUrl"));
        assertFalse(reconnect.contains("backendToken"));
    }

    @Test
    public void forecastTransportUsesOnlyConfiguredBackendAndPreviewNeverUploads()
            throws Exception {
        String client = source("ForecastApiClient.java");
        String repository = source("ForecastRepository.java");
        String intake = source("IntakeRepository.java");
        String applic = source("Applic.java");
        String natives = source("Natives.java");
        String nativeBridge = cppSource("javacurve.cpp");

        assertTrue(client.contains("/v1/glucose/readings"));
        assertTrue(client.contains("/v1/forecast/current"));
        assertTrue(client.contains("/v1/forecast/status"));
        assertTrue(client.contains("backfill_complete"));
        assertTrue(client.contains("Boolean backfillComplete"));
        assertTrue(client.contains("unsupportedReadingUtcOffset"));
        assertTrue(client.contains("reading.toJson(includeReadingUtcOffsets)"));
        assertTrue(client.contains("Authorization\", \"Bearer \" + token"));
        assertFalse(client.toLowerCase().contains("openrouter"));
        assertTrue(intake.contains("static final class BackendIdentity"));
        assertTrue(intake.contains(
                "synchronized BackendIdentity backendIdentity()"));
        assertTrue(intake.contains(
                "synchronized boolean runIfCurrentBackend"));
        String atomicRegistration = between(intake,
                "synchronized BackendIdentity registerConfigurationListener",
                "/** Runs an acknowledgement");
        assertTrue(atomicRegistration.contains(
                "configurationListeners.addIfAbsent(listener)"));
        assertTrue(atomicRegistration.indexOf(
                "configurationListeners.addIfAbsent(listener)")
                < atomicRegistration.indexOf("return backendIdentity()"));
        assertTrue(repository.contains(
                ".registerConfigurationListener(configurationListener)"));
        assertFalse(repository.contains(
                "addConfigurationListener(configurationListener)"));
        assertTrue(intake.contains(
                "public synchronized boolean configure"));
        assertTrue(repository.contains("client(identity)"));
        assertFalse(repository.contains(
                "new ForecastApiClient(intakeRepository.backendUrl()"));
        assertTrue(repository.contains("Natives.forecastReadings"));
        assertTrue(repository.contains("Natives.setForecast"));
        assertTrue(repository.contains(
                "Natives.setForecastActivitiesRangedSampled"));
        assertTrue(natives.contains(
                "native void setForecastActivitiesRangedSampled"));
        assertTrue(nativeBridge.contains(
                "setForecastActivitiesRangedSampled)(JNIEnv*"));
        assertTrue(repository.contains("HISTORY_CURSOR_PREFIX"));
        assertTrue(repository.contains("historyCursor(generation, identity)"));
        assertTrue(repository.contains("storeHistoryCursor(generation"));
        assertTrue(repository.contains("MessageDigest.getInstance(\"SHA-256\")"));
        assertTrue(repository.contains("remote.readingCount == 0L"));
        assertTrue(repository.contains("initialRemote.serverInstanceId"));
        assertTrue(repository.contains("SERVER_INSTANCE_PREFIX"));
        assertTrue(repository.contains(
                "clearHistoryCursor(generation, identity)"));
        String emptyNative = between(repository,
                "if (raw == null || raw.length < 3)", "long cutoffMs");
        assertFalse(emptyNative.contains("storeHistoryCursor"));
        assertFalse(emptyNative.contains("uploadReadings"));
        String liveSync = between(repository, "LiveUpload recordLiveReading",
                "private void refresh");
        assertFalse(liveSync.contains("storeHistoryCursor"));
        assertTrue(liveSync.contains("nearestNativeReading(measuredAtMs)"));
        assertTrue(liveSync.contains("LIVE_NATIVE_MATCH_TOLERANCE_MS"));
        assertFalse(liveSync.contains("ForecastReading.live"));
        // Two worn sensors must never stop the live upload (24.12.2026).
        assertFalse(liveSync.contains("activeSensorCount()"));
        assertTrue(liveSync.contains(
                "uploadReadings(Collections.singletonList(reading))"));
        assertFalse(liveSync.contains("uploadReadings(" +
                "Collections.singletonList(reading),"));
        assertTrue(repository.contains("HISTORY_QUERY_SIZE"));
        assertTrue(repository.contains(
                "boolean complete = upload.complete && !truncated"));
        assertTrue(repository.contains("void showDebugPreview"));
        String preview = between(repository, "void showDebugPreview",
                "void restoreGraphProjection");
        assertFalse(preview.contains("uploadReadings"));
        assertFalse(preview.contains("ForecastReading."));
        assertTrue(applic.contains("ForecastRepository.enqueueLiveReading(app"));
        assertTrue(repository.contains(
                "ScheduledExecutorService LIVE_ENTRY_EXECUTOR"));
        assertTrue(repository.contains("LIVE_ENTRY_EXECUTOR.schedule"));
        assertTrue(repository.contains("LIVE_PENDING_TIMESTAMP_MS"));
        assertTrue(repository.contains("restoreLivePending()"));
        assertFalse(repository.contains("LIVE_PENDING_MS.getAndSet"));
        assertTrue(repository.contains("wakeLock.acquire(timeoutMs)"));
        assertTrue(repository.contains(
                "LIVE_HANDOFF_WAKE_LOCK_TIMEOUT_MS = 10_000L"));
        assertFalse(liveSync.contains("executor.execute"));
        assertFalse(liveSync.contains("operationSequence"));
        assertFalse(liveSync.contains("LIVE_HIGH_WATER_MS"));

        String missingNative = between(liveSync,
                "ForecastReading reading = nearestNativeReading",
                "if (generation != configurationGeneration)");
        assertTrue(missingNative.contains("if (reading == null)"));
        assertTrue(missingNative.contains("return null"));
        String uploadAttempt = between(liveSync,
                "api.uploadReadings(Collections.singletonList(reading))",
                "return new LiveUpload");
        assertTrue(uploadAttempt.contains("catch (Exception error)"));
        assertTrue(uploadAttempt.contains("return null"));
        assertTrue(liveSync.contains("return new LiveUpload"));
        String livePostOnly = between(liveSync,
                "LiveUpload recordLiveReading",
                "private void scheduleLiveForecastFetch");
        assertFalse(livePostOnly.contains("fetchAndPublish"));
        String deferredForecast = between(repository,
                "private void scheduleLiveForecastFetch",
                "private static ForecastReading nearestNativeReading");
        assertTrue(deferredForecast.contains(
                "liveForecastExecutor.execute"));
        assertTrue(deferredForecast.contains("fetchAndPublish"));

        String drain = between(repository,
                "private static long drainLiveReadings",
                "private static long nextLiveRetryDelayMs");
        assertFalse(drain.contains("while ("));
        assertTrue(drain.contains("persistLivePending(measuredAtMs)"));
        assertTrue(drain.indexOf("persistLivePending(measuredAtMs)")
                < drain.indexOf("recordLiveReading(measuredAtMs"));
        assertTrue(drain.contains(
                "if (uploaded == null) return nextLiveRetryDelayMs()"));
        assertTrue(drain.contains(
                "LIVE_PENDING_MS.compareAndSet(measuredAtMs, 0L)"));
        assertTrue(drain.indexOf("recordLiveReading(measuredAtMs")
                < drain.indexOf(
                        "LIVE_PENDING_MS.compareAndSet(measuredAtMs, 0L)"));
        assertTrue(drain.indexOf("if (uploaded == null)")
                < drain.indexOf("clearPersistedLivePending(measuredAtMs)"));
        assertTrue(drain.contains("runIfCurrentBackend(identity"));
        assertTrue(drain.indexOf("runIfCurrentBackend(identity")
                < drain.indexOf("clearPersistedLivePending(measuredAtMs)"));
        assertTrue(drain.indexOf("clearPersistedLivePending(measuredAtMs)")
                < drain.indexOf("scheduleLiveForecastFetch(uploaded)"));

        String scheduling = between(repository,
                "private static void scheduleLiveDrain",
                "private static PowerManager.WakeLock acquireLiveWakeLock");
        assertTrue(scheduling.contains("TimeUnit.MILLISECONDS"));
        assertTrue(scheduling.contains("ForecastLiveHandoff"));
        assertTrue(scheduling.contains("LIVE_HANDOFF_WAKE_LOCK_TIMEOUT_MS"));
        assertTrue(scheduling.contains("releaseLiveWakeLock(wakeLock)"));
        assertTrue(scheduling.contains("retryDelayMs"));
        String liveFinally = scheduling.substring(
                scheduling.indexOf("} finally {"));
        assertTrue(liveFinally.indexOf("synchronized (LIVE_SCHEDULE_LOCK)")
                < liveFinally.indexOf("liveDrainRunning = false"));
        assertTrue(liveFinally.indexOf("liveDrainRunning = false")
                < liveFinally.indexOf("scheduleLiveDrain(application"));
        assertTrue(liveFinally.indexOf("scheduleLiveDrain(application")
                < liveFinally.indexOf("releaseLiveWakeLock(wakeLock)"));
        String persistence = between(repository,
                "private boolean persistLivePending", "State snapshot()");
        assertTrue(persistence.contains(".commit()"));
        assertTrue(persistence.contains(
                ".remove(LIVE_PENDING_TIMESTAMP_MS).commit()"));
        String configurationChange = between(repository,
                "private void onBackendConfigurationChanged",
                "/** Keeps the deterministic graph preview");
        assertTrue(configurationChange.contains(
                "configurationGeneration = identity.generation"));
        assertTrue(configurationChange.contains("LIVE_PENDING_MS"));
        assertTrue(configurationChange.contains(
                "scheduleLiveDrain(application, 0L)"));

        assertTrue(repository.contains(
                "AtomicLong forecastPublicationSequence"));
        assertTrue(repository.contains("lastAcceptedForecastAnchorMs"));
        assertTrue(repository.contains("lastAcceptedForecastGeneratedAtMs"));

        String fetch = between(repository, "private void fetchAndPublish",
                "private static ForecastApiClient client");
        assertTrue(fetch.indexOf("acceptForecast(") >= 0);
        assertTrue(fetch.indexOf("publishForecast(") > fetch.indexOf("acceptForecast("));
        assertFalse(fetch.contains("api.forecastStatus()"));
        String accept = between(repository,
                "private AcceptedForecast acceptForecast",
                "static boolean isForecastKeyMonotonic");
        assertTrue(accept.contains("onForecast("));
        assertTrue(accept.contains("onForecastUnavailable()"));
        assertTrue(repository.contains("CurrentForecastGate"));
        assertTrue(repository.contains("markUnresolved(measuredAtMs)"));
        assertFalse(fetch.contains("isCurrentOperation"));
        assertFalse(fetch.contains("operationSequence"));
        assertFalse(fetch.contains("LIVE_HIGH_WATER_MS"));

        String refreshError = between(repository,
                "private void publishRefreshError",
                "private void publishLiveError");
        assertFalse(refreshError.contains("onForecastUnavailable"));
        String liveError = between(repository,
                "private void publishLiveError", "private static String errorMessage");
        assertTrue(liveError.contains("onForecastUnavailable"));
        assertTrue(liveError.contains("forecastPublicationSequence.get()"));

        String doglucose = between(applic, "static void doglucose",
                "static boolean updateDevices");
        assertTrue(doglucose.contains(
                "wakelock.acquire(GLUCOSE_WAKE_LOCK_TIMEOUT_MS)"));
        assertTrue(doglucose.contains("finally"));
        assertTrue(doglucose.contains("wakelock.isHeld()"));
        assertTrue(doglucose.indexOf("finally")
                < doglucose.indexOf("wakelock.release()"));
        assertFalse(doglucose.contains("uploadReadings"));
        assertFalse(doglucose.contains("currentForecast"));
    }

    private static String between(String value, String start, String end) {
        int first = value.indexOf(start);
        int last = value.indexOf(end, first);
        assertTrue(first >= 0 && last > first);
        return value.substring(first, last);
    }

    private static ForecastSnapshot.Activity parseActivity(JSONObject value,
            long anchor) throws Exception {
        ForecastSnapshot parsed = ForecastSnapshot.fromJson(new JSONObject()
                .put("status", "learning")
                .put("generated_at_ms", anchor)
                .put("based_on_reading_at_ms", anchor)
                .put("horizon_minutes", 120)
                .put("confidence", .6)
                .put("activities", new JSONArray().put(value)));
        assertEquals(1, parsed.activities.size());
        return parsed.activities.get(0);
    }

    private static ForecastSnapshot.Activity rangedActivity(String eventId,
            int kind, String label, long start, long onset, long peak,
            long end, float attribution, String actionModel) {
        return new ForecastSnapshot.Activity(eventId, kind, label, start,
                peak, end, .75f, .72f, null, 4f, "U", "personalized",
                .74f, onset, peak - 10L * 60_000L,
                peak + 15L * 60_000L, end - 20L * 60_000L,
                end + 30L * 60_000L, attribution, "medium", actionModel,
                2, Collections.emptyList());
    }

    private static String source(String name) throws Exception {
        Path path = Paths.get("src", "main", "java", "tk", "glucodata",
                name);
        if (!Files.exists(path)) path = Paths.get("Common").resolve(path);
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    private static String variantSource(String variant, String name)
            throws Exception {
        Path path = Paths.get("src", variant, "java", "tk", "glucodata",
                name);
        if (!Files.exists(path)) path = Paths.get("Common").resolve(path);
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    private static String cppSource(String name) throws Exception {
        Path path = Paths.get("src", "main", "cpp", "curve", name);
        if (!Files.exists(path)) path = Paths.get("Common").resolve(path);
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    private static String cppPathSource(String directory, String name)
            throws Exception {
        Path path = Paths.get("src", "main", "cpp", directory, name);
        if (!Files.exists(path)) path = Paths.get("Common").resolve(path);
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    private static int dp(Context context, int value) {
        return Math.round(value
                * context.getResources().getDisplayMetrics().density);
    }
}
