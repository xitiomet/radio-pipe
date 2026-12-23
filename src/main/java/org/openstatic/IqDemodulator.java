package org.openstatic;

import java.io.IOException;
import java.io.InputStream;
import java.util.function.LongConsumer;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;

/** Converts interleaved 16-bit I/Q PCM into mono audio. */
final class IqDemodulator extends InputStream {
    enum Mode { AM, NFM }

    private final AudioInputStream input;
    private final LongConsumer inputCounter;
    private final Mode mode;
    private final int decimation;
    private final float outputRate;
    private final double intermediateRate;
    private final double[] coefficients;
    private final double[] iHistory;
    private final double[] qHistory;
    private final double dcCoefficient;
    private final double[] audioCoefficients;
    private final double[] audioHistory;
    private final byte[] inputBuffer = new byte[8192];
    private final byte[] outputBuffer = new byte[4096];
    private int historyPosition;
    private int decimationPhase;
    private int audioPosition;
    private int outputPosition;
    private int outputLength;
    private double previousI;
    private double previousQ;
    private double previousInput;
    private double previousOutput;
    private double previousFilteredAudio;
    private double outputPhase;
    private boolean havePrevious;

    IqDemodulator(AudioInputStream input, Mode mode, double bandwidth, float audioRate,
                  LongConsumer inputCounter) throws IOException {
        AudioFormat format = input.getFormat();
        double sampleRate = format.getSampleRate();
        if (mode == null || format.getChannels() != 2 || format.getSampleSizeInBits() != 16
                || !AudioFormat.Encoding.PCM_SIGNED.equals(format.getEncoding())
                || format.isBigEndian() || format.getFrameSize() != 4) {
            throw new IOException("IQ mode requires decoded stereo signed 16-bit little-endian PCM");
        }
        validateRates(sampleRate, bandwidth, audioRate);
        int taps = (int) Math.ceil(12.0 * sampleRate / bandwidth);
        taps = Math.max(15, taps | 1);
        this.input = input;
        this.inputCounter = java.util.Objects.requireNonNull(inputCounter);
        this.mode = mode;
        this.decimation = Math.max(1, Math.min((int) Math.floor(sampleRate / (3.0 * bandwidth)),
                (int) Math.floor(sampleRate / audioRate)));
        this.outputRate = audioRate;
        this.intermediateRate = sampleRate / this.decimation;
        this.coefficients = lowPass(taps, bandwidth / (2.0 * sampleRate));
        this.iHistory = new double[taps];
        this.qHistory = new double[taps];
        // DCS words repeat at 5.8 Hz, so a higher NFM corner distorts them enough to break detection.
        double dcBlockHz = (mode == Mode.NFM) ? 1.0 : 20.0;
        this.dcCoefficient = Math.exp(-2.0 * Math.PI * dcBlockHz / this.intermediateRate);
        int audioTaps = Math.max(15, (int) Math.ceil(24.0 * intermediateRate / audioRate)) | 1;
        this.audioCoefficients = lowPass(audioTaps, 0.375 * audioRate / intermediateRate);
        this.audioHistory = new double[audioTaps];
    }

    static void validateRates(double sampleRate, double bandwidth, float audioRate) throws IOException {
        if (!Double.isFinite(sampleRate) || !Double.isFinite(bandwidth)
                || sampleRate <= 0 || bandwidth <= 0 || bandwidth >= sampleRate) {
            throw new IOException("IQ bandwidth must be positive and less than the input sample rate");
        }
        if (!Float.isFinite(audioRate) || audioRate < 1000 || audioRate > sampleRate) {
            throw new IOException("IQ audio sample rate must be at least 1000 Hz and no higher than the input rate");
        }
        if (Math.ceil(12.0 * sampleRate / bandwidth) > 4095) {
            throw new IOException("IQ bandwidth is too narrow for the input sample rate");
        }
        int decimation = Math.max(1, Math.min((int) Math.floor(sampleRate / (3.0 * bandwidth)),
                (int) Math.floor(sampleRate / audioRate)));
        if (Math.ceil(24.0 * sampleRate / decimation / audioRate) > 4095) {
            throw new IOException("IQ audio sample rate is too low for the selected bandwidth");
        }
    }

