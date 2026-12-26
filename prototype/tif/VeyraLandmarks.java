// SPDX-License-Identifier: GPL-3.0-only
package local.gamesubtv.probe;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** Port of Veyra's stock audfprint analyzer (Dan Ellis, vendor/landmark.py). */
final class VeyraLandmarks {
    static final int RATE = 11025;
    static final int HOP = 256;
    private static final int FFT = 512;
    private static final int BINS = FFT / 2;
    private static final double DECAY = 1 - .01 * (70 * Math.sqrt(HOP / 352.8) / 35);
    private static final double[] WINDOW = new double[FFT];
    private static final double[] GAUSSIAN = new double[BINS];
    private static final double[] COS = new double[BINS], SIN = new double[BINS];
    private static final double[][] RESAMPLE = resampleKernels();

    static {
        for (int i = 0; i < FFT; i++) WINDOW[i] = .5 - .5 * Math.cos(2 * Math.PI * (i + 1) / (FFT + 1));
        for (int i = 0; i < BINS; i++) {
            GAUSSIAN[i] = Math.exp(-.5 * Math.pow(i / 30.0, 2));
            COS[i] = Math.cos(2 * Math.PI * i / FFT);
            SIN[i] = -Math.sin(2 * Math.PI * i / FFT);
        }
    }

    static float[] resampleStereo(short[] pcm) {
        int frames = pcm.length / 2;
        float[] result = new float[(frames * 147 + 639) / 640];
        for (int i = 0; i < result.length; i++) {
            int center = i * 640 / 147;
            double[] kernel = RESAMPLE[i * 640 % 147];
            double filtered = 0;
            for (int tap = Math.max(0, 44 - center); tap < Math.min(kernel.length, frames + 44 - center); tap++) {
                int sample = (center + tap - 44) * 2;
                filtered += (pcm[sample] + pcm[sample + 1]) * kernel[tap];
            }
            result[i] = (float) (filtered / 65536.0);
        }
        return result;
    }

    private static double[][] resampleKernels() {
        // scipy.signal.resample_poly defaults: 147/640, Kaiser beta 5, half-length 10*640.
        double[] filter = new double[12801];
        double normalization = 0;
        double kaiserScale = bessel(5);
        for (int i = -6400; i <= 6400; i++) {
            double x = i / 640.0;
            double sinc = i == 0 ? 1 : Math.sin(Math.PI * x) / (Math.PI * x);
            double position = i / 6400.0;
            double value = sinc * bessel(5 * Math.sqrt(1 - position * position)) / (640 * kaiserScale);
            filter[i + 6400] = value;
            normalization += value;
        }
        double[][] kernels = new double[147][89];
        for (int phase = 0; phase < 147; phase++) {
            for (int tap = 0; tap < 89; tap++) {
                int index = 6400 + phase - (tap - 44) * 147;
                if (index >= 0 && index < filter.length) kernels[phase][tap] = filter[index] * 147 / normalization;
            }
        }
        return kernels;
    }

    private static double bessel(double x) {
        double term = 1, sum = 1;
        for (int i = 1; i <= 18; i++) {
            term *= x * x / (4 * i * i);
            sum += term;
        }
        return sum;
    }

    static Set<Integer> query(float[] pcm) {
        Set<Integer> result = new HashSet<>();
        addHashes(pcm, 0, result);
        addHashes(pcm, HOP / 2, result);
        return result;
    }

