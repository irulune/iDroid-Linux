// SPDX-License-Identifier: GPL-3.0-or-later
/*
 * rootspace-wlhost: a lightweight Wayland host compositor publishing atomically to
 * Rootspace's shared fb0.raw (consumed by PanelLink or zero-copy Direct DisplayLink
 * AHardwareBuffer), replacing Xvfb -fbdir to eliminate single-buffer tearing.
 *
 * Features:
 *   - Atomic wl_surface.commit() with ARM64 NEON BGRX/BGRA -> RGBA8888 conversion.
 *   - Fullscreen toplevel + stacked xdg_popup menus/dropdowns with alpha blending.
 *   - Real wl_pointer.set_cursor compositing with hotspot & minimal dirty-row updates.
 *   - Continuous high-resolution scrolling (WL_POINTER_AXIS_SOURCE_CONTINUOUS + axis_stop).
 *   - wl_keyboard (real xkbcommon US keymap), wl_pointer, and wl_touch.
 *   - Minimal wl_subcompositor support for toolkits that bind it.
 *   - Real display refresh rate timing (--fps) via CLOCK_MONOTONIC.
 *
 * Only wl_shm buffers are accepted (no /dev/dri required). See docs/wayland-host.md.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <linux/futex.h>
#include <linux/input-event-codes.h>
#include <sched.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>
#include <wayland-server.h>
#include <xkbcommon/xkbcommon.h>

#if defined(__aarch64__)
#include <arm_neon.h>
#endif

#include "../rootspace_linux_proto.h"
#include "xdg-shell-server-protocol.h"

struct positioner_data {
    int32_t width, height;
    int32_t anchor_x, anchor_y, anchor_w, anchor_h;
    uint32_t anchor, gravity, constraint;
    int32_t offset_x, offset_y;
};

struct surface {
    struct wl_resource *resource;
    struct wl_resource *xdg_surface;
    struct wl_resource *toplevel;
    struct wl_resource *popup;
    struct wl_resource *subsurface;
    struct surface *parent;              /* for popups/subsurfaces */
    struct wl_list popup_link;           /* in host.popups */
    bool in_popup_list;
    bool mapped;

    int32_t x, y;                        /* relative/global placement for popup/subsurface */
    int32_t width, height;               /* last committed buffer size */
    uint32_t *rgba;                      /* retained RGBA8888 copy for popups/cursors */
    size_t rgba_cap;                     /* capacity in pixels */
    bool is_cursor;
    bool is_opaque;

    struct wl_resource *buffer;          /* attached, not yet committed */
    struct wl_listener buffer_destroy;
    struct wl_list frames;               /* callbacks requested since the last commit */
    int64_t damage_y0, damage_y1;        /* empty when y0 >= y1 */
    int configured;
};

static struct {
    struct wl_display *display;
    struct IlfbHeader *hdr;
    uint8_t *pixels;                     /* mmap'd fb0.raw pixel area */
    uint32_t *top_pixels;                /* clean backing copy of fullscreen toplevel (no cursor/popups) */
    uint8_t *row_stale;                  /* 1 = fb0.raw row is clean & top_pixels stale; 0 = top_pixels clean */
    uint32_t width, height;
    struct surface *shown;               /* whose content top_pixels holds */
    struct wl_list popups;               /* mapped/active xdg_popup surfaces (bottom -> top) */

    struct wl_list frames;               /* committed callbacks, fired by the vsync timer */
    struct wl_event_source *timer;
    struct wl_event_source *axis_stop_timer;
    uint32_t refresh_hz;
    uint64_t frame_ns;
    uint64_t last_frame_ns;
    uint64_t last_vsync_ns;
    int frame_ms;
    bool vsync_active;
    bool scrolling_y, scrolling_x;

    struct surface *focus;               /* gets pointer, keyboard, and touch events */
    struct wl_list pointers, keyboards, touches;
    struct xkb_keymap *keymap;
    struct xkb_state *xkb;
    int keymap_fd;
    uint32_t keymap_size;

    double px, py;                       /* pointer position in pixels */
    uint32_t buttons;                    /* ILIN button mask held now */
    int touching;

    bool client_set_cursor;
    struct surface *cursor_surface;      /* active cursor surface (NULL = hidden) */
    int32_t cursor_hx, cursor_hy;        /* hotspot in cursor pixels */
    int32_t drawn_cx0, drawn_cy0;        /* last drawn cursor rect (inclusive) */
    int32_t drawn_cx1, drawn_cy1;        /* last drawn cursor rect (exclusive) */
    bool cursor_drawn;

    uint32_t reconfig_tries;
    const char *input_path;
    int input_fd;
    struct wl_event_source *input_source, *retry;
    uint8_t input_buf[sizeof(struct IlInputEvent)];
    size_t input_got;
} host;

static void destroy_resource(struct wl_client *c, struct wl_resource *r) {
    (void)c;
    wl_resource_destroy(r);
}

static void unlink_resource(struct wl_resource *r) {
    wl_list_remove(wl_resource_get_link(r));
}

static uint64_t now_monotonic_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ull + (uint64_t)ts.tv_nsec;
}

static uint32_t now_ms(void) {
    return (uint32_t)(now_monotonic_ns() / 1000000ull);
}

#define FALLBACK_CURSOR_W 12
#define FALLBACK_CURSOR_H 18

/* Crisp 12x18 arrow cursor (0=transparent, 1=black outline, 2=white fill). */
static const uint8_t fallback_cursor_mask[FALLBACK_CURSOR_H][FALLBACK_CURSOR_W] = {
    {1,0,0,0,0,0,0,0,0,0,0,0},
    {1,1,0,0,0,0,0,0,0,0,0,0},
    {1,2,1,0,0,0,0,0,0,0,0,0},
    {1,2,2,1,0,0,0,0,0,0,0,0},
    {1,2,2,2,1,0,0,0,0,0,0,0},
    {1,2,2,2,2,1,0,0,0,0,0,0},
    {1,2,2,2,2,2,1,0,0,0,0,0},
    {1,2,2,2,2,2,2,1,0,0,0,0},
    {1,2,2,2,2,2,2,2,1,0,0,0},
    {1,2,2,2,2,2,2,2,2,1,0,0},
    {1,2,2,2,2,2,1,1,1,1,1,0},
    {1,2,2,1,2,2,1,0,0,0,0,0},
    {1,2,1,0,1,2,2,1,0,0,0,0},
    {1,1,0,0,1,2,2,1,0,0,0,0},
    {0,0,0,0,0,1,2,2,1,0,0,0},
    {0,0,0,0,0,1,2,2,1,0,0,0},
    {0,0,0,0,0,0,1,1,0,0,0,0},
    {0,0,0,0,0,0,0,0,0,0,0,0},
};
static uint32_t fallback_cursor_rgba[FALLBACK_CURSOR_W * FALLBACK_CURSOR_H];

static void init_fallback_cursor(void) {
    for (int y = 0; y < FALLBACK_CURSOR_H; y++) {
        for (int x = 0; x < FALLBACK_CURSOR_W; x++) {
            uint8_t m = fallback_cursor_mask[y][x];
            uint32_t px = (m == 1) ? 0xFF000000u : (m == 2) ? 0xFFFFFFFFu : 0x00000000u;
            fallback_cursor_rgba[y * FALLBACK_CURSOR_W + x] = px;
        }
    }
}

static inline const uint32_t *active_cursor_rgba(int32_t *w, int32_t *h,
                                                 int32_t *hx, int32_t *hy, bool *opaque) {
    if (host.cursor_surface && host.cursor_surface->rgba
            && host.cursor_surface->width > 0 && host.cursor_surface->height > 0) {
        *w = host.cursor_surface->width;
        *h = host.cursor_surface->height;
        *hx = host.cursor_hx;
        *hy = host.cursor_hy;
        *opaque = host.cursor_surface->is_opaque;
        return host.cursor_surface->rgba;
    }
    if (!host.client_set_cursor) {
        *w = FALLBACK_CURSOR_W;
        *h = FALLBACK_CURSOR_H;
        *hx = 0;
        *hy = 0;
        *opaque = false;
        return fallback_cursor_rgba;
    }
    return NULL;
}

/* ---- pixel conversion & alpha blending ---- */

/* wl_shm ARGB8888/XRGB8888 is [B,G,R,A] in memory; fb0.raw is [R,G,B,A] (LE 0xAABBGGRR). */
static inline void convert_row(uint32_t *dst, const uint32_t *src, uint32_t n, bool opaque) {
    uint32_t i = 0;
#if defined(__aarch64__)
    static const uint8_t perm_bytes[16] = {
        2, 1, 0, 3,  6, 5, 4, 7,  10, 9, 8, 11,  14, 13, 12, 15
    };
    const uint8x16_t perm = vld1q_u8(perm_bytes);
    const uint8x16_t alpha = vreinterpretq_u8_u32(vdupq_n_u32(0xFF000000u));
    if (opaque) {
        for (; i + 16u <= n; i += 16u) {
            __builtin_prefetch(src + i + 64u, 0, 0);
            uint8x16_t v0 = vld1q_u8((const uint8_t *)(src + i));
            uint8x16_t v1 = vld1q_u8((const uint8_t *)(src + i + 4u));
            uint8x16_t v2 = vld1q_u8((const uint8_t *)(src + i + 8u));
            uint8x16_t v3 = vld1q_u8((const uint8_t *)(src + i + 12u));
            vst1q_u8((uint8_t *)(dst + i),       vorrq_u8(vqtbl1q_u8(v0, perm), alpha));
            vst1q_u8((uint8_t *)(dst + i + 4u),  vorrq_u8(vqtbl1q_u8(v1, perm), alpha));
            vst1q_u8((uint8_t *)(dst + i + 8u),  vorrq_u8(vqtbl1q_u8(v2, perm), alpha));
            vst1q_u8((uint8_t *)(dst + i + 12u), vorrq_u8(vqtbl1q_u8(v3, perm), alpha));
        }
        for (; i + 4u <= n; i += 4u) {
            uint8x16_t v = vld1q_u8((const uint8_t *)(src + i));
            vst1q_u8((uint8_t *)(dst + i), vorrq_u8(vqtbl1q_u8(v, perm), alpha));
        }
    } else {
        for (; i + 16u <= n; i += 16u) {
            __builtin_prefetch(src + i + 64u, 0, 0);
            uint8x16_t v0 = vld1q_u8((const uint8_t *)(src + i));
            uint8x16_t v1 = vld1q_u8((const uint8_t *)(src + i + 4u));
            uint8x16_t v2 = vld1q_u8((const uint8_t *)(src + i + 8u));
            uint8x16_t v3 = vld1q_u8((const uint8_t *)(src + i + 12u));
            vst1q_u8((uint8_t *)(dst + i),       vqtbl1q_u8(v0, perm));
            vst1q_u8((uint8_t *)(dst + i + 4u),  vqtbl1q_u8(v1, perm));
            vst1q_u8((uint8_t *)(dst + i + 8u),  vqtbl1q_u8(v2, perm));
            vst1q_u8((uint8_t *)(dst + i + 12u), vqtbl1q_u8(v3, perm));
        }
        for (; i + 4u <= n; i += 4u) {
            uint8x16_t v = vld1q_u8((const uint8_t *)(src + i));
            vst1q_u8((uint8_t *)(dst + i), vqtbl1q_u8(v, perm));
        }
    }
#endif
    const uint32_t mask_a = opaque ? 0xFF000000u : 0x00000000u;
    for (; i < n; i++) {
        uint32_t p = src[i];
        uint32_t a = opaque ? mask_a : (p & 0xFF000000u);
        dst[i] = a | (p & 0x0000FF00u) | ((p >> 16) & 0xFFu) | ((p & 0xFFu) << 16);
    }
}