    private static double[] lowPass(int taps, double cutoff) {
        double[] coefficients = new double[taps];
        double sum = 0.0;
        for (int n = 0; n < taps; n++) {
            int distance = n - taps / 2;
            double sinc = distance == 0 ? 2.0 * cutoff
                    : Math.sin(2.0 * Math.PI * cutoff * distance) / (Math.PI * distance);
            double window = 0.42 - 0.5 * Math.cos(2.0 * Math.PI * n / (taps - 1))
                    + 0.08 * Math.cos(4.0 * Math.PI * n / (taps - 1));
            coefficients[n] = sinc * window;
            sum += coefficients[n];
        }
        for (int n = 0; n < taps; n++) {
            coefficients[n] /= sum;
        }
        return coefficients;
    }

    AudioFormat outputFormat() {
        return new AudioFormat(AudioFormat.Encoding.PCM_SIGNED, outputRate, 16, 1, 2, outputRate, false);
    }

    AudioInputStream audioStream() {
        return new AudioInputStream(this, outputFormat(), AudioSystem.NOT_SPECIFIED);
    }

    @Override
    public int read() throws IOException {
        if (outputPosition == outputLength && !fill()) {
            return -1;
        }
        return outputBuffer[outputPosition++] & 0xff;
    }

    @Override
    public int read(byte[] destination, int offset, int length) throws IOException {
        if (offset < 0 || length < 0 || offset > destination.length - length) {
            throw new IndexOutOfBoundsException();
        }
        if (length == 0) {
            return 0;
        }
        if (outputPosition == outputLength && !fill()) {
            return -1;
        }
        int count = Math.min(length, outputLength - outputPosition);
        System.arraycopy(outputBuffer, outputPosition, destination, offset, count);
        outputPosition += count;
        return count;
    }

    private boolean fill() throws IOException {
        outputPosition = 0;
        outputLength = 0;
        while (outputLength == 0) {
            int count = input.read(inputBuffer, 0, inputBuffer.length);
            if (count < 0) {
                return false;
            }
            if (count == 0) {
                throw new IOException("IQ input returned no complete frames");
            }
            inputCounter.accept(count);
            for (int offset = 0; offset < count; offset += 4) {
                iHistory[historyPosition] = (short) ((inputBuffer[offset] & 0xff) | (inputBuffer[offset + 1] << 8));
                qHistory[historyPosition] = (short) ((inputBuffer[offset + 2] & 0xff) | (inputBuffer[offset + 3] << 8));
                historyPosition = (historyPosition + 1) % coefficients.length;
                if (++decimationPhase < decimation) {
                    continue;
                }
                decimationPhase = 0;
                double i = 0.0;
                double q = 0.0;
                int index = historyPosition;
                for (int tap = 0; tap < coefficients.length; tap++) {
                    if (--index < 0) {
                        index = coefficients.length - 1;
                    }
                    i += coefficients[tap] * iHistory[index];
                    q += coefficients[tap] * qHistory[index];
                }
                double sample;
                if (mode == Mode.AM) {
                    sample = Math.hypot(i, q);
                } else {
                    sample = havePrevious
                            ? Math.atan2(q * previousI - i * previousQ, i * previousI + q * previousQ)
                                    * intermediateRate / (2.0 * Math.PI * 2500.0) * 32767.0
                            : 0.0;
                    previousI = i;
                    previousQ = q;
                    havePrevious = true;
                }
                double audio = sample - previousInput + dcCoefficient * previousOutput;
                previousInput = sample;
                previousOutput = audio;
                audioHistory[audioPosition] = audio;
                audioPosition = (audioPosition + 1) % audioHistory.length;
                double filtered = 0.0;
                int audioIndex = audioPosition;
                for (int tap = 0; tap < audioCoefficients.length; tap++) {
                    if (--audioIndex < 0) {
                        audioIndex = audioCoefficients.length - 1;
                    }
                    filtered += audioCoefficients[tap] * audioHistory[audioIndex];
                }
                double oldPhase = outputPhase;
                outputPhase += outputRate;
                if (outputPhase >= intermediateRate) {
                    outputPhase -= intermediateRate;
                    double fraction = (intermediateRate - oldPhase) / outputRate;
                    double interpolated = previousFilteredAudio + fraction * (filtered - previousFilteredAudio);
                    int pcm = (int) Math.round(Math.max(-32768.0, Math.min(32767.0, interpolated)));
                    outputBuffer[outputLength++] = (byte) pcm;
                    outputBuffer[outputLength++] = (byte) (pcm >> 8);
                }
                previousFilteredAudio = filtered;
            }
        }
        return true;
    }

    @Override
    public void close() throws IOException {
        input.close();
    }
}
