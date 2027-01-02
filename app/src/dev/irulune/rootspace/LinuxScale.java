// SPDX-License-Identifier: GPL-3.0-or-later

package dev.irulune.rootspace;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.DisplayMetrics;
import android.util.Log;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import java.io.File;
import java.io.IOException;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;

/**
 * Native HiDPI display scaling for the Arch Linux ARM desktop runtime.
 *
 * <p>Scales fonts, widgets, and cursors via Xft/Xsettings/GTK/Qt/Xvfb DPI without altering the
 * X11 screen resolution or framebuffer coordinates, keeping pointer mapping strictly 1:1.
 * Preferences live under shared preferences "linux" so they survive rootfs reinstalls.
 */
final class LinuxScale {
    private static final String TAG = "RootspaceScale";
    private static final String PREFS = "linux";
    private static final String KEY_SCALE = "display_scale";

    static final int BASE_DPI = 96;
    static final int MIN_DPI = 96;
    static final int MAX_DPI = 192;

    enum Scale {
        AUTO("auto", 0, "Auto"),
        S100("100", 96, "100%"),
        S125("125", 120, "125%"),
        S150("150", 144, "150%"),
        S175("175", 168, "175%"),
        S200("200", 192, "200%");

        final String id;
        /** Fixed DPI for manual overrides, or 0 for {@link #AUTO}. */
        final int dpi;
        final String label;

        Scale(String id, int dpi, String label) {
            this.id = id;
            this.dpi = dpi;
            this.label = label;
        }

        static Scale fromId(String id) {
            if (id != null) {
                for (Scale s : values()) {
                    if (s.id.equals(id)) return s;
                }
            }
            return AUTO;
        }
    }

    private LinuxScale() { }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static Scale get(Context c) {
        return Scale.fromId(prefs(c).getString(KEY_SCALE, Scale.AUTO.id));
    }

    static void set(Context c, Scale scale) {
        prefs(c).edit().putString(KEY_SCALE, scale.id).apply();
    }

    /** Resolves the effective X11/Xft DPI (always clamped to 96..192). */
    static int dpi(Context c, LinuxDesktop.Resolution res) {
        Scale scale = get(c);
        if (scale != Scale.AUTO) {
            return clampDpi(scale.dpi);
        }
        DisplayMetrics dm = c.getResources().getDisplayMetrics();
        int densityDpi = dm != null ? dm.densityDpi : 160;
        return computeAutoDpi(densityDpi, res.width, res.height);
    }

    /**
     * Picks a sane Linux desktop DPI (96, 120, 144, 168, or 192) for AUTO mode.
     *
     * <p>1280x720 always stays at 96 DPI so windows remain usable. Larger resolutions scale up
     * according to Android {@code densityDpi} while ensuring the logical desktop never shrinks
     * below 1280x720 (e.g. a 2400x1080 phone at 420 dpi resolves to 144 DPI; 3200x1440 at
     * 560 dpi resolves to 192 DPI).
     */
    static int computeAutoDpi(int densityDpi, int width, int height) {
        int maxDim = Math.max(width, height);
        int minDim = Math.min(width, height);
        if (densityDpi <= 200) {
            return BASE_DPI;
        }
        // High-DPI phones/tablets at 1280x720 look microscopic at 96 DPI; default to at least 120 DPI.
        if (maxDim <= 1280 || minDim <= 720) {
            return densityDpi >= 320 ? 120 : BASE_DPI;
        }
        float resFactor = Math.min(maxDim / 1280f, minDim / 720f);
        float densityFactor = densityDpi / 240f;
        float raw = Math.min(resFactor, densityFactor);
        // Floor to 0.25x steps so logical desktop stays >= 1280x720.
        int quarters = (int) Math.floor(raw * 4f + 0.001f);
        int dpi = quarters * (BASE_DPI / 4);
        return clampDpi(Math.max(120, dpi));
    }

    static Scale nearestScale(int rawDpi) {
        int d = clampDpi(rawDpi);
        if (d <= 108) return Scale.S100;
        if (d <= 132) return Scale.S125;
        if (d <= 156) return Scale.S150;
        if (d <= 180) return Scale.S175;
        return Scale.S200;
    }