/* Converts BGRA/BGRX row to opaque RGBA in-place and returns true if any pixel changed. */
static inline bool convert_row_opaque_diff(uint32_t *dst, const uint32_t *src,
                                           uint32_t n, uint32_t width) {
    uint32_t i = 0;
    bool changed = false;
#if defined(__aarch64__)
    static const uint8_t perm_bytes[16] = {
        2, 1, 0, 3,  6, 5, 4, 7,  10, 9, 8, 11,  14, 13, 12, 15
    };
    const uint8x16_t perm = vld1q_u8(perm_bytes);
    const uint8x16_t alpha = vreinterpretq_u8_u32(vdupq_n_u32(0xFF000000u));
    for (; i + 4u <= n; i += 4u) {
        uint8x16_t v = vld1q_u8((const uint8_t *)(src + i));
        uint8x16_t out = vorrq_u8(vqtbl1q_u8(v, perm), alpha);
        uint8x16_t old = vld1q_u8((const uint8_t *)(dst + i));
        uint8x16_t diff = veorq_u8(out, old);
        if (vmaxvq_u32(vreinterpretq_u32_u8(diff)) != 0u) {
            vst1q_u8((uint8_t *)(dst + i), out);
            changed = true;
        }
    }
#endif
    for (; i < n; i++) {
        uint32_t p = src[i];
        uint32_t out = 0xFF000000u | (p & 0x0000FF00u) | ((p >> 16) & 0xFFu) | ((p & 0xFFu) << 16);
        if (dst[i] != out) {
            dst[i] = out;
            changed = true;
        }
    }
    for (; i < width; i++) {
        if (dst[i] != 0xFF000000u) {
            dst[i] = 0xFF000000u;
            changed = true;
        }
    }
    return changed;
}

/* Exact round((x) / 255) for 0 <= x <= 255*255 with no division instruction. */
static inline uint32_t fast_div255(uint32_t x) {
    uint32_t t = x + 128u;
    return (t + (t >> 8)) >> 8;
}

/* Blend premultiplied RGBA8888 src pixel over opaque RGBA8888 dst pixel. */
static inline uint32_t blend_premul_rgba(uint32_t dst, uint32_t src) {
    uint32_t a = src >> 24;
    if (a == 255u) return src;
    if (a == 0u) return dst;
    uint32_t inv = 255u - a;
    uint32_t sr = src & 0xFFu;
    uint32_t sg = (src >> 8) & 0xFFu;
    uint32_t sb = (src >> 16) & 0xFFu;
    uint32_t dr = dst & 0xFFu;
    uint32_t dg = (dst >> 8) & 0xFFu;
    uint32_t db = (dst >> 16) & 0xFFu;
    uint32_t r = sr + fast_div255(dr * inv);
    uint32_t g = sg + fast_div255(dg * inv);
    uint32_t b = sb + fast_div255(db * inv);
    if (r > 255u) r = 255u;
    if (g > 255u) g = 255u;
    if (b > 255u) b = 255u;
    return 0xFF000000u | (b << 16) | (g << 8) | r;
}

#if defined(__aarch64__)
static inline uint8x8_t neon_div255_u16(uint16x8_t x) {
    uint16x8_t t = vaddq_u16(x, vdupq_n_u16(128u));
    return vshrn_n_u16(vaddq_u16(t, vshrq_n_u16(t, 8)), 8);
}

static inline void blend_premul_row_neon(uint32_t *dst, const uint32_t *src, int32_t n) {
    int32_t i = 0;
    const uint8x8_t v255 = vdup_n_u8(255u);
    for (; i + 8 <= n; i += 8) {
        uint8x8x4_t s = vld4_u8((const uint8_t *)(src + i));
        uint64_t a64 = vget_lane_u64(vreinterpret_u64_u8(s.val[3]), 0);
        if (a64 == 0ull) continue; /* fully transparent span: skip load/store */
        if (a64 == ~0ull) {        /* fully opaque span: copy directly */
            vst4_u8((uint8_t *)(dst + i), s);
            continue;
        }
        uint8x8x4_t d = vld4_u8((const uint8_t *)(dst + i));
        uint8x8_t inv = vsub_u8(v255, s.val[3]);
        uint8x8_t r = vqadd_u8(s.val[0], neon_div255_u16(vmull_u8(d.val[0], inv)));
        uint8x8_t g = vqadd_u8(s.val[1], neon_div255_u16(vmull_u8(d.val[1], inv)));
        uint8x8_t b = vqadd_u8(s.val[2], neon_div255_u16(vmull_u8(d.val[2], inv)));
        uint8x8x4_t out = {{ r, g, b, v255 }};
        vst4_u8((uint8_t *)(dst + i), out);
    }
    for (; i < n; i++) {
        dst[i] = blend_premul_rgba(dst[i], src[i]);
    }
}
#endif

static void blend_overlay_rows(uint32_t *fb_px, uint32_t band_y0, uint32_t band_y1,
                               const uint32_t *ov_rgba, int32_t ov_x, int32_t ov_y,
                               int32_t ov_w, int32_t ov_h, bool opaque) {
    if (!ov_rgba || ov_w <= 0 || ov_h <= 0) return;
    int32_t sy0 = (int32_t)band_y0 > ov_y ? (int32_t)band_y0 : ov_y;
    int32_t sy1 = (int32_t)band_y1 < (ov_y + ov_h) ? (int32_t)band_y1 : (ov_y + ov_h);
    if (sy0 < 0) sy0 = 0;
    if (sy1 > (int32_t)host.height) sy1 = (int32_t)host.height;
    int32_t sx0 = ov_x > 0 ? ov_x : 0;
    int32_t sx1 = (ov_x + ov_w) < (int32_t)host.width ? (ov_x + ov_w) : (int32_t)host.width;
    if (sy0 >= sy1 || sx0 >= sx1) return;

    int32_t span = sx1 - sx0;
    for (int32_t y = sy0; y < sy1; y++) {
        uint32_t *dst = fb_px + (size_t)y * host.width + sx0;
        const uint32_t *src = ov_rgba + (size_t)(y - ov_y) * (size_t)ov_w + (sx0 - ov_x);
        if (opaque) {
            memcpy(dst, src, (size_t)span * 4u);
        } else {
#if defined(__aarch64__)
            blend_premul_row_neon(dst, src, span);
#else
            for (int32_t x = 0; x < span; x++) {
                dst[x] = blend_premul_rgba(dst[x], src[x]);
            }
#endif
        }
    }
}

static bool retain_surface_rgba(struct surface *s, struct wl_shm_buffer *shm) {
    int32_t w = wl_shm_buffer_get_width(shm);
    int32_t h = wl_shm_buffer_get_height(shm);
    int32_t stride = wl_shm_buffer_get_stride(shm);
    uint32_t fmt = wl_shm_buffer_get_format(shm);
    if (w <= 0 || h <= 0 || stride < w * 4 || w > 4096 || h > 4096) return false;
    if (fmt != WL_SHM_FORMAT_ARGB8888 && fmt != WL_SHM_FORMAT_XRGB8888) return false;
    bool opaque = (fmt == WL_SHM_FORMAT_XRGB8888);
    size_t need = (size_t)w * (size_t)h;
    if (need > s->rgba_cap) {
        uint32_t *nr = (uint32_t *)realloc(s->rgba, need * 4u);
        if (!nr) return false;
        s->rgba = nr;
        s->rgba_cap = need;
    }
    wl_shm_buffer_begin_access(shm);
    const uint8_t *src = wl_shm_buffer_get_data(shm);
    for (int32_t y = 0; y < h; y++) {
        convert_row(s->rgba + (size_t)y * (size_t)w,
                    (const uint32_t *)(src + (size_t)y * (size_t)stride),
                    (uint32_t)w, opaque);
    }
    wl_shm_buffer_end_access(shm);
    s->width = w;
    s->height = h;
    s->is_opaque = opaque;
    return true;
}

static void surface_abs_pos(const struct surface *s, int32_t *ox, int32_t *oy) {
    int32_t x = 0, y = 0;
    int depth = 0;
    for (const struct surface *cur = s; cur && depth < 8; cur = cur->parent, depth++) {
        x += cur->x;
        y += cur->y;
    }
    *ox = x;
    *oy = y;
}

/* ---- atomic publishing to fb0.raw (seqlock + FUTEX_WAKE) ---- */

#define MAX_OVERLAY_SPANS 32

struct y_span {
    uint32_t y0, y1;
};

static inline void add_clipped_span(struct y_span *spans, int *count, bool *overflow,
                                    uint32_t clip_y0, uint32_t clip_y1,
                                    int32_t ry0, int32_t ry1) {
    if (ry0 < (int32_t)clip_y0) ry0 = (int32_t)clip_y0;
    if (ry1 > (int32_t)clip_y1) ry1 = (int32_t)clip_y1;
    if (ry0 >= ry1) return;
    if (*count >= MAX_OVERLAY_SPANS) { *overflow = true; return; }
    spans[(*count)++] = (struct y_span){ (uint32_t)ry0, (uint32_t)ry1 };
}

static int collect_overlay_spans(uint32_t clip_y0, uint32_t clip_y1,
                                 struct y_span *spans, bool include_drawn_cursor,
                                 bool *overflow) {
    int count = 0;
    *overflow = false;
    struct surface *pop;
    wl_list_for_each(pop, &host.popups, popup_link) {
        if (!pop->mapped || !pop->rgba || pop->height <= 0) continue;
        int32_t ox = 0, oy = 0;
        surface_abs_pos(pop, &ox, &oy);
        (void)ox;
        add_clipped_span(spans, &count, overflow, clip_y0, clip_y1, oy, oy + pop->height);
    }
    int32_t cur_w = 0, cur_h = 0, cur_hx = 0, cur_hy = 0;
    bool cur_opaque = false;
    if (active_cursor_rgba(&cur_w, &cur_h, &cur_hx, &cur_hy, &cur_opaque)) {
        int32_t cy = (int32_t)host.py - cur_hy;
        add_clipped_span(spans, &count, overflow, clip_y0, clip_y1, cy, cy + cur_h);
    }
    if (include_drawn_cursor && host.cursor_drawn) {
        add_clipped_span(spans, &count, overflow, clip_y0, clip_y1,
                         host.drawn_cy0, host.drawn_cy1);
    }
    return count;
}

static inline bool row_in_spans(uint32_t y, const struct y_span *spans, int count) {
    for (int i = 0; i < count; i++) {
        if (y >= spans[i].y0 && y < spans[i].y1) return true;
    }
    return false;
}

static void sync_and_blend_band(uint32_t *fb_px, uint32_t y0, uint32_t y1) {
    size_t row_bytes = (size_t)host.width * 4u;
    uint32_t y = y0;
    while (y < y1) {
        uint8_t stale = host.row_stale[y];
        uint32_t run_end = y + 1u;
        while (run_end < y1 && host.row_stale[run_end] == stale) run_end++;
        size_t off = (size_t)y * host.width;
        size_t len = (size_t)(run_end - y) * row_bytes;
        if (stale) {
            /* Row in fb0.raw is clean (no overlay); save it to top_pixels once. */
            memcpy(host.top_pixels + off, fb_px + off, len);
            memset(host.row_stale + y, 0, run_end - y);
        } else {
            /* Row in top_pixels is clean; restore it before re-blending overlays. */
            memcpy(fb_px + off, host.top_pixels + off, len);
        }
        y = run_end;
    }

    struct surface *pop;
    wl_list_for_each(pop, &host.popups, popup_link) {
        if (!pop->mapped || !pop->rgba) continue;
        int32_t ox = 0, oy = 0;
        surface_abs_pos(pop, &ox, &oy);
        blend_overlay_rows(fb_px, y0, y1, pop->rgba, ox, oy, pop->width, pop->height, pop->is_opaque);
    }

    int32_t cur_w = 0, cur_h = 0, cur_hx = 0, cur_hy = 0;
    bool cur_opaque = false;
    const uint32_t *cur_rgba = active_cursor_rgba(&cur_w, &cur_h, &cur_hx, &cur_hy, &cur_opaque);
    if (cur_rgba) {
        int32_t cx = (int32_t)host.px - cur_hx;
        int32_t cy = (int32_t)host.py - cur_hy;
        blend_overlay_rows(fb_px, y0, y1, cur_rgba, cx, cy, cur_w, cur_h, cur_opaque);
    }
}

