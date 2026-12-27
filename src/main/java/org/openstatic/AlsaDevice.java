package org.openstatic;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.Mixer;
import javax.sound.sampled.SourceDataLine;
import javax.sound.sampled.TargetDataLine;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A Linux sound device used through the {@code arecord}/{@code aplay} command-line tools.
 *
 * <p>Java Sound finds no devices in the GraalVM native image on Linux, so there the devices are listed
 * with {@code arecord -l}/{@code aplay -l} and audio is exchanged with the tool as raw PCM over a pipe.
 */
final class AlsaDevice {

    enum Direction {
        CAPTURE("arecord", "input", TargetDataLine.class),
        PLAYBACK("aplay", "output", SourceDataLine.class);

        final String tool;
        final String label;
        private final Class<?> lineClass;

        Direction(String tool, String label, Class<?> lineClass) {
            this.tool = tool;
            this.label = label;
            this.lineClass = lineClass;
        }
    }

    private static final Pattern CARD_LINE =
            Pattern.compile("^card (\\d+): (.*?) \\[(.*)\\], device (\\d+): (.*) \\[(.*)\\]\\s*$");
    private static final Pattern PCM_ADDRESS = Pattern.compile("[A-Za-z0-9_]+:\\S+");
    // Short periods keep latency low; the start delay is the cushion rebuilt after each gap in playback.
    private static final String PERIOD_MICROS = "20000";
    private static final String BUFFER_MICROS = "500000";
    private static final String START_DELAY_MICROS = "100000";
    private static final long STARTUP_CHECK_MILLIS = 200L;

    private final Direction direction;
    private final String pcm;
    private final String name;
    private final String description;

    private AlsaDevice(Direction direction, String pcm, String name, String description) {
        this.direction = direction;
        this.pcm = pcm;
        this.name = name;
        this.description = description;
    }

    String getName() {
        return this.name;
    }

    /** Card and device names, or {@code null} for a PCM that was selected by its ALSA name. */
    String getDescription() {
        return this.description;
    }

    @Override
    public String toString() {
        return (this.description == null) ? this.name : this.name + " (" + this.description + ")";
    }

