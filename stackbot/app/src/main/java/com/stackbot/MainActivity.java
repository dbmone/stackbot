package com.stackbot;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Insets;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.util.TypedValue;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/** Экран настройки: разрешения по шагам, параметры, запуск/остановка. */
public class MainActivity extends Activity {

    private static final int REQ_CAPTURE = 1;
    private static final int REQ_NOTIF = 2;

    private TextView stA11y, stOverlay, stNotif, stRun;
    private EditText latencyEdit, scaleEdit;
    private CheckBox autoBox;

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private TextView text(LinearLayout root, String s, float sp, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        if (bold) t.setTypeface(t.getTypeface(), android.graphics.Typeface.BOLD);
        t.setPadding(0, dp(6), 0, dp(2));
        root.addView(t);
        return t;
    }

    private Button button(LinearLayout root, String s, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        root.addView(b);
        return b;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root);
        setContentView(scroll);
        // Android 15+ рисует под системными панелями — добавим отступы
        if (Build.VERSION.SDK_INT >= 30) {
            scroll.setOnApplyWindowInsetsListener((v, insets) -> {
                Insets i = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                v.setPadding(i.left, i.top, i.right, i.bottom);
                return insets;
            });
        }

        text(root, "StackBot — автотап для башни из коробок", 20, true);
        text(root, "Бот смотрит на экран и сам тапает, когда коробка встаёт ровно над башней. "
                + "Нужны 3 разрешения (один раз):", 14, false);

        text(root, "Шаг 1. Спецвозможность (чтобы бот мог тапать)", 16, true);
        stA11y = text(root, "", 14, false);
        button(root, "Открыть «Специальные возможности»", v ->
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        text(root, "Там: Установленные приложения → StackBot → включить. "
                + "Если переключатель серый и пишет «Ограниченная настройка» — нажмите кнопку ниже, "
                + "в настройках приложения откройте ⋮ (вверху справа) → «Разрешить ограниченные настройки», "
                + "и вернитесь включить спецвозможность.", 13, false);
        button(root, "Открыть настройки приложения StackBot", v ->
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName()))));

        text(root, "Шаг 2. Поверх других приложений (панель управления)", 16, true);
        stOverlay = text(root, "", 14, false);
        button(root, "Разрешить показ поверх окон", v ->
                startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName()))));

        text(root, "Шаг 3. Уведомления (Android требует их для записи экрана)", 16, true);
        stNotif = text(root, "", 14, false);
        button(root, "Разрешить уведомления", v -> {
            if (Build.VERSION.SDK_INT >= 33)
                requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_NOTIF);
        });

        text(root, "Настройки", 16, true);
        text(root, "Задержка тапа, мс (бот подстраивает её сам по срезам коробок):", 13, false);
        latencyEdit = new EditText(this);
        latencyEdit.setInputType(InputType.TYPE_CLASS_NUMBER);
        latencyEdit.setText(String.valueOf(Math.round(Prefs.latency(this))));
        root.addView(latencyEdit);
        autoBox = new CheckBox(this);
        autoBox.setText("Автоподстройка задержки");
        autoBox.setChecked(Prefs.auto(this));
        root.addView(autoBox);
        text(root, "Уменьшение кадра для анализа (1 — полный, 2 — вдвое меньше; 2 оптимально):", 13, false);
        scaleEdit = new EditText(this);
        scaleEdit.setInputType(InputType.TYPE_CLASS_NUMBER);
        scaleEdit.setText(String.valueOf(Prefs.scale(this)));
        root.addView(scaleEdit);

        text(root, "Запуск", 16, true);
        stRun = text(root, "", 14, false);
        button(root, "▶ Запустить", v -> start());
        text(root, "Android спросит, что записывать — выберите «Весь экран» (Entire screen) и «Начать». "
                + "Затем откройте игру; на плавающей панели нажмите ▶. "
                + "Кнопки −5/+5 сдвигают задержку вручную, если бот стабильно ставит раньше/позже.", 13, false);
        button(root, "■ Остановить", v ->
                startService(new Intent(this, CaptureService.class).setAction(CaptureService.ACTION_STOP)));
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private boolean a11yEnabled() {
        if (TapService.instance != null) return true;
        String list = Settings.Secure.getString(getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        ComponentName cn = new ComponentName(this, TapService.class);
        return list != null && (list.contains(cn.flattenToString()) || list.contains(cn.flattenToShortString()));
    }

    private boolean notifAllowed() {
        return Build.VERSION.SDK_INT < 33
                || checkSelfPermission("android.permission.POST_NOTIFICATIONS") == PackageManager.PERMISSION_GRANTED;
    }

    private void refresh() {
        stA11y.setText(a11yEnabled() ? "✅ включено" : "❌ выключено");
        stOverlay.setText(Settings.canDrawOverlays(this) ? "✅ разрешено" : "❌ не разрешено");
        stNotif.setText(notifAllowed() ? "✅ разрешено" : "⚠️ не разрешено (желательно)");
        stRun.setText(CaptureService.alive ? "Бот запущен — панель на экране" : "Бот не запущен");
    }

    private void start() {
        if (!a11yEnabled()) { toast("Сначала шаг 1: включите спецвозможность StackBot"); return; }
        if (!Settings.canDrawOverlays(this)) { toast("Сначала шаг 2: разрешите показ поверх окон"); return; }
        if (CaptureService.alive) { toast("Уже запущен"); return; }
        float lat = 45f;
        int scale = 2;
        try { lat = Float.parseFloat(latencyEdit.getText().toString().trim()); } catch (NumberFormatException ignored) { }
        try { scale = Integer.parseInt(scaleEdit.getText().toString().trim()); } catch (NumberFormatException ignored) { }
        Prefs.save(this, Math.max(0f, Math.min(250f, lat)), autoBox.isChecked(), Math.max(1, Math.min(4, scale)));
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_CAPTURE) return;
        if (resultCode != RESULT_OK || data == null) { toast("Запись экрана не разрешена"); return; }
        Intent svc = new Intent(this, CaptureService.class)
                .putExtra(CaptureService.EXTRA_CODE, resultCode)
                .putExtra(CaptureService.EXTRA_DATA, data);
        startForegroundService(svc);
        toast("Запущено. Откройте игру и нажмите ▶ на панели");
        moveTaskToBack(true);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        refresh();
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }
}
