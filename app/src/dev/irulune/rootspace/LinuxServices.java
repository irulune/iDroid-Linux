// SPDX-License-Identifier: GPL-3.0-or-later

package dev.irulune.rootspace;

import java.io.File;
import java.io.IOException;

/** The session script's part that stands in for hardware: sound and power. */
final class LinuxServices {
    private LinuxServices() { }

    /**
     * Writes static power wrappers and D-Bus system config from the Android host side
     * so boot does not fork ~10 shell commands through PRoot on every launch.
     */
    static void writeHostFiles(File root) throws IOException {
        File localBin = new File(root, "usr/local/bin");
        localBin.mkdirs();
        writeScript(new File(localBin, "poweroff"),
                "#!/bin/sh\necho poweroff > /run/rootspace/power\n");
        writeScript(new File(localBin, "reboot"),
                "#!/bin/sh\necho reboot > /run/rootspace/power\n");
        writeScript(new File(localBin, "shutdown"),
                "#!/bin/sh\n"
                + "for a in \"$@\"; do case \"$a\" in\n"
                + "  -r|--reboot) exec /usr/local/bin/reboot ;;\n"
                + "  -c|--help) exit 0 ;;\n"
                + "esac; done\n"
                + "exec /usr/local/bin/poweroff\n");

        File busDir = new File(root, "etc/rootspace");
        busDir.mkdirs();
        LinuxInstaller.writeIfChanged(new File(busDir, "bus.conf"),
                "<busconfig>\n"
                + "  <listen>unix:path=/run/dbus/system_bus_socket</listen>\n"
                + "  <policy context=\"default\">\n"
                + "    <allow user=\"*\"/><allow own=\"*\"/>\n"
                + "    <allow send_destination=\"*\"/><allow receive_sender=\"*\"/>\n"
                + "  </policy>\n"
                + "</busconfig>\n");
        File etcDir = new File(root, "etc");
        etcDir.mkdirs();
        LinuxInstaller.writeIfChanged(new File(etcDir, "asound.conf"),
                "pcm.!default { type pulse }\nctl.!default { type pulse }\n");
        writeScript(new File(localBin, "rootspace-volume"),
                "#!/bin/sh\n"
                + "# Reads or sets Android STREAM_MUSIC volume via the Rootspace bridge.\n"
                + "if [ $# -eq 0 ]; then\n"
                + "  if [ -r /run/rootspace/volume ]; then\n"
                + "    read -r PCT MUTED < /run/rootspace/volume\n"
                + "    [ \"$MUTED\" = \"1\" ] && echo \"${PCT}% (muted)\" || echo \"${PCT}%\"\n"
                + "  else\n"
                + "    echo \"Volume bridge not running.\"\n"
                + "  fi\n"
                + "  exit 0\n"
                + "fi\n"
                + "printf '%s\\n' \"$1\" > /run/rootspace/volume.set\n");
        writeScript(new File(localBin, "rootspace-wifi"),
                "#!/bin/sh\n"
                + "# Displays live Android Wi-Fi state & nearby networks (read-only bridge).\n"
                + "F=/run/rootspace/wifi.json\n"
                + "if [ ! -r \"$F\" ]; then echo \"Wi-Fi bridge not available.\"; exit 1; fi\n"
                + "if [ \"${1:-}\" = \"json\" ]; then cat \"$F\"; exit 0; fi\n"
                + "python3 - <<'PY' 2>/dev/null || cat \"$F\"\n"
                + "import json\n"
                + "d = json.load(open('/run/rootspace/wifi.json'))\n"
                + "if not d.get('enabled'):\n"
                + "    print('Wi-Fi: Off (managed by Android)')\n"
                + "elif d.get('connected'):\n"
                + "    print(f\"Connected: {d.get('ssid','Android Wi-Fi')} ({d.get('security','')}, {d.get('band','')}, {d.get('link_speed_mbps',0)} Mbps, {d.get('rssi',0)} dBm)\")\n"
                + "    if d.get('ip'): print(f\"IP: {d['ip']}\")\n"
                + "else:\n"
                + "    print('Wi-Fi: Enabled, not connected')\n"
                + "nets = d.get('networks') or []\n"
                + "if nets:\n"
                + "    print('Nearby networks:')\n"
                + "    for n in nets:\n"
                + "        mark = '*' if n.get('connected') else ' '\n"
                + "        print(f\"  {mark} {n.get('ssid','')}  [{n.get('bars',0)}/4] {n.get('rssi',0)} dBm  {n.get('band','')}  {n.get('security','')}\")\n"
                + "elif not d.get('location_permission'):\n"
                + "    print('Grant Location permission in Android to see SSID names and nearby scans.')\n"
                + "PY\n");
    }

