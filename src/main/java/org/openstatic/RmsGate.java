package org.openstatic;

import javax.sound.sampled.AudioFormat;

public class RmsGate {
    /** Thresholds at or below this floor (the quietest level {@link #evaluate} can report) disable the gate. */
    public static final double DISABLED_THRESHOLD_DB = -200.0;

    private volatile double thresholdDb;

    public RmsGate(double thresholdDb) {
        this.thresholdDb = thresholdDb;
    }

    public double getThresholdDb() {
        return this.thresholdDb;
    }

    public void setThresholdDb(double thresholdDb) {
        this.thresholdDb = thresholdDb;
    }

    public boolean isEnabled() {
        return this.thresholdDb > DISABLED_THRESHOLD_DB;
    }

    public Result evaluate(byte[] data, int len, AudioFormat format) {
        double rmsDb = calculateRmsDb(data, len, format);
        double threshold = this.thresholdDb;
        boolean open = threshold <= DISABLED_THRESHOLD_DB || rmsDb >= threshold;
        return new Result(rmsDb, open);
    }

    private static double calculateRmsDb(byte[] data, int len, AudioFormat format) {
        int sampleSize = format.getSampleSizeInBits();
        boolean bigEndian = format.isBigEndian();
        int channels = format.getChannels();
        int frameSize = format.getFrameSize();
        if (sampleSize != 16 || channels <= 0 || frameSize <= 0 || len <= 0) {
            return -100.0;
        }

        int frames = len / frameSize;
        if (frames <= 0) {
            return -100.0;
        }

        double sumSq = 0.0;
        int offset = 0;
        for (int i = 0; i < frames; i++) {
            for (int ch = 0; ch < channels; ch++) {
                int lo = data[offset] & 0xff;
                int hi = data[offset + 1];
                int sample;
                if (bigEndian) {
                    sample = (hi << 8) | lo;
                } else {
                    sample = lo | (hi << 8);
                }
                double norm = sample / 32768.0;
                sumSq += norm * norm;
                offset += 2;
            }
        }
        double rms = Math.sqrt(sumSq / (frames * channels));
        return 20 * Math.log10(rms + 1e-10);
    }

    public static final class Result {
        private final double rmsDb;
        private final boolean open;

        private Result(double rmsDb, boolean open) {
            this.rmsDb = rmsDb;
            this.open = open;
        }

        public double getRmsDb() {
            return rmsDb;
        }

        public boolean isOpen() {
            return open;
        }
    }
}