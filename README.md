## RadioPipe

RadioPipe is a lightweight command-line recorder and signal cleanup tool for Ham, CB, and GMRS radio. It monitors incoming audio and only records when signal is present using root-mean-square (RMS) activation, DCS activation, or CTCSS. This allows you to capture actual transmissions instead of long stretches of silence or noise. It can also read audio from stdin, making it easy to pipe in soundcard input, a DigiRig feed, or any other audio source. There is also a feature for pulling audio directly from your local repeaters internet based MP3 stream.

Built for unattended logging, RadioPipe stores WAV clips in date-based folders and names each file with the stream title and timestamp for quick browsing. You can run multiple instances to the same output directory without conflicts as long as each stream name is unique. A few people have asked me why not just use SoX? Simple Answer? SoX isn't radio aware, radio-pipes features are built around audio coming from radio transmissions. This includes squelch tone decoding, de-emphasis filters, voice bandpass, and more.

For those concerned that this project is coded in Java, the application does not require a java environment! radio-pipe is compiled using GraalVM's native-image, and i have provided binaries for windows, linux, and arm64 based devices like the raspberry pi. On linux the native binary reaches sound devices through `arecord` and `aplay`, so install the `alsa-utils` package if you want to use --input-dev or --output-dev.

## Web interface (used with -w)
![](https://openstatic.org/projects/radio-pipe/radio-pipe-web.png)
While radio pipe is primarily a cli tool, it also features a web interface and websocket protocol for live control.

## Feature Overview

* Records only active audio (RMS gating) to avoid silence-heavy files
* Accepts stream URLs (`--url`), the output of another RadioPipe instance (`--url http://host:port`), stdin audio (`--stdin`), command-generated audio (`--pipe-input`), or hardware input devices (`--input-dev`)
* Supports optional DCS/CTCSS gating for tone/code-controlled recording
* On a Raspberry Pi, can gate audio with a GPIO push-to-talk input (`--gpio-ptt-high` / `--gpio-ptt-low`) and signal open gates on a GPIO output (`--gpio-cos-high` / `--gpio-cos-low`)
* Can emit gated audio to stdout as WAV clips or raw PCM (`--stdout` / `--stdout-raw`)
* Can play gated audio directly to a selected hardware output device (`--output-dev`, `--output-devs`)
* Can launch one or more pipe commands and stream output audio to each command stdin (`--pipe-output` / `--pipe-output-raw`); each one can be given a display name (`--pipe-output-name`), start disabled (`--pipe-output-disabled`), and be switched on/off live from the web dashboard
* Can publish real-time recorder events over simple JSON WebSocket (`--api-websocket [host:]port`) allowing you to trigger other applications or detect unknown DCS/CTCSS tones. The same port serves a built-in web dashboard (`http://host:port/`) with gate states (including pickers to set or disable the DCS/CTCSS gates), VU meters, a **Listen** button for live in-browser audio (gated output or raw input, optionally at the full source sample rate), live controls for gain, auto gain, voice filter, de-emphasis and silence threshold, and enable/disable switches for each `--pipe-output`.
* Writes date-organized clips with stream metadata and timestamped filenames
* Supports post-write automation hooks (`--on-write`) for conversion/upload workflows
* Includes PHP tools for browsing recordings and managing RTL-SDR pipelines

### Example output (`-o ./recordings`)

A recording path will look like:

`./recordings/2026-03-12/2026-03-12_024630_RadPi.wav`

Regular builds can be found at [radio-pipe downloads](https://openstatic.org/projects/radio-pipe/#downloads) (scroll to the bottom)

## Usages
You can run the recorder against a Shoutcast/Icecast stream URL, stdin audio, or audio produced by a launched command.
Recordings are broken into WAV files whenever the stream goes silent and are placed in day‑based folders.

URL example:
```bash
$ ./radio-pipe \
      -u http://example.com:8000/stream.mp3 \
  -o ./recordings \
  -x /usr/local/bin/on-clip-written.sh \
  -r 8000 -c 1 -b 16
```
`on-clip-written.sh` runs after each clip is produced. The full WAV path is passed as argument 1.

Another RadioPipe instance (one started with `--api-websocket`) can also be used as the source:
```bash
$ ./radio-pipe -u http://repeater-pi:9000 -o ./recordings -r 44100
```
See [Tuning in to another RadioPipe](#tuning-in-to-another-radiopipe).

stdin example (`arecord`):
```bash
$ arecord -f S16_LE -c 1 -r 8000 -t wav - \
  | ./radio-pipe --stdin -o ./recordings
```

stdin example (`sox`):
```bash
$ sox /path/to/input.mp3 -t wav - \
  | ./radio-pipe --stdin -o ./recordings
```

pipe input example (launch app and read its stdout as input):
```bash
$ ./radio-pipe --pipe-input "arecord -D pulse -f S16_LE -c 1 -r 8000 -t wav -" \
  -o ./recordings
```

raw PCM stdin example (`arecord`):
```bash
$ arecord -f S16_LE -c 1 -r 8000 -t raw - \
  | ./radio-pipe --stdin --stdin-raw \
    --sample-rate 8000 --channels 1 --bitrate 16 \
    -o ./recordings
```

raw PCM pipe input example (explicit format):
```bash
$ ./radio-pipe --pipe-input "arecord -D pulse -f S16_LE -c 1 -r 8000 -t raw -" \
  --pipe-input-raw \
  --pipe-input-rate 8000 \
  --pipe-input-channels 1 \
  --pipe-input-bits 16 \
  -o ./recordings
```

raw PCM stdout example (gate audio for another program):
```bash
$ rtl_fm -f 462.550M -M fm -s 12000 -r 8000 -E deemp -l 25 \
  | ./radio-pipe --stdin --stdin-raw \
    --sample-rate 8000 --channels 1 --bitrate 16 \
    --dcs 023 \
    --stdout --stdout-raw --stdout-pad \
  | your-program-that-reads-raw-pcm
```

raw PCM stdout example with post-gate gain:
```bash
$ rtl_fm -f 462.550M -M fm -s 12000 -r 8000 -E deemp -l 25 \
  | ./radio-pipe --stdin --stdin-raw \
    --sample-rate 8000 --channels 1 --bitrate 16 \
    --dcs 023 \
    --gain 6 --auto-gain \
    --stdout --stdout-raw --stdout-pad \
  | your-program-that-reads-raw-pcm
```

list hardware output devices and play to one:
```bash
$ ./radio-pipe --output-devs

$ rtl_fm -f 462.550M -M fm -s 12000 -r 8000 -E deemp -l 25 \
  | ./radio-pipe --stdin --stdin-raw \
    --sample-rate 8000 --channels 1 --bitrate 16 \
    --dcs 023 --output-dev 0 -o ./recordings
```

shared defaults with recording-specific override:
```bash
$ arecord -f S16_LE -c 1 -r 8000 -t raw - \
  | ./radio-pipe --stdin --stdin-raw \
    --sample-rate 8000 --channels 1 --bitrate 16 \
    --recording-sample-rate 16000 \
    --recording-endian little \
    --stdout --stdout-raw --stdout-endian big
```

`--output-dev` accepts either a device index from `--output-devs` (example: `--output-dev 0`) or a case-insensitive name/description substring (example: `--output-dev USB`).

list hardware input devices and record from one:
```bash
$ ./radio-pipe --input-devs

$ ./radio-pipe --input-dev 0 -o ./recordings
```

input device with explicit capture format:
```bash
$ ./radio-pipe --input-dev 0 \
  --input-dev-sample-rate 44100 \
  --input-dev-channels 1 \
  --input-dev-bits 16 \
  --input-dev-endian little \
  -o ./recordings
```

`--input-dev` accepts either a device index from `--input-devs` (example: `--input-dev 0`) or a case-insensitive name/description substring (example: `--input-dev USB`).

### Receiving a centered I/Q channel

For a radio that provides stereo I/Q, select its device using the same `--input-devs` list and specify its actual capture rate. For example, to demodulate a centered 12.5 kHz NFM channel from a 192 kHz I/Q stream:

```bash
./radio-pipe --input-devs
./radio-pipe --output-devs
./radio-pipe --input-dev 0 --input-dev-sample-rate 192000 \
  --input-dev-channels 2 --iq-mode NFM --iq-bandwidth 12500 \
  --output-dev 0
```

Use `--iq-mode AM` for AM instead. `--iq-bandwidth` is the **full centered bandwidth** in Hz and defaults to `12500`; its filter is approximately -6 dB at each edge when the transition fits within the input Nyquist range. Tune the radio so the desired channel is at the center of the I/Q spectrum. Two-offset channel selection and frequency shifting are not supported. The input must be two-channel PCM, with I on the first channel and Q on the second; IQ mode defaults raw and device input channel counts to two. The requested capture format must be supported by the device: IQ mode will not fall back to mono. Raw stdin and raw pipe input also work with their respective rate and format options.

The filtered signal is demodulated to mono before the gates and existing audio filters. NFM uses 2.5 kHz deviation for its nominal full-scale audio level; `--deemphasis` is optional and is not applied automatically. AM output level depends on the received carrier level; use `--gain` if needed. This is not an RF squelch: NFM background noise can open the audio RMS gate when no signal is present. Use an appropriate external squelch or tone gate if needed.

The demodulated processing rate follows `--recording-sample-rate` (or `--sample-rate`, default 8000 Hz); it must be between 1000 Hz and the I/Q input rate. Audio is low-pass filtered before resampling, with a cutoff at 37.5% of that rate (3 kHz at 8 kHz). For the smoothest continuous raw output, set its `--stdout-rate` or `--pipe-output-rate` to the same rate. The channel bandwidth must be positive, below the input sample rate, and not so narrow that its filter exceeds 4095 taps.

### Sound devices on Linux

Java Sound does not work in the native Linux binary, so there `--input-devs`/`--output-devs` list devices with `arecord -l`/`aplay -l`, and `--input-dev`/`--output-dev` stream raw PCM through `arecord`/`aplay` (package `alsa-utils`). The JVM version does the same if Java Sound finds no devices. The options work the same way as on other systems, with a few extras:

* `--input-dev-sample-rate`, `--input-dev-channels`, `--input-dev-bits` and `--input-dev-endian` are passed to `arecord`.
* ALSA PCM names can be used as well as indexes and names, for example `--input-dev default`, `--output-dev pulse` or `--input-dev hw:1,0`. Run `arecord -L` or `aplay -L` to see them.
* Listed devices use ALSA's `plughw`, which converts sample rates the hardware does not support. For I/Q input, choose a rate the device really supports; `arecord -D hw:1,0 --dump-hw-params` shows them.
* If no devices are listed, check that your user is in the `audio` group.
* If `aplay` stops, for example because the device was unplugged, it is restarted every 5 seconds until it works again.

If the input device disappears (for example a loose USB connection) or stops delivering audio for 3 seconds, radio-pipe saves any clip in progress, closes the device, and keeps trying to reopen it (1 s, 2 s, 4 s, then every 5 s) until it returns. The device is looked up again on every attempt, so a name selector such as `--input-dev USB` is more reliable than an index, which can change after the device is re-plugged. The same retry applies if the device is not present when radio-pipe starts.

pipe output example (launch process and send WAV clip stream to stdin):
```bash
$ ./radio-pipe -u http://example.com:8000/stream.mp3 \
  -o ./recordings \
  --pipe-output "aplay -D pulse"
```

multiple pipe outputs (repeat `--pipe-output`):
```bash
$ ./radio-pipe -u http://example.com:8000/stream.mp3 \
  -o ./recordings \
  --pipe-output "aplay -D pulse" \
  --pipe-output "ffplay -autoexit -nodisp -i -"
```

By default, `--pipe-output` writes a WAV clip payload when a clip closes. If a pipe process exits, RadioPipe will try to restart it automatically. When using `--pipe-output` without `-o`, recordings are not written to disk (pipe-output-only mode).

named pipe outputs, one starting disabled (toggle them from the dashboard at `http://host:9000/`):
```bash
$ ./radio-pipe -u http://example.com:8000/stream.mp3 \
  --api-websocket 9000 \
  --pipe-output-name "Shack speaker" \
  --pipe-output "aplay -D pulse" \
  --pipe-output-name "ffplay monitor" \
  --pipe-output-disabled \
  --pipe-output "ffplay -autoexit -nodisp -i -"
```

`--pipe-output-name` sets the label shown on the web dashboard's **Pipe outputs** card (without it, the command itself is shown). `--pipe-output-disabled` makes that pipe output start switched off: its command is not launched until you enable it from the dashboard (or the [`setPipeOutput`](websocket.MD#setpipeoutput) WebSocket command). Disabling a running pipe output closes its stdin and stops the command; enabling it launches the command again.

### Ordering `--pipe-output` options

Pipe output options are read left to right, so with more than one `--pipe-output` their position matters. Put an entry's options **before** its `--pipe-output`:

* `--pipe-output-name` and `--pipe-output-disabled` apply only to the **next** `--pipe-output`. Placing one after the last `--pipe-output` (or repeating `--pipe-output-name` before a single entry) is an error.
* `--pipe-output-rate`, `--pipe-output-channels`, `--pipe-output-bits`, `--pipe-output-endian`, `--pipe-output-unsigned` and `--pipe-output-pad-delay` apply to **every** `--pipe-output` after them, until set again.
* `--pipe-output-raw` and `--pipe-output-pad` apply to **all** pipe outputs wherever they appear (any raw format flag also switches all pipe outputs to raw).

Pipe outputs are numbered from `0` in command-line order; that number is the `index` used by the WebSocket API.

raw pipe output example (explicit PCM format):
```bash
$ ./radio-pipe -u http://example.com:8000/stream.mp3 \
  -o ./recordings \
  --pipe-output-raw \
  --pipe-output-pad \
  --pipe-output-pad-delay 500 \
  --pipe-output-rate 8000 \
  --pipe-output-channels 1 \
  --pipe-output-bits 16 \
  --pipe-output "aplay -f S16_LE -r 8000 -c 1"
```

`--pipe-output` is always WAV clip output. Use `--pipe-output-raw` to send raw PCM stream to the same pipe commands. Raw format flags are `--pipe-output-rate`, `--pipe-output-channels`, `--pipe-output-bits`, `--pipe-output-endian`, and `--pipe-output-unsigned`. Use `--pipe-output-pad` to emit silence while input stalls (with optional `--pipe-output-pad-delay` buffer, default 500 ms).

Note: Combining higher fixed `--gain` values with `--auto-gain` can increase clipping on loud signals; reduce `--gain` if output sounds distorted.

websocket API example (publish gate/hook events to clients):
```bash
$ ./radio-pipe \
      -u http://example.com:8000/stream.mp3 \
      -o ./recordings \
      --dcs 073 \
      --api-websocket 0.0.0.0:9000
```

See `websocket.MD` for event details and examples. Open `http://<host>:9000/` in a browser for a live dashboard showing the stream name, gate states, and VU meters, with a **Listen** button to hear the gated output or raw input live. Click the minimal view icon next to **Listen** or add `?playeronly=true` to the URL to hide the gates, processing controls and pipe outputs, keeping the header, **Listen** controls and VU meters. Add `?playeroutputs=true` instead for the same view with the pipe outputs section kept. This only changes what the page displays; it does not restrict access to the WebSocket commands. Add `zoomLevel=<number>` to scale the page (`1` is normal size, `1.5` is 150%); it can be combined with the other parameters, e.g. `?playeronly=true&zoomLevel=1.5`. The fullscreen icon is available in all views.

### Advertising the web interface over mDNS

Add `--mdns` to `--api-websocket` to make the web interface discoverable on the local network as an `_http._tcp` (DNS-SD/Bonjour) service:

```bash
$ ./radio-pipe -u http://example.com:8000/stream.mp3 --api-websocket 9000 --mdns --name "K1ABC Repeater"
```

* The service is named after `--name`, or the stream name when `--name` is not given. If the stream name changes, the advertisement follows it. Names longer than 63 bytes are cut short.
* The service points at this machine's host name. Some browsers show only one service per host, so RadioPipe can hide, or be hidden by, another web server on the same machine. Give `--mdns` a host name of its own to avoid that:

  ```bash
  $ ./radio-pipe -u http://example.com:8000/stream.mp3 --api-websocket 9000 --mdns shack-radio
  ```

  The web interface is then also reachable at `http://shack-radio.local:9000/`. This does not change the machine's own host name. Several instances on one machine can share a host name. If another machine already uses it, a number is added, such as `shack-radio-2`.
* TXT records describe the instance, so a browser can tell RadioPipe apart from other web servers:

  | Key         | Example | Meaning                                                             |
  |-------------|---------|---------------------------------------------------------------------|
  | `radiopipe` | `1.0`   | RadioPipe version                                                   |
  | `srate`     | `44100` | Sample rate of the monitored audio in Hz                            |
  | `channels`  | `2`     | Channel count of the monitored audio                                |
  | `bitrate`   | `16`    | Bit depth of the monitored audio (always `16`, as audio is decoded to 16-bit) |
  | `path`      | `/`     | Path of the web interface                                           |

  `srate`, `channels` and `bitrate` describe the source as received (or demodulated, with I/Q input), not the recording format set with `-r`, `-c` and `-b`. They are left out until the source connects, and follow it if its format changes.
* On Linux the service is registered through the Avahi daemon when it is running. Otherwise, and on other systems, RadioPipe uses its built-in JmDNS responder.
* If another service already uses the name, a number is added to it, such as `K1ABC Repeater #2`. JmDNS does not do this for names that contain a dot, so give those instances different names.
* The `--api-websocket` address must be reachable from other hosts, so `127.0.0.1:9000` is rejected.
* If advertising fails, for example because the network is not up yet, it is retried every minute. The advertisement is withdrawn on exit.

To list advertised services, run `avahi-browse -rt _http._tcp` on Linux or `dns-sd -B _http._tcp` on macOS.

### Tuning in to another RadioPipe

Point `--url` at the `--api-websocket` address of another instance to use its output as your input:

```bash
$ ./radio-pipe -u http://repeater-pi:9000 --output-dev 0
$ ./radio-pipe -u wss://example.com/radio/ -o ./recordings -r 44100
```

* RadioPipe recognises the other instance by its `Server: radio-pipe` HTTP header, then switches to its WebSocket API for the audio and stream name.
* You receive the remote's **output** stage: after its gates, filters and gain, with silence while its gate is closed. Audio is mono at the remote's input sample rate (about 706 kbps at 44.1 kHz). Local gates, filters and gain are then applied on top.
* Without `-r`, live outputs (`--output-dev`, `--stdout-raw` and `--pipe-output-raw`) use the remote's sample rate instead of 8000 Hz. Recordings and WAV clips still default to 8000 Hz. `-r` sets the rate for everything; `--stdout-rate`, `--pipe-output-rate` and `--recording-sample-rate` (which also applies to `--output-dev`) override individual outputs.
* Raw stdout and pipe outputs keep the rate of the first connection, even if the remote's rate changes later. If the receiving command expects a fixed rate, such as `aplay -r 8000`, set `--stdout-rate` or `--pipe-output-rate` to match.
* The stream name comes from the remote and is used for filenames and WAV titles, unless `--name` is given.
* Use a `ws://` or `wss://` URL when the remote is behind a reverse proxy that replaces the `Server` header (nginx does this by default). This skips the header check and connects straight to the WebSocket.
* If the remote uses `--voice-filter`, sub-audible DCS/CTCSS is filtered out before the audio reaches you, so set `--dcs`/`--ctcss` on the remote instead of locally.
* If the connection is lost it is retried every 5 seconds.

## Audio Pipeline And Gate Order

RadioPipe uses one internal processing path regardless of whether audio comes from a network stream or stdin.

### End-to-end audio path

1. Input arrives from one of these sources:
  * `--url`: Shoutcast/Icecast stream, or the output stage of another RadioPipe instance
  * `--stdin`: containerized audio from stdin
  * `--stdin --stdin-raw`: raw PCM from stdin using the `--stdin-rate`, `--stdin-channels`, `--stdin-bits`, and optional `--stdin-endian` settings
  * `--pipe-input`: containerized audio from a launched command's stdout
  * `--pipe-input --pipe-input-raw`: raw PCM from a launched command's stdout using `--pipe-input-rate`, `--pipe-input-channels`, `--pipe-input-bits`, and optional `--pipe-input-endian`
  * `--input-dev`: audio from a hardware input device using `--input-dev-sample-rate`, `--input-dev-channels`, `--input-dev-bits`, and optional `--input-dev-endian`
2. The input is decoded into signed 16-bit PCM for analysis. With `--iq-mode`, stereo I/Q is filtered and demodulated to mono audio at the recording sample rate before analysis.
3. An input de-jitter buffer smooths short read stalls before the gate logic runs. Once filled to its target depth it releases audio at the real-time sample rate, and if a stall drains it completely it refills to the target depth before resuming.
4. Audio is processed in small chunks and evaluated by the gate stages described below.
5. If the gate is open, audio is counted as active sound and starts or continues a clip.
6. If a clip is already open and the gate closes, RadioPipe keeps appending the non-passing tail until the configured silence timeout expires, then closes the clip.
7. Optional post-gate processing is applied before output when configured:
  * `--deemphasis` applies FM de-emphasis to compensate for transmitter pre-emphasis (runs first)
  * `--band-pass <LOW> <HIGH>` applies a band-pass with your own cutoffs to passing audio
  * `--voice-filter` applies a voice band-pass (`300-3400 Hz`) to passing audio
  * `--gain <dB>` adds fixed gain (or attenuation)
  * `--auto-gain` adds automatic boost toward a target loudness
8. When a clip closes:
  * file output writes a WAV file under the recordings directory if `-o` is enabled
  * `--stdout` writes the finished clip to stdout as WAV
  * `--on-write` runs after a file clip is written
9. In `--stdout --stdout-raw` mode, gated audio is emitted immediately as PCM instead of waiting for clip close. With `--stdout-pad`, the raw stdout path stays continuous by outputting silence during stalls or closed-gate periods.
10. In `--output-dev` mode, gated audio is also emitted immediately to the selected hardware playback device (using Java Sound output mixers, or `aplay` on Linux).
11. In `--pipe-output` mode, each configured command is launched by RadioPipe and receives WAV clip payloads through stdin (repeat `--pipe-output` to fan out to multiple consumers).
12. In `--pipe-output-raw` mode, those same pipe commands receive raw PCM stream data using the configured `--pipe-output-*` format flags.
13. In `--pipe-input` mode, RadioPipe launches the configured command and treats that command's stdout as input audio; if the command exits, RadioPipe retries with backoff.

### Gate stages in evaluation order

Each chunk is checked in this order:

1. PTT gate, if `--gpio-ptt-high` or `--gpio-ptt-low` is configured
  * The GPIO pin is read for each chunk; the gate is open while the pin is at its active level.
  * `--gate-hold` does not apply. If the pin can't be read, the gate stays closed.
  * If this stage fails, the blocking reason becomes `ptt`.
2. DCS gate, if `--dcs` is configured
  * The chunk is checked for the required DCS code.
  * If the code was recently present and `--gate-hold` is greater than `0`, the DCS gate can stay open for the grace period.
  * If this stage fails, the blocking reason becomes `dcs`.
3. CTCSS gate, if `--ctcss` is configured
  * The chunk is checked for the required CTCSS tone.
  * Like DCS, it can remain open briefly using the same `--gate-hold` grace period.
  * If this stage fails, the blocking reason becomes `ctcss`.
4. RMS silence gate
  * The chunk RMS level is measured in dB.
  * If it is below the configured silence threshold, the chunk is blocked.
  * This stage runs after PTT/DCS/CTCSS and reports `silence` when those gates are already passing.
  * A threshold of `-200` dB disables this stage. That is the default when only raw/device outputs are used without recording and `-t` is not given.

The gate only passes audio when all active checks are true:

```text
ptt active AND dcs match AND ctcss match AND not silent
```

If a gate is not configured, that stage is treated as already open.

### Gate reason precedence

When more than one condition could block audio, RadioPipe reports the first failing stage in this fixed order:

```text
ptt -> dcs -> ctcss -> silence
```

That means PTT is reported first, then DCS, then CTCSS, and `silence` is only reported when the PTT and tone/code gates pass but RMS is still below threshold.

### Raspberry Pi GPIO

Key a transmitter from a push button wired between GPIO 17 and ground, and light an LED on GPIO 27 while audio passes:

```bash
$ ./radio-pipe --input-dev 1 --output-dev 0 --gpio-ptt-low 17 --gpio-cos-high 27
```

Pins are BCM numbers on the 40-pin header (`0`-`27`), not physical pin positions. Each option names the pin's active level:

| Option | Pin | Active when |
| --- | --- | --- |
| `--gpio-ptt-high` | input | high opens the PTT gate |
| `--gpio-ptt-low` | input | low opens the PTT gate |
| `--gpio-cos-high` | output | driven high while all gates are open |
| `--gpio-cos-low` | output | driven low while all gates are open |

* GPIO inputs are 3.3 V only, and outputs supply a few mA, so drive relays through a transistor or driver board.
* RadioPipe doesn't change a pin's pull resistor. At power-on, GPIO 0-8 are pulled up and 9-27 are pulled down, so an unconnected GPIO 17 reads low. For the button above, add `gpio=17=ip,pu` to `/boot/firmware/config.txt` and reboot, or fit an external pull-up; otherwise the PTT gate is always open.
* COS follows the gates immediately, without waiting for the clip to close (`--silence`). With the RMS gate enabled it also drops during pauses in speech.
* COS goes inactive when the input stalls or disconnects and when RadioPipe exits. It can't be released if RadioPipe is killed with `SIGKILL`.
* The PTT pin is read as audio leaves the `--input-dejitter` buffer (default 250 ms), so that much audio from just before the press is let through, and as much from just before the release is cut. Lower it, or use `0`, for tighter keying.
* The user running RadioPipe needs to be in the `gpio` group. RadioPipe exits at startup if a pin is in use by another program. The pins stay exported in `/sys/class/gpio` after exit, so that COS holds its inactive level.

### Clip close behavior

A clip does not close the instant the gate fails. After a clip has started, RadioPipe keeps buffering trailing audio until the accumulated blocked period reaches the configured silence duration. At that point it closes the clip.

Only clips with more than 1 second of gated sound are kept. Short bursts below that threshold are discarded.
## Sample Scripts

The `scripts/` directory contains helper scripts for converting recorded WAV files to compressed formats. All scripts require `exiftool` (`sudo apt install -y libimage-exiftool-perl`) to preserve the stream title and comment metadata during conversion.

### `x-convert-mp3.sh` — Per-clip MP3 conversion (for `-x` / `--on-write`)

Converts a single WAV file to MP3 and removes the original on success. Designed to be passed directly to the `-x` option so each clip is compressed immediately after it is written.

Requires: `exiftool`, `lame` (`sudo apt install -y lame`)

```bash
$ ./radio-pipe -u http://example.com:8000/stream.mp3 \
      -o ./recordings \
      -x ./scripts/x-convert-mp3.sh
```

### `x-convert-ogg.sh` — Per-clip OGG conversion (for `-x` / `--on-write`)

Same as `x-convert-mp3.sh` but produces an Ogg Vorbis file instead of MP3.

Requires: `exiftool`, `oggenc` (`sudo apt install -y vorbis-tools`)

```bash
$ ./radio-pipe -u http://example.com:8000/stream.mp3 \
      -o ./recordings \
      -x ./scripts/x-convert-ogg.sh
```

### `bulk-compress-to-mp3.sh` — Batch WAV → MP3 conversion

Walks a directory tree (passed as the first argument) and converts every WAV file it finds to MP3, removing the original after a successful conversion. Useful as a scheduled cron job to compress an existing archive of recordings.

Requires: `exiftool`, `lame`

```bash
$ ./scripts/bulk-compress-to-mp3.sh ./recordings
```

### `bulk-compress-to-ogg.sh` — Batch WAV → OGG conversion

Same as `bulk-compress-to-mp3.sh` but converts to Ogg Vorbis. Can also be run as a cron job.

Requires: `exiftool`, `oggenc`

```bash
$ ./scripts/bulk-compress-to-ogg.sh ./recordings
```

### `rtl-fm-record.sh` — RTL-SDR capture helper

Runs `rtl_fm` and pipes raw PCM into `radio-pipe` using `--stdin --stdin-raw`.
The script sets stream names as `RTLSDR - (<frequency>)`, so each tuned frequency
is clearly labeled in output filenames and metadata.

Requires:

* `rtl_fm` (from `rtl-sdr`) (`sudo apt install -y rtl-sdr`)
* `radio-pipe` binary in `PATH` or pass `-e <path>`

Common examples:

```bash
$ ./scripts/rtl-fm-record.sh -f 146.520M -q 20 -o ./recordings
```

```bash
$ ./scripts/rtl-fm-record.sh -f 462.550M -q 25 -R 12000 -o ./recordings
```

```bash
$ ./scripts/rtl-fm-record.sh -f 462.550M -q 25 -D 023 -o ./recordings
```

```bash
$ ./scripts/rtl-fm-record.sh -f 462.550M -q 25 -C 100.0 -o ./recordings
```

Script options:

* `-f,--frequency <freq>` – required frequency to tune
* `-q,--squelch <level>` – rtl_fm squelch level (default 0)
* `-D,--dcs <code>` – optional DCS gate code (octal, example `023`)
* `-C,--ctcss <hz>` – optional CTCSS gate tone in Hz (example `100.0`)
* `-R,--sample-rate <hz>` – sample rate for both rtl_fm and recorder (default 8000)
* `-o,--out <dir>` – output recordings directory (default `./recordings`)
* `-e,--exec <path>` – path/name of radio-pipe executable
* `-m,--mode <mode>` – rtl_fm mode (default `fm`)
* `-d,--device <index>` – rtl_fm device index
* `-g,--gain <gain>` – rtl_fm gain value
* `-t,--threshold <db>` – recorder silence threshold dB (default `-50`)
* `-s,--silence <seconds>` – recorder silence duration in seconds (default `2`)
* `-x,--on-write <program>` – recorder on-write hook

## Metadata and Live Listen
Every output format (`.wav`, `.mp3`, `.ogg`) can carry a `Comment` metadata field.
For the Live Listen feature in the PHP recordings interface, this field must contain
`Source URL: http://xyz/abc.mp3`, pointing to the original stream.

When recording from `--url`, RadioPipe writes this source URL into WAV metadata.
If you convert files later, preserve this metadata so Live Listen continues to work.

## Options

Use this section as a full reference. If you are skimming, start with the quick map below.

### Option groups (quick map)

* **Input source**: `--url` or `--stdin` or `--pipe-input` or `--input-dev` (exactly one is required)
* **Raw stdin format**: `--stdin-raw`, `--stdin-rate`, `--stdin-channels`, `--stdin-bits`, `--stdin-endian`, `--stdin-unsigned`, `--input-dejitter`
* **Input device format**: `--input-dev-sample-rate`, `--input-dev-channels`, `--input-dev-bits`, `--input-dev-endian`
* **I/Q demodulation**: `--iq-mode`, `--iq-bandwidth`
* **Output modes**: file recording with `-o`, clip/WAV stdout with `--stdout`, raw stdout with `--stdout-raw`, continuous padded raw stream with `--stdout-pad`
* **Audio/clip parameters**: `-t`, `-s`, `-r`, `-c`, `-b`
* **Tone/code gating**: `--dcs`, `--ctcss`, `--gate-hold`
* **Raspberry Pi GPIO**: `--gpio-ptt-high` or `--gpio-ptt-low`, `--gpio-cos-high` or `--gpio-cos-low`
* **Post-gate processing**: `--deemphasis`, `--band-pass`, `--voice-filter`, `--gain`, `--auto-gain`
* **Naming/automation**: `-n`, `-x`
* **WebSocket API**: `--api-websocket`, `--mdns`
* **Troubleshooting**: `--debug`

* -u,--url <URL> – stream URL to capture, or the `http(s)://` / `ws(s)://` address of another RadioPipe `--api-websocket` server (mutually exclusive with --stdin)
* -i,--stdin – read audio from stdin (mutually exclusive with --url)
* --stdin-raw – treat stdin as raw PCM bytes (requires --stdin)
* --stdin-rate <HZ> – raw stdin sample rate (default matches --sample-rate)
* --stdin-channels <N> – raw stdin channels (default matches --channels, or 2 in IQ mode)
* --stdin-bits <BITS> – raw stdin bit depth (default matches --bitrate)
* --stdin-endian <ORDER> – raw stdin byte order: `little` or `big` (default matches --endian)
* --stdin-unsigned – raw stdin encoding is unsigned PCM (default signed PCM)
* --input-dejitter <MS> – input de-jitter buffer depth for bursty piped input (default `250`)
* --input-dev <DEVICE> – read audio from a hardware input device (index from `--input-devs`, mixer name, or ALSA PCM name on Linux)
* --input-devs – list available hardware input devices and exit
* --input-dev-sample-rate <HZ> – input device capture sample rate in Hz (default matches `--sample-rate`)
* --input-dev-channels <N> – input device capture channel count (default matches `--channels`, or 2 in IQ mode)
* --input-dev-bits <BITS> – input device capture bit depth (default matches `--bitrate`)
* --input-dev-endian <ORDER> – input device capture byte order: `little` or `big` (default matches `--endian`)
* --iq-mode <AM|NFM> – demodulate centered stereo I/Q as AM or narrowband FM
* --iq-bandwidth <HZ> – full centered I/Q channel bandwidth in Hz (default `12500`; requires `--iq-mode`)
* --stdout – write gated clips to stdout as WAV clip stream
* --stdout-raw – write gated audio to stdout as raw PCM bytes
* --stdout-pad – when stdout raw mode is enabled, output a continuous gapless stream (gated audio + silence padding); no halt at startup or mid-stream stall
* --stdout-pad-delay <MS> – depth of the output delay buffer in ms; audio is delayed by this amount so the output stream is always continuous (default `500`)
* --stdout-rate <HZ> – raw stdout sample rate (default matches --sample-rate, or the source when --url is another RadioPipe)
* --stdout-channels <N> – raw stdout channels (default matches --channels)
* --stdout-bits <BITS> – raw stdout bit depth (default matches --bitrate)
* --stdout-endian <ORDER> – raw stdout byte order: `little` or `big` (default matches --endian)
* --stdout-unsigned – raw stdout encoding is unsigned PCM (default signed PCM)
* -o,--out [DIR] – base directory for recordings (default `$RADIOPIPE_RECORDINGS` or `./recordings`; if `--stdout` is used without `-o`, file recording is disabled)
* --rec-off – disable file recording, even if `-o` is given or `$RADIOPIPE_RECORDINGS` is set (cannot be combined with `--on-write`)
* -t,--threshold <DB> – silence threshold in dB (default -50; `-200` disables the RMS gate). When nothing needs clip boundaries (no file recording, no WAV `--stdout`, no WAV `--pipe-output`), the RMS gate is disabled by default and audio passes through ungated unless `-t` is given
* -s,--silence <SECONDS> – how long the signal must stay below threshold to
  end a clip (default 2)
* -r,--sample-rate <HZ> – default sample rate in Hz for recording and raw I/O formats (default 8000)
* -c,--channels <N> – default channel count for recording and raw I/O formats (1 mono, 2 stereo; default 1)
* -b,--bitrate <BITS> – default PCM bit depth in bits for recording and raw I/O formats (default 16)
* --endian <ORDER> – default byte order for recording and raw I/O formats: `little` or `big` (default `little`)
* --recording-sample-rate <HZ> – recording output sample rate in Hz (default matches --sample-rate)
* --recording-channels <N> – recording output channels (1 mono, 2 stereo; default matches --channels)
* --recording-bitrate <BITS> – recording output PCM bit depth in bits (default matches --bitrate)
* --recording-endian <ORDER> – recording output byte order: `little` or `big` (default matches --endian)
* --dcs <CODE> – optional DCS gate code (octal, example `023`; must be a standard DCS code); clip audio only while matching DCS is detected
* --ctcss <HZ> – optional CTCSS gate tone in Hz (example `100.0`; must be a standard CTCSS tone, 67.0–254.1 Hz); clip audio only while matching tone is detected
* --gate-hold <SECONDS> – additional grace time to keep DCS/CTCSS gates open after decode drops (default `0`)
* --gpio-ptt-high <PIN> / --gpio-ptt-low <PIN> – Raspberry Pi PTT gate: only pass audio while this BCM GPIO pin reads high / low (see [Raspberry Pi GPIO](#raspberry-pi-gpio))
* --gpio-cos-high <PIN> / --gpio-cos-low <PIN> – Raspberry Pi COS output: drive this BCM GPIO pin high / low while all gates are open, and to the opposite level otherwise
* --deemphasis [TAU] – apply FM de-emphasis filter to reduce high-frequency hiss from FM demodulation (default `75` µs for Americas/narrowband; use `50` for Europe/Asia)
* --band-pass <LOW> <HIGH> – apply post-gate audio band-pass filtering between two frequencies in Hz before gain/output (example `--band-pass 300 5000`)
* --voice-filter – apply post-gate voice band-pass filtering (`300-3400 Hz`) before gain/output
* --gain <DB> – fixed post-gate gain in dB before recording/stdout (range `-60` to `+60`, default `0`)
* --auto-gain – enable automatic post-gate boost toward target level (applies after gates, before recording/stdout)
* --api-websocket, -w <[HOST:]PORT> – start embedded websocket API server and publish recorder events (example `0.0.0.0:9000`, or just `9000` to listen on all interfaces)
* --mdns [HOSTNAME] – advertise the `--api-websocket` server on the local network as an `_http._tcp` mDNS service named after the stream or `--name`, optionally under its own host name, such as `--mdns shack-radio` (see [Advertising the web interface over mDNS](#advertising-the-web-interface-over-mdns))
* -n,--name <STREAM> – override stream name used in output filenames
* -x,--on-write <PROGRAM> – optional script/program to run each time a WAV is
  written; if {wav} is omitted, the full WAV path is passed as argument 1
* --debug – include Java stack traces when errors are reported; without it, each error is a single line
* -?,--help – display help and exit

Exactly one input source is required: `--url`, `--stdin`, `--pipe-input`, or `--input-dev`.

When using --stdin without --stdin-raw, provide a Java Sound readable stream format (WAV is recommended).

Raw format flags (--stdin-rate, --stdin-channels, --stdin-bits, --stdin-endian, --stdin-unsigned) require --stdin-raw.

`--stdin-endian`, `--stdout-endian`, `--pipe-input-endian`, and `--pipe-output-endian` allow explicit little-endian or big-endian selection per raw mode.

`--endian` sets the shared default byte order used by recording, raw stdin, raw pipe input, raw stdout, and raw pipe output unless a mode-specific override is provided.

`--input-dejitter` adds an input-side jitter buffer so short producer timing gaps (for example, some RTL-SDR pipe bursts) do not immediately create choppy downstream output. Buffered audio is released on a real-time playout clock (overdue audio is caught up immediately), so stalls shorter than the buffer depth are absorbed without starving raw pipe, stdout, or device outputs. Use `0` to pass input straight through with no added latency.

Raw stdout format flags (--stdout-rate, --stdout-channels, --stdout-bits, --stdout-endian, --stdout-unsigned) require --stdout-raw.

`--stdout-pad` requires raw stdout output (`--stdout-raw`) and emits a continuous gapless stream by maintaining a fixed-depth delay buffer (default 500 ms) pre-filled with silence.

`--stdout-pad-delay` sets the delay buffer depth in ms; the output stream is always delayed by this amount but never interrupted, even at startup or during input stalls.

When using --dcs, output PCM bit depth must be 16 (`--bitrate 16` or `--recording-bitrate 16`).

When using --ctcss, output PCM bit depth must be 16 (`--bitrate 16` or `--recording-bitrate 16`).

When using both --dcs and --ctcss, both gates must match for clips to open.

`--gate-hold` adds extra hold time after DCS/CTCSS detection loss to prevent brief weak/noisy decode dropouts from closing the gate immediately (default `0` second).

`--gain` applies fixed post-gate gain (or attenuation) after gate decisions and before recording/stdout output.

`--auto-gain` adds automatic post-gate boost on passing audio frames; it can be combined with `--gain`.

`--deemphasis` applies a standard FM de-emphasis curve (single-pole IIR low-pass) to passing audio frames. FM transmitters boost high frequencies (pre-emphasis) before transmission; de-emphasis reverses this and dramatically reduces high-frequency hiss from RTL-SDR or other FM receivers. The optional argument is the time constant in µs: `75` (default, Americas and narrowband land-mobile radio) or `50` (Europe, Asia). De-emphasis runs before the voice filter and gain stages. Note: if your demodulator already applies de-emphasis (e.g. `rtl_fm -E deemp`), you may not need this option, or you can use both for additional noise reduction.

`--band-pass <LOW> <HIGH>` is the same kind of filter as `--voice-filter` (12 dB/octave on each side) with your own cutoff frequencies. It filters the audio itself and does not need `--iq-mode`; with `--iq-mode` it runs on the demodulated audio. `HIGH` must be below half the audio sample rate (the input rate, or the recording sample rate in IQ mode). To select the width of the I/Q channel before demodulation, use `--iq-bandwidth` instead. Because it runs after the gates, it does not affect DCS/CTCSS detection, and noise outside the band can still open the RMS gate.

`--voice-filter` applies a post-gate voice-focused band-pass (`300-3400 Hz`) to passing audio frames before gain/output.

When using --stdout without -o, recordings are not written to disk (stdout-only mode).

When using --output-dev without -o, recordings are not written to disk (output-dev-only mode).

When using --pipe-output without -o, recordings are not written to disk (pipe-output-only mode).

If `RADIOPIPE_RECORDINGS` is set (and non-empty), it is used as the default recordings directory whenever file recording is enabled and `-o` does not provide a path (including bare `-o`).

On Linux/macOS shells, this value must be exported (for example, `export RADIOPIPE_RECORDINGS=/path`) so child processes like `radio-pipe` can read it.

Examples for `RADIOPIPE_RECORDINGS`:

Linux/macOS (bash):

```bash
export RADIOPIPE_RECORDINGS=/mnt/Media/recordings
./radio-pipe --url http://example.com/stream.mp3
./radio-pipe --url http://example.com/stream.mp3 --stdout -o
```

Windows PowerShell:

```powershell
$env:RADIOPIPE_RECORDINGS = 'D:\Recordings'
.\radio-pipe.exe --url http://example.com/stream.mp3
.\radio-pipe.exe --url http://example.com/stream.mp3 --stdout -o
```

Windows Command Prompt (cmd.exe):

```bat
set RADIOPIPE_RECORDINGS=D:\Recordings
radio-pipe.exe --url http://example.com/stream.mp3
radio-pipe.exe --url http://example.com/stream.mp3 --stdout -o
```

`--stdout` by itself remains stdout-only (no disk writes); adding bare `-o` enables file recording using `$RADIOPIPE_RECORDINGS` (or `./recordings` when unset).

`--pipe-output` by itself remains pipe-output-only (no disk writes); adding bare `-o` enables file recording using `$RADIOPIPE_RECORDINGS` (or `./recordings` when unset).

`--on-write` requires file recording (`-o`) and is ignored in stdout-only mode.

When recording from --url, filenames default to stream metadata (icy-name/x-audiocast-name/ice-name) unless --name is provided. When --url points at another RadioPipe, its stream name is used instead.

WAV files include stream name metadata in the title field.

WAV files written from --url input also include a comment metadata field with the original source URL.

Examples for --on-write:

* -x /usr/local/bin/on-clip-written.sh
* -x "/usr/local/bin/on-clip-written.sh --tag repeater-a" (WAV path is still arg1)
* -x "/usr/bin/python3 /opt/hooks/process_clip.py {wav} --mode fast"

## Build

To compile this project, run:
```bash
$ mvn package
```
from a terminal.

---

# Extras!

### PHP Recordings Browser
![](https://openstatic.org/projects/radio-pipe/recordings_php.png)

`php/recordings.php` provides a web interface for browsing and reviewing recordings.
You only need a PHP-capable web server with these extensions:

* php-zip
* php-json

The page can be moved or renamed. Point it at your recordings directory by setting a config file.

Create `php/config.php` (recommended) with the following variables:
```php
<?php
// Settings
$recordingsRoot = '/mnt/Media/recordings';
$PAGE_TITLE = 'Icecast Stream Recordings';
// End Settings
```

If you are on Windows and want a quick setup, there is an experimental stand-alone package that sets up everything in `%APPDATA%`.

[recordings-browser Installer](https://openstatic.org/projects/radio-pipe/recordings-browser.exe)
You will likely see security warnings because it is a 7zip self-extracting archive.

There is no uninstall, but you can right-click the shortcut, open its location, and delete the folder.

### PHP RTL-SDR Manager
![](https://openstatic.org/projects/radio-pipe/rtlsdr_manager.png)

`php/rtl_sdr.php` is a single-page RTL-SDR control panel + JSON API. It starts and monitors `rtl_fm` pipelines, then routes audio into `radio-pipe` (recording), `ffmpeg` (live Icecast streaming), or both.

It is designed for unattended radio capture setups where you need to tune, monitor, and recover multiple RTL-SDR pipelines from one page.

#### What the page does

* Discovers RTL-SDR dongles (index + serial aware)
* Starts, stops, and retunes active device pipelines
* Supports FM/WBFM/AM/USB/LSB/RAW modes
* Supports optional DCS/CTCSS gating and bias-tee
* Saves streaming server presets, recording upload presets, and reusable templates
* Shows per-device logs in UI and supports log download
* Tracks desired/running state and can auto-restart crashed pipelines with backoff

#### Requirements for `rtl_sdr.php`

* `rtl_fm` (`rtl-sdr` package)
* `radio-pipe` in `PATH` (required for recording and stream conditioning)
* `ffmpeg` in `PATH` (required when stream output is enabled)
* `curl` in `PATH` (required only for After Record upload modes)

#### Quick start

1. Put `php/rtl_sdr.php` on a PHP-capable web server.
2. (Recommended) create `php/config.php` and set your recordings directory:

```php
<?php
$recordingsRoot = '/mnt/Media/recordings';
```

3. Open the page in your browser.

Local test from this repo:

```bash
$ cd php
$ ./server.sh
# then open http://localhost:8000/rtl_sdr.php
```

#### Runtime files created next to `rtl_sdr.php`

* `rtl_sdr_state.json` / `rtl_sdr_desired_state.json` - running and desired device state
* `rtl_sdr_logs/` - per-device launch/runtime logs
* `streaming_servers.json` - saved Icecast targets
* `recording_servers.json` - saved upload targets for after-record actions
* `rtl_sdr_templates.json` - saved templates/presets
* `rtl_sdr_ui_settings.json` - saved per-device UI settings

#### Watchdog and queued retunes (recommended)

Retune actions are queued and applied by watchdog ticks. For unattended operation, install the included systemd timer/service:

```bash
$ sudo ./scripts/install_rtl_sdr_watchdog.sh --endpoint http://127.0.0.1/rtl_sdr.php
```

The installer now embeds the tick script into the installed target path (`--tick-dest`) and runs a preflight endpoint check before creating systemd units.

By default, the watchdog posts `action=list` with `source=<service-name>` on each interval (override with `--action` and `--source`) to process queued retunes and periodic state cleanup.
