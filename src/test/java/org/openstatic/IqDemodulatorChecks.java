package org.openstatic;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;

/** Run with: mvn -q test-compile && java -cp target/classes:target/test-classes org.openstatic.IqDemodulatorChecks */
public final class IqDemodulatorChecks {
    private static final int RATE = 192000;
    private static final AudioFormat IQ_FORMAT = new AudioFormat(RATE, 16, 2, true, false);

    public static void main(String[] args) throws Exception {
        testAmAndRejection();
        testChannelEdges();
        testNfm();
        testFractionalRate();
        testChunkBoundaries();
        testInvalidFormats();
        testDcsThroughNfm(8000, 0);
        testDcsThroughNfm(192000, 1500);
    }

    /** DCS 134 at 500 Hz deviation, optionally under a 700 Hz voice tone, must hold the DCS gate open. */
    private static void testDcsThroughNfm(int audioRate, double voiceDeviation) throws Exception {
        int word = dcsWord(0134);
        byte[] signal = new byte[RATE * 3 * 4];
        double phase = 0;
        double level = 0;
        for (int n = 0; n < signal.length / 4; n++) {
            double time = (double) n / RATE;
            int bit = (word >> ((int) (time * DcsDetector.BITRATE) % 23)) & 1;
            level += 0.01 * ((bit == 1 ? 1 : -1) - level);
            phase += 2 * Math.PI * (500 * level + voiceDeviation * Math.sin(2 * Math.PI * 700 * time)) / RATE;
            int i = (int) Math.round(8000 * Math.cos(phase));
            int q = (int) Math.round(8000 * Math.sin(phase));
            signal[n * 4] = (byte) i;
            signal[n * 4 + 1] = (byte) (i >> 8);
            signal[n * 4 + 2] = (byte) q;
            signal[n * 4 + 3] = (byte) (q >> 8);
        }
        IqDemodulator demodulator = new IqDemodulator(new AudioInputStream(new ByteArrayInputStream(signal),
                IQ_FORMAT, AudioSystem.NOT_SPECIFIED), IqDemodulator.Mode.NFM, 12500, audioRate, ignored -> {});
        AudioFormat format = demodulator.outputFormat();
        byte[] audio = readAll(demodulator);
        DcsDetector detector = new DcsDetector(format, 0134);
        require(detector.consume(audio, audio.length, format), "DCS 134 not detected at " + audioRate + " Hz");
    }

    private static int dcsWord(int code) {
        int data = 0x800 | code;
        int remainder = data << 11;
        for (int shift = 11; shift >= 0; shift--) {
            if ((remainder & (1 << (shift + 11))) != 0) {
                remainder ^= 0xC75 << shift;
            }
        }
        return data | ((remainder & 0x7FF) << 12);
    }

    private static void testAmAndRejection() throws Exception {
        byte[] signal = generate(false, true);
        IqDemodulator demodulator = create(signal, IqDemodulator.Mode.AM, 12500);
        byte[] audio = readAll(demodulator);
        double rate = demodulator.outputFormat().getSampleRate();
        double wanted = toneAmplitude(audio, rate, 1000);
        double adjacent = toneAmplitude(audio, rate, 2000);
        require(wanted > 6000 && wanted < 8000, "AM tone level: " + wanted);
        require(adjacent < wanted * 0.01, "Adjacent channel rejection: " + adjacent / wanted);
        IqDemodulator rejected = create(generateOffsetAm(), IqDemodulator.Mode.AM, 12500);
        double rejectedTone = toneAmplitude(readAll(rejected), rejected.outputFormat().getSampleRate(), 1000);
        require(rejectedTone < wanted * 0.01, "Out-of-band AM rejection: " + rejectedTone / wanted);
    }

    private static void testFractionalRate() throws Exception {
        IqDemodulator demodulator = new IqDemodulator(new AudioInputStream(
                new ByteArrayInputStream(generate(false, false)), IQ_FORMAT, AudioSystem.NOT_SPECIFIED),
                IqDemodulator.Mode.AM, 12500, 11025, ignored -> {});
        byte[] audio = readAll(demodulator);
        require(Math.abs(audio.length / 2 - 5512.5) <= 1, "Fractional output rate duration");
        double wanted = toneAmplitude(audio, 11025, 1000);
        require(wanted > 6000 && wanted < 8000, "Fractional output rate tone level: " + wanted);
    }

    private static void testNfm() throws Exception {
        IqDemodulator demodulator = create(generate(true, false), IqDemodulator.Mode.NFM, 12500);
        byte[] audio = readAll(demodulator);
        double wanted = toneAmplitude(audio, demodulator.outputFormat().getSampleRate(), 1000);
        require(wanted > 12000 && wanted < 14000, "NFM tone level: " + wanted);
    }

    private static void testChannelEdges() throws Exception {
        IqDemodulator center = new IqDemodulator(new AudioInputStream(
                new ByteArrayInputStream(generate(false, false, 1000)), IQ_FORMAT, AudioSystem.NOT_SPECIFIED),
                IqDemodulator.Mode.AM, 12500, 48000, ignored -> {});
        IqDemodulator edge = new IqDemodulator(new AudioInputStream(
                new ByteArrayInputStream(generate(false, false, 6250)), IQ_FORMAT, AudioSystem.NOT_SPECIFIED),
                IqDemodulator.Mode.AM, 12500, 48000, ignored -> {});
        double centerLevel = toneAmplitude(readAll(center), 48000, 1000);
        double edgeLevel = toneAmplitude(readAll(edge), 48000, 6250);
        double ratio = edgeLevel / centerLevel;
        require(ratio > 0.45 && ratio < 0.55, "12.5 kHz bandwidth edge: " + ratio);
    }

