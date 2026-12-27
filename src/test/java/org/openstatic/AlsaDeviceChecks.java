package org.openstatic;

import org.openstatic.AlsaDevice.Direction;

import javax.sound.sampled.AudioFormat;
import java.io.IOException;
import java.util.List;

/** Run with: mvn -q test-compile && java -cp target/classes:target/test-classes org.openstatic.AlsaDeviceChecks */
public final class AlsaDeviceChecks {
    private static final String LISTING = String.join("\n",
            "**** List of CAPTURE Hardware Devices ****",
            "card 0: PCH [HDA Intel PCH], device 0: ALC257 Analog [ALC257 Analog]",
            "  Subdevices: 1/1",
            "  Subdevice #0: subdevice #0",
            "card 2: Device [USB PnP [v2] Sound Device], device 3: USB Audio [USB Audio]",
            "  Subdevices: 0/1");
    private static final String PCM_LISTING = "null\n    Discard all samples\ndefault\npulse\n    PulseAudio Sound Server\n";

    public static void main(String[] args) throws IOException {
        List<AlsaDevice> devices = AlsaDevice.parseList(Direction.CAPTURE, LISTING);
        require(devices.size() == 2, "Device count: " + devices.size());
        requireName("PCH [plughw:0,0]", "0");
        requireName("Device [plughw:2,3]", "1");
        requireName("Device [plughw:2,3]", "device [PLUGHW:2,3]");
        requireName("Device [plughw:2,3]", "usb");
        require(devices.get(1).getDescription().equals("USB PnP [v2] Sound Device, USB Audio, USB Audio"),
                "Description: " + devices.get(1).getDescription());

        requireName("pulse", "pulse");
        requireName("hw:0,0", "hw:0,0");
        requireRejected("2");
        requireRejected("99999999999");
        requireRejected("missing");

        requireFormat("S16_LE", 16, true, false);
        requireFormat("S16_BE", 16, true, true);
        requireFormat("S24_3LE", 24, true, false);
        requireFormat("U8", 8, false, false);
    }

    private static AlsaDevice resolve(String selector) throws IOException {
        return AlsaDevice.resolve(Direction.CAPTURE, selector, AlsaDevice.parseList(Direction.CAPTURE, LISTING),
                AlsaDevice.pcmNames(PCM_LISTING));
    }

    private static void requireName(String expected, String selector) throws IOException {
        String actual = resolve(selector).getName();
        require(expected.equals(actual), selector + " resolved to " + actual);
    }

    private static void requireRejected(String selector) {
        try {
            throw new AssertionError(selector + " resolved to " + resolve(selector));
        } catch (IOException expected) {
            // No such device.
        }
    }

    private static void requireFormat(String expected, int bits, boolean signed, boolean bigEndian) throws IOException {
        String actual = AlsaDevice.formatName(new AudioFormat(8000, bits, 1, signed, bigEndian));
        require(expected.equals(actual), bits + "-bit format: " + actual);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
