package tk.glucodata;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

import android.content.Intent;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Shows whether each glucose alert really rang, on a chart and as a list. */
final class AlarmJournalPage {
    static final long DAY_MS = 24L * 60L * 60_000L;
    private static final int READINGS_PAGE = 4_096;
    private static final int MIN_TOUCH_TARGET_DP = 48;
    private static AlarmJournalPage activePage;

    private final MainActivity activity;
    private final Map<AlarmJournal.Entry, View> rows = new HashMap<>();
    private FrameLayout root;
    private ScrollView scroll;
    private TextView period;
    private Button later;
    private AlarmJournalChart chart;
    private LinearLayout list;
    private List<AlarmJournal.Entry> entries = java.util.Collections.emptyList();
    private int daysBack;
    private long fromMs;
    private long toMs;
    private boolean closed;

    private AlarmJournalPage(MainActivity activity) {
        this.activity = activity;
    }

    static void show(MainActivity activity) {
        if (activity == null || Applic.isWearable) return;
        activePage = new AlarmJournalPage(activity);
        activePage.inflate(true);
    }

    static boolean isShowingFor(MainActivity activity) {
        return activePage != null && activePage.activity == activity
                && !activePage.closed && activePage.root != null
                && activePage.root.getParent() != null;
    }

    static void onHostConfigurationChanged(MainActivity activity) {
        if (!isShowingFor(activity)) return;
        ViewCompat.setOnApplyWindowInsetsListener(activePage.root, null);
        remove(activePage.root);
        activePage.inflate(false);
    }

