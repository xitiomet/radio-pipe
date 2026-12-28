package org.openstatic;

import org.java_websocket.WebSocket;
import org.java_websocket.WebSocketImpl;
import org.java_websocket.drafts.Draft;
import org.java_websocket.drafts.Draft_6455;
import org.java_websocket.enums.HandshakeState;
import org.java_websocket.framing.CloseFrame;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.handshake.HandshakeBuilder;
import org.java_websocket.handshake.Handshakedata;
import org.java_websocket.handshake.ServerHandshake;
import org.java_websocket.handshake.ServerHandshakeBuilder;
import org.java_websocket.server.WebSocketServer;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import javax.sound.sampled.AudioFormat;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Array;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class ApiWebSocketServer extends WebSocketServer {

    /** Value of the HTTP {@code Server} header; {@link RadioPipeClient} uses it to recognise other instances. */
    static final String SERVER_NAME = "radio-pipe";
    private static final String WEB_ROOT = "/www";
    // Frames queued per client before audio is dropped for that client (~0.5 s at 20 ms chunks).
    private static final int MAX_QUEUED_AUDIO_FRAMES = 25;

    /** Point in the processing chain that a listening client receives audio from. */
    public enum AudioTap {
        /** Raw decoded input before gates, filters and gain. */
        INPUT("input", 0),
        /** Post-gate audio after filters and gain (what gets recorded); silence while the gate is closed. */
        OUTPUT("output", 1);

        private final String id;
        private final int wireId;

        AudioTap(String id, int wireId) {
            this.id = id;
            this.wireId = wireId;
        }

        public String id() {
            return this.id;
        }

        int wireId() {
            return this.wireId;
        }

        static AudioTap fromId(String id) {
            for (AudioTap tap : values()) {
                if (tap.id.equals(id)) {
                    return tap;
                }
            }
            return null;
        }
    }

    private static final class AudioSubscription {
        private final AudioTap tap;
        private final boolean fullRate;

        AudioSubscription(AudioTap tap, boolean fullRate) {
            this.tap = tap;
            this.fullRate = fullRate;
        }
    }

    private final Map<WebSocket, AudioSubscription> audioListeners = new ConcurrentHashMap<>();
    // Indexed by AudioTap.ordinal()
    private final AudioMonitorEncoder[] audioEncoders = {
            new AudioMonitorEncoder(AudioTap.INPUT.wireId, false),
            new AudioMonitorEncoder(AudioTap.OUTPUT.wireId, false)
    };
    private final AudioMonitorEncoder[] fullRateAudioEncoders = {
            new AudioMonitorEncoder(AudioTap.INPUT.wireId, true),
            new AudioMonitorEncoder(AudioTap.OUTPUT.wireId, true)
    };

    @FunctionalInterface
    public interface CommandHandler {
        /**
         * Handle a command received from a websocket client.
         *
         * @param command the value of the "command" field
         * @param payload the full parsed JSON payload (never null)
         */
        void handle(String command, JSONObject payload);
    }

    private volatile CommandHandler commandHandler;
    private volatile Runnable startListener;

    public ApiWebSocketServer(InetSocketAddress bindAddress) {
        // Draft_6455 handles WebSocket upgrades; StaticHttpDraft picks up plain HTTP GETs.
        super(bindAddress, List.of(new Draft_6455(), new StaticHttpDraft()));
        setReuseAddr(true);
    }

    public void setCommandHandler(CommandHandler commandHandler) {
        this.commandHandler = commandHandler;
    }

    /** Sets a callback for when the server is bound and accepting connections; set it before {@link #start()}. */
    public void setStartListener(Runnable startListener) {
        this.startListener = startListener;
    }

    @Override
    public void onOpen(WebSocket connection, ClientHandshake handshake) {
        if (isHttpConnection(connection) && connection instanceof WebSocketImpl) {
            // The HTTP response was already queued during the handshake; close once it is flushed.
            ((WebSocketImpl) connection).flushAndClose(CloseFrame.NORMAL, "http response sent", false);
        }
    }

    private static boolean isHttpConnection(WebSocket connection) {
        return connection != null && connection.getDraft() instanceof StaticHttpDraft;
    }

    private Collection<WebSocket> apiClients() {
        Collection<WebSocket> all = getConnections();
        List<WebSocket> clients = new ArrayList<>(all.size());
        for (WebSocket connection : all) {
            if (!isHttpConnection(connection)) {
                clients.add(connection);
            }
        }
        return clients;
    }

    @Override
    public void broadcast(String text) {
        broadcast(text, apiClients());
    }

    @Override
    public void onClose(WebSocket connection, int code, String reason, boolean remote) {
        if (connection != null) {
            audioListeners.remove(connection);
        }
    }

    /**
     * Sends a chunk of audio to every client listening on {@code tap}. Must be called from the
     * single audio processing thread.
     *
     * @param data PCM frames in {@code format}, or {@code null} for {@code length} bytes of silence
     */
    public void publishAudio(AudioTap tap, byte[] data, int length, AudioFormat format) {
        if (tap == null || audioListeners.isEmpty()) {
            return;
        }
        publishAudio(tap, false, audioEncoders[tap.ordinal()], data, length, format);
        publishAudio(tap, true, fullRateAudioEncoders[tap.ordinal()], data, length, format);
    }

    private void publishAudio(AudioTap tap, boolean fullRate, AudioMonitorEncoder encoder,
                              byte[] data, int length, AudioFormat format) {
        List<WebSocket> targets = null;
        for (Map.Entry<WebSocket, AudioSubscription> entry : audioListeners.entrySet()) {
            AudioSubscription subscription = entry.getValue();
            if (subscription.tap != tap || subscription.fullRate != fullRate) {
                continue;
            }
            WebSocket connection = entry.getKey();
            if (!connection.isOpen() || isAudioBacklogged(connection)) {
                continue;
            }
            if (targets == null) {
                targets = new ArrayList<>();
            }
            targets.add(connection);
        }
        if (targets == null) {
            return;
        }
        byte[] frame = encoder.encode(data, length, format);
        if (frame != null) {
            broadcast(frame, targets);
        }
    }

    private static boolean isAudioBacklogged(WebSocket connection) {
        return connection instanceof WebSocketImpl
                && ((WebSocketImpl) connection).outQueue.size() > MAX_QUEUED_AUDIO_FRAMES;
    }

    private void handleListenCommand(WebSocket connection, JSONObject payload) {
        JSONObject response = new JSONObject();
        response.put("event", "commandResponse");
        response.put("command", "listen");
        Object value = payload.opt("value");
        String tapId = payload.optString("tap", AudioTap.OUTPUT.id()).trim().toLowerCase(Locale.ROOT);
        AudioTap tap = AudioTap.fromId(tapId);
        Object fullRate = payload.opt("fullRate");
        if (fullRate == null) {
            fullRate = Boolean.FALSE;
        }
        if (!(value instanceof Boolean)) {
            response.put("error", "listen requires a boolean \"value\" field");
        } else if (tap == null) {
            response.put("error", "tap must be \"input\" or \"output\"");
        } else if (!(fullRate instanceof Boolean)) {
            response.put("error", "fullRate must be a boolean");
        } else if ((Boolean) value) {
            audioListeners.put(connection, new AudioSubscription(tap, (Boolean) fullRate));
            response.put("value", true);
            response.put("tap", tap.id());
            response.put("fullRate", fullRate);
        } else {
            audioListeners.remove(connection);
            response.put("value", false);
        }
        response.put("pid", ProcessHandle.current().pid());
        response.put("apiPort", getAddress().getPort());
        response.put("timestamp", System.currentTimeMillis());
        if (connection.isOpen()) {
            connection.send(response.toString());
        }
    }

    @Override
    public void onMessage(WebSocket connection, String message) {
        if (message == null) {
            return;
        }

        JSONObject payload;
        try {
            payload = new JSONObject(message);
        } catch (JSONException jsonException) {
            return;
        }

        String command = payload.optString("command", null);
        if (command == null || command.isEmpty()) {
            return;
        }

        // Audio subscriptions are per-connection, so they are handled here rather than by the recorder.
        if ("listen".equals(command)) {
            handleListenCommand(connection, payload);
            return;
        }

        CommandHandler handler = this.commandHandler;
        if (handler != null) {
            try {
                handler.handle(command, payload);
            } catch (Exception handlerException) {
                System.err.println("websocket command handler error: " + handlerException.getMessage());
            }
        }
    }

    @Override
    public void onError(WebSocket connection, Exception exception) {
        if (exception != null) {
            String message = exception.getMessage();
            if (message == null) {
                message = exception.getClass().getSimpleName();
            }
            System.err.println("websocket api error: " + message);
        }
    }

    @Override
    public void onStart() {
        Runnable listener = this.startListener;
        if (listener != null) {
            listener.run();
        }
    }

    public void publishEvent(String event) {
        publishEvent(event, new String[0]);
    }

    public void publishEvent(String event, String... keyValuePairs) {
        if (event == null || event.trim().isEmpty()) {
            return;
        }

        if (keyValuePairs == null) {
            keyValuePairs = new String[0];
        }

        if ((keyValuePairs.length % 2) != 0) {
            throw new IllegalArgumentException("event key/value pairs must be even");
        }

        StringBuilder json = new StringBuilder();
        json.append("{\"event\":\"").append(escapeJson(event)).append("\"");
        for (int i = 0; i < keyValuePairs.length; i += 2) {
            String key = keyValuePairs[i];
            String value = keyValuePairs[i + 1];
            if (key == null || key.trim().isEmpty()) {
                continue;
            }
            json.append(",\"").append(escapeJson(key)).append("\":\"")
                    .append(escapeJson(value == null ? "" : value))
                    .append("\"");
        }
        json.append("}");

        broadcast(json.toString());
    }

    public void publishEvent(String event, Object... keyValuePairs) {
        if (event == null || event.trim().isEmpty()) {
            return;
        }

        if (keyValuePairs == null) {
            keyValuePairs = new Object[0];
        }

        if ((keyValuePairs.length % 2) != 0) {
            throw new IllegalArgumentException("event key/value pairs must be even");
        }

        StringBuilder json = new StringBuilder();
        json.append("{\"event\":\"").append(escapeJson(event)).append("\"");
        for (int i = 0; i < keyValuePairs.length; i += 2) {
            Object keyObj = keyValuePairs[i];
            Object valueObj = keyValuePairs[i + 1];
            if (keyObj == null) {
                continue;
            }
            String key = keyObj.toString();
            if (key.trim().isEmpty()) {
                continue;
            }
            json.append(",\"").append(escapeJson(key)).append("\":");
            appendJsonValue(json, valueObj);
        }
        json.append("}");

        broadcast(json.toString());
    }

    private static void appendJsonValue(StringBuilder json, Object valueObj) {
        if (valueObj == null) {
            json.append("null");
            return;
        }

        if (valueObj instanceof JSONObject || valueObj instanceof JSONArray) {
            json.append(valueObj.toString());
            return;
        }

        if (valueObj instanceof Number || valueObj instanceof Boolean) {
            json.append(valueObj);
            return;
        }

        if (valueObj instanceof Iterable<?>) {
            json.append("[");
            boolean first = true;
            for (Object item : (Iterable<?>) valueObj) {
                if (!first) {
                    json.append(",");
                }
                appendJsonValue(json, item);
                first = false;
            }
            json.append("]");
            return;
        }

        if (valueObj.getClass().isArray()) {
            json.append("[");
            int length = Array.getLength(valueObj);
            for (int i = 0; i < length; i++) {
                if (i > 0) {
                    json.append(",");
                }
                appendJsonValue(json, Array.get(valueObj, i));
            }
            json.append("]");
            return;
        }

        String value = valueObj.toString();
        json.append("\"").append(escapeJson(value)).append("\"");
    }

    public void shutdownQuietly() {
        try {
            stop(1000);
        } catch (Exception ignored) {
        }
    }

    private static String escapeJson(String value) {
        StringBuilder escaped = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            switch (ch) {
                case '"':
                    escaped.append("\\\"");
                    break;
                case '\\':
                    escaped.append("\\\\");
                    break;
                case '\b':
                    escaped.append("\\b");
                    break;
                case '\f':
                    escaped.append("\\f");
                    break;
                case '\n':
                    escaped.append("\\n");
                    break;
                case '\r':
                    escaped.append("\\r");
                    break;
                case '\t':
                    escaped.append("\\t");
                    break;
                default:
                    if (ch < 0x20) {
                        escaped.append(String.format("\\u%04x", (int) ch));
                    } else {
                        escaped.append(ch);
                    }
            }
        }
        return escaped.toString();
    }

    /**
     * Fallback draft that serves static files from the classpath {@code /www} folder for plain
     * HTTP GET requests (no {@code Upgrade: websocket} header). The connection is closed by
     * {@link #onOpen} once the response has been flushed.
     */
    private static final class StaticHttpDraft extends Draft_6455 {

        private boolean httpRequest;

        @Override
        public HandshakeState acceptHandshakeAsServer(ClientHandshake handshakedata) {
            String upgrade = handshakedata.getFieldValue("Upgrade");
            httpRequest = upgrade == null || !upgrade.toLowerCase().contains("websocket");
            return httpRequest ? HandshakeState.MATCHED : HandshakeState.NOT_MATCHED;
        }

        @Override
        public HandshakeBuilder postProcessHandshakeResponseAsServer(ClientHandshake request,
                                                                     ServerHandshakeBuilder response) {
            String path = request.getResourceDescriptor();
            if (path == null || path.isEmpty()) {
                path = "/";
            }
            int queryIndex = path.indexOf('?');
            if (queryIndex >= 0) {
                path = path.substring(0, queryIndex);
            }
            int fragmentIndex = path.indexOf('#');
            if (fragmentIndex >= 0) {
                path = path.substring(0, fragmentIndex);
            }
            if (path.endsWith("/")) {
                path = path + "index.html";
            }

            byte[] body = null;
            if ("/favicon.ico".equals(path)) {
                body = readResource("/icon.ico");
            } else if (path.startsWith("/") && !path.contains("..") && !path.contains("\\")) {
                body = readResource(WEB_ROOT + path);
            }

            if (body == null) {
                response.setHttpStatus((short) 404);
                response.setHttpStatusMessage("Not Found");
                response.put("Content-Type", "text/plain; charset=utf-8");
                body = "404 Not Found".getBytes(StandardCharsets.UTF_8);
            } else {
                response.setHttpStatus((short) 200);
                response.setHttpStatusMessage("OK");
                response.put("Content-Type", contentTypeFor(path));
            }
            response.put("Content-Length", Integer.toString(body.length));
            response.put("Cache-Control", "no-store");
            response.put("Connection", "close");
            response.put("Server", SERVER_NAME);
            response.setContent(body);
            return response;
        }

        @Override
        public List<ByteBuffer> createHandshake(Handshakedata handshakedata, boolean withcontent) {
            if (!httpRequest || !(handshakedata instanceof ServerHandshake)) {
                return super.createHandshake(handshakedata, withcontent);
            }
            ServerHandshake serverHandshake = (ServerHandshake) handshakedata;
            StringBuilder header = new StringBuilder(160);
            header.append("HTTP/1.1 ").append(serverHandshake.getHttpStatus()).append(' ')
                    .append(serverHandshake.getHttpStatusMessage()).append("\r\n");
            Iterator<String> fields = handshakedata.iterateHttpFields();
            while (fields.hasNext()) {
                String name = fields.next();
                header.append(name).append(": ").append(handshakedata.getFieldValue(name)).append("\r\n");
            }
            header.append("\r\n");
            byte[] headerBytes = header.toString().getBytes(StandardCharsets.US_ASCII);
            byte[] content = withcontent ? handshakedata.getContent() : null;
            ByteBuffer buffer = ByteBuffer.allocate(headerBytes.length + (content == null ? 0 : content.length));
            buffer.put(headerBytes);
            if (content != null) {
                buffer.put(content);
            }
            buffer.flip();
            return Collections.singletonList(buffer);
        }

        @Override
        public Draft copyInstance() {
            return new StaticHttpDraft();
        }

        private static byte[] readResource(String resourcePath) {
            try (InputStream in = ApiWebSocketServer.class.getResourceAsStream(resourcePath)) {
                return in == null ? null : in.readAllBytes();
            } catch (IOException ioException) {
                return null;
            }
        }

        private static String contentTypeFor(String path) {
            String lower = path.toLowerCase();
            if (lower.endsWith(".html") || lower.endsWith(".htm")) {
                return "text/html; charset=utf-8";
            } else if (lower.endsWith(".js")) {
                return "application/javascript; charset=utf-8";
            } else if (lower.endsWith(".css")) {
                return "text/css; charset=utf-8";
            } else if (lower.endsWith(".json")) {
                return "application/json; charset=utf-8";
            } else if (lower.endsWith(".svg")) {
                return "image/svg+xml";
            } else if (lower.endsWith(".png")) {
                return "image/png";
            } else if (lower.endsWith(".ico")) {
                return "image/x-icon";
            }
            return "application/octet-stream";
        }
    }
}