static void update_cursor_drawn_state(void) {
    int32_t cur_w = 0, cur_h = 0, cur_hx = 0, cur_hy = 0;
    bool cur_opaque = false;
    if (active_cursor_rgba(&cur_w, &cur_h, &cur_hx, &cur_hy, &cur_opaque)) {
        int32_t cx = (int32_t)host.px - cur_hx;
        int32_t cy = (int32_t)host.py - cur_hy;
        host.drawn_cx0 = cx;
        host.drawn_cy0 = cy;
        host.drawn_cx1 = cx + cur_w;
        host.drawn_cy1 = cy + cur_h;
        host.cursor_drawn = true;
    } else {
        host.cursor_drawn = false;
    }
}

static void publish_two_bands(uint32_t ay0, uint32_t ay1, uint32_t by0, uint32_t by1) {
    if (ay0 >= host.height || ay0 >= ay1) { ay0 = 0; ay1 = 0; }
    else if (ay1 > host.height) ay1 = host.height;
    if (by0 >= host.height || by0 >= by1) { by0 = 0; by1 = 0; }
    else if (by1 > host.height) by1 = host.height;
    if (ay0 >= ay1 && by0 >= by1) return;

    /* Merge overlapping/touching bands or normalize ordering. */
    bool have_a = (ay0 < ay1);
    bool have_b = (by0 < by1);
    uint32_t dirty_y0, dirty_y1;
    if (have_a && have_b) {
        if (ay0 > by0) {
            uint32_t ty0 = ay0, ty1 = ay1;
            ay0 = by0; ay1 = by1;
            by0 = ty0; by1 = ty1;
        }
        if (by0 <= ay1) {
            if (by1 > ay1) ay1 = by1;
            have_b = false;
        }
        dirty_y0 = ay0;
        dirty_y1 = have_b ? by1 : ay1;
    } else if (have_a) {
        dirty_y0 = ay0;
        dirty_y1 = ay1;
    } else {
        ay0 = by0; ay1 = by1;
        have_b = false;
        dirty_y0 = ay0;
        dirty_y1 = ay1;
    }

    _Atomic uint32_t *seq = (_Atomic uint32_t *)&host.hdr->seq;
    uint32_t odd = atomic_load_explicit(seq, memory_order_relaxed);
    odd = (odd & 1u) ? odd : (odd + 1u);
    atomic_store_explicit(seq, odd, memory_order_release);
    atomic_thread_fence(memory_order_release);

    uint32_t *fb_px = (uint32_t *)host.pixels;
    sync_and_blend_band(fb_px, ay0, ay1);
    if (have_b) sync_and_blend_band(fb_px, by0, by1);
    update_cursor_drawn_state();

    ilfb_record_damage(host.hdr, odd + 1u, dirty_y0, dirty_y1);
    atomic_store_explicit(seq, odd + 1u, memory_order_release);
    syscall(SYS_futex, (int *)seq, FUTEX_WAKE, INT_MAX, NULL, NULL, 0);
}

static void publish_rect(uint32_t y0, uint32_t y1) {
    publish_two_bands(y0, y1, 0u, 0u);
}

static void redraw_cursor_band(int32_t old_y0, int32_t old_y1, bool had_old) {
    uint32_t ay0 = 0, ay1 = 0, by0 = 0, by1 = 0;
    if (had_old) {
        if (old_y0 < 0) old_y0 = 0;
        if (old_y1 > (int32_t)host.height) old_y1 = (int32_t)host.height;
        if (old_y0 < old_y1) { ay0 = (uint32_t)old_y0; ay1 = (uint32_t)old_y1; }
    }
    int32_t cur_w = 0, cur_h = 0, cur_hx = 0, cur_hy = 0;
    bool cur_opaque = false;
    if (active_cursor_rgba(&cur_w, &cur_h, &cur_hx, &cur_hy, &cur_opaque)) {
        int32_t ny0 = (int32_t)host.py - cur_hy;
        int32_t ny1 = ny0 + cur_h;
        if (ny0 < 0) ny0 = 0;
        if (ny1 > (int32_t)host.height) ny1 = (int32_t)host.height;
        if (ny0 < ny1) { by0 = (uint32_t)ny0; by1 = (uint32_t)ny1; }
    }
    publish_two_bands(ay0, ay1, by0, by1);
}

static void set_focus(struct surface *s);

static void copy_toplevel_and_publish(struct wl_shm_buffer *shm, uint32_t y0, uint32_t y1,
                                      bool force_full) {
    int32_t stride = wl_shm_buffer_get_stride(shm);
    int32_t bw = wl_shm_buffer_get_width(shm);
    int32_t bh = wl_shm_buffer_get_height(shm);
    uint32_t fmt = wl_shm_buffer_get_format(shm);
    if (bw <= 0 || bh <= 0 || stride < bw * 4) return;
    if (fmt != WL_SHM_FORMAT_ARGB8888 && fmt != WL_SHM_FORMAT_XRGB8888) return;
    if (y0 >= host.height) return;
    if (y1 > host.height) y1 = host.height;
    if (y0 >= y1) return;

    uint32_t w = (uint32_t)bw;
    if (w > (uint32_t)stride / 4u) w = (uint32_t)stride / 4u;
    if (w > host.width) w = host.width;
    uint32_t h = (uint32_t)bh;

    struct y_span spans[MAX_OVERLAY_SPANS];
    bool overflow = false;
    int nspans = collect_overlay_spans(y0, y1, spans, true, &overflow);

    _Atomic uint32_t *seq = (_Atomic uint32_t *)&host.hdr->seq;
    uint32_t prev_seq = atomic_load_explicit(seq, memory_order_relaxed);
    uint32_t odd = (prev_seq & 1u) ? prev_seq : (prev_seq + 1u);
    atomic_store_explicit(seq, odd, memory_order_release);
    atomic_thread_fence(memory_order_release);

    wl_shm_buffer_begin_access(shm);
    const uint8_t *src = wl_shm_buffer_get_data(shm);
    uint32_t *fb_px = (uint32_t *)host.pixels;
    size_t row_bytes = (size_t)host.width * 4u;
    uint32_t actual_y0 = host.height;
    uint32_t actual_y1 = 0u;
    bool diff_check = !force_full && (y1 - y0 >= host.height / 2u);

    if (nspans == 0 && !overflow) {
        /* Fast path: no overlay intersects [y0, y1); convert directly into fb0.raw. */
        if (diff_check) {
            for (uint32_t y = y0; y < y1; y++) {
                uint32_t *dst = fb_px + (size_t)y * host.width;
                uint32_t n = y < h ? w : 0;
                if (convert_row_opaque_diff(dst, (const uint32_t *)(src + (size_t)y * (size_t)stride), n, host.width)) {
                    if (y < actual_y0) actual_y0 = y;
                    actual_y1 = y + 1u;
                    host.row_stale[y] = 1;
                }
            }
        } else {
            for (uint32_t y = y0; y < y1; y++) {
                uint32_t *dst = fb_px + (size_t)y * host.width;
                uint32_t n = y < h ? w : 0;
                if (n) convert_row(dst, (const uint32_t *)(src + (size_t)y * (size_t)stride), n, true);
                for (uint32_t x = n; x < host.width; x++) dst[x] = 0xFF000000u;
            }
            memset(host.row_stale + y0, 1, y1 - y0);
            actual_y0 = y0;
            actual_y1 = y1;
        }
        wl_shm_buffer_end_access(shm);
    } else if (diff_check) {
        /* Hybrid diff path: skip unchanged clean and overlay rows; re-blend only dirty overlay rows. */
        bool overlay_dirty = false;
        for (uint32_t y = y0; y < y1; y++) {
            size_t off = (size_t)y * host.width;
            uint32_t n = y < h ? w : 0;
            const uint32_t *srow = (const uint32_t *)(src + (size_t)y * (size_t)stride);
            bool hit = overflow || row_in_spans(y, spans, nspans);
            if (!hit) {
                if (convert_row_opaque_diff(fb_px + off, srow, n, host.width)) {
                    if (y < actual_y0) actual_y0 = y;
                    actual_y1 = y + 1u;
                    host.row_stale[y] = 1;
                }
            } else {
                uint32_t *tdst = host.top_pixels + off;
                bool changed = convert_row_opaque_diff(tdst, srow, n, host.width);
                if (changed || host.row_stale[y]) {
                    memcpy(fb_px + off, tdst, row_bytes);
                    host.row_stale[y] = 0;
                    struct surface *pop;
                    wl_list_for_each(pop, &host.popups, popup_link) {
                        if (!pop->mapped || !pop->rgba) continue;
                        int32_t ox = 0, oy = 0;
                        surface_abs_pos(pop, &ox, &oy);
                        blend_overlay_rows(fb_px, y, y + 1u, pop->rgba, ox, oy,
                                           pop->width, pop->height, pop->is_opaque);
                    }
                    int32_t cur_w = 0, cur_h = 0, cur_hx = 0, cur_hy = 0;
                    bool cur_opaque = false;
                    const uint32_t *cur_rgba = active_cursor_rgba(&cur_w, &cur_h, &cur_hx, &cur_hy, &cur_opaque);
                    if (cur_rgba) {
                        int32_t cx = (int32_t)host.px - cur_hx;
                        int32_t cy = (int32_t)host.py - cur_hy;
                        blend_overlay_rows(fb_px, y, y + 1u, cur_rgba, cx, cy,
                                           cur_w, cur_h, cur_opaque);
                    }
                    if (y < actual_y0) actual_y0 = y;
                    actual_y1 = y + 1u;
                    overlay_dirty = true;
                }
            }
        }
        wl_shm_buffer_end_access(shm);
        if (overlay_dirty) update_cursor_drawn_state();
    } else {
        /* Hybrid path: direct single-copy conversion for clean rows, backing copy only on overlay rows. */
        for (uint32_t y = y0; y < y1; y++) {
            size_t off = (size_t)y * host.width;
            uint32_t n = y < h ? w : 0;
            bool hit = overflow || row_in_spans(y, spans, nspans);
            if (!hit) {
                uint32_t *dst = fb_px + off;
                if (n) convert_row(dst, (const uint32_t *)(src + (size_t)y * (size_t)stride), n, true);
                for (uint32_t x = n; x < host.width; x++) dst[x] = 0xFF000000u;
                host.row_stale[y] = 1;
            } else {
                uint32_t *tdst = host.top_pixels + off;
                if (n) convert_row(tdst, (const uint32_t *)(src + (size_t)y * (size_t)stride), n, true);
                for (uint32_t x = n; x < host.width; x++) tdst[x] = 0xFF000000u;
                memcpy(fb_px + off, tdst, row_bytes);
                host.row_stale[y] = 0;
            }
        }
        wl_shm_buffer_end_access(shm);

        struct surface *pop;
        wl_list_for_each(pop, &host.popups, popup_link) {
            if (!pop->mapped || !pop->rgba) continue;
            int32_t ox = 0, oy = 0;
            surface_abs_pos(pop, &ox, &oy);
            blend_overlay_rows(fb_px, y0, y1, pop->rgba, ox, oy,
                               pop->width, pop->height, pop->is_opaque);
        }
        int32_t cur_w = 0, cur_h = 0, cur_hx = 0, cur_hy = 0;
        bool cur_opaque = false;
        const uint32_t *cur_rgba = active_cursor_rgba(&cur_w, &cur_h, &cur_hx, &cur_hy, &cur_opaque);
        if (cur_rgba) {
            int32_t cx = (int32_t)host.px - cur_hx;
            int32_t cy = (int32_t)host.py - cur_hy;
            blend_overlay_rows(fb_px, y0, y1, cur_rgba, cx, cy, cur_w, cur_h, cur_opaque);
        }
        update_cursor_drawn_state();
        actual_y0 = y0;
        actual_y1 = y1;
    }

    if (actual_y0 >= actual_y1) {
        /* No pixel actually changed; restore previous even sequence and skip publish/wakeup. */
        atomic_store_explicit(seq, prev_seq, memory_order_release);
        return;
    }
    ilfb_record_damage(host.hdr, odd + 1u, actual_y0, actual_y1);
    atomic_store_explicit(seq, odd + 1u, memory_order_release);
    syscall(SYS_futex, (int *)seq, FUTEX_WAKE, INT_MAX, NULL, NULL, 0);
}

