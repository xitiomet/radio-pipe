package org.openstatic;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/** A Raspberry Pi header GPIO pin through sysfs (/sys/class/gpio), by BCM number, without native code. */
public class GpioPin implements Closeable {
    /** Highest BCM number on the 40-pin header; higher ones drive on-board hardware such as the SD card. */
    public static final int MAX_PIN = 27;
    private static final File SYSFS_ROOT = new File("/sys/class/gpio");
    private static final int OPEN_ATTEMPTS = 20;
    private static final long OPEN_RETRY_MILLIS = 50L;

    private final int pin;
    private final boolean activeHigh;
    private final boolean output;
    private final File value;
    private boolean closed = false;

    private GpioPin(int pin, boolean activeHigh, boolean output) throws IOException {
        this.pin = pin;
        this.activeHigh = activeHigh;
        this.output = output;
        try {
            int line = lineNumber(pin);
            File dir = new File(SYSFS_ROOT, "gpio" + line);
            if (!dir.exists()) {
                write(new File(SYSFS_ROOT, "export"), Integer.toString(line));
            }
            this.value = new File(dir, "value");
            configure(dir);
        } catch (IOException e) {
            throw new IOException("GPIO " + pin + " unavailable (needs a Raspberry Pi, a pin no other program is using,"
                    + " and access through the gpio group): " + e, e);
        }
    }

    public static GpioPin openInput(int pin, boolean activeHigh) throws IOException {
        return new GpioPin(pin, activeHigh, false);
    }

    /** Opens the pin as an output that starts at its inactive level. */
    public static GpioPin openOutput(int pin, boolean activeHigh) throws IOException {
        return new GpioPin(pin, activeHigh, true);
    }

    public int getPin() {
        return this.pin;
    }

    public boolean isActive() throws IOException {
        String level = read(this.value);
        if (!level.equals("0") && !level.equals("1")) {
            throw new IOException("unexpected value '" + level + "'");
        }
        return level.equals("1") == this.activeHigh;
    }

    /** Drives the output; ignored once closed, so nothing can re-assert it during shutdown. */
    public synchronized void setActive(boolean active) throws IOException {
        if (!this.closed) {
            write(this.value, (active == this.activeHigh) ? "1" : "0");
        }
    }

    /** Leaves an output driven at its inactive level; unexporting it would let the pin float. */
    @Override
    public synchronized void close() throws IOException {
        if (this.output) {
            setActive(false);
        }
        this.closed = true;
    }

    private void configure(File dir) throws IOException {
        // udev grants the gpio group access to a newly exported pin a moment later.
        for (int attempt = 1; ; attempt++) {
            try {
                File activeLow = new File(dir, "active_low");
                if (activeLow.exists() && !"0".equals(read(activeLow))) {
                    write(activeLow, "0");
                }
                // For outputs, "high"/"low" set direction and level together, so the pin never glitches active.
                write(new File(dir, "direction"), !this.output ? "in" : (this.activeHigh ? "low" : "high"));
                if (this.output) {
                    setActive(false);
                }
                return;
            } catch (IOException e) {
                if (attempt == OPEN_ATTEMPTS) {
                    throw e;
                }
                try {
                    Thread.sleep(OPEN_RETRY_MILLIS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    /** The sysfs number of pin: the base of the SoC's pinctrl-* chip (bcm2835, bcm2711, rp1) plus pin. */
    private static int lineNumber(int pin) throws IOException {
        File[] chips = SYSFS_ROOT.listFiles(f -> f.getName().startsWith("gpiochip"));
        if (chips != null) {
            for (File chip : chips) {
                if (read(new File(chip, "label")).startsWith("pinctrl-")
                        && pin < Integer.parseInt(read(new File(chip, "ngpio")))) {
                    return Integer.parseInt(read(new File(chip, "base"))) + pin;
                }
            }
        }
        throw new IOException("no Raspberry Pi GPIO chip under " + SYSFS_ROOT);
    }

    private static String read(File file) throws IOException {
        return Files.readString(file.toPath(), StandardCharsets.US_ASCII).trim();
    }

    private static void write(File file, String text) throws IOException {
        Files.writeString(file.toPath(), text, StandardCharsets.US_ASCII);
    }
}
