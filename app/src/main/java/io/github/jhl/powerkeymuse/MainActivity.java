package io.github.jhl.powerkeymuse;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.graphics.Color;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Info screen + long-press / double-click power-key app picker.
 * Long-press defaults to Muse (clear = Muse); double-click clear =
 * do not intercept.
 * Selection is saved to SharedPreferences "config" and synced to
 * Settings.System + external file + read-only ContentProvider, because
 * XSharedPreferences was unreadable from system_server on HyperOS 4.
 * Only WRITE_SETTINGS (special access, user-granted), no network:
 * network: launchable apps are found with queryIntentActivities(LAUNCHER)
 * plus a <queries> declaration, no QUERY_ALL_PACKAGES needed.
 */
public class MainActivity extends Activity {

    static final String PREFS_NAME = "config";
    static final String KEY_DOUBLE_PACKAGE = "double_click_package";
    static final String KEY_DOUBLE_LABEL = "double_click_label";
    static final String KEY_DOUBLE_TS = "double_click_ts";
    static final String KEY_LONG_PACKAGE = "long_press_package";
    static final String KEY_LONG_LABEL = "long_press_label";
    static final String KEY_LONG_TS = "long_press_ts";
    /** Settings.System key, value "pkg|timestamp" (empty pkg = cleared). */
    static final String SETTINGS_KEY = "powerkeymuse_double_click";
    static final String EXTERNAL_FILE = "double_click.txt";
    static final String SETTINGS_KEY_LONG = "powerkeymuse_long_press";
    static final String EXTERNAL_FILE_LONG = "long_press.txt";
    static final String MUSE_PACKAGE = "com.facebook.aura";

    private static class AppEntry {
        final String label;
        final String pkg;
        AppEntry(String label, String pkg) {
            this.label = label;
            this.pkg = pkg;
        }
    }

