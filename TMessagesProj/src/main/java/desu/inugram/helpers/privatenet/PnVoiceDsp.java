package desu.inugram.helpers.privatenet;

public final class PnVoiceDsp {
    public static final int SR = 16000;
    private static final int N = 1024;
    private static final int HOP = 256;
    private static final int LIFTER = 30;

    // semitone shift, wobble (semitones), warp exponent, warp bump, bump phase, wobble phase
    private static final double[][] PRESETS = {
        {-3.0, 0.4, 1.1762996968349047, 0.08, 4.871306134739815, 1.4143011531409169},
        {-4.0, 0.6, 0.7420725663440257, 0.12, 4.45755147576491, 0.5595346419514722},
    };

    public static float[] process(float[] x, int preset) {
        if (x == null || x.length < N * 2 || preset < 0 || preset >= PRESETS.length) return x;
        double[] p = PRESETS[preset];
        float[] y = shift(x, p[0], p[1], p[5]);
        float[] out = envelope(x, y, p[2], p[3], p[4]);
        float px = 0f, po = 0f;
        for (float v : x) px = Math.max(px, Math.abs(v));
        for (float v : out) po = Math.max(po, Math.abs(v));
        if (po > 1e-6f) {
            float g = px / po;
            for (int i = 0; i < out.length; i++) out[i] *= g;
        }
        return out;
    }

    private static float[] shift(float[] x, double semi, double wobble, double ph2) {
        final int L = 640, HS = 160, D = 160, STEP = 2, CL = 320;
        int n = x.length;
        float[] acc = new float[n + 2 * L];
        float[] wsum = new float[n + 2 * L];
        double[] win = new double[L];
        for (int i = 0; i < L; i++) win[i] = 0.5 - 0.5 * Math.cos(2 * Math.PI * i / L);
        float[] grain = new float[L];
        float[] best = new float[L];
        for (int o = 0; o < n + L / 2; o += HS) {
            double t = (double) o / SR;
            double r = Math.pow(2.0, (semi + wobble * Math.sin(t * 1.7 + ph2)) / 12.0);
            double span = L * r;
            int bestD = 0;
            double bestScore = -1e30;
            int outStart = o - L / 2;
            boolean haveCtx = o > L;
            for (int d = -D; d <= D; d += (haveCtx ? STEP : D * 2 + 1)) {
                double s0 = o - span / 2 + d;
                if (!haveCtx) {
                    bestD = 0;
                    break;
                }
                double score = 0, e1 = 1e-9, e2 = 1e-9;
                for (int i = 0; i < CL; i += 2) {
                    int oi = outStart + i;
                    if (oi < 0 || oi >= n) continue;
                    float ref = wsum[oi + L] > 1e-3f ? acc[oi + L] / wsum[oi + L] : 0f;
                    float c = sample(x, s0 + i * r);
                    score += ref * c;
                    e1 += ref * ref;
                    e2 += c * c;
                }
                score = score / Math.sqrt(e1 * e2);
                if (score > bestScore) {
                    bestScore = score;
                    bestD = d;
                }
            }
            double s0 = o - span / 2 + bestD;
            for (int i = 0; i < L; i++) {
                int oi = outStart + i;
                if (oi < -L || oi >= n + L) continue;
                float v = sample(x, s0 + i * r);
                acc[oi + L] += (float) (v * win[i]);
                wsum[oi + L] += (float) win[i];
            }
        }
        float[] y = new float[n];
        for (int i = 0; i < n; i++) {
            float w = wsum[i + L];
            y[i] = w > 1e-3f ? acc[i + L] / w : 0f;
        }
        return y;
    }

    private static float sample(float[] x, double pos) {
        int i = (int) Math.floor(pos);
        if (i < 1 || i + 2 >= x.length) {
            return (i >= 0 && i < x.length) ? x[i] : 0f;
        }
        double f = pos - i;
        double a = x[i - 1], b = x[i], c = x[i + 1], d = x[i + 2];
        return (float) (b + 0.5 * f * (c - a + f * (2 * a - 5 * b + 4 * c - d + f * (3 * (b - c) + d - a))));
    }