/* ---- wl_surface ---- */

static void set_buffer(struct surface *s, struct wl_resource *buffer) {
    if (s->buffer) wl_list_remove(&s->buffer_destroy.link);
    s->buffer = buffer;
    if (buffer) wl_resource_add_destroy_listener(buffer, &s->buffer_destroy);
}

static void on_buffer_destroy(struct wl_listener *l, void *data) {
    (void)data;
    struct surface *s = wl_container_of(l, s, buffer_destroy);
    set_buffer(s, NULL);
}

static void surface_attach(struct wl_client *c, struct wl_resource *r,
                           struct wl_resource *buffer, int32_t x, int32_t y) {
    (void)c;
    struct surface *s = wl_resource_get_user_data(r);
    if (s->is_cursor && (x != 0 || y != 0)) {
        host.cursor_hx -= x;
        host.cursor_hy -= y;
    }
    set_buffer(s, buffer);
}

/* Scale is 1 and buffers are not transformed, so both damage requests use the same rows. */
static void surface_damage(struct wl_client *c, struct wl_resource *r,
                           int32_t x, int32_t y, int32_t w, int32_t h) {
    (void)c; (void)x; (void)w;
    struct surface *s = wl_resource_get_user_data(r);
    int64_t y0 = y, y1 = (int64_t)y + h;
    if (h <= 0) return;
    if (s->damage_y0 >= s->damage_y1) {
        s->damage_y0 = y0;
        s->damage_y1 = y1;
    } else {
        if (y0 < s->damage_y0) s->damage_y0 = y0;
        if (y1 > s->damage_y1) s->damage_y1 = y1;
    }
}

static void surface_frame(struct wl_client *c, struct wl_resource *r, uint32_t id) {
    struct surface *s = wl_resource_get_user_data(r);
    struct wl_resource *cb = wl_resource_create(c, &wl_callback_interface, 1, id);
    if (!cb) { wl_client_post_no_memory(c); return; }
    wl_resource_set_implementation(cb, NULL, NULL, unlink_resource);
    wl_list_insert(s->frames.prev, wl_resource_get_link(cb));
}

static void send_toplevel_configure(struct surface *s) {
    struct wl_array states;
    wl_array_init(&states);
    uint32_t *st = wl_array_add(&states, 3 * sizeof(uint32_t));
    if (st) {
        st[0] = XDG_TOPLEVEL_STATE_FULLSCREEN;
        st[1] = XDG_TOPLEVEL_STATE_MAXIMIZED;
        st[2] = XDG_TOPLEVEL_STATE_ACTIVATED;
    }
    xdg_toplevel_send_configure(s->toplevel, (int32_t)host.width, (int32_t)host.height, &states);
    xdg_surface_send_configure(s->xdg_surface, wl_display_next_serial(host.display));
    wl_array_release(&states);
    s->configured = 1;
}

static void surface_commit(struct wl_client *c, struct wl_resource *r) {
    (void)c;
    struct surface *s = wl_resource_get_user_data(r);

    if (s->toplevel && !s->configured) {
        send_toplevel_configure(s);
    }

    if (s->buffer) {
        struct wl_shm_buffer *shm = wl_shm_buffer_get(s->buffer);
        if (shm) {
            if (s->is_cursor) {
                int32_t old_y0 = host.drawn_cy0, old_y1 = host.drawn_cy1;
                bool had_old = host.cursor_drawn;
                if (retain_surface_rgba(s, shm)) {
                    s->mapped = true;
                    host.client_set_cursor = true;
                    if (host.cursor_surface == s) {
                        redraw_cursor_band(old_y0, old_y1, had_old);
                    }
                }
            } else if (s->popup) {
                int32_t old_x = 0, old_y = 0, old_h = s->height;
                surface_abs_pos(s, &old_x, &old_y);
                (void)old_x;
                if (retain_surface_rgba(s, shm)) {
                    s->mapped = true;
                    if (!s->in_popup_list) {
                        wl_list_insert(host.popups.prev, &s->popup_link);
                        s->in_popup_list = true;
                    }
                    int32_t ry0 = old_y;
                    int32_t ry1 = old_y + (s->height > old_h ? s->height : old_h);
                    if (ry0 < 0) ry0 = 0;
                    if (ry1 > (int32_t)host.height) ry1 = (int32_t)host.height;
                    if (ry0 < ry1) publish_rect((uint32_t)ry0, (uint32_t)ry1);
                }
            } else if (s->toplevel) {
                int32_t bw = wl_shm_buffer_get_width(shm);
                int32_t bh = wl_shm_buffer_get_height(shm);
                if (bw == (int32_t)host.width && bh == (int32_t)host.height) {
                    host.reconfig_tries = 0;
                } else if (host.reconfig_tries < 8u) {
                    /* Re-request full framebuffer size (e.g. wlroots defaults to 1280x720 on 1280x800). */
                    host.reconfig_tries++;
                    send_toplevel_configure(s);
                }
                bool force_full = (host.shown != s);
                int64_t y0 = s->damage_y0, y1 = s->damage_y1;
                if (force_full || y0 >= y1) { y0 = 0; y1 = (int64_t)host.height; }
                if (y0 < 0) y0 = 0;
                if (y1 > (int64_t)host.height) y1 = (int64_t)host.height;
                if (y0 < y1) copy_toplevel_and_publish(shm, (uint32_t)y0, (uint32_t)y1, force_full);
                host.shown = s;
                s->mapped = true;
                set_focus(s);
            }
        }
        /* Pixels are copied out; let the client reuse the shm buffer immediately. */
        wl_buffer_send_release(s->buffer);
        set_buffer(s, NULL);
    } else if (s->is_cursor && host.cursor_surface == s) {
        int32_t old_y0 = host.drawn_cy0, old_y1 = host.drawn_cy1;
        bool had_old = host.cursor_drawn;
        s->width = s->height = 0;
        s->mapped = false;
        redraw_cursor_band(old_y0, old_y1, had_old);
    }
    s->damage_y0 = s->damage_y1 = 0;

    if (!wl_list_empty(&s->frames)) {
        if (wl_list_empty(&host.frames)) {
            uint64_t now_ns = now_monotonic_ns();
            int delay_ms;
            if (host.vsync_active && now_ns >= host.last_vsync_ns
                    && (now_ns - host.last_vsync_ns) < host.frame_ns * 3ull) {
                /* Android Choreographer vsync drives callbacks; keep timer only as a fallback. */
                delay_ms = host.frame_ms * 2 + 2;
            } else {
                host.vsync_active = false;
                uint64_t next_ns = host.last_frame_ns + host.frame_ns;
                delay_ms = (next_ns > now_ns)
                        ? (int)((next_ns - now_ns + 999999ull) / 1000000ull)
                        : 1;
                if (delay_ms < 1) delay_ms = 1;
                if (delay_ms > host.frame_ms) delay_ms = host.frame_ms;
            }
            wl_event_source_timer_update(host.timer, delay_ms);
        }
        wl_list_insert_list(host.frames.prev, &s->frames);
        wl_list_init(&s->frames);
    }
}

static void noop_region(struct wl_client *c, struct wl_resource *r, struct wl_resource *region) {
    (void)c; (void)r; (void)region;
}
static void noop_int(struct wl_client *c, struct wl_resource *r, int32_t v) {
    (void)c; (void)r; (void)v;
}

static const struct wl_surface_interface surface_impl = {
    .destroy = destroy_resource,
    .attach = surface_attach,
    .damage = surface_damage,
    .frame = surface_frame,
    .set_opaque_region = noop_region,
    .set_input_region = noop_region,
    .commit = surface_commit,
    .set_buffer_transform = noop_int,
    .set_buffer_scale = noop_int,
    .damage_buffer = surface_damage,
};

static void unmap_popup(struct surface *s) {
    if (!s->in_popup_list) return;
    int32_t ox = 0, oy = 0, h = s->height;
    bool was_mapped = s->mapped;
    surface_abs_pos(s, &ox, &oy);
    wl_list_remove(&s->popup_link);
    s->in_popup_list = false;
    s->mapped = false;
    if (was_mapped && h > 0) {
        int32_t y0 = oy < 0 ? 0 : oy;
        int32_t y1 = oy + h > (int32_t)host.height ? (int32_t)host.height : oy + h;
        if (y0 < y1) publish_rect((uint32_t)y0, (uint32_t)y1);
    }
}

static void surface_gone(struct wl_resource *r) {
    struct surface *s = wl_resource_get_user_data(r);
    struct wl_resource *cb, *tmp;
    set_buffer(s, NULL);
    wl_resource_for_each_safe(cb, tmp, &s->frames) wl_resource_destroy(cb);
    if (s->in_popup_list) unmap_popup(s);
    /* Clear parent pointers on any surviving child popups. */
    struct surface *pop;
    wl_list_for_each(pop, &host.popups, popup_link) {
        if (pop->parent == s) pop->parent = NULL;
    }
    if (host.cursor_surface == s) {
        int32_t old_y0 = host.drawn_cy0, old_y1 = host.drawn_cy1;
        bool had_old = host.cursor_drawn;
        host.cursor_surface = NULL;
        redraw_cursor_band(old_y0, old_y1, had_old);
    }
    if (host.shown == s) host.shown = NULL;
    if (host.focus == s) host.focus = NULL;
    if (s->xdg_surface) wl_resource_set_user_data(s->xdg_surface, NULL);
    if (s->toplevel) wl_resource_set_user_data(s->toplevel, NULL);
    if (s->popup) wl_resource_set_user_data(s->popup, NULL);
    if (s->subsurface) wl_resource_set_user_data(s->subsurface, NULL);
    free(s->rgba);
    free(s);
}

/* ---- wl_region, wl_compositor, wl_subcompositor ---- */

static void region_rect(struct wl_client *c, struct wl_resource *r,
                        int32_t x, int32_t y, int32_t w, int32_t h) {
    (void)c; (void)r; (void)x; (void)y; (void)w; (void)h;
}
static const struct wl_region_interface region_impl = {
    .destroy = destroy_resource, .add = region_rect, .subtract = region_rect,
};

static void create_surface(struct wl_client *c, struct wl_resource *r, uint32_t id) {
    struct surface *s = calloc(1, sizeof(*s));
    if (s) s->resource = wl_resource_create(c, &wl_surface_interface, wl_resource_get_version(r), id);
    if (!s || !s->resource) { free(s); wl_client_post_no_memory(c); return; }
    wl_list_init(&s->frames);
    wl_list_init(&s->popup_link);
    s->buffer_destroy.notify = on_buffer_destroy;
    wl_resource_set_implementation(s->resource, &surface_impl, s, surface_gone);
}