    static boolean isLinux() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux");
    }

    /**
     * True when {@code direction} should go through the ALSA tools: on Linux with the tool installed, in
     * the native image, or on a JVM whose Java Sound sees no such device.
     */
    static boolean isBackendFor(Direction direction) {
        return isLinux()
                && isOnPath(direction.tool)
                && (System.getProperty("org.graalvm.nativeimage.imagecode") != null || !javaSoundHasDevice(direction));
    }

    private static boolean javaSoundHasDevice(Direction direction) {
        DataLine.Info anyLine = new DataLine.Info(direction.lineClass, null);
        for (Mixer.Info info : AudioSystem.getMixerInfo()) {
            if (AudioSystem.getMixer(info).isLineSupported(anyLine)) {
                return true;
            }
        }
        return false;
    }

    static boolean isOnPath(String tool) {
        String path = System.getenv("PATH");
        if (path != null) {
            for (String directory : path.split(File.pathSeparator)) {
                if (!directory.isEmpty() && new File(directory, tool).canExecute()) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Hardware devices in card order; a device's position is its index for {@code --input-dev}/{@code --output-dev}. */
    static List<AlsaDevice> list(Direction direction) throws IOException {
        return parseList(direction, runTool(direction, "-l"));
    }

    static List<AlsaDevice> parseList(Direction direction, String output) {
        List<AlsaDevice> devices = new ArrayList<>();
        for (String line : output.split("\\R")) {
            Matcher matcher = CARD_LINE.matcher(line);
            if (matcher.matches()) {
                // plughw converts rates, channel counts and sample formats the hardware lacks.
                String pcm = "plughw:" + matcher.group(1) + "," + matcher.group(4);
                devices.add(new AlsaDevice(direction, pcm, matcher.group(2) + " [" + pcm + "]",
                        matcher.group(3) + ", " + matcher.group(5) + ", " + matcher.group(6)));
            }
        }
        return devices;
    }

    /**
     * Finds a device by index, name, ALSA PCM name (such as {@code default}, {@code pulse} or
     * {@code hw:1,0}) or part of its name or description.
     */
    static AlsaDevice resolve(Direction direction, String selector) throws IOException {
        return resolve(direction, selector.trim(), list(direction), pcmNames(runTool(direction, "-L")));
    }

    static AlsaDevice resolve(Direction direction, String selector, List<AlsaDevice> devices, List<String> pcmNames)
            throws IOException {
        if (selector.matches("\\d+")) {
            int index;
            try {
                index = Integer.parseInt(selector);
            } catch (NumberFormatException tooLarge) {
                index = Integer.MAX_VALUE;
            }
            if (index >= devices.size()) {
                throw new IOException("Audio device index out of range: " + selector);
            }
            return devices.get(index);
        }
        for (AlsaDevice device : devices) {
            if (device.name.equalsIgnoreCase(selector)) {
                return device;
            }
        }
        if (pcmNames.contains(selector) || PCM_ADDRESS.matcher(selector).matches()) {
            return new AlsaDevice(direction, selector, selector, null);
        }
        String wanted = selector.toLowerCase(Locale.ROOT);
        for (AlsaDevice device : devices) {
            if (device.toString().toLowerCase(Locale.ROOT).contains(wanted)) {
                return device;
            }
        }
        throw new IOException("No matching " + direction.label + " device for selector '" + selector
                + "'; use --" + direction.label + "-devs to list devices");
    }

    /** Names from {@code arecord -L}/{@code aplay -L}, whose descriptions are on indented lines. */
    static List<String> pcmNames(String output) {
        List<String> names = new ArrayList<>();
        for (String line : output.split("\\R")) {
            if (!line.isEmpty() && !Character.isWhitespace(line.charAt(0))) {
                names.add(line.trim());
            }
        }
        return names;
    }

    private static String runTool(Direction direction, String option) throws IOException {
        // Fails with no output when there are no sound cards, which reads as an empty list.
        Process process = toolProcess(List.of(direction.tool, option))
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        process.getOutputStream().close();
        try (InputStream output = process.getInputStream()) {
            return new String(output.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static ProcessBuilder toolProcess(List<String> command) {
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.environment().put("LC_ALL", "C");
        return builder;
    }

    /**
     * Starts the tool streaming raw PCM: capture on its stdout, playback on its stdin.
     *
     * @throws IOException if it exits straight away, e.g. because the device is busy
     */
    Process open(AudioFormat format) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of(this.direction.tool,
                "-D", this.pcm,
                "-t", "raw",
                "-f", formatName(format),
                "-r", Integer.toString(Math.round(format.getSampleRate())),
                "-c", Integer.toString(format.getChannels()),
                "-F", PERIOD_MICROS,
                "-B", BUFFER_MICROS));
        if (this.direction == Direction.PLAYBACK) {
            command.add("-R");
            command.add(START_DELAY_MICROS);
        }
        Process process = toolProcess(command).start();
        if (process.waitFor(STARTUP_CHECK_MILLIS, TimeUnit.MILLISECONDS)) {
            String error = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            throw new IOException(error.isEmpty()
                    ? this.direction.tool + " exited with code " + process.exitValue()
                    : error.replaceAll("\\s*\\R\\s*", "; "));
        }
        return process;
    }

    static String formatName(AudioFormat format) throws IOException {
        boolean signed = AudioFormat.Encoding.PCM_SIGNED.equals(format.getEncoding());
        String prefix = signed ? "S" : "U";
        String order = format.isBigEndian() ? "BE" : "LE";
        switch (format.getSampleSizeInBits()) {
            case 8:
                return prefix + "8";
            case 16:
            case 32:
                return prefix + format.getSampleSizeInBits() + "_" + order;
            case 24:
                return prefix + "24_3" + order;
            default:
                throw new IOException("ALSA devices support 8, 16, 24 or 32-bit audio, not "
                        + format.getSampleSizeInBits() + "-bit");
        }
    }

    /** True for output worth logging, i.e. not the start banner or the underrun reported after every gap. */
    static boolean isNotableMessage(String line) {
        return !line.isBlank()
                && !line.startsWith("Recording ")
                && !line.startsWith("Playing ")
                && !line.startsWith("underrun!!!");
    }

    /** Captured PCM that fails if the device stops delivering audio, like {@link CaptureLineInputStream}. */
    static final class CaptureStream extends InputStream {

        private static final long POLL_MILLIS = 5L;

        private final Process process;
        private final InputStream input;
        private final long stallTimeoutMillis;

        CaptureStream(Process process, long stallTimeoutMillis) {
            this.process = process;
            this.input = process.getInputStream();
            this.stallTimeoutMillis = stallTimeoutMillis;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return (read(one, 0, 1) < 0) ? -1 : (one[0] & 0xFF);
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            long waitingSinceNanos = System.nanoTime();
            while (this.process.isAlive() && this.input.available() == 0) {
                if (System.nanoTime() - waitingSinceNanos >= TimeUnit.MILLISECONDS.toNanos(this.stallTimeoutMillis)) {
                    throw new IOException("input device delivered no audio for " + this.stallTimeoutMillis + " ms");
                }
                try {
                    Thread.sleep(POLL_MILLIS);
                } catch (InterruptedException interruptedException) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException("interrupted while waiting for input device audio");
                }
            }
            return this.input.read(buffer, offset, length);
        }

        @Override
        public void close() throws IOException {
            this.process.destroy();
            this.input.close();
        }
    }
}
