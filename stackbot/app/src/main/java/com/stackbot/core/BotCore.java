package com.stackbot.core;

import java.util.Arrays;

/**
 * Ядро бота: зрение + расчёт момента тапа. Чистая Java без зависимостей от Android,
 * поэтому один и тот же код работает и в симуляторе на ПК, и в приложении.
 *
 * Идея:
 *  1. Фон — вертикальный градиент (в одной строке цвет одинаковый). Цвет фона каждой строки
 *     берём по пикселям у левого и правого краёв экрана.
 *  2. После тапа ждём, пока камера доедет и башня замрёт (SETTLE). Неподвижные объекты в полосе
 *     вокруг верха башни = башня. Запоминаем их маску и пиксели, меряем верхнюю коробку:
 *     L и R — экранные X её левого и правого вертикальных рёбер.
 *  3. Ключевое наблюдение: летящая коробка отличается от идеальной позиции только сдвигом вдоль
 *     одной оси, а обе изометрические оси меняют экранный X. Значит "ровно над башней" =
 *     "X-границы летящей коробки совпали с L и R". Высоту и наклон диагонали можно не учитывать.
 *  4. TRACK: летящая коробка = всё, что не фон и не неизменная башня. Её X-границы l, r дают
 *     ошибку e = ((l-L)+(r-R))/2. По последним кадрам линейно оцениваем скорость, предсказываем
 *     момент e=0 и тапаем раньше на величину задержки ввода.
 *  5. Ширина летящей коробки обязана совпасть с R-L (это та же коробка). Если не совпала —
 *     перебираем другие кандидаты рёбер; пока ширина не подтверждена, не тапаем.
 *  6. После приземления меряем, сколько срезалось, и подстраиваем задержку (автокалибровка).
 *
 * Пиксель: любой порядок каналов, по 8 бит в младших 24 битах int (альфа игнорируется).
 */
public final class BotCore {

    public static final class Config {
        /** Зона анализа по высоте (доли экрана): выше — счёт и кнопки, ниже — жестовая полоска. */
        public float roiTop = 0.28f;
        public float roiBottom = 0.965f;
        /** Полоса вокруг верха башни (доли ширины кадра): сколько выше и ниже верхней точки. */
        public float bandUp = 0.22f;
        public float bandDown = 0.26f;
        /** Порог отличия от фона (|dR|+|dG|+|dB|). */
        public int fgThr = 45;
        /** Порог "пиксель башни изменился". */
        public int changeThr = 45;
        /** Порог движения между кадрами. */
        public int motionThr = 30;
        /** Задержка от команды тапа до его обработки игрой, мс. Подстраивается сама. */
        public volatile float latencyMs = 45f;
        public volatile boolean autoLatency = true;
        public float autoGain = 0.35f;
        /** Максимальная поправка задержки за один тап, мс. */
        public float autoMaxStepMs = 8f;
        /** Если опоздали, тапаем только если ожидаемая ошибка меньше этой доли ширины коробки. */
        public float lateTolFrac = 0.012f;
        /** Пауза после тапа перед поиском новой башни, мс. */
        public long minSettleMs = 150;
        /** Минимальная площадь объекта (доля кадра). */
        public float minAreaFrac = 0.0015f;
    }

    public enum State { SETTLE, TRACK }

    public final Config cfg;

    // ---- кадр ----
    private int w, h, y0, y1, b0, b1;
    private boolean bandLocked;
    private int[] prev, bg, bgPrev, rs, labels, stack, lx, rx;
    private byte[] mask, sMask;
    private final int[] sampleX = new int[6];
    private final int[] tmpL = new int[3], tmpR = new int[3];
    private boolean hasPrev, bgPrevValid;
    private int sCount;

    // ---- компоненты ----
    private int nComp;
    private int[] cArea = new int[256], cMinX = new int[256], cMaxX = new int[256],
            cMinY = new int[256], cMaxY = new int[256], cExtra = new int[256];
    private boolean[] cSel = new boolean[256], cStatic = new boolean[256];

    // ---- исключённая зона (наша панель), координаты кадра ----
    private int exX0 = -1, exY0, exX1, exY1;

