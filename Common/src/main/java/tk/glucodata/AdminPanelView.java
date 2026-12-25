package tk.glucodata;

import android.content.Context;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.core.content.ContextCompat;

import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;

/** Rendering only: a list of people, or one of them. */
final class AdminPanelView extends LinearLayout {
    private static final float LOW_MG_DL = 70f;
    private static final float HIGH_MG_DL = 180f;

    final Button back;
    final TextView status;
    final LinearLayout content;
    final ScrollView scroll;
    Button rename;

    AdminPanelView(Context context) {
        super(context);
        setOrientation(VERTICAL);
        setBackgroundColor(ClinicalUi.window(context));
        setClickable(true);
        setFocusable(true);
        back = ClinicalUi.button(context,
                context.getString(R.string.settings_back),
                ClinicalUi.ButtonRole.SECONDARY);
        addView(ClinicalUi.header(context,
                context.getString(R.string.admin_title), back));
        status = ClinicalUi.body(context,
                context.getString(R.string.admin_loading));
        status.setPadding(dp(4), dp(8), dp(4), dp(10));
        status.setAccessibilityLiveRegion(
                View.ACCESSIBILITY_LIVE_REGION_POLITE);
        addView(status);
        content = ClinicalUi.verticalContent(context);
        content.setPadding(0, 0, 0, dp(24));
        scroll = ClinicalUi.scrollScreen(context, content);
        addView(scroll, new LayoutParams(-1, 0, 1f));
    }

    void showUsers(List<AdminUser> users, int active, long nowMs,
            Consumer<AdminUser> open) {
        rename = null;
        status.setText(getContext().getString(R.string.admin_active, active,
                users.size()));
        content.removeAllViews();
        LinearLayout card = ClinicalUi.card(getContext());
        for (AdminUser user : users) {
            if (card.getChildCount() > 0) {
                card.addView(ClinicalUi.divider(getContext()));
            }
            View row = row(user, nowMs);
            row.setOnClickListener(view -> open.accept(user));
            card.addView(row);
        }
        content.addView(card);
    }

    private View row(AdminUser user, long nowMs) {
        Context context = getContext();
        LinearLayout row = new LinearLayout(context);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPaddingRelative(dp(14), dp(10), dp(12), dp(10));
        row.setBackground(ClinicalUi.rowSurface(context));
        LinearLayout copy = new LinearLayout(context);
        copy.setOrientation(VERTICAL);
        TextView title = ClinicalUi.body(context, user.title(context));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        title.setTextColor(ClinicalUi.primaryText(context));
        copy.addView(title);
        copy.addView(small(user.version(context, nowMs)));
        copy.addView(small(user.seen(context, nowMs)));
        if (!user.fresh(nowMs)) {
            copy.addView(small(user.measured(context, nowMs)));
        }
        row.addView(copy, new LayoutParams(0, -2, 1f));
        TextView value = ClinicalUi.body(context,
                (user.glucose() + " " + user.arrow(nowMs)).trim());
        value.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        value.setTextColor(color(user, nowMs));
        value.setPaddingRelative(dp(10), 0, 0, 0);
        value.setSingleLine(true);
        row.addView(value);
        return row;
    }

    void showUser(AdminUser user, long nowMs) {
        Context context = getContext();
        status.setText(user.title(context));
        content.removeAllViews();
        TextView value = ClinicalUi.body(context,
                (user.glucose() + " " + user.arrow(nowMs)).trim());
        value.setTextSize(TypedValue.COMPLEX_UNIT_SP, 48);
        value.setTextColor(color(user, nowMs));
        value.setGravity(Gravity.CENTER);
        content.addView(value, new LayoutParams(-1, -2));
        TextView measured = ClinicalUi.body(context,
                (user.hasReading() ? context.getString(Applic.unit == 1
                        ? R.string.mmolL : R.string.mgdL) + " · " : "")
                        + user.measured(context, nowMs));
        measured.setGravity(Gravity.CENTER);
        content.addView(measured, new LayoutParams(-1, -2));
        if (user.readings.length > 0) {
            AlarmJournalChart chart = new AlarmJournalChart(context);
            chart.show(user.readings, Collections.emptyList(),
                    user.readingAtMs - AdminUser.DAY_MS, user.readingAtMs,
                    LOW_MG_DL, HIGH_MG_DL, null);
            chart.setContentDescription(
                    context.getString(R.string.admin_chart));
            content.addView(ClinicalUi.sectionLabel(context,
                    context.getString(R.string.admin_chart)));
            content.addView(ClinicalUi.card(context, chart));
        }
        content.addView(ClinicalUi.sectionLabel(context,
                context.getString(R.string.admin_app)));
        LinearLayout app = ClinicalUi.card(context);
        for (String line : new String[] {user.version(context, nowMs),
                user.seen(context, nowMs), context.getString(
                        R.string.admin_link, user.linkName)}) {
            TextView text = ClinicalUi.body(context, line);
            text.setPaddingRelative(dp(14), dp(6), dp(14), dp(6));
            app.addView(text);
        }
        content.addView(app);
        rename = ClinicalUi.button(context,
                context.getString(R.string.admin_rename),
                ClinicalUi.ButtonRole.SECONDARY);
        LayoutParams params = new LayoutParams(-1, -2);
        params.topMargin = dp(14);
        content.addView(rename, params);
    }

    private TextView small(String text) {
        TextView view = ClinicalUi.body(getContext(), text);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        view.setPadding(0, dp(2), 0, 0);
        return view;
    }

    private int color(AdminUser user, long nowMs) {
        if (!user.fresh(nowMs)) return ClinicalUi.secondaryText(getContext());
        if (user.mgDl < LOW_MG_DL) return ContextCompat.getColor(getContext(),
                R.color.lifeprompt_glucose_low);
        if (user.mgDl > HIGH_MG_DL) return ContextCompat.getColor(getContext(),
                R.color.lifeprompt_glucose_high);
        return ClinicalUi.primaryText(getContext());
    }

    private int dp(float value) {
        return ClinicalUi.dp(getContext(), value);
    }
}
