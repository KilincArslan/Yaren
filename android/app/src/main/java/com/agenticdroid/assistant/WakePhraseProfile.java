package com.agenticdroid.assistant;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

/**
 * Compares a 16 kHz utterance with the averaged acoustic profile produced by tools/wake_phrase.py.
 */
public final class WakePhraseProfile {
  public static final int RATE = 16000;
  private static final int FRAME = 400, HOP = 160, FFT = 512;
  private static final int BANDS = 24, COEFFS = 12, STEPS = 32, WARP = 6;
  private final double[][] reference = new double[STEPS][COEFFS];
  private final double duration;
  private final double threshold;
  private final double[] window = new double[FRAME];
  private final int[] reversed = new int[FFT];
  private final double[] cos = new double[FFT / 2], sin = new double[FFT / 2];
  private final double[][] filters = new double[BANDS][FFT / 2 + 1];
  private final int[] firstBin = new int[BANDS], lastBin = new int[BANDS];
  private final double[][] dct = new double[BANDS][COEFFS];

  public WakePhraseProfile(InputStream input) throws IOException {
    DataInputStream data = new DataInputStream(input);
    if (data.readInt() != 0x59415231) throw new IOException("Unknown wake profile");
    duration = data.readFloat();
    threshold = data.readFloat();
    if (!(duration > 0 && threshold > 0)) throw new IOException("Invalid wake profile");
    for (double[] row : reference) {
      for (int k = 0; k < COEFFS; k++) row[k] = data.readFloat();
    }
    for (int i = 0; i < FRAME; i++) window[i] = .54 - .46 * Math.cos(2 * Math.PI * i / (FRAME - 1));
    for (int i = 0; i < FFT; i++) reversed[i] = Integer.reverse(i) >>> 23;
    for (int i = 0; i < FFT / 2; i++) {
      cos[i] = Math.cos(-2 * Math.PI * i / FFT);
      sin[i] = Math.sin(-2 * Math.PI * i / FFT);
    }
    double low = Math.log1p(100. / 700), high = Math.log1p(7400. / 700);
    double[] edges = new double[BANDS + 2];
    for (int i = 0; i < edges.length; i++)
      edges[i] = 700 * Math.expm1(low + (high - low) * i / (BANDS + 1));
    for (int b = 0; b < BANDS; b++) {
      firstBin[b] = (int) Math.ceil(edges[b] * FFT / RATE);
      lastBin[b] = (int) Math.floor(edges[b + 2] * FFT / RATE);
      for (int j = firstBin[b]; j <= lastBin[b]; j++) {
        double hz = (double) j * RATE / FFT;
        filters[b][j] =
            Math.max(
                0,
                Math.min(
                    (hz - edges[b]) / (edges[b + 1] - edges[b]),
                    (edges[b + 2] - hz) / (edges[b + 2] - edges[b + 1])));
      }
      for (int k = 0; k < COEFFS; k++) dct[b][k] = Math.cos(Math.PI / BANDS * (b + .5) * (k + 1));
    }
  }

  public boolean matches(short[] pcm, int length) {
    return distance(pcm, length) <= threshold;
  }

