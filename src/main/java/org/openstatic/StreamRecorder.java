package org.openstatic;

import org.json.JSONObject;

import javax.sound.sampled.*;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * Utility that connects to a live Icecast/Shoutcast URL, tunes in to another
 * radio-pipe instance over its websocket API, or reads audio from
 * stdin (containerized or raw PCM), decodes the audio, and
 * writes out "clips" whenever the stream is not silent.  Each clip is written
 * to a WAV file inside a folder named for the current date; the filename is the
 * time when the clip began.
 *
 * The detector is extremely simple: it converts the incoming stream to
 * signed 16‑bit PCM and computes a short‑term RMS value.  When the RMS drops
 * below the configured threshold for a configurable amount of time the
 * collector closes the current clip and waits for new audio.
 */
public class StreamRecorder {
    private static final String ANSI_RESET = "\u001B[0m";
    private static final String ANSI_RED = "\u001B[31m";
    private static final String ANSI_GREEN = "\u001B[32m";
    private static final String ANSI_YELLOW = "\u001B[33m";
    private static final String ANSI_BLUE = "\u001B[34m";
    private static final String ANSI_CYAN = "\u001B[36m";
    private static final long STDOUT_READ_POLL_MILLIS = 20L;
    private static final long DEFAULT_STDOUT_PAD_DELAY_MILLIS = 500L;
    private static final long DEFAULT_INPUT_DEJITTER_MILLIS = 250L;
    private static final long INPUT_STALL_STATUS_GRACE_MILLIS = 500L;
    private static final long MAX_STALL_PAD_CATCH_UP_MILLIS = 1000L;
    private static final double DIGITAL_SILENCE_DB = -90.0;
    private static final double INPUT_BACKLOG_TRIM_TRIGGER_MULTIPLIER = 4.0;
    private static final double INPUT_BACKLOG_TRIM_TARGET_MULTIPLIER = 1.5;
    private static final double INPUT_BACKLOG_HARDCAP_MULTIPLIER = 8.0;
    private static final long PIPE_RESTART_BACKOFF_MILLIS = 10000L;
    private static final long INPUT_DEVICE_STALL_TIMEOUT_MILLIS = 3000L;
    private static final long INPUT_DEVICE_RETRY_MIN_MILLIS = 1000L;
    private static final long INPUT_DEVICE_RETRY_MAX_MILLIS = 5000L;
    private static final double AUTO_GAIN_TARGET_DB = -12.0;
    private static final double AUTO_GAIN_MAX_DB = 30.0;
    private static final double AUTO_GAIN_ATTACK_DB_PER_SEC = 15.0;
    private static final double AUTO_GAIN_RELEASE_DB_PER_SEC = 25.0;
    private final URL streamUrl;
    private final InputStream stdinInput;
    private final boolean stdinMode;
    private final boolean stdinRawMode;
    private final AudioFormat stdinRawFormat;
    private final Path baseDir;
    private final double silenceDurationSeconds;
    private final RmsGate rmsGate;
    private final float outputSampleRate;
    private final int outputChannels;
    private final int outputBitDepth;
    private final boolean outputBigEndian;
    private final List<String> onWriteCommand;
    private final String streamNameOverride;
    private volatile boolean running = true;
    private volatile String streamTitle;
    private volatile Consumer<String> streamNameListener;
    private volatile Consumer<AudioFormat> audioFormatListener;
    private volatile String streamLabel;
    private volatile Integer requiredDcsCode;
    private volatile String requiredDcsLabel;
    private volatile Double requiredCtcssToneHz;
    private volatile String requiredCtcssLabel;
    private volatile long inputDejitterMillis;
    private volatile double gateHoldSeconds;
    private volatile GpioPin pttPin;
    private volatile GpioPin cosPin;
    private boolean pttGateOpen = false;
    private boolean pttReadFailed = false;
    private boolean cosActive = false;
    private boolean cosWriteFailed = false;
    private volatile boolean stdoutEnabled;
    private volatile boolean stdoutRawMode;
    private volatile AudioFormat stdoutRawFormat;
    private volatile boolean stdoutPadMode;
    private volatile long stdoutPadDelayMillis;
    private volatile boolean stdoutRawConversionWarned;
    private volatile boolean stdoutConfigLogged;
    private volatile boolean deviceOutputEnabled;
    private volatile String deviceOutputSelector;
    private volatile boolean deviceOutputConversionWarned;
    private volatile boolean deviceConfigLogged;
    private final List<PipeOutputTarget> pipeOutputTargets;
    private volatile List<PipeOutputSession> activePipeSessions = Collections.emptyList();
    private volatile boolean pipeConfigLogged;
    private volatile String pipeInputCommand;
    private volatile boolean pipeInputRawMode;
    private volatile AudioFormat pipeInputRawFormat;
    private volatile Process pipeInputProcess;
    private volatile double outputGainDb;
    private volatile boolean autoGainEnabled;
    private volatile double smoothedAutoGainDb;
    private volatile boolean voiceFilterEnabled;
    private volatile boolean deemphasisEnabled;
    private volatile double deemphasisTau;
    private IqDemodulator.Mode iqMode;
    private double iqBandwidth;
    private boolean bandPassEnabled;
    private double bandPassLowHz;
    private double bandPassHighHz;
    private volatile boolean radioPipeSource;
    private volatile boolean stdoutFollowsRadioPipeRate;
    private volatile boolean deviceFollowsRadioPipeRate;
    // Rate of the connected radio-pipe host, or 0 while the source is anything else.
    private float radioPipeSampleRate;
    // First radio-pipe rate seen. Raw consumers cannot be told about a rate change, so theirs never moves.
    private float radioPipeRawOutputRate;
    private volatile String inputDeviceSelector;
    private volatile AudioFormat inputDeviceCaptureFormat;
    private volatile ApiWebSocketServer apiWebSocketServer;
    private final AtomicLong inputBytesTotal = new AtomicLong();
    private long lastInputBytesSampleTotal = 0L;
    private long lastInputBytesSampleNanos = 0L;
    private long inputBytesPerSecond = 0L;
    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ISO_DATE;
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HHmmss");
    private static final DateTimeFormatter LOG_TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    public StreamRecorder(URL streamUrl,
                          Path baseDir,
                          double silenceThresholdDb,
                          double silenceDurationSeconds,
                          float outputSampleRate,
                          int outputChannels,
                          int outputBitDepth,
                  boolean outputBigEndian,
                          String onWriteProgram) {
        this(streamUrl, baseDir, silenceThresholdDb, silenceDurationSeconds, outputSampleRate,
            outputChannels, outputBitDepth, outputBigEndian, onWriteProgram, null);
    }

    public StreamRecorder(URL streamUrl,
                          Path baseDir,
                          double silenceThresholdDb,
                          double silenceDurationSeconds,
                          float outputSampleRate,
                          int outputChannels,
                          int outputBitDepth,
                  boolean outputBigEndian,
                          String onWriteProgram,
                          String streamNameOverride) {
        this(streamUrl, null, false, false, null, streamUrl.getPath(), baseDir, silenceThresholdDb,
            silenceDurationSeconds, outputSampleRate, outputChannels, outputBitDepth, outputBigEndian,
                onWriteProgram, streamNameOverride);
    }

    public StreamRecorder(InputStream stdinInput,
                          Path baseDir,
                          double silenceThresholdDb,
                          double silenceDurationSeconds,
                          float outputSampleRate,
                          int outputChannels,
                          int outputBitDepth,
                  boolean outputBigEndian,
                          String onWriteProgram) {
        this(stdinInput, baseDir, silenceThresholdDb, silenceDurationSeconds, outputSampleRate,
            outputChannels, outputBitDepth, outputBigEndian, onWriteProgram, null);
    }

    public StreamRecorder(InputStream stdinInput,
                          Path baseDir,
                          double silenceThresholdDb,
                          double silenceDurationSeconds,
                          float outputSampleRate,
                          int outputChannels,
                          int outputBitDepth,
                  boolean outputBigEndian,
                          String onWriteProgram,
                          String streamNameOverride) {
        this(null, stdinInput, true, false, null, "stdin", baseDir, silenceThresholdDb,
            silenceDurationSeconds, outputSampleRate, outputChannels, outputBitDepth, outputBigEndian,
                onWriteProgram, streamNameOverride);
    }

    public StreamRecorder(InputStream stdinInput,
                          AudioFormat stdinRawFormat,
                          Path baseDir,
                          double silenceThresholdDb,
                          double silenceDurationSeconds,
                          float outputSampleRate,
                          int outputChannels,
                          int outputBitDepth,
                  boolean outputBigEndian,
                          String onWriteProgram) {
        this(stdinInput, stdinRawFormat, baseDir, silenceThresholdDb, silenceDurationSeconds,
            outputSampleRate, outputChannels, outputBitDepth, outputBigEndian, onWriteProgram, null);
    }

    public StreamRecorder(InputStream stdinInput,
                          AudioFormat stdinRawFormat,
                          Path baseDir,
                          double silenceThresholdDb,
                          double silenceDurationSeconds,
                          float outputSampleRate,
                          int outputChannels,
                          int outputBitDepth,
                  boolean outputBigEndian,
                          String onWriteProgram,
                          String streamNameOverride) {
        this(null, stdinInput, true, true, stdinRawFormat, "stdin", baseDir, silenceThresholdDb,
            silenceDurationSeconds, outputSampleRate, outputChannels, outputBitDepth, outputBigEndian,
                onWriteProgram, streamNameOverride);
    }

    private StreamRecorder(URL streamUrl,
                           InputStream stdinInput,
                           boolean stdinMode,
                           boolean stdinRawMode,
                           AudioFormat stdinRawFormat,
                           String initialLabel,
                           Path baseDir,
                           double silenceThresholdDb,
                           double silenceDurationSeconds,
                           float outputSampleRate,
                           int outputChannels,
                           int outputBitDepth,
                           boolean outputBigEndian,
                           String onWriteProgram,
                           String streamNameOverride) {
        this.streamUrl = streamUrl;
        this.stdinInput = stdinInput;
        this.stdinMode = stdinMode;
        this.stdinRawMode = stdinRawMode;
        this.stdinRawFormat = stdinRawFormat;
        this.baseDir = baseDir;
        this.silenceDurationSeconds = silenceDurationSeconds;
        this.rmsGate = new RmsGate(silenceThresholdDb);
        this.outputSampleRate = outputSampleRate;
        this.outputChannels = outputChannels;
        this.outputBitDepth = outputBitDepth;
        this.outputBigEndian = outputBigEndian;
        this.onWriteCommand = parseCommandLine(onWriteProgram);
        this.streamNameOverride = isBlank(streamNameOverride) ? null : streamNameOverride.trim();
        this.streamTitle = normalizeStreamTitle((this.streamNameOverride != null)
            ? this.streamNameOverride
            : initialLabel);
        this.streamLabel = sanitizeStreamName(this.streamTitle);
        this.requiredDcsCode = null;
        this.requiredDcsLabel = null;
        this.requiredCtcssToneHz = null;
        this.requiredCtcssLabel = null;
        this.inputDejitterMillis = DEFAULT_INPUT_DEJITTER_MILLIS;
        this.gateHoldSeconds = 1.0;
        this.stdoutEnabled = false;
        this.stdoutRawMode = false;
        this.stdoutRawFormat = null;
        this.stdoutPadMode = false;
        this.stdoutPadDelayMillis = DEFAULT_STDOUT_PAD_DELAY_MILLIS;
        this.stdoutRawConversionWarned = false;
        this.stdoutConfigLogged = false;
        this.deviceOutputEnabled = false;
        this.deviceOutputSelector = null;
        this.deviceOutputConversionWarned = false;
        this.deviceConfigLogged = false;
        this.pipeOutputTargets = new ArrayList<>();
        this.pipeConfigLogged = false;
        this.pipeInputCommand = null;
        this.pipeInputRawMode = false;
        this.pipeInputRawFormat = null;
        this.pipeInputProcess = null;
        this.outputGainDb = 0.0;
        this.autoGainEnabled = false;
        this.smoothedAutoGainDb = 0.0;
        this.voiceFilterEnabled = false;
        this.deemphasisEnabled = false;
        this.deemphasisTau = DeemphasisFilter.TAU_75_US;
        this.radioPipeSource = false;
        this.stdoutFollowsRadioPipeRate = false;
        this.deviceFollowsRadioPipeRate = false;
        this.radioPipeSampleRate = 0.0f;
        this.radioPipeRawOutputRate = 0.0f;
        this.inputDeviceSelector = null;
        this.inputDeviceCaptureFormat = null;
        this.apiWebSocketServer = null;
    }

    public void stop() {
        running = false;
        Process activePipeInputProcess = this.pipeInputProcess;
        if (activePipeInputProcess != null) {
            activePipeInputProcess.destroy();
        }
        log("STOP", ANSI_YELLOW, "Shutdown requested, finishing current write before exit.");
    }

    public void setRequiredDcsCode(Integer dcsCode) {
        if (dcsCode == null) {
            this.requiredDcsCode = null;
            this.requiredDcsLabel = null;
            return;
        }
        if (!DcsDetector.isStandardCode(dcsCode)) {
            throw new IllegalArgumentException("DCS code " + formatDcsCode(dcsCode) + " is not a standard DCS code");
        }
        this.requiredDcsLabel = formatDcsCode(dcsCode);
        this.requiredDcsCode = dcsCode;
    }

    public Integer getRequiredDcsCode() {
        return this.requiredDcsCode;
    }

    public void setRequiredCtcssTone(Double toneHz) {
        if (toneHz == null) {
            this.requiredCtcssToneHz = null;
            this.requiredCtcssLabel = null;
            return;
        }
        Double standardTone = Double.isFinite(toneHz) ? CtcssDetector.standardTone(toneHz) : null;
        if (standardTone == null) {
            throw new IllegalArgumentException("CTCSS tone " + toneHz
                    + " Hz is not a standard CTCSS tone (67.0-254.1 Hz, e.g. 100.0)");
        }
        this.requiredCtcssLabel = formatCtcssTone(standardTone);
        this.requiredCtcssToneHz = standardTone;
    }

    public Double getRequiredCtcssToneHz() {
        return this.requiredCtcssToneHz;
    }

    public void setGateHoldSeconds(double gateHoldSeconds) {
        if (gateHoldSeconds < 0.0) {
            throw new IllegalArgumentException("gate hold must be >= 0 seconds");
        }
        this.gateHoldSeconds = gateHoldSeconds;
    }

    /** Adds a gate that only opens while the (already opened) input pin is active; null for no PTT gate. */
    public void setPttPin(GpioPin pttPin) {
        this.pttPin = pttPin;
    }

    /** Drives the (already opened) output pin active while every gate is open; null for no COS output. */
    public void setCosPin(GpioPin cosPin) {
        this.cosPin = cosPin;
    }

    public void setInputDejitterMillis(long inputDejitterMillis) {
        if (inputDejitterMillis < 0L) {
            throw new IllegalArgumentException("input de-jitter must be >= 0 milliseconds");
        }
        this.inputDejitterMillis = inputDejitterMillis;
    }

    public void setStdoutOutput(boolean enabled,
                                boolean rawMode,
                                AudioFormat rawFormat,
                                boolean padMode,
                                long padDelayMillis) {
        if (!enabled) {
            this.stdoutEnabled = false;
            this.stdoutRawMode = false;
            this.stdoutRawFormat = null;
            this.stdoutPadMode = false;
            this.stdoutPadDelayMillis = DEFAULT_STDOUT_PAD_DELAY_MILLIS;
            this.stdoutRawConversionWarned = false;
            this.stdoutConfigLogged = false;
            return;
        }

        if (rawMode && rawFormat == null) {
            throw new IllegalArgumentException("stdout raw mode requires a format");
        }

        this.stdoutEnabled = true;
        this.stdoutRawMode = rawMode;
        this.stdoutRawFormat = rawMode ? rawFormat : null;
        this.stdoutPadMode = rawMode && padMode;
        this.stdoutPadDelayMillis = Math.max(0L, padDelayMillis);
        this.stdoutRawConversionWarned = false;
        this.stdoutConfigLogged = false;
    }

    public void setApiWebSocketServer(ApiWebSocketServer apiWebSocketServer) {
        this.apiWebSocketServer = apiWebSocketServer;
    }

    /** Reports the current stream name to the listener now, and again whenever it may have changed. */
    public void setStreamNameListener(Consumer<String> listener) {
        this.streamNameListener = listener;
        listener.accept(this.streamTitle);
    }

    /** Sets a listener for the format audio is monitored in, called each time the source starts. */
    public void setAudioFormatListener(Consumer<AudioFormat> listener) {
        this.audioFormatListener = listener;
    }

    public void setDeviceOutput(String deviceSelector) {
        if (isBlank(deviceSelector)) {
            this.deviceOutputEnabled = false;
            this.deviceOutputSelector = null;
            this.deviceOutputConversionWarned = false;
            this.deviceConfigLogged = false;
            return;
        }

        this.deviceOutputEnabled = true;
        this.deviceOutputSelector = deviceSelector.trim();
        this.deviceOutputConversionWarned = false;
        this.deviceConfigLogged = false;
    }

    public void setDeviceInput(String deviceSelector, AudioFormat captureFormat) {
        this.inputDeviceSelector = isBlank(deviceSelector) ? null : deviceSelector.trim();
        this.inputDeviceCaptureFormat = captureFormat;
    }

    /**
     * Treats the stream URL as a radio-pipe websocket server without checking its HTTP {@code Server}
     * header first (a reverse proxy may replace that header).
     */
    public void setRadioPipeSource(boolean radioPipeSource) {
        this.radioPipeSource = radioPipeSource;
    }

    /**
     * Makes raw stdout and/or the output device use the sample rate of a radio-pipe source instead of
     * their configured one. Has no effect on other sources; see
     * {@link PipeOutputTarget#withRadioPipeRate(boolean)} for raw pipe outputs.
     */
    public void setLiveOutputsFollowRadioPipeRate(boolean stdout, boolean device) {
        this.stdoutFollowsRadioPipeRate = stdout;
        this.deviceFollowsRadioPipeRate = device;
    }

    private static AudioFormat withSampleRate(AudioFormat format, float sampleRate) {
        if (format == null || sampleRate <= 0.0f) {
            return format;
        }
        return new AudioFormat(format.getEncoding(), sampleRate, format.getSampleSizeInBits(),
                format.getChannels(), format.getFrameSize(), sampleRate, format.isBigEndian());
    }