    // ---- состояние ----
    private volatile State state = State.SETTLE;
    private long tapAt = Long.MIN_VALUE / 4, settleSince;
    private long lastFrameT;
    private double frameDt = 16.7e6;

    // геометрия верхней коробки + кандидаты рёбер
    private volatile float L, R;
    private volatile int yTop = -1;
    private final int[] candL = new int[4], candR = new int[4];
    private int nCandL, nCandR;
    private boolean validated;
    private int mismatch, bigChange;
    private final float[] wmHist = new float[3];
    private int nWm;

    // стабильность при поиске башни
    private int stableCount, candTop, candLeft, candRight, candArea;

    // трекинг
    private final long[] tb = new long[8];
    private final float[] eb = new float[8];
    private int nb;
    private long lastSeen, trackSince;

    // калибровка
    private boolean pendingCal;
    private float calL, calR, calV;
    private boolean haveOld;
    private float oldL, oldR, lastTapSpeed;

    // ---- для отображения ----
    public volatile int placed, taps;
    public volatile float lastE, lastV, lastDelta;
    public volatile int lastL = -1, lastR = -1;
    public volatile String lastEvent = "";

    public BotCore(Config cfg) { this.cfg = cfg; }

    public State getState() { return state; }
    public float getL() { return L; }
    public float getR() { return R; }
    public int getYTop() { return yTop; }
    public int getBandTop() { return b0; }
    public int getBandBottom() { return b1; }
    public boolean isValidated() { return validated; }

    /** Прямоугольник, который надо игнорировать (панель бота), в координатах кадра. */
    public synchronized void setExclusion(int x0, int y0, int x1, int y1) {
        exX0 = x0; exY0 = y0; exX1 = x1; exY1 = y1;
    }

    public synchronized void reset() {
        state = State.SETTLE;
        tapAt = Long.MIN_VALUE / 4;
        settleSince = lastFrameT;
        hasPrev = false; bgPrevValid = false; bandLocked = false;
        b0 = y0; b1 = y1;
        stableCount = 0; nb = 0; pendingCal = false; yTop = -1; validated = false;
        haveOld = false; lastTapSpeed = 0;
        lastEvent = "старт";
    }

    /**
     * Обработать кадр.
     * @param tFrame момент показа кадра, нс (часы System.nanoTime)
     * @param now    текущее время, нс (те же часы)
     * @return момент (нс), в который нужно тапнуть, или -1
     */
    public synchronized long process(int[] px, int width, int height, long tFrame, long now) {
        ensure(width, height);
        if (lastFrameT != 0) {
            long d = tFrame - lastFrameT;
            if (d > 4_000_000L && d < 100_000_000L) frameDt = frameDt * 0.9 + d * 0.1;
        }
        lastFrameT = tFrame;
        computeBackground(px);
        long tap = -1;
        if (state == State.SETTLE) settle(px, tFrame, now);
        else tap = track(px, tFrame, now);
        System.arraycopy(px, 0, prev, 0, w * h);
        hasPrev = true;
        return tap;
    }

    // =====================================================================================

    private void ensure(int width, int height) {
        if (width == w && height == h && prev != null) return;
        w = width; h = height;
        int n = w * h;
        prev = new int[n]; rs = new int[n]; labels = new int[n]; stack = new int[n];
        mask = new byte[n]; sMask = new byte[n];
        bg = new int[h]; bgPrev = new int[h]; lx = new int[h]; rx = new int[h];
        y0 = Math.max(0, (int) (cfg.roiTop * h));
        y1 = Math.min(h, (int) (cfg.roiBottom * h));
        float[] fr = {0.015f, 0.028f, 0.04f};
        for (int k = 0; k < 3; k++) {
            sampleX[k] = Math.round(fr[k] * (w - 1));
            sampleX[3 + k] = Math.round((1f - fr[k]) * (w - 1));
        }
        reset();
    }

    private boolean excluded(int x, int y) {
        return exX0 >= 0 && x >= exX0 && x < exX1 && y >= exY0 && y < exY1;
    }

    static int dist(int a, int b) {
        return Math.abs((a & 255) - (b & 255))
                + Math.abs(((a >> 8) & 255) - ((b >> 8) & 255))
                + Math.abs(((a >> 16) & 255) - ((b >> 16) & 255));
    }