static void create_region(struct wl_client *c, struct wl_resource *r, uint32_t id) {
    (void)r;
    struct wl_resource *res = wl_resource_create(c, &wl_region_interface, 1, id);
    if (!res) { wl_client_post_no_memory(c); return; }
    wl_resource_set_implementation(res, &region_impl, NULL, NULL);
}

static const struct wl_compositor_interface compositor_impl = {
    .create_surface = create_surface, .create_region = create_region,
};

static void sub_pos(struct wl_client *c, struct wl_resource *r, int32_t x, int32_t y) {
    (void)c;
    struct surface *s = wl_resource_get_user_data(r);
    if (s) { s->x = x; s->y = y; }
}
static void sub_place(struct wl_client *c, struct wl_resource *r, struct wl_resource *sib) {
    (void)c; (void)r; (void)sib;
}
static void sub_mode(struct wl_client *c, struct wl_resource *r) {
    (void)c; (void)r;
}
static const struct wl_subsurface_interface subsurface_impl = {
    .destroy = destroy_resource, .set_position = sub_pos,
    .place_above = sub_place, .place_below = sub_place,
    .set_sync = sub_mode, .set_desync = sub_mode,
};
static void sub_gone(struct wl_resource *r) {
    struct surface *s = wl_resource_get_user_data(r);
    if (s) s->subsurface = NULL;
}
static void get_subsurface(struct wl_client *c, struct wl_resource *r, uint32_t id,
                           struct wl_resource *surface, struct wl_resource *parent) {
    (void)r;
    struct surface *s = wl_resource_get_user_data(surface);
    struct surface *p = parent ? wl_resource_get_user_data(parent) : NULL;
    struct wl_resource *sr = wl_resource_create(c, &wl_subsurface_interface, 1, id);
    if (!sr) { wl_client_post_no_memory(c); return; }
    wl_resource_set_implementation(sr, &subsurface_impl, s, sub_gone);
    if (s) { s->subsurface = sr; s->parent = p; }
}
static const struct wl_subcompositor_interface subcompositor_impl = {
    .destroy = destroy_resource, .get_subsurface = get_subsurface,
};

/* ---- xdg-shell ---- */

static void pos_destroy(struct wl_resource *r) {
    free(wl_resource_get_user_data(r));
}
static void pos_size(struct wl_client *c, struct wl_resource *r, int32_t w, int32_t h) {
    (void)c;
    struct positioner_data *pd = wl_resource_get_user_data(r);
    if (pd) { pd->width = w; pd->height = h; }
}
static void pos_anchor_rect(struct wl_client *c, struct wl_resource *r,
                            int32_t x, int32_t y, int32_t w, int32_t h) {
    (void)c;
    struct positioner_data *pd = wl_resource_get_user_data(r);
    if (pd) { pd->anchor_x = x; pd->anchor_y = y; pd->anchor_w = w; pd->anchor_h = h; }
}
static void pos_anchor(struct wl_client *c, struct wl_resource *r, uint32_t v) {
    (void)c;
    struct positioner_data *pd = wl_resource_get_user_data(r);
    if (pd) pd->anchor = v;
}
static void pos_gravity(struct wl_client *c, struct wl_resource *r, uint32_t v) {
    (void)c;
    struct positioner_data *pd = wl_resource_get_user_data(r);
    if (pd) pd->gravity = v;
}
static void pos_constraint(struct wl_client *c, struct wl_resource *r, uint32_t v) {
    (void)c;
    struct positioner_data *pd = wl_resource_get_user_data(r);
    if (pd) pd->constraint = v;
}
static void pos_offset(struct wl_client *c, struct wl_resource *r, int32_t x, int32_t y) {
    (void)c;
    struct positioner_data *pd = wl_resource_get_user_data(r);
    if (pd) { pd->offset_x = x; pd->offset_y = y; }
}
static const struct xdg_positioner_interface positioner_impl = {
    .destroy = destroy_resource, .set_size = pos_size, .set_anchor_rect = pos_anchor_rect,
    .set_anchor = pos_anchor, .set_gravity = pos_gravity,
    .set_constraint_adjustment = pos_constraint, .set_offset = pos_offset,
};

static void popup_grab(struct wl_client *c, struct wl_resource *r,
                       struct wl_resource *seat, uint32_t serial) {
    (void)c; (void)r; (void)seat; (void)serial;
}
static const struct xdg_popup_interface popup_impl = {
    .destroy = destroy_resource, .grab = popup_grab,
};

static void popup_gone(struct wl_resource *r) {
    struct surface *s = wl_resource_get_user_data(r);
    if (!s) return;
    unmap_popup(s);
    s->popup = NULL;
    s->parent = NULL;
}

static void top_res(struct wl_client *c, struct wl_resource *r, struct wl_resource *o) {
    noop_region(c, r, o);
}
static void top_str(struct wl_client *c, struct wl_resource *r, const char *s) {
    (void)c; (void)r; (void)s;
}
static void top_menu(struct wl_client *c, struct wl_resource *r, struct wl_resource *seat,
                     uint32_t serial, int32_t x, int32_t y) {
    (void)c; (void)r; (void)seat; (void)serial; (void)x; (void)y;
}
static void top_move(struct wl_client *c, struct wl_resource *r, struct wl_resource *seat,
                     uint32_t serial) {
    popup_grab(c, r, seat, serial);
}
static void top_resize(struct wl_client *c, struct wl_resource *r, struct wl_resource *seat,
                       uint32_t serial, uint32_t edges) {
    (void)c; (void)r; (void)seat; (void)serial; (void)edges;
}
static void top_void(struct wl_client *c, struct wl_resource *r) {
    (void)c; (void)r;
}
static void top_ii(struct wl_client *c, struct wl_resource *r, int32_t a, int32_t b) {
    (void)c; (void)r; (void)a; (void)b;
}
static const struct xdg_toplevel_interface toplevel_impl = {
    .destroy = destroy_resource, .set_parent = top_res, .set_title = top_str,
    .set_app_id = top_str, .show_window_menu = top_menu, .move = top_move,
    .resize = top_resize, .set_max_size = top_ii, .set_min_size = top_ii,
    .set_maximized = top_void, .unset_maximized = top_void, .set_fullscreen = top_res,
    .unset_fullscreen = top_void, .set_minimized = top_void,
};

static void toplevel_gone(struct wl_resource *r) {
    struct surface *s = wl_resource_get_user_data(r);
    if (!s) return;
    s->toplevel = NULL;
    s->configured = 0;
    if (host.shown == s) host.shown = NULL;
    if (host.focus == s) set_focus(NULL);
}

static void get_toplevel(struct wl_client *c, struct wl_resource *r, uint32_t id) {
    struct surface *s = wl_resource_get_user_data(r);
    struct wl_resource *t = wl_resource_create(c, &xdg_toplevel_interface,
                                               wl_resource_get_version(r), id);
    if (!t) { wl_client_post_no_memory(c); return; }
    wl_resource_set_implementation(t, &toplevel_impl, s, toplevel_gone);
    if (s) s->toplevel = t;
}

static void compute_popup_pos(const struct positioner_data *pd, int32_t *ox, int32_t *oy,
                              int32_t *ow, int32_t *oh) {
    int32_t w = pd && pd->width > 0 ? pd->width : 120;
    int32_t h = pd && pd->height > 0 ? pd->height : 80;
    int32_t ax = pd ? pd->anchor_x : 0;
    int32_t ay = pd ? pd->anchor_y : 0;
    int32_t aw = pd ? pd->anchor_w : 0;
    int32_t ah = pd ? pd->anchor_h : 0;
    uint32_t anchor = pd ? pd->anchor : 0;
    uint32_t gravity = pd ? pd->gravity : 0;
    int32_t px = ax + aw / 2;
    int32_t py = ay + ah / 2;

    if (anchor == XDG_POSITIONER_ANCHOR_LEFT || anchor == XDG_POSITIONER_ANCHOR_TOP_LEFT
            || anchor == XDG_POSITIONER_ANCHOR_BOTTOM_LEFT) px = ax;
    else if (anchor == XDG_POSITIONER_ANCHOR_RIGHT || anchor == XDG_POSITIONER_ANCHOR_TOP_RIGHT
            || anchor == XDG_POSITIONER_ANCHOR_BOTTOM_RIGHT) px = ax + aw;

    if (anchor == XDG_POSITIONER_ANCHOR_TOP || anchor == XDG_POSITIONER_ANCHOR_TOP_LEFT
            || anchor == XDG_POSITIONER_ANCHOR_TOP_RIGHT) py = ay;
    else if (anchor == XDG_POSITIONER_ANCHOR_BOTTOM || anchor == XDG_POSITIONER_ANCHOR_BOTTOM_LEFT
            || anchor == XDG_POSITIONER_ANCHOR_BOTTOM_RIGHT) py = ay + ah;

    if (gravity == XDG_POSITIONER_GRAVITY_LEFT || gravity == XDG_POSITIONER_GRAVITY_TOP_LEFT
            || gravity == XDG_POSITIONER_GRAVITY_BOTTOM_LEFT) px -= w;
    else if (gravity == XDG_POSITIONER_GRAVITY_TOP || gravity == XDG_POSITIONER_GRAVITY_BOTTOM
            || gravity == XDG_POSITIONER_GRAVITY_NONE) px -= w / 2;

    if (gravity == XDG_POSITIONER_GRAVITY_TOP || gravity == XDG_POSITIONER_GRAVITY_TOP_LEFT
            || gravity == XDG_POSITIONER_GRAVITY_TOP_RIGHT) py -= h;
    else if (gravity == XDG_POSITIONER_GRAVITY_LEFT || gravity == XDG_POSITIONER_GRAVITY_RIGHT
            || gravity == XDG_POSITIONER_GRAVITY_NONE) py -= h / 2;

    if (pd) { px += pd->offset_x; py += pd->offset_y; }
    *ox = px; *oy = py; *ow = w; *oh = h;
}

static void get_popup(struct wl_client *c, struct wl_resource *r, uint32_t id,
                      struct wl_resource *parent_xdg, struct wl_resource *positioner) {
    struct surface *s = wl_resource_get_user_data(r);
    struct surface *parent = parent_xdg ? wl_resource_get_user_data(parent_xdg) : host.shown;
    struct positioner_data *pd = positioner ? wl_resource_get_user_data(positioner) : NULL;
    struct wl_resource *p = wl_resource_create(c, &xdg_popup_interface,
                                               wl_resource_get_version(r), id);
    if (!p) { wl_client_post_no_memory(c); return; }
    wl_resource_set_implementation(p, &popup_impl, s, popup_gone);
    if (s) {
        int32_t x = 0, y = 0, w = 120, h = 80;
        compute_popup_pos(pd, &x, &y, &w, &h);
        s->popup = p;
        s->parent = parent;
        s->x = x;
        s->y = y;
        int32_t ax = 0, ay = 0;
        surface_abs_pos(s, &ax, &ay);
        if (ax + w > (int32_t)host.width) {
            int32_t d = ax + w - (int32_t)host.width;
            s->x -= d;
            ax -= d;
        }
        if (ay + h > (int32_t)host.height) {
            int32_t d = ay + h - (int32_t)host.height;
            s->y -= d;
            ay -= d;
        }
        if (ax < 0) s->x -= ax;
        if (ay < 0) s->y -= ay;
        xdg_popup_send_configure(p, s->x, s->y, w, h);
        if (s->xdg_surface) {
            xdg_surface_send_configure(s->xdg_surface, wl_display_next_serial(host.display));
            s->configured = 1;
        }
    } else {
        xdg_popup_send_popup_done(p);
    }
}

static void ack_configure(struct wl_client *c, struct wl_resource *r, uint32_t serial) {
    (void)c; (void)r; (void)serial;
}

