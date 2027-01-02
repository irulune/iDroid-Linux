// SPDX-License-Identifier: GPL-3.0-or-later

/*
 * Shared framebuffer and input wire protocol between Android's liblinuxdisplay.so
 * and the guest-side rootspace-linux-bridge running inside an Arch Linux ARM rootfs.
 *
 * The host binds <home>/run into the guest at /run/rootspace, exposing:
 *   - /run/rootspace/fb0.raw     mmap'd RGBA8888 framebuffer with IlfbHeader
 *   - /run/rootspace/input.sock  Unix stream socket carrying fixed-size IlInputEvent records
 */
#pragma once

#include <stdint.h>

#define ILFB_MAGIC 0x42464C49u /* 'ILFB' little-endian */
#define ILFB_VERSION 2u
#define ILFB_MAX_WIDTH 4096u
#define ILFB_MAX_HEIGHT 4096u
#define ILFB_DAMAGE_RING 16u
#define ILFB_HEADER_SIZE 256u

struct IlfbDamage {
    uint32_t seq;        /* even sequence number of this publish */
    uint16_t y0;         /* first modified row (inclusive) */
    uint16_t y1;         /* last modified row (exclusive) */
};

struct IlfbHeader {
    uint32_t magic;      /* ILFB_MAGIC */
    uint32_t version;    /* ILFB_VERSION */
    uint32_t width;      /* pixels */
    uint32_t height;     /* pixels */
    uint32_t stride;     /* bytes per row (width * 4) */
    uint32_t seq;        /* even = complete frame, odd = write in progress */
    uint32_t format;     /* 0 = RGBA8888 */
    uint32_t flags;      /* bit 0 = console, bit 1 = X11/Wayland, bit 2 = wants ILIN_VSYNC */
    uint32_t dirty_y0;   /* first modified row (inclusive) */
    uint32_t dirty_y1;   /* last modified row (exclusive; 0 = full frame) */
    uint32_t damage_idx; /* monotonic index of next damage ring slot (v2+) */
    uint32_t damage_pad;
    struct IlfbDamage damage[ILFB_DAMAGE_RING]; /* recent published row spans (v2+) */
    uint32_t vsync_seq;  /* incremented on each Android Choreographer vsync tick (v2+) */
    uint32_t vsync_pad;
    uint64_t vsync_ns;   /* CLOCK_MONOTONIC timestamp of last Android vsync (v2+) */
    uint64_t vsync_period_ns; /* active display refresh period in ns (v2+) */
    uint8_t reserved[56];
};

_Static_assert(sizeof(struct IlfbHeader) == ILFB_HEADER_SIZE, "IlfbHeader must be 256 bytes");

/* Record dirty row span for even_seq inside the producer's odd-seq critical section. */
static inline void ilfb_record_damage(struct IlfbHeader *hdr, uint32_t even_seq,
                                      uint32_t y0, uint32_t y1) {
    hdr->dirty_y0 = y0;
    hdr->dirty_y1 = y1;
    uint32_t slot = hdr->damage_idx % ILFB_DAMAGE_RING;
    hdr->damage[slot].seq = even_seq;
    hdr->damage[slot].y0 = (uint16_t)(y0 > 65535u ? 65535u : y0);
    hdr->damage[slot].y1 = (uint16_t)(y1 > 65535u ? 65535u : y1);
    hdr->damage_idx++;
}

/* Merge dirty row spans for all publishes in (last_seq, seq1].
 * Returns 1 if an exact merged span [out_y0, out_y1) was recovered, else 0 (send full frame). */
static inline int ilfb_merge_damage(const struct IlfbHeader *hdr, uint32_t last_seq,
                                    uint32_t seq1, uint32_t h,
                                    uint32_t *out_y0, uint32_t *out_y1) {
    if (last_seq == 0u || seq1 == last_seq) return 0;
    uint32_t delta = seq1 - last_seq;
    if ((delta & 1u) != 0u) return 0;
    if (delta == 2u) {
        uint32_t y0 = hdr->dirty_y0;
        uint32_t y1 = hdr->dirty_y1;
        if (y1 <= y0 || y1 > h) return 0;
        *out_y0 = y0;
        *out_y1 = y1;
        return 1;
    }
    if (hdr->version < 2u || delta > ILFB_DAMAGE_RING * 2u) return 0;
    uint32_t expected = delta / 2u;
    uint32_t found = 0u;
    uint32_t my0 = h, my1 = 0u;
    for (uint32_t i = 0u; i < ILFB_DAMAGE_RING; ++i) {
        uint32_t dseq = hdr->damage[i].seq;
        uint32_t off = dseq - last_seq;
        if (dseq != 0u && (dseq & 1u) == 0u && off > 0u && off <= delta) {
            uint32_t y0 = hdr->damage[i].y0;
            uint32_t y1 = hdr->damage[i].y1;
            if (y1 <= y0 || y1 > h) return 0;
            if (y0 < my0) my0 = y0;
            if (y1 > my1) my1 = y1;
            found++;
        }
    }
    if (found != expected || my1 <= my0 || my1 > h) return 0;
    *out_y0 = my0;
    *out_y1 = my1;
    return 1;
}

#define ILIN_MAGIC 0x4E494C49u /* 'ILIN' little-endian */

enum IlInputType {
    ILIN_KEY = 1,      /* page, usage (HID), down (0/1) */
    ILIN_TOUCH = 2,    /* finger, phase (0 down, 1 move, 2 up, 3 cancel), x/y normalized 0..1 */
    ILIN_POINTER = 3,  /* buttons mask, flags (bit 0 = abs 0..1), x, y */
    ILIN_MOUSE = 4,    /* buttons mask, dx, dy, wheel_x, wheel_y */
    ILIN_WHEEL = 5,    /* dx, dy */
    ILIN_VSYNC = 6,    /* a=vsync_ns lo, b=vsync_ns hi, c=period_ns (<= 2^32) */
};

struct IlInputEvent {
    uint32_t magic;   /* ILIN_MAGIC */
    uint32_t type;    /* enum IlInputType */
    uint32_t a;       /* key: page; touch: finger; pointer/mouse: buttons */
    uint32_t b;       /* key: usage; touch: phase; pointer: flags */
    uint32_t c;       /* key: down; mouse: slot */
    float x;          /* touch/pointer x or mouse dx */
    float y;          /* touch/pointer y or mouse dy */
    float wx;         /* scroll x */
    float wy;         /* scroll y */
    uint32_t pad;
};

_Static_assert(sizeof(struct IlInputEvent) == 40u, "IlInputEvent must be 40 bytes");
