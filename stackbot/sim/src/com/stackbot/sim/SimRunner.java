package com.stackbot.sim;

import com.stackbot.core.BotCore;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.PriorityQueue;
import java.util.Random;

/**
 * Замкнутый цикл: симулятор рисует кадр → бот решает, когда тапнуть → тап доходит до игры
 * с задержкой и джиттером → игра останавливает коробку на ближайшем кадре.
 *
 * java SimRunner [seeds] [target] [trueLatencyMs] [botStartLatencyMs] [snapTol] [speedInc] [dumpDir]
 */
public class SimRunner {
    static final double DUMP_FROM = Double.parseDouble(System.getProperty("from", "0"));
    static final double DUMP_TO = Double.parseDouble(System.getProperty("to", "0"));

    static class Result {
        int score; boolean over; double meanAbsErrPx, maxAbsErrPx, finalLatency, seconds; int perfects;
    }

    public static void main(String[] a) throws Exception {
        int seeds = a.length > 0 ? Integer.parseInt(a[0]) : 5;
        int target = a.length > 1 ? Integer.parseInt(a[1]) : 50;
        double trueLat = a.length > 2 ? Double.parseDouble(a[2]) : 40;
        double botLat = a.length > 3 ? Double.parseDouble(a[3]) : 25;
        double snap = a.length > 4 ? Double.parseDouble(a[4]) : 0.03;
        double inc = a.length > 5 ? Double.parseDouble(a[5]) : 0.03;
        String dump = a.length > 6 ? a[6] : null;
        int wins = 0;
        double sumLat = 0;
        int s0 = Integer.getInteger("seed", 1);
        for (int s = s0; s < s0 + seeds; s++) {
            Result r = run(s, target, trueLat, botLat, snap, inc, s == 1 ? dump : null, seeds == 1);
            if (!r.over && r.score >= target) wins++;
            sumLat += r.finalLatency;
            System.out.printf("seed %2d: этажей %2d%s  perfect %2d  |ошибка| ср %.2f px, макс %.2f px  задержка бота %.1f мс  (%.0f с игры)%n",
                    s, r.score, r.over ? " ПРОИГРЫШ" : "", r.perfects, r.meanAbsErrPx, r.maxAbsErrPx, r.finalLatency, r.seconds);
        }
        System.out.printf("ИТОГ: %d/%d игр дошли до %d этажей; средняя выученная задержка %.1f мс (истинная ≈ %.1f мс + квантование кадра)%n",
                wins, seeds, target, sumLat / seeds, trueLat);
    }

    static Result run(long seed, int target, double trueLatMs, double botLatMs, double snap, double inc,
                      String dumpDir, boolean verbose) throws Exception {
        int W = 540, H = 1170;
        GameSim sim = new GameSim(W, H, seed * 7919);
        sim.snapTol = snap;
        sim.speedInc = inc;
        BotCore.Config cfg = new BotCore.Config();
        cfg.latencyMs = (float) botLatMs;
        BotCore bot = new BotCore(cfg);
        Random rnd = new Random(seed);
        double fps = 60, dt = 1 / fps;
        double pipeline = 0.014;             // кадр доходит до бота через ~14 мс
        PriorityQueue<Double> pending = new PriorityQueue<>();
        int maxFrames = (int) (fps * 60 * 4);
        int f;
        int dumped = 0;
        long procNs = 0;
        String lastEv = "";
        for (f = 0; f < maxFrames && !sim.over && sim.score < target; f++) {
            double T = f * dt;
            sim.advanceTo(T);
            while (!pending.isEmpty() && pending.peek() <= T) {
                pending.poll();
                int before = sim.score;
                sim.tap();
                if (verbose && sim.score > before) {
                    double e = sim.errs.get(sim.errs.size() - 1) * sim.pxPerUnit();
                    System.out.printf("  t=%6.2f  этаж %2d  ошибка %+6.2f px  задержка бота %.1f мс%n", T, sim.score, e, cfg.latencyMs);
                }
            }
            int[] px = sim.render();
            long tF = (long) (T * 1e9), now = (long) ((T + pipeline) * 1e9);
            long t0 = System.nanoTime();
            long fire = bot.process(px, W, H, tF, now);
            procNs += System.nanoTime() - t0;
            if (verbose && !bot.lastEvent.equals(lastEv)) {
                lastEv = bot.lastEvent;
                if (T < 60) System.out.printf("      %6.3f  %s  [e=%.1f v=%.0f l=%d r=%d L=%.0f R=%.0f]%n", T, lastEv, bot.lastE, bot.lastV, bot.lastL, bot.lastR, bot.getL(), bot.getR());
            }
            if (fire >= 0) {
                double ft = Math.max(fire / 1e9, T + pipeline);
                double reg = ft + trueLatMs / 1000 + rnd.nextGaussian() * 0.005;
                pending.add(reg);
            }
            if (dumpDir != null && dumped < 400 && T >= DUMP_FROM && T <= DUMP_TO) {
                dump(sim, bot, dumpDir, f);
                dumped++;
            }
        }
        Result r = new Result();
        r.score = sim.score; r.over = sim.over; r.perfects = sim.perfects; r.seconds = f * dt;
        double s = 0, m = 0;
        for (double e : sim.errs) { double p = Math.abs(e) * sim.pxPerUnit(); s += p; m = Math.max(m, p); }
        r.meanAbsErrPx = sim.errs.isEmpty() ? 0 : s / sim.errs.size();
        r.maxAbsErrPx = m;
        r.finalLatency = cfg.latencyMs;
        if (verbose) System.out.printf("  обработка кадра в среднем %.2f мс%n", procNs / 1e6 / Math.max(1, f));
        return r;
    }

    static void dump(GameSim sim, BotCore bot, String dir, int f) throws Exception {
        BufferedImage src = sim.image();
        BufferedImage im = new BufferedImage(src.getWidth(), src.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = im.createGraphics();
        g.drawImage(src, 0, 0, null);
        if (bot.getState() == BotCore.State.TRACK) {
            g.setColor(Color.GREEN);
            g.drawLine((int) bot.getL(), 0, (int) bot.getL(), im.getHeight());
            g.drawLine((int) bot.getR(), 0, (int) bot.getR(), im.getHeight());
            g.setColor(Color.YELLOW);
            g.drawLine(bot.lastL, 300, bot.lastL, im.getHeight() - 100);
            g.drawLine(bot.lastR, 300, bot.lastR, im.getHeight() - 100);
            g.setColor(Color.CYAN);
            g.drawLine(0, bot.getYTop(), im.getWidth(), bot.getYTop());
            g.setColor(Color.ORANGE);
            g.drawLine(0, bot.getBandTop(), im.getWidth(), bot.getBandTop());
            g.drawLine(0, bot.getBandBottom(), im.getWidth(), bot.getBandBottom());
        }
        g.setColor(Color.WHITE);
        g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 16));
        g.drawString(bot.status(), 10, im.getHeight() - 20);
        g.dispose();
        new File(dir).mkdirs();
        ImageIO.write(im, "png", new File(dir, String.format("f%05d.png", f)));
    }
}