static void set_window_geometry(struct wl_client *c, struct wl_resource *r,
                                int32_t x, int32_t y, int32_t w, int32_t h) {
    (void)c; (void)r; (void)x; (void)y; (void)w; (void)h;
}

static const struct xdg_surface_interface xdg_surface_impl = {
    .destroy = destroy_resource, .get_toplevel = get_toplevel, .get_popup = get_popup,
    .set_window_geometry = set_window_geometry, .ack_configure = ack_configure,
};

static void xdg_surface_gone(struct wl_resource *r) {
    struct surface *s = wl_resource_get_user_data(r);
    if (s) s->xdg_surface = NULL;
}

static void create_positioner(struct wl_client *c, struct wl_resource *r, uint32_t id) {
    struct positioner_data *pd = calloc(1, sizeof(*pd));
    struct wl_resource *p = wl_resource_create(c, &xdg_positioner_interface,
                                               wl_resource_get_version(r), id);
    if (!pd || !p) { free(pd); wl_client_post_no_memory(c); return; }
    wl_resource_set_implementation(p, &positioner_impl, pd, pos_destroy);
}

static void get_xdg_surface(struct wl_client *c, struct wl_resource *r, uint32_t id,
                            struct wl_resource *surface) {
    struct surface *s = wl_resource_get_user_data(surface);
    struct wl_resource *x = wl_resource_create(c, &xdg_surface_interface,
                                               wl_resource_get_version(r), id);
    if (!x) { wl_client_post_no_memory(c); return; }
    wl_resource_set_implementation(x, &xdg_surface_impl, s, xdg_surface_gone);
    if (s) s->xdg_surface = x;
}

static void wm_pong(struct wl_client *c, struct wl_resource *r, uint32_t serial) {
    (void)c; (void)r; (void)serial;
}

static const struct xdg_wm_base_interface wm_impl = {
    .destroy = destroy_resource, .create_positioner = create_positioner,
    .get_xdg_surface = get_xdg_surface, .pong = wm_pong,
};

/* ---- wl_seat ---- */

#define PAGE_UNICODE 0xFF10u  /* text from Android's soft keyboard, one code point per event */

#define FOR_FOCUSED(r, list) \
    wl_resource_for_each(r, list) \
        if (host.focus && wl_resource_get_client(r) == wl_resource_get_client(host.focus->resource))

static void send_pointer_frame(struct wl_resource *p) {
    if (wl_resource_get_version(p) >= WL_POINTER_FRAME_SINCE_VERSION) wl_pointer_send_frame(p);
}

static void enter_pointer(struct wl_resource *p) {
    wl_pointer_send_enter(p, wl_display_next_serial(host.display), host.focus->resource,
                          wl_fixed_from_double(host.px), wl_fixed_from_double(host.py));
    send_pointer_frame(p);
}

static void send_modifiers(struct wl_resource *k) {
    wl_keyboard_send_modifiers(k, wl_display_next_serial(host.display),
        xkb_state_serialize_mods(host.xkb, XKB_STATE_MODS_DEPRESSED),
        xkb_state_serialize_mods(host.xkb, XKB_STATE_MODS_LATCHED),
        xkb_state_serialize_mods(host.xkb, XKB_STATE_MODS_LOCKED),
        xkb_state_serialize_layout(host.xkb, XKB_STATE_LAYOUT_EFFECTIVE));
}

static void enter_keyboard(struct wl_resource *k) {
    struct wl_array keys;
    wl_array_init(&keys);
    wl_keyboard_send_enter(k, wl_display_next_serial(host.display), host.focus->resource, &keys);
    send_modifiers(k);
    wl_array_release(&keys);
}

static void set_focus(struct surface *s) {
    struct wl_resource *r;
    if (host.focus == s) return;
    FOR_FOCUSED(r, &host.pointers) {
        wl_pointer_send_leave(r, wl_display_next_serial(host.display), host.focus->resource);
        send_pointer_frame(r);
    }
    FOR_FOCUSED(r, &host.keyboards)
        wl_keyboard_send_leave(r, wl_display_next_serial(host.display), host.focus->resource);
    host.focus = s;
    FOR_FOCUSED(r, &host.pointers) enter_pointer(r);
    FOR_FOCUSED(r, &host.keyboards) enter_keyboard(r);
}

static bool move_to(double x, double y, bool defer_redraw) {
    struct wl_resource *r;
    double nx = x < 0 ? 0 : x > host.width - 1 ? host.width - 1 : x;
    double ny = y < 0 ? 0 : y > host.height - 1 ? host.height - 1 : y;
    bool moved = (nx != host.px || ny != host.py);
    int32_t old_y0 = host.drawn_cy0, old_y1 = host.drawn_cy1;
    bool had_old = host.cursor_drawn;
    host.px = nx;
    host.py = ny;
    if (moved) {
        FOR_FOCUSED(r, &host.pointers) {
            wl_pointer_send_motion(r, now_ms(), wl_fixed_from_double(host.px),
                                   wl_fixed_from_double(host.py));
            send_pointer_frame(r);
        }
        int32_t cur_w = 0, cur_h = 0, cur_hx = 0, cur_hy = 0;
        bool cur_opaque = false;
        if (!defer_redraw && active_cursor_rgba(&cur_w, &cur_h, &cur_hx, &cur_hy, &cur_opaque)) {
            redraw_cursor_band(old_y0, old_y1, had_old);
        }
    }
    return moved;
}

/* ILIN bits: 0 left, 1 right, 2 middle. */
static void set_buttons(uint32_t mask) {
    static const uint32_t code[3] = { BTN_LEFT, BTN_RIGHT, BTN_MIDDLE };
    struct wl_resource *r;
    for (int i = 0; i < 3; i++) {
        uint32_t bit = 1u << i;
        if (!((mask ^ host.buttons) & bit)) continue;
        FOR_FOCUSED(r, &host.pointers) {
            wl_pointer_send_button(r, wl_display_next_serial(host.display), now_ms(), code[i],
                                   (mask & bit) ? WL_POINTER_BUTTON_STATE_PRESSED
                                                : WL_POINTER_BUTTON_STATE_RELEASED);
            send_pointer_frame(r);
        }
    }
    host.buttons = mask;
}

static int on_axis_stop(void *data) {
    (void)data;
    struct wl_resource *r;
    uint32_t t = now_ms();
    if (!host.scrolling_y && !host.scrolling_x) return 0;
    FOR_FOCUSED(r, &host.pointers) {
        if (wl_resource_get_version(r) >= WL_POINTER_AXIS_STOP_SINCE_VERSION) {
            if (host.scrolling_y)
                wl_pointer_send_axis_stop(r, t, WL_POINTER_AXIS_VERTICAL_SCROLL);
            if (host.scrolling_x)
                wl_pointer_send_axis_stop(r, t, WL_POINTER_AXIS_HORIZONTAL_SCROLL);
            send_pointer_frame(r);
        }
    }
    host.scrolling_y = false;
    host.scrolling_x = false;
    return 0;
}

/* wx/wy are continuous wheel units (matching LinuxTouchGestures.SCROLL_STEP_DP = 26f);
 * up and right are positive. Emits continuous pixel-level Wayland axis events. */
static void scroll(float wx, float wy) {
    struct wl_resource *r;
    if (wx == 0.0f && wy == 0.0f) return;
    uint32_t t = now_ms();
    FOR_FOCUSED(r, &host.pointers) {
        if (wl_resource_get_version(r) >= WL_POINTER_AXIS_SOURCE_SINCE_VERSION)
            wl_pointer_send_axis_source(r, WL_POINTER_AXIS_SOURCE_CONTINUOUS);
        if (wy != 0.0f)
            wl_pointer_send_axis(r, t, WL_POINTER_AXIS_VERTICAL_SCROLL,
                                 wl_fixed_from_double((double)(-wy * 26.0f)));
        if (wx != 0.0f)
            wl_pointer_send_axis(r, t, WL_POINTER_AXIS_HORIZONTAL_SCROLL,
                                 wl_fixed_from_double((double)(wx * 26.0f)));
        send_pointer_frame(r);
    }
    if (wy != 0.0f) host.scrolling_y = true;
    if (wx != 0.0f) host.scrolling_x = true;
    if (host.axis_stop_timer) wl_event_source_timer_update(host.axis_stop_timer, 120);
}

static void send_key(uint32_t evdev, int down) {
    struct wl_resource *r;
    xkb_state_update_key(host.xkb, evdev + 8, down ? XKB_KEY_DOWN : XKB_KEY_UP);
    FOR_FOCUSED(r, &host.keyboards) {
        wl_keyboard_send_key(r, wl_display_next_serial(host.display), now_ms(), evdev,
                             down ? WL_KEYBOARD_KEY_STATE_PRESSED
                                  : WL_KEYBOARD_KEY_STATE_RELEASED);
        send_modifiers(r);
    }
}

/* USB HID usage (page 0x07) to evdev key code. */
static uint32_t hid_to_evdev(uint32_t page, uint32_t usage) {
    static const uint8_t main_keys[] = {          /* from usage 0x04 */
        KEY_A, KEY_B, KEY_C, KEY_D, KEY_E, KEY_F, KEY_G, KEY_H, KEY_I, KEY_J, KEY_K, KEY_L,
        KEY_M, KEY_N, KEY_O, KEY_P, KEY_Q, KEY_R, KEY_S, KEY_T, KEY_U, KEY_V, KEY_W, KEY_X,
        KEY_Y, KEY_Z, KEY_1, KEY_2, KEY_3, KEY_4, KEY_5, KEY_6, KEY_7, KEY_8, KEY_9, KEY_0,
        KEY_ENTER, KEY_ESC, KEY_BACKSPACE, KEY_TAB, KEY_SPACE, KEY_MINUS, KEY_EQUAL,
        KEY_LEFTBRACE, KEY_RIGHTBRACE, KEY_BACKSLASH, KEY_BACKSLASH, KEY_SEMICOLON,
        KEY_APOSTROPHE, KEY_GRAVE, KEY_COMMA, KEY_DOT, KEY_SLASH, KEY_CAPSLOCK,
        KEY_F1, KEY_F2, KEY_F3, KEY_F4, KEY_F5, KEY_F6, KEY_F7, KEY_F8, KEY_F9, KEY_F10,
        KEY_F11, KEY_F12, KEY_SYSRQ, KEY_SCROLLLOCK, KEY_PAUSE, KEY_INSERT, KEY_HOME,
        KEY_PAGEUP, KEY_DELETE, KEY_END, KEY_PAGEDOWN, KEY_RIGHT, KEY_LEFT, KEY_DOWN, KEY_UP,
    };
    static const uint8_t mod_keys[] = {           /* from usage 0xE0 */
        KEY_LEFTCTRL, KEY_LEFTSHIFT, KEY_LEFTALT, KEY_LEFTMETA,
        KEY_RIGHTCTRL, KEY_RIGHTSHIFT, KEY_RIGHTALT, KEY_RIGHTMETA,
    };
    if (page == 0x0C) return usage == 0x40 ? KEY_LEFTMETA : 0;
    if (page != 0x07) return 0;
    if (usage >= 0x04 && usage - 0x04 < sizeof(main_keys)) return main_keys[usage - 0x04];
    if (usage >= 0xE0 && usage - 0xE0 < sizeof(mod_keys)) return mod_keys[usage - 0xE0];
    return 0;
}

