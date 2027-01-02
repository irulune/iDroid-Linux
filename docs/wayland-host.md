# Wayland host: replacing Xvfb

`Xvfb -fbdir` draws into one file with no frame boundary, so changing the transport after
`fb0.raw` cannot remove its tearing. A Wayland compositor gets whole frames: a client's
`wl_surface.commit` says when a buffer is complete.

## Stages

1. `linux/guest/rootspace-wlhost.c`: a small compositor in the guest (`wl_shm`, `xdg-shell`,
   `wl_subcompositor`, input) that publishes atomically to the existing `fb0.raw` (consumed by
   either `PanelLink` or zero-copy Direct `DisplayLink` `AHardwareBuffer`). No `/dev/dri` required.
2. Start desktops on it behind **Settings → Wayland host (experimental)**: Sway nested, Xfce
   through rootful `Xwayland`, running as the configured user account with hibernate restore.
3. Drive frame callbacks from Android's vsync instead of a refresh-rate timer.
4. Move the compositor to the Android side and accept GPU buffers (`AHardwareBuffer`).

## Status

`rootspace-wlhost.c` builds in CI (`scripts/build-wlhost.sh`) with `libwayland-server` and
`libxkbcommon`, and includes:

- Atomic `wl_surface.commit()` with ARM64 NEON (`vqtbl1q_u8`) BGRX/BGRA → RGBA8888 conversion.
- Software cursor compositing (`wl_pointer.set_cursor`) with hotspot and minimal dirty-row updates.
- `xdg_popup` positioning (`xdg_positioner` anchor/gravity/offset + display-bounds clamping) and
  premultiplied alpha blending over the fullscreen toplevel (right-click and desktop menus work).
- `wl_subcompositor` (v1) for toolkits that bind it.
- Continuous high-resolution scrolling (`WL_POINTER_AXIS_SOURCE_CONTINUOUS`, `axis_stop` timer,
  26 px units matching `LinuxTouchGestures.SCROLL_STEP_DP`).
- `wl_touch` forwarding (`WL_SEAT_CAPABILITY_TOUCH`) with pointer fallback for `Xwayland`.
- Real display refresh rate timing via `--fps` (wired from Android's `ROOTSPACE_DISPLAY_HZ`).
- Non-root user launch (world-accessible `wayland-rootspace` socket), live boot console until the
  desktop starts, hibernate app restore (`/run/rootspace/hibernate.apps`), and exit diagnostics in
  `/run/rootspace/wlhost.log` before falling back to `Xvfb`.

It is off by default and can be paired with **Settings → Direct DisplayLink (experimental)**.
Still missing: native clipboard on Sway (`wl_data_device_manager`), soft-keyboard characters outside
the US layout, and Android vsync-driven frame callbacks (frames currently follow a timer set to
the phone's refresh rate). The Xvfb black-screen watchdog only applies to the Xvfb fallback path.

## Hyprland is still blocked

Read from the sources on 2026-12-30 (Aquamarine `590a73b`, Hyprland `5e21432`), not run:

- Aquamarine's only allocator is GBM on a DRM file descriptor. The headless backend has none,
  and `CBackend::start` fails with "no allocator available".
- Its Wayland backend takes the parent's `zwp_linux_dmabuf_v1` main device and resolves it with
  `drmGetDeviceFromDevId`, which needs a real DRM device.
- Hyprland's renderer creates EGL from a GBM device or an EGL DRM device.

So a Wayland host, even with a Vulkan driver in the guest, is not enough. Hyprland also needs
a patched Aquamarine and renderer (an allocator without DRM), which means maintaining a fork.

## GPU drivers

Turnip is for Adreno only. MediaTek and other Mali devices (for example the MT6897 in the
Infinix X6856) need a different route, such as Vortek or PanVK. Probe the device before choosing.
