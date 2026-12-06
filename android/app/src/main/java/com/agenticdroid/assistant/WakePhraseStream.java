package com.agenticdroid.assistant;

/** Buffers speech until the voice falls back toward the room level, then scores the phrase once. */
public final class WakePhraseStream {
  private static final int RATE = WakePhraseProfile.RATE;
  private static final int BLOCK = RATE / 50;
  private final WakePhraseProfile profile;
  private final short[] ring = new short[RATE * 5 / 2];
  private final short[] candidate = new short[ring.length];
  private int write, available, inBlock, loudBlocks, quietBlocks, elapsedBlocks;
  private double energy, noise = 80, peak;
  private boolean speaking;

  public WakePhraseStream(WakePhraseProfile profile) {
    this.profile = profile;
  }

  public boolean accept(short[] samples, int count) {
    for (int offset = 0; offset < count; ) {
      int n = Math.min(count - offset, Math.min(BLOCK - inBlock, ring.length - write));
      System.arraycopy(samples, offset, ring, write, n);
      for (int i = offset; i < offset + n; i++) energy += (double) samples[i] * samples[i];
      offset += n;
      write = (write + n) % ring.length;
      available = Math.min(ring.length, available + n);
      inBlock += n;
      if (inBlock == BLOCK) {
        double rms = Math.sqrt(energy / BLOCK);
        energy = 0;
        inBlock = 0;
        if (endOfPhrase(rms)) return true;
      }
    }
    return false;
  }

  private boolean endOfPhrase(double rms) {
    if (!speaking) {
      if (rms > Math.max(260, noise * 2.6)) {
        if (++loudBlocks >= 2) {
          speaking = true;
          elapsedBlocks = loudBlocks;
          quietBlocks = 0;
          peak = rms;
        }
      } else {
        loudBlocks = 0;
        noise += .05 * (rms - noise);
      }
      return false;
    }
    elapsedBlocks++;
    peak = Math.max(peak, rms);
    if (rms < Math.max(150, Math.max(peak * .16, noise * 1.9))) quietBlocks++;
    else quietBlocks = 0;
    if (quietBlocks < 13 && elapsedBlocks < 125) return false;
    speaking = false;
    loudBlocks = 0;
    if (elapsedBlocks - quietBlocks < 10) return false;
    int local = Math.min(available, (elapsedBlocks + 4) * BLOCK);
    boolean matched = matchesWindow(local) || (available > local && matchesWindow(available));
    if (matched) available = 0;
    return matched;
  }

  private boolean matchesWindow(int length) {
    int start = (write - length + ring.length) % ring.length;
    int first = Math.min(length, ring.length - start);
    System.arraycopy(ring, start, candidate, 0, first);
    System.arraycopy(ring, 0, candidate, first, length - first);
    return profile.matches(candidate, length);
  }
}
