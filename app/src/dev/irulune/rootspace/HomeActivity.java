// SPDX-License-Identifier: GPL-3.0-or-later

package dev.irulune.rootspace;

import android.animation.ObjectAnimator;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.transition.TransitionManager;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * The launcher built directly from the Rootspace notebook sketch:
 * Onboarding (Arch expandable DE picker, greyed-out Ubuntu & more, hidden-until-click install bar,
 * centered Install distro), Setup 1 (Add User + tween), Setup 2 (Configuration), Home (Hi Name,
 * horizontal Machine card, bottom pill nav + round Settings), and Search (bottom input pill).
 */
public final class HomeActivity extends Activity {
    private enum Screen { PICK, USER, CONFIG, HOME, SEARCH, NEW_MACHINE }

    private final Handler main = new Handler(Looper.getMainLooper());
    private Screen screen;
    private boolean editing, expanded;
    private FrameLayout root;
    private int appliedTheme;

    private int draftPresetIdx;
    private String draftName = "";
    private LinuxDesktop.Environment draftEnv = LinuxDesktop.Environment.XFCE;
    private LinuxDesktop.Resolution draftRes = LinuxDesktop.Resolution.WXGA;
    private LinuxScale.Scale draftScale = LinuxScale.Scale.S100;
    private int draftFpsCap;
    private boolean draftWayland;
    private boolean launchAfterInstall;