    private final List<AppEntry> allApps = new ArrayList<AppEntry>();
    private final List<AppEntry> shownApps = new ArrayList<AppEntry>();
    private ArrayAdapter<AppEntry> adapter;
    private TextView currentView;
    private TextView longCurrentView;
    private TextView targetView;
    private Button setLongBtn;
    private Button setDoubleBtn;
    /** true = list taps set long-press, false = set double-click. */
    private boolean editingLongPress = true;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        float density = getResources().getDisplayMetrics().density;
        int pad = (int) (16 * density);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad / 2, pad, pad / 2);

        // Compact header: instructions collapsed by default so the app
        // list always gets the remaining screen height (2.4 bug: fixed
        // controls filled the screen, ListView got 0 height, page did
        // not scroll and the list was unreachable).
        final TextView text = new TextView(this);
        text.setText("1. LSPosed 启用本模块，作用域只勾选「系统框架」\n"
                + "2. 设置 → 快捷手势 → 长按电源键 → 唤醒小爱同学；"
                + "双击电源键 → 任意功能（如相机）\n"
                + "3. 点「设置长按」或「设置双击」，在下方列表选应用，重启生效\n"
                + "清除长按 = 恢复 Muse；清除双击 = 不拦截。\n"
                + "选好后授予「修改系统设置」作备用通道，再重启。");
        text.setTextSize(14);
        text.setVisibility(View.GONE);

        Button toggle = new Button(this);
        toggle.setText("hyperMUSE 2.5 · 使用说明（点开）");
        toggle.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean show = text.getVisibility() != View.VISIBLE;
                text.setVisibility(show ? View.VISIBLE : View.GONE);
                ((Button) v).setText(show
                        ? "hyperMUSE 2.5 · 使用说明（点收起）"
                        : "hyperMUSE 2.5 · 使用说明（点开）");
            }
        });
        root.addView(toggle);
        root.addView(text);

        targetView = new TextView(this);
        targetView.setTextSize(17);
        targetView.setPadding(0, pad / 2, 0, pad / 4);
        root.addView(targetView);

        LinearLayout targetRow = new LinearLayout(this);
        targetRow.setOrientation(LinearLayout.HORIZONTAL);
        setLongBtn = new Button(this);
        setLongBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                editingLongPress = true;
                refreshCurrent();
                Toast.makeText(MainActivity.this,
                        "正在设置长按：在下方列表点应用",
                        Toast.LENGTH_SHORT).show();
            }
        });
        targetRow.addView(setLongBtn, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        setDoubleBtn = new Button(this);
        setDoubleBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                editingLongPress = false;
                refreshCurrent();
                Toast.makeText(MainActivity.this,
                        "正在设置双击：在下方列表点应用",
                        Toast.LENGTH_SHORT).show();
            }
        });
        targetRow.addView(setDoubleBtn, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(targetRow);

        longCurrentView = new TextView(this);
        longCurrentView.setTextSize(15);
        longCurrentView.setPadding(0, pad / 4, 0, 0);
        root.addView(longCurrentView);

        currentView = new TextView(this);
        currentView.setTextSize(15);
        currentView.setPadding(0, 0, 0, pad / 4);
        root.addView(currentView);

        LinearLayout clearRow = new LinearLayout(this);
        clearRow.setOrientation(LinearLayout.HORIZONTAL);
        Button clearLong = new Button(this);
        clearLong.setText("清除长按");
        clearLong.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                saveSelection(true, null, null);
                refreshCurrent();
                Toast.makeText(MainActivity.this,
                        "已清除，长按恢复打开 Muse（重启后生效）",
                        Toast.LENGTH_SHORT).show();
            }
        });
        clearRow.addView(clearLong, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button clear = new Button(this);
        clear.setText("清除双击");
        clear.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                saveSelection(false, null, null);
                refreshCurrent();
                Toast.makeText(MainActivity.this,
                        "已清除，双击恢复系统原功能（重启后生效）",
                        Toast.LENGTH_SHORT).show();
            }
        });
        clearRow.addView(clear, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button test = new Button(this);
        test.setText("测试长按应用");
        test.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                String pkg = prefs().getString(KEY_LONG_PACKAGE, null);
                if (pkg == null || pkg.isEmpty()) pkg = MUSE_PACKAGE;
                Intent intent = getPackageManager()
                        .getLaunchIntentForPackage(pkg);
                if (intent == null) {
                    Toast.makeText(MainActivity.this, "没找到所选应用",
                            Toast.LENGTH_SHORT).show();
                } else {
                    startActivity(intent);
                }
            }
        });
        clearRow.addView(test, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(clearRow);

        Button grant = new Button(this);
        grant.setText("授予「修改系统设置」（选择备用通道）");
        grant.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (Settings.System.canWrite(MainActivity.this)) {
                    syncChannels();
                    Toast.makeText(MainActivity.this,
                            "已授予，选择已同步", Toast.LENGTH_SHORT).show();
                } else {
                    try {
                        Intent i = new Intent(
                                Settings.ACTION_MANAGE_WRITE_SETTINGS,
                                Uri.parse("package:" + getPackageName()));
                        startActivity(i);
                    } catch (Throwable t) {
                        Toast.makeText(MainActivity.this,
                                "打不开授权页，请到设置里手动授予",
                                Toast.LENGTH_SHORT).show();
                    }
                }
            }
        });
        root.addView(grant);

        EditText search = new EditText(this);
        search.setHint("搜索应用名称或包名，点下方应用即选定");
        search.setSingleLine(true);
        root.addView(search);

        ListView list = new ListView(this);
        adapter = new ArrayAdapter<AppEntry>(this,
                android.R.layout.simple_list_item_2, android.R.id.text1, shownApps) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                View view = super.getView(position, convertView, parent);
                AppEntry entry = getItem(position);
                TextView title = (TextView) view.findViewById(android.R.id.text1);
                TextView sub = (TextView) view.findViewById(android.R.id.text2);
                if (entry != null) {
                    title.setText(entry.label);
                    sub.setText(entry.pkg);
                }
                return view;
            }
        };
        list.setAdapter(adapter);
        list.setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(android.widget.AdapterView<?> parent, View view,
                                    int position, long id) {
                AppEntry entry = shownApps.get(position);
                saveSelection(editingLongPress, entry.pkg, entry.label);
                refreshCurrent();
                Toast.makeText(MainActivity.this,
                        (editingLongPress ? "长按" : "双击")
                                + "电源键将打开：" + entry.label + "（重启后生效）",
                        Toast.LENGTH_SHORT).show();
            }
        });
        // List takes all remaining height and scrolls itself.
        root.addView(list, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        loadApps();
        filter("");
        refreshCurrent();

        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                filter(s != null ? s.toString() : "");
            }
            @Override public void afterTextChanged(Editable s) { }
        });

        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Re-sync existing selection to all channels (e.g. after update
        // or after returning from the WRITE_SETTINGS grant page), so the
        // user does not have to re-select.
        syncChannels();
        if (currentView != null) refreshCurrent();
    }

    private void loadApps() {
        allApps.clear();
        PackageManager pm = getPackageManager();
        Intent intent = new Intent(Intent.ACTION_MAIN);
        intent.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> infos = pm.queryIntentActivities(intent, 0);
        Set<String> seen = new HashSet<String>();
        for (ResolveInfo info : infos) {
            if (info.activityInfo == null) continue;
            String pkg = info.activityInfo.packageName;
            if (pkg == null || !seen.add(pkg)) continue;
            CharSequence label = info.loadLabel(pm);
            allApps.add(new AppEntry(label != null ? label.toString() : pkg, pkg));
        }
        Collections.sort(allApps, new Comparator<AppEntry>() {
            @Override
            public int compare(AppEntry a, AppEntry b) {
                return a.label.compareToIgnoreCase(b.label);
            }
        });
    }

    private void filter(String query) {
        String q = query.trim().toLowerCase();
        shownApps.clear();
        for (AppEntry entry : allApps) {
            if (q.isEmpty()
                    || entry.label.toLowerCase().contains(q)
                    || entry.pkg.toLowerCase().contains(q)) {
                shownApps.add(entry);
            }
        }
        if (adapter != null) adapter.notifyDataSetChanged();
    }

    private SharedPreferences prefs() {
        // MODE_WORLD_READABLE throws on modern targetSdk; fall back to
        // MODE_PRIVATE and relax file permissions below so that
        // XSharedPreferences in system_server can read the file.
        try {
            return getSharedPreferences(PREFS_NAME, MODE_WORLD_READABLE);
        } catch (Throwable t) {
            return getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        }
    }

    private void saveSelection(boolean longPress, String pkg, String label) {
        String pkgKey = longPress ? KEY_LONG_PACKAGE : KEY_DOUBLE_PACKAGE;
        String labelKey = longPress ? KEY_LONG_LABEL : KEY_DOUBLE_LABEL;
        String tsKey = longPress ? KEY_LONG_TS : KEY_DOUBLE_TS;
        SharedPreferences.Editor editor = prefs().edit();
        if (pkg == null) {
            editor.remove(pkgKey);
            editor.remove(labelKey);
        } else {
            editor.putString(pkgKey, pkg);
            editor.putString(labelKey, label);
        }
        editor.putLong(tsKey, System.currentTimeMillis());
        editor.commit();
        makePrefsReadable();
        syncChannels();
    }

    /**
     * Write the current selection to every channel system_server might
     * read, value "pkg|timestamp" so the hook can pick the freshest.
     * Channels: Settings.System (needs WRITE_SETTINGS grant),
     * external-files-dir file (no permission), ContentProvider +
     * SharedPreferences (already stored). XSharedPreferences alone
     * proved unreadable on HyperOS 4 (2.2 log: selected pkg=null).
     */
    private void syncChannels() {
        syncOne(KEY_DOUBLE_PACKAGE, KEY_DOUBLE_TS, SETTINGS_KEY, EXTERNAL_FILE);
        syncOne(KEY_LONG_PACKAGE, KEY_LONG_TS, SETTINGS_KEY_LONG, EXTERNAL_FILE_LONG);
    }

    private void syncOne(String pkgKey, String tsKey,
                         String settingsKey, String fileName) {
        try {
            String pkg = prefs().getString(pkgKey, "");
            if (pkg == null) pkg = "";
            long ts = prefs().getLong(tsKey, 0L);
            if (ts == 0L && !pkg.isEmpty()) {
                ts = System.currentTimeMillis();
                prefs().edit().putLong(tsKey, ts).commit();
            }
            String value = pkg + "|" + ts;
            if (Settings.System.canWrite(this)) {
                try {
                    Settings.System.putString(
                            getContentResolver(), settingsKey, value);
                } catch (Throwable ignored) {
                }
            }
            try {
                File dir = getExternalFilesDir(null);
                if (dir != null) {
                    if (!dir.exists()) dir.mkdirs();
                    FileOutputStream out = new FileOutputStream(
                            new File(dir, fileName));
                    out.write(value.getBytes("UTF-8"));
                    out.close();
                }
            } catch (Throwable ignored) {
            }
        } catch (Throwable ignored) {
        }
    }

    /** Let the hook (system_server) read the prefs file via XSharedPreferences. */
    private void makePrefsReadable() {
        try {
            File dir = new File(getApplicationInfo().dataDir, "shared_prefs");
            File file = new File(dir, PREFS_NAME + ".xml");
            dir.setReadable(true, false);
            dir.setExecutable(true, false);
            if (file.exists()) {
                file.setReadable(true, false);
            }
        } catch (Throwable ignored) {
        }
    }

    private void refreshCurrent() {
        if (setLongBtn != null && setDoubleBtn != null) {
            setLongBtn.setText(editingLongPress ? "● 设置长按" : "设置长按");
            setDoubleBtn.setText(editingLongPress ? "设置双击" : "● 设置双击");
            setLongBtn.setBackgroundColor(editingLongPress
                    ? Color.rgb(187, 222, 251) : Color.TRANSPARENT);
            setDoubleBtn.setBackgroundColor(editingLongPress
                    ? Color.TRANSPARENT : Color.rgb(187, 222, 251));
        }
        if (targetView != null) {
            targetView.setText(editingLongPress
                    ? "正在设置：长按（点列表中的应用）"
                    : "正在设置：双击（点列表中的应用）");
        }
        if (longCurrentView != null) {
            String pkg = prefs().getString(KEY_LONG_PACKAGE, null);
            String label = prefs().getString(KEY_LONG_LABEL, null);
            if (pkg == null || pkg.isEmpty()) {
                longCurrentView.setText("当前长按选择：Muse（默认）");
            } else {
                longCurrentView.setText("当前长按选择：" + (label != null ? label : pkg));
            }
        }
        if (currentView == null) return;
        String pkg = prefs().getString(KEY_DOUBLE_PACKAGE, null);
        String label = prefs().getString(KEY_DOUBLE_LABEL, null);
        if (pkg == null || pkg.isEmpty()) {
            currentView.setText("当前双击选择：未选择（不拦截）");
        } else {
            currentView.setText("当前双击选择：" + (label != null ? label : pkg));
        }
        currentView.setGravity(Gravity.START);
    }
}