    /** Writes guest configs and triggers instant live DPI reload inside a running session. */
    static void applyLive(Context c, Scale scale) {
        if (c == null) return;
        set(c, scale);
        final int targetDpi = dpi(c, LinuxDesktop.resolution(c));
        final Context app = c.getApplicationContext();
        new Thread(() -> {
            try {
                File home = LinuxMachines.activeHome(app);
                File root = new File(home, "root");
                if (root.isDirectory()) {
                    writeHostConfigs(root, targetDpi);
                }
                File runDir = new File(home, "run");
                if (runDir.isDirectory()) {
                    File tmp = new File(runDir, ".scale.pending.tmp");
                    File dst = new File(runDir, "scale.pending");
                    Files.write(tmp.toPath(), (targetDpi + "\n").getBytes(StandardCharsets.UTF_8));
                    if (!tmp.renameTo(dst)) {
                        Files.write(dst.toPath(), (targetDpi + "\n").getBytes(StandardCharsets.UTF_8));
                        tmp.delete();
                    }
                }
            } catch (IOException e) {
                Log.w(TAG, "Live scale apply failed", e);
            }
        }, "linux-scale-apply").start();
    }

    static int clampDpi(int dpi) {
        if (dpi < MIN_DPI) return MIN_DPI;
        if (dpi > MAX_DPI) return MAX_DPI;
        return dpi;
    }

    static int cursorSize(int dpi) {
        return Math.round(24f * clampDpi(dpi) / BASE_DPI);
    }

    /** Formats a scale factor without trailing zeros, always using US decimal separator. */
    private static String formatFactor(float factor) {
        String s = String.format(Locale.US, "%.2f", factor);
        while (s.contains(".") && (s.endsWith("0") || s.endsWith("."))) {
            s = s.substring(0, s.length() - 1);
        }
        return s.isEmpty() ? "1" : s;
    }

    /** Returns shell export lines configuring GTK, Qt, Xcursor, and Firefox scaling. */
    static String sessionEnv(Context c, LinuxDesktop.Resolution res) {
        return sessionEnv(dpi(c, res));
    }

    /** Returns shell export lines for an already-resolved DPI (clamped to 96..192). */
    static String sessionEnv(int rawDpi) {
        int dpi = clampDpi(rawDpi);
        float factor = dpi / (float) BASE_DPI;
        String factorStr = formatFactor(factor);
        // GTK3/4 GDK_SCALE is integer-only. Match Xfce's WindowScalingFactor (2 at >=144 DPI)
        // and compensate GDK_DPI_SCALE so text stays proportional instead of double-scaled.
        int gdkScale = dpi >= 144 ? 2 : 1;
        String gdkDpiScale = gdkScale == 2 ? formatFactor((dpi / (float) BASE_DPI) / 2f) : "1";
        int cursor = cursorSize(dpi);
        return "# Display scaling (" + dpi + " DPI, " + factorStr + "x; X11 pointer coords stay 1:1).\n"
                + "export GDK_SCALE=" + gdkScale + "\n"
                + "export GDK_DPI_SCALE=" + gdkDpiScale + "\n"
                + "export QT_AUTO_SCREEN_SCALE_FACTOR=0\n"
                + "export QT_SCALE_FACTOR=" + factorStr + "\n"
                + "export QT_FONT_DPI=" + BASE_DPI + "\n"
                + "export XCURSOR_SIZE=" + cursor + "\n"
                + "export MOZ_ENABLE_WAYLAND=0\n"
                + "export MOZ_USE_XINPUT2=1\n"
                + "export CHROMIUM_USER_FLAGS=\"--force-device-scale-factor=" + factorStr + " --disable-gpu-sandbox --no-sandbox --disable-dev-shm-usage\"\n";
    }