    private void inflate(boolean registerBack) {
        root = new FrameLayout(activity);
        root.setBackgroundColor(ClinicalUi.window(activity));
        LinearLayout content = ClinicalUi.verticalContent(activity);

        Button close = button(R.string.closename, view -> close(true));
        content.addView(ClinicalUi.header(activity,
                activity.getString(R.string.alarm_journal_title), close));
        content.addView(periodRow());

        chart = new AlarmJournalChart(activity);
        content.addView(ClinicalUi.card(activity, chart));
        TextView legend = ClinicalUi.body(activity,
                activity.getString(R.string.alarm_journal_legend));
        legend.setPadding(ClinicalUi.dp(activity, 4),
                ClinicalUi.dp(activity, 8), ClinicalUi.dp(activity, 4),
                ClinicalUi.dp(activity, 8));
        content.addView(legend);

        list = ClinicalUi.card(activity);
        content.addView(list);

        Button share = button(R.string.alarm_journal_share, view -> share());
        LinearLayout.LayoutParams shareParams = new LinearLayout.LayoutParams(
                MATCH_PARENT, WRAP_CONTENT);
        shareParams.topMargin = ClinicalUi.dp(activity, 12);
        content.addView(share, shareParams);

        scroll = ClinicalUi.scrollScreen(activity, content);
        root.addView(scroll, new FrameLayout.LayoutParams(MATCH_PARENT,
                MATCH_PARENT));
        ViewCompat.setOnApplyWindowInsetsListener(root, (view, insets) -> {
            Insets safe = insets.getInsets(WindowInsetsCompat.Type.systemBars()
                    | WindowInsetsCompat.Type.displayCutout()
                    | WindowInsetsCompat.Type.ime());
            int readableGutter = ClinicalUi.readableHorizontalGutter(activity,
                    Math.max(0, view.getWidth() - safe.left - safe.right), 20);
            content.setPadding(safe.left + readableGutter,
                    safe.top + ClinicalUi.dp(activity, 8),
                    safe.right + readableGutter,
                    safe.bottom + ClinicalUi.dp(activity, 30));
            return insets;
        });
        ClinicalUi.reapplyInsetsOnWidthChanges(root);
        activity.addMyContentView(root,
                new ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT), false);
        if (registerBack) MainActivity.setonback(() -> close(false));
        ViewCompat.requestApplyInsets(root);
        activity.themeLightBars();
        load();
    }

    private View periodRow() {
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        Button earlier = button(R.string.alarm_journal_earlier, view -> {
            daysBack++;
            load();
        });
        earlier.setText("‹");
        later = button(R.string.alarm_journal_later, view -> {
            if (daysBack > 0) daysBack--;
            load();
        });
        later.setText("›");
        period = ClinicalUi.body(activity, "");
        period.setGravity(Gravity.CENTER);
        int width = ClinicalUi.dp(activity, 56);
        row.addView(earlier, new LinearLayout.LayoutParams(width, WRAP_CONTENT));
        row.addView(period, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f));
        row.addView(later, new LinearLayout.LayoutParams(width, WRAP_CONTENT));
        row.setPadding(0, 0, 0, ClinicalUi.dp(activity, 10));
        return row;
    }

    private Button button(int description, View.OnClickListener action) {
        Button button = ClinicalUi.button(activity,
                activity.getString(description),
                ClinicalUi.ButtonRole.SECONDARY);
        button.setContentDescription(activity.getString(description));
        button.setMinimumHeight(ClinicalUi.dp(activity, MIN_TOUCH_TARGET_DP));
        button.setOnClickListener(action);
        return button;
    }

    /** History and file are read off the main thread; the last request wins. */
    private void load() {
        toMs = System.currentTimeMillis() - daysBack * DAY_MS;
        fromMs = toMs - DAY_MS;
        period.setText(activity.getString(R.string.alarm_journal_period,
                AlarmJournalText.moment(fromMs), AlarmJournalText.moment(toMs)));
        later.setEnabled(daysBack > 0);
        final long from = fromMs;
        final long to = toMs;
        new Thread(() -> {
            AlarmJournal.flush();
            List<AlarmJournal.Entry> found = AlarmJournal.read(activity, from,
                    to);
            long[] readings = readings(from, to);
            activity.runOnUiThread(() -> {
                if (!closed && from == fromMs) present(found, readings);
            });
        }, "alarm-journal").start();
    }

    static long[] readings(long fromMs, long toMs) {
        long[] all = new long[0];
        try {
            long after = fromMs - 1L;
            while (after < toMs) {
                UploadReadings.Selection part = UploadReadings.read(after,
                        READINGS_PAGE);
                int start = all.length;
                all = Arrays.copyOf(all, start + part.triples.length);
                System.arraycopy(part.triples, 0, all, start,
                        part.triples.length);
                if (!part.truncated || part.triples.length == 0) break;
                after = all[all.length - 3];
            }
        } catch (Throwable unavailable) {
            Log.stack("AlarmJournalPage", "readings", unavailable);
        }
        return all;
    }

    private void present(List<AlarmJournal.Entry> found, long[] readings) {
        entries = found;
        float low = Float.NaN;
        float high = Float.NaN;
        try {
            float scale = Natives.getunit() == 1 ? 18f : 1f;
            if (Natives.hasalarmlow()) low = Natives.alarmlow() * scale;
            if (Natives.hasalarmhigh()) high = Natives.alarmhigh() * scale;
        } catch (Throwable unavailable) {
            Log.stack("AlarmJournalPage", "limits", unavailable);
        }
        chart.show(readings, found, fromMs, toMs, low, high, this::reveal);
        rows.clear();
        list.removeAllViews();
        String ringingId = AlarmJournal.ringingId();
        // Newest first: the question is usually about the last alert.
        for (int i = found.size() - 1; i >= 0; i--) {
            if (list.getChildCount() > 0) {
                list.addView(ClinicalUi.divider(activity));
            }
            View row = row(found.get(i), ringingId);
            rows.put(found.get(i), row);
            list.addView(row);
        }
        if (found.isEmpty()) {
            TextView empty = ClinicalUi.body(activity,
                    activity.getString(R.string.alarm_journal_empty));
            int padding = ClinicalUi.dp(activity, 16);
            empty.setPadding(padding, padding, padding, padding);
            list.addView(empty);
        }
    }

    private View row(AlarmJournal.Entry entry, String ringingId) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.VERTICAL);
        int side = ClinicalUi.dp(activity, 16);
        int edge = ClinicalUi.dp(activity, 10);
        row.setPadding(side, edge, side, edge);
        boolean app = AlarmJournal.APP.equals(entry.type);
        TextView title = ClinicalUi.body(activity,
                AlarmJournalText.clock(entry.atMs) + "  "
                        + AlarmJournalText.title(activity, entry));
        if (!app) {
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
            title.setTextColor(ContextCompat.getColor(activity,
                    AlarmJournalChart.color(entry)));
        }
        row.addView(title);
        String result = AlarmJournalText.result(activity, entry, ringingId);
        if (!result.isEmpty()) {
            TextView text = ClinicalUi.body(activity, result);
            text.setTextColor(entry.sounded()
                    ? ClinicalUi.primaryText(activity)
                    : ClinicalUi.danger(activity));
            text.setPadding(0, ClinicalUi.dp(activity, 3), 0, 0);
            row.addView(text);
        }
        String details = AlarmJournalText.details(activity, entry);
        if (!details.isEmpty()) {
            TextView text = ClinicalUi.body(activity, details);
            text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            text.setPadding(0, ClinicalUi.dp(activity, 3), 0, 0);
            row.addView(text);
        }
        return row;
    }

    private void reveal(AlarmJournal.Entry entry) {
        View row = rows.get(entry);
        if (row == null) return;
        scroll.smoothScrollTo(0, Math.max(0, list.getTop() + row.getTop()
                - ClinicalUi.dp(activity, 80)));
        row.setBackgroundColor(ContextCompat.getColor(activity,
                R.color.lifeprompt_secondary_container));
        row.postDelayed(() -> row.setBackground(null), 1_500L);
    }

    private void share() {
        Intent text = new Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, AlarmJournalText.share(activity,
                        entries, fromMs, toMs, AlarmJournal.ringingId()));
        activity.startActivity(Intent.createChooser(text,
                activity.getString(R.string.alarm_journal_share)));
    }

    private void close(boolean popBack) {
        if (closed) return;
        closed = true;
        if (activePage == this) activePage = null;
        if (popBack) MainActivity.poponback();
        ViewCompat.setOnApplyWindowInsetsListener(root, null);
        remove(root);
        activity.themeLightBars();
    }

    private static void remove(View view) {
        ViewParent parent = view == null ? null : view.getParent();
        if (parent instanceof ViewGroup) ((ViewGroup) parent).removeView(view);
    }
}