    private static void writeScript(File file, String content) throws IOException {
        if (LinuxInstaller.writeIfChanged(file, content)) {
            LinuxInstaller.tryChmod(file.getPath(), 0755);
        }
    }

    static String script() {
        return String.join("\n",
            "# Power: private system bus + logind stand-in (static wrappers written on host).",
            "rm -f /run/rootspace/power /run/dbus/system_bus_socket",
            "mkdir -p /run/dbus /run/systemd/seats",
            "export DBUS_SYSTEM_BUS_ADDRESS=unix:path=/run/dbus/system_bus_socket",
            "if dbus-daemon --config-file=/etc/rootspace/bus.conf --fork --nopidfile; then",
            "  \"$BRIDGE\" --logind &",
            "fi",
            "# Sound: export socket immediately; start PulseAudio async with world-accessible socket and pipe sink.",
            "export PULSE_SERVER=unix:/tmp/pulse-native",
            "mkdir -p /root/.config/pulse",
            "printf 'default-server = unix:/tmp/pulse-native\\nautospawn = no\\n' > /root/.config/pulse/client.conf",
            "if command -v pulseaudio >/dev/null 2>&1; then",
            "  (",
            "    rm -f /tmp/pulse-native /run/rootspace/audio.fifo",
            "    mkfifo -m 0666 /run/rootspace/audio.fifo 2>/dev/null || true",
            "    pulseaudio -n --log-level=error --daemonize=no --exit-idle-time=-1 --use-pid-file=no --disable-shm=yes \\",
            "      -L \"module-pipe-sink sink_name=rootspace file=/run/rootspace/audio.fifo format=s16le rate=48000 channels=2 use_system_clock_for_timing=yes\" \\",
            "      -L \"module-native-protocol-unix auth-anonymous=1 socket=/tmp/pulse-native auth-cookie-enabled=0\" </dev/null &",
            "    _PAPID=$!",
            "    for _ in $(seq 1 40); do [ -S /tmp/pulse-native ] && break; sleep 0.1; done",
            "    chmod 0666 /tmp/pulse-native /run/rootspace/audio.fifo 2>/dev/null || true",
            "    command -v pactl >/dev/null 2>&1 && pactl set-default-sink rootspace 2>/dev/null || true",
            "    wait \"$_PAPID\"",
            "  ) &",
            "else",
            "  pacman -S --noconfirm --needed pulseaudio pulseaudio-alsa || echo \"sound: install failed\"",
            "  if command -v pulseaudio >/dev/null 2>&1; then",
            "    rm -f /tmp/pulse-native /run/rootspace/audio.fifo",
            "    mkfifo -m 0666 /run/rootspace/audio.fifo 2>/dev/null || true",
            "    pulseaudio -n --log-level=error --daemonize=no --exit-idle-time=-1 --use-pid-file=no --disable-shm=yes \\",
            "      -L \"module-pipe-sink sink_name=rootspace file=/run/rootspace/audio.fifo format=s16le rate=48000 channels=2 use_system_clock_for_timing=yes\" \\",
            "      -L \"module-native-protocol-unix auth-anonymous=1 socket=/tmp/pulse-native auth-cookie-enabled=0\" </dev/null &",
            "  fi",
            "fi",
            "") + "\n";
    }
}
