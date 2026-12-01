package com.stackbot;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Intent;
import android.graphics.Path;
import android.view.accessibility.AccessibilityEvent;

/**
 * Служба специальных возможностей: единственная её задача — делать тап в заданной точке экрана
 * (dispatchGesture). Без неё обычное приложение не может нажимать в чужом окне без root.
 */
public class TapService extends AccessibilityService {

    static volatile TapService instance;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) { }

    @Override
    public void onInterrupt() { }

    @Override
    public boolean onUnbind(Intent intent) {
        instance = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        instance = null;
        super.onDestroy();
    }

    /** Счётчики для диагностики (показываются на панели). */
    static volatile int dispatched, rejected, completed, cancelled;

    /** Тап в точке (x, y) в пикселях экрана. Касание начинается сразу, отпускание через 40 мс. */
    public boolean tap(float x, float y) {
        Path p = new Path();
        p.moveTo(x, y);
        GestureDescription g = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p, 0, 40))
                .build();
        boolean ok = dispatchGesture(g, new GestureResultCallback() {
            @Override
            public void onCompleted(GestureDescription d) { completed++; }

            @Override
            public void onCancelled(GestureDescription d) { cancelled++; }
        }, null);
        if (ok) dispatched++; else rejected++;
        return ok;
    }
}