  public double distance(short[] pcm, int length) {
    if (length < FRAME || length > pcm.length) return Double.POSITIVE_INFINITY;
    int count = (length - FRAME) / HOP + 1;
    double[] energy = new double[count];
    double peak = 0;
    for (int i = 0; i < count; i++) {
      for (int j = i * HOP; j < i * HOP + FRAME; j++) energy[i] += (double) pcm[j] * pcm[j];
      peak = Math.max(peak, energy[i]);
    }
    double gate = Math.max(FRAME * 85. * 85, peak * .075 * .075);
    int begin = 0, end = 0, best = 0, start = 0, last = -31, size = 0;
    for (int i = 0; i < count; i++) {
      if (energy[i] <= gate) continue;
      if (i - last > 30) {
        start = i;
        size = 0;
      }
      last = i;
      if (++size > best) {
        best = size;
        begin = start;
        end = i;
      }
    }
    if (best < 8) return Double.POSITIVE_INFINITY;
    begin = Math.max(0, begin - 1);
    end = Math.min(count - 1, end + 1);
    int n = end - begin + 1;
    double[][] feats = new double[n][COEFFS];
    double[] mean = new double[COEFFS],
        re = new double[FFT],
        im = new double[FFT],
        power = new double[FFT / 2 + 1];
    for (int i = 0; i < n; i++) {
      spectrum(pcm, (begin + i) * HOP, re, im, power);
      for (int b = 0; b < BANDS; b++) {
        double sum = 0;
        for (int j = firstBin[b]; j <= lastBin[b]; j++) sum += power[j] * filters[b][j];
        double log = Math.log(Math.max(1., sum));
        for (int k = 0; k < COEFFS; k++) feats[i][k] += log * dct[b][k];
      }
      for (int k = 0; k < COEFFS; k++) mean[k] += feats[i][k] / n;
    }
    for (double[] row : feats) {
      for (int k = 0; k < COEFFS; k++) row[k] -= .8 * mean[k];
      normalize(row);
    }
    double[][] sampled = new double[STEPS][COEFFS];
    for (int t = 0; t < STEPS; t++) {
      double p = t * (n - 1.) / (STEPS - 1);
      int a = (int) p, b = Math.min(n - 1, a + 1);
      for (int k = 0; k < COEFFS; k++)
        sampled[t][k] = feats[a][k] + (p - a) * (feats[b][k] - feats[a][k]);
      normalize(sampled[t]);
    }
    double seconds = ((n - 1) * HOP + FRAME) / (double) RATE;
    return align(sampled) + .08 * Math.abs(Math.log(seconds / duration));
  }

  private void spectrum(short[] pcm, int offset, double[] re, double[] im, double[] power) {
    Arrays.fill(im, 0);
    for (int j = 0; j < FFT; j++) re[reversed[j]] = j < FRAME ? pcm[offset + j] * window[j] : 0.;
    for (int len = 2; len <= FFT; len *= 2) {
      int half = len / 2;
      for (int base = 0; base < FFT; base += len) {
        for (int j = 0; j < half; j++) {
          int a = base + j, b = a + half, phase = j * (FFT / len);
          double x = re[b] * cos[phase] - im[b] * sin[phase];
          double y = re[b] * sin[phase] + im[b] * cos[phase];
          re[b] = re[a] - x;
          im[b] = im[a] - y;
          re[a] += x;
          im[a] += y;
        }
      }
    }
    for (int j = 0; j < power.length; j++) power[j] = re[j] * re[j] + im[j] * im[j];
  }

  private double align(double[][] observed) {
    double[] prev = new double[STEPS + 1], next = new double[STEPS + 1];
    Arrays.fill(prev, Double.POSITIVE_INFINITY);
    prev[0] = 0;
    for (int i = 1; i <= STEPS; i++) {
      Arrays.fill(next, Double.POSITIVE_INFINITY);
      for (int j = Math.max(1, i - WARP); j <= Math.min(STEPS, i + WARP); j++) {
        double dot = 0;
        for (int k = 0; k < COEFFS; k++) dot += reference[i - 1][k] * observed[j - 1][k];
        double cost = Math.max(0, 1 - dot);
        next[j] = Math.min(prev[j - 1] + 2 * cost, Math.min(prev[j], next[j - 1]) + cost);
      }
      double[] swap = prev;
      prev = next;
      next = swap;
    }
    return prev[STEPS] / (2 * STEPS);
  }

  private static void normalize(double[] row) {
    double norm = 0;
    for (double v : row) norm += v * v;
    norm = Math.max(1e-8, Math.sqrt(norm));
    for (int k = 0; k < row.length; k++) row[k] /= norm;
  }
}
