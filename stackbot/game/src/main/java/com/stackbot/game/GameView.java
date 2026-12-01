package com.stackbot.game;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * Тестовая копия игры "башня из коробок" (та же, что в симуляторе sim/GameSim.java):
 * изометрия 30°, градиентный фон, коробки разных дизайнов, ход по двум диагоналям туда-обратно,
 * ускорение +3% за этаж, обрезка, падающие куски, плавная камера, вспышка "perfect".
 * Тап в любом месте — остановить коробку (обрабатывается на ближайшем кадре, как в обычной игре).
 * Вверху справа видно, сколько касаний дошло до игры и с какой ошибкой встала последняя коробка.
 */
public class GameView extends View {

    // ---- параметры (как в симуляторе) ----
    static final double C30 = Math.cos(Math.PI / 6), S30 = 0.5, BOX_H = 0.16;
    static final double AMP = 2.3, SPEED0 = 1.5, SPEED_INC = 0.03, SNAP = 0.03;
    static final int TARGET = 50;

    static final int[][] DESIGNS = {
            // крышка, наклейка, левая боковина, правая боковина, "надписи"
            {0x22281A, 0x64702A, 0x1C1E1E, 0x141616, 0x8A9A30},
            {0x42388A, 0xA098DE, 0x372D78, 0x2A1F5B, 0xB8B0F0},
            {0xF5A0B4, 0xFAC8D2, 0xDC8296, 0xBE6E82, 0xFFFFFF},
            {0xEEECE8, 0xF08C28, 0xD2D0CC, 0xB4B2AE, 0xE05020},
            {0xF08228, 0xFFBE5A, 0xD26E1E, 0xB45A19, 0xFFFFFF},
            {0xC82D28, 0xF0C8BE, 0xAA231E, 0x8C1919, 0xFFE0D0},
            {0x3CA05A, 0xA0E0B0, 0x328A4C, 0x26703C, 0xFFFFFF},
            {0x8050CE, 0xC8B4FA, 0x603AA0, 0x4C2E82, 0xE0D0FF},   // почти цвет фона — самый трудный
    };

    static final class Box {
        double x0, x1, z0, z1, y0, y1, cx, cz, vy;
        int design;

        Box copy() {
            Box b = new Box();
            b.x0 = x0; b.x1 = x1; b.z0 = z0; b.z1 = z1; b.y0 = y0; b.y1 = y1;
            b.cx = cx; b.cz = cz; b.design = design; b.vy = vy;
            return b;
        }
    }

    private final Random rnd = new Random();
    private final List<Box> tower = new ArrayList<>();
    private final List<Box> falling = new ArrayList<>();
    private Box moving;
    private int axis, score, perfects, touches, best;
    private double pos, dir, speed, t, camY, camFrom, camTo, camT0 = -10, fxT0 = -10, overT;
    private boolean over, won, pendingTap;
    private double lastErrPx = Double.NaN;
    private long t0 = -1, lastNs;

    // экран
    private int W, H;
    private double k, anchorX, anchorY;

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bgPaint = new Paint();
    private final Path pTop = new Path(), pLeft = new Path(), pRight = new Path(), tmp = new Path();
    private final RectF rect = new RectF();

    public GameView(Context c) {
        super(c);
        text.setColor(Color.WHITE);
        text.setTypeface(Typeface.DEFAULT_BOLD);
        text.setTextAlign(Paint.Align.CENTER);
        stroke.setStyle(Paint.Style.STROKE);
        newGame();
    }

    // ------------------------------------------------------------------ логика

    private void newGame() {
        tower.clear(); falling.clear();
        Box base = new Box();
        base.x0 = -0.5; base.x1 = 0.5; base.z0 = -0.5; base.z1 = 0.5;
        base.y0 = 0; base.y1 = BOX_H; base.design = 1;
        tower.add(base);
        score = 0; perfects = 0; over = false; won = false; lastErrPx = Double.NaN;
        camY = camFrom = camTo = tower.size() * BOX_H;
        camT0 = -10;
        axis = rnd.nextInt(2);
        spawn();
    }

    private void spawn() {
        Box top = tower.get(tower.size() - 1);
        moving = top.copy();
        moving.y0 = top.y1; moving.y1 = top.y1 + BOX_H;
        moving.design = rnd.nextInt(DESIGNS.length);
        moving.cx = (top.x0 + top.x1) / 2; moving.cz = (top.z0 + top.z1) / 2;
        pos = rnd.nextBoolean() ? AMP : -AMP;
        dir = -Math.signum(pos);
        speed = SPEED0 * (1 + SPEED_INC * score);
    }