    private static int med3(int a, int b, int c) {
        return Math.max(Math.min(a, b), Math.min(Math.max(a, b), c));
    }

    private static int median(int[] v, int n) {
        if (n == 1) return v[0];
        if (n == 2) return avg(v[0], v[1]);
        int r = med3(v[0] & 255, v[1] & 255, v[2] & 255);
        int g = med3((v[0] >> 8) & 255, (v[1] >> 8) & 255, (v[2] >> 8) & 255);
        int b = med3((v[0] >> 16) & 255, (v[1] >> 16) & 255, (v[2] >> 16) & 255);
        return r | (g << 8) | (b << 16);
    }

    private static int avg(int a, int b) {
        int r = ((a & 255) + (b & 255)) >> 1;
        int g = (((a >> 8) & 255) + ((b >> 8) & 255)) >> 1;
        int bb = (((a >> 16) & 255) + ((b >> 16) & 255)) >> 1;
        return r | (g << 8) | (bb << 16);
    }

    /** Цвет фона по строкам: медиана 3 пикселей у левого края и 3 у правого. */
    private void computeBackground(int[] px) {
        int start = Math.max(0, y0 - 40);
        for (int y = start; y < y1; y++) {
            int nl = 0, nr = 0, base = y * w;
            for (int k = 0; k < 3; k++) if (!excluded(sampleX[k], y)) tmpL[nl++] = px[base + sampleX[k]];
            for (int k = 3; k < 6; k++) if (!excluded(sampleX[k], y)) tmpR[nr++] = px[base + sampleX[k]];
            int cl = nl > 0 ? median(tmpL, nl) : -1;
            int cr = nr > 0 ? median(tmpR, nr) : -1;
            int c;
            if (cl >= 0 && cr >= 0) {
                if (dist(cl, cr) <= cfg.fgThr / 2) c = avg(cl, cr);
                else {
                    // один край закрыт коробкой — берём тот, что ближе к фону прошлого кадра / строки выше
                    int ref = bgPrevValid ? bgPrev[y] : (y > start ? bg[y - 1] : -1);
                    if (ref < 0) c = cr;
                    else c = dist(cl, ref) <= dist(cr, ref) ? cl : cr;
                }
            } else if (cl >= 0) c = cl;
            else if (cr >= 0) c = cr;
            else c = y > start ? bg[y - 1] : 0;
            bg[y] = c;
        }
        System.arraycopy(bg, 0, bgPrev, 0, h);
        bgPrevValid = true;
    }

    // ---------------------------------------------------------------- компоненты связности

    private void growComp() {
        int n = cArea.length * 2;
        cArea = Arrays.copyOf(cArea, n); cMinX = Arrays.copyOf(cMinX, n); cMaxX = Arrays.copyOf(cMaxX, n);
        cMinY = Arrays.copyOf(cMinY, n); cMaxY = Arrays.copyOf(cMaxY, n); cExtra = Arrays.copyOf(cExtra, n);
        cSel = Arrays.copyOf(cSel, n); cStatic = Arrays.copyOf(cStatic, n);
    }

    /** 4-связные компоненты маски в полосе [b0, b1). */
    private void labelMask() {
        Arrays.fill(labels, b0 * w, b1 * w, 0);
        nComp = 0;
        for (int y = b0; y < b1; y++) {
            int base = y * w;
            for (int x = 0; x < w; x++) {
                int i = base + x;
                if (mask[i] == 0 || labels[i] != 0) continue;
                int id = ++nComp;
                if (id >= cArea.length) growComp();
                cArea[id] = 0; cExtra[id] = 0; cSel[id] = false; cStatic[id] = false;
                cMinX[id] = x; cMaxX[id] = x; cMinY[id] = y; cMaxY[id] = y;
                int sp = 0;
                stack[sp++] = i; labels[i] = id;
                while (sp > 0) {
                    int j = stack[--sp];
                    int jy = j / w, jx = j - jy * w;
                    cArea[id]++;
                    if (jx < cMinX[id]) cMinX[id] = jx;
                    if (jx > cMaxX[id]) cMaxX[id] = jx;
                    if (jy < cMinY[id]) cMinY[id] = jy;
                    if (jy > cMaxY[id]) cMaxY[id] = jy;
                    if (jx > 0 && mask[j - 1] != 0 && labels[j - 1] == 0) { labels[j - 1] = id; stack[sp++] = j - 1; }
                    if (jx < w - 1 && mask[j + 1] != 0 && labels[j + 1] == 0) { labels[j + 1] = id; stack[sp++] = j + 1; }
                    if (jy > b0 && mask[j - w] != 0 && labels[j - w] == 0) { labels[j - w] = id; stack[sp++] = j - w; }
                    if (jy < b1 - 1 && mask[j + w] != 0 && labels[j + w] == 0) { labels[j + w] = id; stack[sp++] = j + w; }
                }
            }
        }
    }

