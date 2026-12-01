package com.stackbot;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.Icon;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.stackbot.core.BotCore;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;

/**
 * Фоновая служба: захватывает экран (MediaProjection) в уменьшенном размере, отдаёт кадры ядру
 * BotCore и в нужный момент просит TapService тапнуть. Показывает плавающую панель управления.
 */
public class CaptureService extends Service {

    static final String EXTRA_CODE = "code";
    static final String EXTRA_DATA = "data";
    static final String ACTION_STOP = "com.stackbot.STOP";
    private static final String CHANNEL = "stackbot";

    static volatile boolean alive;

    /** Куда тапать (доля экрана): пустое место над башней, не на нашей панели и не на кнопках игры. */
    private static final float TAP_X = 0.5f, TAP_Y = 0.42f;

    private MediaProjection projection;
    private VirtualDisplay display;
    private ImageReader reader;
    private HandlerThread capThread, tapThread;
    private Handler capHandler, tapHandler;
    private final Handler main = new Handler(Looper.getMainLooper());

    private BotCore core;
    private volatile boolean running;   // ▶ / ⏸
    private int realW, realH, capW, capH;
    private float sx, sy;
    private int[] px;
    private volatile long blackSince = -1;
    private volatile int tapsSent;

    private WindowManager wm;
    private LinearLayout panel;
    private TextView statusView, playBtn;
    private WindowManager.LayoutParams panelParams;

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (projection != null) return START_NOT_STICKY;   // уже работаем

        // Android 14+: сначала startForeground с типом mediaProjection, потом getMediaProjection
        startForegroundCompat();