    private void advanceTo(double tt) {
        double dt = Math.min(0.1, Math.max(0, tt - t));
        t = tt;
        if (!over && !won) {
            pos += dir * speed * dt;
            while (pos > AMP || pos < -AMP) {
                if (pos > AMP) { pos = 2 * AMP - pos; dir = -1; }
                if (pos < -AMP) { pos = -2 * AMP - pos; dir = 1; }
            }
        }
        for (int i = falling.size() - 1; i >= 0; i--) {
            Box b = falling.get(i);
            b.vy -= 9.0 * dt;
            b.y0 += b.vy * dt; b.y1 += b.vy * dt;
            if (b.y1 < camY - 6) falling.remove(i);
        }
        double p = Math.min(1, (t - camT0) / 0.28);
        double e = 1 - Math.pow(1 - p, 3);
        camY = camFrom + (camTo - camFrom) * (p >= 1 ? 1 : e);
    }

    private void tap() {
        if (over || won) return;
        Box top = tower.get(tower.size() - 1);
        double d = pos;
        lastErrPx = d * k * C30;
        double size = axis == 0 ? (top.x1 - top.x0) : (top.z1 - top.z0);
        if (Math.abs(d) < SNAP) { d = 0; perfects++; fxT0 = t; }
        if (Math.abs(d) >= size) {
            over = true; overT = t;
            best = Math.max(best, score);
            return;
        }
        Box placed = moving.copy(), cut = moving.copy();
        if (axis == 0) {
            double a0 = top.x0 + d, a1 = top.x1 + d;
            placed.x0 = Math.max(a0, top.x0); placed.x1 = Math.min(a1, top.x1);
            if (d > 0) { cut.x0 = top.x1; cut.x1 = a1; } else { cut.x0 = a0; cut.x1 = top.x0; }
        } else {
            double a0 = top.z0 + d, a1 = top.z1 + d;
            placed.z0 = Math.max(a0, top.z0); placed.z1 = Math.min(a1, top.z1);
            if (d > 0) { cut.z0 = top.z1; cut.z1 = a1; } else { cut.z0 = a0; cut.z1 = top.z0; }
        }
        tower.add(placed);
        if (d != 0) { cut.vy = 0; falling.add(cut); }
        score++;
        best = Math.max(best, score);
        camFrom = camY; camTo = tower.size() * BOX_H; camT0 = t;
        if (score >= TARGET) { won = true; overT = t; return; }
        axis = 1 - axis;
        spawn();
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
            touches++;
            if ((over || won) && t - overT > 0.8) newGame();
            else pendingTap = true;   // применится на ближайшем кадре
        }
        return true;
    }

    // ------------------------------------------------------------------ отрисовка

    private float sx(double X, double Z) { return (float) (anchorX + (X - Z) * k * C30); }
    private float sy(double X, double Z, double Y) { return (float) (anchorY + (X + Z) * k * S30 - (Y - camY) * k); }

    private void quad(Path p, double ax, double az, double ay, double bx, double bz, double by,
                      double cx, double cz, double cy, double dx, double dz, double dy) {
        p.reset();
        p.moveTo(sx(ax, az), sy(ax, az, ay));
        p.lineTo(sx(bx, bz), sy(bx, bz, by));
        p.lineTo(sx(cx, cz), sy(cx, cz, cy));
        p.lineTo(sx(dx, dz), sy(dx, dz, dy));
        p.close();
    }

    private void drawBox(Canvas cv, Box b) {
        int[] d = DESIGNS[b.design];
        quad(pTop, b.x0, b.z0, b.y1, b.x1, b.z0, b.y1, b.x1, b.z1, b.y1, b.x0, b.z1, b.y1);
        quad(pLeft, b.x0, b.z1, b.y1, b.x1, b.z1, b.y1, b.x1, b.z1, b.y0, b.x0, b.z1, b.y0);
        quad(pRight, b.x1, b.z0, b.y1, b.x1, b.z1, b.y1, b.x1, b.z1, b.y0, b.x1, b.z0, b.y0);
        fill.setColor(0xFF000000 | d[2]); cv.drawPath(pLeft, fill);
        fill.setColor(0xFF000000 | d[3]); cv.drawPath(pRight, fill);
        fill.setColor(0xFF000000 | d[0]); cv.drawPath(pTop, fill);
        // круглая наклейка на крышке (обрезается вместе с коробкой)
        cv.save();
        cv.clipPath(pTop);
        tmp.reset();
        double r = 0.33;
        for (int i = 0; i < 32; i++) {
            double a = i * Math.PI * 2 / 32;
            double X = b.cx + 0.12 + r * Math.cos(a), Z = b.cz - 0.1 + r * Math.sin(a);
            if (i == 0) tmp.moveTo(sx(X, Z), sy(X, Z, b.y1)); else tmp.lineTo(sx(X, Z), sy(X, Z, b.y1));
        }
        tmp.close();
        fill.setColor(0xFF000000 | d[1]);
        cv.drawPath(tmp, fill);
        cv.restore();
        // "надписи" на боковинах
        fill.setColor(0xFF000000 | d[4]);
        double hy0 = b.y0 + 0.35 * (b.y1 - b.y0), hy1 = b.y0 + 0.65 * (b.y1 - b.y0);
        cv.save();
        cv.clipPath(pLeft);
        for (double x = b.x0 + 0.08; x + 0.05 < b.x1; x += 0.11) {
            quad(tmp, x, b.z1, hy1, x + 0.05, b.z1, hy1, x + 0.05, b.z1, hy0, x, b.z1, hy0);
            cv.drawPath(tmp, fill);
        }
        cv.restore();
        cv.save();
        cv.clipPath(pRight);
        for (double z = b.z0 + 0.08; z + 0.05 < b.z1; z += 0.11) {
            quad(tmp, b.x1, z, hy1, b.x1, z + 0.05, hy1, b.x1, z + 0.05, hy0, b.x1, z, hy0);
            cv.drawPath(tmp, fill);
        }
        cv.restore();
    }

    private static int clamp(int v) { return Math.max(0, Math.min(255, v)); }

    @Override
    protected void onDraw(Canvas cv) {
        if (getWidth() != W || getHeight() != H) {
            W = getWidth(); H = getHeight();
            k = 0.297 * W;
            anchorX = W / 2.0;
            anchorY = 0.672 * H + 0.5 * k;
        }
        long now = System.nanoTime();
        if (t0 < 0) t0 = now;
        double tt = (now - t0) / 1e9;
        advanceTo(tt);
        if (pendingTap) { pendingTap = false; tap(); }

        // фон: вертикальный градиент, медленно "переливается"
        int drift = (int) (8 * Math.sin(2 * Math.PI * t / 17));
        int top = Color.rgb(clamp(170 + drift), clamp(112 + drift / 2), clamp(235 - drift / 2));
        int bot = Color.rgb(clamp(90 - drift / 2), clamp(50 + drift / 2), clamp(185 + drift));
        bgPaint.setShader(new LinearGradient(0, 0, 0, H, top, bot, Shader.TileMode.CLAMP));
        cv.drawRect(0, 0, W, H, bgPaint);

        // интерфейс (выше зоны, которую анализирует бот)
        text.setTextAlign(Paint.Align.CENTER);
        text.setTextSize(0.07f * H);
        cv.drawText(String.valueOf(score), W / 2f, 0.16f * H, text);
        fill.setColor(Color.rgb(80, 60, 190));
        rect.set(0.75f * W, 0.065f * H, 0.96f * W, 0.095f * H);
        cv.drawRoundRect(rect, 0.015f * H, 0.015f * H, fill);
        text.setTextSize(0.018f * H);
        cv.drawText(score + " / " + TARGET, 0.855f * W, 0.087f * H, text);
        stroke.setColor(Color.WHITE);
        stroke.setStrokeWidth(0.004f * W);
        float xc = 0.07f * W, yc = 0.08f * H, xr = 0.025f * W;
        cv.drawLine(xc - xr, yc - xr, xc + xr, yc + xr, stroke);
        cv.drawLine(xc - xr, yc + xr, xc + xr, yc - xr, stroke);
        // диагностика: дошли ли касания и насколько точно встала коробка
        text.setTextAlign(Paint.Align.RIGHT);
        text.setTextSize(0.014f * H);
        cv.drawText("касаний: " + touches + "   perfect: " + perfects, 0.97f * W, 0.21f * H, text);
        String err = Double.isNaN(lastErrPx) ? "—" : String.format(Locale.US, "%+.1f px", lastErrPx);
        cv.drawText("ошибка последней: " + err + "   рекорд: " + best, 0.97f * W, 0.235f * H, text);

        // башня, падающие куски, летящая коробка
        for (Box b : tower) {
            if (sy(b.x0, b.z0, b.y1) > H + 10) continue;
            drawBox(cv, b);
        }
        for (Box b : falling) drawBox(cv, b);
        if (!over && !won) {
            Box m = moving.copy();
            if (axis == 0) { m.x0 += pos; m.x1 += pos; } else { m.z0 += pos; m.z1 += pos; }
            drawBox(cv, m);
        }
        if (t - fxT0 < 0.35) {
            Box b = tower.get(tower.size() - 1).copy();
            double p = (t - fxT0) / 0.35, g = 0.05 + 0.2 * p;
            b.x0 -= g; b.x1 += g; b.z0 -= g; b.z1 += g;
            stroke.setColor(Color.argb((int) (230 * (1 - p)), 255, 255, 255));
            stroke.setStrokeWidth(0.006f * W);
            quad(tmp, b.x0, b.z0, b.y1, b.x1, b.z0, b.y1, b.x1, b.z1, b.y1, b.x0, b.z1, b.y1);
            cv.drawPath(tmp, stroke);
        }
        if (over || won) {
            fill.setColor(0xB0000000);
            rect.set(0.1f * W, 0.36f * H, 0.9f * W, 0.5f * H);
            cv.drawRoundRect(rect, 0.02f * H, 0.02f * H, fill);
            text.setTextAlign(Paint.Align.CENTER);
            text.setTextSize(0.03f * H);
            cv.drawText(won ? "Победа! " + TARGET + " этажей" : "Конец: " + score + " этажей", W / 2f, 0.42f * H, text);
            text.setTextSize(0.02f * H);
            cv.drawText("тап — начать заново", W / 2f, 0.465f * H, text);
        }
        postInvalidateOnAnimation();
    }
}