    private int minArea() { return Math.max(30, (int) (cfg.minAreaFrac * w * h)); }

    // ---------------------------------------------------------------- SETTLE: ищем неподвижную башню

    private void settle(int[] px, long tFrame, long now) {
        if (now - tapAt < cfg.minSettleMs * 1_000_000L || !hasPrev) { stableCount = 0; return; }
        // долго не находим башню в полосе — расширяем поиск на весь экран (например, новая игра)
        if (bandLocked && tFrame - settleSince > 3_000_000_000L) {
            bandLocked = false; b0 = y0; b1 = y1;
        }
        for (int y = b0; y < b1; y++) {
            int base = y * w, b = bg[y];
            for (int x = 0; x < w; x++) {
                int i = base + x;
                mask[i] = (byte) ((!excluded(x, y) && dist(px[i], b) > cfg.fgThr) ? 1 : 0);
            }
        }
        labelMask();
        for (int i = b0 * w, e = b1 * w; i < e; i++) {
            int id = labels[i];
            if (id > 0 && dist(px[i], prev[i]) > cfg.motionThr) cExtra[id]++;
        }
        int minA = minArea();
        int best = -1;
        for (int c = 1; c <= nComp; c++) {
            cStatic[c] = cArea[c] >= 8 && cExtra[c] <= Math.max(2, cArea[c] / 2000);
            if (cStatic[c] && cArea[c] >= minA && (best < 0 || cArea[c] > cArea[best])) best = c;
        }
        if (best < 0) { stableCount = 0; lastEvent = "жду башню"; return; }
        // башня = крупнейший неподвижный объект + касающиеся его неподвижные куски (наклейки, надписи)
        int top = cMinY[best], left = cMinX[best], right = cMaxX[best], area = 0;
        for (int c = 1; c <= nComp; c++) {
            boolean near = cMaxX[c] >= cMinX[best] - 4 && cMinX[c] <= cMaxX[best] + 4
                    && cMaxY[c] >= cMinY[best] - 4 && cMinY[c] <= cMaxY[best] + 4;
            cSel[c] = c == best || (cStatic[c] && near);
            if (cSel[c]) {
                area += cArea[c];
                top = Math.min(top, cMinY[c]); left = Math.min(left, cMinX[c]); right = Math.max(right, cMaxX[c]);
            }
        }
        if (stableCount > 0 && Math.abs(top - candTop) <= 1 && Math.abs(left - candLeft) <= 1
                && Math.abs(right - candRight) <= 1 && Math.abs(area - candArea) <= area / 100 + 3) {
            stableCount++;
        } else {
            stableCount = 1;
        }
        candTop = top; candLeft = left; candRight = right; candArea = area;
        if (stableCount < 3) { lastEvent = "башня замирает"; return; }
        // башня не может внезапно стать в разы меньше: значит, видна лишь её часть (остальное слилось с коробкой)
        if (bandLocked && sCount > 0 && area < 0.6f * sCount) { stableCount = 0; lastEvent = "башня закрыта коробкой"; return; }
        if (!computeGeometry(top)) { stableCount = 0; lastEvent = "не нашёл рёбра"; return; }

        // эталон: все неподвижные объекты полосы (башня и прочее), их пиксели
        Arrays.fill(sMask, (byte) 0);
        sCount = 0;
        for (int i = b0 * w, e = b1 * w; i < e; i++) {
            int id = labels[i];
            if (id > 0 && cStatic[id]) { sMask[i] = 1; sCount++; }
        }
        System.arraycopy(px, 0, rs, 0, w * h);

        // полоса вокруг верха башни: дальше работаем только в ней
        int nb0 = Math.max(y0, top - (int) (cfg.bandUp * w));
        int nb1 = Math.min(y1, top + (int) (cfg.bandDown * w));
        if (!bandLocked || Math.abs(nb0 - b0) > 6 || Math.abs(nb1 - b1) > 6) {
            boolean inside = nb0 >= b0 && nb1 <= b1;   // новая полоса внутри уже посчитанной зоны
            b0 = nb0; b1 = nb1; bandLocked = true;
            if (!inside) { stableCount = 0; return; }  // иначе пересчитаем на следующем кадре
        }
        sCount = 0;
        for (int i = b0 * w, e = b1 * w; i < e; i++) if (sMask[i] != 0) sCount++;
        state = State.TRACK;
        validated = false; mismatch = 0; bigChange = 0; nWm = 0;
        nb = 0;
        lastSeen = tFrame; trackSince = tFrame;
        lastEvent = "башня: L=" + (int) L + " R=" + (int) R;
    }

