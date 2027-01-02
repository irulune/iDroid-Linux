// SPDX-License-Identifier: GPL-3.0-or-later

package dev.irulune.rootspace;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Machine profile store for Arch Linux ARM guests.
 *
 * <p>Each machine owns its own isolated {@code root/}, {@code run/}, {@code tmp/}, and
 * {@code .installed} marker under {@code files/linux/arch/machines/<id>/} (the legacy
 * {@code "default"} machine stays at {@code files/linux/arch/} for seamless upgrades).
 * Activating a profile writes its settings into {@code "linux"} SharedPreferences consumed by
 * {@link LinuxDesktop}, {@link LinuxScale}, {@link LinuxInstaller}, and {@link LinuxRuntime}.
 */
final class LinuxMachines {
    private static final String STORE = "linux_machines";
    private static final String KEY_LIST = "list";
    private static final String KEY_ACTIVE = "active_id";

    static final class Machine {
        final String id;
        String name;
        String envId;
        String resId;
        String scaleId;
        int fpsCap;
        boolean waylandHost;

        Machine(String id, String name, String envId, String resId, String scaleId,
                int fpsCap, boolean waylandHost) {
            this.id = id;
            this.name = name;
            this.envId = envId;
            this.resId = resId;
            this.scaleId = scaleId;
            this.fpsCap = fpsCap;
            this.waylandHost = waylandHost;
        }

        LinuxDesktop.Environment env() {
            return LinuxDesktop.Environment.fromId(envId);
        }

        LinuxDesktop.Resolution res() {
            return LinuxDesktop.Resolution.fromId(resId);
        }

        LinuxScale.Scale scale() {
            return LinuxScale.Scale.fromId(scaleId);
        }

        Machine copy(String newId, String newName) {
            return new Machine(newId, newName, envId, resId, scaleId, fpsCap, waylandHost);
        }

        JSONObject toJson() throws JSONException {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("name", name);
            o.put("env", envId);
            o.put("res", resId);
            o.put("scale", scaleId);
            o.put("fps_cap", fpsCap);
            o.put("wayland", waylandHost);
            return o;
        }

        static Machine fromJson(JSONObject o) {
            String id = o.optString("id", "").trim();
            if (id.isEmpty()) return null;
            return new Machine(
                    id,
                    o.optString("name", "Arch Machine"),
                    o.optString("env", LinuxDesktop.Environment.XFCE.id),
                    o.optString("res", LinuxDesktop.Resolution.HD.id),
                    o.optString("scale", LinuxScale.Scale.AUTO.id),
                    o.optInt("fps_cap", 0),
                    o.optBoolean("wayland", false));
        }
    }

    static final class Preset {
        final String title;
        final String subtitle;
        final String defaultName;
        final LinuxDesktop.Environment env;
        final LinuxDesktop.Resolution res;
        final LinuxScale.Scale scale;
        final int fpsCap;
        final boolean waylandHost;

        Preset(String title, String subtitle, String defaultName,
               LinuxDesktop.Environment env, LinuxDesktop.Resolution res,
               LinuxScale.Scale scale, int fpsCap, boolean waylandHost) {
            this.title = title;
            this.subtitle = subtitle;
            this.defaultName = defaultName;
            this.env = env;
            this.res = res;
            this.scale = scale;
            this.fpsCap = fpsCap;
            this.waylandHost = waylandHost;
        }
    }

    static final Preset[] PRESETS = {
            new Preset("Fast Tablet", "Xfce 4 · 1280×800 · 100%", "Fast Tablet",
                    LinuxDesktop.Environment.XFCE, LinuxDesktop.Resolution.WXGA,
                    LinuxScale.Scale.S100, 0, false),
            new Preset("Balanced", "Xfce 4 · 1600×900 · Auto scale", "Balanced Arch",
                    LinuxDesktop.Environment.XFCE, LinuxDesktop.Resolution.HD_PLUS,
                    LinuxScale.Scale.AUTO, 0, false),
            new Preset("Wayland Tiling", "Sway · 1280×800 · Wayland host", "Sway Box",
                    LinuxDesktop.Environment.SWAY, LinuxDesktop.Resolution.WXGA,
                    LinuxScale.Scale.S100, 0, true),
            new Preset("Sharp Desktop", "Xfce 4 · 1920×1200 · 125%", "Sharp Desktop",
                    LinuxDesktop.Environment.XFCE, LinuxDesktop.Resolution.WUXGA,
                    LinuxScale.Scale.S125, 0, false),
    };

    private LinuxMachines() { }

    private static SharedPreferences store(Context c) {
        return c.getSharedPreferences(STORE, Context.MODE_PRIVATE);
    }

    private static SharedPreferences linuxPrefs(Context c) {
        return c.getSharedPreferences("linux", Context.MODE_PRIVATE);
    }

    private static String newId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static Machine seedFromPrefs(Context c) {
        SharedPreferences lp = linuxPrefs(c);
        String name = lp.getString("machine", "").trim();
        if (name.isEmpty()) name = "Arch Machine";
        return new Machine(
                "default",
                name,
                LinuxDesktop.environment(c).id,
                lp.getString(LinuxDesktop.KEY_RES, LinuxDesktop.Resolution.HD.id),
                LinuxScale.get(c).id,
                lp.getInt(LinuxDesktop.KEY_FPS_CAP, 0),
                LinuxDesktop.waylandHost(c));
    }

