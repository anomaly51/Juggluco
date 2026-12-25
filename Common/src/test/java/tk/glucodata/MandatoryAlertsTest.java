package tk.glucodata;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;
import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioManager;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/** "Alerts always on" must survive every way of switching alerts off. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, application = Application.class,
        instrumentedPackages = {"tk.glucodata.Natives"},
        shadows = {MandatoryAlertsTest.ShadowNatives.class})
public class MandatoryAlertsTest {
    private static final long MINUTE = 60_000L;
    private Application context;

    @Implements(value = Natives.class, isInAndroidSdk = false)
    public static class ShadowNatives {
        static boolean low;
        static boolean high;
        static boolean loss;

        @Implementation
        protected static void __staticInitializer__() {}

        @Implementation
        protected static boolean hasalarmlow() { return low; }

        @Implementation
        protected static boolean hasalarmhigh() { return high; }

        @Implementation
        protected static boolean hasalarmloss() { return loss; }

        @Implementation
        protected static float alarmlow() { return 4.2f; }

        @Implementation
        protected static float alarmhigh() { return 11f; }

        @Implementation
        protected static int getunit() { return 1; }

        @Implementation
        protected static void setalarms(float lowValue, float highValue,
                boolean lowOn, boolean highOn, boolean available,
                boolean lossOn) {
            low = lowOn;
            high = highOn;
            loss = lossOn;
        }
    }

    @Before public void setUp() {
        context = RuntimeEnvironment.getApplication();
        shadowOf(context).grantPermissions(
                Manifest.permission.POST_NOTIFICATIONS);
        ShadowNatives.low = false;
        ShadowNatives.high = false;
        ShadowNatives.loss = false;
    }

    @Test public void switchedOffAlertsStayOffUnlessTheModeIsChosen() {
        assertFalse(MandatoryAlerts.enabled(context));
        assertEquals(0, MandatoryAlerts.alarmCode(context, 0, 2.8f));
        assertFalse(ShadowNatives.low);
        assertFalse(new PredictiveAlertPreferences(context).snapshot().enabled);
    }

    @Test public void theVeryReadingThatFindsAlertsOffStillAlarms() {
        MandatoryAlerts.setEnabled(context, true);
        assertTrue(ShadowNatives.low && ShadowNatives.high);

        ShadowNatives.low = false;
        assertEquals(7, MandatoryAlerts.alarmCode(context, 0, 2.8f));
        assertTrue(ShadowNatives.low);
        ShadowNatives.high = false;
        assertEquals(6, MandatoryAlerts.alarmCode(context, 0, 15f));
        ShadowNatives.low = false;
        assertEquals(0, MandatoryAlerts.alarmCode(context, 0, 7f));
        // The user's own choice about signal loss is not touched.
        assertFalse(ShadowNatives.loss);
    }

    @Test public void forecastAlertsCannotBeSwitchedOffEither() {
        PredictiveAlertPreferences preferences =
                new PredictiveAlertPreferences(context);
        MandatoryAlerts.setEnabled(context, true);
        preferences.setDirectionEnabled(true, false);
        preferences.setDirectionEnabled(false, false);
        preferences.setEnabled(false);
        PredictiveAlertPreferences.Snapshot forced = preferences.snapshot();
        assertTrue(forced.enabled && forced.lowEnabled && forced.highEnabled);
        assertTrue(PredictiveAlertPreferences.trendAlertsEnabled(context));
        MandatoryAlerts.setEnabled(context, false);
        assertFalse(preferences.snapshot().enabled);
    }

    @Test public void tenMinuteWarningWaitsUntilTenMinutesBefore() {
        long now = System.currentTimeMillis();
        ForecastRiskEvaluator.Policy ten = new ForecastRiskEvaluator.Policy(
                true, true, true, 10, 10,
                ForecastRiskEvaluator.SENSITIVITY_EARLY);
        assertFalse(ForecastRiskEvaluator.evaluate(
                trend(now, true, 15), ten, now).shouldNotify());
        ForecastRiskEvaluator.Decision due = ForecastRiskEvaluator.evaluate(
                trend(now, true, 10), ten, now);
        assertEquals(ForecastRiskEvaluator.Direction.LOW, due.direction);
        assertEquals(10, due.leadMinutes);
        PredictiveAlertPreferences preferences =
                new PredictiveAlertPreferences(context);
        preferences.setLowHorizonMinutes(10);
        assertEquals(10, preferences.snapshot().lowHorizonMinutes);
        assertEquals(15, preferences.snapshot().highHorizonMinutes);
    }

    @Test public void comingHighUsesTheAlarmSoundOnlyInThisMode() {
        long now = System.currentTimeMillis();
        ForecastSnapshot high = trend(now, false, 10);
        ForecastRiskEvaluator.Decision decision =
                ForecastRiskEvaluator.evaluate(high,
                        new ForecastRiskEvaluator.Policy(true, true, true, 10,
                                10, ForecastRiskEvaluator.SENSITIVITY_EARLY),
                        now);
        NotificationManager manager = (NotificationManager)
                context.getSystemService(Context.NOTIFICATION_SERVICE);

        assertTrue(PredictiveAlertNotifier.show(context, decision, high));
        assertFalse(usage(manager) == AudioAttributes.USAGE_ALARM);
        manager.cancelAll();
        MandatoryAlerts.setEnabled(context, true);
        assertTrue(PredictiveAlertNotifier.show(context, decision, high));
        assertEquals(AudioAttributes.USAGE_ALARM, usage(manager));
    }

    @Test public void comingLowBecomesARealAlarmInThisMode() {
        long now = System.currentTimeMillis();
        ForecastSnapshot low = trend(now, true, 10);
        ForecastRiskEvaluator.Decision decision =
                ForecastRiskEvaluator.evaluate(low,
                        new ForecastRiskEvaluator.Policy(true, true, true, 10,
                                10, ForecastRiskEvaluator.SENSITIVITY_EARLY),
                        now);
        MandatoryAlerts.setEnabled(context, true);
        PredictiveAlertNotifier.show(context, decision, low);
        // The silent alarm surface is used; its sound is the alarm player's.
        NotificationManager manager = (NotificationManager)
                context.getSystemService(Context.NOTIFICATION_SERVICE);
        assertEquals(null, manager.getNotificationChannel(
                "glucose_trend15_low"));
        assertNotNull(manager.getNotificationChannel(
                PredictiveAlertNotifier.LOW_CHANNEL_ID));
    }

    @Test public void soundIsRaisedEvenWhenAndroidBlocksTheNotification() {
        AudioManager audio = (AudioManager)
                context.getSystemService(Context.AUDIO_SERVICE);
        audio.setStreamVolume(AudioManager.STREAM_ALARM, 1, 0);
        MandatoryAlerts.makeAudible(context, null);
        assertEquals(audio.getStreamMaxVolume(AudioManager.STREAM_ALARM),
                audio.getStreamVolume(AudioManager.STREAM_ALARM));
    }

    private static int usage(NotificationManager manager) {
        List<Notification> shown = shadowOf(manager).getAllNotifications();
        assertEquals(1, shown.size());
        return manager.getNotificationChannel(shown.get(0).getChannelId())
                .getAudioAttributes().getUsage();
    }

    private static ForecastSnapshot trend(long now, boolean low, int lead) {
        float value = low ? 70f : 170f;
        ForecastSnapshot.ThresholdCrossing crossing =
                new ForecastSnapshot.ThresholdCrossing(low ? "low" : "high",
                        "possible", now + lead * MINUTE, lead, value, value);
        List<ForecastSnapshot.Point> points = new ArrayList<>();
        for (int step = 5; step <= 15; step += 5) {
            points.add(new ForecastSnapshot.Point(now + step * MINUTE, value,
                    value, value));
        }
        return new ForecastSnapshot("ready", now, now, 100f, 15, "trend-15-v1",
                0f, points, Collections.emptyList(), "",
                new ForecastSnapshot.AlertAssessment("shadow", false, 75.6f,
                        162f, 4.2f, 9f,
                        Collections.singletonList("trend_advisory_only"),
                        low ? crossing : null, low ? null : crossing));
    }
}