    private AudioFormat stdoutRawTargetFormat() {
        return this.stdoutFollowsRadioPipeRate
                ? withSampleRate(this.stdoutRawFormat, this.radioPipeRawOutputRate)
                : this.stdoutRawFormat;
    }

    private AudioFormat pipeRawTargetFormat(PipeOutputTarget target) {
        return target.followsRadioPipeRate
                ? withSampleRate(target.rawFormat, this.radioPipeRawOutputRate)
                : target.rawFormat;
    }

    private AudioFormat devicePreferredFormat(AudioFormat clipOutputFormat) {
        return this.deviceFollowsRadioPipeRate
                ? withSampleRate(clipOutputFormat, this.radioPipeSampleRate)
                : clipOutputFormat;
    }

    public void setPipeOutputs(String[] pipeCommands) {
        List<PipeOutputTarget> targets = new ArrayList<>();
        if (pipeCommands != null) {
            for (String pipeCommand : pipeCommands) {
                if (!isBlank(pipeCommand)) {
                    targets.add(PipeOutputTarget.wav(pipeCommand.trim()));
                }
            }
        }
        setPipeOutputs(targets);
    }

    public void setPipeOutputs(List<PipeOutputTarget> targets) {
        this.pipeOutputTargets.clear();
        if (targets != null) {
            for (PipeOutputTarget target : targets) {
                if (target != null && !isBlank(target.command)) {
                    this.pipeOutputTargets.add(target.normalized());
                }
            }
        }
        this.pipeConfigLogged = false;
    }

    public void setPipeRawOutput(boolean rawMode, AudioFormat rawFormat) {
        setPipeRawOutput(rawMode, rawFormat, false, DEFAULT_STDOUT_PAD_DELAY_MILLIS);
    }

    public void setPipeRawOutput(boolean rawMode,
                                 AudioFormat rawFormat,
                                 boolean padMode,
                                 long padDelayMillis) {
        if (this.pipeOutputTargets.isEmpty()) {
            this.pipeConfigLogged = false;
            return;
        }

        List<PipeOutputTarget> remappedTargets = new ArrayList<>(this.pipeOutputTargets.size());
        for (PipeOutputTarget existing : this.pipeOutputTargets) {
            if (!rawMode) {
                remappedTargets.add(new PipeOutputTarget(existing.command, existing.name, existing.enabled,
                        false, null, false, 0L, false));
            } else {
                if (rawFormat == null) {
                    throw new IllegalArgumentException("pipe raw mode requires a format");
                }
                remappedTargets.add(new PipeOutputTarget(existing.command, existing.name, existing.enabled,
                        true, rawFormat, padMode, padDelayMillis, false));
            }
        }
        this.pipeOutputTargets.clear();
        this.pipeOutputTargets.addAll(remappedTargets);
        this.pipeConfigLogged = false;
    }

    /**
     * Enables or disables a configured pipe output (index in command-line order). The processing loop
     * stops a disabled command's process and relaunches it once re-enabled.
     */
    public PipeOutputTarget setPipeOutputEnabled(int index, boolean enabled) {
        int count = this.pipeOutputTargets.size();
        if (count == 0) {
            throw new IllegalArgumentException("no pipe outputs are configured");
        }
        if (index < 0 || index >= count) {
            throw new IllegalArgumentException("pipe output index " + index + " is out of range (0-" + (count - 1) + ")");
        }
        PipeOutputTarget target = this.pipeOutputTargets.get(index);
        target.enabled = enabled;
        return target;
    }

    public void setPipeInput(String command, boolean rawMode, AudioFormat rawFormat) {
        if (isBlank(command)) {
            this.pipeInputCommand = null;
            this.pipeInputRawMode = false;
            this.pipeInputRawFormat = null;
            return;
        }
        if (rawMode && rawFormat == null) {
            throw new IllegalArgumentException("pipe-input raw mode requires a format");
        }

        this.pipeInputCommand = command.trim();
        this.pipeInputRawMode = rawMode;
        this.pipeInputRawFormat = rawMode ? rawFormat : null;
    }

    public void setGainControl(double gainDb, boolean autoGainEnabled) {
        setOutputGainDb(gainDb);
        setAutoGainEnabled(autoGainEnabled);
    }

    public void setOutputGainDb(double gainDb) {
        if (!Double.isFinite(gainDb)) {
            throw new IllegalArgumentException("gain must be a finite numeric value in dB");
        }
        if (gainDb < -60.0 || gainDb > 60.0) {
            throw new IllegalArgumentException("gain must be between -60 and +60 dB");
        }
        this.outputGainDb = gainDb;
    }

    public void setAutoGainEnabled(boolean autoGainEnabled) {
        this.autoGainEnabled = autoGainEnabled;
        this.smoothedAutoGainDb = 0.0;
    }

    public double getOutputGainDb() {
        return this.outputGainDb;
    }

    public boolean isAutoGainEnabled() {
        return this.autoGainEnabled;
    }

    public boolean isVoiceFilterEnabled() {
        return this.voiceFilterEnabled;
    }

    public boolean isDeemphasisEnabled() {
        return this.deemphasisEnabled;
    }

    void setIqMode(IqDemodulator.Mode mode, double bandwidth) {
        this.iqMode = mode;
        this.iqBandwidth = bandwidth;
    }

    void setBandPass(double lowHz, double highHz) {
        this.bandPassEnabled = true;
        this.bandPassLowHz = lowHz;
        this.bandPassHighHz = highHz;
    }

    public void setVoiceFilterEnabled(boolean voiceFilterEnabled) {
        this.voiceFilterEnabled = voiceFilterEnabled;
    }

    public void setDeemphasis(boolean enabled, double tauSeconds) {
        this.deemphasisEnabled = enabled;
        this.deemphasisTau = (tauSeconds > 0.0) ? tauSeconds : DeemphasisFilter.TAU_75_US;
    }

    public void setDeemphasisEnabled(boolean enabled) {
        this.deemphasisEnabled = enabled;
    }

    public double getDeemphasisTau() {
        return this.deemphasisTau;
    }

    public double getSilenceThresholdDb() {
        return this.rmsGate.getThresholdDb();
    }

    public void setSilenceThresholdDb(double thresholdDb) {
        if (!Double.isFinite(thresholdDb)) {
            throw new IllegalArgumentException("silence threshold must be a finite numeric value in dB");
        }
        if (thresholdDb < -200.0 || thresholdDb > 0.0) {
            throw new IllegalArgumentException("silence threshold must be between -200 and 0 dB");
        }
        this.rmsGate.setThresholdDb(thresholdDb);
    }

    private boolean canWriteRecordings() {
        return this.baseDir != null;
    }

    /** True when recordings, WAV stdout, or a WAV pipe output (even one disabled at startup) needs finished clips. */
    boolean hasClipConsumers() {
        if (canWriteRecordings() || (this.stdoutEnabled && !this.stdoutRawMode)) {
            return true;
        }
        for (PipeOutputTarget target : this.pipeOutputTargets) {
            if (!target.rawMode) {
                return true;
            }
        }
        return false;
    }

    public void run() throws Exception {
        logHookConfiguration();
        if (!isBlank(this.inputDeviceSelector)) {
            runFromInputDevice();
            return;
        }
        if (!isBlank(this.pipeInputCommand)) {
            runFromPipeInput();
            return;
        }
        if (stdinMode) {
            runFromStdin();
            return;
        }

        while (running) {
            try {
                log("CONNECT", ANSI_BLUE, "Connecting to " + streamUrl);
                if (this.radioPipeSource) {
                    runFromRadioPipe(RadioPipeClient.toWebSocketUri(streamUrl));
                    continue;
                }
                HttpURLConnection conn = (HttpURLConnection) streamUrl.openConnection();
                conn.setRequestProperty("User-Agent", "radio-pipe/" + BuildInfo.VERSION);
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(15000);
                conn.connect();
                if (RadioPipeClient.isRadioPipeServer(conn.getHeaderField("Server"))) {
                    URI webSocketUri = RadioPipeClient.toWebSocketUri(conn.getURL());
                    discardResponse(conn);
                    runFromRadioPipe(webSocketUri);
                    continue;
                }
                updateStreamLabel(conn);
                log("STREAM", ANSI_CYAN,
                        "Connected: name=" + streamLabel
                                + ", type=" + valueOrUnknown(conn.getContentType())
                                + ", bitrate=" + valueOrUnknown(conn.getHeaderField("icy-br")) + " kbps");
                try (InputStream raw = new BufferedInputStream(conn.getInputStream())) {
                    processInput(raw);
                }
            } catch (Exception e) {
                logError("Connection error: " + ErrorReporter.describe(e));
                ErrorReporter.printStackTrace(e);
                if (running) {
                    log("RETRY", ANSI_YELLOW, "Retrying in 5 seconds...");
                    Thread.sleep(5000);
                }
            }
        }
    }

    private void runFromRadioPipe(URI webSocketUri) throws Exception {
        log("CONNECT", ANSI_BLUE, "Tuning in to radio-pipe output at " + webSocketUri);
        RadioPipeClient client = new RadioPipeClient(webSocketUri, this::updateStreamLabel);
        try {
            client.open();
            AudioFormat format = client.awaitFormat(() -> this.running);
            if (format == null) {
                return;
            }
            log("STREAM", ANSI_CYAN,
                    "Connected: name=" + streamLabel + ", type=radio-pipe, format=" + describeAudioFormat(format));
            this.radioPipeSampleRate = format.getSampleRate();
            if (this.radioPipeRawOutputRate <= 0.0f) {
                this.radioPipeRawOutputRate = this.radioPipeSampleRate;
            }
            processRawInput(client.audioStream(), format);
        } finally {
            this.radioPipeSampleRate = 0.0f;
            client.close();
        }
        if (running) {
            log("STREAM", ANSI_YELLOW, "radio-pipe host changed its audio format, reconnecting.");
        }
    }

    /** Reads the rest of the response so the server does not see its connection reset mid-send. */
    private static void discardResponse(HttpURLConnection conn) throws IOException {
        InputStream body = (conn.getResponseCode() >= 400) ? conn.getErrorStream() : conn.getInputStream();
        if (body != null) {
            try (InputStream in = body) {
                in.transferTo(OutputStream.nullOutputStream());
            }
        }
    }

    private void runFromStdin() throws Exception {
        if (stdinRawMode) {
            log("CONNECT", ANSI_BLUE, "Reading raw PCM audio from stdin");
            log("STREAM", ANSI_CYAN,
                    "Connected: name=" + streamLabel
                            + ", type=stdin/raw, bitrate=unknown");
            log("FORMAT", ANSI_CYAN,
                    String.format("Raw stdin format: %.0f Hz, %d channel(s), %d-bit %s, %s-endian",
                            stdinRawFormat.getSampleRate(),
                            stdinRawFormat.getChannels(),
                            stdinRawFormat.getSampleSizeInBits(),
                            stdinRawFormat.getEncoding(),
                            stdinRawFormat.isBigEndian() ? "big" : "little"));
        } else {
            log("CONNECT", ANSI_BLUE, "Reading audio from stdin");
            log("STREAM", ANSI_CYAN,
                    "Connected: name=" + streamLabel
                            + ", type=stdin, bitrate=unknown");
        }
        try (InputStream raw = new BufferedInputStream(this.stdinInput)) {
            if (stdinRawMode) {
                processRawInput(raw);
            } else {
                processInput(raw);
            }
        }
        if (running) {
            log("STOP", ANSI_YELLOW, "stdin ended, recorder exiting.");
        }
    }

