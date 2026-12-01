package com.stackbot.sim;

import java.awt.*;
import java.awt.geom.Path2D;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Упрощённая копия игры "башня из коробок" для проверки бота на ПК:
 * изометрия 30°, вертикальный градиент фона (медленно переливается), коробки разных дизайнов,
 * движение по двум диагоналям туда-обратно, ускорение с ростом этажей, обрезка, падающие куски,
 * плавная камера, вспышка "perfect".
 */
public class GameSim {
    public final int W, H;
    final double k, c = Math.cos(Math.PI / 6), s = 0.5, boxH = 0.16;
    final double anchorX, anchorY;
    final Random rnd;

    public double snapTol = 0.03;     // допуск "идеально" (в долях размера коробки)
    public double speed0 = 1.5;       // ед/с на первом этаже
    public double speedInc = 0.03;    // +3% за этаж
    public double amp = 2.3;          // амплитуда хода коробки
    public boolean perfectFx = true;

    static final int[][] DESIGNS = {
            // top, deco, left side, right side, text
            {0x22281A, 0x64702A, 0x1C1E1E, 0x141616, 0x8A9A30},
            {0x42388A, 0xA098DE, 0x372D78, 0x2A1F5B, 0xB8B0F0},
            {0xF5A0B4, 0xFAC8D2, 0xDC8296, 0xBE6E82, 0xFFFFFF},
            {0xEEECE8, 0xF08C28, 0xD2D0CC, 0xB4B2AE, 0xE05020},
            {0xF08228, 0xFFBE5A, 0xD26E1E, 0xB45A19, 0xFFFFFF},
            {0xC82D28, 0xF0C8BE, 0xAA231E, 0x8C1919, 0xFFE0D0},
            {0x3CA05A, 0xA0E0B0, 0x328A4C, 0x26703C, 0xFFFFFF},
            {0x8050CE, 0xC8B4FA, 0x603AA0, 0x4C2E82, 0xE0D0FF},   // почти цвет фона — стресс-тест
    };

    static class Box {
        double x0, x1, z0, z1, y0, y1, cx, cz, vy;
        int design;
        Box copy() {
            Box b = new Box();
            b.x0 = x0; b.x1 = x1; b.z0 = z0; b.z1 = z1; b.y0 = y0; b.y1 = y1;
            b.cx = cx; b.cz = cz; b.design = design; b.vy = vy;
            return b;
        }
    }

    final List<Box> tower = new ArrayList<>();
    final List<Box> falling = new ArrayList<>();
    Box moving;
    int axis;
    double pos, dir, speed;
    double camY, camFrom, camTo, camT0 = -10;
    final double camDur = 0.28;
    double fxT0 = -10;
    public int score, perfects;
    public boolean over;
    public double t;
    public final List<Double> errs = new ArrayList<>();
    final BufferedImage img;
    final int[] pix;

