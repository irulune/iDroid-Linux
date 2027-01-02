<!-- SPDX-License-Identifier: GPL-3.0-or-later -->

# Linux Display & GPU Phase 2 Architecture

Reference notes for the Phase 2 items implemented on `wayland-host` (targeting unrooted Android arm64 devices such as Mali-G57 / Helio G200 Ultimate at 2560×1600 @ 90 Hz).

## 1. Android `Choreographer` Vsync → `rootspace-wlhost`

- `PanelView.linuxVsyncTick` runs only while `linux && LinuxDesktop.waylandHost(context)` is enabled and the surface is visible (`surfaceCreated()` .. `surfaceDestroyed()`).
- Each frame callback sends a 20-byte `ID_VSYNC` (`0x53564449`, `'IDVS'`) packet over `PanelLink` with `frameTimeNanos` (`CLOCK_MONOTONIC`) and active display `periodNanos`.
- `liblinuxdisplay.so` writes `vsync_ns`, `vsync_period_ns`, and bumps `vsync_seq` in `IlfbHeader` v2 (`linux/rootspace_linux_proto.h`).
- Only when the guest sets `IlfbHeader.flags` bit 2 (`4u`, currently set by `rootspace-wlhost` and not Xvfb) does the daemon forward `ILIN_VSYNC` over `/run/rootspace/input.sock` (without stamping `g_pending_input_ns` latency metrics).
- `rootspace-wlhost` immediately drains `host.frames` via `flush_frame_callbacks(vs_ns)` on the real display phase and updates `host.frame_ns`. If no vsync tick arrives within `3 * frame_ns`, it automatically falls back to `host.timer`.

## 2. Shared `AHardwareBuffer` Copy Reduction

### Implemented
- **Dirty `ARect` locking (`rootspace-linux-display.c`):** `dl_present()` passes a row-bounded `ARect` (`{0, uy0, g_width, uy1}`) into `AHardwareBuffer_lock()` for partial updates so Mali gralloc avoids flushing/invalidating the entire 16 MB buffer on small changes.
- **Hybrid zero-double-copy (`rootspace-wlhost.c`):** Rows outside mapped popups and the cursor convert straight from `wl_shm` into `fb0.raw` via ARM64 NEON; `IlfbHeader` v2 merges skipped publishes across a 16-entry damage ring.

### Remaining Copy & Glibc/Bionic Boundary
`liblinuxwlhost.so` is compiled with **glibc** (`aarch64-linux-gnu-gcc`) so it runs inside Arch Linux ARM and links `libwayland-server` + `libxkbcommon`. Because it cannot link Android's Bionic `-landroid` (`AHardwareBuffer_*`) directly, eliminating the final `fb0.raw → AHardwareBuffer` copy requires a small Bionic companion (or `ahb-bridge` process) in the app UID:

1. `liblinuxdisplay.so` allocates `DL_SLOTS = 3` `AHardwareBuffer`s and sends their dma-buf handles to SurfaceFlinger (`DisplayLink`) and the Bionic helper via `AHardwareBuffer_sendHandleToUnixSocket()`.
2. The helper shares the active slot's CPU-writable mapping (or copies straight into the locked slot with `ARect` damage) and returns the release fence before `liblinuxwlhost.so` writes again.
3. Because `dl_poll_fences()` now guarantees a slot remains `in_flight` until its release fence signals, adding this helper will not introduce tearing or overwrite-while-scanning.

## 3. Experimental Unrooted 3D on Mali-G57 (VirGL / `virpipe`)

Mainline Panfrost/PanVK requires `/dev/dri/renderD*`, which is absent on unrooted stock Android kernels using `mali_kbase` (`/dev/mali0`). Turnip/Freedreno is Adreno-only.

Rootspace therefore exposes an **off-by-default** experimental VirGL path:

- **Toggle:** Settings → Linux → `VirGL 3D (experimental)` (`LinuxGpuConfig.virglEnabled()`).
- **Host hook:** If `libvirglserver.so` (`virgl_test_server` built against Android's native Mali GLES3.2/EGL driver) is bundled in `nativeLibraryDir`, `LinuxRuntime.boot()` launches it on `/run/rootspace/virgl.sock` (`--socket-path <runDir>/virgl.sock --use-gles`) and stops it in `LinuxRuntime.stop()`.
- **Guest environment:** `LinuxGpuConfig.sessionEnvSnippet()` checks `[ -S /run/rootspace/virgl.sock ]` and exports `GALLIUM_DRIVER=virpipe`, `VTEST_SOCKET_NAME=/run/rootspace/virgl.sock`, `MESA_GL_VERSION_OVERRIDE=4.3`, and `LIBGL_ALWAYS_SOFTWARE=0`. If the socket is absent, it logs a diagnostic line and falls back cleanly to tuned `llvmpipe` software rendering.
- **Note:** `libvirglserver.so` is not yet built by `scripts/build-linux.sh` CI; bundling it requires cross-compiling `virglrenderer` + `libepoxy` against the Android NDK (API 29+, `-DHAVE_OPENGLES`, `--enable-vtest`).