    static List<Machine> list(Context c) {
        SharedPreferences sp = store(c);
        String raw = sp.getString(KEY_LIST, "");
        List<Machine> out = new ArrayList<>();
        if (!raw.isEmpty()) {
            try {
                JSONArray arr = new JSONArray(raw);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    Machine m = Machine.fromJson(o);
                    if (m != null) out.add(m);
                }
            } catch (JSONException ignored) { }
        }
        if (out.isEmpty()) {
            Machine seeded = seedFromPrefs(c);
            out.add(seeded);
            save(c, out, seeded.id);
        }
        return out;
    }

    static String activeId(Context c) {
        List<Machine> all = list(c);
        String id = store(c).getString(KEY_ACTIVE, "");
        for (Machine m : all) {
            if (m.id.equals(id)) return id;
        }
        String fallback = all.get(0).id;
        store(c).edit().putString(KEY_ACTIVE, fallback).apply();
        return fallback;
    }

    /** Copies the currently active machine's values into the runtime {@code "linux"} prefs. */
    static void activate(Context c, Machine m) {
        if (c == null || m == null) return;
        SharedPreferences lp = linuxPrefs(c);
        lp.edit()
                .putString("machine", m.name)
                .putString(LinuxDesktop.KEY_DE, m.envId)
                .remove("de")
                .putString(LinuxDesktop.KEY_RES, m.resId)
                .putString("display_scale", m.scaleId)
                .putInt(LinuxDesktop.KEY_FPS_CAP, m.fpsCap)
                .putBoolean(LinuxDesktop.KEY_WAYLAND_HOST, m.waylandHost)
                .apply();
        store(c).edit().putString(KEY_ACTIVE, m.id).apply();
    }

    /** Mirrors edits made inside Config or Settings back onto the active machine profile. */
    static void syncActiveFromPrefs(Context c) {
        List<Machine> all = list(c);
        String active = activeId(c);
        SharedPreferences lp = linuxPrefs(c);
        for (Machine m : all) {
            if (!m.id.equals(active)) continue;
            String nm = lp.getString("machine", "").trim();
            if (!nm.isEmpty()) m.name = nm;
            if (lp.contains("de")) {
                String legacyDe = lp.getString("de", "");
                if (!legacyDe.isEmpty()) m.envId = legacyDe;
                lp.edit().putString(LinuxDesktop.KEY_DE, m.envId).remove("de").apply();
            } else {
                m.envId = lp.getString(LinuxDesktop.KEY_DE, m.envId);
            }
            m.resId = lp.getString(LinuxDesktop.KEY_RES, m.resId);
            m.scaleId = lp.getString("display_scale", m.scaleId);
            m.fpsCap = lp.getInt(LinuxDesktop.KEY_FPS_CAP, m.fpsCap);
            m.waylandHost = lp.getBoolean(LinuxDesktop.KEY_WAYLAND_HOST, m.waylandHost);
            save(c, all, active);
            return;
        }
    }

    static Machine create(Context c, String name, LinuxDesktop.Environment env,
                          LinuxDesktop.Resolution res, LinuxScale.Scale scale,
                          int fpsCap, boolean waylandHost) {
        List<Machine> all = list(c);
        String clean = name == null ? "" : name.trim();
        if (clean.isEmpty()) clean = uniqueName(all, env.label);
        Machine m = new Machine(newId(), clean, env.id, res.id, scale.id, fpsCap, waylandHost);
        all.add(m);
        save(c, all, m.id);
        activate(c, m);
        return m;
    }

    static Machine duplicate(Context c, Machine src) {
        List<Machine> all = list(c);
        String copyName = uniqueName(all, src.name + " Copy");
        Machine m = src.copy(newId(), copyName);
        all.add(m);
        save(c, all, m.id);
        activate(c, m);
        return m;
    }

    static File home(Context c, Machine m) {
        return home(c, m == null ? "default" : m.id);
    }

    /** Isolated rootfs/run/tmp directory for a machine; "default" keeps legacy files/linux/arch/. */
    static File home(Context c, String id) {
        File base = Device.LINUX_ARCH.home(c);
        if (id == null || id.isEmpty() || "default".equals(id)) return base;
        return new File(new File(base, "machines"), id);
    }

    static File activeHome(Context c) {
        return home(c, activeId(c));
    }

    static boolean hasAnyInstalled(Context c) {
        for (Machine m : list(c)) {
            if (LinuxInstaller.isInstalled(c, m)) return true;
        }
        return false;
    }

    static boolean delete(Context c, String id) {
        List<Machine> all = list(c);
        if (all.size() <= 1) return false;
        int idx = -1;
        for (int i = 0; i < all.size(); i++) {
            if (all.get(i).id.equals(id)) { idx = i; break; }
        }
        if (idx < 0) return false;
        all.remove(idx);
        String nextActive = activeId(c);
        if (nextActive.equals(id)) {
            nextActive = all.get(0).id;
            activate(c, all.get(0));
        }
        save(c, all, nextActive);
        if (!"default".equals(id)) {
            final File dir = home(c, id);
            new Thread(() -> LinuxInstaller.deleteRecursive(dir), "linux-delete-machine").start();
        }
        return true;
    }

    private static String uniqueName(List<Machine> existing, String base) {
        boolean taken = false;
        for (Machine m : existing) {
            if (m.name.equalsIgnoreCase(base)) { taken = true; break; }
        }
        if (!taken) return base;
        for (int n = 2; n < 100; n++) {
            String cand = base + " " + n;
            boolean hit = false;
            for (Machine m : existing) {
                if (m.name.equalsIgnoreCase(cand)) { hit = true; break; }
            }
            if (!hit) return cand;
        }
        return base;
    }

    private static void save(Context c, List<Machine> all, String activeId) {
        JSONArray arr = new JSONArray();
        for (Machine m : all) {
            try {
                arr.put(m.toJson());
            } catch (JSONException ignored) { }
        }
        store(c).edit()
                .putString(KEY_LIST, arr.toString())
                .putString(KEY_ACTIVE, activeId)
                .apply();
    }
}