    private static float[] envelope(float[] orig, float[] sh, double a, double k, double ph) {
        int n = orig.length;
        int bins = N / 2 + 1;
        double[] win = new double[N];
        for (int i = 0; i < N; i++) win[i] = 0.5 - 0.5 * Math.cos(2 * Math.PI * i / N);
        double[] wmap = new double[bins];
        double prev = 0;
        for (int b = 0; b < bins; b++) {
            double fr = (double) b / (bins - 1);
            double w = Math.pow(fr, a) + k * Math.sin(Math.PI * fr * 2.2 + ph) * fr * (1 - fr) * 2;
            w = Math.min(1.0, Math.max(0.0, w));
            if (w < prev) w = prev;
            prev = w;
            wmap[b] = w * (bins - 1);
        }
        float[] out = new float[n + N];
        float[] wsum = new float[n + N];
        double[] ro = new double[N], io = new double[N], ry = new double[N], iy = new double[N];
        double[] eo = new double[bins], ey = new double[bins], tg = new double[bins];
        double[] ru = new double[N], iu = new double[N];
        for (int s = -N + HOP; s < n; s += HOP) {
            for (int i = 0; i < N; i++) {
                int idx = s + i;
                double vo = 0, vy = 0;
                if (idx >= 0 && idx < n) {
                    vo = orig[idx] * win[i];
                    vy = sh[idx] * win[i];
                }
                ro[i] = vo; io[i] = 0; ry[i] = vy; iy[i] = 0;
            }
            fft(ro, io, false);
            fft(ry, iy, false);
            cepEnv(ro, io, eo);
            cepEnv(ry, iy, ey);
            for (int b = 0; b < bins; b++) {
                double pos = wmap[b];
                int i0 = (int) pos;
                if (i0 >= bins - 1) i0 = bins - 2;
                double f = pos - i0;
                tg[b] = Math.exp((1 - f) * Math.log(eo[i0] + 1e-12) + f * Math.log(eo[i0 + 1] + 1e-12));
            }
            for (int b = 0; b < bins; b++) {
                double g = tg[b] / (ey[b] + 1e-12);
                if (g > 8) g = 8;
                if (g < 0.125) g = 0.125;
                ru[b] = ry[b] * g;
                iu[b] = iy[b] * g;
            }
            for (int b = bins; b < N; b++) {
                ru[b] = ru[N - b];
                iu[b] = -iu[N - b];
            }
            fft(ru, iu, true);
            for (int i = 0; i < N; i++) {
                int idx = s + i;
                if (idx < 0 || idx >= n) continue;
                out[idx] += (float) (ru[i] * win[i]);
                wsum[idx] += (float) (win[i] * win[i]);
            }
        }
        float[] res = new float[n];
        for (int i = 0; i < n; i++) res[i] = wsum[i] > 1e-3f ? out[i] / wsum[i] : 0f;
        return res;
    }

    private static final double[] cr = new double[N], ci = new double[N];

    private static synchronized void cepEnv(double[] re, double[] im, double[] env) {
        int bins = N / 2 + 1;
        for (int b = 0; b < bins; b++) {
            cr[b] = Math.log(Math.sqrt(re[b] * re[b] + im[b] * im[b]) + 1e-6);
            ci[b] = 0;
        }
        for (int b = bins; b < N; b++) {
            cr[b] = cr[N - b];
            ci[b] = 0;
        }
        fft(cr, ci, true);
        for (int i = LIFTER; i < N - LIFTER + 1; i++) {
            cr[i] = 0;
            ci[i] = 0;
        }
        fft(cr, ci, false);
        for (int b = 0; b < bins; b++) env[b] = Math.exp(cr[b]);
    }

    private static double[] cosT, sinT;

    private static synchronized void initTables() {
        if (cosT != null) return;
        cosT = new double[N / 2];
        sinT = new double[N / 2];
        for (int i = 0; i < N / 2; i++) {
            cosT[i] = Math.cos(2 * Math.PI * i / N);
            sinT[i] = Math.sin(2 * Math.PI * i / N);
        }
    }

    // in place; inverse divides by N
    private static void fft(double[] re, double[] im, boolean inverse) {
        initTables();
        int n = N;
        for (int i = 1, j = 0; i < n; i++) {
            int bit = n >> 1;
            for (; (j & bit) != 0; bit >>= 1) j ^= bit;
            j ^= bit;
            if (i < j) {
                double t = re[i]; re[i] = re[j]; re[j] = t;
                t = im[i]; im[i] = im[j]; im[j] = t;
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            int half = len >> 1, stepT = n / len;
            for (int i = 0; i < n; i += len) {
                for (int j = 0, ti = 0; j < half; j++, ti += stepT) {
                    double wr = cosT[ti], wi = inverse ? sinT[ti] : -sinT[ti];
                    int u = i + j, v = u + half;
                    double xr = re[v] * wr - im[v] * wi;
                    double xi = re[v] * wi + im[v] * wr;
                    re[v] = re[u] - xr; im[v] = im[u] - xi;
                    re[u] += xr; im[u] += xi;
                }
            }
        }
        if (inverse) {
            for (int i = 0; i < n; i++) { re[i] /= n; im[i] /= n; }
        }
    }

    public static void main(String[] args) throws Exception {
        byte[] b = java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(args[0]));
        int off = 44;
        float[] x = new float[(b.length - off) / 2];
        for (int i = 0; i < x.length; i++) x[i] = (short) ((b[off + 2 * i] & 0xff) | (b[off + 2 * i + 1] << 8)) / 32768f;
        long t0 = System.nanoTime();
        float[] y = process(x, Integer.parseInt(args[2]));
        System.err.println("ms " + (System.nanoTime() - t0) / 1e6);
        byte[] o = new byte[44 + y.length * 2];
        System.arraycopy(b, 0, o, 0, 44);
        int dl = y.length * 2;
        o[40] = (byte) dl; o[41] = (byte) (dl >> 8); o[42] = (byte) (dl >> 16); o[43] = (byte) (dl >> 24);
        int rl = 36 + dl;
        o[4] = (byte) rl; o[5] = (byte) (rl >> 8); o[6] = (byte) (rl >> 16); o[7] = (byte) (rl >> 24);
        for (int i = 0; i < y.length; i++) {
            int v = Math.max(-32768, Math.min(32767, Math.round(y[i] * 32767f)));
            o[44 + 2 * i] = (byte) v; o[45 + 2 * i] = (byte) (v >> 8);
        }
        java.nio.file.Files.write(java.nio.file.Paths.get(args[1]), o);
    }
}