static void send_unicode(uint32_t cp, int down) {
    xkb_keysym_t want = cp == '\n' ? XKB_KEY_Return : xkb_utf32_to_keysym(cp);
    for (xkb_keycode_t kc = xkb_keymap_min_keycode(host.keymap);
         kc <= xkb_keymap_max_keycode(host.keymap); kc++) {
        for (xkb_level_index_t level = 0; level < 2; level++) {
            const xkb_keysym_t *syms;
            if (xkb_keymap_key_get_syms_by_level(host.keymap, kc, 0, level, &syms) != 1 ||
                syms[0] != want) continue;
            if (level && down) send_key(KEY_LEFTSHIFT, 1);
            send_key(kc - 8, down);
            if (level && !down) send_key(KEY_LEFTSHIFT, 0);
            return;
        }
    }
    if (down) fprintf(stderr, "rootspace-wlhost: cannot type U+%04X yet\n", cp);
}

static void flush_frame_callbacks(uint64_t ts_ns) {
    struct wl_resource *cb, *tmp;
    host.last_frame_ns = ts_ns;
    uint32_t ms = (uint32_t)(ts_ns / 1000000ull);
    wl_resource_for_each_safe(cb, tmp, &host.frames) {
        wl_callback_send_done(cb, ms);
        wl_resource_destroy(cb);
    }
    if (host.timer) wl_event_source_timer_update(host.timer, 0);
}

static bool handle_input(const struct IlInputEvent *ev, bool defer_redraw) {
    if (ev->magic != ILIN_MAGIC) return false;
    bool moved = false;
    if (ev->type == ILIN_VSYNC) {
        uint64_t vs_ns = ((uint64_t)ev->b << 32) | (uint64_t)ev->a;
        uint64_t now_ns = now_monotonic_ns();
        if (vs_ns == 0 || (now_ns > vs_ns && now_ns - vs_ns > 100000000ull)
                || (vs_ns > now_ns && vs_ns - now_ns > 100000000ull)) {
            vs_ns = now_ns;
        }
        if (ev->c >= 4166666u && ev->c <= 100000000u) { /* 10..240 Hz */
            host.frame_ns = (uint64_t)ev->c;
            host.frame_ms = (int)(host.frame_ns / 1000000ull);
            if (host.frame_ms < 1) host.frame_ms = 1;
        }
        host.last_vsync_ns = vs_ns;
        host.vsync_active = true;
        if (!wl_list_empty(&host.frames)) flush_frame_callbacks(vs_ns);
        return false;
    }
    if (ev->type == ILIN_TOUCH) {
        int32_t id = (int32_t)ev->a;
        double tx = (double)ev->x * host.width;
        double ty = (double)ev->y * host.height;
        struct wl_resource *r;
        bool sent_touch = false;
        if (host.focus && !wl_list_empty(&host.touches)) {
            FOR_FOCUSED(r, &host.touches) {
                if (ev->b == 0u) {
                    wl_touch_send_down(r, wl_display_next_serial(host.display), now_ms(),
                                       host.focus->resource, id,
                                       wl_fixed_from_double(tx), wl_fixed_from_double(ty));
                } else if (ev->b == 1u) {
                    wl_touch_send_motion(r, now_ms(), id,
                                         wl_fixed_from_double(tx), wl_fixed_from_double(ty));
                } else if (ev->b == 2u) {
                    wl_touch_send_up(r, wl_display_next_serial(host.display), now_ms(), id);
                } else {
                    wl_touch_send_cancel(r);
                }
                wl_touch_send_frame(r);
                sent_touch = true;
            }
        }
        /* Keep pointer fallback for clients that only listen to wl_pointer (e.g. Xwayland). */
        if (!sent_touch && ev->a == 0) {
            moved = move_to(tx, ty, defer_redraw);
            if (ev->b == 0 && !host.touching) {
                host.touching = 1;
                set_buttons(host.buttons | 1u);
            } else if ((ev->b == 2 || ev->b == 3) && host.touching) {
                host.touching = 0;
                set_buttons(host.buttons & ~1u);
            }
        }
    } else if (ev->type == ILIN_POINTER) {
        if (ev->b & 1u) moved = move_to(ev->x * host.width, ev->y * host.height, defer_redraw);
        else moved = move_to(host.px + ev->x, host.py + ev->y, defer_redraw);
        set_buttons(ev->a);
    } else if (ev->type == ILIN_MOUSE) {
        if (ev->x != 0.0f || ev->y != 0.0f)
            moved = move_to(host.px + ev->x, host.py + ev->y, defer_redraw);
        set_buttons(ev->a);
        scroll(ev->wx, ev->wy);
    } else if (ev->type == ILIN_WHEEL) {
        scroll(ev->wx, ev->wy);
    } else if (ev->type == ILIN_KEY) {
        if (ev->a == PAGE_UNICODE) {
            send_unicode(ev->b, ev->c != 0);
        } else {
            uint32_t code = hid_to_evdev(ev->a, ev->b);
            if (code) send_key(code, ev->c != 0);
        }
    }
    return moved;
}

static void drop_input(void) {
    if (host.input_source) wl_event_source_remove(host.input_source);
    if (host.input_fd >= 0) close(host.input_fd);
    host.input_source = NULL;
    host.input_fd = -1;
    host.input_got = 0;
    host.vsync_active = false;
    wl_event_source_timer_update(host.retry, 250);
}

static int on_input(int fd, uint32_t mask, void *data) {
    (void)data;
    if (mask & WL_EVENT_READABLE) {
        uint8_t chunk[sizeof(struct IlInputEvent) * 64];
        bool cursor_moved = false;
        int32_t old_cy0 = host.drawn_cy0, old_cy1 = host.drawn_cy1;
        bool had_old = host.cursor_drawn;
        float pending_wx = 0.0f, pending_wy = 0.0f;
        bool have_ptr = false;
        struct IlInputEvent pending_ptr;
        bool drop = false;

        for (;;) {
            size_t avail = sizeof(chunk) - host.input_got;
            if (host.input_got) memcpy(chunk, host.input_buf, host.input_got);
            ssize_t n = recv(fd, chunk + host.input_got, avail, MSG_DONTWAIT);
            if (n < 0) {
                if (errno == EINTR) continue;
                if (errno == EAGAIN || errno == EWOULDBLOCK) break;
                drop = true;
                break;
            }
            if (n == 0) {
                drop = true;
                break;
            }
            size_t total = host.input_got + (size_t)n;
            size_t off = 0;
            while (off + sizeof(struct IlInputEvent) <= total) {
                struct IlInputEvent ev;
                memcpy(&ev, chunk + off, sizeof(ev));
                off += sizeof(ev);
                if (ev.magic == ILIN_MAGIC && ev.type == ILIN_WHEEL) {
                    if (have_ptr) {
                        if (handle_input(&pending_ptr, true)) cursor_moved = true;
                        have_ptr = false;
                    }
                    pending_wx += ev.wx;
                    pending_wy += ev.wy;
                    continue;
                }
                if (ev.magic == ILIN_MAGIC && ev.type == ILIN_POINTER) {
                    if (pending_wx != 0.0f || pending_wy != 0.0f) {
                        scroll(pending_wx, pending_wy);
                        pending_wx = 0.0f;
                        pending_wy = 0.0f;
                    }
                    if (have_ptr && pending_ptr.a == ev.a && (pending_ptr.b & 1u) == (ev.b & 1u)) {
                        if (ev.b & 1u) {
                            pending_ptr.x = ev.x;
                            pending_ptr.y = ev.y;
                        } else {
                            pending_ptr.x += ev.x;
                            pending_ptr.y += ev.y;
                        }
                        continue;
                    }
                    if (have_ptr) {
                        if (handle_input(&pending_ptr, true)) cursor_moved = true;
                    }
                    pending_ptr = ev;
                    have_ptr = true;
                    continue;
                }
                if (have_ptr) {
                    if (handle_input(&pending_ptr, true)) cursor_moved = true;
                    have_ptr = false;
                }
                if (pending_wx != 0.0f || pending_wy != 0.0f) {
                    scroll(pending_wx, pending_wy);
                    pending_wx = 0.0f;
                    pending_wy = 0.0f;
                }
                if (handle_input(&ev, true)) cursor_moved = true;
            }
            host.input_got = total - off;
            if (host.input_got) memcpy(host.input_buf, chunk + off, host.input_got);
            if ((size_t)n < avail) break;
        }

        if (have_ptr) {
            if (handle_input(&pending_ptr, true)) cursor_moved = true;
        }
        if (pending_wx != 0.0f || pending_wy != 0.0f) {
            scroll(pending_wx, pending_wy);
        }
        int32_t cur_w = 0, cur_h = 0, cur_hx = 0, cur_hy = 0;
        bool cur_opaque = false;
        if (cursor_moved && active_cursor_rgba(&cur_w, &cur_h, &cur_hx, &cur_hy, &cur_opaque)) {
            redraw_cursor_band(old_cy0, old_cy1, had_old);
        }
        if (drop) drop_input();
    } else if (mask & (WL_EVENT_HANGUP | WL_EVENT_ERROR)) {
        drop_input();
    }
    return 0;
}

static int connect_input(void *data) {
    (void)data;
    struct sockaddr_un addr = { .sun_family = AF_UNIX };
    strncpy(addr.sun_path, host.input_path, sizeof(addr.sun_path) - 1);
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0 || connect(fd, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
        if (fd >= 0) close(fd);
        wl_event_source_timer_update(host.retry, 250);
        return 0;
    }
    host.input_fd = fd;
    host.input_source = wl_event_loop_add_fd(wl_display_get_event_loop(host.display), fd,
                                             WL_EVENT_READABLE, on_input, NULL);
    return 0;
}

static void set_cursor(struct wl_client *c, struct wl_resource *r, uint32_t serial,
                       struct wl_resource *surface_res, int32_t hotspot_x, int32_t hotspot_y) {
    (void)c; (void)r; (void)serial;
    int32_t old_y0 = host.drawn_cy0, old_y1 = host.drawn_cy1;
    bool had_old = host.cursor_drawn;
    if (!surface_res) {
        host.cursor_surface = NULL;
        host.cursor_hx = host.cursor_hy = 0;
        redraw_cursor_band(old_y0, old_y1, had_old);
        return;
    }
    struct surface *s = wl_resource_get_user_data(surface_res);
    if (!s) return;
    s->is_cursor = true;
    host.cursor_surface = s;
    host.cursor_hx = hotspot_x;
    host.cursor_hy = hotspot_y;
    redraw_cursor_band(old_y0, old_y1, had_old);
}

static const struct wl_pointer_interface pointer_impl = {
    .set_cursor = set_cursor, .release = destroy_resource,
};
static const struct wl_keyboard_interface keyboard_impl = { .release = destroy_resource };
static const struct wl_touch_interface touch_impl = { .release = destroy_resource };

static struct wl_resource *seat_child(struct wl_client *c, struct wl_resource *seat,
                                      const struct wl_interface *iface, const void *impl,
                                      struct wl_list *list, uint32_t id) {
    struct wl_resource *r = wl_resource_create(c, iface, wl_resource_get_version(seat), id);
    if (!r) { wl_client_post_no_memory(c); return NULL; }
    wl_resource_set_implementation(r, impl, NULL, list ? unlink_resource : NULL);
    if (list) wl_list_insert(list, wl_resource_get_link(r));
    return r;
}

static void get_pointer(struct wl_client *c, struct wl_resource *seat, uint32_t id) {
    struct wl_resource *p = seat_child(c, seat, &wl_pointer_interface, &pointer_impl,
                                       &host.pointers, id);
    if (p && host.focus && wl_resource_get_client(host.focus->resource) == c) enter_pointer(p);
}

static void get_keyboard(struct wl_client *c, struct wl_resource *seat, uint32_t id) {
    struct wl_resource *k = seat_child(c, seat, &wl_keyboard_interface, &keyboard_impl,
                                       &host.keyboards, id);
    if (!k) return;
    wl_keyboard_send_keymap(k, WL_KEYBOARD_KEYMAP_FORMAT_XKB_V1, host.keymap_fd,
                            host.keymap_size);
    if (wl_resource_get_version(k) >= WL_KEYBOARD_REPEAT_INFO_SINCE_VERSION)
        wl_keyboard_send_repeat_info(k, 25, 600);
    if (host.focus && wl_resource_get_client(host.focus->resource) == c) enter_keyboard(k);
}

