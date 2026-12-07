package app.pixelnav;

import android.app.Activity;
import android.content.ComponentName;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Window;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import rikka.shizuku.Shizuku;

/** Setup and control screen with a prominent on/off switch for Pixel Nav. */
public class MainActivity extends Activity {
    private TextView status;
    private Switch enableSwitch;
    private Switch longPressSwitch;
    private Switch hapticsSwitch;
    private Switch imeSwitch;
    private boolean bindingSwitches;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        super.onCreate(savedInstanceState);

        float d = getResources().getDisplayMetrics().density;
        int pad = Math.round(24 * d);

        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, Math.round(56 * d), pad, Math.round(80 * d));
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets sb = insets.getInsets(android.view.WindowInsets.Type.systemBars());
            root.setPadding(pad + sb.left, pad + sb.top, pad + sb.right, pad + sb.bottom);
            return insets;
        });
        scroll.addView(root);

        TextView title = new TextView(this);
        title.setText("Pixel Nav");
        title.setTextSize(28);
        root.addView(title);

        status = new TextView(this);
        status.setTextSize(15);
        status.setPadding(0, Math.round(16 * d), 0, Math.round(20 * d));
        root.addView(status);

        enableSwitch = makeSwitch("Use Pixel navigation bar", "enabled", true);
        root.addView(enableSwitch);

        longPressSwitch = makeSwitch("Long-press Home for Assistant / Circle to Search", "long_press_home", true);
        root.addView(longPressSwitch);

        hapticsSwitch = makeSwitch("Haptic feedback on button press", "haptics", true);
        root.addView(hapticsSwitch);

        imeSwitch = makeSwitch("Show keyboard switcher when typing", "ime_switcher", true);
        root.addView(imeSwitch);

        Button shizukuBtn = new Button(this);
        shizukuBtn.setText("Grant Shizuku access");
        shizukuBtn.setOnClickListener(v -> {
            try {
                Shizuku.requestPermission(1);
            } catch (Throwable ignored) {
            }
        });
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        blp.topMargin = Math.round(16 * d);
        root.addView(shizukuBtn, blp);

        Button setupBtn = new Button(this);
        setupBtn.setText("Enable accessibility service via Shizuku");
        setupBtn.setOnClickListener(v -> Shell.background(() -> {
            if (Shell.ready()) {
                String me = getPackageName() + "/" + NavService.class.getName();
                String cur = Shell.exec("settings get secure enabled_accessibility_services");
                cur = cur == null ? "" : cur.trim();
                if (!cur.contains(me)) {
                    String next = cur.isEmpty() || cur.equals("null") ? me : cur + ":" + me;
                    Shell.exec("settings put secure enabled_accessibility_services '" + next + "'");
                }
            }
            runOnUiThread(this::refresh);
            status.postDelayed(this::refresh, 1500);
        }));
        root.addView(setupBtn, blp);

        TextView note = new TextView(this);
        note.setText("Turning the switch off, disabling the accessibility service, or force-stopping Pixel Nav "
                + "immediately restores the ColorOS navigation buttons.");
        note.setTextSize(13);
        note.setAlpha(0.75f);
        note.setPadding(0, Math.round(20 * d), 0, 0);
        root.addView(note);

        setContentView(scroll);

        boolean night = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        if (!night && getWindow().getInsetsController() != null) {
            int light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            getWindow().getInsetsController().setSystemBarsAppearance(light, light);
        }

        if (getIntent() != null && getIntent().getBooleanExtra("test_fullscreen", false)) {
            WindowInsetsController ctrl = getWindow().getInsetsController();
            if (ctrl != null) {
                ctrl.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                ctrl.hide(android.view.WindowInsets.Type.systemBars());
            }
        }
        Shizuku.addRequestPermissionResultListener((code, res) -> runOnUiThread(() -> {
            NavService s = NavService.instance;
            if (s != null) {
                s.applyState();
            }
            refresh();
        }));
    }

    private Switch makeSwitch(String label, String key, boolean def) {
        Switch sw = new Switch(this);
        sw.setText(label);
        sw.setTextSize(16);
        int vp = Math.round(10 * getResources().getDisplayMetrics().density);
        sw.setPadding(0, vp, 0, vp);
        sw.setOnCheckedChangeListener((b, on) -> {
            if (bindingSwitches) {
                return;
            }
            NavService.prefs(this).edit().putBoolean(key, on).apply();
            NavService s = NavService.instance;
            if (s != null) {
                s.applyState();
            } else if ("enabled".equals(key) && !on) {
                Shell.background(() -> Shell.hideSystemNavButtons(false));
            }
            refresh();
        });
        return sw;
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private void refresh() {
        boolean shizukuRunning;
        boolean shizukuGranted = false;
        try {
            shizukuRunning = Shizuku.pingBinder();
            shizukuGranted = shizukuRunning && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            shizukuRunning = false;
        }

        String enabledA11y = Settings.Secure.getString(getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        String me = new ComponentName(this, NavService.class).flattenToString();
        boolean a11yEnabled = enabledA11y != null && enabledA11y.contains(me);
        NavService svc = NavService.instance;

        StringBuilder sb = new StringBuilder();
        sb.append("Shizuku running: ").append(yes(shizukuRunning))
                .append("\nShizuku access: ").append(yes(shizukuGranted))
                .append("\nAccessibility service: ").append(yes(a11yEnabled && svc != null))
                .append("\nColorOS buttons hidden: ").append(yes(Shell.isNavButtonsHidden()));
        if (svc != null) {
            sb.append("\nState: ").append(svc.statusSummary());
        }
        status.setText(sb.toString());

        SharedPreferences p = NavService.prefs(this);
        bindingSwitches = true;
        enableSwitch.setChecked(p.getBoolean("enabled", true));
        longPressSwitch.setChecked(p.getBoolean("long_press_home", true));
        hapticsSwitch.setChecked(p.getBoolean("haptics", true));
        imeSwitch.setChecked(p.getBoolean("ime_switcher", true));
        bindingSwitches = false;
    }

    private static String yes(boolean b) {
        return b ? "yes" : "no";
    }
}
