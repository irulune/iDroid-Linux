// SPDX-License-Identifier: GPL-3.0-or-later

package dev.irulune.rootspace;

import android.content.Context;
import android.content.SharedPreferences;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.os.Build;
import android.util.Log;

import java.util.Locale;

/**
 * Chipset-aware GPU detection and guest Mesa/Zink environment generation for Arch Linux ARM.
 *
 * <p>Host presentation ({@link LinuxGpuPresenter}) uses the device's native GLES20 GPU on all
 * chipsets to bypass Bitmap/Canvas software blitting. Guest 3D inside PRoot is strictly guarded:
 * Zink is only enabled when a real non-software Vulkan ICD is installed (never {@code lvp_icd},
 * {@code swrast}, {@code llvmpipe}, or {@code softpipe}).
 */
final class LinuxGpuConfig {
    private static final String TAG = "RootspaceGpu";
    private static final String PREFS = "linux";
    private static final String KEY_HOST_GPU_PRESENT = "gpu_present";
    private static final String KEY_VIRGL_3D = "gpu_virgl";

    enum Vendor {
        ADRENO("adreno", "Qualcomm Adreno"),
        MALI("mali", "ARM Mali / MediaTek"),
        POWERVR("powervr", "Imagination PowerVR"),
        SAMSUNG_XCLIPSE("xclipse", "Samsung Xclipse"),
        UNKNOWN("unknown", "Unknown GPU");

        final String id;
        final String label;

        Vendor(String id, String label) {
            this.id = id;
            this.label = label;
        }
    }

    static final class Info {
        final Vendor vendor;
        final String glVendor;
        final String glRenderer;
        final String hardware;
        final String socModel;
        final boolean hostGpuPresentRecommended;

        Info(Vendor vendor, String glVendor, String glRenderer, String hardware, String socModel,
             boolean hostGpuPresentRecommended) {
            this.vendor = vendor != null ? vendor : Vendor.UNKNOWN;
            this.glVendor = glVendor != null ? glVendor : "";
            this.glRenderer = glRenderer != null ? glRenderer : "";
            this.hardware = hardware != null ? hardware : "";
            this.socModel = socModel != null ? socModel : "";
            this.hostGpuPresentRecommended = hostGpuPresentRecommended;
        }

        String summary() {
            String name = glRenderer.isEmpty() ? vendor.label : glRenderer;
            if (!socModel.isEmpty()) return name + " (" + socModel + ")";
            if (!hardware.isEmpty()) return name + " (" + hardware + ")";
            return name;
        }
    }

    private static volatile Info cachedInfo;

    private LinuxGpuConfig() { }

    /** Returns true when direct EGL14/GLES20 host frame presentation should be used. */
    static boolean hostPresentationEnabled(Context c) {
        if (c == null) return true;
        SharedPreferences prefs = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return prefs.getBoolean(KEY_HOST_GPU_PRESENT, true);
    }

