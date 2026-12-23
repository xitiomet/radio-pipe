package org.openstatic;

import javax.sound.sampled.AudioFormat;

/** Run with: mvn -q test-compile && java -cp target/classes:target/test-classes org.openstatic.BandPassFilterChecks */
public final class BandPassFilterChecks {
    private static final AudioFormat STEREO = new AudioFormat(48000, 16, 2, true, false);

    public static void main(String[] args) {
        require(gain(3000) > 0.95, "Passband level: " + gain(3000));
        require(Math.abs(gain(1000) - Math.sqrt(0.5)) < 0.03, "Low cutoff should be -3 dB: " + gain(1000));
        require(Math.abs(gain(8000) - Math.sqrt(0.5)) < 0.03, "High cutoff should be -3 dB: " + gain(8000));
        require(gain(100) < 0.02, "Below-band rejection: " + gain(100));
        require(gain(20000) < 0.06, "Above-band rejection: " + gain(20000));
        require(BandPassFilter.forRange(STEREO, 1000, 24000) == null, "HIGH at Nyquist accepted");
        require(BandPassFilter.forRange(STEREO, 3000, 1000) == null, "Reversed range accepted");
    }

    /** Filters a tone on the right channel only and returns its gain; the left channel must stay silent. */
    private static double gain(double frequency) {
        int frames = 48000;
        byte[] data = new byte[frames * 4];
        for (int n = 0; n < frames; n++) {
            int sample = (int) Math.round(10000 * Math.sin(2 * Math.PI * frequency * n / 48000));
            data[n * 4 + 2] = (byte) sample;
            data[n * 4 + 3] = (byte) (sample >> 8);
        }
        BandPassFilter.forRange(STEREO, 1000, 8000).processInPlace(data, data.length, STEREO);
        double sum = 0;
        for (int n = frames / 2; n < frames; n++) {
            require(data[n * 4] == 0 && data[n * 4 + 1] == 0, "Channels are not independent");
            int sample = (short) ((data[n * 4 + 2] & 0xff) | (data[n * 4 + 3] << 8));
            sum += (double) sample * sample;
        }
        return Math.sqrt(sum / (frames - frames / 2)) / (10000 / Math.sqrt(2));
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
