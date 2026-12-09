package tk.glucodata;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class SmoothedGlucoseTest {
    private static final long MINUTE = 60_000L;
    private static final float LOW = 70f;
    private static final float HIGH = 250f;

    private static long[] minutes(int count) {
        long[] times = new long[count];
        for (int i = 0; i < count; i++) times[i] = i * MINUTE;
        return times;
    }

    private static int alarm(SmoothedGlucose.Current current, int nativeCode) {
        return SmoothedGlucose.alarmCode(nativeCode, current.shownMgDl,
                true, LOW, true, HIGH);
    }

    @Test public void aSpikeToTheSensorMaximumRaisesNoHighAlarm() {
        float[] values = {180, 181, 179, 180, 182, 180, 181, 180, 540};
        SmoothedGlucose.Current current =
                SmoothedGlucose.compute(minutes(values.length), values);
        assertNotNull(current);
        assertTrue(current.shownMgDl < 200f);
        // Native saw 540 mg/dL and reported "highest" (code 4).
        assertEquals(0, alarm(current, 4));
    }

    @Test public void aSingleLowSpikeRaisesNoLowAlarm() {
        float[] values = {120, 121, 119, 120, 122, 120, 121, 120, 40};
        SmoothedGlucose.Current current =
                SmoothedGlucose.compute(minutes(values.length), values);
        assertEquals(0, alarm(current, 7));
    }

    @Test public void sustainedLowRaisesTheLowAlarm() {
        float[] values = {64, 63, 65, 62, 64, 63, 62, 61};
        SmoothedGlucose.Current current =
                SmoothedGlucose.compute(minutes(values.length), values);
        assertEquals(7, alarm(current, 7));
    }

    @Test public void alarmsFollowOnlyTheSmoothedValue() {
        // Raw dips under the threshold while the smoothed curve stays above.
        float[] values = {80, 79, 81, 80, 78, 79, 80, 66};
        SmoothedGlucose.Current current =
                SmoothedGlucose.compute(minutes(values.length), values);
        assertTrue(current.shownMgDl > LOW);
        assertEquals(0, alarm(current, 7));
    }

    @Test public void sustainedHighKeepsTheHighAlarm() {
        float[] values = {260, 262, 261, 263, 262, 264, 263, 265};
        SmoothedGlucose.Current current =
                SmoothedGlucose.compute(minutes(values.length), values);
        assertEquals(6, alarm(current, 6));
    }

    @Test public void otherAlarmCodesAndDisabledAlarmsPassThrough() {
        assertEquals(3, SmoothedGlucose.alarmCode(3, 40f, true, LOW,
                true, HIGH));
        assertEquals(0, SmoothedGlucose.alarmCode(7, 40f, false, LOW,
                false, HIGH));
    }

    @Test public void tooLittleHistoryLeavesTheRawValue() {
        assertNull(SmoothedGlucose.compute(minutes(2), new float[] {100, 300}));
    }

    @Test public void formatsInTheUserUnit() {
        assertEquals("7.0", SmoothedGlucose.format(126f, 1));
        assertEquals("126", SmoothedGlucose.format(126.2f, 0));
    }
}