    /**
     * Кандидаты рёбер верхней коробки: строки, где левый/правый край силуэта перестаёт
     * расширяться и идёт вертикально. Первый кандидат — обычно правильный; если крышка
     * коробки цвета фона, первым может оказаться край наклейки — это потом исправит проверка ширины.
     */
    private boolean computeGeometry(int top) {
        int end = Math.min(b1 - 1, top + (int) (0.6f * w));
        for (int y = top; y <= end; y++) {
            int base = y * w, a = -1, b = -1;
            for (int x = 0; x < w; x++) { int id = labels[base + x]; if (id > 0 && cSel[id]) { a = x; break; } }
            if (a >= 0) for (int x = w - 1; x >= a; x--) { int id = labels[base + x]; if (id > 0 && cSel[id]) { b = x; break; } }
            lx[y] = a; rx[y] = b;
        }
        nCandL = findPlateaus(lx, top, end, -1, candL);
        nCandR = findPlateaus(rx, top, end, +1, candR);
        if (nCandL == 0 || nCandR == 0) return false;
        if (candR[0] - candL[0] < 10) return false;
        L = candL[0]; R = candR[0]; yTop = top;
        return true;
    }

    private int findPlateaus(int[] p, int from, int to, int sign, int[] out) {
        int n = 0;
        int y = from + 1;
        while (y + 4 <= to && n < out.length) {
            if (p[y] >= 0 && p[y + 1] >= 0 && p[y + 2] >= 0 && p[y + 3] >= 0 && p[y + 4] >= 0
                    && sign * (p[y + 1] - p[y]) <= 1 && sign * (p[y + 4] - p[y]) <= 1) {
                int v = med3(p[y], p[y + 1], p[y + 2]);
                boolean dup = false;
                for (int k = 0; k < n; k++) if (Math.abs(out[k] - v) <= 2) dup = true;
                if (!dup) out[n++] = v;
                // пропускаем всё плато
                while (y + 4 <= to && p[y + 4] >= 0 && Math.abs(p[y + 4] - p[y]) <= 1) y++;
                y += 4;
            } else y++;
        }
        return n;
    }

    /**
     * Ширина летящей коробки не совпала с R-L: подбираем рёбра заново.
     * 1) пара из кандидатов силуэта; 2) если прошлая коробка срезалась "сзади", её ребро не видно
     * на силуэте (из-за него торчит нижняя коробка) — тогда проверяем две гипотезы "срез слева /
     * срез справа" и выбираем ту, где на картинке есть вертикальное ребро.
     */
    private boolean repick(float wm, float tol) {
        float bestErr = Float.MAX_VALUE;
        int bl = -1, br = -1;
        for (int i = 0; i < nCandL; i++)
            for (int j = 0; j < nCandR; j++) {
                float err = Math.abs((candR[j] - candL[i]) - wm) + 0.5f * (i + j);
                if (err < bestErr) { bestErr = err; bl = candL[i]; br = candR[j]; }
            }
        if (bl >= 0 && Math.abs((br - bl) - wm) <= tol) {
            L = bl; R = br;
            lastEvent = "уточнил рёбра: L=" + bl + " R=" + br;
            return true;
        }
        if (haveOld) {
            float d = (oldR - oldL) - wm;
            // такой срез правдоподобен, только если промах прошлого тапа мог быть таким большим
            float maxCut = lastTapSpeed * 0.1f + 6f;
            if (d > tol && d <= maxCut) {
                int xa = Math.round(oldL + d), xb = Math.round(oldR - d);
                int ya = Math.max(b0, yTop), yb = Math.min(b1 - 1, yTop + (int) (0.6f * (oldR - oldL)));
                int ra = vEdgeRun(xa, ya, yb), rb = vEdgeRun(xb, ya, yb);
                if (Math.max(ra, rb) >= 4 && ra != rb) {
                    if (ra > rb) { L = xa; R = oldR; } else { L = oldL; R = xb; }
                    lastEvent = "срез: L=" + (int) L + " R=" + (int) R;
                    return true;
                }
            }
        }
        return false;
    }

