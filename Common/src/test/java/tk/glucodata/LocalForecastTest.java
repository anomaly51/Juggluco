package tk.glucodata;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

public class LocalForecastTest {
    private static final long MINUTE = 60_000L;
    private static final long NOW = 1_800_000_000_000L;

    private static List<ForecastReading> readings(int count, int last,
            int perMinute) {
        ArrayList<ForecastReading> readings = new ArrayList<>();
        for (int ago = count - 1; ago >= 0; ago--) {
            readings.add(ForecastReading.historical(NOW - ago * MINUTE,
                    last - ago * perMinute, 0f));
        }
        return readings;
    }

    private static float at(ForecastSnapshot line, int minutes) {
        return line.points.get(minutes / 5 - 1).medianMgDl;
    }

    @Test
    public void startsAtTheNewestReadingFollowsTheDirectionAndStaysLevel() {
        for (int direction : new int[] {1, -1}) {
            ForecastSnapshot line = LocalForecast.from(
                    readings(31, 200, direction), NOW + 5_000L);
            assertTrue(line.isGraphUsable(NOW + 5_000L));
            assertTrue(line.isAlertFresh(NOW + 5_000L));
            assertEquals(NOW, line.basedOnReadingAtMs);
            assertEquals(200f, line.graphPoints().get(0).medianMgDl, 0f);
            // The backend's test_trend_forecast.py checks the same numbers.
            assertEquals(200f + direction * 4.252f, at(line, 5), .01f);
            assertEquals(200f + direction * 9.482f, at(line, 15), .01f);
            assertEquals(200f + direction * 12.970f, at(line, 30), .01f);
            assertEquals(200f + direction * 15f, at(line, 360), .01f);
        }
    }

    @Test
    public void oneOddReadingDoesNotTurnIt() {
        List<ForecastReading> readings = readings(20, 180, 0);
        readings.set(12, ForecastReading.historical(NOW - 7 * MINUTE, 40, 0f));
        assertEquals(180f, at(LocalForecast.from(readings, NOW), 360), .01f);
    }

    @Test
    public void crossingIsOfferedWithinFifteenMinutesOnly() {
        ForecastSnapshot.AlertAssessment rising = LocalForecast.from(
                readings(20, 158, 1), NOW).alertAssessment;
        assertEquals(5, rising.highPossible.leadMinutes);
        assertNull(rising.lowPossible);
        ForecastSnapshot.AlertAssessment falling = LocalForecast.from(
                readings(20, 80, -1), NOW).alertAssessment;
        assertEquals(10, falling.lowPossible.leadMinutes);
        assertNull(LocalForecast.from(readings(20, 150, 1), NOW)
                .alertAssessment.highPossible);
        assertNull(LocalForecast.from(readings(20, 170, 1), NOW)
                .alertAssessment.highPossible);
    }

    @Test
    public void needsFreshReadingsThatShowADirection() {
        assertNull(LocalForecast.from(null, NOW));
        assertNull(LocalForecast.from(new ArrayList<>(), NOW));
        assertNull(LocalForecast.from(readings(5, 150, 1), NOW));
        assertNotNull(LocalForecast.from(readings(20, 150, 1),
                NOW + 6 * MINUTE));
        assertNull(LocalForecast.from(readings(20, 150, 1),
                NOW + 6 * MINUTE + 1L));
    }
}
