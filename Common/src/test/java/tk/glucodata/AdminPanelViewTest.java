package tk.glucodata;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.content.res.Configuration;
import android.view.ContextThemeWrapper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, application = Application.class)
public class AdminPanelViewTest {
    private static final long NOW = 1_798_213_500_000L;
    private static final long MINUTE = 60_000L;
    private int unit;

    @Before public void setUp() {
        unit = Applic.unit;
        Applic.unit = 1;
    }

    @After public void tearDown() {
        Applic.unit = unit;
    }

    @Test public void listShowsGlucoseVersionAndContact() throws Exception {
        AdminPanelView view = new AdminPanelView(context(1f));
        List<AdminUser> opened = new ArrayList<>();
        List<AdminUser> users = AdminUser.list(answer());
        view.showUsers(users, 1, NOW, opened::add);
        String text = text(view);
        assertTrue(text, text.contains("Активны за сутки: 1 из 3"));
        assertTrue(text, text.contains("Мама"));
        assertTrue(text, text.contains("6.4 ↗") || text.contains("6,4 ↗"));
        assertTrue(text, text.contains("Версия 929 · обновлено 2 дн. назад"));
        assertTrue(text, text.contains("На связи: 3 мин назад"));
        assertTrue(text, text.contains("user-k3x9p"));
        assertTrue(text, text.contains("Версия неизвестна"));
        assertTrue(text, text.contains("Сахар ещё не приходил"));
        clickable(view.content).get(0).performClick();
        assertEquals("a", opened.get(0).id);
    }

    @Test public void oldGlucoseIsNotPresentedAsCurrent() throws Exception {
        AdminUser old = AdminUser.list(answer()).get(2);
        assertFalse(old.fresh(NOW));
        assertEquals("", old.arrow(NOW));
        assertEquals("Сахар: 20 дн. назад", old.measured(context(1f), NOW));
    }

    @Test public void personPageShowsTheLastDayAndCanBeNamed() throws Exception {
        AdminPanelView view = new AdminPanelView(context(1f));
        JSONObject person = answer().getJSONArray("users").getJSONObject(0);
        person.put("points", new JSONArray("[[" + (NOW - 10 * MINUTE)
                + ",110.4],[" + (NOW - 2 * MINUTE) + ",115.2]]"));
        AdminUser user = new AdminUser(person);
        assertEquals(6, user.readings.length);
        assertEquals(110, user.readings[1]);
        view.showUser(user, NOW);
        assertNotNull(find(view, AlarmJournalChart.class));
        assertNotNull(view.rename);
        assertTrue(text(view).contains("Имя ссылки: mama-k3x9p"));
        // Someone who never sent glucose has a page too, without a chart.
        view.showUser(AdminUser.list(answer()).get(1), NOW);
        assertEquals(null, find(view, AlarmJournalChart.class));
    }

    @Test public void rowsStayReadableAtLargeTextSize() throws Exception {
        for (float scale : new float[] {1f, 2f}) {
            Context context = context(scale);
            AdminPanelView view = new AdminPanelView(context);
            view.showUsers(AdminUser.list(answer()), 1, NOW, user -> {});
            int width = ClinicalUi.dp(context, 360);
            int height = ClinicalUi.dp(context, 760);
            view.measure(View.MeasureSpec.makeMeasureSpec(width,
                    View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(
                    height, View.MeasureSpec.EXACTLY));
            view.layout(0, 0, width, height);
            for (View row : clickable(view.content)) {
                assertTrue(row.getHeight() >= ClinicalUi.dp(context, 48));
                View copy = ((ViewGroup) row).getChildAt(0);
                assertTrue(copy.getWidth() >= ClinicalUi.dp(context, 120));
            }
        }
    }

    static JSONObject answer() throws Exception {
        return new JSONObject().put("now_ms", NOW).put("active", 1).put("users",
                new JSONArray()
                .put(new JSONObject().put("id", "a").put("name", "Мама")
                        .put("link_name", "mama-k3x9p")
                        .put("seen_at_ms", NOW - 3 * MINUTE)
                        .put("version_code", 929)
                        .put("updated_at_ms", NOW - 50 * 60 * MINUTE)
                        .put("reading", new JSONObject()
                                .put("measured_at_ms", NOW - 2 * MINUTE)
                                .put("glucose_mg_dl", 115.2)
                                .put("trend_mg_dl_min", 1.4)))
                .put(new JSONObject("{\"id\":\"b\",\"name\":\"\",\"link_name\":"
                        + "\"user-k3x9p\",\"seen_at_ms\":null,\"version_code\":null,"
                        + "\"updated_at_ms\":null,\"reading\":null}"))
                .put(new JSONObject().put("id", "c").put("link_name", "user-aaaaa")
                        .put("reading", new JSONObject()
                                .put("measured_at_ms", NOW - 20 * 24 * 60 * MINUTE)
                                .put("glucose_mg_dl", 200)
                                .put("trend_mg_dl_min", JSONObject.NULL))));
    }

    static Context context(float scale) {
        Configuration config = new Configuration(RuntimeEnvironment
                .getApplication().getResources().getConfiguration());
        config.fontScale = scale;
        config.setLocale(Locale.forLanguageTag("ru"));
        return new ContextThemeWrapper(RuntimeEnvironment.getApplication()
                .createConfigurationContext(config), R.style.AppTheme_ClinicalDark);
    }

    private static List<View> clickable(ViewGroup group) {
        List<View> found = new ArrayList<>();
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child.hasOnClickListeners()) found.add(child);
            else if (child instanceof ViewGroup) {
                found.addAll(clickable((ViewGroup) child));
            }
        }
        return found;
    }

    private static <T> T find(View view, Class<T> type) {
        if (type.isInstance(view)) return type.cast(view);
        if (view instanceof ViewGroup) {
            for (int i = 0; i < ((ViewGroup) view).getChildCount(); i++) {
                T found = find(((ViewGroup) view).getChildAt(i), type);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static String text(View view) {
        if (view instanceof TextView) return ((TextView) view).getText() + "\n";
        StringBuilder text = new StringBuilder();
        if (view instanceof ViewGroup) {
            for (int i = 0; i < ((ViewGroup) view).getChildCount(); i++) {
                text.append(text(((ViewGroup) view).getChildAt(i)));
            }
        }
        return text.toString();
    }
}