    private void runFromPipeInput() throws Exception {
        String command = this.pipeInputCommand;
        if (isBlank(command)) {
            throw new IllegalStateException("pipe-input command is not configured");
        }

        while (running) {
            Process process = null;
            try {
                log("CONNECT", ANSI_BLUE, "Reading audio from pipe input command: " + command);
                ProcessBuilder pb = new ProcessBuilder(buildShellCommand(command));
                process = pb.start();
                this.pipeInputProcess = process;
                startPipeInputStderrLogger(command, process.getErrorStream());

                log("STREAM", ANSI_CYAN,
                        "Connected: name=" + streamLabel
                                + ", type=pipe-input, bitrate=unknown");
                if (this.pipeInputRawMode && this.pipeInputRawFormat != null) {
                    log("FORMAT", ANSI_CYAN,
                            "Raw pipe input format: " + describeAudioFormat(this.pipeInputRawFormat));
                }

                try (InputStream raw = new BufferedInputStream(process.getInputStream())) {
                    if (this.pipeInputRawMode && this.pipeInputRawFormat != null) {
                        processRawInput(raw, this.pipeInputRawFormat);
                    } else {
                        processInput(raw);
                    }
                }
            } catch (Exception e) {
                if (!running) {
                    break;
                }
                logError("Pipe-input command error: " + ErrorReporter.describe(e));
                ErrorReporter.printStackTrace(e);
            } finally {
                this.pipeInputProcess = null;
                if (process != null) {
                    process.destroy();
                    try {
                        process.waitFor(1000L, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException interruptedException) {
                        Thread.currentThread().interrupt();
                    }
                }
            }

            if (running) {
                log("RETRY", ANSI_YELLOW,
                        "Pipe-input command ended, restarting in " + PIPE_RESTART_BACKOFF_MILLIS + " ms...");
                Thread.sleep(PIPE_RESTART_BACKOFF_MILLIS);
            }
        }
    }

    private void startPipeInputStderrLogger(String command, InputStream stderrStream) {
        Thread stderrThread = new Thread(() -> {
            try (BufferedReader errorReader = new BufferedReader(new InputStreamReader(stderrStream))) {
                String line;
                while ((line = errorReader.readLine()) != null) {
                    log("PIPE-IN", ANSI_BLUE, "[" + command + "] " + line);
                }
            } catch (IOException ignored) {
                // Stream closed.
            }
        }, "pipe-input-stderr-" + Math.abs(command.hashCode()));
        stderrThread.setDaemon(true);
        stderrThread.start();
    }

    private void runFromInputDevice() throws Exception {
        String selector = this.inputDeviceSelector;
        long retryDelayMillis = INPUT_DEVICE_RETRY_MIN_MILLIS;
        while (running) {
            long bytesBefore = inputBytesTotal.get();
            try {
                captureFromInputDevice(selector);
                if (running) {
                    logError("Input device stream ended unexpectedly.");
                }
            } catch (Exception e) {
                if (!running) {
                    break;
                }
                logError("Input device error: " + ErrorReporter.describe(e));
                ErrorReporter.printStackTrace(e);
            }
            if (!running) {
                break;
            }
            // Only back off for repeated failures; a session that delivered audio starts over at the minimum.
            if (inputBytesTotal.get() > bytesBefore) {
                retryDelayMillis = INPUT_DEVICE_RETRY_MIN_MILLIS;
            }
            log("RETRY", ANSI_YELLOW, "Reopening input device '" + selector + "' in " + retryDelayMillis + " ms...");
            Thread.sleep(retryDelayMillis);
            retryDelayMillis = Math.min(INPUT_DEVICE_RETRY_MAX_MILLIS, retryDelayMillis * 2);
        }
    }

    private AudioFormat preferredCaptureFormat() {
        return (this.inputDeviceCaptureFormat != null)
                ? this.inputDeviceCaptureFormat
                : new AudioFormat(
                        AudioFormat.Encoding.PCM_SIGNED,
                        this.outputSampleRate,
                        this.outputBitDepth,
                        this.outputChannels,
                        this.outputChannels * (this.outputBitDepth / 8),
                        this.outputSampleRate,
                        this.outputBigEndian);
    }

    private void nameStreamAfterDevice(String deviceName) {
        if (this.streamNameOverride == null) {
            setStreamTitle(normalizeStreamTitle(deviceName));
        }
    }

    private void captureFromAlsaDevice(String selector) throws Exception {
        AlsaDevice device = AlsaDevice.resolve(AlsaDevice.Direction.CAPTURE, selector);
        nameStreamAfterDevice(device.getName());
        AudioFormat captureFormat = preferredCaptureFormat();
        log("CONNECT", ANSI_BLUE, "Opening input device: " + device);
        Process process = device.open(captureFormat);
        this.pipeInputProcess = process;
        try {
            startAlsaLogger("INPUT-DEV", process);
            log("INPUT-DEV", ANSI_CYAN,
                    "capturing from " + device + " at " + describeAudioFormat(captureFormat) + " using arecord");
            processRawInput(new AlsaDevice.CaptureStream(process, INPUT_DEVICE_STALL_TIMEOUT_MILLIS), captureFormat);
        } finally {
            this.pipeInputProcess = null;
            process.destroy();
            // Let the tool release the device before it is reopened.
            process.waitFor(1000L, TimeUnit.MILLISECONDS);
        }
    }

    private void startAlsaLogger(String tag, Process process) {
        Thread logger = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getErrorStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (AlsaDevice.isNotableMessage(line)) {
                        log(tag, ANSI_YELLOW, line);
                    }
                }
            } catch (IOException ignored) {
                // Stream closed.
            }
        }, "alsa-stderr");
        logger.setDaemon(true);
        logger.start();
    }

    private void captureFromInputDevice(String selector) throws Exception {
        // Re-resolved on every attempt: after a USB re-plug the device may come back under a new index/card.
        if (AlsaDevice.isBackendFor(AlsaDevice.Direction.CAPTURE)) {
            captureFromAlsaDevice(selector);
            return;
        }
        Mixer.Info mixerInfo = resolveInputMixerInfo(selector);
        Mixer mixer = AudioSystem.getMixer(mixerInfo);
        nameStreamAfterDevice(mixerInfo.getName());
        AudioFormat captureFormat = preferredCaptureFormat();

        DataLine.Info lineInfo = new DataLine.Info(TargetDataLine.class, captureFormat);
        if (!mixer.isLineSupported(lineInfo)) {
            if (this.iqMode != null) {
                throw new IOException("Selected input device does not support the requested IQ capture format: "
                        + describeAudioFormat(captureFormat));
            }
            captureFormat = new AudioFormat(
                    AudioFormat.Encoding.PCM_SIGNED,
                    44100.0f,
                    16,
                    1,
                    2,
                    44100.0f,
                    false);
            lineInfo = new DataLine.Info(TargetDataLine.class, captureFormat);
            if (!mixer.isLineSupported(lineInfo)) {
                throw new IOException("Selected input device does not support a usable capture format");
            }
            log("INPUT-DEV", ANSI_YELLOW,
                    "device does not support preferred format; using "
                            + describeAudioFormat(captureFormat));
        }

        log("CONNECT", ANSI_BLUE, "Opening input device: " + describeMixer(mixerInfo));

        try {
            TargetDataLine line = (TargetDataLine) mixer.getLine(lineInfo);
            line.open(captureFormat);
            line.start();
            log("INPUT-DEV", ANSI_CYAN,
                    "capturing from " + describeMixer(mixerInfo)
                            + " at " + describeAudioFormat(captureFormat));
            try (AudioInputStream audio = new AudioInputStream(
                    new CaptureLineInputStream(line, INPUT_DEVICE_STALL_TIMEOUT_MILLIS),
                    line.getFormat(),
                    AudioSystem.NOT_SPECIFIED)) {
                processInput(audio);
            } finally {
                try {
                    line.stop();
                } finally {
                    line.close();
                }
            }
        } catch (LineUnavailableException lue) {
            throw new IOException("Unable to open selected input device: " + lue.getMessage(), lue);
        }
    }

    private static Mixer.Info resolveInputMixerInfo(String selector) throws IOException {
        if (isBlank(selector)) {
            throw new IOException("Audio input device selector is missing; use --input-devs to list devices");
        }

        Mixer.Info[] mixers = AudioSystem.getMixerInfo();
        Integer index = parseInteger(selector);
        if (index != null) {
            if (index < 0 || index >= mixers.length) {
                throw new IOException("Audio device index out of range: " + selector);
            }
            Mixer mixer = AudioSystem.getMixer(mixers[index]);
            DataLine.Info lineInfo = new DataLine.Info(TargetDataLine.class, null);
            if (!mixer.isLineSupported(lineInfo)) {
                throw new IOException("Audio device index " + selector + " is not an input capture device");
            }
            return mixers[index];
        }

        Mixer.Info exactMatch = null;
        Mixer.Info partialMatch = null;
        String wanted = selector.trim().toLowerCase(Locale.ROOT);
        DataLine.Info captureLine = new DataLine.Info(TargetDataLine.class, null);
        for (Mixer.Info info : mixers) {
            Mixer mixer = AudioSystem.getMixer(info);
            if (!mixer.isLineSupported(captureLine)) {
                continue;
            }

            String name = info.getName();
            if (name != null && name.equalsIgnoreCase(selector.trim())) {
                exactMatch = info;
                break;
            }

            String normalizedName = (name == null) ? "" : name.toLowerCase(Locale.ROOT);
            String normalizedDescription = (info.getDescription() == null)
                    ? ""
                    : info.getDescription().toLowerCase(Locale.ROOT);
            if (partialMatch == null
                    && (normalizedName.contains(wanted) || normalizedDescription.contains(wanted))) {
                partialMatch = info;
            }
        }

        if (exactMatch != null) {
            return exactMatch;
        }
        if (partialMatch != null) {
            return partialMatch;
        }
        throw new IOException("No matching input device for selector '" + selector + "'; use --input-devs to list devices");
    }

    private void processInput(InputStream raw) throws Exception {
        try (AudioInputStream audio = AudioSystem.getAudioInputStream(raw)) {
            processInput(audio);
        }
    }

    private void processRawInput(InputStream raw) throws Exception {
        try (AudioInputStream audio = new AudioInputStream(raw, this.stdinRawFormat, AudioSystem.NOT_SPECIFIED)) {
            processInput(audio);
        }
    }

    private void processRawInput(InputStream raw, AudioFormat rawFormat) throws Exception {
        try (AudioInputStream audio = new AudioInputStream(raw, rawFormat, AudioSystem.NOT_SPECIFIED)) {
            processInput(audio);
        }
    }

    private void processInput(AudioInputStream audio) throws Exception {
        AudioFormat baseFormat = audio.getFormat();
        if (this.iqMode != null && baseFormat.getChannels() != 2) {
            throw new IOException("IQ mode requires two input channels (I and Q)");
        }
        log("FORMAT", ANSI_CYAN,
                String.format("Input format: %.0f Hz, %d channel(s), %s",
                        baseFormat.getSampleRate(),
                        baseFormat.getChannels(),
                        baseFormat.getEncoding()));

        AudioFormat decodedFormat = new AudioFormat(
                AudioFormat.Encoding.PCM_SIGNED,
                baseFormat.getSampleRate(),
                16,
                baseFormat.getChannels(),
                baseFormat.getChannels() * 2,
                baseFormat.getSampleRate(),
                false);

        AudioFormat outputFormat = new AudioFormat(
                AudioFormat.Encoding.PCM_SIGNED,
                outputSampleRate,
                outputBitDepth,
                outputChannels,
                outputChannels * (outputBitDepth / 8),
                outputSampleRate,
            outputBigEndian);

        try (AudioInputStream decoded = AudioSystem.getAudioInputStream(decodedFormat, audio);
             AudioInputStream din = this.iqMode == null ? decoded
                     : new IqDemodulator(decoded, this.iqMode, this.iqBandwidth, this.outputSampleRate,
                             this.inputBytesTotal::addAndGet).audioStream()) {
            AudioFormat processingFormat = din.getFormat();
            if (this.iqMode != null) {
                log("IQ", ANSI_CYAN, String.format(
                        "%s demodulation, centered %.0f Hz bandwidth; mono audio at %.0f Hz",
                        this.iqMode, this.iqBandwidth, processingFormat.getSampleRate()));
            }
            if (this.bandPassEnabled && !BandPassFilter.isValidRange(
                    processingFormat.getSampleRate(), this.bandPassLowHz, this.bandPassHighHz)) {
                throw new IOException(String.format(Locale.US,
                        "band-pass %.0f-%.0f Hz does not fit audio at %.0f Hz (HIGH must be below half the sample rate)",
                        this.bandPassLowHz, this.bandPassHighHz, processingFormat.getSampleRate()));
            }
            boolean outputConversionSupported = AudioSystem.isConversionSupported(outputFormat, processingFormat);
            if (!outputConversionSupported) {
                log("FORMAT", ANSI_YELLOW,
                        "Requested output format is not supported by this JVM; using decoded stream format.");
            }
            AudioFormat activeOutputFormat = outputConversionSupported ? outputFormat : processingFormat;
            String gateDescription = this.rmsGate.isEnabled()
                    ? String.format("silence threshold %.1f dB for %.1f s", this.rmsGate.getThresholdDb(), silenceDurationSeconds)
                    : "RMS gate disabled";
            log("READY", ANSI_GREEN,
                    String.format(
                        "Monitoring audio at %.0f Hz, %d channel(s), %d-bit; clip output %.0f Hz, %d channel(s), %d-bit %s-endian; %s",
                            processingFormat.getSampleRate(),
                            processingFormat.getChannels(),
                            processingFormat.getSampleSizeInBits(),
                            activeOutputFormat.getSampleRate(),
                            activeOutputFormat.getChannels(),
                            activeOutputFormat.getSampleSizeInBits(),
                        activeOutputFormat.isBigEndian() ? "big" : "little",
                            gateDescription));
            logDcsConfiguration();
            logCtcssConfiguration();
            logStdoutConfiguration(activeOutputFormat);
            logDeviceConfiguration(devicePreferredFormat(activeOutputFormat));
            logPipeConfiguration(activeOutputFormat);
            logDeemphasisConfiguration();
            logBandPassConfiguration();
            logVoiceFilterConfiguration();
            logGainConfiguration();
            Consumer<AudioFormat> formatListener = this.audioFormatListener;
            if (formatListener != null) {
                formatListener.accept(processingFormat);
            }
            processStream(din, processingFormat, activeOutputFormat);
        }
    }

    private void processStream(AudioInputStream din, AudioFormat processingFormat, AudioFormat clipOutputFormat) throws IOException {
        int frameSize = processingFormat.getFrameSize();
        float frameRate = processingFormat.getFrameRate() > 0 ? processingFormat.getFrameRate() : processingFormat.getSampleRate();
        long framesForSilence = (long) (silenceDurationSeconds * frameRate);
        // Gate settings can change at runtime (websocket setDCSGate/setCTCSSGate); the loop re-syncs these copies.
        Integer activeDcsCode = this.requiredDcsCode;
        Double activeCtcssToneHz = this.requiredCtcssToneHz;
        String activeDcsLabel = (activeDcsCode == null) ? null : formatDcsCode(activeDcsCode.intValue());
        String activeCtcssLabel = (activeCtcssToneHz == null) ? null : formatCtcssTone(activeCtcssToneHz.doubleValue());
        boolean dcsGateEnabled = (activeDcsCode != null);
        boolean ctcssGateEnabled = (activeCtcssToneHz != null);
        DcsDetector dcsStatusDetector = new DcsDetector(processingFormat);
        CtcssDetector ctcssStatusDetector = new CtcssDetector(processingFormat);
        DcsDetector dcsGateDetector = dcsGateEnabled ? new DcsDetector(processingFormat, activeDcsCode.intValue()) : null;
        CtcssDetector ctcssGateDetector = ctcssGateEnabled ? new CtcssDetector(processingFormat, activeCtcssToneHz.doubleValue()) : null;
        boolean dcsGateOpen = !dcsGateEnabled;
        boolean ctcssGateOpen = !ctcssGateEnabled;
        long gateHoldNanos = (this.gateHoldSeconds <= 0.0)
            ? 0L
            : Math.max(1L, Math.round(this.gateHoldSeconds * 1_000_000_000.0));
        long dcsGateHoldUntilNanos = Long.MIN_VALUE;
        long ctcssGateHoldUntilNanos = Long.MIN_VALUE;

        long statusClockNanos = System.nanoTime();
        boolean statusDcsGateOpen = dcsGateOpen;
        long statusDcsGateSinceNanos = statusClockNanos;
        boolean statusCtcssGateOpen = ctcssGateOpen;
        long statusCtcssGateSinceNanos = statusClockNanos;
        boolean statusRmsGateOpen = true;  // will be updated on first frame
        long statusRmsGateSinceNanos = statusClockNanos;
        double statusRmsDb = -100.0;  // current RMS level in dB
        double statusOutputDb = -100.0; // RMS level after all gates
        boolean statusGateOpen = false;
        String statusGateReason = "silence";
        long statusGateSinceNanos = statusClockNanos;
        boolean statusAudioDetected = false;
        long statusAudioDetectedSinceNanos = statusClockNanos;
        String statusDetectedDcsLabel = null;
        String statusDetectedDcsPolarity = null;
        int statusDcsConfidence = 0;
        String statusDetectedCtcssLabel = null;
        String lastUngatedDcsLabel = null;
        String lastUngatedDcsPolarity = null;
        long nextStatusEmitNanos = statusClockNanos + TimeUnit.MILLISECONDS.toNanos(250L);
        long lastInputDataNanos = statusClockNanos;
        long inputStallStatusGraceNanos = TimeUnit.MILLISECONDS.toNanos(INPUT_STALL_STATUS_GRACE_MILLIS);
        DeemphasisFilter deemphasisFilter = null;
        double deemphasisFilterTau = Double.NaN;
        BandPassFilter voiceBandPassFilter = null;
        BandPassFilter bandPassFilter = this.bandPassEnabled
                ? BandPassFilter.forRange(processingFormat, this.bandPassLowHz, this.bandPassHighHz)
                : null;

        int padFramesPerTick = Math.max(1, (int) Math.round((STDOUT_READ_POLL_MILLIS / 1000.0) * frameRate));
        int ioChunkBytes = Math.max(frameSize, padFramesPerTick * frameSize);
        byte[] readBuffer = new byte[ioChunkBytes];
        ByteArrayOutputStream chunk = new ByteArrayOutputStream();
        // Clip audio is only kept when something consumes finished clips; activelyRecording tracks the open clip.
        boolean bufferClipAudio = hasClipConsumers();
        long recordedFrames = 0;
        long soundFrames = 0;
        long silentFrames = 0;
        long chunkStartTime = 0;
        boolean activelyRecording = false;

        long inputDejitterTargetBytes = Math.round((this.inputDejitterMillis / 1000.0) * frameRate) * frameSize;
        if (this.inputDejitterMillis > 0L) {
            inputDejitterTargetBytes = Math.max(ioChunkBytes, inputDejitterTargetBytes);
            log("INPUT", ANSI_CYAN,
                    "Input de-jitter buffer enabled: " + this.inputDejitterMillis + " ms.");
        }
        ArrayDeque<byte[]> inputDejitterBuffer = new ArrayDeque<>();
        long inputDejitterBufferedBytes = 0L;
        long lastBacklogTrimLogMillis = 0L;
        boolean inputDejitterPrimed = (inputDejitterTargetBytes <= 0L);
        boolean inputPacingEnabled = (inputDejitterTargetBytes > 0L);
        double nanosPerFrame = 1_000_000_000.0 / frameRate;
        long pollTimeoutNanos = TimeUnit.MILLISECONDS.toNanos(STDOUT_READ_POLL_MILLIS);
        long maxStallPadNanos = TimeUnit.MILLISECONDS.toNanos(MAX_STALL_PAD_CATCH_UP_MILLIS);
        // Wall-clock time at which the next output frame is due; paces de-jitter releases and stall padding.
        long playoutClockNanos = System.nanoTime();
        boolean inputEndOfStream = false;
        Exception inputReadError = null;

        // Delay buffer for stdout pad mode: pre-filled with silence so output is always continuous
        ArrayDeque<byte[]> stdoutPadBuffer = new ArrayDeque<>();
        if (this.stdoutEnabled && this.stdoutRawMode && this.stdoutPadMode) {
            long targetBytes = Math.round(this.stdoutPadDelayMillis / 1000.0 * frameRate) * frameSize;
            if (targetBytes > 0) {
                stdoutPadBuffer.addLast(new byte[(int) targetBytes]);
            }
        }

        DeviceOutputSession deviceOutputSession = null;
        if (this.deviceOutputEnabled) {
            deviceOutputSession = openDeviceOutputSession(processingFormat, clipOutputFormat);
        }
        List<PipeOutputSession> pipeSessions = openPipeOutputSessions(frameRate, frameSize);
        this.activePipeSessions = pipeSessions;

        BlockingQueue<StreamReadResult> readQueue = new LinkedBlockingQueue<>();
        Thread readerThread = new Thread(() -> {
            try {
                int n;
                while (running && (n = din.read(readBuffer)) != -1) {
                    if (iqMode == null) {
                        inputBytesTotal.addAndGet(n);
                    }
                    byte[] copy = Arrays.copyOf(readBuffer, n);
                    readQueue.put(StreamReadResult.data(copy, n));
                }
                readQueue.put(StreamReadResult.eof());
            } catch (Exception readException) {
                try {
                    readQueue.put(StreamReadResult.error(readException));
                } catch (InterruptedException interruptedException) {
                    Thread.currentThread().interrupt();
                }
            }
        }, "audio-stream-reader");
        readerThread.setDaemon(true);
        readerThread.start();

        try {
            while (running) 
            {
                Integer requestedDcsCode = this.requiredDcsCode;
                if (!Objects.equals(requestedDcsCode, activeDcsCode)) {
                    if (dcsGateEnabled && dcsGateOpen) {
                        publishEvent("dcsGone",
                                "dcs", activeDcsLabel,
                                "polarity", dcsGateDetector.getPolarityLabel());
                    }
                    activeDcsCode = requestedDcsCode;
                    dcsGateEnabled = (activeDcsCode != null);
                    activeDcsLabel = dcsGateEnabled ? formatDcsCode(activeDcsCode.intValue()) : null;
                    dcsGateDetector = dcsGateEnabled ? new DcsDetector(processingFormat, activeDcsCode.intValue()) : null;
                    dcsGateOpen = !dcsGateEnabled;
                    dcsGateHoldUntilNanos = Long.MIN_VALUE;
                    log("DCS", ANSI_CYAN, dcsGateEnabled
                            ? "DCS gate changed to code " + activeDcsLabel + "."
                            : "DCS gate disabled.");
                }
                Double requestedCtcssToneHz = this.requiredCtcssToneHz;
                if (!Objects.equals(requestedCtcssToneHz, activeCtcssToneHz)) {
                    if (ctcssGateEnabled && ctcssGateOpen) {
                        publishEvent("ctcssGone", "ctcss", activeCtcssLabel);
                    }
                    activeCtcssToneHz = requestedCtcssToneHz;
                    ctcssGateEnabled = (activeCtcssToneHz != null);
                    activeCtcssLabel = ctcssGateEnabled ? formatCtcssTone(activeCtcssToneHz.doubleValue()) : null;
                    ctcssGateDetector = ctcssGateEnabled ? new CtcssDetector(processingFormat, activeCtcssToneHz.doubleValue()) : null;
                    ctcssGateOpen = !ctcssGateEnabled;
                    ctcssGateHoldUntilNanos = Long.MIN_VALUE;
                    log("CTCSS", ANSI_CYAN, ctcssGateEnabled
                            ? "CTCSS gate changed to tone " + activeCtcssLabel + " Hz."
                            : "CTCSS gate disabled.");
                }
                syncPipeOutputSessions(pipeSessions, frameRate, frameSize);

                // Never sleep while buffered audio is already due; otherwise wait for input or the next due time.
                long pollWaitNanos = pollTimeoutNanos;
                if (inputEndOfStream) {
                    pollWaitNanos = 0L;
                } else if (inputDejitterPrimed && !inputDejitterBuffer.isEmpty()) {
                    pollWaitNanos = inputPacingEnabled
                            ? Math.max(0L, Math.min(pollTimeoutNanos, playoutClockNanos - System.nanoTime()))
                            : 0L;
                }

                StreamReadResult readResult;
                try {
                    if (pollWaitNanos <= 0L) {
                        readResult = readQueue.poll();
                    } else {
                        readResult = readQueue.poll(pollWaitNanos, TimeUnit.NANOSECONDS);
                    }
                } catch (InterruptedException interruptedException) {
                    Thread.currentThread().interrupt();
                    break;
                }

                if (readResult != null) {
                    if (readResult.error != null) {
                        // Treat like end-of-stream so buffered audio is processed and the open clip is saved.
                        inputReadError = readResult.error;
                        inputEndOfStream = true;
                    } else if (readResult.endOfStream) {
                        inputEndOfStream = true;
                    } else if (readResult.data != null && readResult.length > 0) {
                        inputDejitterBuffer.addLast(readResult.data);
                        inputDejitterBufferedBytes += readResult.length;
                    }
                }

                while (!inputEndOfStream && (readResult = readQueue.poll()) != null) {
                    if (readResult.error != null) {
                        inputReadError = readResult.error;
                        inputEndOfStream = true;
                        break;
                    }
                    if (readResult.endOfStream) {
                        inputEndOfStream = true;
                        break;
                    }
                    if (readResult.data != null && readResult.length > 0) {
                        inputDejitterBuffer.addLast(readResult.data);
                        inputDejitterBufferedBytes += readResult.length;
                    }
                }

                    if (inputDejitterTargetBytes > 0L && inputDejitterBufferedBytes > 0L) {
                        long trimTriggerBytes = Math.max(ioChunkBytes,
                            (long) Math.ceil(inputDejitterTargetBytes * INPUT_BACKLOG_TRIM_TRIGGER_MULTIPLIER));
                        long trimTargetBytes = Math.max(ioChunkBytes,
                            (long) Math.ceil(inputDejitterTargetBytes * INPUT_BACKLOG_TRIM_TARGET_MULTIPLIER));

                        long hardCapBytes = Math.max(ioChunkBytes,
                            (long) Math.ceil(inputDejitterTargetBytes * INPUT_BACKLOG_HARDCAP_MULTIPLIER));

                        if (inputDejitterBufferedBytes > trimTriggerBytes) {
                            BacklogTrimResult trimResult = trimSilenceFromBacklog(
                                inputDejitterBuffer,
                                inputDejitterBufferedBytes,
                                trimTargetBytes,
                                processingFormat);
                            inputDejitterBufferedBytes = trimResult.bufferedBytes;

                            long nowMillis = System.currentTimeMillis();
                            if (trimResult.trimmedChunks > 0 && nowMillis - lastBacklogTrimLogMillis >= 1000L) {
                            lastBacklogTrimLogMillis = nowMillis;
                            long trimmedMillis = bytesToMillis(trimResult.trimmedBytes, frameRate, frameSize);
                            long bufferedMillis = bytesToMillis(inputDejitterBufferedBytes, frameRate, frameSize);
                            log("INPUT", ANSI_YELLOW,
                                "Backlog catch-up dropped " + trimResult.trimmedChunks
                                    + " silent chunk(s) (" + trimmedMillis + " ms), buffer now "
                                    + bufferedMillis + " ms.");
                            }
                        }

                        if (inputDejitterBufferedBytes > hardCapBytes) {
                            BacklogTrimResult hardCapResult = trimOldestFromBacklog(
                                inputDejitterBuffer,
                                inputDejitterBufferedBytes,
                                trimTargetBytes);
                            inputDejitterBufferedBytes = hardCapResult.bufferedBytes;

                            long nowMillis = System.currentTimeMillis();
                            if (hardCapResult.trimmedChunks > 0 && nowMillis - lastBacklogTrimLogMillis >= 1000L) {
                            lastBacklogTrimLogMillis = nowMillis;
                            long trimmedMillis = bytesToMillis(hardCapResult.trimmedBytes, frameRate, frameSize);
                            long bufferedMillis = bytesToMillis(inputDejitterBufferedBytes, frameRate, frameSize);
                            log("INPUT", ANSI_RED,
                                "Backlog hard-cap dropped " + hardCapResult.trimmedChunks
                                    + " audio chunk(s) (" + trimmedMillis + " ms), buffer now "
                                    + bufferedMillis + " ms.");
                            }
                        }
                    }

                long loopNowNanos = System.nanoTime();
                if (!inputDejitterPrimed && (inputDejitterBufferedBytes >= inputDejitterTargetBytes
                        || (inputEndOfStream && inputDejitterBufferedBytes > 0))) {
                    inputDejitterPrimed = true;
                    playoutClockNanos = Math.max(playoutClockNanos, loopNowNanos);
                }

                boolean noAudioData = true;
                byte[] currentBuffer = null;
                int n = 0;
                if (inputDejitterPrimed && !inputDejitterBuffer.isEmpty()) {
                    // Paced input releases audio at real-time rate so the buffer absorbs input stalls and bursts.
                    if (!inputPacingEnabled || inputEndOfStream || playoutClockNanos <= loopNowNanos) {
                        currentBuffer = inputDejitterBuffer.removeFirst();
                        n = currentBuffer.length;
                        inputDejitterBufferedBytes -= n;
                        noAudioData = false;
                        if (!inputPacingEnabled) {
                            playoutClockNanos = Math.max(playoutClockNanos, loopNowNanos);
                        }
                        playoutClockNanos += Math.round((n / (double) frameSize) * nanosPerFrame);
                    }
                } else if (inputPacingEnabled && inputDejitterPrimed && !inputEndOfStream
                        && playoutClockNanos <= loopNowNanos) {
                    // Cushion ran dry: refill to the target depth so the next input stall is absorbed too.
                    inputDejitterPrimed = false;
                }

                boolean pttMatch = pollPttGate();

                if (noAudioData) {
                    if (inputEndOfStream) {
                        break;
                    }
                        boolean useStallPadding = (this.stdoutEnabled && this.stdoutRawMode && this.stdoutPadMode)
                            || hasAnyPipeRawPadEnabled(pipeSessions);
                    // Pad only the time not already covered by released audio, so silence keeps real-time pace.
                    long stallPadFrames = 0L;
                    if (useStallPadding && playoutClockNanos < loopNowNanos) {
                        // After a long block (e.g. a stalled consumer), drop the debt rather than flood outputs with silence.
                        playoutClockNanos = Math.max(playoutClockNanos, loopNowNanos - maxStallPadNanos);
                        stallPadFrames = (long) ((loopNowNanos - playoutClockNanos) / nanosPerFrame);
                    }
                    if (stallPadFrames > 0L) {
                        int padFrames = (int) stallPadFrames;
                        playoutClockNanos += Math.round(padFrames * nanosPerFrame);
                        int padBytes = padFrames * frameSize;
                        byte[] padSilence = new byte[padBytes];
                        if (this.stdoutEnabled && this.stdoutRawMode && this.stdoutPadMode) {
                            stdoutPadBuffer.addLast(padSilence);
                            drainStdoutPadBuffer(stdoutPadBuffer, padBytes, processingFormat);
                        }
                        writePipePadSilence(pipeSessions, padSilence, padBytes, processingFormat);

                        if (activelyRecording) {
                            if (bufferClipAudio) {
                                chunk.write(padSilence, 0, padBytes);
                            }
                            recordedFrames += padFrames;
                            if (deviceOutputSession != null) {
                                writeDeviceOutput(deviceOutputSession, padSilence, padBytes, processingFormat);
                            }
                        }

                        silentFrames += padFrames;
                        if (silentFrames >= framesForSilence && activelyRecording) {
                            if (canWriteRecordings()) {
                                log("SILENCE", ANSI_YELLOW,
                                    String.format("Silence reached after %.1f s, closing clip.",
                                        recordedFrames / frameRate));
                            }
                            publishEvent("silenceDetected");
                            byte[] clipAudio = chunk.toByteArray();
                            double soundSeconds = soundFrames / frameRate;
                            if (soundSeconds > 1.0) {
                                if (canWriteRecordings()) {
                                    writeChunk(clipAudio, processingFormat, clipOutputFormat, chunkStartTime);
                                }
                                if (this.stdoutEnabled && !this.stdoutRawMode) {
                                    writeChunkToStdoutWav(clipAudio, processingFormat, clipOutputFormat);
                                }
                                if (hasAnyPipeWavSessions(pipeSessions)) {
                                    writeChunkToPipeWav(pipeSessions, clipAudio, processingFormat, clipOutputFormat);
                                }
                            } else {
                                if (canWriteRecordings()) {
                                    log("RECORD", ANSI_YELLOW,
                                            String.format("Discarding clip with only %.1f s of sound.",
                                                    soundSeconds));
                                }
                            }
                            chunk.reset();
                            activelyRecording = false;
                            recordedFrames = 0;
                            soundFrames = 0;
                            silentFrames = 0;
                        }
                    }
                    // Live sources (e.g. MP3 decoders delivering ~26 ms frames) routinely leave the buffer empty
                    // for a poll tick between chunks; only report silence once input has genuinely stalled.
                    long idleNowNanos = System.nanoTime();
                    if (idleNowNanos - lastInputDataNanos >= inputStallStatusGraceNanos) {
                        statusOutputDb = -100.0;
                        statusRmsDb = -100.0;
                        if (statusRmsGateOpen) {
                            statusRmsGateOpen = false;
                            statusRmsGateSinceNanos = idleNowNanos;
                        }
                        if (statusGateOpen || !"silence".equals(statusGateReason)) {
                            statusGateSinceNanos = idleNowNanos;
                        }
                        statusGateOpen = false;
                        statusGateReason = "silence";
                        updateCosPin(false);
                        if (statusAudioDetected) {
                            statusAudioDetected = false;
                            statusAudioDetectedSinceNanos = idleNowNanos;
                        }
                    }
                    nextStatusEmitNanos = publishStatusIfDue(
                            idleNowNanos,
                            nextStatusEmitNanos,
                            inputDejitterBufferedBytes,
                        dcsGateEnabled,
                            statusDcsGateOpen,
                            statusDcsGateSinceNanos,
                        ctcssGateEnabled,
                            statusCtcssGateOpen,
                            statusCtcssGateSinceNanos,
                            statusRmsGateOpen,
                            statusRmsGateSinceNanos,
                            statusRmsDb,
                            statusOutputDb,
                            statusGateOpen,
                            statusGateReason,
                            statusGateSinceNanos,
                            statusAudioDetected,
                            statusAudioDetectedSinceNanos,
                            statusDetectedDcsLabel,
                            statusDetectedDcsPolarity,
                            statusDcsConfidence,
                            statusDetectedCtcssLabel,
                            this.streamUrl,
                            this.stdinMode,
                            processingFormat,
                            this.baseDir);
                    continue;
                }

                long nowNanos = System.nanoTime();
                lastInputDataNanos = nowNanos;
                ApiWebSocketServer audioMonitor = this.apiWebSocketServer;
                if (audioMonitor != null) {
                    // Filters and gain below modify currentBuffer in place, so tap the raw input first.
                    audioMonitor.publishAudio(ApiWebSocketServer.AudioTap.INPUT, currentBuffer, n, processingFormat);
                }

                dcsStatusDetector.consume(currentBuffer, n, processingFormat);
                Integer detectedDcsCode = dcsStatusDetector.getDetectedCode();
                statusDetectedDcsLabel = (detectedDcsCode == null) ? null : formatDcsCode(detectedDcsCode.intValue());
                statusDetectedDcsPolarity = (detectedDcsCode == null) ? null : dcsStatusDetector.getPolarityLabel();
                statusDcsConfidence = dcsStatusDetector.getConfidenceScore();

                if (!dcsGateEnabled) {
                    if (statusDetectedDcsLabel != null) {
                        if (!sameNullableText(statusDetectedDcsLabel, lastUngatedDcsLabel)
                                || !sameNullableText(statusDetectedDcsPolarity, lastUngatedDcsPolarity)) {
                            log("DCS", ANSI_CYAN,
                                    "DCS " + statusDetectedDcsLabel
                                            + " detected (" + statusDetectedDcsPolarity
                                            + "), gate not configured.");
                        }
                    } else if (lastUngatedDcsLabel != null) {
                        log("DCS", ANSI_YELLOW,
                                "DCS " + lastUngatedDcsLabel + " no longer detected.");
                    }

                    lastUngatedDcsLabel = statusDetectedDcsLabel;
                    lastUngatedDcsPolarity = statusDetectedDcsPolarity;
                }

                boolean dcsRawMatch = !dcsGateEnabled || dcsGateDetector.consume(currentBuffer, n, processingFormat);
                if (dcsGateEnabled && dcsRawMatch && gateHoldNanos > 0L) {
                    long holdUntil = nowNanos + gateHoldNanos;
                    dcsGateHoldUntilNanos = (holdUntil < 0L) ? Long.MAX_VALUE : holdUntil;
                }
                boolean dcsMatch = dcsRawMatch;
                if (!dcsMatch && dcsGateEnabled && gateHoldNanos > 0L && nowNanos <= dcsGateHoldUntilNanos) {
                    dcsMatch = true;
                }

                ctcssStatusDetector.consume(currentBuffer, n, processingFormat);
                Double detectedCtcssTone = ctcssStatusDetector.getDetectedToneHz();
                statusDetectedCtcssLabel = (detectedCtcssTone == null) ? null : formatCtcssTone(detectedCtcssTone.doubleValue());

                boolean ctcssRawMatch = !ctcssGateEnabled || ctcssGateDetector.consume(currentBuffer, n, processingFormat);
                if (ctcssGateEnabled && ctcssRawMatch && gateHoldNanos > 0L) {
                    long holdUntil = nowNanos + gateHoldNanos;
                    ctcssGateHoldUntilNanos = (holdUntil < 0L) ? Long.MAX_VALUE : holdUntil;
                }
                boolean ctcssMatch = ctcssRawMatch;
                if (!ctcssMatch && ctcssGateEnabled && gateHoldNanos > 0L && nowNanos <= ctcssGateHoldUntilNanos) {
                    ctcssMatch = true;
                }
                if (dcsGateEnabled && dcsMatch != dcsGateOpen) {
                    dcsGateOpen = dcsMatch;
                    if (dcsGateOpen) {
                        log("DCS", ANSI_GREEN,
                                "DCS " + activeDcsLabel + " detected ("
                                        + dcsGateDetector.getPolarityLabel() + "), gate open.");
                            publishEvent("dcsDetected",
                                "dcs", activeDcsLabel,
                                "polarity", dcsGateDetector.getPolarityLabel());
                    } else {
                        log("DCS", ANSI_YELLOW,
                                "DCS " + activeDcsLabel + " no longer detected, gate closed.");
                        publishEvent("dcsGone",
                                "dcs", activeDcsLabel,
                                "polarity", dcsGateDetector.getPolarityLabel());
                    }
                }
                if (ctcssGateEnabled && ctcssMatch != ctcssGateOpen) {
                    ctcssGateOpen = ctcssMatch;
                    if (ctcssGateOpen) {
                        log("CTCSS", ANSI_GREEN,
                                "CTCSS " + activeCtcssLabel + " detected, gate open.");
                            publishEvent("ctcssDetected",
                                "ctcss", activeCtcssLabel);
                    } else {
                        log("CTCSS", ANSI_YELLOW,
                                "CTCSS " + activeCtcssLabel + " no longer detected, gate closed.");
                        publishEvent("ctcssGone",
                                "ctcss", activeCtcssLabel);
                    }
                }

                if (statusDcsGateOpen != dcsMatch) {
                    statusDcsGateOpen = dcsMatch;
                    statusDcsGateSinceNanos = nowNanos;
                }
                if (statusCtcssGateOpen != ctcssMatch) {
                    statusCtcssGateOpen = ctcssMatch;
                    statusCtcssGateSinceNanos = nowNanos;
                }
                RmsGate.Result rmsGateResult = this.rmsGate.evaluate(currentBuffer, n, processingFormat);
                double currentRmsDb = rmsGateResult.getRmsDb();
                boolean rmsGateOpen = rmsGateResult.isOpen();
                statusRmsDb = currentRmsDb;
                if (statusRmsGateOpen != rmsGateOpen) {
                    statusRmsGateOpen = rmsGateOpen;
                    statusRmsGateSinceNanos = nowNanos;
                }

                String currentGateBlockReason = determineGateBlockReason(pttMatch, dcsMatch, ctcssMatch, rmsGateOpen);
                boolean currentGateOpen = (currentGateBlockReason == null);

                if (statusGateOpen != currentGateOpen || !sameNullableText(statusGateReason, currentGateBlockReason)) {
                    statusGateSinceNanos = nowNanos;
                }
                statusGateOpen = currentGateOpen;
                statusGateReason = currentGateBlockReason;
                updateCosPin(currentGateOpen);

                boolean gateAllowsAudio = currentGateOpen;
                boolean includeFrameInClip = gateAllowsAudio || activelyRecording;
                byte[] frameForOutput = currentBuffer;
                if (includeFrameInClip && !gateAllowsAudio && activelyRecording) {
                    frameForOutput = new byte[n];
                }
                if (includeFrameInClip) {
                    double gainReferenceRmsDb = currentRmsDb;
                    // Filters are (re)built here so websocket toggles take effect without restarting the stream.
                    if (!this.deemphasisEnabled) {
                        deemphasisFilter = null;
                    } else if (deemphasisFilter == null || this.deemphasisTau != deemphasisFilterTau) {
                        deemphasisFilterTau = this.deemphasisTau;
                        deemphasisFilter = DeemphasisFilter.forFormat(processingFormat, deemphasisFilterTau);
                    }
                    if (!this.voiceFilterEnabled) {
                        voiceBandPassFilter = null;
                    } else if (voiceBandPassFilter == null) {
                        voiceBandPassFilter = BandPassFilter.forVoice(processingFormat);
                    }
                    if (gateAllowsAudio && deemphasisFilter != null) {
                        deemphasisFilter.processInPlace(currentBuffer, n, processingFormat);
                    }
                    if (gateAllowsAudio && bandPassFilter != null) {
                        bandPassFilter.processInPlace(currentBuffer, n, processingFormat);
                    }
                    if (gateAllowsAudio && voiceBandPassFilter != null) {
                        voiceBandPassFilter.processInPlace(currentBuffer, n, processingFormat);
                    }
                    if (gateAllowsAudio && (bandPassFilter != null || voiceBandPassFilter != null)) {
                        gainReferenceRmsDb = this.rmsGate.evaluate(currentBuffer, n, processingFormat).getRmsDb();
                    }
                    double frameGainDb = this.outputGainDb;
                    if (this.autoGainEnabled && gateAllowsAudio) {
                        double neededAutoGainDb = AUTO_GAIN_TARGET_DB - gainReferenceRmsDb;
                        double targetAutoGainDb = Math.max(0.0, Math.min(AUTO_GAIN_MAX_DB, neededAutoGainDb));
                        double bufferDurationSec = (n / (double) frameSize) / frameRate;
                        double delta = targetAutoGainDb - this.smoothedAutoGainDb;
                        if (delta > 0.0) {
                            this.smoothedAutoGainDb += Math.min(delta, AUTO_GAIN_ATTACK_DB_PER_SEC * bufferDurationSec);
                        } else {
                            this.smoothedAutoGainDb += Math.max(delta, -AUTO_GAIN_RELEASE_DB_PER_SEC * bufferDurationSec);
                        }
                        frameGainDb += this.smoothedAutoGainDb;
                    }
                    applyGainInPlace(currentBuffer, n, processingFormat, frameGainDb);
                }

                if (gateAllowsAudio) {
                    statusOutputDb = this.rmsGate.evaluate(currentBuffer, n, processingFormat).getRmsDb();
                } else {
                    statusOutputDb = -100.0;
                }
                if (statusAudioDetected != gateAllowsAudio) {
                    statusAudioDetected = gateAllowsAudio;
                    statusAudioDetectedSinceNanos = nowNanos;
                }
                nextStatusEmitNanos = publishStatusIfDue(
                        nowNanos,
                        nextStatusEmitNanos,
                        inputDejitterBufferedBytes,
                        dcsGateEnabled,
                        statusDcsGateOpen,
                        statusDcsGateSinceNanos,
                        ctcssGateEnabled,
                        statusCtcssGateOpen,
                        statusCtcssGateSinceNanos,
                        statusRmsGateOpen,
                        statusRmsGateSinceNanos,
                        statusRmsDb,
                        statusOutputDb,
                        statusGateOpen,
                        statusGateReason,
                        statusGateSinceNanos,
                        statusAudioDetected,
                        statusAudioDetectedSinceNanos,
                        statusDetectedDcsLabel,
                        statusDetectedDcsPolarity,
                        statusDcsConfidence,
                        statusDetectedCtcssLabel,
                        this.streamUrl,
                        this.stdinMode,
                        processingFormat,
                        this.baseDir);
                if (this.stdoutEnabled && this.stdoutRawMode) {
                    if (this.stdoutPadMode) {
                        byte[] stdoutFrame = includeFrameInClip
                                ? Arrays.copyOf(frameForOutput, n)
                                : new byte[n];
                        stdoutPadBuffer.addLast(stdoutFrame);
                        drainStdoutPadBuffer(stdoutPadBuffer, n, processingFormat);
                    } else if (includeFrameInClip) {
                        writeStdoutRaw(frameForOutput, n, processingFormat);
                    }
                }
                writePipeFrames(pipeSessions, frameForOutput, n, processingFormat, includeFrameInClip);
                if (deviceOutputSession != null && includeFrameInClip) {
                    writeDeviceOutput(deviceOutputSession, frameForOutput, n, processingFormat);
                }
                if (audioMonitor != null) {
                    audioMonitor.publishAudio(ApiWebSocketServer.AudioTap.OUTPUT,
                            includeFrameInClip ? frameForOutput : null, n, processingFormat);
                }

                if (gateAllowsAudio) {
                    if (!activelyRecording) {
                        chunkStartTime = System.currentTimeMillis();
                        if (canWriteRecordings()) {
                            log("RECORD", ANSI_GREEN,
                                    "Audio detected, starting clip for stream " + streamLabel + ".");
                        }
                        publishEvent("audioDetected");
                    }
                    if (bufferClipAudio) {
                        chunk.write(frameForOutput, 0, n);
                    }
                    recordedFrames += n / frameSize;
                    soundFrames += n / frameSize;
                    silentFrames = 0;
                    activelyRecording = true;
                } else {
                    if (activelyRecording) {
                        if (bufferClipAudio) {
                            chunk.write(frameForOutput, 0, n);
                        }
                        recordedFrames += n / frameSize;
                    }
                    silentFrames += n / frameSize;
                    if (silentFrames >= framesForSilence && activelyRecording) {
                        if (canWriteRecordings()) {
                        log("SILENCE", ANSI_YELLOW,
                            String.format("Silence reached after %.1f s, closing clip.",
                                recordedFrames / frameRate));
                        }
                        publishEvent("silenceDetected");
                        byte[] clipAudio = chunk.toByteArray();
                        double soundSeconds = soundFrames / frameRate;
                        if (soundSeconds > 1.0) { // only keep clips that have at least 1 second of sound
                            if (canWriteRecordings()) {
                                writeChunk(clipAudio, processingFormat, clipOutputFormat, chunkStartTime);
                            }
                            if (this.stdoutEnabled && !this.stdoutRawMode) {
                                writeChunkToStdoutWav(clipAudio, processingFormat, clipOutputFormat);
                            }
                            if (hasAnyPipeWavSessions(pipeSessions)) {
                                writeChunkToPipeWav(pipeSessions, clipAudio, processingFormat, clipOutputFormat);
                            }
                        } else {
                            if (canWriteRecordings()) {
                                log("RECORD", ANSI_YELLOW,
                                        String.format("Discarding clip with only %.1f s of sound.",
                                                soundSeconds));
                            }
                        }
                        chunk.reset();
                        activelyRecording = false;
                        recordedFrames = 0;
                        soundFrames = 0;
                        silentFrames = 0;
                    }
                }
            }
            if (activelyRecording) 
            {
                byte[] clipAudio = chunk.toByteArray();
                double soundSeconds = soundFrames / frameRate;
                if (soundSeconds > 1.0) {
                    if (canWriteRecordings()) {
                        writeChunk(clipAudio, processingFormat, clipOutputFormat, chunkStartTime);
                    }
                    if (this.stdoutEnabled && !this.stdoutRawMode) {
                        writeChunkToStdoutWav(clipAudio, processingFormat, clipOutputFormat);
                    }
                    if (hasAnyPipeWavSessions(pipeSessions)) {
                        writeChunkToPipeWav(pipeSessions, clipAudio, processingFormat, clipOutputFormat);
                    }
                } else {
                    if (canWriteRecordings()) {
                        log("RECORD", ANSI_YELLOW,
                                String.format("Discarding clip with only %.1f s of sound.",
                                        soundSeconds));
                    }
                }
                chunk.reset();
            }
            if (inputReadError != null) {
                throw new IOException("Audio stream read failed: " + inputReadError.getMessage(), inputReadError);
            }
        } finally {
            updateCosPin(false);
            closeDeviceOutputSession(deviceOutputSession);
            this.activePipeSessions = Collections.emptyList();
            closePipeOutputSessions(pipeSessions);
        }
    }

    /** Samples the PTT pin and reports changes; a pin that can't be read keeps the gate closed. */
    private boolean pollPttGate() {
        GpioPin pin = this.pttPin;
        if (pin == null) {
            return true;
        }
        boolean pressed = false;
        try {
            pressed = pin.isActive();
            if (this.pttReadFailed) {
                this.pttReadFailed = false;
                log("PTT", ANSI_CYAN, "PTT pin GPIO " + pin.getPin() + " readable again.");
            }
        } catch (IOException e) {
            if (!this.pttReadFailed) {
                this.pttReadFailed = true;
                logError("PTT pin GPIO " + pin.getPin() + " read failed, gate held closed: " + e);
            }
        }
        if (pressed != this.pttGateOpen) {
            this.pttGateOpen = pressed;
            log("PTT", pressed ? ANSI_GREEN : ANSI_YELLOW,
                    pressed ? "PTT pressed, gate open." : "PTT released, gate closed.");
            publishEvent(pressed ? "pttPressed" : "pttReleased", "pin", (Object) pin.getPin());
        }
        return pressed;
    }

    private void updateCosPin(boolean active) {
        GpioPin pin = this.cosPin;
        if (pin == null || active == this.cosActive) {
            return;
        }
        try {
            pin.setActive(active);
            this.cosActive = active;
            this.cosWriteFailed = false;
        } catch (IOException e) {
            // cosActive is unchanged, so the next chunk tries again.
            if (!this.cosWriteFailed) {
                this.cosWriteFailed = true;
                logError("COS pin GPIO " + pin.getPin() + " write failed, retrying: " + e);
            }
        }
    }

    private void logDcsConfiguration() {
        if (this.requiredDcsCode == null) {
            return;
        }

        String message = "DCS gate enabled for code " + this.requiredDcsLabel
                + " (normal and inverted polarity, " + DcsDetector.BITRATE + " bps). Clips open only on matching DCS.";
        if (this.gateHoldSeconds > 0.0) {
            message += String.format(" Gate hold adds %.3f s of grace after decode drop.", this.gateHoldSeconds);
        }
        log("DCS", ANSI_CYAN, message);
    }

    private void logCtcssConfiguration() {
        if (this.requiredCtcssToneHz == null) {
            return;
        }

        String message = "CTCSS gate enabled for tone " + this.requiredCtcssLabel
                + " Hz. Clips open only on matching tone.";
        if (this.gateHoldSeconds > 0.0) {
            message += String.format(" Gate hold adds %.3f s of grace after decode drop.", this.gateHoldSeconds);
        }
        log("CTCSS", ANSI_CYAN, message);
    }

    private void logStdoutConfiguration(AudioFormat activeFormat) {
        if (!this.stdoutEnabled || this.stdoutConfigLogged) {
            return;
        }

        if (this.stdoutRawMode) {
            AudioFormat targetFormat = (this.stdoutRawFormat == null) ? activeFormat : stdoutRawTargetFormat();
            log("STDOUT", ANSI_CYAN,
                    "stdout output enabled (raw PCM): " + describeAudioFormat(targetFormat));
            if (this.stdoutPadMode) {
                log("STDOUT", ANSI_CYAN,
                        "stdout pad enabled: " + this.stdoutPadDelayMillis
                                + " ms delay buffer, continuous silence on stall.");
            }
        } else {
            log("STDOUT", ANSI_CYAN,
                    "stdout output enabled (WAV clip stream).");
        }

        if (!canWriteRecordings()) {
            log("WRITE", ANSI_YELLOW,
                    "File recording disabled (no -o provided while using --stdout). ");
        }

        this.stdoutConfigLogged = true;
    }

    private void logDeviceConfiguration(AudioFormat activeFormat) {
        if (!this.deviceOutputEnabled || this.deviceConfigLogged) {
            return;
        }

        String selector = this.deviceOutputSelector;
        if (selector == null) {
            selector = "default";
        }
        log("DEV", ANSI_CYAN,
                "hardware audio output enabled: selector='" + selector
                        + "', preferred format " + describeAudioFormat(activeFormat));
        this.deviceConfigLogged = true;
    }

    private void logPipeConfiguration(AudioFormat activeFormat) {
        if (this.pipeOutputTargets.isEmpty() || this.pipeConfigLogged) {
            return;
        }

        for (PipeOutputTarget target : this.pipeOutputTargets) {
            String startState = target.enabled ? "" : " [disabled at startup]";
            if (target.rawMode) {
                log("PIPE", ANSI_CYAN,
                        "pipe output configured (raw PCM): " + target.describe()
                                + " | " + describeAudioFormat(pipeRawTargetFormat(target)) + startState);
                if (target.padMode) {
                    log("PIPE", ANSI_CYAN,
                            "pipe pad enabled for command: " + target.command
                                    + " | delay " + target.padDelayMillis + " ms.");
                }
            } else {
                log("PIPE", ANSI_CYAN,
                        "pipe output configured (WAV clip stream): " + target.describe() + startState);
            }
        }
        this.pipeConfigLogged = true;
    }

    private List<JSONObject> buildPipeOutputsStatus() {
        List<PipeOutputSession> sessions = this.activePipeSessions;
        List<JSONObject> entries = new ArrayList<>(this.pipeOutputTargets.size());
        for (int i = 0; i < this.pipeOutputTargets.size(); i++) {
            PipeOutputTarget target = this.pipeOutputTargets.get(i);
            PipeOutputSession session = (i < sessions.size() && sessions.get(i).target == target) ? sessions.get(i) : null;
            Process process = (session == null) ? null : session.process;
            JSONObject entry = new JSONObject();
            entry.put("index", i);
            entry.put("name", (target.name == null) ? JSONObject.NULL : target.name);
            entry.put("command", target.command);
            entry.put("mode", target.rawMode ? "raw" : "wav");
            entry.put("enabled", target.enabled);
            entry.put("running", process != null && process.isAlive());
            entries.add(entry);
        }
        return entries;
    }

    private void logGainConfiguration() {
        if (Math.abs(this.outputGainDb) > 0.001) {
            log("GAIN", ANSI_CYAN,
                    String.format(Locale.US,
                            "Manual post-gate gain enabled: %+.1f dB.",
                            this.outputGainDb));
        }
        if (this.autoGainEnabled) {
            log("GAIN", ANSI_CYAN,
                    String.format(Locale.US,
                            "Auto-gain enabled: target %.1f dB, max boost %.1f dB.",
                            AUTO_GAIN_TARGET_DB,
                            AUTO_GAIN_MAX_DB));
        }
    }

    private void logDeemphasisConfiguration() {
        if (!this.deemphasisEnabled) {
            return;
        }

        log("FILTER", ANSI_CYAN,
                "De-emphasis filter enabled: tau=" + DeemphasisFilter.describeTau(this.deemphasisTau)
                        + " applied post-gate before voice filter/gain.");
    }

    private void logBandPassConfiguration() {
        if (!this.bandPassEnabled) {
            return;
        }

        log("FILTER", ANSI_CYAN,
                String.format(Locale.US,
                        "Band-pass filter enabled: post-gate Butterworth %.0f-%.0f Hz (12 dB/octave) before voice filter/gain.",
                        this.bandPassLowHz, this.bandPassHighHz));
    }

    private void logVoiceFilterConfiguration() {
        if (!this.voiceFilterEnabled) {
            return;
        }

        log("FILTER", ANSI_CYAN,
                "Voice filter enabled: post-gate Butterworth band-pass 300-3400 Hz (12 dB/octave) before gain/output.");
    }

    private static void applyGainInPlace(byte[] data, int len, AudioFormat format, double gainDb) {
        if (len <= 0 || Math.abs(gainDb) <= 0.0001) {
            return;
        }
        if (format.getSampleSizeInBits() != 16) {
            return;
        }

        boolean bigEndian = format.isBigEndian();
        double gain = Math.pow(10.0, gainDb / 20.0);
        for (int offset = 0; offset + 1 < len; offset += 2) {
            int sample;
            if (bigEndian) {
                int hi = data[offset];
                int lo = data[offset + 1] & 0xff;
                sample = (hi << 8) | lo;
            } else {
                int lo = data[offset] & 0xff;
                int hi = data[offset + 1];
                sample = (hi << 8) | lo;
            }

            int amplified = (int) Math.round(sample * gain);
            if (amplified > 32767) {
                amplified = 32767;
            } else if (amplified < -32768) {
                amplified = -32768;
            }

            if (bigEndian) {
                data[offset] = (byte) ((amplified >>> 8) & 0xFF);
                data[offset + 1] = (byte) (amplified & 0xFF);
            } else {
                data[offset] = (byte) (amplified & 0xFF);
                data[offset + 1] = (byte) ((amplified >>> 8) & 0xFF);
            }
        }
    }

    private void writeChunkToStdoutWav(byte[] audioData, AudioFormat sourceFormat, AudioFormat targetFormat) {
        try (AudioInputStream ais = openClipStream(audioData, sourceFormat, targetFormat)) {
            synchronized (System.out) {
                AudioSystem.write(ais, AudioFileFormat.Type.WAVE, System.out);
                System.out.flush();
            }
        } catch (IOException ioe) {
            logError("Failed to write WAV clip to stdout: " + ioe.getMessage());
        } catch (UnsupportedAudioFileException uafe) {
            logError("Failed to convert WAV clip for stdout: " + uafe.getMessage());
        }
    }

    private void drainStdoutPadBuffer(ArrayDeque<byte[]> buffer, int bytes, AudioFormat format) throws IOException {
        int remaining = bytes;
        while (remaining > 0 && !buffer.isEmpty()) {
            byte[] head = buffer.removeFirst();
            if (head.length <= remaining) {
                writeStdoutRaw(head, head.length, format);
                remaining -= head.length;
            } else {
                writeStdoutRaw(head, remaining, format);
                buffer.addFirst(Arrays.copyOfRange(head, remaining, head.length));
                remaining = 0;
            }
        }
    }

    private void drainPipePadBuffer(PipeOutputSession session,
                                    int bytes,
                                    AudioFormat format) {
        if (session == null || session.rawPadBuffer == null) {
            return;
        }

        ArrayDeque<byte[]> buffer = session.rawPadBuffer;
        int remaining = bytes;
        while (remaining > 0 && !buffer.isEmpty()) {
            byte[] head = buffer.removeFirst();
            if (head.length <= remaining) {
                writePipeRaw(session, head, head.length, format);
                remaining -= head.length;
            } else {
                writePipeRaw(session, head, remaining, format);
                buffer.addFirst(Arrays.copyOfRange(head, remaining, head.length));
                remaining = 0;
            }
        }
    }

    private void writeStdoutRaw(byte[] audioData, int len, AudioFormat sourceFormat) throws IOException {
        if (len <= 0 || !this.stdoutEnabled || !this.stdoutRawMode) {
            return;
        }

        AudioFormat targetFormat = (this.stdoutRawFormat == null) ? sourceFormat : stdoutRawTargetFormat();

        if (audioFormatsEquivalent(sourceFormat, targetFormat)) {
            synchronized (System.out) {
                System.out.write(audioData, 0, len);
                System.out.flush();
            }
            return;
        }

        if (!AudioSystem.isConversionSupported(targetFormat, sourceFormat)) {
            if (!this.stdoutRawConversionWarned) {
                this.stdoutRawConversionWarned = true;
                log("STDOUT", ANSI_YELLOW,
                        "stdout raw conversion unsupported from "
                                + describeAudioFormat(sourceFormat)
                                + " to "
                                + describeAudioFormat(targetFormat)
                                + "; writing source format bytes instead.");
            }
            synchronized (System.out) {
                System.out.write(audioData, 0, len);
                System.out.flush();
            }
            return;
        }

        try (ByteArrayInputStream bais = new ByteArrayInputStream(audioData, 0, len);
             AudioInputStream source = new AudioInputStream(bais, sourceFormat, len / sourceFormat.getFrameSize());
             AudioInputStream converted = AudioSystem.getAudioInputStream(targetFormat, source)) {
            byte[] convertedBuffer = new byte[Math.max(1024, targetFormat.getFrameSize() * 256)];
            int read;
            synchronized (System.out) {
                while ((read = converted.read(convertedBuffer)) != -1) {
                    System.out.write(convertedBuffer, 0, read);
                }
                System.out.flush();
            }
        } catch (Exception conversionException) {
            if (!this.stdoutRawConversionWarned) {
                this.stdoutRawConversionWarned = true;
                log("STDOUT", ANSI_YELLOW,
                        "stdout raw conversion failed (" + conversionException.getMessage()
                                + "); writing source format bytes instead.");
            }
            synchronized (System.out) {
                System.out.write(audioData, 0, len);
                System.out.flush();
            }
        }
    }

    private static boolean hasAnyPipeRawPadEnabled(List<PipeOutputSession> sessions) {
        if (sessions == null || sessions.isEmpty()) {
            return false;
        }
        for (PipeOutputSession session : sessions) {
            if (session != null && session.target.rawMode && session.target.padMode) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasAnyPipeWavSessions(List<PipeOutputSession> sessions) {
        if (sessions == null || sessions.isEmpty()) {
            return false;
        }
        for (PipeOutputSession session : sessions) {
            if (session != null && session.active && !session.target.rawMode) {
                return true;
            }
        }
        return false;
    }

    private void writePipePadSilence(List<PipeOutputSession> sessions,
                                     byte[] padSilence,
                                     int padBytes,
                                     AudioFormat sourceFormat) {
        if (sessions == null || sessions.isEmpty()) {
            return;
        }
        for (PipeOutputSession session : sessions) {
            if (session == null || !session.active || !session.target.rawMode || !session.target.padMode) {
                continue;
            }
            session.rawPadBuffer.addLast(Arrays.copyOf(padSilence, padBytes));
            drainPipePadBuffer(session, padBytes, sourceFormat);
        }
    }

    private void writePipeFrames(List<PipeOutputSession> sessions,
                                 byte[] frameForOutput,
                                 int len,
                                 AudioFormat sourceFormat,
                                 boolean includeFrameInClip) {
        if (sessions == null || sessions.isEmpty()) {
            return;
        }

        for (PipeOutputSession session : sessions) {
            if (session == null || !session.active || !session.target.rawMode) {
                continue;
            }

            if (session.target.padMode) {
                byte[] pipeFrame = includeFrameInClip
                        ? Arrays.copyOf(frameForOutput, len)
                        : new byte[len];
                session.rawPadBuffer.addLast(pipeFrame);
                drainPipePadBuffer(session, len, sourceFormat);
            } else if (includeFrameInClip) {
                writePipeRaw(session, frameForOutput, len, sourceFormat);
            }
        }
    }

    private List<PipeOutputSession> openPipeOutputSessions(float frameRate, int frameSize) {
        List<PipeOutputSession> sessions = new ArrayList<>();
        for (PipeOutputTarget target : this.pipeOutputTargets) {
            PipeOutputSession session = new PipeOutputSession(target);
            session.active = target.enabled;
            if (session.active) {
                if (!restartPipeSession(session, "startup")) {
                    session.nextRestartAttemptAtMillis = System.currentTimeMillis() + PIPE_RESTART_BACKOFF_MILLIS;
                }
                primePipePadBuffer(session, frameRate, frameSize);
            }
            sessions.add(session);
        }
        return sessions;
    }

    private static void primePipePadBuffer(PipeOutputSession session, float frameRate, int frameSize) {
        session.rawPadBuffer.clear();
        PipeOutputTarget target = session.target;
        if (target.rawMode && target.padMode) {
            long targetBytes = Math.round(target.padDelayMillis / 1000.0 * frameRate) * frameSize;
            if (targetBytes > 0) {
                session.rawPadBuffer.addLast(new byte[(int) targetBytes]);
            }
        }
    }

    /** Applies enable/disable requests (from the websocket API) on the processing thread. */
    private void syncPipeOutputSessions(List<PipeOutputSession> sessions, float frameRate, int frameSize) {
        for (PipeOutputSession session : sessions) {
            boolean wanted = session.target.enabled;
            if (wanted == session.active) {
                continue;
            }
            session.active = wanted;
            if (wanted) {
                log("PIPE", ANSI_CYAN, "pipe output enabled: " + session.target.describe());
                primePipePadBuffer(session, frameRate, frameSize);
                restartPipeSession(session, "enabled");
            } else {
                log("PIPE", ANSI_CYAN, "pipe output disabled, stopping command: " + session.target.describe());
                stopPipeSession(session);
            }
        }
    }

    private void stopPipeSession(PipeOutputSession session) {
        OutputStream stdin = session.stdin;
        Process process = session.process;
        session.stdin = null;
        session.process = null;
        session.broken = false;
        session.nextRestartAttemptAtMillis = 0L;
        session.rawPadBuffer.clear();
        if (stdin != null) {
            try {
                stdin.close();
            } catch (IOException ignored) {
                // Best effort.
            }
        }
        if (process != null) {
            // Let the command exit on EOF, but wait off the audio thread so other outputs keep flowing.
            Thread reaper = new Thread(() -> {
                try {
                    if (!process.waitFor(1500L, TimeUnit.MILLISECONDS)) {
                        process.destroy();
                    }
                } catch (InterruptedException interruptedException) {
                    process.destroy();
                }
            }, "pipe-output-stop");
            reaper.setDaemon(true);
            reaper.start();
        }
    }

    private PipeOutputSession openPipeOutputSession(PipeOutputTarget target) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(buildShellCommand(target.command));
        pb.redirectErrorStream(true);
        Process process = pb.start();

        Thread outputDrainer = new Thread(() -> {
            try (BufferedReader outputReader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = outputReader.readLine()) != null) {
                    log("PIPE", ANSI_BLUE, "[" + target.command + "] " + line);
                }
            } catch (IOException ignored) {
                // Process stream closed.
            }
        }, "pipe-output-" + Math.abs(target.command.hashCode()));
        outputDrainer.setDaemon(true);
        outputDrainer.start();

        PipeOutputSession session = new PipeOutputSession(target);
        session.process = process;
        session.stdin = process.getOutputStream();
        session.broken = false;
        session.nextRestartAttemptAtMillis = 0L;
        return session;
    }

    private void closePipeOutputSessions(List<PipeOutputSession> sessions) {
        if (sessions == null || sessions.isEmpty()) {
            return;
        }

        for (PipeOutputSession session : sessions) {
            try {
                if (session.stdin != null) {
                    session.stdin.close();
                }
            } catch (IOException ignored) {
                // Best effort during shutdown.
            }
            try {
                if (session.process != null && !session.process.waitFor(1500L, TimeUnit.MILLISECONDS)) {
                    session.process.destroy();
                }
            } catch (InterruptedException interruptedException) {
                Thread.currentThread().interrupt();
                if (session.process != null) {
                    session.process.destroy();
                }
            }
            session.process = null;
            session.stdin = null;
            session.broken = true;
        }
    }

    private void writeChunkToPipeWav(List<PipeOutputSession> sessions,
                                     byte[] audioData,
                                     AudioFormat sourceFormat,
                                     AudioFormat targetFormat) {
        if (sessions == null || sessions.isEmpty()) {
            return;
        }

        final byte[] wavBytes;
        try {
            wavBytes = buildWavBytes(audioData, sourceFormat, targetFormat);
        } catch (Exception conversionException) {
            logError("Failed to convert clip for pipe output: " + conversionException.getMessage());
            return;
        }

        for (PipeOutputSession session : sessions) {
            if (session.active && !session.target.rawMode) {
                writePipeBytes(session, wavBytes, 0, wavBytes.length, "WAV clip");
            }
        }
    }

    private void writePipeRaw(PipeOutputSession session,
                              byte[] audioData,
                              int len,
                              AudioFormat sourceFormat) {
        if (session == null || len <= 0 || !session.target.rawMode) {
            return;
        }

        AudioFormat targetFormat = (session.target.rawFormat == null) ? sourceFormat : pipeRawTargetFormat(session.target);

        if (audioFormatsEquivalent(sourceFormat, targetFormat)) {
            writePipeBytes(session, audioData, 0, len, "raw PCM");
            return;
        }

        if (!AudioSystem.isConversionSupported(targetFormat, sourceFormat)) {
            if (!session.rawConversionWarned) {
                session.rawConversionWarned = true;
                log("PIPE", ANSI_YELLOW,
                        "pipe raw conversion unsupported from "
                                + describeAudioFormat(sourceFormat)
                                + " to "
                                + describeAudioFormat(targetFormat)
                                + "; dropping raw pipe audio for command: " + session.target.command);
            }
            return;
        }

        try (ByteArrayInputStream bais = new ByteArrayInputStream(audioData, 0, len);
             AudioInputStream source = new AudioInputStream(bais, sourceFormat, len / sourceFormat.getFrameSize());
             AudioInputStream converted = AudioSystem.getAudioInputStream(targetFormat, source);
             ByteArrayOutputStream convertedOut = new ByteArrayOutputStream()) {
            byte[] convertedBuffer = new byte[Math.max(1024, targetFormat.getFrameSize() * 256)];
            int read;
            while ((read = converted.read(convertedBuffer)) != -1) {
                convertedOut.write(convertedBuffer, 0, read);
            }
            byte[] convertedBytes = convertedOut.toByteArray();
            writePipeBytes(session, convertedBytes, 0, convertedBytes.length, "raw PCM");
        } catch (Exception conversionException) {
            if (!session.rawConversionWarned) {
                session.rawConversionWarned = true;
                log("PIPE", ANSI_YELLOW,
                        "pipe raw conversion failed (" + conversionException.getMessage()
                                + "); dropping raw pipe audio for command: " + session.target.command);
            }
        }
    }

    private byte[] buildWavBytes(byte[] audioData, AudioFormat sourceFormat, AudioFormat targetFormat)
            throws IOException, UnsupportedAudioFileException {
        try (AudioInputStream ais = openClipStream(audioData, sourceFormat, targetFormat);
             ByteArrayOutputStream output = new ByteArrayOutputStream(Math.max(4096, audioData.length + 64))) {
            AudioSystem.write(ais, AudioFileFormat.Type.WAVE, output);
            return output.toByteArray();
        }
    }

    private boolean writePipeBytes(PipeOutputSession session,
                                   byte[] data,
                                   int off,
                                   int len,
                                   String modeDescription) {
        if (session == null) {
            return false;
        }
        if (!ensurePipeSessionReady(session, modeDescription)) {
            return false;
        }

        try {
            session.stdin.write(data, off, len);
            session.stdin.flush();
            return true;
        } catch (IOException ioe) {
            log("PIPE", ANSI_YELLOW,
                    "Pipe command closed (" + modeDescription + "): " + session.target.command
                            + " (" + ioe.getMessage() + "), scheduling restart.");
            markPipeSessionFailed(session);
            return false;
        }
    }

    private boolean ensurePipeSessionReady(PipeOutputSession session, String modeDescription) {
        if (session == null || !session.active) {
            return false;
        }

        Process process = session.process;
        if (process != null && !process.isAlive()) {
            markPipeSessionFailed(session);
            log("PIPE", ANSI_YELLOW,
                    "Pipe command exited, scheduling restart (" + modeDescription + "): " + session.target.command);
        }

        if (session.process != null && session.stdin != null && !session.broken) {
            return true;
        }

        long now = System.currentTimeMillis();
        if (now < session.nextRestartAttemptAtMillis) {
            return false;
        }

        return restartPipeSession(session, modeDescription);
    }

    private boolean restartPipeSession(PipeOutputSession session, String reason) {
        if (session == null) {
            return false;
        }
        try {
            PipeOutputSession restarted = openPipeOutputSession(session.target);
            session.process = restarted.process;
            session.stdin = restarted.stdin;
            session.broken = false;
            session.rawConversionWarned = false;
            session.nextRestartAttemptAtMillis = 0L;
            log("PIPE", ANSI_CYAN,
                    "Pipe command running (" + reason + "): " + session.target.command);
            return true;
        } catch (IOException ioe) {
            session.process = null;
            session.stdin = null;
            session.broken = true;
            session.nextRestartAttemptAtMillis = System.currentTimeMillis() + PIPE_RESTART_BACKOFF_MILLIS;
            log("PIPE", ANSI_YELLOW,
                    "Failed to start pipe command: " + session.target.command + " (" + ioe.getMessage() + ")");
            return false;
        }
    }

    private void markPipeSessionFailed(PipeOutputSession session) {
        if (session == null) {
            return;
        }
        session.broken = true;
        session.nextRestartAttemptAtMillis = System.currentTimeMillis() + PIPE_RESTART_BACKOFF_MILLIS;
        if (session.stdin != null) {
            try {
                session.stdin.close();
            } catch (IOException ignored) {
                // Best effort.
            }
        }
        if (session.process != null) {
            session.process.destroy();
        }
        session.stdin = null;
        session.process = null;
    }

    private static List<String> buildShellCommand(String command) {
        String osName = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (osName.contains("win")) {
            return Arrays.asList("cmd.exe", "/c", command);
        }
        return Arrays.asList("/bin/sh", "-c", command);
    }

    private DeviceOutputSession openDeviceOutputSession(AudioFormat sourceFormat, AudioFormat clipOutputFormat) throws IOException {
        String selector = this.deviceOutputSelector;
        AudioFormat lineFormat = devicePreferredFormat(clipOutputFormat);
        if (AlsaDevice.isBackendFor(AlsaDevice.Direction.PLAYBACK)) {
            return new DeviceOutputSession(new AlsaPlaybackSink(selector, lineFormat), lineFormat);
        }

        Mixer.Info mixerInfo = resolveOutputMixerInfo(selector);
        Mixer mixer = AudioSystem.getMixer(mixerInfo);
        if (!isMixerSourceLineSupported(mixer, lineFormat)) {
            for (AudioFormat fallback : List.of(sourceFormat, clipOutputFormat)) {
                if (isMixerSourceLineSupported(mixer, fallback)) {
                    lineFormat = fallback;
                    log("DEV", ANSI_YELLOW,
                            "device does not support preferred format; using "
                                    + describeAudioFormat(fallback));
                    break;
                }
            }
        }

        DataLine.Info lineInfo = new DataLine.Info(SourceDataLine.class, lineFormat);
        if (!mixer.isLineSupported(lineInfo)) {
            throw new IOException("Selected output device does not support playback format: "
                    + describeAudioFormat(lineFormat));
        }

        try {
            SourceDataLine line = (SourceDataLine) mixer.getLine(lineInfo);
            line.open(lineFormat);
            line.start();
            log("DEV", ANSI_CYAN,
                    "playing on " + describeMixer(mixerInfo)
                            + " at " + describeAudioFormat(lineFormat));
            return new DeviceOutputSession(new LineSink(line), lineFormat);
        } catch (LineUnavailableException lue) {
            throw new IOException("Unable to open selected output device: " + lue.getMessage(), lue);
        }
    }

    private void closeDeviceOutputSession(DeviceOutputSession session) {
        if (session != null) {
            session.sink.close();
        }
    }

    private void writeDeviceOutput(DeviceOutputSession session, byte[] audioData, int len, AudioFormat sourceFormat) {
        if (session == null || len <= 0) {
            return;
        }

        AudioFormat targetFormat = session.format;
        try {
            if (audioFormatsEquivalent(sourceFormat, targetFormat)) {
                session.sink.write(audioData, len);
                return;
            }

            if (!AudioSystem.isConversionSupported(targetFormat, sourceFormat)) {
                if (!this.deviceOutputConversionWarned) {
                    this.deviceOutputConversionWarned = true;
                    log("DEV", ANSI_YELLOW,
                            "device conversion unsupported from "
                                    + describeAudioFormat(sourceFormat)
                                    + " to "
                                    + describeAudioFormat(targetFormat)
                                    + "; dropping device audio.");
                }
                return;
            }

            try (ByteArrayInputStream bais = new ByteArrayInputStream(audioData, 0, len);
                 AudioInputStream source = new AudioInputStream(bais, sourceFormat, len / sourceFormat.getFrameSize());
                 AudioInputStream converted = AudioSystem.getAudioInputStream(targetFormat, source)) {
                byte[] convertedBuffer = new byte[Math.max(1024, targetFormat.getFrameSize() * 256)];
                int read;
                while ((read = converted.read(convertedBuffer)) != -1) {
                    session.sink.write(convertedBuffer, read);
                }
            }
        } catch (Exception deviceWriteException) {
            if (!this.deviceOutputConversionWarned) {
                this.deviceOutputConversionWarned = true;
                log("DEV", ANSI_YELLOW,
                        "device playback failed (" + deviceWriteException.getMessage()
                                + "); disabling further conversion warnings.");
            }
        }
    }

    private static boolean isMixerSourceLineSupported(Mixer mixer, AudioFormat format) {
        if (mixer == null || format == null) {
            return false;
        }
        DataLine.Info lineInfo = new DataLine.Info(SourceDataLine.class, format);
        return mixer.isLineSupported(lineInfo);
    }

    private static Mixer.Info resolveOutputMixerInfo(String selector) throws IOException {
        if (isBlank(selector)) {
            throw new IOException("Audio device selector is missing; use --output-devs to list devices");
        }

        Mixer.Info[] mixers = AudioSystem.getMixerInfo();
        Integer index = parseInteger(selector);
        if (index != null) {
            if (index < 0 || index >= mixers.length) {
                throw new IOException("Audio device index out of range: " + selector);
            }
            Mixer mixer = AudioSystem.getMixer(mixers[index]);
            DataLine.Info lineInfo = new DataLine.Info(SourceDataLine.class, null);
            if (!mixer.isLineSupported(lineInfo)) {
                throw new IOException("Audio device index " + selector + " is not an output playback device");
            }
            return mixers[index];
        }

        Mixer.Info exactMatch = null;
        Mixer.Info partialMatch = null;
        String wanted = selector.trim().toLowerCase(Locale.ROOT);
        DataLine.Info playbackLine = new DataLine.Info(SourceDataLine.class, null);
        for (Mixer.Info info : mixers) {
            Mixer mixer = AudioSystem.getMixer(info);
            if (!mixer.isLineSupported(playbackLine)) {
                continue;
            }

            String name = info.getName();
            if (name != null && name.equalsIgnoreCase(selector.trim())) {
                exactMatch = info;
                break;
            }

            String normalizedName = (name == null) ? "" : name.toLowerCase(Locale.ROOT);
            String normalizedDescription = (info.getDescription() == null)
                    ? ""
                    : info.getDescription().toLowerCase(Locale.ROOT);
            if (partialMatch == null
                    && (normalizedName.contains(wanted) || normalizedDescription.contains(wanted))) {
                partialMatch = info;
            }
        }

        if (exactMatch != null) {
            return exactMatch;
        }
        if (partialMatch != null) {
            return partialMatch;
        }
        throw new IOException("No matching output device for selector '" + selector + "'; use --output-devs to list devices");
    }

    private static Integer parseInteger(String value) {
        if (isBlank(value)) {
            return null;
        }
        String candidate = value.trim();
        if (!candidate.matches("-?\\d+")) {
            return null;
        }
        try {
            return Integer.parseInt(candidate);
        } catch (NumberFormatException numberFormatException) {
            return null;
        }
    }

    private static String describeMixer(Mixer.Info info) {
        if (info == null) {
            return "default mixer";
        }

        String description = info.getDescription();
        if (isBlank(description)) {
            return info.getName();
        }
        return info.getName() + " (" + description + ")";
    }

    private static boolean audioFormatsEquivalent(AudioFormat first, AudioFormat second) {
        if (first == second) {
            return true;
        }
        if (first == null || second == null) {
            return false;
        }
        return first.getEncoding().equals(second.getEncoding())
                && Float.compare(first.getSampleRate(), second.getSampleRate()) == 0
                && first.getSampleSizeInBits() == second.getSampleSizeInBits()
                && first.getChannels() == second.getChannels()
                && first.isBigEndian() == second.isBigEndian();
    }

    private static String describeAudioFormat(AudioFormat format) {
        if (format == null) {
            return "unknown format";
        }
        return String.format("%.0f Hz, %d channel(s), %d-bit %s, %s-endian",
                format.getSampleRate(),
                format.getChannels(),
                format.getSampleSizeInBits(),
                format.getEncoding(),
                format.isBigEndian() ? "big" : "little");
    }

    private void writeChunk(byte[] audioData, AudioFormat sourceFormat, AudioFormat targetFormat, long startTimeMs) {
        if (!canWriteRecordings()) {
            return;
        }

        try {
            Instant instant = Instant.ofEpochMilli(startTimeMs);
            LocalDate date = instant.atZone(ZoneId.systemDefault()).toLocalDate();
            LocalTime time = instant.atZone(ZoneId.systemDefault()).toLocalTime();
            String formattedDate = date.format(DATE_FMT);
            Path dateDir = baseDir.resolve(formattedDate);
            Files.createDirectories(dateDir);
            String name = formattedDate + "_" + time.format(TIME_FMT) + "_" + streamLabel + ".wav";
            Path out = dateDir.resolve(name);
            try (AudioInputStream ais = openClipStream(audioData, sourceFormat, targetFormat)) {
                AudioSystem.write(ais, AudioFileFormat.Type.WAVE, out.toFile());
            }
            try {
                appendWavInfoMetadata(out);
            } catch (IOException metadataException) {
                log("WRITE", ANSI_YELLOW,
                        "Saved clip but could not append WAV metadata: " + metadataException.getMessage());
            }
            publishEvent("savedRecording",
                    "filename", out.toAbsolutePath().normalize().toString());
            log("WRITE", ANSI_GREEN, "Saved clip: " + out);
            runOnWriteProgram(out.toAbsolutePath());
        } catch (UnsupportedAudioFileException uafe) {
            logError("Failed to convert chunk for output: " + uafe.getMessage());
        } catch (IOException ioe) {
            logError("Failed to write chunk: " + ErrorReporter.describe(ioe));
            ErrorReporter.printStackTrace(ioe);
        }
    }

    private AudioInputStream openClipStream(byte[] audioData,
                                            AudioFormat sourceFormat,
                                            AudioFormat targetFormat) throws UnsupportedAudioFileException, IOException {
        ByteArrayInputStream bais = new ByteArrayInputStream(audioData);
        AudioInputStream source = new AudioInputStream(bais, sourceFormat, audioData.length / sourceFormat.getFrameSize());

        if (audioFormatsEquivalent(sourceFormat, targetFormat)) {
            return source;
        }

        if (!AudioSystem.isConversionSupported(targetFormat, sourceFormat)) {
            source.close();
            throw new UnsupportedAudioFileException("unsupported conversion from "
                    + describeAudioFormat(sourceFormat)
                    + " to "
                    + describeAudioFormat(targetFormat));
        }

        try {
            return AudioSystem.getAudioInputStream(targetFormat, source);
        } catch (Exception conversionException) {
            source.close();
            if (conversionException instanceof UnsupportedAudioFileException) {
                throw (UnsupportedAudioFileException) conversionException;
            }
            if (conversionException instanceof IOException) {
                throw (IOException) conversionException;
            }
            UnsupportedAudioFileException wrapped = new UnsupportedAudioFileException(conversionException.getMessage());
            wrapped.initCause(conversionException);
            throw wrapped;
        }
    }

    private void appendWavInfoMetadata(Path wavPath) throws IOException {
        String sourceComment = (this.streamUrl == null) ? null : "Source URL: " + this.streamUrl;
        byte[] listChunk = buildInfoMetadataChunk(this.streamTitle, sourceComment);
        if (listChunk.length == 0) {
            return;
        }

        try (RandomAccessFile wavFile = new RandomAccessFile(wavPath.toFile(), "rw")) {
            if (!isRiffWaveFile(wavFile)) {
                throw new IOException("output file is not RIFF/WAVE");
            }

            long originalLength = wavFile.length();
            long newLength = originalLength + listChunk.length;
            long newRiffSize = newLength - 8;
            if (newRiffSize > 0xFFFFFFFFL) {
                throw new IOException("WAV file exceeds RIFF size limit after metadata append");
            }

            wavFile.seek(originalLength);
            wavFile.write(listChunk);
            wavFile.seek(4);
            writeLittleEndianInt(wavFile, (int) newRiffSize);
        }
    }

    private static byte[] buildInfoMetadataChunk(String title, String comment) throws IOException {
        ByteArrayOutputStream infoBody = new ByteArrayOutputStream();
        appendInfoSubChunk(infoBody, "INAM", title);
        appendInfoSubChunk(infoBody, "ICMT", comment);

        byte[] infoBodyBytes = infoBody.toByteArray();
        if (infoBodyBytes.length == 0) {
            return new byte[0];
        }

        int listChunkSize = 4 + infoBodyBytes.length;
        ByteBuffer buffer = ByteBuffer.allocate(8 + listChunkSize).order(ByteOrder.LITTLE_ENDIAN);
        buffer.put("LIST".getBytes(StandardCharsets.US_ASCII));
        buffer.putInt(listChunkSize);
        buffer.put("INFO".getBytes(StandardCharsets.US_ASCII));
        buffer.put(infoBodyBytes);
        return buffer.array();
    }

    private static void appendInfoSubChunk(ByteArrayOutputStream infoBody,
                                           String chunkId,
                                           String value) throws IOException {
        if (isBlank(value)) {
            return;
        }

        byte[] textData = value.getBytes(StandardCharsets.UTF_8);
        byte[] chunkData = Arrays.copyOf(textData, textData.length + 1);
        infoBody.write(chunkId.getBytes(StandardCharsets.US_ASCII));
        writeLittleEndianInt(infoBody, chunkData.length);
        infoBody.write(chunkData);
        if ((chunkData.length % 2) != 0) {
            infoBody.write(0);
        }
    }

    private static boolean isRiffWaveFile(RandomAccessFile wavFile) throws IOException {
        if (wavFile.length() < 12) {
            return false;
        }

        wavFile.seek(0);
        byte[] riff = new byte[4];
        wavFile.readFully(riff);
        wavFile.seek(8);
        byte[] wave = new byte[4];
        wavFile.readFully(wave);
        return Arrays.equals(riff, "RIFF".getBytes(StandardCharsets.US_ASCII))
                && Arrays.equals(wave, "WAVE".getBytes(StandardCharsets.US_ASCII));
    }

    private static void writeLittleEndianInt(RandomAccessFile file, int value) throws IOException {
        file.write(value & 0xFF);
        file.write((value >>> 8) & 0xFF);
        file.write((value >>> 16) & 0xFF);
        file.write((value >>> 24) & 0xFF);
    }

    private static void writeLittleEndianInt(OutputStream out, int value) throws IOException {
        out.write(value & 0xFF);
        out.write((value >>> 8) & 0xFF);
        out.write((value >>> 16) & 0xFF);
        out.write((value >>> 24) & 0xFF);
    }

    private void runOnWriteProgram(Path wavPath) {
        if (!canWriteRecordings()) {
            return;
        }

        if (this.onWriteCommand == null || this.onWriteCommand.isEmpty()) {
            return;
        }

        final String wavFile = wavPath.toString();
        Thread hookThread = new Thread(() -> {
            try {
                List<String> command = buildHookCommand(wavFile);
                publishEvent("hookExecuted", "command", String.join(" ", command));
                ProcessBuilder pb = new ProcessBuilder(command);
                pb.redirectErrorStream(true);
                Process process = pb.start();

                try (BufferedReader outputReader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                    String line;
                    while ((line = outputReader.readLine()) != null) {
                        log("HOOK", ANSI_BLUE, line);
                        publishEvent("hookResult", "result", line);
                    }
                }

                int exitCode = process.waitFor();
                if (exitCode == 0) {
                    log("HOOK", ANSI_GREEN, "Completed for " + wavFile);
                } else {
                    log("HOOK", ANSI_YELLOW,
                            "Exited with code " + exitCode + " for " + wavFile);
                }
                publishEvent("hookResult", "result", "exitCode=" + exitCode);
            } catch (Exception e) {
                logError("on-write execution failed for " + wavFile + ": " + e.getMessage());
                publishEvent("hookResult", "result", "error: " + e.getMessage());
            }
        }, "on-write-hook");
        hookThread.setDaemon(true);
        hookThread.start();
    }

    private List<String> buildHookCommand(String wavFile) {
        List<String> command = new ArrayList<>();
        String firstArg = this.onWriteCommand.get(0);
        if (firstArg.matches("^/mnt/[a-z]/.*") && (firstArg.toLowerCase().endsWith(".exe") || firstArg.toLowerCase().endsWith(".bat") || firstArg.toLowerCase().endsWith(".cmd"))) {
            wavFile = wavFile.substring(5,6).toUpperCase() + ":\\" + wavFile.substring(7).replaceAll(Pattern.quote("/./"),"/").replace('/','\\');
            log("HOOK", ANSI_CYAN, "WSL Path Translated " + wavFile);
        }
        command.add(firstArg);

        boolean hasPlaceholder = false;
        for (int i = 1; i < this.onWriteCommand.size(); i++) {
            String token = this.onWriteCommand.get(i);
            if ("{wav}".equals(token)) {
                command.add(wavFile);
                hasPlaceholder = true;
            } else {
                command.add(token);
            }
        }

        if (!hasPlaceholder) {
            // Default behavior keeps WAV path as argument 1 to the target program.
            command.add(1, wavFile);
        }

        return command;
    }

    private void logHookConfiguration() {
        if (this.onWriteCommand == null || this.onWriteCommand.isEmpty()) {
            return;
        }

        if (!canWriteRecordings()) {
            log("HOOK", ANSI_YELLOW,
                    "on-write ignored because file recording is disabled (no output directory configured).");
            return;
        }

        boolean hasPlaceholder = false;
        for (String token : this.onWriteCommand) {
            if ("{wav}".equals(token)) {
                hasPlaceholder = true;
                break;
            }
        }

        if (hasPlaceholder) {
            log("HOOK", ANSI_CYAN, "on-write enabled (mode=placeholder): " + String.join(" ", this.onWriteCommand));
        } else {
            log("HOOK", ANSI_CYAN, "on-write enabled (mode=arg1): " + String.join(" ", this.onWriteCommand));
        }
    }

    private static List<String> parseCommandLine(String commandLine) {
        if (commandLine == null) {
            return null;
        }
        String source = commandLine.trim();
        if (source.isEmpty()) {
            return null;
        }

        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inSingleQuote = false;
        boolean inDoubleQuote = false;
        boolean escaping = false;

        for (int i = 0; i < source.length(); i++) {
            char ch = source.charAt(i);

            if (escaping) {
                current.append(ch);
                escaping = false;
                continue;
            }

            if (ch == '\\') {
                escaping = true;
                continue;
            }

            if (ch == '\'' && !inDoubleQuote) {
                inSingleQuote = !inSingleQuote;
                continue;
            }

            if (ch == '"' && !inSingleQuote) {
                inDoubleQuote = !inDoubleQuote;
                continue;
            }

            if (Character.isWhitespace(ch) && !inSingleQuote && !inDoubleQuote) {
                if (current.length() > 0) {
                    tokens.add(current.toString());
                    current.setLength(0);
                }
                continue;
            }

            current.append(ch);
        }

        if (escaping) {
            current.append('\\');
        }

        if (current.length() > 0) {
            tokens.add(current.toString());
        }

        if (tokens.isEmpty()) {
            return null;
        }

        return tokens;
    }

    private static String formatDcsCode(int dcsCode) {
        return String.format("%03o", dcsCode & 0x1FF);
    }

    private static String formatCtcssTone(double toneHz) {
        return String.format("%.1f", toneHz);
    }

    private static String determineGateBlockReason(boolean pttMatch, boolean dcsMatch, boolean ctcssMatch, boolean rmsGateOpen) {
        if (!pttMatch) {
            return "ptt";
        }
        if (!dcsMatch) {
            return "dcs";
        }
        if (!ctcssMatch) {
            return "ctcss";
        }
        if (!rmsGateOpen) {
            return "silence";
        }
        return null;
    }

    private static boolean sameNullableText(String first, String second) {
        if (first == null) {
            return second == null;
        }
        return first.equals(second);
    }

    private long publishStatusIfDue(long nowNanos,
                                    long nextStatusEmitNanos,
                                    long inputBufferSizeBytes,
                                    boolean dcsGateEnabled,
                                    boolean dcsGateOpen,
                                    long dcsGateSinceNanos,
                                    boolean ctcssGateEnabled,
                                    boolean ctcssGateOpen,
                                    long ctcssGateSinceNanos,
                                    boolean rmsGateOpen,
                                    long rmsGateSinceNanos,
                                    double rmsDb,
                                    double outputDb,
                                    boolean gateOpen,
                                    String gateReason,
                                    long gateSinceNanos,
                                    boolean audioDetected,
                                    long audioDetectedSinceNanos,
                                    String currentDcsLabel,
                                    String currentDcsPolarity,
                                    int dcsStatusConfidence,
                                    String currentCtcssLabel,
                                    URL streamUrl,
                                    boolean stdinMode,
                                    AudioFormat format,
                                    Path baseDir) {
        if (nowNanos < nextStatusEmitNanos) {
            return nextStatusEmitNanos;
        }

        long currentInputBytesTotal = inputBytesTotal.get();
        if (lastInputBytesSampleNanos == 0L) {
            lastInputBytesSampleNanos = nowNanos;
            lastInputBytesSampleTotal = currentInputBytesTotal;
        } else {
            long elapsedNanos = nowNanos - lastInputBytesSampleNanos;
            if (elapsedNanos >= TimeUnit.MILLISECONDS.toNanos(100L)) {
                long deltaBytes = currentInputBytesTotal - lastInputBytesSampleTotal;
                if (deltaBytes < 0L) {
                    deltaBytes = 0L;
                }
                inputBytesPerSecond = Math.round(deltaBytes * 1_000_000_000.0 / elapsedNanos);
                lastInputBytesSampleNanos = nowNanos;
                lastInputBytesSampleTotal = currentInputBytesTotal;
            }
        }

        String gateReasonValue = gateOpen ? "none" : (gateReason == null ? "unknown" : gateReason);
        Integer configuredDcsCode = this.requiredDcsCode;
        Double configuredCtcssTone = this.requiredCtcssToneHz;
        String streamName = (this.streamTitle != null) ? this.streamTitle : "unknown";
        String sourceValue = buildSourceString(stdinMode, format, streamUrl);
        long pidValue = ProcessHandle.current().pid();
        ApiWebSocketServer wsServer = this.apiWebSocketServer;
        int apiPortValue = (wsServer != null) ? wsServer.getAddress().getPort() : 0;
        boolean recordingEnabledValue = (baseDir != null);
        String recordingsPathValue = (baseDir != null) ? baseDir.toAbsolutePath().toString() : null;
        double gateSecondsValue = Double.parseDouble(formatDurationSeconds(gateSinceNanos, nowNanos));
        double audioDetectedSecondsValue = Double.parseDouble(formatDurationSeconds(audioDetectedSinceNanos, nowNanos));
        List<String> audioReasonValue = new ArrayList<>(4);
        GpioPin currentPttPin = this.pttPin;
        boolean pttGateEnabled = (currentPttPin != null);
        boolean rmsGateEnabled = this.rmsGate.isEnabled();
        if (gateOpen) {
            if (pttGateEnabled) {
                audioReasonValue.add("ptt");
            }
            if (dcsGateEnabled && dcsGateOpen) {
                audioReasonValue.add("dcs");
            }
            if (ctcssGateEnabled && ctcssGateOpen) {
                audioReasonValue.add("ctcss");
            }
            if (rmsGateOpen) {
                audioReasonValue.add("rms");
            }
        }
        publishEvent("status",
                "streamName", streamName,
                "source", sourceValue,
                "recordingEnabled", recordingEnabledValue,
                "recordingsPath", recordingsPathValue,
                "pid", pidValue,
                "apiPort", apiPortValue,
                "pttGateEnabled", pttGateEnabled,
                "pttGatePin", pttGateEnabled ? currentPttPin.getPin() : null,
                "pttGate", (!pttGateEnabled || this.pttGateOpen) ? "open" : "closed",
                "dcsGateEnabled", dcsGateEnabled,
                "dcsGateCode", (dcsGateEnabled && configuredDcsCode != null) ? formatDcsCode(configuredDcsCode) : null,
                "dcs", currentDcsLabel,
                "dcsPolarity", currentDcsPolarity,
                "dcsGate", dcsGateOpen ? "open" : "closed",
                "dcsConfidence", dcsStatusConfidence,
                "ctcssGateEnabled", ctcssGateEnabled,
                "ctcssGateTone", (ctcssGateEnabled && configuredCtcssTone != null) ? formatCtcssTone(configuredCtcssTone) : null,
                "ctcss", currentCtcssLabel,
                "ctcssGate", ctcssGateOpen ? "open" : "closed",
                "rmsGateEnabled", rmsGateEnabled,
                "rmsGate", rmsGateOpen ? "open" : "closed",
                "rmsDb", Math.round(rmsDb * 10.0) / 10.0,
                "outputDb", Math.round(outputDb * 10.0) / 10.0,
                "gate", gateOpen ? "open" : "closed",
                "gateReason", gateReasonValue,
                "gateSeconds", gateSecondsValue,
                "audioDetected", audioDetected,
                "audioDetectedSeconds", audioDetectedSecondsValue,
                "audioReason", audioReasonValue,
                "inputBytesPerSecond", inputBytesPerSecond,
                "inputBufferSizeBytes", inputBufferSizeBytes,
                "silenceThresholdDb", Math.round(this.rmsGate.getThresholdDb() * 10.0) / 10.0,
                "gainDb", Math.round(this.outputGainDb * 10.0) / 10.0,
                "autoGain", this.autoGainEnabled,
                "autoGainDb", this.autoGainEnabled ? Math.round(this.smoothedAutoGainDb * 10.0) / 10.0 : 0.0,
                "voiceFilter", this.voiceFilterEnabled,
                "deemphasis", this.deemphasisEnabled,
                "deemphasisTau", Math.round(this.deemphasisTau * 1.0e6 * 1000.0) / 1000.0,
                "pipeOutputs", buildPipeOutputsStatus());
        return nowNanos + TimeUnit.MILLISECONDS.toNanos(250L);
    }

    private static String formatDurationSeconds(long sinceNanos, long nowNanos) {
        double seconds = Math.max(0L, nowNanos - sinceNanos) / 1_000_000_000.0;
        return String.format(Locale.US, "%.3f", seconds);
    }

    private void publishEvent(String event) {
        ApiWebSocketServer currentApiWebSocketServer = this.apiWebSocketServer;
        if (currentApiWebSocketServer == null) {
            return;
        }
        currentApiWebSocketServer.publishEvent(event,
                withEventMetadata(currentApiWebSocketServer, new Object[0]));
    }

    private void publishEvent(String event, String... keyValuePairs) {
        ApiWebSocketServer currentApiWebSocketServer = this.apiWebSocketServer;
        if (currentApiWebSocketServer == null) {
            return;
        }
        Object[] objectPairs = new Object[(keyValuePairs == null) ? 0 : keyValuePairs.length];
        if (keyValuePairs != null) {
            for (int i = 0; i < keyValuePairs.length; i++) {
                objectPairs[i] = keyValuePairs[i];
            }
        }
        currentApiWebSocketServer.publishEvent(event,
                withEventMetadata(currentApiWebSocketServer, objectPairs));
    }

    private void publishEvent(String event, Object... keyValuePairs) {
        ApiWebSocketServer currentApiWebSocketServer = this.apiWebSocketServer;
        if (currentApiWebSocketServer == null) {
            return;
        }
        currentApiWebSocketServer.publishEvent(event,
                withEventMetadata(currentApiWebSocketServer, keyValuePairs));
    }

    private BacklogTrimResult trimSilenceFromBacklog(ArrayDeque<byte[]> backlog,
                                                     long bufferedBytes,
                                                     long targetBytes,
                                                     AudioFormat processingFormat) {
        if (backlog.isEmpty() || bufferedBytes <= targetBytes) {
            return BacklogTrimResult.empty(bufferedBytes);
        }

        ArrayDeque<byte[]> kept = new ArrayDeque<>(backlog.size());
        long trimmedBytes = 0L;
        int trimmedChunks = 0;
        for (byte[] chunkBytes : backlog) {
            if (chunkBytes == null || chunkBytes.length == 0) {
                continue;
            }

            boolean shouldDrop = bufferedBytes > targetBytes && isSilentChunk(chunkBytes, processingFormat);
            if (shouldDrop) {
                trimmedBytes += chunkBytes.length;
                trimmedChunks++;
                bufferedBytes -= chunkBytes.length;
            } else {
                kept.addLast(chunkBytes);
            }
        }

        backlog.clear();
        backlog.addAll(kept);
        return new BacklogTrimResult(bufferedBytes, trimmedBytes, trimmedChunks);
    }

    private BacklogTrimResult trimOldestFromBacklog(ArrayDeque<byte[]> backlog,
                                                    long bufferedBytes,
                                                    long targetBytes) {
        if (backlog.isEmpty() || bufferedBytes <= targetBytes) {
            return BacklogTrimResult.empty(bufferedBytes);
        }

        long trimmedBytes = 0L;
        int trimmedChunks = 0;
        while (bufferedBytes > targetBytes && !backlog.isEmpty()) {
            byte[] oldest = backlog.pollFirst();
            if (oldest != null && oldest.length > 0) {
                trimmedBytes += oldest.length;
                trimmedChunks++;
                bufferedBytes -= oldest.length;
            }
        }
        return new BacklogTrimResult(bufferedBytes, trimmedBytes, trimmedChunks);
    }

    private boolean isSilentChunk(byte[] chunkBytes, AudioFormat processingFormat) {
        if (chunkBytes == null || chunkBytes.length == 0) {
            return true;
        }
        RmsGate.Result result = this.rmsGate.evaluate(chunkBytes, chunkBytes.length, processingFormat);
        if (this.rmsGate.isEnabled()) {
            return !result.isOpen();
        }
        // With the gate disabled, backlog catch-up may still drop digital silence (below 1 LSB of 16-bit audio).
        return result.getRmsDb() < DIGITAL_SILENCE_DB;
    }

    private static long bytesToMillis(long bytes, float frameRate, int frameSize) {
        if (bytes <= 0L || frameRate <= 0.0f || frameSize <= 0) {
            return 0L;
        }
        double frames = bytes / (double) frameSize;
        return Math.max(0L, Math.round((frames / frameRate) * 1000.0));
    }

    private static Object[] withEventMetadata(ApiWebSocketServer apiServer, Object[] keyValuePairs) {
        Object[] basePairs = (keyValuePairs == null) ? new Object[0] : keyValuePairs;
        boolean hasPid = false;
        boolean hasApiPort = false;
        boolean hasTimestamp = false;
        for (int i = 0; i + 1 < basePairs.length; i += 2) {
            Object keyObject = basePairs[i];
            if (keyObject == null) {
                continue;
            }
            String key = keyObject.toString();
            if ("pid".equals(key)) {
                hasPid = true;
            } else if ("apiPort".equals(key)) {
                hasApiPort = true;
            } else if ("timestamp".equals(key)) {
                hasTimestamp = true;
            }
        }

        int extraFields = (hasPid ? 0 : 2) + (hasApiPort ? 0 : 2) + (hasTimestamp ? 0 : 2);
        if (extraFields == 0) {
            return basePairs;
        }

        Object[] mergedPairs = Arrays.copyOf(basePairs, basePairs.length + extraFields);
        int writeIndex = basePairs.length;
        if (!hasPid) {
            mergedPairs[writeIndex++] = "pid";
            mergedPairs[writeIndex++] = ProcessHandle.current().pid();
        }
        if (!hasApiPort) {
            mergedPairs[writeIndex++] = "apiPort";
            mergedPairs[writeIndex++] = apiServer.getAddress().getPort();
        }
        if (!hasTimestamp) {
            mergedPairs[writeIndex++] = "timestamp";
            mergedPairs[writeIndex++] = System.currentTimeMillis();
        }
        return mergedPairs;
    }

    private static final class BacklogTrimResult {
        final long bufferedBytes;
        final long trimmedBytes;
        final int trimmedChunks;

        private BacklogTrimResult(long bufferedBytes, long trimmedBytes, int trimmedChunks) {
            this.bufferedBytes = bufferedBytes;
            this.trimmedBytes = trimmedBytes;
            this.trimmedChunks = trimmedChunks;
        }

        static BacklogTrimResult empty(long bufferedBytes) {
            return new BacklogTrimResult(bufferedBytes, 0L, 0);
        }
    }

    private void updateStreamLabel(HttpURLConnection conn) {
        if (this.streamNameOverride != null) {
            setStreamTitle(normalizeStreamTitle(this.streamNameOverride));
            return;
        }
        String headerName = firstNonBlank(
                conn.getHeaderField("icy-name"),
                conn.getHeaderField("x-audiocast-name"),
                conn.getHeaderField("ice-name"),
                streamUrl.getPath());
        setStreamTitle(normalizeStreamTitle(headerName));
    }

    private void updateStreamLabel(String remoteStreamName) {
        if (this.streamNameOverride == null && !remoteStreamName.equals(this.streamTitle)) {
            setStreamTitle(remoteStreamName);
        }
    }

    private void setStreamTitle(String title) {
        this.streamTitle = title;
        this.streamLabel = sanitizeStreamName(title);
        Consumer<String> listener = this.streamNameListener;
        if (listener != null) {
            listener.accept(title);
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.trim().isEmpty()) {
                return value.trim();
            }
        }
        return "stream";
    }

    private static String sanitizeStreamName(String value) {
        String candidate = normalizeStreamTitle(value);
        int slashIndex = candidate.lastIndexOf('/');
        if (slashIndex >= 0 && slashIndex < candidate.length() - 1) {
            candidate = candidate.substring(slashIndex + 1);
        }
        candidate = candidate.replaceAll("[^A-Za-z0-9._-]+", "_");
        candidate = candidate.replaceAll("_+", "_");
        candidate = candidate.replaceAll("^_+|_+$", "");
        if (candidate.isEmpty()) {
            return "stream";
        }
        return candidate;
    }

    private static String normalizeStreamTitle(String value) {
        String candidate = firstNonBlank(value);
        int slashIndex = candidate.lastIndexOf('/');
        if (slashIndex >= 0 && slashIndex < candidate.length() - 1) {
            candidate = candidate.substring(slashIndex + 1);
        }
        candidate = candidate.replaceAll("\\.[A-Za-z0-9]{1,5}$", "").trim();
        if (candidate.isEmpty()) {
            return "stream";
        }
        return candidate;
    }

    private static String valueOrUnknown(String value) {
        return (value == null || value.trim().isEmpty()) ? "unknown" : value.trim();
    }

    private void log(String tag, String color, String message) {
        String prefix = "[" + LocalTime.now().atDate(LocalDate.now()).format(LOG_TIME_FMT) + "] [" + tag + "] ";
        PrintStream output = this.stdoutEnabled ? System.err : System.out;
        if (supportsAnsi()) {
            output.println(color + prefix + ANSI_RESET + message);
        } else {
            output.println(prefix + message);
        }
    }

    private void logError(String message) {
        String prefix = "[" + LocalTime.now().atDate(LocalDate.now()).format(LOG_TIME_FMT) + "] [ERROR] ";
        if (supportsAnsi()) {
            System.err.println(ANSI_RED + prefix + ANSI_RESET + message);
        } else {
            System.err.println(prefix + message);
        }
    }

    private static boolean supportsAnsi() {
        return System.console() != null;
    }

    private static String formatAudioEncoding(AudioFormat format) {
        if (format == null) {
            return "unknown";
        }
        String signedness = format.getEncoding() == AudioFormat.Encoding.PCM_UNSIGNED ? "u" : "s";
        int bitDepth = format.getSampleSizeInBits();
        String endianness = format.isBigEndian() ? "be" : "le";
        return signedness + bitDepth + endianness;
    }

    private static String buildSourceString(boolean stdinMode, AudioFormat format, URL streamUrl) {
        if (stdinMode) {
            if (format == null) {
                return "stdin";
            }
            int sampleRate = (int) format.getSampleRate();
            int channels = format.getChannels();
            String encoding = formatAudioEncoding(format);
            return "stdin:" + sampleRate + "," + encoding + "," + channels;
        }
        return (streamUrl != null) ? streamUrl.toString() : "unknown";
    }

    public static final class PipeOutputTarget {
        private final String command;
        private final String name;
        private final boolean rawMode;
        private final AudioFormat rawFormat;
        private final boolean padMode;
        private final long padDelayMillis;
        private final boolean followsRadioPipeRate;
        // Initial state when configuring; on the recorder's own copy it is the live, runtime-toggled state.
        private volatile boolean enabled;

        private PipeOutputTarget(String command,
                                 String name,
                                 boolean enabled,
                                 boolean rawMode,
                                 AudioFormat rawFormat,
                                 boolean padMode,
                                 long padDelayMillis,
                                 boolean followsRadioPipeRate) {
            this.command = command;
            this.name = isBlank(name) ? null : name.trim();
            this.enabled = enabled;
            this.rawMode = rawMode;
            this.rawFormat = rawFormat;
            this.padMode = rawMode && padMode;
            this.padDelayMillis = Math.max(0L, padDelayMillis);
            this.followsRadioPipeRate = rawMode && followsRadioPipeRate;
        }

        public static PipeOutputTarget wav(String command) {
            return new PipeOutputTarget(command, null, true, false, null, false, 0L, false);
        }

        public static PipeOutputTarget raw(String command,
                                           AudioFormat rawFormat,
                                           boolean padMode,
                                           long padDelayMillis) {
            if (rawFormat == null) {
                throw new IllegalArgumentException("pipe raw mode requires a format");
            }
            return new PipeOutputTarget(command, null, true, true, rawFormat, padMode, padDelayMillis, false);
        }

        /** Returns a copy with a display name (blank clears it, falling back to the command). */
        public PipeOutputTarget withName(String displayName) {
            return new PipeOutputTarget(command, displayName, enabled, rawMode, rawFormat, padMode, padDelayMillis,
                    followsRadioPipeRate);
        }

        /** Returns a copy that starts enabled or disabled. */
        public PipeOutputTarget withEnabled(boolean startEnabled) {
            return new PipeOutputTarget(command, name, startEnabled, rawMode, rawFormat, padMode, padDelayMillis,
                    followsRadioPipeRate);
        }

        /** Returns a copy that, in raw mode, uses the sample rate of a radio-pipe source over its configured one. */
        public PipeOutputTarget withRadioPipeRate(boolean follow) {
            return new PipeOutputTarget(command, name, enabled, rawMode, rawFormat, padMode, padDelayMillis, follow);
        }

        public String getCommand() {
            return command;
        }

        /** Configured display name, or {@code null} when none was given. */
        public String getName() {
            return name;
        }

        public boolean isEnabled() {
            return enabled;
        }

        private String describe() {
            return (name == null) ? command : "\"" + name + "\" (" + command + ")";
        }

        private PipeOutputTarget normalized() {
            String normalizedCommand = (command == null) ? "" : command.trim();
            if (rawMode && rawFormat == null) {
                throw new IllegalArgumentException("pipe raw mode requires a format");
            }
            return new PipeOutputTarget(normalizedCommand, name, enabled, rawMode, rawFormat, padMode, padDelayMillis,
                    followsRadioPipeRate);
        }
    }

    private static final class PipeOutputSession {
        private final PipeOutputTarget target;
        private Process process;
        private OutputStream stdin;
        private boolean broken;
        private boolean rawConversionWarned;
        private long nextRestartAttemptAtMillis;
        private final ArrayDeque<byte[]> rawPadBuffer;
        // Enabled state as applied by the processing loop; lags target.enabled until the next sync.
        private boolean active;

        private PipeOutputSession(PipeOutputTarget target) {
            this.target = target;
            this.process = null;
            this.stdin = null;
            this.broken = false;
            this.rawConversionWarned = false;
            this.nextRestartAttemptAtMillis = 0L;
            this.rawPadBuffer = new ArrayDeque<>();
            this.active = false;
        }
    }

    private static final class DeviceOutputSession {
        private final DeviceSink sink;
        private final AudioFormat format;

        private DeviceOutputSession(DeviceSink sink, AudioFormat format) {
            this.sink = sink;
            this.format = format;
        }
    }

    private interface DeviceSink {
        void write(byte[] data, int length) throws Exception;

        /** Plays out what was written, then releases the device. */
        void close();
    }

    private static final class LineSink implements DeviceSink {
        private final SourceDataLine line;

        private LineSink(SourceDataLine line) {
            this.line = line;
        }

        @Override
        public void write(byte[] data, int length) {
            this.line.write(data, 0, length);
        }

        @Override
        public void close() {
            try {
                this.line.drain();
            } catch (Exception ignored) {
                // Best effort during shutdown.
            }
            try {
                this.line.stop();
            } catch (Exception ignored) {
                // Best effort during shutdown.
            }
            try {
                this.line.close();
            } catch (Exception ignored) {
                // Best effort during shutdown.
            }
        }
    }

    /** Streams raw PCM to aplay, looking the device up again and restarting aplay if it exits. */
    private final class AlsaPlaybackSink implements DeviceSink {
        private final String selector;
        private final AudioFormat format;
        private Process process;
        private long nextOpenAtMillis;

        private AlsaPlaybackSink(String selector, AudioFormat format) throws IOException {
            this.selector = selector;
            this.format = format;
            open();
        }

        private void open() throws IOException {
            AlsaDevice device = AlsaDevice.resolve(AlsaDevice.Direction.PLAYBACK, this.selector);
            try {
                this.process = device.open(this.format);
            } catch (InterruptedException interruptedException) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("interrupted while opening output device");
            }
            startAlsaLogger("DEV", this.process);
            log("DEV", ANSI_CYAN,
                    "playing on " + device + " at " + describeAudioFormat(this.format) + " using aplay");
        }

        @Override
        public void write(byte[] data, int length) {
            if (this.process == null) {
                if (System.currentTimeMillis() < this.nextOpenAtMillis) {
                    return;
                }
                try {
                    open();
                } catch (IOException openException) {
                    retryLater(openException.getMessage());
                    return;
                }
            }
            try {
                OutputStream stdin = this.process.getOutputStream();
                stdin.write(data, 0, length);
                stdin.flush();
            } catch (IOException writeException) {
                this.process.destroy();
                this.process = null;
                retryLater("aplay stopped (" + writeException.getMessage() + ")");
            }
        }

        private void retryLater(String problem) {
            this.nextOpenAtMillis = System.currentTimeMillis() + INPUT_DEVICE_RETRY_MAX_MILLIS;
            log("DEV", ANSI_YELLOW, "output device unavailable: " + problem + "; retrying in "
                    + INPUT_DEVICE_RETRY_MAX_MILLIS + " ms.");
        }

        @Override
        public void close() {
            if (this.process == null) {
                return;
            }
            try {
                this.process.getOutputStream().close();
            } catch (IOException ignored) {
                // Best effort during shutdown.
            }
            try {
                if (!this.process.waitFor(1500L, TimeUnit.MILLISECONDS)) {
                    this.process.destroy();
                }
            } catch (InterruptedException interruptedException) {
                Thread.currentThread().interrupt();
                this.process.destroy();
            }
        }
    }
}