static void get_touch(struct wl_client *c, struct wl_resource *seat, uint32_t id) {
    seat_child(c, seat, &wl_touch_interface, &touch_impl, &host.touches, id);
}

static const struct wl_seat_interface seat_impl = {
    .get_pointer = get_pointer, .get_keyboard = get_keyboard, .get_touch = get_touch,
    .release = destroy_resource,
};

static void bind_seat(struct wl_client *c, void *d, uint32_t version, uint32_t id) {
    (void)d;
    struct wl_resource *r = wl_resource_create(c, &wl_seat_interface, (int)version, id);
    if (!r) { wl_client_post_no_memory(c); return; }
    wl_resource_set_implementation(r, &seat_impl, NULL, NULL);
    wl_seat_send_capabilities(r, WL_SEAT_CAPABILITY_POINTER
                               | WL_SEAT_CAPABILITY_KEYBOARD
                               | WL_SEAT_CAPABILITY_TOUCH);
    if (version >= WL_SEAT_NAME_SINCE_VERSION) wl_seat_send_name(r, "rootspace");
}

static int init_keymap(void) {
    struct xkb_context *ctx = xkb_context_new(XKB_CONTEXT_NO_FLAGS);
    struct xkb_rule_names names = { .layout = "us" };
    if (ctx) {
        host.keymap = xkb_keymap_new_from_names(ctx, &names, XKB_KEYMAP_COMPILE_NO_FLAGS);
        xkb_context_unref(ctx);
    }
    if (!host.keymap) return -1;
    host.xkb = xkb_state_new(host.keymap);
    char *text = xkb_keymap_get_as_string(host.keymap, XKB_KEYMAP_FORMAT_TEXT_V1);
    if (!host.xkb || !text) return -1;
    host.keymap_size = (uint32_t)strlen(text) + 1;
    host.keymap_fd = memfd_create("keymap", MFD_CLOEXEC);
    int ok = host.keymap_fd >= 0 &&
             write(host.keymap_fd, text, host.keymap_size) == (ssize_t)host.keymap_size;
    free(text);
    return ok ? 0 : -1;
}

/* ---- globals ---- */

static const struct wl_output_interface output_impl = { .release = destroy_resource };

static void bind_compositor(struct wl_client *c, void *d, uint32_t version, uint32_t id) {
    (void)d;
    struct wl_resource *r = wl_resource_create(c, &wl_compositor_interface, (int)version, id);
    if (!r) { wl_client_post_no_memory(c); return; }
    wl_resource_set_implementation(r, &compositor_impl, NULL, NULL);
}

static void bind_subcompositor(struct wl_client *c, void *d, uint32_t version, uint32_t id) {
    (void)d;
    struct wl_resource *r = wl_resource_create(c, &wl_subcompositor_interface, (int)version, id);
    if (!r) { wl_client_post_no_memory(c); return; }
    wl_resource_set_implementation(r, &subcompositor_impl, NULL, NULL);
}

static void bind_wm(struct wl_client *c, void *d, uint32_t version, uint32_t id) {
    (void)d;
    struct wl_resource *r = wl_resource_create(c, &xdg_wm_base_interface, (int)version, id);
    if (!r) { wl_client_post_no_memory(c); return; }
    wl_resource_set_implementation(r, &wm_impl, NULL, NULL);
}

static void bind_output(struct wl_client *c, void *d, uint32_t version, uint32_t id) {
    (void)d;
    struct wl_resource *r = wl_resource_create(c, &wl_output_interface, (int)version, id);
    if (!r) { wl_client_post_no_memory(c); return; }
    wl_resource_set_implementation(r, &output_impl, NULL, NULL);
    wl_output_send_geometry(r, 0, 0, 0, 0, WL_OUTPUT_SUBPIXEL_UNKNOWN, "Rootspace", "Android",
                            WL_OUTPUT_TRANSFORM_NORMAL);
    wl_output_send_mode(r, WL_OUTPUT_MODE_CURRENT | WL_OUTPUT_MODE_PREFERRED,
                        (int32_t)host.width, (int32_t)host.height,
                        (int32_t)(host.refresh_hz * 1000u));
    if (version >= 2) {
        wl_output_send_scale(r, 1);
        wl_output_send_done(r);
    }
}

static int on_frame_timer(void *data) {
    (void)data;
    host.vsync_active = false;
    flush_frame_callbacks(now_monotonic_ns());
    return 0;
}

static int map_fb(const char *path) {
    struct stat st;
    int fd = open(path, O_RDWR | O_CLOEXEC);
    if (fd < 0 || fstat(fd, &st) != 0 || st.st_size < (off_t)ILFB_HEADER_SIZE) {
        fprintf(stderr, "rootspace-wlhost: cannot open %s\n", path);
        return -1;
    }
    uint8_t *m = mmap(NULL, (size_t)st.st_size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    close(fd);
    if (m == MAP_FAILED) { perror("rootspace-wlhost: mmap"); return -1; }
    struct IlfbHeader *hdr = (struct IlfbHeader *)m;
    if (hdr->magic != ILFB_MAGIC || !hdr->width || !hdr->height ||
        hdr->width > ILFB_MAX_WIDTH || hdr->height > ILFB_MAX_HEIGHT ||
        (size_t)st.st_size < ILFB_HEADER_SIZE + (size_t)hdr->width * hdr->height * 4) {
        fprintf(stderr, "rootspace-wlhost: %s is not a Rootspace framebuffer\n", path);
        return -1;
    }
    host.hdr = hdr;
    host.pixels = m + ILFB_HEADER_SIZE;
    host.width = hdr->width;
    host.height = hdr->height;
    host.top_pixels = calloc((size_t)host.width * (size_t)host.height, 4u);
    host.row_stale = calloc((size_t)host.height, 1u);
    if (!host.top_pixels || !host.row_stale) {
        free(host.top_pixels);
        free(host.row_stale);
        host.top_pixels = NULL;
        host.row_stale = NULL;
        fprintf(stderr, "rootspace-wlhost: out of memory allocating backing buffer\n");
        return -1;
    }
    /* Seed backing copy with current fb contents (dark slate background). */
    memcpy(host.top_pixels, host.pixels, (size_t)host.width * (size_t)host.height * 4u);
    return 0;
}

static int on_signal(int sig, void *data) {
    (void)sig; (void)data;
    wl_display_terminate(host.display);
    return 0;
}

int main(int argc, char **argv) {
    host.input_path = "/run/rootspace/input.sock";
    host.input_fd = -1;
    const char *fb = "/run/rootspace/fb0.raw", *name = "wayland-rootspace";
    int fps = 60;
    for (int i = 1; i + 1 < argc; i += 2) {
        if (!strcmp(argv[i], "--fb")) fb = argv[i + 1];
        else if (!strcmp(argv[i], "--socket")) name = argv[i + 1];
        else if (!strcmp(argv[i], "--input-socket")) host.input_path = argv[i + 1];
        else if (!strcmp(argv[i], "--fps")) fps = atoi(argv[i + 1]);
    }
    host.refresh_hz = (uint32_t)(fps >= 10 && fps <= 240 ? fps : 60);
    host.frame_ns = 1000000000ull / host.refresh_hz;
    host.frame_ms = (int)(host.frame_ns / 1000000ull);
    if (host.frame_ms < 1) host.frame_ms = 1;
    host.last_frame_ns = now_monotonic_ns();
    host.px = 0;
    host.py = 0;

    if (map_fb(fb) != 0) return 1;
    init_fallback_cursor();
    host.px = (double)host.width * 0.5;
    host.py = (double)host.height * 0.5;

#if defined(__linux__)
    /* Keep the Wayland compositor on big/fast cores when running on big.LITTLE / DynamIQ SoCs. */
    {
        long ncpu = sysconf(_SC_NPROCESSORS_ONLN);
        if (ncpu > 2 && ncpu <= CPU_SETSIZE) {
            unsigned long freq[128] = {0};
            unsigned long min_f = 0;
            long count = ncpu < 128 ? ncpu : 128;
            for (long c = 0; c < count; ++c) {
                char path[96];
                snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%ld/cpufreq/cpuinfo_max_freq", c);
                FILE *fp = fopen(path, "r");
                if (!fp) continue;
                unsigned long f = 0;
                if (fscanf(fp, "%lu", &f) == 1 && f > 0) {
                    freq[c] = f;
                    if (!min_f || f < min_f) min_f = f;
                }
                fclose(fp);
            }
            if (min_f > 0) {
                cpu_set_t set;
                CPU_ZERO(&set);
                int fast = 0;
                for (long c = 0; c < count; ++c) {
                    if (freq[c] > min_f) {
                        CPU_SET((int)c, &set);
                        fast++;
                    }
                }
                if (fast >= 2 && sched_setaffinity(0, sizeof(set), &set) == 0) {
                    fprintf(stderr, "rootspace-wlhost: pinned to %d fast CPU cores\n", fast);
                }
            }
        }
    }
#endif

    wl_list_init(&host.frames);
    wl_list_init(&host.popups);
    wl_list_init(&host.pointers);
    wl_list_init(&host.keyboards);
    wl_list_init(&host.touches);
    if (init_keymap() != 0) {
        fprintf(stderr, "rootspace-wlhost: cannot build the keymap (is xkeyboard-config installed?)\n");
        free(host.top_pixels);
        free(host.row_stale);
        return 1;
    }
    host.display = wl_display_create();
    if (!host.display || wl_display_add_socket(host.display, name) != 0) {
        fprintf(stderr, "rootspace-wlhost: cannot listen on %s (is XDG_RUNTIME_DIR set?)\n", name);
        free(host.top_pixels);
        free(host.row_stale);
        return 1;
    }
    /* Allow non-root desktop user account to connect to the socket. */
    const char *xdg = getenv("XDG_RUNTIME_DIR");
    if (xdg && xdg[0] != '\0') {
        char spath[512];
        int sn = snprintf(spath, sizeof(spath), "%s/%s", xdg, name);
        if (sn > 0 && (size_t)sn < sizeof(spath)) chmod(spath, 0666);
    }

    struct wl_event_loop *loop = wl_display_get_event_loop(host.display);
    host.timer = wl_event_loop_add_timer(loop, on_frame_timer, NULL);
    host.axis_stop_timer = wl_event_loop_add_timer(loop, on_axis_stop, NULL);
    wl_event_loop_add_signal(loop, SIGINT, on_signal, NULL);
    wl_event_loop_add_signal(loop, SIGTERM, on_signal, NULL);

    host.retry = wl_event_loop_add_timer(loop, connect_input, NULL);
    connect_input(NULL);

    wl_display_init_shm(host.display);
    wl_global_create(host.display, &wl_seat_interface, 5, NULL, bind_seat);
    wl_global_create(host.display, &wl_compositor_interface, 4, NULL, bind_compositor);
    wl_global_create(host.display, &wl_subcompositor_interface, 1, NULL, bind_subcompositor);
    wl_global_create(host.display, &wl_output_interface, 3, NULL, bind_output);
    wl_global_create(host.display, &xdg_wm_base_interface, 2, NULL, bind_wm);

    host.hdr->flags = 2u | 4u;
    fprintf(stderr, "rootspace-wlhost: %ux%u@%uHz on %s (NEON+hybrid-zero-copy+cursor+popups+touch+smooth-scroll)\n",
            host.width, host.height, host.refresh_hz, name);
    wl_display_run(host.display);
    wl_display_destroy_clients(host.display);
    wl_display_destroy(host.display);
    free(host.top_pixels);
    free(host.row_stale);
    return 0;
}
