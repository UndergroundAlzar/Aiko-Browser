package app.aikobrowser;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Named Tab Workspaces & Session Snapshots Vault (persisted in "session_vault.xml").
 * Lets users snapshot all open tabs into named workspaces, restore/append later, or export as Markdown.
 */
public final class SessionVault {
    public static final String PREFS_NAME = "session_vault";
    private static final String KEY_WORKSPACES = "workspaces_json";
    public static final int MAX_WORKSPACES = 24;
    public static final int MAX_TABS_PER_WORKSPACE = 64;
    public static final int MAX_NAME_CHARS = 48;

    public static final class SavedTab {
        public final String url;
        public final String title;
        public SavedTab(String url, String title) {
            this.url = url;
            this.title = (title == null || title.trim().isEmpty()) ? url : title.trim();
        }
    }

    public static final class Workspace {
        public final String id;
        public final String name;
        public final long createdAt;
        public final int activeIndex;
        public final List<SavedTab> tabs;

        public Workspace(String id, String name, long createdAt, int activeIndex, List<SavedTab> tabs) {
            this.id = id;
            this.name = name;
            this.createdAt = createdAt;
            this.tabs = Collections.unmodifiableList(new ArrayList<>(tabs));
            this.activeIndex = this.tabs.isEmpty() ? 0 : Math.max(0, Math.min(activeIndex, this.tabs.size() - 1));
        }
    }

    public interface Host {
        List<SavedTab> captureOpenTabs();
        int currentActiveIndex();
        void restoreWorkspace(Workspace ws, boolean replaceCurrent);
        void copyMarkdown(String markdown);
        void showToast(String msg);
    }

    private final SharedPreferences prefs;
    private final Object lock = new Object();
    private final List<Workspace> workspaces = new ArrayList<>();