    /**
     * Writes/updates {@code /root/.Xresources}, Xfce {@code xsettings.xml}, Chromium flags, and
     * Firefox {@code user.js} (HiDPI + PRoot performance) from the Android host side so boot does
     * not fork extra tools through PRoot.
     */
    static void writeHostConfigs(File root, int rawDpi) throws IOException {
        int dpi = clampDpi(rawDpi);
        String factorStr = formatFactor(dpi / (float) BASE_DPI);
        writeXresources(new File(root, "root/.Xresources"), dpi);
        writeXfceXsettings(new File(root, "root/.config/xfce4/xfconf/xfce-perchannel-xml/xsettings.xml"), dpi);
        writeBrowserConfigs(new File(root, "root"), factorStr);

        // If a non-root user home is already seeded, keep its configs in sync without touching fonts.
        File userFile = new File(root, "var/lib/rootspace/user");
        if (userFile.isFile()) {
            String user = new String(Files.readAllBytes(userFile.toPath()), StandardCharsets.UTF_8).trim();
            if (user.matches("[a-z_][a-z0-9_-]{0,31}") && !"root".equals(user)) {
                File userHome = new File(root, "home/" + user);
                if (userHome.isDirectory()) {
                    writeXfceXsettings(new File(userHome,
                            ".config/xfce4/xfconf/xfce-perchannel-xml/xsettings.xml"), dpi);
                    writeBrowserConfigs(userHome, factorStr);
                }
            }
        }
    }

    private static void writeBrowserConfigs(File homeDir, String factorStr) throws IOException {
        // Chromium / Ungoogled-Chromium / Brave flags
        File cfgDir = new File(homeDir, ".config");
        if (!cfgDir.exists()) cfgDir.mkdirs();
        String flags = "--force-device-scale-factor=" + factorStr + "\n"
                + "--disable-gpu-sandbox\n"
                + "--no-sandbox\n"
                + "--disable-dev-shm-usage\n";
        LinuxInstaller.writeIfChanged(new File(cfgDir, "chromium-flags.conf"), flags);

        // Firefox HiDPI + PRoot performance user.js for existing profiles
        File mozDir = new File(homeDir, ".mozilla/firefox");
        if (!mozDir.isDirectory()) return;
        File[] children = mozDir.listFiles();
        if (children == null) return;
        String userJs = "// Managed by Rootspace (HiDPI scaling + PRoot video/memory tuning)\n"
                + "user_pref(\"layout.css.devPixelsPerPx\", \"" + factorStr + "\");\n"
                + "user_pref(\"dom.ipc.processCount\", 2);\n"
                + "user_pref(\"gfx.webrender.software.opengl\", false);\n"
                + "user_pref(\"media.hardware-video-decoding.enabled\", false);\n"
                + "user_pref(\"browser.sessionstore.interval\", 60000);\n";
        for (File child : children) {
            if (child.isDirectory() && new File(child, "prefs.js").isFile()) {
                LinuxInstaller.writeIfChanged(new File(child, "user.js"), userJs);
            }
        }
    }

    private static void writeXresources(File file, int dpi) throws IOException {
        File parent = file.getParentFile();
        if (parent != null) parent.mkdirs();

        Map<String, String> managed = new LinkedHashMap<>();
        managed.put("Xft.dpi", String.valueOf(dpi));
        managed.put("Xft.antialias", "1");
        managed.put("Xft.hinting", "1");
        managed.put("Xft.hintstyle", "hintslight");
        managed.put("Xcursor.size", String.valueOf(cursorSize(dpi)));

        StringBuilder out = new StringBuilder(256);
        Map<String, Boolean> written = new LinkedHashMap<>();
        for (String key : managed.keySet()) {
            written.put(key, Boolean.FALSE);
        }

        if (file.isFile()) {
            String existing = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            String[] lines = existing.split("\n", -1);
            for (int i = 0; i < lines.length; i++) {
                String line = lines[i];
                if (i == lines.length - 1 && line.isEmpty()) continue;
                int colon = line.indexOf(':');
                String matchedKey = null;
                if (colon > 0) {
                    String candidate = line.substring(0, colon).trim();
                    if (managed.containsKey(candidate)) {
                        matchedKey = candidate;
                    }
                }
                if (matchedKey != null) {
                    if (!Boolean.TRUE.equals(written.get(matchedKey))) {
                        out.append(matchedKey).append(": ").append(managed.get(matchedKey)).append('\n');
                        written.put(matchedKey, Boolean.TRUE);
                    }
                } else {
                    out.append(line).append('\n');
                }
            }
        }

        for (Map.Entry<String, String> entry : managed.entrySet()) {
            if (!Boolean.TRUE.equals(written.get(entry.getKey()))) {
                out.append(entry.getKey()).append(": ").append(entry.getValue()).append('\n');
            }
        }

        LinuxInstaller.writeIfChanged(file, out.toString());
    }

