package io.github.jhl.powerkeymuse;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Info screen + double-click-power-key app picker.
 * Selection is saved to SharedPreferences "config" so the hook running in
 * system_server can read it via XSharedPreferences. No permissions, no
 * network: launchable apps are found with queryIntentActivities(LAUNCHER)
 * plus a <queries> declaration, no QUERY_ALL_PACKAGES needed.
 */
public class MainActivity extends Activity {

    static final String PREFS_NAME = "config";
    static final String KEY_DOUBLE_PACKAGE = "double_click_package";
    static final String KEY_DOUBLE_LABEL = "double_click_label";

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

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        float density = getResources().getDisplayMetrics().density;
        int pad = (int) (16 * density);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        TextView text = new TextView(this);
        text.setText("hyperMUSE 2.1\n\n"
                + "长按电源键打开 Muse：\n"
                + "1. LSPosed 启用本模块，作用域只勾选「系统框架」\n"
                + "2. 设置 → 更多设置 → 快捷手势 → 长按电源键 → 唤醒小爱同学\n"
                + "3. 重启手机\n\n"
                + "双击电源键打开所选应用：\n"
                + "1. 在下方列表选择应用\n"
                + "2. 设置 → 快捷手势 → 双击电源键 → 任意功能（如相机）\n"
                + "3. 重启手机后生效\n"
                + "清除选择 = 双击不拦截，恢复系统原功能。");
        text.setTextSize(15);
        root.addView(text);

        Button test = new Button(this);
        test.setText("测试打开 Muse");
        test.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Intent intent = getPackageManager()
                        .getLaunchIntentForPackage("com.facebook.aura");
                if (intent == null) {
                    Toast.makeText(MainActivity.this, "没找到 Muse App",
                            Toast.LENGTH_SHORT).show();
                } else {
                    startActivity(intent);
                }
            }
        });
        root.addView(test);

        currentView = new TextView(this);
        currentView.setTextSize(16);
        currentView.setPadding(0, pad, 0, pad / 2);
        root.addView(currentView);

        Button clear = new Button(this);
        clear.setText("清除双击选择（不拦截）");
        clear.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                saveSelection(null, null);
                refreshCurrent();
                Toast.makeText(MainActivity.this,
                        "已清除，双击恢复系统原功能（重启后生效）",
                        Toast.LENGTH_SHORT).show();
            }
        });
        root.addView(clear);

        EditText search = new EditText(this);
        search.setHint("搜索应用名称或包名");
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
                saveSelection(entry.pkg, entry.label);
                refreshCurrent();
                Toast.makeText(MainActivity.this,
                        "双击电源键将打开：" + entry.label + "（重启后生效）",
                        Toast.LENGTH_SHORT).show();
            }
        });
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

    private void saveSelection(String pkg, String label) {
        SharedPreferences.Editor editor = prefs().edit();
        if (pkg == null) {
            editor.remove(KEY_DOUBLE_PACKAGE);
            editor.remove(KEY_DOUBLE_LABEL);
        } else {
            editor.putString(KEY_DOUBLE_PACKAGE, pkg);
            editor.putString(KEY_DOUBLE_LABEL, label);
        }
        editor.commit();
        makePrefsReadable();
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
        String pkg = prefs().getString(KEY_DOUBLE_PACKAGE, null);
        String label = prefs().getString(KEY_DOUBLE_LABEL, null);
        if (pkg == null || pkg.isEmpty()) {
            currentView.setText("当前双击选择：未选择（不拦截）");
        } else {
            currentView.setText("当前双击选择："
                    + (label != null ? label : pkg) + "\n" + pkg);
        }
        currentView.setGravity(Gravity.START);
    }
}
