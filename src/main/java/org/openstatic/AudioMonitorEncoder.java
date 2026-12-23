package org.openstatic;

import javax.sound.sampled.AudioFormat;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Converts processed PCM into compact binary frames for live listening over the websocket API.
 *
 * <p>Audio is down-mixed to mono and, unless full rate is requested, decimated (box-filter
 * averaging) so the output rate does not exceed {@link #MAX_OUTPUT_RATE}. Each frame is an 8-byte
 * little-endian header followed by signed 16-bit little-endian samples:
 * <pre>
 *   uint8  type        (always 1 = audio)
 *   uint8  tap         (0 = input, 1 = output)
 *   uint16 channels    (always 1)
 *   uint32 sampleRate
 *   int16[] samples
 * </pre>
 *
 * <p>Not thread-safe: decimation state is carried between calls, so each instance must be fed
 * from a single audio thread.
 */
final class AudioMonitorEncoder {

    static final int HEADER_BYTES = 8;
    static final int FRAME_TYPE_AUDIO = 1;
    static final int MAX_OUTPUT_RATE = 24000;

    private final int tapId;
    private final boolean fullRate;
    private AudioFormat format;
    private boolean supported;
    private int channels;
    private int frameSize;
    private boolean bigEndian;
    private int factor;
    private int outputRate;
    private long accumulator;
    private int accumulatorCount;

    AudioMonitorEncoder(int tapId, boolean fullRate) {
        this.tapId = tapId;
        this.fullRate = fullRate;
    }

    /**
     * @param data   PCM frames in {@code format}, or {@code null} to encode {@code length} bytes of silence
     * @return an encoded frame, or {@code null} if the format is unsupported or no output samples are ready yet
     */
    byte[] encode(byte[] data, int length, AudioFormat format) {
        if (format == null || length <= 0) {
            return null;
        }
        if (this.format == null || !this.format.matches(format)) {
            configure(format);
        }
        if (!this.supported) {
            return null;
        }

        int frames = length / this.frameSize;
        int outSamples = (this.accumulatorCount + frames) / this.factor;
        if (outSamples <= 0) {
            if (data == null) {
                this.accumulatorCount += frames;
            } else {
                accumulate(data, frames, null);
            }
            return null;
        }

        ByteBuffer out = ByteBuffer.allocate(HEADER_BYTES + outSamples * 2).order(ByteOrder.LITTLE_ENDIAN);
        out.put((byte) FRAME_TYPE_AUDIO);
        out.put((byte) this.tapId);
        out.putShort((short) 1);
        out.putInt(this.outputRate);
        if (data == null) {
            this.accumulatorCount = (this.accumulatorCount + frames) % this.factor;
            this.accumulator = 0L;
        } else {
            accumulate(data, frames, out);
        }
        return out.array();
    }

    private void accumulate(byte[] data, int frames, ByteBuffer out) {
        int offset = 0;
        for (int frame = 0; frame < frames; frame++) {
            int mixed = 0;
            for (int ch = 0; ch < this.channels; ch++) {
                int lo;
                int hi;
                if (this.bigEndian) {
                    hi = data[offset];
                    lo = data[offset + 1] & 0xFF;
                } else {
                    lo = data[offset] & 0xFF;
                    hi = data[offset + 1];
                }
                mixed += (hi << 8) | lo;
                offset += 2;
            }
            this.accumulator += mixed / this.channels;
            if (++this.accumulatorCount == this.factor) {
                if (out != null) {
                    out.putShort((short) (this.accumulator / this.factor));
                }
                this.accumulator = 0L;
                this.accumulatorCount = 0;
            }
        }
    }

    private void configure(AudioFormat format) {
        this.format = format;
        this.accumulator = 0L;
        this.accumulatorCount = 0;
        this.channels = format.getChannels();
        this.frameSize = format.getFrameSize();
        this.bigEndian = format.isBigEndian();
        int sampleRate = Math.round(format.getSampleRate());
        this.supported = AudioFormat.Encoding.PCM_SIGNED.equals(format.getEncoding())
                && format.getSampleSizeInBits() == 16
                && this.channels > 0
                && this.frameSize == this.channels * 2
                && sampleRate > 0;
        if (!this.supported) {
            return;
        }
        this.factor = this.fullRate ? 1 : Math.max(1, (sampleRate + MAX_OUTPUT_RATE - 1) / MAX_OUTPUT_RATE);
        this.outputRate = Math.round(sampleRate / (float) this.factor);
    }
}