    private static void testChunkBoundaries() throws Exception {
        byte[] signal = generate(true, false);
        byte[] expected = readAll(create(signal, IqDemodulator.Mode.NFM, 12500));
        ByteArrayInputStream fragmented = new ByteArrayInputStream(signal) {
            @Override
            public synchronized int read(byte[] b, int off, int len) {
                return super.read(b, off, Math.min(len, 28));
            }
        };
        java.util.concurrent.atomic.AtomicLong bytesRead = new java.util.concurrent.atomic.AtomicLong();
        IqDemodulator actual = new IqDemodulator(
                new AudioInputStream(fragmented, IQ_FORMAT, AudioSystem.NOT_SPECIFIED),
                IqDemodulator.Mode.NFM, 12500, 8000, bytesRead::addAndGet);
        byte[] output = readAll(actual);
        require(java.util.Arrays.equals(expected, output), "Fragmented input changed output");
        require(bytesRead.get() == signal.length, "IQ input byte count");
    }

    private static void testInvalidFormats() throws Exception {
        try {
            create(new byte[8], IqDemodulator.Mode.AM, RATE);
            throw new AssertionError("Nyquist-exceeding bandwidth accepted");
        } catch (IOException expected) {
            // Expected.
        }
        try {
            AudioFormat mono = new AudioFormat(RATE, 16, 1, true, false);
            new IqDemodulator(new AudioInputStream(new ByteArrayInputStream(new byte[8]),
                    mono, AudioSystem.NOT_SPECIFIED), IqDemodulator.Mode.AM, 12500, 8000, ignored -> {});
            throw new AssertionError("Mono IQ accepted");
        } catch (IOException expected) {
            // Expected.
        }
    }

    private static IqDemodulator create(byte[] bytes, IqDemodulator.Mode mode, double bandwidth) throws IOException {
        return new IqDemodulator(new AudioInputStream(new ByteArrayInputStream(bytes),
                IQ_FORMAT, AudioSystem.NOT_SPECIFIED), mode, bandwidth, 8000, ignored -> {});
    }

    private static byte[] generate(boolean fm, boolean adjacent) {
        return generate(fm, adjacent, 1000);
    }

    private static byte[] generate(boolean fm, boolean adjacent, double toneFrequency) {
        byte[] data = new byte[RATE / 2 * 4];
        double phase = 0;
        for (int n = 0; n < data.length / 4; n++) {
            double time = (double) n / RATE;
            double tone = Math.sin(2 * Math.PI * toneFrequency * time);
            if (fm) {
                phase += 2 * Math.PI * 1000 * tone / RATE;
            }
            double amplitude = fm ? 14000 : 14000 * (1 + 0.5 * tone);
            double i = amplitude * Math.cos(phase);
            double q = amplitude * Math.sin(phase);
            if (adjacent) {
                i += 9000 * Math.cos(2 * Math.PI * 18000 * time);
                q += 9000 * Math.sin(2 * Math.PI * 18000 * time);
            }
            int offset = n * 4;
            int iv = (int) Math.round(i);
            int qv = (int) Math.round(q);
            data[offset] = (byte) iv;
            data[offset + 1] = (byte) (iv >> 8);
            data[offset + 2] = (byte) qv;
            data[offset + 3] = (byte) (qv >> 8);
        }
        return data;
    }

    private static byte[] generateOffsetAm() {
        byte[] data = new byte[RATE / 2 * 4];
        for (int n = 0; n < data.length / 4; n++) {
            double time = (double) n / RATE;
            double amplitude = 14000 * (1 + 0.5 * Math.sin(2 * Math.PI * 1000 * time));
            double phase = 2 * Math.PI * 18000 * time;
            int i = (int) Math.round(amplitude * Math.cos(phase));
            int q = (int) Math.round(amplitude * Math.sin(phase));
            data[n * 4] = (byte) i;
            data[n * 4 + 1] = (byte) (i >> 8);
            data[n * 4 + 2] = (byte) q;
            data[n * 4 + 3] = (byte) (q >> 8);
        }
        return data;
    }

    private static byte[] readAll(IqDemodulator demodulator) throws IOException {
        try (IqDemodulator input = demodulator; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[377];
            int count;
            while ((count = input.read(buffer)) != -1) {
                output.write(buffer, 0, count);
            }
            return output.toByteArray();
        }
    }

    private static double toneAmplitude(byte[] audio, double rate, double frequency) {
        double sin = 0;
        double cos = 0;
        int start = (int) (rate / 10);
        int samples = audio.length / 2;
        for (int n = start; n < samples; n++) {
            int sample = (short) ((audio[n * 2] & 0xff) | (audio[n * 2 + 1] << 8));
            double phase = 2 * Math.PI * frequency * n / rate;
            sin += sample * Math.sin(phase);
            cos += sample * Math.cos(phase);
        }
        return 2 * Math.hypot(sin, cos) / (samples - start);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