    /** Persists whether direct EGL14/GLES20 host frame presentation is enabled. */
    static void setHostPresentationEnabled(Context c, boolean enabled) {
        if (c == null) return;
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_HOST_GPU_PRESENT, enabled)
                .apply();
    }

    /** Returns true when experimental VirGL (virpipe over /run/rootspace/virgl.sock) is enabled. */
    static boolean virglEnabled(Context c) {
        if (c == null) return false;
        SharedPreferences prefs = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return prefs.getBoolean(KEY_VIRGL_3D, false);
    }

    /** Persists whether experimental VirGL 3D forwarding is enabled (off by default). */
    static void setVirglEnabled(Context c, boolean enabled) {
        if (c == null) return;
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_VIRGL_3D, enabled)
                .apply();
    }

    /** Detects the device GPU vendor and EGL renderer string (cached per process). */
    static Info detect() {
        Info existing = cachedInfo;
        if (existing != null) return existing;
        synchronized (LinuxGpuConfig.class) {
            if (cachedInfo != null) return cachedInfo;
            String hardware = safe(Build.HARDWARE);
            String board = safe(Build.BOARD);
            String socModel = Build.VERSION.SDK_INT >= 31 ? safe(Build.SOC_MODEL) : "";
            String socMaker = Build.VERSION.SDK_INT >= 31 ? safe(Build.SOC_MANUFACTURER) : "";

            String[] gl = probeEglStrings();
            String glVendor = gl[0];
            String glRenderer = gl[1];

            Vendor vendor = classifyVendor(glVendor, glRenderer, hardware, board, socModel, socMaker);
            boolean hostGpuOk = !isSoftwareRenderer(glRenderer);
            Info info = new Info(vendor, glVendor, glRenderer, hardware, socModel, hostGpuOk);
            cachedInfo = info;
            Log.i(TAG, "Detected GPU: vendor=" + vendor.id + " renderer='" + glRenderer
                    + "' hardware='" + hardware + "' soc='" + socModel + "' hostGpu=" + hostGpuOk);
            return info;
        }
    }

    /** Pure classification helper suitable for unit testing without Android EGL. */
    static Vendor classifyVendor(String glVendor, String glRenderer,
                                 String hardware, String board,
                                 String socModel, String socManufacturer) {
        String glAll = (safe(glVendor) + " " + safe(glRenderer)).toLowerCase(Locale.US);
        if (glAll.contains("adreno") || glAll.contains("qualcomm")) return Vendor.ADRENO;
        if (glAll.contains("xclipse") || glAll.contains("rdna")) return Vendor.SAMSUNG_XCLIPSE;
        if (glAll.contains("mali") || glAll.contains("immortalis")) return Vendor.MALI;
        if (glAll.contains("powervr") || glAll.contains("rogue") || glAll.contains("imagination")) {
            return Vendor.POWERVR;
        }

        String socAll = (safe(hardware) + " " + safe(board) + " "
                + safe(socModel) + " " + safe(socManufacturer)).toLowerCase(Locale.US);
        if (socAll.contains("qcom") || socAll.contains("qualcomm") || socAll.contains("snapdragon")
                || socAll.contains("msm") || socAll.contains("kona") || socAll.contains("lahaina")
                || socAll.contains("taro") || socAll.contains("kalama") || socAll.contains("pineapple")) {
            return Vendor.ADRENO;
        }
        if (socAll.contains("xclipse")) return Vendor.SAMSUNG_XCLIPSE;
        if (socAll.contains("mediatek") || socAll.contains("dimensity") || socAll.contains("helio")
                || socAll.contains("exynos") || socAll.contains("tensor")
                || socAll.matches(".*\\bmt\\d{4}.*")) {
            return Vendor.MALI;
        }
        return Vendor.UNKNOWN;
    }

    static boolean isSoftwareRenderer(String glRenderer) {
        if (glRenderer == null || glRenderer.isEmpty()) return false;
        String r = glRenderer.toLowerCase(Locale.US);
        return r.contains("llvmpipe") || r.contains("softpipe") || r.contains("swrast")
                || r.contains("swiftshader");
    }

    /** Generates the guest shell GPU environment snippet using cached device GPU info. */
    static String sessionEnvSnippet(boolean vulkanZink) {
        return sessionEnvSnippet(detect(), vulkanZink, false);
    }

    /** Generates the guest shell GPU environment snippet including optional VirGL 3D forwarding. */
    static String sessionEnvSnippet(boolean vulkanZink, boolean virgl) {
        return sessionEnvSnippet(detect(), vulkanZink, virgl);
    }

    /**
     * Generates the guest shell GPU environment snippet for {@code rootspace-linux-session}.
     *
     * <p>Guards Zink strictly against software Vulkan ICDs ({@code lvp_icd}, {@code swrast},
     * {@code llvmpipe}, {@code softpipe}) so OpenGL never stacks on top of lavapipe CPU emulation.
     * Enables {@code MESA_GLTHREAD=true} only on hardware Zink routes where it does not compete
     * with llvmpipe's {@code LP_NUM_THREADS} worker pool.
     */
    static String sessionEnvSnippet(Info info, boolean vulkanZink) {
        return sessionEnvSnippet(info, vulkanZink, false);
    }

    static String sessionEnvSnippet(Info info, boolean vulkanZink, boolean virgl) {
        Vendor vendor = info != null ? info.vendor : Vendor.UNKNOWN;
        String renderer = info != null ? info.glRenderer : "";

        String software = "_CORES=$(nproc 2>/dev/null || echo 4)\n"
                + "_LP=$(( _CORES / 2 ))\n"
                + "[ \"$_LP\" -lt 2 ] && _LP=2\n"
                + "[ \"$_LP\" -gt 4 ] && _LP=4\n"
                + "export LP_NUM_THREADS=$_LP\n"
                + "export vblank_mode=0\n"
                + "export LIBGL_ALWAYS_SOFTWARE=1\n"
                + "export WLR_RENDERER_ALLOW_SOFTWARE=1\n"
                + "export ROOTSPACE_GPU_BACKEND=software\n";

        String header = "export ROOTSPACE_GPU_VENDOR=" + shellQuote(vendor.id) + "\n"
                + "export ROOTSPACE_GPU_RENDERER=" + shellQuote(renderer.isEmpty() ? vendor.label : renderer) + "\n";

        if (virgl) {
            // Experimental unrooted 3D path (especially for Mali): forward guest GL via Mesa virpipe
            // to a host-side virgl_test_server running in the Android app UID. Falls back cleanly to
            // software rendering if the host socket is not present.
            return header
                    + "_VIRGL_SOCK=\"${VTEST_SOCKET_NAME:-/run/rootspace/virgl.sock}\"\n"
                    + "if [ -S \"$_VIRGL_SOCK\" ]; then\n"
                    + "export VTEST_SOCKET_NAME=\"$_VIRGL_SOCK\"\n"
                    + "export GALLIUM_DRIVER=virpipe\n"
                    + "export MESA_GL_VERSION_OVERRIDE=4.3\n"
                    + "export LIBGL_ALWAYS_SOFTWARE=0\n"
                    + "export vblank_mode=0\n"
                    + "export ROOTSPACE_GPU_BACKEND=virgl\n"
                    + "else\n"
                    + "echo \"NOTE: VirGL enabled but $_VIRGL_SOCK is missing; falling back to software GL.\"\n"
                    + software
                    + "fi\n";
        }

        if (!vulkanZink) {
            return header + software;
        }

        // Strict hardware-ICD filter: exclude lavapipe / swrast / llvmpipe / softpipe.
        // Adreno can use Turnip (vulkan-freedreno); Mali/PowerVR/Xclipse stay on safe software
        // fallback until a real hardware ICD (e.g. Vortek or PanVK on kbase) is installed.
        String icdExclude = "lvp_icd|swrast|llvmpipe|softpipe";
        String zinkExports = "export MESA_LOADER_DRIVER_OVERRIDE=zink\n"
                + "export GALLIUM_DRIVER=zink\n"
                + "export MESA_GLTHREAD=true\n"
                + "export LIBGL_ALWAYS_SOFTWARE=0\n"
                + "export vblank_mode=0\n"
                + "export ROOTSPACE_GPU_BACKEND=zink\n";

        if (vendor == Vendor.ADRENO) {
            return header
                    + "_HW_ICD=$(ls /usr/share/vulkan/icd.d/*freedreno*.json /usr/share/vulkan/icd.d/*.json 2>/dev/null | grep -vE '" + icdExclude + "' | head -n 1)\n"
                    + "if [ -n \"$_HW_ICD\" ]; then\n"
                    + "export VK_ICD_FILENAMES=\"$_HW_ICD\"\n"
                    + zinkExports
                    + "else\n"
                    + software
                    + "fi\n";
        }

        // MediaTek/Mali, PowerVR, Xclipse, or unknown: allow Zink only if a real non-software
        // Vulkan ICD is explicitly present (hook for future Vortek/PanVK/VirGL ICDs); otherwise
        // fall back cleanly to tuned llvmpipe without double CPU emulation.
        return header
                + "_HW_ICD=$(ls /usr/share/vulkan/icd.d/*.json 2>/dev/null | grep -vE '" + icdExclude + "' | head -n 1)\n"
                + "if [ -n \"$_HW_ICD\" ]; then\n"
                + "export VK_ICD_FILENAMES=\"$_HW_ICD\"\n"
                + zinkExports
                + "else\n"
                + software
                + "fi\n";
    }

    /** Probes GL_VENDOR and GL_RENDERER with a tiny offscreen 1x1 pbuffer without touching any active context. */
    private static String[] probeEglStrings() {
        String[] result = { "", "" };
        try {
            EGLContext existingCtx = EGL14.eglGetCurrentContext();
            if (existingCtx != null && !EGL14.EGL_NO_CONTEXT.equals(existingCtx)) {
                String v = GLES20.glGetString(GLES20.GL_VENDOR);
                String r = GLES20.glGetString(GLES20.GL_RENDERER);
                if (v != null) result[0] = v;
                if (r != null) result[1] = r;
                return result;
            }
            EGLDisplay dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            if (dpy == null || EGL14.EGL_NO_DISPLAY.equals(dpy)) return result;
            int[] ver = new int[2];
            if (!EGL14.eglInitialize(dpy, ver, 0, ver, 1)) return result;

            int[] cfgAttribs = {
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_NONE
            };
            EGLConfig[] configs = new EGLConfig[1];
            int[] num = new int[1];
            if (!EGL14.eglChooseConfig(dpy, cfgAttribs, 0, configs, 0, 1, num, 0)
                    || num[0] <= 0 || configs[0] == null) {
                return result;
            }
            int[] ctxAttribs = { EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE };
            EGLContext ctx = EGL14.eglCreateContext(dpy, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0);
            if (ctx == null || EGL14.EGL_NO_CONTEXT.equals(ctx)) return result;

            int[] pbufAttribs = { EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE };
            EGLSurface surf = EGL14.eglCreatePbufferSurface(dpy, configs[0], pbufAttribs, 0);
            if (surf == null || EGL14.EGL_NO_SURFACE.equals(surf)) {
                EGL14.eglDestroyContext(dpy, ctx);
                return result;
            }
            try {
                if (EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) {
                    String v = GLES20.glGetString(GLES20.GL_VENDOR);
                    String r = GLES20.glGetString(GLES20.GL_RENDERER);
                    if (v != null) result[0] = v;
                    if (r != null) result[1] = r;
                }
            } finally {
                EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                EGL14.eglDestroySurface(dpy, surf);
                EGL14.eglDestroyContext(dpy, ctx);
                // Do NOT call eglTerminate on EGL_DEFAULT_DISPLAY: Android shares it across the process.
            }
        } catch (Throwable t) {
            Log.w(TAG, "EGL GPU probe skipped: " + t.getMessage());
        }
        return result;
    }

    private static String safe(String s) {
        return s != null ? s : "";
    }

    /** Single-quotes a string safely for POSIX sh/bash and strips control characters. */
    private static String shellQuote(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 2);
        sb.append('\'');
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch < 0x20 || ch == 0x7f) continue;
            if (ch == '\'') sb.append("'\\''");
            else sb.append(ch);
        }
        sb.append('\'');
        return sb.toString();
    }
}