    /** Самая длинная серия строк с резким перепадом цвета поперёк столбца x (±1) на эталонном кадре. */
    private int vEdgeRun(int x, int yA, int yB) {
        int best = 0, run = 0;
        for (int y = yA; y <= yB; y++) {
            boolean edge = false;
            for (int dx = -1; dx <= 1 && !edge; dx++) {
                int xx = x + dx;
                if (xx - 2 < 0 || xx + 2 >= w) continue;
                if (dist(rs[y * w + xx - 2], rs[y * w + xx + 2]) > cfg.fgThr) edge = true;
            }
            run = edge ? run + 1 : 0;
            if (run > best) best = run;
        }
        return best;
    }

    /** Насколько срезалась коробка → поправка задержки. */
    private void calibrate() {
        pendingCal = false;
        float dl = L - calL, dr = R - calR, tol = 1.2f;
        float delta;
        if (Math.abs(dl) <= tol && Math.abs(dr) <= tol) delta = 0;
        else if (Math.abs(dr) <= tol && dl > tol) delta = dl;      // остановилась правее
        else if (Math.abs(dl) <= tol && dr < -tol) delta = dr;     // остановилась левее
        else return;
        lastDelta = delta;
        if (delta != 0 && cfg.autoLatency && Math.abs(calV) > 5) {
            double lateS = delta / calV;           // > 0 — тапнули поздно
            if (Math.abs(lateS) < 0.12) {
                float step = (float) (cfg.autoGain * lateS * 1000.0);
                step = Math.max(-cfg.autoMaxStepMs, Math.min(cfg.autoMaxStepMs, step));
                float nl = cfg.latencyMs + step;
                cfg.latencyMs = Math.max(0f, Math.min(250f, nl));
            }
        }
    }

    // ---------------------------------------------------------------- TRACK: ведём коробку и ловим момент

    private void toSettle(String why) {
        state = State.SETTLE; stableCount = 0; nb = 0; settleSince = lastFrameT; lastEvent = why;
    }

