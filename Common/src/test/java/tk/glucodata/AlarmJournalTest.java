package tk.glucodata;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;
import android.app.NotificationManager;
import android.content.Context;
import android.media.AudioManager;
import android.os.Looper;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;
import java.util.Locale;

/** The journal must say truthfully whether an alert rang and who ended it. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, application = Application.class)
@LooperMode(LooperMode.Mode.PAUSED)
public class AlarmJournalTest {
    private Application context;
    private NotificationManager notifications;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        CriticalAlarmTestMedia.resetAndRegister(context);
        shadowOf(context).grantPermissions(
                Manifest.permission.POST_NOTIFICATIONS);
        notifications = (NotificationManager) context.getSystemService(
                Context.NOTIFICATION_SERVICE);
        shadowOf(notifications).setNotificationsEnabled(true);
        shadowOf(notifications).setNotificationPolicyAccessGranted(true);
        // The first call in a process also records the app start.
        CriticalGlucoseAlarm.ensureChannels(context);
        endAlarms();
        AlarmJournal.flush();
        AlarmJournal.file(context).delete();
        AlarmJournal.resetForTest();
        Applic.unit = 1;
    }

    @After
    public void tearDown() {
        endAlarms();
        AlarmJournal.flush();
        AlarmJournal.file(context).delete();
        AlarmJournal.resetForTest();
        CriticalAlarmTestMedia.reset();
        Applic.unit = 0;
    }

    @Test
    public void ringIsRecordedWithValueVolumeAndTheButtonThatStoppedIt() {
        AudioManager audio = (AudioManager) context.getSystemService(
                Context.AUDIO_SERVICE);
        CriticalGlucoseAlarm.Session session = high(10.2f);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(25));
        assertTrue(CriticalGlucoseAlarm.acknowledge(context, session.token));

        AlarmJournal.Entry entry = only();
        assertEquals(AlarmJournal.RING, entry.type);
        assertEquals("high", entry.kind);
        assertEquals(184f, entry.mgDl, .6f);
        assertEquals(audio.getStreamMaxVolume(AudioManager.STREAM_ALARM),
                entry.maxVolume);
        assertTrue(entry.volume > 0);
        assertEquals(AlarmJournal.BY_SCREEN, entry.by);
        assertEquals(25_000L, entry.endMs - entry.atMs, 500L);
        assertEquals(0, entry.silentChecks);
        String text = AlarmJournalText.result(context, entry, "");
        assertTrue(text, text.contains("25 s"));
        assertTrue(text, text.contains("button on the screen"));
    }

    @Test
    public void everyWayOfStoppingIsToldApart() {
        CriticalGlucoseAlarm.Session first = high(10.2f);
        CriticalGlucoseAlarm.acknowledge(context, first.token,
                AlarmJournal.BY_NOTIFICATION);
        high(10.4f);
        CriticalGlucoseAlarm.resolveActual(context);
        CriticalGlucoseAlarm.Session snoozed = high(10.6f);
        CriticalGlucoseAlarm.snooze(context, snoozed.token, 300_000L);

        List<AlarmJournal.Entry> entries = all();
        assertEquals(3, entries.size());
        assertEquals(AlarmJournal.BY_NOTIFICATION, entries.get(0).by);
        assertEquals(AlarmJournal.BY_RECOVERY, entries.get(1).by);
        assertEquals(AlarmJournal.BY_SNOOZE, entries.get(2).by);
    }

    @Test
    public void newReadingsDuringOneAlarmStayOneEntry() {
        high(10.2f);
        CriticalGlucoseAlarm.showActual(context, 1, 10.9f, "High", true,
                payload(10.9f));
        CriticalGlucoseAlarm.showActual(context, 1, 11.3f, "High", false,
                payload(11.3f));
        assertEquals(1, all().size());
        assertEquals(0L, only().endMs);
    }

    @Test
    public void blockedAlertIsRecordedAsNotRungAndOnlyOnce() {
        shadowOf(notifications).setNotificationsEnabled(false);
        for (int i = 0; i < 3; i++) {
            assertFalse(CriticalGlucoseAlarm.showActual(context, 0, 3.8f,
                    "Low", true, payload(3.8f)));
        }
        AlarmJournal.Entry entry = only();
        assertEquals(AlarmJournal.FAILED, entry.type);
        assertEquals("low", entry.kind);
        assertFalse(entry.sounded());
        assertEquals(AlarmJournal.REASON_NOTIFICATIONS, entry.reason);
    }

    @Test
    public void volumeTurnedDownDuringTheAlarmIsRemembered() {
        CriticalGlucoseAlarm.Session session = high(10.2f);
        int loud = only().volume;
        AudioManager audio = (AudioManager) context.getSystemService(
                Context.AUDIO_SERVICE);
        audio.setStreamVolume(AudioManager.STREAM_ALARM, 1, 0);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(4));
        CriticalGlucoseAlarm.acknowledge(context, session.token);
        AlarmJournal.Entry entry = only();
        assertEquals(loud, entry.volume);
        assertEquals(1, entry.lowestVolume);
    }

    @Test
    public void ringWithoutEndMeansTheAppWasStopped() throws Exception {
        write("{\"at\":1000,\"type\":\"ring\",\"id\":\"a\",\"kind\":\"low\"}\n"
                + "{\"at\":2000,\"type\":\"ring\",\"id\":\"b\",\"ki\n"
                + "{\"at\":3000,\"type\":\"app\",\"version\":926}\n");
        List<AlarmJournal.Entry> entries = AlarmJournal.read(context, 0, 9000);
        assertEquals(2, entries.size());
        assertTrue(AlarmJournalText.result(context, entries.get(0), "")
                .contains("app was stopped"));
        assertTrue(AlarmJournalText.result(context, entries.get(0), "a")
                .contains("Ringing now"));
        assertEquals("App started",
                AlarmJournalText.title(context, entries.get(1)));
    }

    @Test
    public void onlyTheAskedPeriodIsReturnedButItsEndIsKept() throws Exception {
        write("{\"at\":1000,\"type\":\"ring\",\"id\":\"a\",\"kind\":\"low\"}\n"
                + "{\"at\":5000,\"type\":\"ring\",\"id\":\"b\",\"kind\":\"high\"}\n"
                + "{\"at\":9500,\"type\":\"end\",\"id\":\"b\",\"by\":\"screen\","
                + "\"ms\":4500}\n");
        List<AlarmJournal.Entry> entries = AlarmJournal.read(context, 2000, 9000);
        assertEquals(1, entries.size());
        assertEquals(9_500L, entries.get(0).endMs);
    }

    @Test
    @Config(qualifiers = "ru")
    public void sharedTextIsReadable() throws Exception {
        Locale before = Locale.getDefault();
        Locale.setDefault(new Locale("ru"));
        try {
            write("{\"at\":1000,\"type\":\"ring\",\"id\":\"a\",\"kind\":\"high\","
                    + "\"mgdl\":183.6,\"limit\":180,\"volume\":15,"
                    + "\"max_volume\":15,\"tone\":\"soft_pop\","
                    + "\"device\":\"speaker\",\"repeat_minutes\":60}\n"
                    + "{\"at\":2000,\"type\":\"end\",\"id\":\"a\","
                    + "\"by\":\"screen\",\"ms\":146700}\n");
            String text = AlarmJournalText.share(context,
                    AlarmJournal.read(context, 0, 9000), 0, 9000, "");
            assertTrue(text, text.contains("Высокий сахар · 10,2"));
            assertTrue(text, text.contains(
                    "Звонил 2 мин 27 с. Остановлен кнопкой на экране."));
            assertTrue(text, text.contains("громкость 15 из 15 · динамик"));
            assertTrue(text, text.contains("повтор через 60 мин"));
        } finally {
            Locale.setDefault(before);
        }
    }

    private CriticalGlucoseAlarm.Session high(float value) {
        assertTrue(CriticalGlucoseAlarm.showActual(context, 1, value, "High",
                true, payload(value)));
        return CriticalGlucoseAlarm.currentSession(context);
    }

    private static CriticalDisplayPayload payload(float value) {
        long now = System.currentTimeMillis();
        return CriticalDisplayPayload.immediateActual(now,
                Math.round(value * 18f), 0f, now);
    }

    private List<AlarmJournal.Entry> all() {
        AlarmJournal.flush();
        return AlarmJournal.read(context, 0L, Long.MAX_VALUE);
    }

    private AlarmJournal.Entry only() {
        List<AlarmJournal.Entry> entries = all();
        assertEquals(1, entries.size());
        return entries.get(0);
    }

    private void write(String text) throws Exception {
        Files.write(AlarmJournal.file(context).toPath(),
                text.getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    private void endAlarms() {
        CriticalGlucoseAlarm.cancelPredictive(context, true);
        CriticalGlucoseAlarm.cancelPredictive(context, false);
        CriticalGlucoseAlarm.resolveActual(context);
        CriticalGlucoseAlarm.resolveSignalLoss(context);
        context.getSharedPreferences("critical_glucose_alarm_v1",
                Context.MODE_PRIVATE).edit().clear().commit();
    }
}