    public SessionVault(Context ctx) {
        this(ctx.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE));
    }

    public SessionVault(SharedPreferences prefs) {
        this.prefs = prefs;
        reload();
    }

    public void reload() {
        synchronized (lock) {
            workspaces.clear();
            if (prefs != null) {
                workspaces.addAll(decode(prefs.getString(KEY_WORKSPACES, null)));
            }
        }
    }

    public List<Workspace> list() {
        synchronized (lock) {
            return new ArrayList<>(workspaces);
        }
    }

    /** Saves a new named workspace snapshot; filters to valid HTTP(S) URLs and clamps limits. */
    public Workspace save(String rawName, List<SavedTab> inputTabs, int activeIndex) {
        ArrayList<SavedTab> clean = new ArrayList<>();
        if (inputTabs != null) {
            for (int i = 0; i < inputTabs.size() && clean.size() < MAX_TABS_PER_WORKSPACE; i++) {
                SavedTab t = inputTabs.get(i);
                if (t != null && HttpUrlUtil.isHttp(t.url)) {
                    clean.add(new SavedTab(t.url, t.title));
                }
            }
        }
        if (clean.isEmpty()) return null;
        String name = sanitizeName(rawName);
        if (name.isEmpty()) {
            name = "工作区 " + new SimpleDateFormat("MM-dd HH:mm", Locale.ROOT).format(new Date());
        }
        Workspace ws = new Workspace(
                UUID.randomUUID().toString().replace("-", "").substring(0, 12),
                name, System.currentTimeMillis(), activeIndex, clean);
        synchronized (lock) {
            workspaces.add(0, ws);
            while (workspaces.size() > MAX_WORKSPACES) workspaces.remove(workspaces.size() - 1);
            persistLocked();
        }
        return ws;
    }

    public boolean delete(String id) {
        if (id == null) return false;
        synchronized (lock) {
            for (int i = 0; i < workspaces.size(); i++) {
                if (workspaces.get(i).id.equals(id)) {
                    workspaces.remove(i);
                    persistLocked();
                    return true;
                }
            }
        }
        return false;
    }

    public static String exportWorkspaceMarkdown(Workspace ws) {
        if (ws == null) return "";
        StringBuilder sb = new StringBuilder(128 + ws.tabs.size() * 80);
        sb.append("# ").append(ws.name).append(" (").append(ws.tabs.size()).append(" tabs)\n\n");
        for (int i = 0; i < ws.tabs.size(); i++) {
            SavedTab t = ws.tabs.get(i);
            String safeTitle = t.title.replace("[", "\\[").replace("]", "\\]");
            sb.append("- [").append(safeTitle).append("](").append(t.url).append(")\n");
        }
        return sb.toString();
    }

    private static String sanitizeName(String raw) {
        if (raw == null) return "";
        String s = raw.replace('\n', ' ').replace('\r', ' ').trim();
        return s.length() > MAX_NAME_CHARS ? s.substring(0, MAX_NAME_CHARS) : s;
    }

    private void persistLocked() {
        if (prefs == null) return;
        prefs.edit().putString(KEY_WORKSPACES, encode(workspaces)).apply();
    }

    public static String encode(List<Workspace> list) {
        JSONArray arr = new JSONArray();
        if (list != null) {
            for (int i = 0; i < list.size() && i < MAX_WORKSPACES; i++) {
                Workspace ws = list.get(i);
                try {
                    JSONObject o = new JSONObject();
                    o.put("id", ws.id);
                    o.put("name", ws.name);
                    o.put("createdAt", ws.createdAt);
                    o.put("activeIndex", ws.activeIndex);
                    JSONArray tabsArr = new JSONArray();
                    for (int j = 0; j < ws.tabs.size() && j < MAX_TABS_PER_WORKSPACE; j++) {
                        SavedTab t = ws.tabs.get(j);
                        tabsArr.put(new JSONArray().put(t.url).put(t.title));
                    }
                    o.put("tabs", tabsArr);
                    arr.put(o);
                } catch (JSONException ignored) {}
            }
        }
        return arr.toString();
    }

    public static List<Workspace> decode(String raw) {
        ArrayList<Workspace> out = new ArrayList<>();
        if (raw == null || raw.trim().isEmpty()) return out;
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length() && out.size() < MAX_WORKSPACES; i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String id = o.optString("id", "").trim();
                String name = sanitizeName(o.optString("name", ""));
                if (id.isEmpty() || name.isEmpty()) continue;
                long createdAt = Math.max(0L, o.optLong("createdAt", 0L));
                int activeIdx = o.optInt("activeIndex", 0);
                JSONArray tabsArr = o.optJSONArray("tabs");
                if (tabsArr == null || tabsArr.length() == 0) continue;
                ArrayList<SavedTab> tabs = new ArrayList<>();
                for (int j = 0; j < tabsArr.length() && tabs.size() < MAX_TABS_PER_WORKSPACE; j++) {
                    JSONArray pair = tabsArr.optJSONArray(j);
                    if (pair == null) continue;
                    String url = pair.optString(0, "");
                    if (HttpUrlUtil.isHttp(url)) {
                        tabs.add(new SavedTab(url, pair.optString(1, url)));
                    }
                }
                if (!tabs.isEmpty()) {
                    out.add(new Workspace(id, name, createdAt, activeIdx, tabs));
                }
            }
        } catch (JSONException ignored) {}
        return out;
    }

    public void showSheet(Activity activity, float density, Host host) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = AikoTheme.dp(density, 16);
        root.setPadding(pad, AikoTheme.dp(density, 14), pad, pad);
        root.setBackground(AikoTheme.card(AikoTheme.SURFACE, AikoTheme.STROKE, density, AikoTheme.dp(density, 20)));

        TextView title = new TextView(activity);
        title.setText("🗂️ 会话工作区 · 标签快照保险库");
        title.setTextColor(AikoTheme.TEXT);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        LinearLayout saveRow = new LinearLayout(activity);
        saveRow.setOrientation(LinearLayout.HORIZONTAL);
        saveRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams srlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        srlp.topMargin = AikoTheme.dp(density, 10);
        srlp.bottomMargin = AikoTheme.dp(density, 12);

        EditText nameInput = new EditText(activity);
        nameInput.setHint("输入工作区名称（留空自动命名）");
        nameInput.setHintTextColor(AikoTheme.TEXT_DIM);
        nameInput.setTextColor(AikoTheme.TEXT);
        nameInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        nameInput.setSingleLine(true);
        nameInput.setBackground(AikoTheme.card(AikoTheme.CARD, AikoTheme.STROKE, density, AikoTheme.dp(density, 10)));
        int ip = AikoTheme.dp(density, 10);
        nameInput.setPadding(ip, AikoTheme.dp(density, 8), ip, AikoTheme.dp(density, 8));
        saveRow.addView(nameInput, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView saveBtn = new TextView(activity);
        saveBtn.setText("保存当前标签");
        saveBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        saveBtn.setTypeface(Typeface.DEFAULT_BOLD);
        saveBtn.setTextColor(AikoTheme.Palette.onAccentInk(AikoTheme.ACCENT));
        saveBtn.setBackground(AikoTheme.rounded(AikoTheme.ACCENT, AikoTheme.dp(density, 10)));
        saveBtn.setPadding(AikoTheme.dp(density, 12), AikoTheme.dp(density, 9),
                AikoTheme.dp(density, 12), AikoTheme.dp(density, 9));
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btnLp.leftMargin = AikoTheme.dp(density, 8);
        saveRow.addView(saveBtn, btnLp);
        root.addView(saveRow, srlp);

        ScrollView scroll = new ScrollView(activity);
        LinearLayout listBox = new LinearLayout(activity);
        listBox.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(listBox, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, AikoTheme.dp(density, 300)));

        Runnable[] refresh = new Runnable[1];
        refresh[0] = () -> {
            listBox.removeAllViews();
            List<Workspace> items = list();
            if (items.isEmpty()) {
                TextView empty = new TextView(activity);
                empty.setText("还没有保存的工作区，点击上方「保存当前标签」一键快照");
                empty.setTextColor(AikoTheme.TEXT_DIM);
                empty.setGravity(Gravity.CENTER);
                empty.setPadding(0, AikoTheme.dp(density, 32), 0, AikoTheme.dp(density, 32));
                listBox.addView(empty);
                return;
            }
            for (Workspace ws : items) {
                LinearLayout card = new LinearLayout(activity);
                card.setOrientation(LinearLayout.VERTICAL);
                card.setBackground(AikoTheme.card(AikoTheme.CARD, AikoTheme.STROKE, density, AikoTheme.dp(density, 12)));
                int cp = AikoTheme.dp(density, 12);
                card.setPadding(cp, AikoTheme.dp(density, 10), cp, AikoTheme.dp(density, 10));
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                clp.bottomMargin = AikoTheme.dp(density, 8);

                TextView wsTitle = new TextView(activity);
                wsTitle.setText(ws.name + "  ·  " + ws.tabs.size() + " 个标签");
                wsTitle.setTextColor(AikoTheme.TEXT);
                wsTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                wsTitle.setTypeface(Typeface.DEFAULT_BOLD);
                wsTitle.setSingleLine(true);
                wsTitle.setEllipsize(TextUtils.TruncateAt.END);
                card.addView(wsTitle);

                LinearLayout actions = new LinearLayout(activity);
                actions.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                alp.topMargin = AikoTheme.dp(density, 8);
                actions.addView(chip(activity, density, "追加打开", AikoTheme.ACCENT, true, () -> {
                    dialog.dismiss();
                    host.restoreWorkspace(ws, false);
                }));
                actions.addView(chip(activity, density, "切换工作区", AikoTheme.ACCENT_CYAN, true, () -> {
                    dialog.dismiss();
                    host.restoreWorkspace(ws, true);
                }));
                actions.addView(chip(activity, density, "复制 MD", AikoTheme.PILL, false, () -> {
                    host.copyMarkdown(exportWorkspaceMarkdown(ws));
                }));
                actions.addView(chip(activity, density, "删除", AikoTheme.PILL, false, () -> {
                    delete(ws.id);
                    refresh[0].run();
                }));
                card.addView(actions, alp);
                listBox.addView(card, clp);
            }
        };

        saveBtn.setOnClickListener(v -> {
            List<SavedTab> open = host.captureOpenTabs();
            Workspace saved = save(nameInput.getText().toString(), open, host.currentActiveIndex());
            if (saved == null) {
                host.showToast("当前没有可保存的网页标签");
            } else {
                nameInput.setText("");
                host.showToast("已保存工作区「" + saved.name + "」(" + saved.tabs.size() + " 页)");
                refresh[0].run();
            }
        });
        refresh[0].run();

        dialog.setContentView(root);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawableResource(android.R.color.transparent);
            w.setLayout((int) (activity.getResources().getDisplayMetrics().widthPixels * 0.94f),
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            w.setGravity(Gravity.BOTTOM);
        }
        dialog.show();
    }

    private static TextView chip(Activity a, float d, String label,
                                 int bg, boolean solid, Runnable onClick) {
        TextView tv = new TextView(a);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        tv.setTextColor(solid ? AikoTheme.Palette.onAccentInk(bg) : AikoTheme.TEXT_MUTED);
        tv.setBackground(AikoTheme.rounded(bg, AikoTheme.dp(d, 8)));
        tv.setPadding(AikoTheme.dp(d, 9), AikoTheme.dp(d, 5), AikoTheme.dp(d, 9), AikoTheme.dp(d, 5));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = AikoTheme.dp(d, 6);
        tv.setLayoutParams(lp);
        tv.setOnClickListener(v -> onClick.run());
        return tv;
    }
}
