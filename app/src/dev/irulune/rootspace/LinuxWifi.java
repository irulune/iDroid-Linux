// SPDX-License-Identifier: GPL-3.0-or-later

package dev.irulune.rootspace;

import android.Manifest;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.provider.Settings;

import java.io.File;
import java.io.IOException;
import java.net.Inet4Address;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Android-backed Wi-Fi status and scan bridge for Linux sessions.
 *
 * <p>Unrooted Android cannot load kernel Wi-Fi drivers ({@code mac80211}/{@code nl80211}),
 * so this mirrors the device's real {@link WifiManager} and {@link ConnectivityManager}
 * state into {@code /run/rootspace/wifi.json} and the Rootspace overlay UI.
 */
final class LinuxWifi {
    private static final int MAX_NETWORKS = 24;

    static final class NetworkEntry {
        final String ssid;
        final int rssi;
        final int bars;
        final int frequencyMhz;
        final String security;
        final boolean connected;

        NetworkEntry(String ssid, int rssi, int bars, int frequencyMhz,
                     String security, boolean connected) {
            this.ssid = ssid;
            this.rssi = rssi;
            this.bars = bars;
            this.frequencyMhz = frequencyMhz;
            this.security = security;
            this.connected = connected;
        }
    }

    static final class Snapshot {
        final boolean enabled;
        final boolean connected;
        final boolean hasLocationPermission;
        final String ssid;
        final int rssi;
        final int bars;
        final int linkSpeedMbps;
        final int frequencyMhz;
        final String ipAddress;
        final String security;
        final List<NetworkEntry> nearby;

        Snapshot(boolean enabled, boolean connected, boolean hasLocationPermission,
                 String ssid, int rssi, int bars, int linkSpeedMbps, int frequencyMhz,
                 String ipAddress, String security, List<NetworkEntry> nearby) {
            this.enabled = enabled;
            this.connected = connected;
            this.hasLocationPermission = hasLocationPermission;
            this.ssid = ssid;
            this.rssi = rssi;
            this.bars = bars;
            this.linkSpeedMbps = linkSpeedMbps;
            this.frequencyMhz = frequencyMhz;
            this.ipAddress = ipAddress;
            this.security = security;
            this.nearby = nearby;
        }
    }

    private static Context appCtx;
    private static BroadcastReceiver receiver;
    private static volatile boolean running;

    private LinuxWifi() { }

    static boolean hasLocationPermission(Context c) {
        return c != null
                && c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    static void openWifiSettings(Context c) {
        Intent i = new Intent(Settings.ACTION_WIFI_SETTINGS);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            c.startActivity(i);
        } catch (ActivityNotFoundException ignored) { }
    }

