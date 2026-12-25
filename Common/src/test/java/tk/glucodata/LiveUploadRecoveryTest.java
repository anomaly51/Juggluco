package tk.glucodata;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.app.Application;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowSystemClock;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/** Runs the real uploader against a local backend, with the app never opened. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, application = Application.class,
        instrumentedPackages = {"tk.glucodata.Natives"},
        shadows = {LiveUploadRecoveryTest.ShadowNatives.class})
public class LiveUploadRecoveryTest {
    private static final long MINUTE = 60_000L;
    private static final long OLD = 5L;
    private static final long NEW = 6L;
    private static final long WAIT_MS = 15_000L;

    /** Sensor rows [timestampMs, mgDl, rateBits, sensorIndex]. */
    @Implements(value = Natives.class, isInAndroidSdk = false)
    public static class ShadowNatives {
        static final List<long[]> ROWS = new CopyOnWriteArrayList<>();
        static volatile String[] active = {};

        @Implementation
        protected static void __staticInitializer__() {
            // The native library is not available in unit tests.
        }

        @Implementation
        protected static String[] activeSensors() {
            return active;
        }

        @Implementation
        protected static long[] forecastReadings(long afterMs, int limit) {
            List<long[]> unique = new ArrayList<>();
            for (long[] row : sorted(afterMs)) {
                int last = unique.size() - 1;
                if (last >= 0 && unique.get(last)[0] == row[0]) {
                    unique.set(last, row);
                } else {
                    unique.add(row);
                }
            }
            return flat(unique, limit, 3);
        }

        @Implementation
        protected static long[] sensorReadings(long afterMs, int limit) {
            return flat(sorted(afterMs), limit, 4);
        }

        private static List<long[]> sorted(long afterMs) {
            List<long[]> rows = new ArrayList<>();
            for (long[] row : ROWS) if (row[0] > afterMs) rows.add(row);
            rows.sort((a, b) -> a[0] != b[0] ? Long.compare(a[0], b[0])
                    : Long.compare(a[3], b[3]));
            return rows;
        }

        private static long[] flat(List<long[]> rows, int limit, int columns) {
            int count = Math.min(limit, rows.size());
            long[] out = new long[count * columns];
            for (int i = 0; i < count; i++) {
                System.arraycopy(rows.get(i), 0, out, i * columns, columns);
            }
            return out;
        }
    }

    @Test
    public void smoothedCurrentValueIgnoresTheOlderSensor() {
        long now = 1_800_000_000_000L;
        ShadowNatives.ROWS.clear();
        for (int minute = 10; minute >= 0; minute--) {
            long at = now - minute * MINUTE;
            ShadowNatives.ROWS.add(new long[] {at - 20_000L, 50, 0, OLD});
            ShadowNatives.ROWS.add(new long[] {at, 160, 0, NEW});
        }
        assertEquals(160f,
                SmoothedGlucose.forReading(now, Float.NaN).shownMgDl, 0.5f);
        assertEquals(160f, SmoothedGlucose.forReading(now, 160f).shownMgDl,
                0.5f);
    }

    /** Minimal HTTP backend that stores readings by timestamp. */
    private static final class Backend implements AutoCloseable {
        final ServerSocket socket;
        final Map<Long, Integer> stored = new ConcurrentHashMap<>();
        volatile boolean available = true;
        volatile int refused;
        volatile long answerDelayMs;
        volatile boolean waiting;

        Backend() throws IOException {
            socket = new ServerSocket(0, 50,
                    InetAddress.getByName("127.0.0.1"));
            Thread thread = new Thread(this::serve, "test-backend");
            thread.setDaemon(true);
            thread.start();
        }

        String url(String path) {
            return "http://127.0.0.1:" + socket.getLocalPort() + "/" + path;
        }

        private void serve() {
            while (!socket.isClosed()) {
                try (Socket client = socket.accept()) {
                    answer(client);
                } catch (Exception ignored) {
                    // The uploader sees a broken connection and retries.
                }
            }
        }

        private void answer(Socket client) throws Exception {
            InputStream input = client.getInputStream();
            ByteArrayOutputStream head = new ByteArrayOutputStream();
            while (!head.toString("ISO-8859-1").endsWith("\r\n\r\n")) {
                int next = input.read();
                if (next < 0) return;
                head.write(next);
            }
            String header = head.toString("ISO-8859-1");
            int length = 0;
            for (String line : header.split("\r\n")) {
                if (line.toLowerCase().startsWith("content-length:")) {
                    length = Integer.parseInt(line.substring(15).trim());
                }
            }
            byte[] body = new byte[length];
            for (int read = 0; read < length; ) {
                int count = input.read(body, read, length - read);
                if (count < 0) return;
                read += count;
            }
            String status = "200 OK";
            String reply = "{\"reading_count\":1}";
            if (!available) {
                refused++;
                status = "503 Service Unavailable";
                reply = "{}";
            } else if (header.startsWith("POST ")) {
                JSONArray readings = new JSONObject(new String(body,
                        StandardCharsets.UTF_8)).getJSONArray("readings");
                for (int i = 0; i < readings.length(); i++) {
                    JSONObject reading = readings.getJSONObject(i);
                    stored.put(reading.getLong("measured_at_ms"),
                            (int) reading.getDouble("glucose_mg_dl"));
                }
            }
            if (answerDelayMs > 0L) {
                waiting = true;
                Thread.sleep(answerDelayMs);
                waiting = false;
            }
            byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
            client.getOutputStream().write(("HTTP/1.1 " + status
                    + "\r\nContent-Type: application/json\r\nContent-Length: "
                    + bytes.length + "\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            client.getOutputStream().write(bytes);
            client.getOutputStream().flush();
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    private interface Condition {
        boolean holds();
    }

    private static boolean eventually(Condition condition)
            throws InterruptedException {
        long end = System.nanoTime() + WAIT_MS * 1_000_000L;
        while (System.nanoTime() < end) {
            if (condition.holds()) return true;
            Thread.sleep(20L);
        }
        return condition.holds();
    }

    private static int started;

    private Application application;
    private Backend backend;

    @Before
    public void setUp() throws Exception {
        application = RuntimeEnvironment.getApplication();
        ShadowNatives.ROWS.clear();
        ShadowNatives.active = new String[0];
        // The clock restarts for every test but the uploader's statics do not:
        // start each test later than the pause left by the previous one.
        ShadowSystemClock.advanceBy(Duration.ofMinutes(30L * ++started));
        backend = new Backend();
    }

    @After
    public void tearDown() throws Exception {
        backend.close();
    }

    private void use(String path) {
        ForecastRepository.get(application);
        assertTrue(IntakeRepository.get(application).configure(
                backend.url(path), "test-" + path));
    }

    private static long now() {
        return ForecastRepository.canonicalReadingTimestamp(
                System.currentTimeMillis());
    }

    @Test
    public void twoWornSensorsKeepUploadingTheNewOneAndFillTheGap()
            throws Exception {
        use("overlap");
        long now = now();
        for (int i = 0; i < 180; i++) {
            ShadowNatives.ROWS.add(new long[] {now - i * MINUTE, 150, 0, NEW});
            ShadowNatives.ROWS.add(new long[] {
                    now - i * MINUTE - (i % 2) * 7_000L, 50, 0, OLD});
        }
        ShadowNatives.active = new String[] {"NEW", "OLD"};

        ForecastRepository.enqueueLiveReading(application, now);

        assertTrue("live reading must reach the backend",
                eventually(() -> backend.stored.containsKey(now)));
        // Overlap keeps the last six minutes to the live path.
        assertTrue("missed history must follow without opening the app",
                eventually(() -> backend.stored.size() >= 173));
        // The old sensor is only used before the new one's first reading.
        long firstNew = now - 179 * MINUTE;
        backend.stored.forEach((at, mgDl) -> assertEquals(
                at < firstNew ? 50 : 150, (int) mgDl));
    }

    @Test
    public void newSensorsReadingIsNotDelayedByTheOldSensorsEarlierCallback()
            throws Exception {
        use("same-second");
        long now = now();
        for (int i = 1; i < 20; i++) {
            ShadowNatives.ROWS.add(new long[] {now - i * MINUTE, 150, 0, NEW});
        }
        ShadowNatives.ROWS.add(new long[] {now, 50, 0, OLD});
        ShadowNatives.active = new String[] {"NEW", "OLD"};

        // Both sensors report in one second; the old one's callback is first
        // and the new row lands while that callback is being handled.
        ForecastRepository.enqueueLiveReading(application, now);
        Thread.sleep(300L);
        ShadowNatives.ROWS.add(new long[] {now, 150, 0, NEW});

        assertTrue("the new sensor's row must not wait for the next minute",
                eventually(() -> backend.stored.containsKey(now)));
        assertEquals(150, (int) backend.stored.get(now));
    }

    /** Trend readings ending now, 1 mg/dL per minute, 150 at the end. */
    private static void rising(long now) {
        for (int i = 0; i < 30; i++) {
            ShadowNatives.ROWS.add(new long[] {
                    now - i * MINUTE, 150 - i, 0, NEW});
        }
        ShadowNatives.active = new String[] {"NEW"};
    }

    private ForecastSnapshot shownFrom(long anchorMs)
            throws InterruptedException {
        ForecastRepository repository = ForecastRepository.get(application);
        assertTrue("the line must start at the newest reading",
                eventually(() -> {
                    ShadowLooper.idleMainLooper();
                    return repository.snapshot().forecast.basedOnReadingAtMs
                            == anchorMs;
                }));
        return repository.snapshot().forecast;
    }

    @Test
    public void everyReadingMovesTheForecastEvenWithoutTheServer()
            throws Exception {
        use("offline-line");
        backend.available = false;
        long now = now();
        rising(now - MINUTE);

        ForecastRepository.enqueueLiveReading(application, now - MINUTE);
        ForecastSnapshot first = shownFrom(now - MINUTE);
        assertTrue(first.isGraphUsable(System.currentTimeMillis()));
        assertEquals(150f, first.basedOnGlucoseMgDl, 0f);

        ShadowNatives.ROWS.add(new long[] {now, 154, 0, NEW});
        ForecastRepository.enqueueLiveReading(application, now);
        ForecastSnapshot second = shownFrom(now);
        assertEquals(154f, second.basedOnGlucoseMgDl, 0f);

        // The failing upload may report an error but never takes the line.
        assertTrue(eventually(() -> backend.refused >= 2));
        ShadowLooper.idleMainLooper();
        assertEquals(now, ForecastRepository.get(application).snapshot()
                .forecast.basedOnReadingAtMs);
        assertEquals(0, backend.stored.size());
        backend.available = true;
        assertTrue(eventually(() -> backend.stored.containsKey(now)));
    }

    @Test
    public void unansweredUploadDoesNotDelayTheForecast() throws Exception {
        use("hanging");
        backend.answerDelayMs = 4_000L;
        long now = now();
        rising(now - MINUTE);
        ForecastRepository.enqueueLiveReading(application, now - MINUTE);
        assertTrue(eventually(() -> backend.waiting));

        ShadowNatives.ROWS.add(new long[] {now, 154, 0, NEW});
        long asked = System.nanoTime();
        ForecastRepository.enqueueLiveReading(application, now);
        shownFrom(now);
        assertTrue("took " + (System.nanoTime() - asked) / 1_000_000L + " ms",
                backend.waiting);
        backend.answerDelayMs = 0L;
        assertTrue(eventually(() -> backend.stored.containsKey(now)));
    }

    @Test
    public void uploadResumesByItselfAfterAnOutageAndFillsTheGap()
            throws Exception {
        use("outage");
        backend.available = false;
        long now = now();
        for (int i = 0; i < 120; i++) {
            ShadowNatives.ROWS.add(new long[] {now - i * MINUTE, 110, 0, NEW});
        }
        ShadowNatives.active = new String[] {"NEW"};

        ForecastRepository.enqueueLiveReading(application, now);
        assertTrue(eventually(() -> backend.refused >= 2));
        assertEquals(0, backend.stored.size());

        // Nothing but the uploader's own retry happens after this line.
        backend.available = true;
        assertTrue("the pending reading must be retried",
                eventually(() -> backend.stored.containsKey(now)));
        assertTrue("readings missed during the outage must follow",
                eventually(() -> backend.stored.size() == 120));
    }
}
