package tk.glucodata;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;

import java.util.ArrayList;
import java.util.List;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** Two worn sensors must look like one: number, alarms and chart. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, application = Application.class)
public class CurrentSensorTest {
    private static final long MINUTE = 60_000L;
    private static final long NOW = 1_800_000_000_000L;
    private static final long OLD_START = NOW - 14L * 24L * 60L * MINUTE;
    private static final long NEW_START = NOW - 60L * MINUTE;
    private Context context;

    @Before public void setUp() {
        context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences("current_sensor_v1",
                Context.MODE_PRIVATE).edit().clear().commit();
        CurrentSensor.resetForTest();
    }

    @After public void tearDown() {
        CurrentSensor.resetForTest();
    }

    private boolean oldAt(long minutes) {
        return CurrentSensor.accepts(context, "OLD", OLD_START,
                NOW + minutes * MINUTE);
    }

    private boolean newAt(long minutes) {
        return CurrentSensor.accepts(context, "NEW", NEW_START,
                NOW + minutes * MINUTE);
    }

    @Test public void newerSensorSilencesTheOlderOne() {
        assertTrue(oldAt(0));
        assertTrue(newAt(1));
        assertFalse(oldAt(1));
        assertTrue(newAt(2));
        assertFalse(oldAt(17));
    }

    @Test public void olderSensorTakesOverWhenTheNewerFallsSilent() {
        assertTrue(newAt(0));
        assertFalse(oldAt(15));
        assertTrue(oldAt(16));
        assertTrue(oldAt(17));
        assertTrue(newAt(18));
        assertFalse(oldAt(18));
    }

    @Test public void choiceSurvivesARestart() {
        assertTrue(newAt(0));
        CurrentSensor.resetForTest();
        assertFalse(oldAt(1));
    }

    @Test public void singleOrUnknownSensorIsAlwaysUsed() {
        assertTrue(oldAt(0));
        assertTrue(oldAt(1));
        assertTrue(newAt(2));
        assertTrue(CurrentSensor.accepts(context, "OTHER", 0L, NOW));
        assertTrue(CurrentSensor.accepts(context, null, OLD_START, NOW));
    }

    @Test public void chartDrawsOneLineWhileTwoSensorsReport() {
        List<ModernGlucoseChartView.Reading> both = new ArrayList<>();
        for (int minute = 0; minute < 60; minute++) {
            // The new sensor starts at minute 20 and is silent after 39.
            both.add(reading(minute, 50f, 5));
            if (minute >= 20 && minute < 40) {
                both.add(reading(minute, 160f, 6));
            }
        }
        List<ModernGlucoseChartView.Reading> one =
                ModernGlucoseChartView.followNewestSensor(both);
        // Minutes 40-54 stay empty: the newer sensor still owns them.
        assertEquals(20 + 20 + 5, one.size());
        long previous = 0L;
        for (ModernGlucoseChartView.Reading reading : one) {
            assertTrue(reading.atMs > previous);
            previous = reading.atMs;
            long minute = (reading.atMs - NOW) / MINUTE;
            assertEquals(minute >= 20 && minute < 55 ? 6 : 5,
                    reading.seriesId);
        }
    }

    @Test public void chartKeepsASingleSensorUntouched() {
        List<ModernGlucoseChartView.Reading> single = new ArrayList<>();
        single.add(reading(0, 100f, 5));
        single.add(reading(1, 101f, 5));
        assertEquals(single, ModernGlucoseChartView.followNewestSensor(single));
    }

    private static ModernGlucoseChartView.Reading reading(long minute,
            float mgDl, int series) {
        return new ModernGlucoseChartView.Reading(NOW + minute * MINUTE, mgDl,
                0f, ModernGlucoseChartView.SOURCE_STREAM, series);
    }
}