    static synchronized void start(Context c) {
        if (running) {
            publish(c);
            return;
        }
        appCtx = c.getApplicationContext();
        running = true;
        receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                publishAsync(ctx);
            }
        };
        try {
            IntentFilter f = new IntentFilter();
            f.addAction(WifiManager.WIFI_STATE_CHANGED_ACTION);
            f.addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION);
            f.addAction(WifiManager.RSSI_CHANGED_ACTION);
            f.addAction(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION);
            if (Build.VERSION.SDK_INT >= 33) {
                appCtx.registerReceiver(receiver, f, Context.RECEIVER_NOT_EXPORTED);
            } else {
                appCtx.registerReceiver(receiver, f);
            }
        } catch (Throwable ignored) { }
        publishAsync(appCtx);
    }

    static synchronized void stop() {
        running = false;
        if (appCtx != null && receiver != null) {
            try {
                appCtx.unregisterReceiver(receiver);
            } catch (Throwable ignored) { }
        }
        receiver = null;
    }

    static void publishAsync(Context c) {
        final Context app = c.getApplicationContext();
        new Thread(() -> publish(app), "linux-wifi").start();
    }

    static void triggerScan(Context c) {
        if (!hasLocationPermission(c)) return;
        try {
            WifiManager wm = (WifiManager) c.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null && wm.isWifiEnabled()) {
                wm.startScan();
            }
        } catch (Throwable ignored) { }
    }

    @SuppressWarnings("deprecation")
    static Snapshot snapshot(Context c) {
        boolean perm = hasLocationPermission(c);
        WifiManager wm = (WifiManager) c.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
        boolean enabled = false;
        boolean connected = false;
        String ssid = "";
        int rssi = -127;
        int bars = 0;
        int speed = 0;
        int freq = 0;
        String ip = "";
        String sec = "Unknown";

        try {
            if (wm != null) enabled = wm.isWifiEnabled();
        } catch (Throwable ignored) { }

        WifiInfo info = null;
        if (cm != null) {
            try {
                Network active = cm.getActiveNetwork();
                if (active != null) {
                    NetworkCapabilities caps = cm.getNetworkCapabilities(active);
                    if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        connected = true;
                        if (Build.VERSION.SDK_INT >= 29 && caps.getTransportInfo() instanceof WifiInfo) {
                            info = (WifiInfo) caps.getTransportInfo();
                        }
                        LinkProperties lp = cm.getLinkProperties(active);
                        if (lp != null) {
                            for (LinkAddress la : lp.getLinkAddresses()) {
                                if (la.getAddress() instanceof Inet4Address) {
                                    ip = la.getAddress().getHostAddress();
                                    break;
                                }
                            }
                        }
                    }
                }
            } catch (Throwable ignored) { }
        }
        if (info == null && wm != null && connected) {
            try {
                info = wm.getConnectionInfo();
            } catch (Throwable ignored) { }
        }
        if (info != null) {
            rssi = info.getRssi();
            bars = WifiManager.calculateSignalLevel(rssi, 5);
            speed = Math.max(0, info.getLinkSpeed());
            freq = Math.max(0, info.getFrequency());
            String rawSsid = info.getSSID();
            if (rawSsid != null && !rawSsid.isEmpty() && !"<unknown ssid>".equals(rawSsid)) {
                ssid = stripQuotes(rawSsid);
            } else {
                ssid = "Android Wi-Fi";
            }
            if (Build.VERSION.SDK_INT >= 31) {
                sec = securityLabel(info.getCurrentSecurityType());
            }
        } else if (connected) {
            ssid = "Android Wi-Fi";
        }

        List<NetworkEntry> nearby = new ArrayList<>();
        if (perm && wm != null && enabled) {
            try {
                List<ScanResult> results = wm.getScanResults();
                if (results != null) {
                    Map<String, ScanResult> best = new LinkedHashMap<>();
                    for (ScanResult sr : results) {
                        String name = sr.SSID == null ? "" : sr.SSID.trim();
                        if (name.isEmpty()) continue;
                        ScanResult prev = best.get(name);
                        if (prev == null || sr.level > prev.level) best.put(name, sr);
                    }
                    List<ScanResult> sorted = new ArrayList<>(best.values());
                    Collections.sort(sorted, Comparator.comparingInt((ScanResult s) -> s.level).reversed());
                    for (int i = 0; i < sorted.size() && i < MAX_NETWORKS; i++) {
                        ScanResult sr = sorted.get(i);
                        boolean cur = connected && sr.SSID.equals(ssid);
                        nearby.add(new NetworkEntry(
                                sr.SSID,
                                sr.level,
                                WifiManager.calculateSignalLevel(sr.level, 5),
                                sr.frequency,
                                capsSecurity(sr.capabilities),
                                cur));
                    }
                }
            } catch (Throwable ignored) { }
        }

        return new Snapshot(enabled, connected, perm, ssid, rssi, bars, speed, freq, ip, sec, nearby);
    }

    static void publish(Context c) {
        File runDir = new File(LinuxMachines.activeHome(c), "run");
        if (!runDir.isDirectory() && !runDir.mkdirs()) return;
        Snapshot s = snapshot(c);
        String json = toJson(s);
        File out = new File(runDir, "wifi.json");
        File tmp = new File(runDir, "wifi.json.tmp");
        try {
            Files.write(tmp.toPath(), json.getBytes(StandardCharsets.UTF_8));
            if (!tmp.renameTo(out)) {
                Files.write(out.toPath(), json.getBytes(StandardCharsets.UTF_8));
                tmp.delete();
            }
        } catch (IOException ignored) { }
    }

    static String bandLabel(int freqMhz) {
        if (freqMhz >= 5925) return "6 GHz";
        if (freqMhz >= 4900) return "5 GHz";
        if (freqMhz >= 2400) return "2.4 GHz";
        return "";
    }

    private static String stripQuotes(String s) {
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            return s.substring(1, s.length() - 1);
        }
        return s;
    }

    private static String capsSecurity(String caps) {
        if (caps == null) return "Open";
        if (caps.contains("SAE")) return "WPA3";
        if (caps.contains("EAP")) return "Enterprise";
        if (caps.contains("PSK") || caps.contains("WPA2") || caps.contains("WPA")) return "WPA2";
        if (caps.contains("WEP")) return "WEP";
        return "Open";
    }

    private static String securityLabel(int type) {
        switch (type) {
            case 0: return "Open";
            case 1: return "WEP";
            case 2: return "WPA2";
            case 3: return "Enterprise";
            case 4: return "WPA3";
            case 6: return "Enhanced Open";
            default: return "Secured";
        }
    }

    private static String esc(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 4);
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '\\' || ch == '\"') sb.append('\\').append(ch);
            else if (ch >= 0x20) sb.append(ch);
        }
        return sb.toString();
    }

    private static String toJson(Snapshot s) {
        StringBuilder sb = new StringBuilder(512);
        sb.append("{\n")
                .append("  \"backend\": \"android-wifi-bridge\",\n")
                .append("  \"enabled\": ").append(s.enabled).append(",\n")
                .append("  \"connected\": ").append(s.connected).append(",\n")
                .append("  \"location_permission\": ").append(s.hasLocationPermission).append(",\n")
                .append("  \"ssid\": \"").append(esc(s.ssid)).append("\",\n")
                .append("  \"rssi\": ").append(s.rssi).append(",\n")
                .append("  \"bars\": ").append(s.bars).append(",\n")
                .append("  \"link_speed_mbps\": ").append(s.linkSpeedMbps).append(",\n")
                .append("  \"frequency_mhz\": ").append(s.frequencyMhz).append(",\n")
                .append("  \"band\": \"").append(esc(bandLabel(s.frequencyMhz))).append("\",\n")
                .append("  \"ip\": \"").append(esc(s.ipAddress)).append("\",\n")
                .append("  \"security\": \"").append(esc(s.security)).append("\",\n")
                .append("  \"networks\": [\n");
        for (int i = 0; i < s.nearby.size(); i++) {
            NetworkEntry n = s.nearby.get(i);
            sb.append("    {\"ssid\":\"").append(esc(n.ssid))
                    .append("\",\"rssi\":").append(n.rssi)
                    .append(",\"bars\":").append(n.bars)
                    .append(",\"freq_mhz\":").append(n.frequencyMhz)
                    .append(",\"band\":\"").append(esc(bandLabel(n.frequencyMhz)))
                    .append("\",\"security\":\"").append(esc(n.security))
                    .append("\",\"connected\":").append(n.connected).append("}");
            if (i + 1 < s.nearby.size()) sb.append(",");
            sb.append("\n");
        }
        sb.append("  ]\n}\n");
        return sb.toString();
    }
}