    public GameSim(int w, int h, long seed) {
        W = w; H = h;
        rnd = new Random(seed);
        k = 0.297 * W;
        anchorX = W / 2.0;
        anchorY = 0.672 * H + 0.5 * k;
        img = new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB);
        pix = ((DataBufferInt) img.getRaster().getDataBuffer()).getData();
        Box base = new Box();
        base.x0 = -0.5; base.x1 = 0.5; base.z0 = -0.5; base.z1 = 0.5;
        base.y0 = 0; base.y1 = boxH; base.design = 1;
        tower.add(base);
        // ниже основания — "стол" из нескольких одинаковых коробок, как в игре
        camY = camTo = tower.size() * boxH;
        axis = rnd.nextInt(2);
        spawn();
    }

    void spawn() {
        Box top = tower.get(tower.size() - 1);
        moving = top.copy();
        moving.y0 = top.y1; moving.y1 = top.y1 + boxH;
        moving.design = rnd.nextInt(DESIGNS.length);
        moving.cx = (top.x0 + top.x1) / 2; moving.cz = (top.z0 + top.z1) / 2;
        pos = rnd.nextBoolean() ? amp : -amp;
        dir = -Math.signum(pos);
        speed = speed0 * (1 + speedInc * score);
    }

    public void advanceTo(double tt) {
        double dt = tt - t;
        t = tt;
        if (over) return;
        pos += dir * speed * dt;
        while (pos > amp || pos < -amp) {
            if (pos > amp) { pos = 2 * amp - pos; dir = -1; }
            if (pos < -amp) { pos = -2 * amp - pos; dir = 1; }
        }
        for (int i = falling.size() - 1; i >= 0; i--) {
            Box b = falling.get(i);
            b.vy -= 9.0 * dt;
            b.y0 += b.vy * dt; b.y1 += b.vy * dt;
            if (b.y1 < camY - 6) falling.remove(i);
        }
        double p = Math.min(1, (t - camT0) / camDur);
        double e = 1 - Math.pow(1 - p, 3);
        camY = camFrom + (camTo - camFrom) * (p >= 1 ? 1 : e);
    }

    /** Тап: коробка останавливается в текущей позиции. */
    public void tap() {
        if (over) return;
        Box top = tower.get(tower.size() - 1);
        double d = pos;
        errs.add(d);
        double size = axis == 0 ? (top.x1 - top.x0) : (top.z1 - top.z0);
        if (Math.abs(d) < snapTol) { d = 0; perfects++; fxT0 = t; }
        if (Math.abs(d) >= size) { over = true; return; }
        Box placed = moving.copy();
        Box cut = moving.copy();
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
        camFrom = camY; camTo = tower.size() * boxH; camT0 = t;
        axis = 1 - axis;
        spawn();
    }

    double sx(double X, double Z) { return anchorX + (X - Z) * k * c; }
    double sy(double X, double Z, double Y) { return anchorY + (X + Z) * k * s - (Y - camY) * k; }

    Path2D poly(double[] p) {
        Path2D.Double path = new Path2D.Double();
        for (int i = 0; i < p.length; i += 3) {
            double x = sx(p[i], p[i + 1]), y = sy(p[i], p[i + 1], p[i + 2]);
            if (i == 0) path.moveTo(x, y); else path.lineTo(x, y);
        }
        path.closePath();
        return path;
    }

    /** Экранные X левого и правого рёбер коробки (для отладки). */
    public double[] xExtent(boolean movingBox) {
        Box b = movingBox ? movingWorld() : tower.get(tower.size() - 1);
        return new double[]{sx(b.x0, b.z1), sx(b.x1, b.z0)};
    }

    Box movingWorld() {
        Box b = moving.copy();
        if (axis == 0) { b.x0 += pos; b.x1 += pos; } else { b.z0 += pos; b.z1 += pos; }
        return b;
    }

    void drawBox(Graphics2D g, Box b) {
        int[] d = DESIGNS[b.design];
        Path2D top = poly(new double[]{b.x0, b.z0, b.y1, b.x1, b.z0, b.y1, b.x1, b.z1, b.y1, b.x0, b.z1, b.y1});
        Path2D left = poly(new double[]{b.x0, b.z1, b.y1, b.x1, b.z1, b.y1, b.x1, b.z1, b.y0, b.x0, b.z1, b.y0});
        Path2D right = poly(new double[]{b.x1, b.z0, b.y1, b.x1, b.z1, b.y1, b.x1, b.z1, b.y0, b.x1, b.z0, b.y0});
        g.setColor(new Color(d[2])); g.fill(left);
        g.setColor(new Color(d[3])); g.fill(right);
        g.setColor(new Color(d[0])); g.fill(top);
        // круглая наклейка на крышке (обрезается вместе с коробкой)
        Shape oldClip = g.getClip();
        g.clip(top);
        double r = 0.33;
        double[] cp = new double[72];
        for (int i = 0; i < 24; i++) {
            double a = i * Math.PI * 2 / 24;
            cp[i * 3] = b.cx + 0.12 + r * Math.cos(a); cp[i * 3 + 1] = b.cz - 0.1 + r * Math.sin(a); cp[i * 3 + 2] = b.y1;
        }
        g.setColor(new Color(d[1])); g.fill(poly(cp));
        g.setClip(oldClip);
        // "надписи" на боковинах
        g.setColor(new Color(d[4]));
        double hy0 = b.y0 + 0.35 * (b.y1 - b.y0), hy1 = b.y0 + 0.65 * (b.y1 - b.y0);
        g.clip(left);
        for (double x = b.x0 + 0.08; x + 0.05 < b.x1; x += 0.11)
            g.fill(poly(new double[]{x, b.z1, hy1, x + 0.05, b.z1, hy1, x + 0.05, b.z1, hy0, x, b.z1, hy0}));
        g.setClip(oldClip);
        g.clip(right);
        for (double z = b.z0 + 0.08; z + 0.05 < b.z1; z += 0.11)
            g.fill(poly(new double[]{b.x1, z, hy1, b.x1, z + 0.05, hy1, b.x1, z + 0.05, hy0, b.x1, z, hy0}));
        g.setClip(oldClip);
    }

    public int[] render() {
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        int drift = (int) (8 * Math.sin(2 * Math.PI * t / 17));
        Color top = new Color(clamp(170 + drift), clamp(112 + drift / 2), clamp(235 - drift / 2));
        Color bot = new Color(clamp(90 - drift / 2), clamp(50 + drift / 2), clamp(185 + drift));
        g.setPaint(new GradientPaint(0, 0, top, 0, H, bot));
        g.fillRect(0, 0, W, H);
        // UI: счёт и счётчик монет (вне зоны анализа)
        g.setColor(Color.WHITE);
        g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, (int) (0.07 * H)));
        String sc = String.valueOf(score);
        g.drawString(sc, W / 2 - g.getFontMetrics().stringWidth(sc) / 2, (int) (0.16 * H));
        g.setColor(new Color(80, 60, 190));
        g.fillRoundRect((int) (0.75 * W), (int) (0.065 * H), (int) (0.21 * W), (int) (0.03 * H), 30, 30);
        for (Box b : tower) {
            if (sy(b.x0, b.z0, b.y1) > H + 10) continue;
            drawBox(g, b);
        }
        for (Box b : falling) drawBox(g, b);
        if (!over) drawBox(g, movingWorld());
        if (perfectFx && t - fxT0 < 0.35) {
            Box tb = tower.get(tower.size() - 1).copy();
            double p = (t - fxT0) / 0.35, grow = 0.05 + 0.2 * p;
            tb.x0 -= grow; tb.x1 += grow; tb.z0 -= grow; tb.z1 += grow;
            g.setColor(new Color(255, 255, 255, (int) (230 * (1 - p))));
            g.setStroke(new BasicStroke(3f));
            g.draw(poly(new double[]{tb.x0, tb.z0, tb.y1, tb.x1, tb.z0, tb.y1, tb.x1, tb.z1, tb.y1, tb.x0, tb.z1, tb.y1}));
        }
        g.dispose();
        return pix;
    }

    public BufferedImage image() { return img; }

    /** Пиксели смещения (по экранному X) на 1 ед. сдвига вдоль оси. */
    public double pxPerUnit() { return k * c; }

    static int clamp(int v) { return Math.max(0, Math.min(255, v)); }
}