    private long track(int[] px, long tFrame, long now) {
        for (int y = b0; y < b1; y++) {
            int base = y * w, b = bg[y];
            for (int x = 0; x < w; x++) {
                int i = base + x, p = px[i];
                boolean m = dist(p, b) > cfg.fgThr;
                if (m && sMask[i] != 0) m = dist(p, rs[i]) > cfg.changeThr;
                mask[i] = (byte) (m && !excluded(x, y) ? 1 : 0);
            }
        }
        labelMask();
        int minA = minArea();
        int best = -1;
        for (int c = 1; c <= nComp; c++) if (cArea[c] >= minA / 2 && (best < 0 || cArea[c] > cArea[best])) best = c;

        // часть башни стала фоном (вне летящей коробки): камера сдвинулась уже после того,
        // как мы башню запомнили — запоминаем заново
        if (sCount > 0) {
            // зона летящей коробки: все заметные куски + запас вверх (крышка может быть цвета фона)
            int bx0 = w, bx1 = -1, by0 = h, by1 = -1;
            for (int c = 1; c <= nComp; c++) {
                if (cArea[c] < 20) continue;
                bx0 = Math.min(bx0, cMinX[c]); bx1 = Math.max(bx1, cMaxX[c]);
                by0 = Math.min(by0, cMinY[c]); by1 = Math.max(by1, cMaxY[c]);
            }
            if (bx1 >= 0) { by0 -= (int) (0.6f * (bx1 - bx0)); bx0 -= 3; bx1 += 3; by1 += 3; }
            int vanished = 0;
            for (int y = b0; y < b1; y++) {
                int base = y * w, b = bg[y];
                boolean rowIn = y >= by0 && y <= by1;
                for (int x = 0; x < w; x++) {
                    int i = base + x;
                    if (sMask[i] == 0 || (rowIn && x >= bx0 && x <= bx1)) continue;
                    if (dist(px[i], b) <= cfg.fgThr) vanished++;
                }
            }
            if (vanished > Math.max(50, 0.05f * sCount)) {
                if (++bigChange >= 3) { toSettle("башня сдвинулась"); return -1; }
            } else bigChange = 0;
        }
        if (best < 0 || tFrame - lastSeen > 4_000_000_000L) {
            nb = 0;
            if (tFrame - lastSeen > 4_000_000_000L) toSettle("коробка не видна");
            return -1;
        }
        // присоединяем куски той же коробки
        int l = cMinX[best], r = cMaxX[best], top = cMinY[best], bot = cMaxY[best];
        for (int c = 1; c <= nComp; c++) {
            if (c == best || cArea[c] < 8) continue;
            if (cMaxX[c] >= cMinX[best] - 3 && cMinX[c] <= cMaxX[best] + 3
                    && cMaxY[c] >= cMinY[best] - 3 && cMinY[c] <= cMaxY[best] + 3) {
                l = Math.min(l, cMinX[c]); r = Math.max(r, cMaxX[c]);
                top = Math.min(top, cMinY[c]); bot = Math.max(bot, cMaxY[c]);
            }
        }
        lastL = l; lastR = r;
        float W = R - L;
        float tolW = Math.max(3f, 0.03f * W);
        boolean clipL = l <= 1, clipR = r >= w - 2;
        float wm = r - l;
        // боковые рёбра (крайние X) у коробки на ~0.3-0.45 её ширины ниже верхней точки
        boolean cornersIn = top > b0 + 1 && top + 0.45f * Math.max(W, wm) < b1 - 2;
        boolean complete = !clipL && !clipR && cornersIn;
        if (clipL && clipR) return -1;
        if (!validated && tFrame - trackSince > 3_500_000_000L) { toSettle("не смог подтвердить рёбра"); return -1; }

        if (complete && Math.abs(wm - W) > tolW && !validated) {
            // перевыбираем рёбра только по устойчивой ширине (3 кадра подряд одинаковая)
            wmHist[nWm % 3] = wm; nWm++;
            float lo = Math.min(wmHist[0], Math.min(wmHist[1], wmHist[2]));
            float hi = Math.max(wmHist[0], Math.max(wmHist[1], wmHist[2]));
            if (nWm >= 3 && hi - lo <= 2f && repick(wm, tolW)) { W = R - L; tolW = Math.max(3f, 0.03f * W); }
            else if (++mismatch >= 20) { toSettle("размер коробки не сходится"); return -1; }
        }
        boolean widthOk = Math.abs(wm - W) <= tolW;
        if (widthOk) mismatch = 0;
        // ширина берётся по боковым рёбрам — их обрезка полосой сверху/снизу не мешает,
        // поэтому для подтверждения достаточно, чтобы коробка не упиралась в края экрана
        if (!clipL && !clipR && widthOk && !validated) {
            validated = true;
            if (pendingCal) calibrate();
        }
        float el = l - L, er = r - R, e;
        if (widthOk && !clipL && !clipR) { e = (el + er) * 0.5f; lastSeen = tFrame; }
        else if (clipL && !clipR) { e = er; lastSeen = tFrame; }
        else if (clipR && !clipL) { e = el; lastSeen = tFrame; }
        else {
            // одна граница испорчена (коробка частично за полосой / сливается) — берём ту, что согласуется с движением
            if (nb < 2) return -1;
            float pred = predict(tFrame);
            e = Math.abs(el - pred) < Math.abs(er - pred) ? el : er;
            if (Math.abs(e - pred) > Math.max(4f, 0.08f * W)) return -1;
        }

        // разворот / скачок → новая серия
        if (nb >= 2) {
            double v0 = slope();
            float d = e - eb[nb - 1];
            if (d * v0 < 0 && Math.abs(d) > 0.3f) nb = 0;
            else if (Math.abs(e - predict(tFrame)) > Math.max(4f, 0.08f * W)) nb = 0;
        } else if (nb == 1 && Math.abs(e - eb[0]) > 0.5f * W) nb = 0;
        push(tFrame, e);
        lastE = e;
        if (nb < 3 || !validated) return -1;

        double v = slope();                 // px / нс
        double vps = v * 1e9;               // px / с
        lastV = (float) vps;
        if (Math.abs(vps) < 5) return -1;
        boolean approaching = e * v < 0;
        if (!approaching && Math.abs(e) > 0.5f) return -1;
        double fit = rms(v);
        if (fit > 2.5) return -1;
        // скорость меняется от этажа к этажу плавно — резкий скачок оценки значит сбой измерения
        if (lastTapSpeed > 0 && (nb < 5 || fit > 1.5)
                && (Math.abs(vps) > 1.5 * lastTapSpeed || Math.abs(vps) < 0.6 * lastTapSpeed)) return -1;

        double tAlign = tFrame - e / v;     // когда e станет 0 (по часам показа кадров)
        long tTap = (long) (tAlign - cfg.latencyMs * 1e6);
        if (tTap > now + 1.6 * frameDt) return -1;   // успеем решить на следующем кадре
        long fire = tTap;
        if (tTap < now) {
            double errPx = Math.abs(vps) * (now - tTap) / 1e9;
            float tol = Math.max(1f, cfg.lateTolFrac * W);
            if (errPx > tol) { lastEvent = "опоздал, жду следующий проход"; return -1; }
            fire = now;
        }
        // тап!
        state = State.SETTLE;
        stableCount = 0;
        tapAt = fire;
        settleSince = tFrame;
        pendingCal = true; calL = L; calR = R; calV = (float) vps;
        haveOld = true; oldL = L; oldR = R; lastTapSpeed = (float) Math.abs(vps);
        placed = ++taps;
        nb = 0;
        lastEvent = "тап";
        return fire;
    }

