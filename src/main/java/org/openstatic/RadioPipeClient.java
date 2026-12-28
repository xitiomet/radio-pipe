package org.openstatic;

import org.java_websocket.client.WebSocketClient;
import org.java_websocket.drafts.Draft_6455;
import org.java_websocket.handshake.ServerHandshake;
import org.json.JSONException;
import org.json.JSONObject;

import javax.sound.sampled.AudioFormat;
import java.io.IOException;
import java.io.InputStream;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Tunes in to the output stage of another radio-pipe instance through its websocket API
 * ({@link ApiWebSocketServer}) and exposes the received PCM as an {@link InputStream}.
 *
 * <p>Audio is requested only after the first {@code status} event, so the remote stream name is
 * always known before the first sample is delivered.
 */
final class RadioPipeClient extends WebSocketClient {

    private static final int CONNECT_TIMEOUT_MILLIS = 10000;
    private static final int CONNECTION_LOST_TIMEOUT_SECONDS = 10;
    private static final long FORMAT_POLL_MILLIS = 250L;
    private static final byte[] END_OF_STREAM = new byte[0];

    private final Consumer<String> streamNameListener;
    private final CompletableFuture<AudioFormat> format = new CompletableFuture<>();
    private final BlockingQueue<byte[]> audioQueue = new LinkedBlockingQueue<>();
    private final InputStream audioStream = new AudioQueueInputStream();
    private volatile IOException failure;
    // Only touched from the websocket read thread.
    private boolean listenRequested;
    private boolean audioEnded;

    RadioPipeClient(URI uri, Consumer<String> streamNameListener) {
        super(uri, new Draft_6455(), Map.of("User-Agent", "radio-pipe/" + BuildInfo.VERSION), CONNECT_TIMEOUT_MILLIS);
        this.streamNameListener = streamNameListener;
        setDaemon(true);
        setConnectionLostTimeout(CONNECTION_LOST_TIMEOUT_SECONDS);
    }

    /** True when an HTTP {@code Server} header identifies a radio-pipe web server. */
    static boolean isRadioPipeServer(String serverHeader) {
        return serverHeader != null
                && serverHeader.trim().equalsIgnoreCase(ApiWebSocketServer.SERVER_NAME);
    }

    static boolean isWebSocketUrl(String url) {
        return url.regionMatches(true, 0, "ws://", 0, 5) || url.regionMatches(true, 0, "wss://", 0, 6);
    }

    /** Converts {@code ws(s)://} to the equivalent {@code http(s)://} URL, since {@link URL} has no ws handler. */
    static URL toHttpUrl(String webSocketUrl) throws MalformedURLException {
        return new URL("http" + webSocketUrl.substring(2));
    }

    static URI toWebSocketUri(URL url) throws URISyntaxException {
        String scheme = "https".equalsIgnoreCase(url.getProtocol()) ? "wss" : "ws";
        String file = url.getFile();
        return new URI(scheme + "://" + url.getAuthority() + (file.startsWith("/") ? "" : "/") + file);
    }