    private static void writeXfceXsettings(File file, int dpi) throws IOException {
        File parent = file.getParentFile();
        if (parent != null) parent.mkdirs();
        String dpiStr = String.valueOf(dpi);
        int winScale = dpi >= 144 ? 2 : 1;
        String winScaleStr = String.valueOf(winScale);
        String cursorStr = String.valueOf(cursorSize(dpi));

        if (!file.isFile()) {
            String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                    + "<channel name=\"xsettings\" version=\"1.0\">\n"
                    + "  <property name=\"Xft\" type=\"empty\">\n"
                    + "    <property name=\"DPI\" type=\"int\" value=\"" + dpiStr + "\"/>\n"
                    + "    <property name=\"Antialias\" type=\"int\" value=\"1\"/>\n"
                    + "    <property name=\"Hinting\" type=\"int\" value=\"1\"/>\n"
                    + "    <property name=\"HintStyle\" type=\"string\" value=\"hintslight\"/>\n"
                    + "  </property>\n"
                    + "  <property name=\"Gdk\" type=\"empty\">\n"
                    + "    <property name=\"WindowScalingFactor\" type=\"int\" value=\"" + winScaleStr + "\"/>\n"
                    + "  </property>\n"
                    + "  <property name=\"Gtk\" type=\"empty\">\n"
                    + "    <property name=\"CursorThemeSize\" type=\"int\" value=\"" + cursorStr + "\"/>\n"
                    + "  </property>\n"
                    + "</channel>\n";
            LinuxInstaller.writeIfChanged(file, xml);
            return;
        }

        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(false);
            factory.setExpandEntityReferences(false);
            try {
                factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            } catch (Exception ignored) { }
            DocumentBuilder builder = factory.newDocumentBuilder();
            Document doc = builder.parse(file);
            Element channel = doc.getDocumentElement();
            if (channel == null || !"channel".equals(channel.getTagName())) {
                return;
            }

            boolean changed = false;
            changed |= setIntProperty(doc, channel, "Xft", "DPI", dpiStr);
            changed |= setIntProperty(doc, channel, "Gdk", "WindowScalingFactor", winScaleStr);
            changed |= setIntProperty(doc, channel, "Gtk", "CursorThemeSize", cursorStr);
            if (!changed) return;

            Transformer transformer = TransformerFactory.newInstance().newTransformer();
            transformer.setOutputProperty(OutputKeys.ENCODING, "UTF-8");
            transformer.setOutputProperty(OutputKeys.INDENT, "yes");
            StringWriter sw = new StringWriter();
            transformer.transform(new DOMSource(doc), new StreamResult(sw));
            String updated = sw.toString();
            if (!updated.endsWith("\n")) updated += "\n";
            LinuxInstaller.writeIfChanged(file, updated);
        } catch (Exception e) {
            // Never clobber an existing user-edited or malformed xsettings.xml.
            Log.w(TAG, "Skipping Xft/DPI update for " + file, e);
        }
    }

    private static boolean setIntProperty(Document doc, Element channel, String groupName,
                                          String propName, String value) {
        Element group = findChildProperty(channel, groupName);
        if (group == null) {
            group = doc.createElement("property");
            group.setAttribute("name", groupName);
            group.setAttribute("type", "empty");
            channel.appendChild(group);
        }
        Element prop = findChildProperty(group, propName);
        if (prop != null) {
            if ("int".equals(prop.getAttribute("type")) && value.equals(prop.getAttribute("value"))) {
                return false;
            }
            prop.setAttribute("type", "int");
            prop.setAttribute("value", value);
            return true;
        }
        prop = doc.createElement("property");
        prop.setAttribute("name", propName);
        prop.setAttribute("type", "int");
        prop.setAttribute("value", value);
        group.appendChild(prop);
        return true;
    }

    private static Element findChildProperty(Element parent, String name) {
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node n = children.item(i);
            if (n.getNodeType() == Node.ELEMENT_NODE) {
                Element el = (Element) n;
                if ("property".equals(el.getTagName()) && name.equals(el.getAttribute("name"))) {
                    return el;
                }
            }
        }
        return null;
    }
}