    private void push(long t, float e) {
        if (nb == tb.length) {
            System.arraycopy(tb, 1, tb, 0, nb - 1);
            System.arraycopy(eb, 1, eb, 0, nb - 1);
            nb--;
        }
        tb[nb] = t; eb[nb] = e; nb++;
    }

    /** Наклон линейной регрессии e(t) по последним (до 6) точкам, px/нс. */
    private double slope() {
        int n = Math.min(nb, 6), s = nb - n;
        double t0 = tb[nb - 1], st = 0, se = 0, stt = 0, ste = 0;
        for (int i = s; i < nb; i++) {
            double t = tb[i] - t0, e = eb[i];
            st += t; se += e; stt += t * t; ste += t * e;
        }
        double den = n * stt - st * st;
        if (Math.abs(den) < 1e-6) return 0;
        return (n * ste - st * se) / den;
    }

    private float predict(long t) {
        int n = Math.min(nb, 6), s = nb - n;
        double v = slope();
        double t0 = tb[nb - 1], mt = 0, me = 0;
        for (int i = s; i < nb; i++) { mt += tb[i] - t0; me += eb[i]; }
        mt /= n; me /= n;
        return (float) (me + v * ((t - t0) - mt));
    }

    private double rms(double v) {
        int n = Math.min(nb, 6), s = nb - n;
        double t0 = tb[nb - 1], mt = 0, me = 0;
        for (int i = s; i < nb; i++) { mt += tb[i] - t0; me += eb[i]; }
        mt /= n; me /= n;
        double acc = 0;
        for (int i = s; i < nb; i++) {
            double r = eb[i] - (me + v * ((tb[i] - t0) - mt));
            acc += r * r;
        }
        return Math.sqrt(acc / n);
    }

    public String status() {
        return (state == State.TRACK ? "ловлю" : "жду") + " | тапов " + taps
                + " | задержка " + Math.round(cfg.latencyMs) + "мс"
                + (state == State.TRACK ? String.format(java.util.Locale.US, " | e=%.1f", lastE) : "")
                + " | " + lastEvent;
    }
}
