package org.openstatic;

import javax.sound.sampled.TargetDataLine;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.util.concurrent.TimeUnit;

/**
 * InputStream over a capture line that fails loudly when the device goes away.
 *
 * <p>When a capture device disappears (e.g. a flaky USB connection) Java Sound does not throw:
 * depending on the driver {@link TargetDataLine#read} either returns 0 forever or blocks forever.
 * This stream turns both cases, plus a closed line, into an {@link IOException} once no audio has
 * arrived for the stall timeout, so the caller can reopen the device. A watchdog thread stops the
 * line to unblock a read that is stuck inside the driver.
 */
final class CaptureLineInputStream extends InputStream {

    private static final long IDLE_POLL_MILLIS = 10L;
    private static final long WATCHDOG_INTERVAL_MILLIS = 250L;

    private final TargetDataLine line;
    private final int frameSize;
    private final long stallTimeoutMillis;
    private final long stallTimeoutNanos;
    private final Thread watchdog;
    // 0 until the first read, so slow pipeline setup after opening the line isn't counted as a stall.
    private volatile long lastDataNanos;
    private volatile boolean stalled;
    private volatile boolean closed;

    CaptureLineInputStream(TargetDataLine line, long stallTimeoutMillis) {
        this.line = line;
        this.frameSize = Math.max(1, line.getFormat().getFrameSize());
        this.stallTimeoutMillis = stallTimeoutMillis;
        this.stallTimeoutNanos = TimeUnit.MILLISECONDS.toNanos(stallTimeoutMillis);
        this.watchdog = new Thread(this::watch, "input-device-watchdog");
        this.watchdog.setDaemon(true);
        this.watchdog.start();
    }

    @Override
    public int read() throws IOException {
        if (this.frameSize != 1) {
            throw new IOException("cannot read a single byte when the frame size is " + this.frameSize);
        }
        byte[] one = new byte[1];
        int n = read(one, 0, 1);
        return (n <= 0) ? -1 : (one[0] & 0xFF);
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        int aligned = length - (length % this.frameSize);
        if (aligned <= 0) {
            return 0;
        }
        if (this.lastDataNanos == 0L) {
            this.lastDataNanos = System.nanoTime();
        }
        while (true) {
            if (this.closed) {
                return -1;
            }
            if (this.stalled) {
                throw new IOException("input device delivered no audio for " + this.stallTimeoutMillis + " ms");
            }
            if (!this.line.isOpen()) {
                throw new IOException("input device line was closed");
            }
            int n;
            try {
                n = this.line.read(buffer, offset, aligned);
            } catch (RuntimeException readException) {
                throw new IOException("input device read failed: " + readException.getMessage(), readException);
            }
            if (n > 0) {
                this.lastDataNanos = System.nanoTime();
                return n;
            }
            if (System.nanoTime() - this.lastDataNanos >= this.stallTimeoutNanos) {
                this.stalled = true;
                continue;
            }
            try {
                Thread.sleep(IDLE_POLL_MILLIS);
            } catch (InterruptedException interruptedException) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("interrupted while waiting for input device audio");
            }
        }
    }

    @Override
    public int available() {
        try {
            return this.line.isOpen() ? this.line.available() : 0;
        } catch (RuntimeException ignored) {
            return 0;
        }
    }

    @Override
    public void close() {
        this.closed = true;
        this.watchdog.interrupt();
    }

    private void watch() {
        while (!this.closed) {
            try {
                Thread.sleep(WATCHDOG_INTERVAL_MILLIS);
            } catch (InterruptedException interruptedException) {
                return;
            }
            long last = this.lastDataNanos;
            if (!this.stalled && last != 0L && System.nanoTime() - last >= this.stallTimeoutNanos) {
                this.stalled = true;
                try {
                    this.line.stop();
                } catch (RuntimeException ignored) {
                    // The device is already gone; the reader will see the stall flag.
                }
            }
        }
    }
}