        int code = intent.getIntExtra(EXTRA_CODE, 0);
        Intent data;
        if (Build.VERSION.SDK_INT >= 34) data = intent.getParcelableExtra(EXTRA_DATA, Intent.class);
        else data = intent.getParcelableExtra(EXTRA_DATA);
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (data == null || mpm == null) { stopSelf(); return START_NOT_STICKY; }
        projection = mpm.getMediaProjection(code, data);
        if (projection == null) { stopSelf(); return START_NOT_STICKY; }
        // обязательно до createVirtualDisplay (Android 14+)
        projection.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() { main.post(CaptureService.this::stopSelf); }
        }, main);

        BotCore.Config cfg = new BotCore.Config();
        cfg.latencyMs = Prefs.latency(this);
        cfg.autoLatency = Prefs.auto(this);
        core = new BotCore(cfg);

        startCapture();
        showPanel();
        alive = true;
        return START_NOT_STICKY;
    }

    // ------------------------------------------------------------------ уведомление

    private void startForegroundCompat() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm != null) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "StackBot", NotificationManager.IMPORTANCE_LOW));
        }
        Intent stop = new Intent(this, CaptureService.class).setAction(ACTION_STOP);
        PendingIntent pStop = PendingIntent.getService(this, 1, stop, PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("StackBot работает")
                .setContentText("Захват экрана включён. Нажмите «Стоп», чтобы выключить.")
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, android.R.drawable.ic_media_pause), "Стоп", pStop).build())
                .build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(1, n);
        }
    }

    // ------------------------------------------------------------------ захват

    private void startCapture() {
        wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        if (Build.VERSION.SDK_INT >= 30) {
            Rect b = wm.getMaximumWindowMetrics().getBounds();
            realW = b.width(); realH = b.height();
        } else {
            DisplayMetrics dm = new DisplayMetrics();
            wm.getDefaultDisplay().getRealMetrics(dm);
            realW = dm.widthPixels; realH = dm.heightPixels;
        }
        int scale = Prefs.scale(this);
        capW = (realW / scale) & ~1;
        capH = (realH / scale) & ~1;
        sx = realW / (float) capW;
        sy = realH / (float) capH;
        px = new int[capW * capH];

        capThread = new HandlerThread("stackbot-capture");
        capThread.start();
        capHandler = new Handler(capThread.getLooper());
        tapThread = new HandlerThread("stackbot-tap", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
        tapThread.start();
        tapHandler = new Handler(tapThread.getLooper());

        reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 3);
        reader.setOnImageAvailableListener(this::onImage, capHandler);
        int dpi = getResources().getDisplayMetrics().densityDpi;
        display = projection.createVirtualDisplay("stackbot", capW, capH, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, capHandler);
    }

    private void onImage(ImageReader r) {
        Image img;
        try {
            img = r.acquireLatestImage();
        } catch (IllegalStateException e) {
            return;
        }
        if (img == null) return;
        long arrived = System.nanoTime();
        try {
            if (!running || core == null) return;
            Image.Plane plane = img.getPlanes()[0];
            int w = img.getWidth(), h = img.getHeight();
            if (px.length != w * h) px = new int[w * h];
            ByteBuffer buf = plane.getBuffer().order(ByteOrder.LITTLE_ENDIAN);  // RGBA → int 0xAABBGGRR
            buf.position(0);
            IntBuffer ib = buf.asIntBuffer();
            int rowInts = plane.getRowStride() / 4;
            if (rowInts == w) {
                ib.get(px, 0, w * h);
            } else {
                for (int y = 0; y < h; y++) {
                    ib.position(y * rowInts);
                    ib.get(px, y * w, w);
                }
            }
            // время кадра: метка системы (те же часы, что System.nanoTime); если вдруг другие — время прихода
            long ts = img.getTimestamp();
            if (ts <= 0 || Math.abs(arrived - ts) > 500_000_000L) ts = arrived;

            checkBlack(w, h, arrived);
            long fire = core.process(px, w, h, ts, System.nanoTime());
            if (fire >= 0) scheduleTap(fire);
        } catch (RuntimeException e) {
            // не роняем службу из-за одного плохого кадра
        } finally {
            try { img.close(); } catch (RuntimeException ignored) { }
        }
    }

    /** Если приложение запрещает запись экрана (FLAG_SECURE), кадры приходят чёрными. */
    private void checkBlack(int w, int h, long now) {
        boolean black = true;
        for (int k = 0; k < 64 && black; k++) {
            int p = px[(int) ((k * 0.0156f + 0.004f) * h) * w + (k * 37 % w)];
            if ((p & 0xFFFFFF) != 0 && ((p & 255) > 4 || ((p >> 8) & 255) > 4 || ((p >> 16) & 255) > 4)) black = false;
        }
        if (!black) blackSince = -1;
        else if (blackSince < 0) blackSince = now;
    }

    private void scheduleTap(long fireNs) {
        final float x = TAP_X * realW, y = TAP_Y * realH;
        Runnable r = () -> {
            // точное ожидание последних миллисекунд
            while (true) {
                long left = fireNs - System.nanoTime();
                if (left <= 0) break;
                if (left > 1_500_000L) {
                    try { Thread.sleep(1); } catch (InterruptedException ignored) { return; }
                }
            }
            if (!running) return;
            tapsSent++;
            // жест отправляем из главного потока — так делает большинство рабочих примеров
            main.postAtFrontOfQueue(() -> {
                TapService s = TapService.instance;
                if (s != null) s.tap(x, y);
            });
        };
        long delayMs = (fireNs - System.nanoTime()) / 1_000_000L - 2;
        if (delayMs > 0) tapHandler.postDelayed(r, delayMs);
        else tapHandler.post(r);
    }

    // ------------------------------------------------------------------ плавающая панель

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private TextView button(String text, View.OnClickListener l) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextColor(0xFFFFFFFF);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(12), dp(6), dp(12), dp(6));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0x33FFFFFF);
        bg.setCornerRadius(dp(8));
        b.setBackground(bg);
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, dp(6), 0);
        b.setLayoutParams(lp);
        return b;
    }

    @SuppressLint("ClickableViewAccessibility")
    private void showPanel() {
        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(8), dp(6), dp(8), dp(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xCC000000);
        bg.setCornerRadius(dp(12));
        panel.setBackground(bg);

        statusView = new TextView(this);
        statusView.setTextColor(0xFFFFFFFF);
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        statusView.setMaxWidth((int) (realW * 0.62f));
        statusView.setText("Откройте игру и нажмите ▶\n(панель можно двигать за этот текст)");
        panel.addView(statusView);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(6), 0, 0);
        playBtn = button("▶", v -> toggle());
        row.addView(playBtn);
        row.addView(button("−5", v -> nudge(-5)));
        row.addView(button("+5", v -> nudge(+5)));
        row.addView(button("тест", v -> testTap()));
        row.addView(button("✕", v -> stopSelf()));
        panel.addView(row);

        panelParams = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT);
        panelParams.gravity = Gravity.TOP | Gravity.START;
        panelParams.x = dp(8);
        panelParams.y = (int) (realH * 0.11f);   // под крестиком игры, выше зоны анализа (28% высоты)

        statusView.setOnTouchListener(new View.OnTouchListener() {
            int startX, startY;
            float downX, downY;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        startX = panelParams.x; startY = panelParams.y;
                        downX = e.getRawX(); downY = e.getRawY();
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        panelParams.x = startX + (int) (e.getRawX() - downX);
                        panelParams.y = startY + (int) (e.getRawY() - downY);
                        wm.updateViewLayout(panel, panelParams);
                        return true;
                    case MotionEvent.ACTION_UP:
                        panel.post(CaptureService.this::updateExclusion);
                        return true;
                    default:
                        return false;
                }
            }
        });
        try {
            wm.addView(panel, panelParams);
        } catch (RuntimeException e) {
            Toast.makeText(this, "Нет разрешения «Поверх других приложений»", Toast.LENGTH_LONG).show();
            panel = null;
            stopSelf();
            return;
        }
        panel.post(this::updateExclusion);
        main.post(statusTick);
    }

    /** Панель тоже попадает в захват экрана — говорим ядру её игнорировать. */
    private void updateExclusion() {
        if (panel == null || core == null) return;
        int[] loc = new int[2];
        panel.getLocationOnScreen(loc);
        int m = dp(4);
        core.setExclusion((int) ((loc[0] - m) / sx), (int) ((loc[1] - m) / sy),
                (int) Math.ceil((loc[0] + panel.getWidth() + m) / sx), (int) Math.ceil((loc[1] + panel.getHeight() + m) / sy));
    }

    private void toggle() {
        if (TapService.instance == null) {
            Toast.makeText(this, "Включите спецвозможность «StackBot» в настройках", Toast.LENGTH_LONG).show();
            return;
        }
        if (!running) core.reset();
        running = !running;
        playBtn.setText(running ? "⏸" : "▶");
        updateStatus();
    }

    /** Тестовый тап в ту же точку, куда тапает бот: проверка, доходят ли касания до игры. */
    private void testTap() {
        TapService s = TapService.instance;
        if (s == null) {
            Toast.makeText(this, "Спецвозможность StackBot выключена", Toast.LENGTH_LONG).show();
            return;
        }
        statusView.setText("Тест: уберите палец с экрана, тап через 1.5 с…");
        main.removeCallbacks(statusTick);
        main.postDelayed(() -> {
            TapService t = TapService.instance;
            if (t != null) t.tap(TAP_X * realW, TAP_Y * realH);
        }, 1500);
        main.postDelayed(statusTick, 2500);
    }

    private void nudge(int ms) {
        if (core == null) return;
        core.cfg.latencyMs = Math.max(0f, core.cfg.latencyMs + ms);
        updateStatus();
    }

    private final Runnable statusTick = new Runnable() {
        @Override
        public void run() {
            updateStatus();
            if (panel != null) main.postDelayed(this, 250);
        }
    };

    private void updateStatus() {
        if (statusView == null || core == null) return;
        String s;
        if (!running) {
            s = "Пауза. Откройте игру и нажмите ▶\nзадержка " + Math.round(core.cfg.latencyMs) + " мс";
        } else if (blackSince > 0 && System.nanoTime() - blackSince > 2_000_000_000L) {
            s = "Экран захватывается чёрным:\nприложение запрещает запись экрана";
        } else if (TapService.instance == null) {
            s = "Спецвозможность выключилась —\nвключите «StackBot» снова";
        } else {
            s = core.status();
        }
        s += "\nтапы: решил " + tapsSent + " · отправил " + TapService.dispatched
                + " · выполнено " + TapService.completed + " · отменено " + TapService.cancelled
                + " · отказ " + TapService.rejected;
        statusView.setText(s);
    }

    // ------------------------------------------------------------------ остановка

    @Override
    public void onDestroy() {
        alive = false;
        running = false;
        if (core != null) Prefs.saveLatency(this, core.cfg.latencyMs);
        main.removeCallbacks(statusTick);
        if (panel != null) {
            try { wm.removeView(panel); } catch (RuntimeException ignored) { }
            panel = null;
        }
        if (display != null) { display.release(); display = null; }
        if (capThread != null) capThread.quitSafely();
        if (tapThread != null) tapThread.quitSafely();
        if (reader != null) {
            try { reader.close(); } catch (RuntimeException ignored) { }
            reader = null;
        }
        if (projection != null) {
            try { projection.stop(); } catch (RuntimeException ignored) { }
            projection = null;
        }
        super.onDestroy();
    }
}