    @Override
    protected void attachBaseContext(android.content.Context base) {
        appliedTheme = ThemePrefs.mode(base);
        super.attachBaseContext(AppLanguage.wrap(ThemePrefs.wrap(base)));
    }

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        root = new FrameLayout(this);
        root.setFitsSystemWindows(true);
        setContentView(root);
        if (saved != null) {
            screen = Screen.valueOf(saved.getString("screen", Screen.PICK.name()));
            editing = saved.getBoolean("editing");
        }
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (screen != null && root != null) show(screen, false);
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (screen != null) out.putString("screen", screen.name());
        out.putBoolean("editing", editing);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (appliedTheme != ThemePrefs.mode(this)) {
            recreate();
            return;
        }
        boolean setupDone = getSharedPreferences("setup", MODE_PRIVATE).getBoolean("done", false);
        boolean anyInstalled = LinuxMachines.hasAnyInstalled(this);
        if (anyInstalled && setupDone) {
            LinuxMachines.syncActiveFromPrefs(this);
            if (LinuxInstaller.isRunning()) {
                screen = Screen.PICK;
            } else if (screen != Screen.SEARCH && screen != Screen.NEW_MACHINE && !editing) {
                screen = Screen.HOME;
            }
        } else if (!LinuxInstaller.isInstalled(this)) {
            screen = Screen.PICK;
        } else if (screen != Screen.CONFIG) {
            screen = Screen.USER;
        }
        show(screen, false);
        if (LinuxInstaller.isRunning()) poll();
    }

    @Override
    protected void onPause() {
        main.removeCallbacksAndMessages(null);
        super.onPause();
    }

    @Override
    public void onBackPressed() {
        if (editing || screen == Screen.SEARCH || screen == Screen.NEW_MACHINE
                || (screen == Screen.PICK && getSharedPreferences("setup", MODE_PRIVATE).getBoolean("done", false)
                    && LinuxMachines.hasAnyInstalled(this))) {
            editing = false;
            show(Screen.HOME, false);
        } else {
            moveTaskToBack(true);  // setup cannot be skipped
        }
    }

    private int dp(float v) { return Kit.dp(this, v); }

    private SharedPreferences linux() { return getSharedPreferences("linux", MODE_PRIVATE); }

    private void show(Screen s) {
        show(s, false);
    }

    /** Draws a screen; {@code selectedTween} shows a brief "Selected" fade-left tween first. */
    private void show(Screen s, boolean selectedTween) {
        if (selectedTween && root.getChildCount() > 0) {
            View cur = root.getChildAt(root.getChildCount() - 1);
            TextView badge = Kit.label(this, "Selected", 16, ThemePrefs.accent(this), true);
            badge.setGravity(Gravity.CENTER);
            badge.setBackgroundColor(ThemePrefs.bg(this));
            badge.setAlpha(0f);
            root.addView(badge, new FrameLayout.LayoutParams(-1, -1));
            cur.animate().alpha(0f).translationX(-dp(36)).setDuration(190).start();
            badge.animate().alpha(1f).setDuration(140).withEndAction(() ->
                    badge.animate().alpha(0f).translationX(-dp(24)).setStartDelay(120).setDuration(160)
                            .withEndAction(() -> {
                                root.removeView(badge);
                                show(s, false);
                            }).start()).start();
            return;
        }

        boolean moved = s != screen && root.getChildCount() > 0;
        screen = s;
        int bg = ThemePrefs.bg(this);
        getWindow().getDecorView().setBackgroundColor(bg);

        boolean wide = getResources().getConfiguration().screenWidthDp >= 600;
        FrameLayout shell = new FrameLayout(this);
        shell.setBackgroundColor(bg);

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        int sidePad = dp(wide ? 32 : 20);
        page.setPadding(sidePad, dp(wide ? 24 : 14), sidePad, dp(wide ? 20 : 16));
        page.setBackgroundColor(bg);
        FrameLayout.LayoutParams shellLp = new FrameLayout.LayoutParams(
                wide ? Math.min(getResources().getDisplayMetrics().widthPixels, dp(720)) : -1,
                -1, Gravity.CENTER_HORIZONTAL);
        shell.addView(page, shellLp);

        if (s == Screen.USER || (s == Screen.CONFIG && !editing)) {
            steps(page, s == Screen.USER ? 1 : 2);
        }

        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(body);
        page.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        LinearLayout foot = new LinearLayout(this);
        foot.setOrientation(LinearLayout.VERTICAL);
        Kit.add(page, foot, 8);

        switch (s) {
            case PICK: pick(body, foot); break;
            case USER: user(body, foot); break;
            case CONFIG: config(body, foot); break;
            case NEW_MACHINE: newMachine(body, foot); break;
            default: home(body, foot, s == Screen.SEARCH);
        }

        View old = moved ? root.getChildAt(root.getChildCount() - 1) : null;
        if (old == null) {
            root.removeAllViews();
            root.addView(shell);
        } else {
            shell.setAlpha(0f);
            shell.setTranslationX(dp(36));
            root.addView(shell);
            old.animate().alpha(0f).translationX(-dp(36)).setDuration(190)
                    .withEndAction(() -> root.removeView(old)).start();
            shell.animate().alpha(1f).translationX(0f).setDuration(190).start();
        }
    }

    private void steps(LinearLayout page, int at) {
        ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(300);
        bar.setProgress((at - 1) * 100);
        bar.setProgressTintList(android.content.res.ColorStateList.valueOf(ThemePrefs.accent(this)));
        bar.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(ThemePrefs.line(this)));
        bar.setContentDescription("Setup step " + at + " of 2");
        Kit.add(page, bar, 0);
        ObjectAnimator.ofInt(bar, "progress", at * 100, at * 100 + 50).setDuration(480).start();
    }

    // ---- onboarding 1 ----

    private void pick(LinearLayout body, LinearLayout foot) {
        int text = ThemePrefs.textPrimary(this);
        int soft = ThemePrefs.textSecondary(this);
        int accent = ThemePrefs.accent(this);
        int cardBg = ThemePrefs.card(this);
        int line = ThemePrefs.line(this);

        Kit.text(body, "Welcome", 32, text, 14);
        Kit.text(body, "Pick a distribution", 15, soft, 4);

        for (Distro d : Distro.values()) {
            LinearLayout card = new LinearLayout(this);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setPadding(dp(16), dp(14), dp(16), dp(14));
            card.setMinimumHeight(dp(106));
            Kit.add(body, card, 14);

            LinearLayout left = new LinearLayout(this);
            left.setOrientation(LinearLayout.VERTICAL);
            left.setGravity(Gravity.CENTER_HORIZONTAL);
            left.addView(Kit.mark(this, d.label, 44, d.available ? accent : soft));
            TextView lbl = Kit.text(left, d.available ? d.label : d.label, 15, d.available ? text : soft, 6);
            lbl.setGravity(Gravity.CENTER);
            if (!d.available) {
                TextView na = Kit.text(left, "Not available yet", 12, soft, 2);
                na.setGravity(Gravity.CENTER);
                card.setBackground(Kit.shape(this, cardBg, 20, line));
                card.setAlpha(0.45f);
                card.addView(left, new LinearLayout.LayoutParams(-1, -2));
                continue;
            }

            card.addView(left, new LinearLayout.LayoutParams(0, -2, expanded ? 2 : 1));
            Kit.press(card, cardBg, 20, expanded ? accent : line, v -> {
                TransitionManager.beginDelayedTransition(body);
                d.remember(this);
                expanded = true;
                show(Screen.PICK);
            });
            if (!expanded) continue;

            LinearLayout desktops = new LinearLayout(this);
            desktops.setOrientation(LinearLayout.VERTICAL);
            card.addView(desktops, new LinearLayout.LayoutParams(0, -2, 3));

            int delay = 0;
            for (LinuxDesktop.Environment e : new LinuxDesktop.Environment[] {
                    LinuxDesktop.Environment.XFCE,
                    LinuxDesktop.Environment.KDE,
                    LinuxDesktop.Environment.SWAY
            }) {
                boolean chosen = LinuxDesktop.environment(this) == e;
                String suffix = e == LinuxDesktop.Environment.XFCE ? "" : " (untested)";
                TextView b = Kit.button(desktops, e.label + suffix + "  \u2192", chosen, delay == 0 ? 0 : 6, v -> {
                    LinuxDesktop.setEnvironment(this, e);
                    show(Screen.PICK);
                });
                b.setSelected(chosen);
                if (!LinuxInstaller.isRunning()) {
                    b.setAlpha(0f);
                    b.setTranslationX(dp(22));
                    b.animate().alpha(1f).translationX(0f).setDuration(200).setStartDelay(delay += 50).start();
                } else {
                    delay += 50;
                }
            }
        }

        // Loading bar stays hidden until Install distro is clicked.
        LinuxInstaller.Status st = LinuxInstaller.status;
        if (LinuxInstaller.isRunning()) {
            LinearLayout row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            ImageView dl = new ImageView(this);
            dl.setImageResource(R.drawable.ic_ui_download);
            dl.setColorFilter(accent);
            LinearLayout.LayoutParams dlLp = new LinearLayout.LayoutParams(dp(20), dp(20));
            dlLp.rightMargin = dp(10);
            row.addView(dl, dlLp);
            ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
            bar.setMax(1000);
            bar.setIndeterminate(st.total <= 0);
            if (st.total > 0) bar.setProgress((int) Math.min(1000, st.done * 1000 / st.total));
            bar.setProgressTintList(android.content.res.ColorStateList.valueOf(accent));
            row.addView(bar, new LinearLayout.LayoutParams(0, -2, 1));
            Kit.add(foot, row, 0);
            String phaseName = st.phase.name().charAt(0)
                    + st.phase.name().substring(1).toLowerCase(java.util.Locale.ROOT);
            Kit.text(foot, phaseName + (st.detail.isEmpty() ? "" : ": " + st.detail), 13, soft, 4);
        } else {
            if (st.phase == LinuxInstaller.Phase.FAILED) {
                Kit.text(foot, "Install failed: " + st.error + ". Check your connection and try again.",
                        13.5f, getColor(R.color.error), 0);
            }
            LinearLayout centerWrap = new LinearLayout(this);
            centerWrap.setGravity(Gravity.CENTER_HORIZONTAL);
            TextView install = Kit.label(this, "Install distro", 15, ThemePrefs.onAccent(this), true);
            install.setGravity(Gravity.CENTER);
            install.setMinHeight(dp(48));
            install.setMinWidth(dp(180));
            install.setPadding(dp(24), dp(10), dp(24), dp(10));
            Kit.press(install, accent, 24, v -> {
                LinuxInstaller.startDownloadAndInstall(this);
                show(Screen.PICK);
                poll();
            });
            install.setEnabled(expanded);
            install.setAlpha(expanded ? 1f : 0.45f);
            centerWrap.addView(install);
            Kit.add(foot, centerWrap, 8);
        }
    }

    private void poll() {
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        main.removeCallbacksAndMessages(null);
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (LinuxInstaller.isRunning()) {
                    expanded = true;
                    show(Screen.PICK);
                    main.postDelayed(this, 500);
                } else {
                    getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    boolean installed = LinuxInstaller.isInstalled(HomeActivity.this);
                    boolean launch = launchAfterInstall;
                    launchAfterInstall = false;
                    boolean setupDone = getSharedPreferences("setup", MODE_PRIVATE).getBoolean("done", false);
                    if (installed && launch) {
                        Distro.ARCH.remember(HomeActivity.this);
                        startActivity(new Intent(HomeActivity.this, MainActivity.class));
                        show(Screen.HOME, false);
                    } else if (installed) {
                        show(setupDone ? Screen.HOME : Screen.USER, true);
                    } else {
                        show(Screen.PICK);
                    }
                }
            }
        }, 500);
    }

    private EditText field(LinearLayout parent, String hint, int type, String value) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setInputType(type);
        e.setText(value);
        e.setSingleLine(true);
        e.setMinHeight(dp(50));
        e.setPadding(dp(16), 0, dp(16), 0);
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        e.setTextColor(ThemePrefs.textPrimary(this));
        e.setHintTextColor(ThemePrefs.textSecondary(this));
        e.setBackground(Kit.shape(this, ThemePrefs.card(this), 14, ThemePrefs.line(this)));
        Kit.add(parent, e, 12);
        return e;
    }

    // ---- setup 1: add user ----

    private void user(LinearLayout body, LinearLayout foot) {
        Kit.text(body, "Add User", 28, ThemePrefs.textPrimary(this), 22);
        EditText name = field(body, "Username",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
                linux().getString("user", ""));
        EditText pass = field(body, "Password",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, "");

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        TextView rootBtn = Kit.label(this, "Continue as root", 14, ThemePrefs.textSecondary(this), true);
        rootBtn.setGravity(Gravity.CENTER);
        rootBtn.setMinHeight(dp(46));
        rootBtn.setPadding(dp(16), dp(8), dp(16), dp(8));
        Kit.press(rootBtn, Color.TRANSPARENT, 14, v -> {
            saveUser("", "");
            show(Screen.CONFIG, true);
        });
        bar.addView(rootBtn);
        bar.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));

        TextView next = Kit.label(this, "\u2192", 18, ThemePrefs.onAccent(this), true);
        next.setGravity(Gravity.CENTER);
        next.setMinHeight(dp(48));
        next.setMinWidth(dp(64));
        next.setContentDescription("Next");
        Kit.press(next, ThemePrefs.accent(this), 16, v -> {
            String u = name.getText().toString().trim(), p = pass.getText().toString();
            if (!u.matches("[a-z_][a-z0-9_-]{0,31}") || u.equals("root")) {
                name.setError("Start with a small letter; use a-z, 0-9, - or _. Not \"root\".");
            } else if (p.isEmpty()) {
                pass.setError("Enter a password");
            } else if (saveUser(u, p)) {
                show(Screen.CONFIG, true);
            } else {
                pass.setError("Could not save. Free some storage and try again.");
            }
        });
        bar.addView(next);
        Kit.add(foot, bar, 0);
    }

    private boolean saveUser(String user, String password) {
        File dir = new File(LinuxInstaller.rootDir(this), "var/lib/rootspace");
        File pending = new File(dir, "newuser");
        try {
            dir.mkdirs();
            if (user.isEmpty()) {
                Files.deleteIfExists(pending.toPath());
                Files.deleteIfExists(new File(dir, "user").toPath());
            } else {
                Files.write(pending.toPath(), (user + ":" + password + "\n").getBytes(StandardCharsets.UTF_8));
                pending.setReadable(false, false);
                pending.setReadable(true, true);
            }
        } catch (IOException e) {
            return false;
        }
        linux().edit().putString("user", user).apply();
        return true;
    }

    // ---- setup 2: configuration ----

    private void cfgChoice(LinearLayout card, String label, String value, String[] options,
                           boolean showDivider, java.util.function.IntConsumer picked) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(54));
        row.setPadding(dp(16), dp(10), dp(16), dp(10));
        Kit.press(row, Color.TRANSPARENT, 0, v -> Dialogs.builder(this).setTitle(label)
                .setItems(options, (d, i) -> {
                    picked.accept(i);
                    show(Screen.CONFIG);
                }).show());
        row.addView(Kit.label(this, label, 15, ThemePrefs.textPrimary(this), false),
                new LinearLayout.LayoutParams(0, -2, 1));
        row.addView(Kit.label(this, value, 14, ThemePrefs.textSecondary(this), false));
        card.addView(row);
        if (showDivider) {
            View div = new View(this);
            div.setBackgroundColor(ThemePrefs.line(this));
            card.addView(div, new LinearLayout.LayoutParams(-1, 1));
        }
    }

    private void config(LinearLayout body, LinearLayout foot) {
        int text = ThemePrefs.textPrimary(this);
        int soft = ThemePrefs.textSecondary(this);

        Kit.text(body, "Configuration", 28, text, 22);
        EditText machine = field(body, "Machine name", InputType.TYPE_CLASS_TEXT, machineName());
        machine.addTextChangedListener(watch(s -> linux().edit().putString("machine", s).apply()));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(Kit.shape(this, ThemePrefs.card(this), 20, ThemePrefs.line(this)));
        card.setClipToOutline(true);
        Kit.add(body, card, 14);

        LinuxDesktop.Resolution[] all = LinuxDesktop.Resolution.values();
        String[] labels = new String[all.length];
        for (int i = 0; i < all.length; i++) labels[i] = all[i].label;
        cfgChoice(card, "Resolution", LinuxDesktop.resolution(this).label, labels, true,
                i -> LinuxDesktop.setResolution(this, all[i]));

        LinuxScale.Scale curScale = LinuxScale.get(this);
        LinuxDesktop.Resolution curRes = LinuxDesktop.resolution(this);
        int curDpi = LinuxScale.dpi(this, curRes);
        LinuxScale.Scale[] manualScales = {
                LinuxScale.Scale.S100, LinuxScale.Scale.S125, LinuxScale.Scale.S150,
                LinuxScale.Scale.S175, LinuxScale.Scale.S200
        };
        int initScaleIdx = 1;
        LinuxScale.Scale nearestScale = LinuxScale.nearestScale(curDpi);
        for (int i = 0; i < manualScales.length; i++) {
            if (manualScales[i] == nearestScale) { initScaleIdx = i; break; }
        }
        LinearLayout scaleRow = new LinearLayout(this);
        scaleRow.setOrientation(LinearLayout.VERTICAL);
        scaleRow.setPadding(dp(16), dp(12), dp(16), dp(12));
        LinearLayout scaleTop = new LinearLayout(this);
        scaleTop.setGravity(Gravity.CENTER_VERTICAL);
        scaleTop.addView(Kit.label(this, "Scale", 15, text, false), new LinearLayout.LayoutParams(0, -2, 1));
        TextView scaleVal = Kit.label(this,
                (curScale == LinuxScale.Scale.AUTO ? "Auto · " : "") + nearestScale.label + " (" + curDpi + " DPI)",
                13, soft, false);
        scaleTop.addView(scaleVal);
        scaleRow.addView(scaleTop);
        android.widget.SeekBar scaleBar = new android.widget.SeekBar(this);
        scaleBar.setMax(manualScales.length - 1);
        scaleBar.setProgress(initScaleIdx);
        scaleBar.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(android.widget.SeekBar bar, int progress, boolean fromUser) {
                if (!fromUser) return;
                LinuxScale.Scale s = manualScales[progress];
                scaleVal.setText(s.label + " (" + s.dpi + " DPI)");
            }
            @Override public void onStartTrackingTouch(android.widget.SeekBar bar) { }
            @Override public void onStopTrackingTouch(android.widget.SeekBar bar) {
                LinuxScale.Scale s = manualScales[bar.getProgress()];
                LinuxScale.applyLive(HomeActivity.this, s);
                scaleVal.setText(s.label + " (" + s.dpi + " DPI)");
            }
        });
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(-1, -2);
        sbLp.topMargin = dp(6);
        scaleRow.addView(scaleBar, sbLp);
        scaleRow.addView(Kit.label(this, "Scales windows, panel, icons & text (avoid Xfce's Display → Scale box — Xvfb resets it to 0).",
                11.5f, soft, false));
        card.addView(scaleRow);
        View scaleDiv = new View(this);
        scaleDiv.setBackgroundColor(ThemePrefs.line(this));
        card.addView(scaleDiv, new LinearLayout.LayoutParams(-1, 1));

        int[] caps = {0, 30, 45};
        int cap = linux().getInt("fps_cap", 0);
        cfgChoice(card, "FPS cap", cap == 0 ? "None" : cap + " FPS",
                new String[] {"None", "30 FPS", "45 FPS"}, true,
                i -> linux().edit().putInt("fps_cap", caps[i]).apply());

        cfgChoice(card, "Mouse mode", LinuxDesktop.trackpad(this) ? "Trackpad" : "Touchscreen",
                new String[] {"Trackpad", "Touchscreen"}, true,
                i -> linux().edit().putBoolean("trackpad", i == 0).apply());

        LinearLayout zinkRow = new LinearLayout(this);
        zinkRow.setGravity(Gravity.CENTER_VERTICAL);
        zinkRow.setMinimumHeight(dp(58));
        zinkRow.setPadding(dp(16), dp(10), dp(12), dp(10));
        LinearLayout zText = new LinearLayout(this);
        zText.setOrientation(LinearLayout.VERTICAL);
        zText.addView(Kit.label(this, "Zink / Vulkan", 15, text, false));
        zText.addView(Kit.label(this, "Software fallback when no driver is present", 12, soft, false));
        zinkRow.addView(zText, new LinearLayout.LayoutParams(0, -2, 1));
        Switch zink = new Switch(this);
        zink.setChecked(LinuxDesktop.useVulkanZink(this));
        zink.setOnCheckedChangeListener((v, on) -> LinuxDesktop.setVulkanZink(this, on));
        zinkRow.addView(zink);
        zinkRow.setOnClickListener(v -> zink.toggle());
        card.addView(zinkRow);

        View bootDiv = new View(this);
        bootDiv.setBackgroundColor(ThemePrefs.line(this));
        card.addView(bootDiv, new LinearLayout.LayoutParams(-1, 1));

        LinearLayout bootRow = new LinearLayout(this);
        bootRow.setGravity(Gravity.CENTER_VERTICAL);
        bootRow.setMinimumHeight(dp(58));
        bootRow.setPadding(dp(16), dp(10), dp(12), dp(10));
        LinearLayout bText = new LinearLayout(this);
        bText.setOrientation(LinearLayout.VERTICAL);
        bText.addView(Kit.label(this, "Live boot console", 15, text, false));
        bText.addView(Kit.label(this, "Show Linux boot logs instead of splash screen", 12, soft, false));
        bootRow.addView(bText, new LinearLayout.LayoutParams(0, -2, 1));
        Switch bootSwitch = new Switch(this);
        bootSwitch.setChecked(LinuxDesktop.nativeBootScreen(this));
        bootSwitch.setOnCheckedChangeListener((v, on) -> LinuxDesktop.setNativeBootScreen(this, on));
        bootRow.addView(bootSwitch);
        bootRow.setOnClickListener(v -> bootSwitch.toggle());
        card.addView(bootRow);

        Kit.text(body, "Mouse mode & Scale apply immediately. Resolution, FPS cap, Zink/Vulkan, and boot console apply on next boot.",
                12, soft, 8);

        if (!editing) {
            LinuxDesktop.setVulkanZink(this, zink.isChecked());
            LinuxDesktop.setNativeBootScreen(this, bootSwitch.isChecked());
            linux().edit().putBoolean("trackpad", LinuxDesktop.trackpad(this)).apply();
        }

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        TextView doneBtn = Kit.label(this, editing ? "Save" : "\u2192", editing ? 15 : 18,
                ThemePrefs.onAccent(this), true);
        doneBtn.setGravity(Gravity.CENTER);
        doneBtn.setMinHeight(dp(48));
        doneBtn.setMinWidth(dp(editing ? 96 : 64));
        doneBtn.setPadding(dp(20), dp(8), dp(20), dp(8));
        Kit.press(doneBtn, ThemePrefs.accent(this), 16, v -> {
            editing = false;
            LinuxMachines.syncActiveFromPrefs(this);
            Setup.markDone(this);
            show(Screen.HOME, true);
        });
        bar.addView(doneBtn);
        Kit.add(foot, bar, 0);
        if (!editing) {
            Kit.text(foot, "The first start downloads " + LinuxDesktop.environment(this).label
                    + ". Stay online.", 13, soft, 6);
        }
    }

    private interface Changed { void to(String s); }

    private static TextWatcher watch(Changed c) {
        return new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int d) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int d) { c.to(s.toString().trim()); }
            @Override public void afterTextChanged(Editable e) { }
        };
    }

    private String machineName() {
        String s = linux().getString("machine", "");
        return s.isEmpty() ? "Arch Machine" : s;
    }

    private void openNewMachine() {
        applyPreset(LinuxMachines.PRESETS[0], 0);
        show(Screen.NEW_MACHINE);
    }

    private void applyPreset(LinuxMachines.Preset p, int index) {
        draftPresetIdx = index;
        draftName = p.defaultName;
        draftEnv = p.env;
        draftRes = p.res;
        draftScale = p.scale;
        draftFpsCap = p.fpsCap;
        draftWayland = p.waylandHost;
    }

    private void newMachineChoice(LinearLayout card, String label, String value, String[] options,
                                  boolean showDivider, java.util.function.IntConsumer picked) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(50));
        row.setPadding(dp(16), dp(8), dp(16), dp(8));
        Kit.press(row, Color.TRANSPARENT, 0, v -> Dialogs.builder(this).setTitle(label)
                .setItems(options, (d, i) -> {
                    picked.accept(i);
                    show(Screen.NEW_MACHINE);
                }).show());
        row.addView(Kit.label(this, label, 14.5f, ThemePrefs.textPrimary(this), false),
                new LinearLayout.LayoutParams(0, -2, 1));
        row.addView(Kit.label(this, value, 13.5f, ThemePrefs.textSecondary(this), false));
        card.addView(row);
        if (showDivider) {
            View div = new View(this);
            div.setBackgroundColor(ThemePrefs.line(this));
            card.addView(div, new LinearLayout.LayoutParams(-1, 1));
        }
    }

    private void newMachine(LinearLayout body, LinearLayout foot) {
        int text = ThemePrefs.textPrimary(this);
        int soft = ThemePrefs.textSecondary(this);
        int accent = ThemePrefs.accent(this);
        int cardBg = ThemePrefs.card(this);
        int line = ThemePrefs.line(this);

        Kit.text(body, "New Machine", 28, text, 6);
        Kit.text(body, "Each machine installs its own separate Arch Linux ARM system.", 13.5f, soft, 2);

        for (int i = 0; i < LinuxMachines.PRESETS.length; i++) {
            final int idx = i;
            final LinuxMachines.Preset p = LinuxMachines.PRESETS[i];
            boolean selected = (draftPresetIdx == i);
            LinearLayout pCard = new LinearLayout(this);
            pCard.setGravity(Gravity.CENTER_VERTICAL);
            pCard.setPadding(dp(14), dp(12), dp(14), dp(12));
            Kit.press(pCard, cardBg, 16, selected ? accent : line, v -> {
                applyPreset(p, idx);
                show(Screen.NEW_MACHINE);
            });
            LinearLayout pText = new LinearLayout(this);
            pText.setOrientation(LinearLayout.VERTICAL);
            pText.addView(Kit.label(this, p.title, 15, text, true));
            pText.addView(Kit.label(this, p.subtitle, 12.5f, soft, false));
            pCard.addView(pText, new LinearLayout.LayoutParams(0, -2, 1));
            if (selected) {
                pCard.addView(Kit.icon(this, R.drawable.ic_ui_check_circle, 18, accent));
            }
            Kit.add(body, pCard, i == 0 ? 14 : 8);
        }

        EditText nameField = field(body, "Machine name", InputType.TYPE_CLASS_TEXT, draftName);
        nameField.addTextChangedListener(watch(s -> draftName = s));

        LinearLayout opts = new LinearLayout(this);
        opts.setOrientation(LinearLayout.VERTICAL);
        opts.setBackground(Kit.shape(this, cardBg, 18, line));
        opts.setClipToOutline(true);
        Kit.add(body, opts, 12);

        LinuxDesktop.Environment[] envs = {
                LinuxDesktop.Environment.XFCE,
                LinuxDesktop.Environment.KDE,
                LinuxDesktop.Environment.SWAY
        };
        String[] envLabels = new String[envs.length];
        for (int i = 0; i < envs.length; i++) envLabels[i] = envs[i].label;
        newMachineChoice(opts, "Desktop", draftEnv.label, envLabels, true, i -> {
            draftPresetIdx = -1;
            draftEnv = envs[i];
        });

        LinuxDesktop.Resolution[] allRes = LinuxDesktop.Resolution.values();
        String[] resLabels = new String[allRes.length];
        for (int i = 0; i < allRes.length; i++) resLabels[i] = allRes[i].label;
        newMachineChoice(opts, "Resolution", draftRes.label, resLabels, true, i -> {
            draftPresetIdx = -1;
            draftRes = allRes[i];
        });

        LinuxScale.Scale[] scales = LinuxScale.Scale.values();
        String[] scaleLabels = new String[scales.length];
        for (int i = 0; i < scales.length; i++) scaleLabels[i] = scales[i].label;
        newMachineChoice(opts, "Scale", draftScale.label, scaleLabels, true, i -> {
            draftPresetIdx = -1;
            draftScale = scales[i];
        });

        int[] caps = {0, 30, 45};
        newMachineChoice(opts, "FPS cap", draftFpsCap == 0 ? "None" : draftFpsCap + " FPS",
                new String[] {"None", "30 FPS", "45 FPS"}, true, i -> {
                    draftPresetIdx = -1;
                    draftFpsCap = caps[i];
                });

        LinearLayout wlRow = new LinearLayout(this);
        wlRow.setGravity(Gravity.CENTER_VERTICAL);
        wlRow.setMinimumHeight(dp(54));
        wlRow.setPadding(dp(16), dp(8), dp(12), dp(8));
        LinearLayout wlText = new LinearLayout(this);
        wlText.setOrientation(LinearLayout.VERTICAL);
        wlText.addView(Kit.label(this, "Wayland host (experimental)", 14.5f, text, false));
        wlText.addView(Kit.label(this, "Atomic frames + Android vsync (Xfce/Sway)", 11.5f, soft, false));
        wlRow.addView(wlText, new LinearLayout.LayoutParams(0, -2, 1));
        Switch wlSwitch = new Switch(this);
        wlSwitch.setChecked(draftWayland);
        wlSwitch.setOnCheckedChangeListener((v, on) -> {
            draftPresetIdx = -1;
            draftWayland = on;
        });
        wlRow.addView(wlSwitch);
        wlRow.setOnClickListener(v -> wlSwitch.toggle());
        opts.addView(wlRow);

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);

        TextView cancelBtn = Kit.label(this, "Cancel", 14, soft, true);
        cancelBtn.setGravity(Gravity.CENTER);
        cancelBtn.setMinHeight(dp(46));
        cancelBtn.setPadding(dp(14), dp(8), dp(14), dp(8));
        Kit.press(cancelBtn, Color.TRANSPARENT, 14, v -> show(Screen.HOME));
        bar.addView(cancelBtn);

        bar.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));

        TextView createBtn = Kit.label(this, "Create", 14, text, true);
        createBtn.setGravity(Gravity.CENTER);
        createBtn.setMinHeight(dp(46));
        createBtn.setPadding(dp(16), dp(8), dp(16), dp(8));
        Kit.press(createBtn, cardBg, 14, line, v -> {
            LinuxMachines.create(this, draftName, draftEnv, draftRes, draftScale, draftFpsCap, draftWayland);
            show(Screen.HOME, true);
        });
        bar.addView(createBtn);

        TextView launchBtn = Kit.label(this, "Install & Start", 14, ThemePrefs.onAccent(this), true);
        launchBtn.setGravity(Gravity.CENTER);
        launchBtn.setMinHeight(dp(46));
        launchBtn.setPadding(dp(18), dp(8), dp(18), dp(8));
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(-2, -2);
        llp.leftMargin = dp(8);
        Kit.press(launchBtn, accent, 14, v -> {
            LinuxMachines.create(this, draftName, draftEnv, draftRes, draftScale, draftFpsCap, draftWayland);
            launchAfterInstall = true;
            expanded = true;
            LinuxInstaller.startDownloadAndInstall(this);
            show(Screen.PICK, true);
            poll();
        });
        bar.addView(launchBtn, llp);

        Kit.add(foot, bar, 0);
    }

    // ---- home and search ----

    private void home(LinearLayout body, LinearLayout foot, boolean search) {
        int text = ThemePrefs.textPrimary(this);
        int accent = ThemePrefs.accent(this);
        int cardBg = ThemePrefs.card(this);
        int line = ThemePrefs.line(this);
        String user = linux().getString("user", "");

        boolean wideHome = getResources().getConfiguration().screenWidthDp >= 600;
        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView greeting = Kit.label(this, search ? "Search" : "Hi, " + (user.isEmpty() ? "root" : user),
                wideHome ? 36 : 32, text, true);
        greeting.setTypeface(Typeface.create("sans-serif-condensed", Typeface.BOLD));
        greeting.setLetterSpacing(-0.025f);
        header.addView(greeting, new LinearLayout.LayoutParams(0, -2, 1));
        if (!search) {
            LinearLayout newBtn = new LinearLayout(this);
            newBtn.setGravity(Gravity.CENTER);
            newBtn.setMinimumHeight(dp(40));
            newBtn.setPadding(dp(14), dp(6), dp(14), dp(6));
            newBtn.addView(Kit.label(this, "+ New", 13.5f, ThemePrefs.onAccent(this), true));
            Kit.press(newBtn, accent, 99, v -> openNewMachine());
            header.addView(newBtn);
        }
        Kit.add(body, header, 10);

        // Quiet single-row hardware readout: Wi-Fi, Volume, and A: storage state.
        if (!search) {
            android.widget.HorizontalScrollView stripScroll = new android.widget.HorizontalScrollView(this);
            stripScroll.setHorizontalScrollBarEnabled(false);
            LinearLayout strip = new LinearLayout(this);
            strip.setGravity(Gravity.CENTER_VERTICAL);
            int soft = ThemePrefs.textSecondary(this);

            LinuxWifi.Snapshot wf = LinuxWifi.snapshot(this);
            String wfLabel = !wf.enabled ? "Off" : (wf.connected ? wf.ssid : "No Wi-Fi");
            strip.addView(statusChip(R.drawable.nav_wifi, wfLabel, soft,
                    v -> LinuxWifi.openWifiSettings(this)));

            int volPct = LinuxVolume.getPercent(this);
            boolean muted = LinuxVolume.isMuted(this);
            LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(-2, -2);
            vlp.leftMargin = dp(8);
            strip.addView(statusChip(muted ? R.drawable.ic_ui_volume_off : R.drawable.ic_ui_volume,
                    muted ? "Muted" : volPct + "%", soft,
                    v -> { LinuxVolume.toggleMute(this); show(Screen.HOME, false); }), vlp);

            boolean sharedA = AndroidStorageMount.isUsingSharedStorage(this);
            LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(-2, -2);
            alp.leftMargin = dp(8);
            strip.addView(statusChip(R.drawable.ic_ui_home_device,
                    sharedA ? "A: Shared" : "A: Grant access",
                    sharedA ? soft : accent,
                    v -> {
                        if (!sharedA) {
                            try {
                                startActivity(AndroidStorageMount.requestAccessIntent(this));
                            } catch (android.content.ActivityNotFoundException ignored) { }
                        } else {
                            android.widget.Toast.makeText(this,
                                    "A: -> " + AndroidStorageMount.currentBindPath(this),
                                    android.widget.Toast.LENGTH_SHORT).show();
                        }
                    }), alp);
            stripScroll.addView(strip);
            Kit.add(body, stripScroll, 8);
        }

        if (Setup.phantom(this) == Setup.Phantom.ON && !search) {
            Kit.button(body, "Android may stop your desktop. Fix this", false, 12,
                    v -> startActivity(new Intent(this, SetupActivity.class)));
        }

        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        Kit.add(body, list, 6);
        machine(list, "");

        // Search input pill sits right above the bottom nav bar (per sketch).
        if (search) {
            EditText q = field(foot, "Search machines", InputType.TYPE_CLASS_TEXT, "");
            q.addTextChangedListener(watch(s -> machine(list, s)));
        }

        // Bottom bar: [ Home | Search ] pill on left, circular Settings/Back button on right.
        LinearLayout nav = new LinearLayout(this);
        nav.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout pill = new LinearLayout(this);
        pill.setPadding(dp(4), dp(4), dp(4), dp(4));
        pill.setBackground(Kit.shape(this, cardBg, 99, line));

        pill.addView(pillIconBtn(R.drawable.ic_ui_nav_home, "Home", !search, v -> show(Screen.HOME)));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(dp(48), dp(40));
        slp.leftMargin = dp(4);
        pill.addView(pillIconBtn(R.drawable.ic_ui_search, "Search", search, v -> show(Screen.SEARCH)), slp);
        nav.addView(pill);

        nav.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));

        FrameLayout rightBtn = new FrameLayout(this);
        rightBtn.setContentDescription(search ? "Back" : "Settings");
        if (search) {
            rightBtn.addView(Kit.icon(this, R.drawable.ic_ui_back, 20, text),
                    new FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER));
        } else {
            rightBtn.addView(Kit.icon(this, R.drawable.ic_ui_nav_settings, 20, text),
                    new FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER));
        }
        Kit.press(rightBtn, cardBg, 99, line, v -> {
            if (search) show(Screen.HOME);
            else startActivity(new Intent(this, SettingsActivity.class));
        });
        nav.addView(rightBtn, new LinearLayout.LayoutParams(dp(48), dp(48)));
        Kit.add(foot, nav, 10);
    }

    private FrameLayout pillIconBtn(int iconRes, String desc, boolean active, View.OnClickListener click) {
        FrameLayout btn = new FrameLayout(this);
        btn.setContentDescription(desc);
        btn.setSelected(active);
        int fg = active ? ThemePrefs.onAccent(this) : ThemePrefs.textSecondary(this);
        int bg = active ? ThemePrefs.accent(this) : Color.TRANSPARENT;
        btn.addView(Kit.icon(this, iconRes, 20, fg),
                new FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER));
        Kit.press(btn, bg, 99, click);
        btn.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(40)));
        return btn;
    }

    private View statusChip(int iconRes, String label, int tint, View.OnClickListener click) {
        LinearLayout chip = new LinearLayout(this);
        chip.setGravity(Gravity.CENTER_VERTICAL);
        chip.setPadding(dp(10), dp(6), dp(12), dp(6));
        chip.addView(Kit.icon(this, iconRes, 14, tint));
        TextView tv = Kit.label(this, label, 12f, tint, false);
        tv.setSingleLine(true);
        tv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        tv.setMaxWidth(dp(120));
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(-2, -2);
        tlp.leftMargin = dp(6);
        chip.addView(tv, tlp);
        Kit.press(chip, ThemePrefs.card(this), 99, ThemePrefs.line(this), click);
        return chip;
    }

    private void showMachineActions(LinuxMachines.Machine m, boolean canDelete) {
        String[] items = canDelete ? new String[] {"Duplicate", "Delete"} : new String[] {"Duplicate"};
        Dialogs.builder(this)
                .setTitle(m.name)
                .setItems(items, (d, which) -> {
                    if (which == 0) {
                        LinuxMachines.duplicate(this, m);
                        show(Screen.HOME, false);
                    } else if (canDelete) {
                        LinuxMachines.delete(this, m.id);
                        show(Screen.HOME, false);
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void machine(LinearLayout list, String query) {
        list.removeAllViews();
        java.util.List<LinuxMachines.Machine> all = LinuxMachines.list(this);
        String active = LinuxMachines.activeId(this);
        String q = query.toLowerCase(java.util.Locale.ROOT);
        int shown = 0;

        for (LinuxMachines.Machine m : all) {
            LinuxDesktop.Environment env = m.env();
            LinuxDesktop.Resolution res = m.res();
            String resStr = res.width + "\u00D7" + res.height;
            String haystack = (m.name + " arch linux " + env.label + " " + resStr
                    + (m.waylandHost ? " wayland" : "")).toLowerCase(java.util.Locale.ROOT);
            if (!haystack.contains(q)) continue;
            shown++;

            boolean isActive = m.id.equals(active);
            boolean installed = LinuxInstaller.isInstalled(this, m);
            boolean installing = LinuxInstaller.isInstalling(m.id);
            Bitmap frame = installed ? lastFrame(m) : null;
            LinearLayout card = new LinearLayout(this);
            card.setPadding(dp(14), dp(14), dp(14), dp(14));
            card.setBackground(Kit.shape(this, ThemePrefs.card(this), 22,
                    isActive ? ThemePrefs.accent(this) : ThemePrefs.line(this), isActive ? 1.5f : 1f));
            Kit.add(list, card, 12);

            LinearLayout left = new LinearLayout(this);
            left.setOrientation(LinearLayout.VERTICAL);
            left.setGravity(Gravity.CENTER_VERTICAL);
            card.addView(left, new LinearLayout.LayoutParams(0, -2, 1));

            Kit.text(left, m.name, 18, ThemePrefs.textPrimary(this), 0);
            String meta = (installed ? "" : (installing ? "Installing\u2026 \u00B7 " : "Not installed \u00B7 "))
                    + "Arch \u00B7 " + env.label + " \u00B7 " + resStr
                    + (m.waylandHost ? " \u00B7 Wayland" : "");
            Kit.text(left, meta, 12f, ThemePrefs.textSecondary(this), 2);

            LinearLayout startBtn = new LinearLayout(this);
            startBtn.setGravity(Gravity.CENTER);
            startBtn.setMinimumHeight(dp(40));
            startBtn.setPadding(dp(14), dp(6), dp(14), dp(6));
            startBtn.addView(Kit.icon(this,
                    installed ? R.drawable.ic_ui_nav_play : R.drawable.ic_ui_download,
                    13, ThemePrefs.onAccent(this)));
            String startLabel = installing ? "Installing\u2026" : (installed ? "Start" : "Install & Start");
            TextView sText = Kit.label(this, startLabel, 14, ThemePrefs.onAccent(this), true);
            LinearLayout.LayoutParams stlp = new LinearLayout.LayoutParams(-2, -2);
            stlp.leftMargin = dp(6);
            startBtn.addView(sText, stlp);
            Kit.press(startBtn, ThemePrefs.accent(this), 14, v -> {
                LinuxMachines.activate(this, m);
                if (LinuxInstaller.isInstalled(this, m)) {
                    Distro.ARCH.remember(this);
                    startActivity(new Intent(this, MainActivity.class));
                } else {
                    launchAfterInstall = true;
                    expanded = true;
                    if (!LinuxInstaller.isRunning()) LinuxInstaller.startDownloadAndInstall(this);
                    show(Screen.PICK, true);
                    poll();
                }
            });
            Kit.add(left, startBtn, 12);

            LinearLayout actions = new LinearLayout(this);
            actions.setOrientation(LinearLayout.HORIZONTAL);
            TextView cfgBtn = Kit.label(this, "Config", 13.5f, ThemePrefs.textPrimary(this), true);
            cfgBtn.setGravity(Gravity.CENTER);
            cfgBtn.setMinimumHeight(dp(38));
            cfgBtn.setPadding(dp(12), dp(6), dp(12), dp(6));
            Kit.press(cfgBtn, ThemePrefs.bg(this), 12, ThemePrefs.line(this), v -> {
                LinuxMachines.activate(this, m);
                editing = true;
                show(Screen.CONFIG);
            });
            actions.addView(cfgBtn, new LinearLayout.LayoutParams(0, -2, 1));

            TextView moreBtn = Kit.label(this, "\u22EE", 16, ThemePrefs.textSecondary(this), true);
            moreBtn.setGravity(Gravity.CENTER);
            moreBtn.setContentDescription("More actions for " + m.name);
            moreBtn.setMinimumHeight(dp(38));
            moreBtn.setMinWidth(dp(40));
            LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(dp(40), -2);
            mlp.leftMargin = dp(6);
            Kit.press(moreBtn, ThemePrefs.bg(this), 12, ThemePrefs.line(this),
                    v -> showMachineActions(m, all.size() > 1));
            actions.addView(moreBtn, mlp);
            Kit.add(left, actions, 8);

            FrameLayout preview = new FrameLayout(this);
            preview.setBackground(Kit.shape(this, ThemePrefs.bg(this), 14, ThemePrefs.line(this)));
            preview.setClipToOutline(true);
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, -1, 1);
            p.leftMargin = dp(12);
            card.addView(preview, p);

            if (frame != null) {
                ImageView image = new ImageView(this);
                image.setImageBitmap(frame);
                image.setScaleType(ImageView.ScaleType.CENTER_CROP);
                image.setContentDescription("The desktop as last seen");
                preview.addView(image, new FrameLayout.LayoutParams(-1, -1));
            } else {
                preview.addView(Kit.mark(this, "Arch", 52, isActive ? ThemePrefs.accent(this) : ThemePrefs.textSecondary(this)),
                        new FrameLayout.LayoutParams(dp(52), dp(52), Gravity.CENTER));
            }
        }

        if (shown == 0) {
            Kit.text(list, "No machine matches. Try its name, \"arch\" or the desktop.", 14,
                    ThemePrefs.textSecondary(this), 16);
        }
    }

    /** A quarter-size copy of the machine's last framebuffer (rootspace_linux_proto.h v1/v2), or null. */
    private Bitmap lastFrame(LinuxMachines.Machine machine) {
        File fb = new File(LinuxMachines.home(this, machine), "run/fb0.raw");
        try (FileInputStream in = new FileInputStream(fb)) {
            ByteBuffer m = in.getChannel().map(java.nio.channels.FileChannel.MapMode.READ_ONLY, 0, fb.length())
                    .order(ByteOrder.LITTLE_ENDIAN);
            if (fb.length() < 64) return null;
            int version = m.getInt(4);
            int hdrSize = version >= 2 ? 256 : 64;
            int w = m.getInt(8), h = m.getInt(12);
            if (m.getInt(0) != 0x42464C49 || w < 4 || h < 4 || w > 4096 || h > 4096
                    || fb.length() < hdrSize + 4L * w * h) return null;
            int[] out = new int[(w / 4) * (h / 4)];
            for (int y = 0; y < h / 4; y++) {
                for (int x = 0; x < w / 4; x++) {
                    int v = m.getInt(hdrSize + 4 * (y * 4 * w + x * 4));
                    out[y * (w / 4) + x] = 0xFF000000 | (v & 0xFF) << 16 | (v & 0xFF00) | (v >> 16 & 0xFF);
                }
            }
            return Bitmap.createBitmap(out, w / 4, h / 4, Bitmap.Config.ARGB_8888);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }
}