    static void addHashes(float[] pcm, int offset, Set<Integer> result) {
        if (pcm.length - offset < FFT) return;
        double[][] spectrum = spectrum(pcm, offset);
        if (spectrum == null) return;
        int frames = spectrum.length;
        boolean[][] peaks = new boolean[frames][BINS];
        double[] start = spectrum[0].clone();
        for (int frame = 1; frame < Math.min(10, frames); frame++) {
            for (int bin = 0; bin < BINS; bin++) start[bin] = Math.max(start[bin], spectrum[frame][bin]);
        }
        double[] threshold = envelope(start);
        int[] sorted = new int[5];
        for (int frame = 0; frame < frames; frame++) {
            double[] bins = spectrum[frame];
            Arrays.fill(sorted, -1);
            for (int bin = 0; bin < BINS; bin++) {
                if (localMaximum(bins, bin) && bins[bin] > threshold[bin]) insert(sorted, bins, bin);
            }
            for (int bin : sorted) {
                if (bin < 0) break;
                peaks[frame][bin] = true;
                spread(threshold, bin, bins[bin]);
            }
            decay(threshold);
        }
        threshold = envelope(spectrum[frames - 1]);
        for (int frame = frames - 1; frame >= 0; frame--) {
            double[] bins = spectrum[frame];
            Arrays.fill(sorted, -1);
            for (int bin = 0; bin < BINS; bin++) if (peaks[frame][bin]) insert(sorted, bins, bin);
            for (int bin : sorted) {
                if (bin < 0) break;
                if (bins[bin] >= threshold[bin]) {
                    spread(threshold, bin, bins[bin]);
                    if (frame + 1 < frames) peaks[frame + 1][bin] = false;
                } else {
                    peaks[frame][bin] = false;
                }
            }
            decay(threshold);
        }
        int[][] active = new int[frames][];
        for (int frame = 0; frame < frames; frame++) {
            int count = 0;
            for (int bin = 0; bin < BINS; bin++) if (peaks[frame][bin]) sorted[count++] = bin;
            active[frame] = Arrays.copyOf(sorted, count);
        }
        for (int frame = 0; frame < frames; frame++) {
            for (int bin : active[frame]) {
                int pairs = 0;
                for (int next = frame + 2; next < Math.min(frames, frame + 63) && pairs < 3; next++) {
                    for (int target : active[next]) {
                        if (Math.abs(target - bin) >= 31) continue;
                        int hash = (bin << 12) | (((target - bin) & 63) << 6) | (next - frame);
                        result.add((frame << 20) | hash);
                        if (++pairs == 3) break;
                    }
                }
            }
        }
    }

    private static double[][] spectrum(float[] pcm, int offset) {
        int length = pcm.length - offset;
        int frames = 1 + length / HOP;
        double[][] values = new double[frames][BINS + 1];
        double[] re = new double[FFT], im = new double[FFT];
        double peak = 0;
        for (int frame = 0; frame < frames; frame++) {
            for (int i = 0; i < FFT; i++) {
                int sample = frame * HOP + i - BINS;
                if (sample < 0) sample = -sample;
                if (sample >= length) sample = 2 * length - 2 - sample;
                int reverse = Integer.reverse(i) >>> 23;
                re[reverse] = pcm[offset + sample] * WINDOW[i];
                im[reverse] = 0;
            }
            for (int span = 2; span <= FFT; span *= 2) {
                for (int first = 0; first < FFT; first += span) {
                    for (int i = 0; i < span / 2; i++) {
                        int a = first + i, b = a + span / 2, w = i * FFT / span;
                        double r = re[b] * COS[w] - im[b] * SIN[w], j = re[b] * SIN[w] + im[b] * COS[w];
                        re[b] = re[a] - r; im[b] = im[a] - j;
                        re[a] += r; im[a] += j;
                    }
                }
            }
            for (int bin = 0; bin <= BINS; bin++) {
                double value = Math.hypot(re[bin], im[bin]);
                values[frame][bin] = value;
                peak = Math.max(peak, value);
            }
        }
        if (peak == 0) return null;
        double sum = 0;
        for (double[] frame : values) {
            for (int i = 0; i <= BINS; i++) {
                frame[i] = Math.log(Math.max(frame[i], peak / 1e6));
                sum += frame[i];
            }
        }
        double mean = sum / (frames * (BINS + 1));
        for (int bin = 0; bin < BINS; bin++) {
            double previous = 0, filtered = 0;
            for (double[] frame : values) {
                double current = frame[bin] - mean;
                filtered = current - previous + .98 * filtered;
                previous = current;
                frame[bin] = filtered;
            }
        }
        return values;
    }

    private static void insert(int[] sorted, double[] bins, int bin) {
        for (int i = 0; i < sorted.length; i++) {
            if (sorted[i] < 0 || bins[bin] >= bins[sorted[i]]) {
                System.arraycopy(sorted, i, sorted, i + 1, sorted.length - i - 1);
                sorted[i] = bin;
                return;
            }
        }
    }

    private static boolean localMaximum(double[] values, int bin) {
        return (bin == 0 || values[bin] >= values[bin - 1]) && (bin == BINS - 1 || values[bin] > values[bin + 1]);
    }

    private static double[] envelope(double[] values) {
        double[] threshold = new double[BINS];
        for (int i = 0; i < BINS; i++) if (localMaximum(values, i)) spread(threshold, i, values[i]);
        return threshold;
    }

    private static void spread(double[] threshold, int bin, double value) {
        for (int i = 0; i < BINS; i++) threshold[i] = Math.max(threshold[i], value * GAUSSIAN[Math.abs(bin - i)]);
    }

    private static void decay(double[] threshold) {
        for (int i = 0; i < BINS; i++) threshold[i] *= DECAY;
    }

    private VeyraLandmarks() {}
}
