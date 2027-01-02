# Native Linux Runtime (`linux/`)

This module adds native, rootless **Arch Linux ARM** (`aarch64`) desktop environment support
(**Xfce 4**, **KDE Plasma**, **Sway**, and **Hyprland**) alongside Rootspace's existing Apple OS guests.

Because modern Android devices already run an arm64 Linux kernel, Linux user space runs with
**no CPU emulation and no root**. PRoot (with `seccomp` fast-path filtering) provides
unprivileged rootfs path virtualization, and a lightweight shared-memory display/input bridge
connects directly to Rootspace's existing `PanelLink` / `PanelView` surface.

## Components

| Path | Binary | Purpose |
| --- | --- | --- |
| `rootspace_linux_proto.h` | header | Shared binary structs for `/run/rootspace/fb0.raw` (`ILFB`) and `/run/rootspace/input.sock` (`ILIN`). |
| `display/rootspace-linux-display.c` | `liblinuxdisplay.so` | Android host daemon speaking the exact `PanelLink` (`kernel/hostlink.h`) wire protocol over `panel.sock`. Maps `<home>/run/fb0.raw` and relays touch/pointer/mouse/keyboard/wheel events to `<home>/run/input.sock`. |
| `guest/rootspace-linux-bridge.c` | `liblinuxbridge.so` | Guest-side glibc binary copied into `/usr/local/bin/rootspace-linux-bridge` inside Arch Linux ARM. Renders live `pacman`/boot output during first-run setup (`--console`), then mirrors `Xvfb`'s `-fbdir` XWD framebuffer to `/run/rootspace/fb0.raw` and injects input via `dlopen`'d `libX11.so.6` + `libXtst.so.6` (`--xvfb`). |
| `guest/rootspace-wlhost.c` | `liblinuxwlhost.so` | Experimental Wayland host that writes `fb0.raw` in place of `Xvfb`. Opt-in from Settings, for Xfce and Sway ([docs](../docs/wayland-host.md)). |
| `guest/font8x16.h` | header | Compact clean-room 5×7 bitmap font for the live boot and install console. |
| `scripts/build-linux.sh` | script | Builds `liblinuxdisplay.so`, `liblinuxbridge.so`, `libproot.so`, and `libprootloader.so` into `build/linux/`. |

## Desktop environments

Configured by `app/src/dev/irulune/rootspace/LinuxDesktop.java` and launched by the generated
`/usr/local/bin/rootspace-linux-session` script inside the rootfs:

- **Xfce 4 (`xfce`)**: `Xvfb` + `startxfce4`
- **KDE Plasma (`kde`)**: `Xvfb` + `startplasma-x11`
- **Sway (`sway`)**: `Xvfb` + `WLR_BACKENDS=x11 WLR_NO_HARDWARE_CURSORS=1 sway` (nested wlroots inside Xvfb so it shares the same framebuffer + XTest input bridge)
- **Hyprland (`hyprland`)**: `Xvfb` + `WLR_BACKENDS=x11 AQ_BACKEND=x11 WLR_NO_HARDWARE_CURSORS=1 AQ_NO_HARDWARE_CURSORS=1 WLR_RENDERER_ALLOW_SOFTWARE=1 Hyprland` with a lightweight default `/root/.config/hypr/hyprland.conf` (blur/shadows/animations disabled for smooth performance; `Super+Return`/`Super+Q` opens `foot`, `Super+R` opens `wofi`, `Super+C` closes window, `Super+M` exits)

## Graphics acceleration

- Software rendering (`LIBGL_ALWAYS_SOFTWARE=1`) is enabled by default for maximum compatibility across Adreno/Mali/PowerVR devices.
- Optional **Vulkan / Zink** mode can be toggled in **Settings → Linux Desktop** (passes `MESA_LOADER_DRIVER_OVERRIDE=zink` and `GALLIUM_DRIVER=zink`).

## System V IPC (`--sysvipc`)

PRoot's built-in `sysvipc` extension is compiled directly into `libproot.so` (`termux/proot`) and
enabled by default via `--sysvipc` in `LinuxRuntime.java`. It emulates `shm*`, `sem*`, and `msg*`
syscalls in userspace (using `memfd_create` on Android 10+ with `/dev/ashmem` fallback and a
socket under `PROOT_TMP_DIR`), which desktop apps and tools such as `fakeroot` rely on. You can
disable it per next boot in **Settings → Linux → System V IPC (--sysvipc)**.

## Separate machine environments

Each machine created in **New Machine** owns an isolated `root/`, `run/`, `tmp/`, and `.installed`
marker under `files/linux/arch/machines/<id>/` (the original `default` machine remains at
`files/linux/arch/`). Deleting a non-default machine removes its directory in the background.

## Hardware keyboards

Android intercepts hardware `Fn` keys in firmware/OS before apps receive them, so unrooted apps
cannot reliably detect `Fn` combos, and some OEM ROMs omit Android's modifier-key remap screen.
Instead, Rootspace enables attached/pogo alphabetic keyboards in Linux mode
(`Keyboard.setAllowInternal(true)`), provides an instant **Hardware Caps Lock key** remap
(`Normal`, `Super / Meta`, `Ctrl`, `Alt`, `Escape`), and includes in-app **Custom Super / Meta**
and **Custom Alt** key binders in **Settings → Linux → Instant controls**.

## Android storage mount

`app/src/dev/irulune/rootspace/AndroidStorageMount.java` bind-mounts Android storage into the
guest at `/mnt/android` (including `/mnt/android/Download`) with a `/a` symlink and an
**Android (A:)** GTK 3 bookmark in `/root/.config/gtk-3.0/bookmarks` (shown in Thunar and GTK
file pickers).

- **Multi-user safe:** resolves the current Android user's shared storage root dynamically via
  `Environment.getExternalStorageDirectory()` (e.g. `/storage/emulated/0`, `/storage/emulated/10`).
- **Permission fallback:** requires `MANAGE_EXTERNAL_STORAGE` on Android 11+ (API 30+) or
  `READ_EXTERNAL_STORAGE`/`WRITE_EXTERNAL_STORAGE` on API 26–29. When not granted yet, falls back
  to the app's own external files directory so `/mnt/android` remains usable.
- **`noexec` restriction:** Android mounts shared storage `noexec`; executables and `./script`
  cannot run directly from `/mnt/android`. Invoke scripts via an interpreter (e.g.
  `sh /mnt/android/script.sh`) or copy binaries into the Linux rootfs.
- **`Android/data` & `Android/obb`:** Android 11+ scoped storage restricts access to other apps'
  `Android/data` and `Android/obb` directories even with `MANAGE_EXTERNAL_STORAGE` granted.

## Building

```sh
scripts/build-linux.sh
scripts/build-apk.sh
```

`scripts/build-apk.sh` automatically packages `liblinuxdisplay.so` (when the NDK is present)
and bundles `liblinuxbridge.so`, `libproot.so`, and `libprootloader.so` from `build/linux/`
when built.
