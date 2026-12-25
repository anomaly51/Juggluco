package tk.glucodata;

import android.app.AlertDialog;
import android.text.InputFilter;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;

import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import org.json.JSONObject;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** The server owner's overview of everyone who uses the app. */
public final class AdminPanel {
    private static final long REFRESH_MS = 60_000L;
    private static final int MAX_NAME = 60;

    private final MainActivity activity;
    private final Runnable dismissed;
    private final AdminPanelView root;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Runnable refresh = this::load;
    /** Empty while the list is shown. */
    private String userId = "";
    /** Answers to a page the user already left are dropped. */
    private int page;
    private int listScroll;
    private boolean closed;

    private AdminPanel(MainActivity activity, Runnable dismissed) {
        this.activity = activity;
        this.dismissed = dismissed;
        root = new AdminPanelView(activity);
    }

    public static void show(MainActivity activity, Runnable dismissed) {
        new AdminPanel(activity, dismissed).open();
    }

    private void open() {
        root.back.setOnClickListener(view -> activity.doonback());
        ViewCompat.setAccessibilityPaneTitle(root,
                activity.getString(R.string.admin_title));
        ViewCompat.setOnApplyWindowInsetsListener(root, (view, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars()
                    | WindowInsetsCompat.Type.displayCutout());
            int gutter = ClinicalUi.readableHorizontalGutter(activity,
                    view.getWidth() - bars.left - bars.right, 16);
            view.setPadding(bars.left + gutter, bars.top, bars.right + gutter,
                    bars.bottom);
            return insets;
        });
        ClinicalUi.reapplyInsetsOnWidthChanges(root);
        activity.addMyContentView(root, new ViewGroup.LayoutParams(-1, -1),
                false);
        MainActivity.setonback(this::close);
        ViewCompat.requestApplyInsets(root);
        activity.themeLightBars();
        load();
    }

    private void openUser(AdminUser user) {
        listScroll = root.scroll.getScrollY();
        go(user.id);
        root.status.setText(user.title(activity));
        root.content.removeAllViews();
        root.scroll.scrollTo(0, 0);
        MainActivity.setonback(() -> {
            if (closed) return;
            go("");
            root.content.removeAllViews();
            root.status.setText(R.string.admin_loading);
        });
    }

    private void go(String id) {
        userId = id;
        page++;
        load();
    }

    private void load() {
        root.removeCallbacks(refresh);
        if (closed) return;
        // Behind another app or with the screen off nobody reads this.
        if (root.isAttachedToWindow()
                && root.getWindowVisibility() != View.VISIBLE) {
            root.postDelayed(refresh, REFRESH_MS);
            return;
        }
        request("GET", userId.isEmpty() ? "/admin/users"
                : "/admin/users/" + userId, null);
    }

    private void request(String method, String path, JSONObject body) {
        if (closed) return;
        final int asked = page;
        worker.execute(() -> {
            JSONObject answer = null;
            try {
                IntakeRepository.BackendIdentity server =
                        IntakeRepository.get(activity).backendIdentity();
                answer = new IntakeApiClient(server.url, server.token)
                        .connectionRequest(method, path, body, null);
            } catch (Exception unavailable) {
                // Never log it: the answer is other people's health data.
            }
            final JSONObject result = answer;
            activity.runOnUiThread(() -> {
                if (closed || asked != page) return;
                present(result);
                root.removeCallbacks(refresh);
                root.postDelayed(refresh, REFRESH_MS);
            });
        });
    }

    private void present(JSONObject answer) {
        if (answer == null) {
            root.status.setText(R.string.admin_failed);
            return;
        }
        long now = answer.optLong("now_ms", System.currentTimeMillis());
        if (userId.isEmpty()) {
            boolean returning = root.content.getChildCount() == 0;
            List<AdminUser> users = AdminUser.list(answer);
            root.showUsers(users, answer.optInt("active"), now, this::openUser);
            if (returning) root.post(() -> root.scroll.scrollTo(0, listScroll));
            return;
        }
        AdminUser user = new AdminUser(answer);
        root.showUser(user, now);
        root.rename.setOnClickListener(view -> rename(user));
    }

    private void rename(AdminUser user) {
        EditText input = new EditText(activity);
        input.setSingleLine(true);
        input.setHint(user.linkName);
        input.setFilters(new InputFilter[] {
                new InputFilter.LengthFilter(MAX_NAME)});
        input.setText(user.name);
        input.setSelection(input.length());
        new AlertDialog.Builder(activity).setTitle(R.string.admin_rename)
                .setMessage(R.string.admin_rename_help).setView(input)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    try {
                        request("POST", "/admin/users/" + user.id + "/name",
                                new JSONObject().put("name",
                                        input.getText().toString().trim()));
                    } catch (org.json.JSONException impossible) {
                        throw new IllegalStateException(impossible);
                    }
                }).show();
    }

    private void close() {
        if (closed) return;
        closed = true;
        worker.shutdown();
        root.removeCallbacks(refresh);
        ViewCompat.setOnApplyWindowInsetsListener(root, null);
        if (root.getParent() instanceof ViewGroup) {
            ((ViewGroup) root.getParent()).removeView(root);
        }
        activity.themeLightBars();
        if (dismissed != null) dismissed.run();
    }
}