    void open() throws IOException, InterruptedException {
        if (connectBlocking(CONNECT_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {
            return;
        }
        IOException cause = this.failure;
        throw (cause != null) ? cause : new IOException("Timed out opening websocket " + getURI());
    }

    /**
     * Waits for the remote to start sending audio, which may take indefinitely if its own input is down.
     *
     * @return the format of {@link #audioStream()}, or {@code null} if {@code keepWaiting} turned false
     */
    AudioFormat awaitFormat(BooleanSupplier keepWaiting) throws IOException, InterruptedException {
        while (keepWaiting.getAsBoolean()) {
            try {
                return this.format.get(FORMAT_POLL_MILLIS, TimeUnit.MILLISECONDS);
            } catch (TimeoutException stillWaiting) {
                // Check keepWaiting again.
            } catch (ExecutionException executionException) {
                throw new IOException(executionException.getCause().getMessage(), executionException.getCause());
            }
        }
        return null;
    }

    /** PCM in the format from {@link #awaitFormat}; ends cleanly if the remote changes its audio format. */
    InputStream audioStream() {
        return this.audioStream;
    }

    @Override
    public void onOpen(ServerHandshake handshake) {
    }

    @Override
    public void onMessage(String message) {
        JSONObject payload;
        try {
            payload = new JSONObject(message);
        } catch (JSONException jsonException) {
            return;
        }
        String event = payload.optString("event");
        if ("status".equals(event)) {
            String streamName = payload.optString("streamName").trim();
            if (!streamName.isEmpty()) {
                this.streamNameListener.accept(streamName);
            }
            if (!this.listenRequested) {
                this.listenRequested = true;
                send(new JSONObject()
                        .put("command", "listen")
                        .put("value", true)
                        .put("tap", ApiWebSocketServer.AudioTap.OUTPUT.id())
                        .put("fullRate", true)
                        .toString());
            }
        } else if ("commandResponse".equals(event) && "listen".equals(payload.optString("command"))
                && payload.has("error")) {
            fail("radio-pipe host refused to send audio: " + payload.optString("error"), null);
            close();
        }
    }

    @Override
    public void onMessage(ByteBuffer message) {
        if (this.audioEnded) {
            return;
        }
        ByteBuffer frame = message.slice().order(ByteOrder.LITTLE_ENDIAN);
        if (frame.remaining() <= AudioMonitorEncoder.HEADER_BYTES
                || frame.get() != AudioMonitorEncoder.FRAME_TYPE_AUDIO
                || frame.get() != ApiWebSocketServer.AudioTap.OUTPUT.wireId()) {
            return;
        }
        int channels = frame.getShort() & 0xFFFF;
        int sampleRate = frame.getInt();
        if (channels == 0 || sampleRate <= 0) {
            return;
        }

        AudioFormat frameFormat = new AudioFormat(sampleRate, 16, channels, true, false);
        this.format.complete(frameFormat);
        if (!frameFormat.matches(this.format.getNow(frameFormat))) {
            // The recorder is configured for one format per connection, so make it reconnect.
            endAudio();
            close();
            return;
        }
        byte[] samples = new byte[frame.remaining() - (frame.remaining() % frameFormat.getFrameSize())];
        if (samples.length > 0) {
            frame.get(samples);
            this.audioQueue.add(samples);
        }
    }

    @Override
    public void onClose(int code, String reason, boolean remote) {
        String detail = (reason == null || reason.isEmpty()) ? "code " + code : "code " + code + ", " + reason;
        fail("radio-pipe connection closed (" + detail + ")", null);
    }

    @Override
    public void onError(Exception exception) {
        String detail = (exception.getMessage() == null) ? exception.toString() : exception.getMessage();
        fail("radio-pipe connection failed: " + detail, exception);
    }

    private void fail(String message, Exception cause) {
        if (!this.audioEnded) {
            this.failure = new IOException(message, cause);
            this.format.completeExceptionally(this.failure);
            endAudio();
        }
    }

    private void endAudio() {
        this.audioEnded = true;
        this.audioQueue.add(END_OF_STREAM);
    }

    private final class AudioQueueInputStream extends InputStream {

        private byte[] current = END_OF_STREAM;
        private int position;
        private boolean finished;

        @Override
        public int read() throws IOException {
            byte[] single = new byte[1];
            return (read(single, 0, 1) < 0) ? -1 : (single[0] & 0xFF);
        }

        /** Returns whatever is available rather than filling {@code buffer}, to avoid adding latency. */
        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            if (!this.finished && this.position >= this.current.length) {
                try {
                    this.current = audioQueue.take();
                } catch (InterruptedException interruptedException) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while waiting for audio", interruptedException);
                }
                this.position = 0;
                this.finished = (this.current == END_OF_STREAM);
            }
            if (this.finished) {
                if (failure != null) {
                    throw failure;
                }
                return -1;
            }
            int count = Math.min(length, this.current.length - this.position);
            System.arraycopy(this.current, this.position, buffer, offset, count);
            this.position += count;
            return count;
        }

        @Override
        public void close() {
            audioQueue.add(END_OF_STREAM);
        }
    }
}
