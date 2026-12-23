# Radio Pipe WebSocket API

When `--api-websocket [host:]port` (or `-w`) is provided, Radio Pipe starts an embedded WebSocket server and publishes real-time JSON event messages.

The same port also answers plain HTTP `GET` requests and serves a built-in web dashboard, so you can open `http://host:port/` in a browser to see the stream name, gate states (overall, DCS, CTCSS, RMS, and PTT when configured) and VU meters for `rmsDb` and `outputDb`. The DCS and CTCSS cards each have a picker to turn that gate off or set it to any standard code/tone (sends [`setDCSGate`](#setdcsgate) / [`setCTCSSGate`](#setctcssgate)). The dashboard also has a **Listen** control that plays the live audio in the browser (see [Live audio](#live-audio)), a **Processing** card with switches for auto gain, voice filter and de-emphasis plus sliders for gain and silence threshold (these send the [commands](#commands) below and stay in sync via `status`), and, when `--pipe-output` is used, a **Pipe outputs** card listing each pipe output by its `--pipe-output-name` (or command) with a switch to enable/disable it (sends [`setPipeOutput`](#setpipeoutput)).

## Enable

```bash
radio-pipe --stdin --api-websocket 0.0.0.0:9000
radio-pipe --stdin -w 9000              # same as 0.0.0.0:9000 (all interfaces)
radio-pipe --stdin -w 127.0.0.1:9000    # local connections only
```

- `--api-websocket` accepts `host:port` or just `port`; with only a port the server binds `0.0.0.0` (all interfaces)
- WebSocket URL format: `ws://host:port`
- Example: `ws://127.0.0.1:9000`
- Web dashboard: `http://127.0.0.1:9000/` (connects back to the WebSocket on the same host/port and path, so it also works behind a reverse proxy such as nginx at a sub-path like `/radio/` as long as the proxy forwards WebSocket upgrades; append `?ws=host:port` to point it at a different instance)

Requests that are not WebSocket upgrades are treated as HTTP: files are served from the `www/` folder bundled in the application, unknown paths return `404`, and each HTTP connection is closed after the response is sent. HTTP responses carry a `Server: radio-pipe` header, which `radio-pipe --url http://host:port` uses to recognise another instance and tune in to its [live audio](#live-audio) (`tap: "output"`, `fullRate: true`).

## Event Messages

All messages are JSON objects.

Common fields in every packet:
- `event`: event type
- `pid`: process ID of the running `radio-pipe` instance
- `apiPort`: websocket API port
- `timestamp`: Unix epoch timestamp in milliseconds when the packet is emitted

### Event Type Summary

- `pttPressed`: GPIO PTT gate opened
- `pttReleased`: GPIO PTT gate closed
- `dcsDetected`: configured DCS gate opened
- `dcsGone`: configured DCS gate closed
- `ctcssDetected`: configured CTCSS gate opened
- `ctcssGone`: configured CTCSS gate closed
- `audioDetected`: gated audio clip started
- `silenceDetected`: active clip ended due to silence
- `savedRecording`: clip file written to disk (`filename` included)
- `hookExecuted`: `--on-write` hook process started
- `hookResult`: output line and/or completion from hook process
- `status`: periodic snapshot event (every 250ms)
- `commandResponse`: reply to an incoming command sent by a client (see [Commands](#commands))

### PTT pressed / released

```json
{"event":"pttPressed","pid":12345,"apiPort":4040,"timestamp":1710938400000,"pin":17}
{"event":"pttReleased","pid":12345,"apiPort":4040,"timestamp":1710938401000,"pin":17}
```

Sent when the `--gpio-ptt-high` / `--gpio-ptt-low` gate opens or closes.

Fields:
- `pin`: BCM GPIO number

### DCS detected

```json
{"event":"dcsDetected","pid":12345,"apiPort":4040,"timestamp":1710938400001,"dcs":"073","polarity":"normal"}
```

Sent when a configured DCS gate opens.

Fields:
- `event`: always `dcsDetected`
- `dcs`: configured DCS code (octal, zero-padded)
- `polarity`: `normal`, `inverted`, or `unknown`

### DCS gone

```json
{"event":"dcsGone","pid":12345,"apiPort":4040,"timestamp":1710938401001,"dcs":"073","polarity":"normal"}
```

Sent when a configured DCS gate closes.

### CTCSS detected

```json
{"event":"ctcssDetected","pid":12345,"apiPort":4040,"timestamp":1710938400002,"ctcss":"100.0"}
```

Sent when a configured CTCSS gate opens.

### CTCSS gone

```json
{"event":"ctcssGone","pid":12345,"apiPort":4040,"timestamp":1710938401002,"ctcss":"100.0"}
```

Sent when a configured CTCSS gate closes.

### Audio detected

```json
{"event":"audioDetected","pid":12345,"apiPort":4040,"timestamp":1710938400004}
```

Sent when a new gated audio clip starts.

### Silence detected

```json
{"event":"silenceDetected","pid":12345,"apiPort":4040,"timestamp":1710938401004}
```

Sent when silence duration threshold is reached and the active clip is closed.

### Hook executed

```json
{"event":"hookExecuted","pid":12345,"apiPort":4040,"timestamp":1710938401005,"command":"/path/to/hook /path/to/file.wav"}
```

Sent when an `--on-write` hook command is launched.

Fields:
- `event`: always `hookExecuted`
- `command`: full command line that is executed

### Saved recording

```json
{"event":"savedRecording","pid":12345,"apiPort":4040,"timestamp":1710938400123,"filename":"/home/user/recordings/2026-03-20/2026-03-20_120000_dev0.wav"}
```

Sent when a clip is successfully written to disk.

Fields:
- `event`: always `savedRecording`
- `filename`: full absolute path to the saved recording file

### Hook result

```json
{"event":"hookResult","pid":12345,"apiPort":4040,"timestamp":1710938401006,"result":"exitCode=0"}
```

Sent for hook output lines and final status.

Examples:
- `{"event":"hookResult","pid":12345,"apiPort":4040,"timestamp":1710938401006,"result":"processing file..."}`
- `{"event":"hookResult","pid":12345,"apiPort":4040,"timestamp":1710938401007,"result":"exitCode=0"}`
- `{"event":"hookResult","pid":12345,"apiPort":4040,"timestamp":1710938401008,"result":"error: ..."}`

### Status (every 250ms)

```json
{"event":"status","streamName":"dev0","source":"stdin:44100,s16le,2","recordingEnabled":true,"recordingsPath":"/home/user/recordings","pid":12345,"apiPort":4040,"timestamp":1710938400123,"pttGateEnabled":false,"pttGatePin":null,"pttGate":"open","dcsGateEnabled":false,"dcsGateCode":null,"dcs":"073","dcsPolarity":"normal","dcsGate":"open","ctcssGateEnabled":true,"ctcssGateTone":"100.0","ctcss":"100.0","ctcssGate":"open","rmsGateEnabled":true,"rmsGate":"closed","rmsDb":-15.3,"outputDb":-100.0,"gate":"closed","gateReason":"silence","gateSeconds":1.002,"audioDetected":false,"audioDetectedSeconds":1.002,"audioReason":[],"inputBytesPerSecond":176400,"inputBufferSizeBytes":44100,"silenceThresholdDb":-50.0,"gainDb":0.0,"autoGain":false,"autoGainDb":0.0,"voiceFilter":false,"deemphasis":true,"deemphasisTau":75.0,"pipeOutputs":[{"index":0,"name":"Shack speaker","command":"aplay -D pulse","mode":"wav","enabled":true,"running":true},{"index":1,"name":null,"command":"ffplay -autoexit -nodisp -i -","mode":"wav","enabled":false,"running":false}]}
```

Sent every 250 milliseconds while the recorder is running.

Fields:
- `event`: always `status`
- `streamName`: stream title (from ICY headers or `--name` override)
- `source`: source URL or `stdin:RATE,ENCODING,CHANNELS` (e.g., `stdin:44100,s16le,2` or `http://icecast.example.com:8000/stream.mp3`)
- `recordingEnabled`: `true` when clip files are being written to a recordings directory, `false` in stdout-only mode without disk recording
- `recordingsPath`: absolute path to the recordings directory, or `null` if not recording to disk
- `pid`: process ID of the radio-pipe instance
- `apiPort`: WebSocket server port
- `pttGateEnabled`: `true` when a GPIO PTT gate is configured (`--gpio-ptt-high` or `--gpio-ptt-low`)
- `pttGatePin`: BCM GPIO number of the PTT pin, or `null` when there is no PTT gate
- `pttGate`: `open` or `closed` (always `open` when there is no PTT gate)
- `dcsGateEnabled`: `true` when a DCS gate is configured (`--dcs` or `setDCSGate`)
- `dcsGateCode`: configured DCS gate code (octal, e.g. `"023"`), or `null` when the DCS gate is disabled
- `dcs`: currently detected DCS code, or `null` if none is currently detected. This can be populated even when the DCS gate is disabled.
- `dcsPolarity`: currently detected DCS polarity (`normal`, `inverted`, or `unknown`), or `null` if no DCS is currently detected
- `dcsGate`: `open` or `closed`
- `ctcssGateEnabled`: `true` when a CTCSS gate is configured (`--ctcss` or `setCTCSSGate`)
- `ctcssGateTone`: configured CTCSS gate tone (e.g. `"100.0"`), or `null` when the CTCSS gate is disabled
- `ctcss`: currently detected CTCSS tone, or `null` if none is currently detected. This can be populated even when the CTCSS gate is disabled.
- `ctcssGate`: `open` or `closed`
- `rmsGateEnabled`: `false` when the RMS gate is disabled (threshold `-200`, the default when nothing needs clip boundaries and `--threshold` is not given); `rmsGate` is then always `open` while audio flows
- `rmsGate`: RMS/silence gate (`open` when audio is loud enough, `closed` when silent)
- `rmsDb`: current RMS level in decibels (dB)
- `outputDb`: RMS level after all gates and post-gate gain (`--gain` / `--auto-gain`) on passing audio; otherwise `-100.0`
- `gate`: overall gate state (open only if all gates open)
- `gateReason`: blocker for overall gate (`ptt`, `dcs`, `ctcss`, `silence`, or `none` when open); precedence is `ptt -> dcs -> ctcss -> silence`
- `gateSeconds`: seconds since the overall gate entered its current state
- `audioDetected`: `true` when current audio frames pass all gate conditions
- `audioDetectedSeconds`: seconds since `audioDetected` last changed
- `audioReason`: array of open-audio reasons. When the overall gate is open this contains `"rms"`, plus `"ptt"`, `"dcs"`, and `"ctcss"` for each of those gates that is configured; when the overall gate is closed this is an empty array
- `inputBytesPerSecond`: measured throughput of the raw input source in bytes per second, sampled before any de-jitter buffering, gating, gain, or silence padding
- `silenceThresholdDb`: current RMS silence threshold in dB (`--threshold`, or `setSilenceThreshold`); `-200.0` means the RMS gate is disabled
- `gainDb`: current fixed post-gate gain in dB (`--gain`, or `setGain`)
- `autoGain`: `true` when auto-gain is enabled
- `autoGainDb`: boost currently applied by auto-gain in dB (`0.0` when auto-gain is disabled)
- `voiceFilter`: `true` when the voice band-pass filter is enabled
- `deemphasis`: `true` when the FM de-emphasis filter is enabled
- `deemphasisTau`: de-emphasis time constant in µs that applies when de-emphasis is enabled
- `pipeOutputs`: one entry per `--pipe-output`, in command-line order (empty array when none are configured). Each entry has:
  - `index`: position in command-line order, starting at `0` (used by [`setPipeOutput`](#setpipeoutput))
  - `name`: display name from `--pipe-output-name`, or `null` when none was given (the dashboard then shows `command`)
  - `command`: the launched command
  - `mode`: `wav` (WAV clip stream) or `raw` (raw PCM stream)
  - `enabled`: `false` when started with `--pipe-output-disabled` or switched off via `setPipeOutput`
  - `running`: `true` while the command's process is alive (a disabled pipe output is never running; an enabled one may briefly be `false` while it is being restarted)

## Example sequence

Typical gated receive cycle (DCS gate configured):

```json
{"event":"dcsDetected","pid":12345,"apiPort":4040,"timestamp":1710938400001,"dcs":"073","polarity":"normal"}
{"event":"audioDetected","pid":12345,"apiPort":4040,"timestamp":1710938400004}
{"event":"silenceDetected","pid":12345,"apiPort":4040,"timestamp":1710938401004}
{"event":"savedRecording","pid":12345,"apiPort":4040,"timestamp":1710938401005,"filename":"/home/user/recordings/2026-03-20/2026-03-20_120000_dev0.wav"}
{"event":"dcsGone","pid":12345,"apiPort":4040,"timestamp":1710938401007,"dcs":"073","polarity":"normal"}
```

Notes:
- Overall gate state and blocker are still available in `status` (`gate`, `gateReason`, and `gateSeconds`).

## Ungated Detection Examples

Live detection continues to populate status packets even when DCS or CTCSS gating is not enabled.

Ungated DCS decode:

```json
{"event":"status","streamName":"dev0","source":"stdin:44100,s16le,2","recordingEnabled":true,"recordingsPath":"/home/user/recordings","pid":12345,"apiPort":4040,"timestamp":1710938400456,"dcsGateEnabled":false,"dcs":"073","dcsPolarity":"inverted","dcsGate":"open","ctcssGateEnabled":false,"ctcss":null,"ctcssGate":"open","rmsGateEnabled":true,"rmsGate":"open","rmsDb":-14.8,"outputDb":-14.8,"gate":"open","gateReason":"none","gateSeconds":0.250,"audioDetected":true,"audioDetectedSeconds":0.250,"audioReason":["dcs","ctcss","rms"]}
```

Ungated CTCSS decode:

```json
{"event":"status","streamName":"dev0","source":"http://icecast.example.com:8000/stream.mp3","recordingEnabled":true,"recordingsPath":"/home/user/recordings","pid":12345,"apiPort":4040,"timestamp":1710938400789,"dcsGateEnabled":false,"dcs":null,"dcsPolarity":null,"dcsGate":"open","ctcssGateEnabled":false,"ctcss":"100.0","ctcssGate":"open","rmsGateEnabled":true,"rmsGate":"open","rmsDb":-17.1,"outputDb":-17.1,"gate":"open","gateReason":"none","gateSeconds":0.500,"audioDetected":true,"audioDetectedSeconds":0.500,"audioReason":["dcs","ctcss","rms"]}
```

## Commands

Clients can send JSON command messages to change recorder settings while `radio-pipe` is running. Each command is a JSON object with at minimum a `command` field. Successful commands echo their applied value back as a `commandResponse` event broadcast to **all** connected clients.

General request shape:

```json
{"command":"<commandName>","value":<value>}
```

General response shape:

```json
{"event":"commandResponse","command":"<commandName>","value":<applied value>,"pid":12345,"apiPort":4040,"timestamp":1710938401234}
```

If the command fails (unknown command, missing/invalid field, out-of-range value), the response replaces `value` with an `error` field describing the problem:

```json
{"event":"commandResponse","command":"setGain","error":"setGain requires a numeric \"value\" field","pid":12345,"apiPort":4040,"timestamp":1710938401234}
```

Messages that are not valid JSON, or that omit `command`, are silently ignored.

### Command Summary

- `setAutoGain`: enable/disable automatic post-gate gain (`value` boolean)
- `setVoiceFilter`: enable/disable post-gate voice band-pass filter (`value` boolean)
- `setDeemphasis`: enable/disable FM de-emphasis filter (`value` boolean, optional `tau` in µs)
- `setGain`: set fixed post-gate gain in dB (`value` number, range -60..+60)
- `setSilenceThreshold`: set the RMS silence threshold in dB (`value` number, range -200..0; -200 disables the RMS gate)
- `setDCSGate`: enable/disable the DCS gate (`enabled` boolean, `code` standard octal DCS code)
- `setCTCSSGate`: enable/disable the CTCSS gate (`enabled` boolean, `code` standard CTCSS tone in Hz)
- `setPipeOutput`: enable/disable a `--pipe-output` command (`index` integer, `enabled` boolean)
- `listen`: subscribe this connection to live binary audio frames (`value` boolean, optional `tap`, optional `fullRate` boolean); see [Live audio](#live-audio)

All settings commands take effect immediately on the running stream; the current values are reported in every `status` event.

### setAutoGain

Request:

```json
{"command":"setAutoGain","value":true}
```

Response:

```json
{"event":"commandResponse","command":"setAutoGain","value":true,"pid":12345,"apiPort":4040,"timestamp":1710938401234}
```

### setVoiceFilter

Request:

```json
{"command":"setVoiceFilter","value":true}
```

Response:

```json
{"event":"commandResponse","command":"setVoiceFilter","value":true,"pid":12345,"apiPort":4040,"timestamp":1710938401234}
```

### setDeemphasis

Enable or disable the FM de-emphasis filter. The optional `tau` field overrides the de-emphasis time constant (in microseconds, must satisfy `0 < tau < 1000`); when omitted, the value supplied via `--deemphasis` at startup (default 75 µs) is used.

Request (no tau override):

```json
{"command":"setDeemphasis","value":true}
```

Response:

```json
{"event":"commandResponse","command":"setDeemphasis","value":true,"pid":12345,"apiPort":4040,"timestamp":1710938401234}
```

Request (with tau override, e.g. 50 µs for Europe/Asia):

```json
{"command":"setDeemphasis","value":true,"tau":50}
```

Response (the applied tau in µs is echoed back):

```json
{"event":"commandResponse","command":"setDeemphasis","value":true,"tau":50.0,"pid":12345,"apiPort":4040,"timestamp":1710938401234}
```

### setGain

Set the fixed post-gate gain in dB. `value` must be a finite number between -60 and +60.

Request:

```json
{"command":"setGain","value":-3.5}
```

Response:

```json
{"event":"commandResponse","command":"setGain","value":-3.5,"pid":12345,"apiPort":4040,"timestamp":1710938401234}
```

### setSilenceThreshold

Set the RMS silence threshold in dB (the runtime equivalent of `--threshold`). Audio whose RMS level is at or above this value opens the RMS gate. `value` must be a finite number between -200 and 0 (the RMS floor for digital silence is -200 dB). `-200` disables the RMS gate (`rmsGateEnabled` becomes `false`), and any higher value re-enables it.

Request:

```json
{"command":"setSilenceThreshold","value":-45}
```

Response:

```json
{"event":"commandResponse","command":"setSilenceThreshold","value":-45.0,"pid":12345,"apiPort":4040,"timestamp":1710938401234}
```

### setDCSGate

Enable, change, or disable the DCS gate (the runtime equivalent of `--dcs`). Unlike the other settings commands, this one uses `enabled` and `code` fields instead of `value`.

- `enabled`: `true` to gate on `code`, `false` to disable the DCS gate (`code` is then ignored)
- `code`: octal DCS code as a string (`"023"`, `"23"`) or a JSON number whose digits are octal (`23` means `023`). Required when `enabled` is `true`. Only standard DCS codes are accepted (e.g. `024` is rejected).

The gate matches both normal and inverted polarity. If the previous gate was open when the code changes or the gate is disabled, a `dcsGone` event is sent for the previous code.

Request:

```json
{"command":"setDCSGate","enabled":true,"code":"023"}
```

Response (the code is echoed back normalized to 3 octal digits):

```json
{"event":"commandResponse","command":"setDCSGate","enabled":true,"code":"023","pid":12345,"apiPort":4040,"timestamp":1710938401234}
```

Disable:

```json
{"command":"setDCSGate","enabled":false}
```

```json
{"event":"commandResponse","command":"setDCSGate","enabled":false,"code":null,"pid":12345,"apiPort":4040,"timestamp":1710938401234}
```

Error example:

```json
{"event":"commandResponse","command":"setDCSGate","error":"DCS code 024 is not a standard DCS code","pid":12345,"apiPort":4040,"timestamp":1710938401234}
```

### setCTCSSGate

Enable, change, or disable the CTCSS gate (the runtime equivalent of `--ctcss`).

- `enabled`: `true` to gate on `code`, `false` to disable the CTCSS gate (`code` is then ignored)
- `code`: tone in Hz as a string (`"100.0"`) or number (`100`). Required when `enabled` is `true`. Only the 50 standard CTCSS tones (67.0–254.1 Hz) are accepted; values within 0.05 Hz of a standard tone are snapped to it.

If the previous gate was open when the tone changes or the gate is disabled, a `ctcssGone` event is sent for the previous tone.

Request:

```json
{"command":"setCTCSSGate","enabled":true,"code":"100.0"}
```

Response:

```json
{"event":"commandResponse","command":"setCTCSSGate","enabled":true,"code":"100.0","pid":12345,"apiPort":4040,"timestamp":1710938401234}
```

Disable:

```json
{"command":"setCTCSSGate","enabled":false}
```

```json
{"event":"commandResponse","command":"setCTCSSGate","enabled":false,"code":null,"pid":12345,"apiPort":4040,"timestamp":1710938401234}
```

### setPipeOutput

Enable or disable one of the `--pipe-output` commands (the runtime equivalent of `--pipe-output-disabled`). Like the gate commands, this uses named fields instead of `value`.

- `index`: which pipe output, numbered from `0` in command-line order (matches `index` in the `status` event's `pipeOutputs`)
- `enabled`: `true` to launch the command and send it audio, `false` to stop it

Disabling closes the command's stdin and stops its process (it is not restarted while disabled). Enabling launches the command again right away.

Request:

```json
{"command":"setPipeOutput","index":1,"enabled":true}
```

Response (`name` is the `--pipe-output-name`, or `null` if none was given):

```json
{"event":"commandResponse","command":"setPipeOutput","index":1,"name":"ffplay monitor","enabled":true,"pid":12345,"apiPort":4040,"timestamp":1710938401234}
```

Error example:

```json
{"event":"commandResponse","command":"setPipeOutput","error":"pipe output index 5 is out of range (0-1)","pid":12345,"apiPort":4040,"timestamp":1710938401234}
```

## Live audio

A client can opt in to receiving the live audio as **binary** WebSocket frames. JSON events keep arriving as text frames, and clients that never send `listen` never receive binary frames.

### listen

Request (`tap` is optional and defaults to `output`; `fullRate` is optional and defaults to `false`):

```json
{"command":"listen","value":true,"tap":"output","fullRate":false}
```

- `tap: "output"`: post-gate audio after de-emphasis, voice filter and gain (what gets recorded). Silence is sent while the gate is closed so playback stays continuous.
- `tap: "input"`: raw decoded input before any gates, filters or gain. Useful for tuning thresholds.
- `fullRate: true`: send audio at the source sample rate instead of limiting it to 24 kHz (see below). Still mono.

Each request replaces the previous settings, so omitting `fullRate` returns to the 24 kHz limit. Send the command again with a different `tap` or `fullRate` to switch, or with `"value":false` to stop:

```json
{"command":"listen","value":false}
```

Unlike other commands, the `listen` response is sent **only to the requesting connection**, since the subscription is per-connection:

```json
{"event":"commandResponse","command":"listen","value":true,"tap":"output","fullRate":false,"pid":12345,"apiPort":4040,"timestamp":1710938401234}
```

### Binary audio frame format

Each binary frame is an 8-byte little-endian header followed by PCM samples:

| Offset | Type     | Field        | Notes                                   |
|--------|----------|--------------|-----------------------------------------|
| 0      | uint8    | `type`       | always `1` (audio)                      |
| 1      | uint8    | `tap`        | `0` = input, `1` = output               |
| 2      | uint16   | `channels`   | always `1` (audio is down-mixed to mono)|
| 4      | uint32   | `sampleRate` | Hz                                      |
| 8      | int16[]  | samples      | signed 16-bit little-endian             |

By default, audio is down-sampled by an integer factor so the rate does not exceed 24 kHz (for example 44100 Hz becomes 22050 Hz, 48000 Hz becomes 24000 Hz, and 8000 Hz is sent as-is). Frames arrive roughly every 20 ms. Bandwidth is about 128 kbps at 8 kHz and up to about 384 kbps at 24 kHz. With `fullRate`, audio is sent at the source rate, about 706 kbps at 44.1 kHz or 768 kbps at 48 kHz per listener; always read `sampleRate` from the frame header. If a client cannot keep up, audio frames for that client are dropped rather than queued without limit.

Minimal browser playback example:

```js
const ws = new WebSocket('ws://127.0.0.1:9000');
ws.binaryType = 'arraybuffer';
const ctx = new AudioContext();          // create/resume from a user gesture
let next = 0;
ws.onopen = () => ws.send(JSON.stringify({ command: 'listen', value: true, tap: 'output' }));
ws.onmessage = (msg) => {
  if (typeof msg.data === 'string') return;  // JSON event
  const view = new DataView(msg.data);
  const rate = view.getUint32(4, true);
  const count = (msg.data.byteLength - 8) >> 1;
  const buf = ctx.createBuffer(1, count, rate);
  const out = buf.getChannelData(0);
  for (let i = 0; i < count; i++) out[i] = view.getInt16(8 + i * 2, true) / 32768;
  const src = ctx.createBufferSource();
  src.buffer = buf;
  src.connect(ctx.destination);
  next = Math.max(next, ctx.currentTime + 0.15);
  src.start(next);
  next += buf.duration;
};
```

## Notes

- Multiple clients can connect and all receive the same event stream.
- `commandResponse` events are broadcast to all connected clients, not only the sender (except `listen`, which only replies to the requesting connection).
- Messages that are not valid JSON, or that lack a `command` field, are silently ignored.
- If `--api-websocket` is not set, no WebSocket server is started and no API events are published.
