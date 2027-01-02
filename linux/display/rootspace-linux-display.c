// SPDX-License-Identifier: GPL-3.0-or-later

/*
 * rootspace-linux-display (packaged as liblinuxdisplay.so on Android arm64).
 *
 * Bridges a Linux guest's shared framebuffer (<home>/run/fb0.raw) and input socket
 * (<home>/run/input.sock) to Rootspace's existing PanelLink Unix socket protocol
 * (kernel/hostlink.h), so Arch Linux ARM desktops render straight into PanelView
 * with zero changes to PanelLink.java.
 */

#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <sched.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <linux/futex.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/uio.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#if defined(__ANDROID__)
#include <android/hardware_buffer.h>
#include <android/rect.h>
#include "../../app/jni/display_link.h"
#endif

#include "../rootspace_linux_proto.h"
#include "audio-relay.h"

static void futex_wait_seq(_Atomic uint32_t *seq, uint32_t expected, long timeout_ms) {
    struct timespec ts = {
        .tv_sec = timeout_ms / 1000,
        .tv_nsec = (timeout_ms % 1000) * 1000000l,
    };
    long r = syscall(SYS_futex, (int *)seq, FUTEX_WAIT, (int)expected, &ts, NULL, 0);
    if (r < 0 && errno != EAGAIN && errno != EINTR && errno != ETIMEDOUT) {
        usleep((useconds_t)(timeout_ms < 20 ? 4000 : 20000));
    }
}

/* PanelLink wire magics (kernel/hostlink.h, little-endian) */
#define ID_FRAME         0x42464449u /* 'IDFB' */
#define ID_ROWS          0x57524449u /* 'IDRW': only the rows that changed, y0 | count << 16 */
#define ID_POWER         0x57504449u /* 'IDPW' */
#define ID_CLOCK_REPLY   0x53544449u /* 'IDTS' */
#define ID_TOUCH         0x43544449u /* 'IDTC' */
#define ID_TRACKPAD      0x50544449u /* 'IDTP' */
#define ID_TIME          0x4D544449u /* 'IDTM' */
#define ID_KEY           0x594B4449u /* 'IDKY' */
#define ID_KEYBOARD      0x424B4449u /* 'IDKB' */
#define ID_KEYBOARD_KEY  0x4B4B4449u /* 'IDKK' */
#define ID_MOUSE_DEVICE  0x444D4449u /* 'IDMD' */
#define ID_MOUSE_REPORT  0x524D4449u /* 'IDMR' */
#define ID_GAMEPAD_DEV   0x44474449u /* 'IDGD' */
#define ID_GAMEPAD       0x50474449u /* 'IDGP' */
#define ID_PAD_SENSOR    0x53474449u /* 'IDGS' */
#define ID_PAD_TOUCH     0x54474449u /* 'IDGT' */
#define ID_POINTER       0x54504449u /* 'IDPT' */
#define ID_WHEEL         0x52434449u /* 'IDCR' */
#define ID_VSYNC         0x53564449u /* 'IDVS' */
#define ID_SENSOR        0x4E534449u /* 'IDSN' */
#define ID_DEVICE_MOTION 0x4D444449u /* 'IDDM' */
#define ID_COMPASS       0x4D434449u /* 'IDCM' */
#define ID_STYLUS_ATTR   0x41504449u /* 'IDPA' */
#define ID_STYLUS        0x4E504449u /* 'IDPN' */
#define ID_NO_PICTURES   0x504E4449u /* 'IDNP' */
#define ID_CURSOR_OPT_IN 0x55434449u /* 'IDCU' */
#define ID_COLOR_OPT_IN  0x4F434449u /* 'IDCO' */

static volatile sig_atomic_t g_stop = 0;

static pthread_mutex_t g_input_mu = PTHREAD_MUTEX_INITIALIZER;
static int g_input_client = -1;

static uint8_t *g_fb_map = NULL;
static size_t g_fb_map_size = 0;
static uint32_t g_width = 1280;
static uint32_t g_height = 720;
static uint32_t g_refresh_hz = 60;
static bool g_use_display_link = false;
static _Atomic uint64_t g_pending_input_ns = 0;

static uint64_t monotonic_ns(void);

static void on_signal(int sig) {
    (void)sig;
    g_stop = 1;
}

static bool write_all(int fd, const void *buf, size_t len) {
    const uint8_t *p = (const uint8_t *)buf;
    size_t off = 0;
    while (off < len && !g_stop) {
        ssize_t n = send(fd, p + off, len - off, MSG_NOSIGNAL);
        if (n < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) {
                struct pollfd pfd = { .fd = fd, .events = POLLOUT };
                int pr = poll(&pfd, 1, 2000);
                if (pr > 0) continue;
                return false;
            }
            return false;
        }
        if (n == 0) return false;
        off += (size_t)n;
    }
    return off == len;
}

static bool write_frame_iov(int fd, const void *hdr, size_t hdr_len,
                            const void *px, size_t px_len) {
    struct iovec iov[2] = {
        { .iov_base = (void *)hdr, .iov_len = hdr_len },
        { .iov_base = (void *)px,  .iov_len = px_len  },
    };
    int idx = 0;
    while (idx < 2 && !g_stop) {
        struct msghdr msg;
        memset(&msg, 0, sizeof(msg));
        msg.msg_iov = &iov[idx];
        msg.msg_iovlen = (size_t)(2 - idx);
        ssize_t n = sendmsg(fd, &msg, MSG_NOSIGNAL);
        if (n < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) {
                struct pollfd pfd = { .fd = fd, .events = POLLOUT };
                int pr = poll(&pfd, 1, 2000);
                if (pr > 0) continue;
                return false;
            }
            return false;
        }
        if (n == 0) return false;
        size_t rem = (size_t)n;
        while (idx < 2 && rem >= iov[idx].iov_len) {
            rem -= iov[idx].iov_len;
            idx++;
        }
        if (idx < 2 && rem > 0) {
            iov[idx].iov_base = (uint8_t *)iov[idx].iov_base + rem;
            iov[idx].iov_len -= rem;
        }
    }
    return idx == 2;
}

static bool read_all(int fd, void *buf, size_t len) {
    uint8_t *p = (uint8_t *)buf;
    size_t off = 0;
    while (off < len && !g_stop) {
        ssize_t n = recv(fd, p + off, len - off, 0);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        off += (size_t)n;
    }
    return off == len;
}

static bool skip_bytes(int fd, size_t len) {
    uint8_t tmp[256];
    while (len > 0) {
        size_t chunk = len > sizeof(tmp) ? sizeof(tmp) : len;
        if (!read_all(fd, tmp, chunk)) return false;
        len -= chunk;
    }
    return true;
}

static bool check_peer_uid(int fd) {
    struct ucred cred;
    socklen_t len = sizeof(cred);
    if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &cred, &len) != 0) return false;
    return cred.uid == geteuid();
}

static int listen_unix(const char *path) {
    unlink(path);
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) {
        perror("socket");
        return -1;
    }
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    if (strlen(path) >= sizeof(addr.sun_path)) {
        fprintf(stderr, "rootspace-linux-display: socket path too long: %s\n", path);
        close(fd);
        return -1;
    }
    strncpy(addr.sun_path, path, sizeof(addr.sun_path) - 1);
    if (bind(fd, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
        perror("bind");
        close(fd);
        return -1;
    }
    chmod(path, 0600);
    if (listen(fd, 4) != 0) {
        perror("listen");
        close(fd);
        return -1;
    }
    return fd;
}

static void forward_input(const struct IlInputEvent *ev) {
    if (ev->type == ILIN_TOUCH || ev->type == ILIN_POINTER
            || ev->type == ILIN_MOUSE || ev->type == ILIN_WHEEL) {
        uint64_t expected = 0;
        atomic_compare_exchange_strong_explicit(
                &g_pending_input_ns, &expected, monotonic_ns(),
                memory_order_release, memory_order_relaxed);
    }
    pthread_mutex_lock(&g_input_mu);
    if (g_input_client >= 0) {
        ssize_t n = send(g_input_client, ev, sizeof(*ev), MSG_NOSIGNAL | MSG_DONTWAIT);
        if (n < 0 && errno != EAGAIN && errno != EWOULDBLOCK) {
            close(g_input_client);
            g_input_client = -1;
        }
    }
    pthread_mutex_unlock(&g_input_mu);
}

static void *input_accept_thread(void *arg) {
    const char *path = (const char *)arg;
    int ls = listen_unix(path);
    if (ls < 0) return NULL;
    while (!g_stop) {
        struct pollfd pfd = { .fd = ls, .events = POLLIN };
        int r = poll(&pfd, 1, 250);
        if (r <= 0) continue;
        int cfd = accept4(ls, NULL, NULL, SOCK_CLOEXEC);
        if (cfd < 0) continue;
        if (!check_peer_uid(cfd)) {
            close(cfd);
            continue;
        }
        pthread_mutex_lock(&g_input_mu);
        if (g_input_client >= 0) close(g_input_client);
        g_input_client = cfd;
        pthread_mutex_unlock(&g_input_mu);
        fprintf(stderr, "rootspace-linux-display: guest input bridge connected\n");
    }
    pthread_mutex_lock(&g_input_mu);
    if (g_input_client >= 0) {
        close(g_input_client);
        g_input_client = -1;
    }
    pthread_mutex_unlock(&g_input_mu);
    close(ls);
    unlink(path);
    return NULL;
}

static bool init_fb(const char *path, uint32_t w, uint32_t h) {
    if (w == 0 || h == 0 || w > ILFB_MAX_WIDTH || h > ILFB_MAX_HEIGHT) return false;
    size_t px_bytes = (size_t)w * (size_t)h * 4u;
    size_t total = ILFB_HEADER_SIZE + px_bytes;
    int fd = open(path, O_RDWR | O_CREAT | O_CLOEXEC, 0600);
    if (fd < 0) {
        perror("open fb");
        return false;
    }
    if (ftruncate(fd, (off_t)total) != 0) {
        perror("ftruncate fb");
        close(fd);
        return false;
    }
    uint8_t *m = (uint8_t *)mmap(NULL, total, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    close(fd);
    if (m == MAP_FAILED) {
        perror("mmap fb");
        return false;
    }
    struct IlfbHeader *hdr = (struct IlfbHeader *)m;
    memset(hdr, 0, sizeof(*hdr));
    hdr->magic = ILFB_MAGIC;
    hdr->version = ILFB_VERSION;
    hdr->width = w;
    hdr->height = h;
    hdr->stride = w * 4u;
    hdr->format = 0u;
    hdr->flags = 0u;
    ilfb_record_damage(hdr, 2u, 0u, h);
    /* Fill background with dark slate (#0F172A) RGBA8888 so screen is visibly alive on start */
    uint32_t *px = (uint32_t *)(m + ILFB_HEADER_SIZE);
    const uint32_t bg = 0xFF2A170Fu; /* little-endian R=0F G=17 B=2A A=FF */
    size_t count = (size_t)w * (size_t)h;
    for (size_t i = 0; i < count; ++i) px[i] = bg;
    atomic_store_explicit((_Atomic uint32_t *)&hdr->seq, 2u, memory_order_release);
    g_fb_map = m;
    g_fb_map_size = total;
    return true;
}

static size_t extra_payload_len(uint32_t magic) {
    switch (magic) {
        case ID_KEYBOARD:
        case ID_MOUSE_DEVICE:
        case ID_GAMEPAD_DEV:
            return 184u; /* 188 total - 4 magic */
        case ID_GAMEPAD:
        case ID_MOUSE_REPORT:
            return 28u; /* 32 total */
        case ID_PAD_TOUCH:
            return 20u; /* 24 total */
        case ID_DEVICE_MOTION:
            return 44u; /* 48 total */
        case ID_COMPASS:
            return 76u; /* 80 total */
        default:
            return 16u; /* 20 total */
    }
}

static uint64_t monotonic_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ull + (uint64_t)ts.tv_nsec;
}

struct ClientCtx {
    int fd;
    atomic_bool alive;
};

static void *panel_reader_thread(void *arg) {
    struct ClientCtx *ctx = (struct ClientCtx *)arg;
    int fd = ctx->fd;
    while (!g_stop && atomic_load(&ctx->alive)) {
        uint32_t magic = 0;
        if (!read_all(fd, &magic, sizeof(magic))) break;
        size_t rest = extra_payload_len(magic);
        uint8_t buf[192];
        if (rest > sizeof(buf)) {
            if (!skip_bytes(fd, rest)) break;
            continue;
        }
        if (!read_all(fd, buf, rest)) break;

        struct IlInputEvent ev;
        memset(&ev, 0, sizeof(ev));
        ev.magic = ILIN_MAGIC;

        if (magic == ID_TOUCH) {
            uint32_t finger, phase;
            float x, y;
            memcpy(&finger, buf + 0, 4);
            memcpy(&phase, buf + 4, 4);
            memcpy(&x, buf + 8, 4);
            memcpy(&y, buf + 12, 4);
            ev.type = ILIN_TOUCH;
            ev.a = finger;
            ev.b = phase;
            ev.x = x;
            ev.y = y;
            forward_input(&ev);
        } else if (magic == ID_POINTER) {
            uint32_t buttons, flags;
            float x, y;
            memcpy(&buttons, buf + 0, 4);
            memcpy(&flags, buf + 4, 4);
            memcpy(&x, buf + 8, 4);
            memcpy(&y, buf + 12, 4);
            ev.type = ILIN_POINTER;
            ev.a = buttons;
            ev.b = flags;
            ev.x = x;
            ev.y = y;
            forward_input(&ev);
        } else if (magic == ID_KEY) {
            uint32_t page, usage, down;
            memcpy(&page, buf + 0, 4);
            memcpy(&usage, buf + 4, 4);
            memcpy(&down, buf + 8, 4);
            ev.type = ILIN_KEY;
            ev.a = page;
            ev.b = usage;
            ev.c = down;
            forward_input(&ev);
        } else if (magic == ID_KEYBOARD_KEY) {
            uint32_t page, usage, down;
            memcpy(&page, buf + 4, 4);
            memcpy(&usage, buf + 8, 4);
            memcpy(&down, buf + 12, 4);
            ev.type = ILIN_KEY;
            ev.a = page;
            ev.b = usage;
            ev.c = down;
            forward_input(&ev);
        } else if (magic == ID_MOUSE_REPORT) {
            uint32_t slot, buttons;
            float dx, dy, wx, wy;
            memcpy(&slot, buf + 0, 4);
            memcpy(&buttons, buf + 4, 4);
            memcpy(&dx, buf + 8, 4);
            memcpy(&dy, buf + 12, 4);
            memcpy(&wx, buf + 16, 4);
            memcpy(&wy, buf + 20, 4);
            ev.type = ILIN_MOUSE;
            ev.a = buttons;
            ev.c = slot;
            ev.x = dx;
            ev.y = dy;
            ev.wx = wx;
            ev.wy = wy;
            forward_input(&ev);
        } else if (magic == ID_WHEEL) {
            float dy, dx;
            memcpy(&dy, buf + 0, 4);
            memcpy(&dx, buf + 4, 4);
            ev.type = ILIN_WHEEL;
            ev.wx = dx;
            ev.wy = dy;
            forward_input(&ev);
        } else if (magic == ID_VSYNC) {
            uint32_t vs_lo, vs_hi, period;
            memcpy(&vs_lo, buf + 0, 4);
            memcpy(&vs_hi, buf + 4, 4);
            memcpy(&period, buf + 8, 4);
            if (g_fb_map) {
                struct IlfbHeader *hdr = (struct IlfbHeader *)g_fb_map;
                uint64_t vs_ns = ((uint64_t)vs_hi << 32) | (uint64_t)vs_lo;
                hdr->vsync_ns = vs_ns;
                hdr->vsync_period_ns = (uint64_t)period;
                atomic_fetch_add_explicit((_Atomic uint32_t *)&hdr->vsync_seq, 1u, memory_order_release);
                if (hdr->flags & 4u) {
                    ev.type = ILIN_VSYNC;
                    ev.a = vs_lo;
                    ev.b = vs_hi;
                    ev.c = period;
                    forward_input(&ev);
                }
            }
        } else if (magic == ID_CLOCK_REPLY) {
            uint32_t reply[4];
            uint64_t now = monotonic_ns();
            reply[0] = ID_CLOCK_REPLY;
            memcpy(&reply[1], &now, sizeof(now));
            reply[3] = 0;
            if (!write_all(fd, reply, sizeof(reply))) break;
        }
        /* Ignore IDNP (no-pictures), IDCU, IDCO, IDTM, device inventories, sensors */
    }
    atomic_store(&ctx->alive, false);
    return NULL;
}

#if defined(__ANDROID__)
enum { DL_SLOTS = 3, DL_RING = 8 };

struct DlDirty {
    uint32_t seq;
    uint32_t y0;
    uint32_t y1;
};

struct DlState {
    bool enabled;
    bool showing;
    int fd;
    uint64_t next_try_ns;
    uint32_t next_frame_seq;
    AHardwareBuffer *buf[DL_SLOTS];
    uint64_t id[DL_SLOTS];
    uint32_t stride_px[DL_SLOTS];
    bool in_flight[DL_SLOTS];
    int release_fence[DL_SLOTS];
    uint32_t sent_seq[DL_SLOTS];
    uint32_t last_fb_seq[DL_SLOTS];
    bool valid[DL_SLOTS];
    struct DlDirty ring[DL_RING];
    uint32_t ring_pos;
    uint32_t ring_count;
};

static void dl_close(struct DlState *st) {
    if (st->fd >= 0) {
        close(st->fd);
        st->fd = -1;
    }
    for (int i = 0; i < DL_SLOTS; ++i) {
        if (st->release_fence[i] >= 0) {
            close(st->release_fence[i]);
            st->release_fence[i] = -1;
        }
        if (st->buf[i]) {
            AHardwareBuffer_release(st->buf[i]);
            st->buf[i] = NULL;
        }
        st->in_flight[i] = false;
        st->valid[i] = false;
        st->sent_seq[i] = 0;
        st->last_fb_seq[i] = 0;
        st->stride_px[i] = 0;
    }
    st->ring_pos = 0;
    st->ring_count = 0;
    st->showing = true;
}

static void dl_init(struct DlState *st, bool enabled) {
    memset(st, 0, sizeof(*st));
    st->enabled = enabled;
    st->showing = true;
    st->fd = -1;
    st->next_frame_seq = 1u;
    for (int i = 0; i < DL_SLOTS; ++i) st->release_fence[i] = -1;
}

static void dl_poll_fences(struct DlState *st, int timeout_ms) {
    for (int i = 0; i < DL_SLOTS; ++i) {
        int fd = st->release_fence[i];
        if (fd < 0) continue;
        struct pollfd pfd = { .fd = fd, .events = POLLIN };
        int r = poll(&pfd, 1, timeout_ms);
        if (r > 0) {
            close(fd);
            st->release_fence[i] = -1;
            st->in_flight[i] = false;
        } else if (r < 0 && errno != EINTR) {
            close(fd);
            st->release_fence[i] = -1;
            st->valid[i] = false;
            st->in_flight[i] = false;
        }
    }
}

static void dl_drain(struct DlState *st) {
    if (st->fd < 0) return;
    dl_poll_fences(st, 0);
    for (;;) {
        struct DisplayPacket p;
        _Alignas(struct cmsghdr) char control[CMSG_SPACE(sizeof(int) * 2)];
        struct iovec iov = { &p, sizeof(p) };
        struct msghdr msg;
        memset(&msg, 0, sizeof(msg));
        msg.msg_iov = &iov;
        msg.msg_iovlen = 1;
        msg.msg_control = control;
        msg.msg_controllen = sizeof(control);
        ssize_t n = recvmsg(st->fd, &msg, MSG_DONTWAIT | MSG_CMSG_CLOEXEC);
        if (n < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) return;
            dl_close(st);
            return;
        }
        if (n == 0) {
            dl_close(st);
            return;
        }
        int fence = -1;
        for (struct cmsghdr *c = CMSG_FIRSTHDR(&msg); c; c = CMSG_NXTHDR(&msg, c)) {
            if (c->cmsg_level != SOL_SOCKET || c->cmsg_type != SCM_RIGHTS) continue;
            int count = (int)((c->cmsg_len - CMSG_LEN(0)) / sizeof(int));
            for (int i = 0; i < count; ++i) {
                int got;
                memcpy(&got, CMSG_DATA(c) + (size_t)i * sizeof(int), sizeof(got));
                if (fence < 0) fence = got;
                else close(got);
            }
        }
        if (n == (ssize_t)sizeof(p)) {
            if (p.magic == (uint32_t)kDisplayReleased) {
                for (int i = 0; i < DL_SLOTS; ++i) {
                    if (st->in_flight[i] && st->sent_seq[i] == p.a) {
                        if ((p.b & kDisplayReleaseFence) && fence >= 0) {
                            struct pollfd pfd = { .fd = fence, .events = POLLIN };
                            int pr = poll(&pfd, 1, 0);
                            if (pr > 0) {
                                close(fence);
                                st->in_flight[i] = false;
                            } else {
                                if (st->release_fence[i] >= 0) close(st->release_fence[i]);
                                st->release_fence[i] = fence;
                            }
                            fence = -1;
                        } else {
                            st->in_flight[i] = false;
                        }
                        break;
                    }
                }
            } else if (p.magic == (uint32_t)kDisplayShowing) {
                st->showing = (p.a != 0u);
            }
        }
        if (fence >= 0) close(fence);
    }
}

static bool dl_connect_if_needed(struct DlState *st, uint64_t now_ns) {
    if (!st->enabled) return false;
    if (st->fd >= 0) return true;
    if (now_ns < st->next_try_ns) return false;
    st->next_try_ns = now_ns + 250000000ull;

    int fd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
    if (fd < 0) return false;
    struct sockaddr_un sa;
    memset(&sa, 0, sizeof(sa));
    sa.sun_family = AF_UNIX;
    const size_t n = strlen(ROOTSPACE_DISPLAY_LINK_NAME);
    memcpy(sa.sun_path + 1, ROOTSPACE_DISPLAY_LINK_NAME, n);
    socklen_t len = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + n);
    if (connect(fd, (struct sockaddr *)&sa, len) != 0) {
        close(fd);
        return false;
    }

    st->fd = fd;
    st->showing = true;
    for (int i = 0; i < DL_SLOTS; ++i) {
        AHardwareBuffer_Desc desc;
        memset(&desc, 0, sizeof(desc));
        desc.width = g_width;
        desc.height = g_height;
        desc.layers = 1;
        desc.format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
        desc.usage = AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE;
        AHardwareBuffer *buf = NULL;
        if (AHardwareBuffer_allocate(&desc, &buf) != 0 || !buf) {
            fprintf(stderr, "rootspace-linux-display: AHardwareBuffer_allocate failed; falling back to PanelLink\n");
            dl_close(st);
            st->enabled = false;
            return false;
        }
        AHardwareBuffer_Desc actual;
        memset(&actual, 0, sizeof(actual));
        AHardwareBuffer_describe(buf, &actual);
        uint64_t id = (uint64_t)(i + 1);
        struct DisplayPacket bp = {
            (uint32_t)kDisplayBuffer,
            (uint32_t)id,
            (uint32_t)(id >> 32),
            g_width,
            g_height
        };
        if (send(st->fd, &bp, sizeof(bp), MSG_NOSIGNAL) != (ssize_t)sizeof(bp)
                || AHardwareBuffer_sendHandleToUnixSocket(buf, st->fd) != 0) {
            AHardwareBuffer_release(buf);
            fprintf(stderr, "rootspace-linux-display: DisplayLink buffer send failed; will retry\n");
            dl_close(st);
            return false;
        }
        st->buf[i] = buf;
        st->id[i] = id;
        st->stride_px[i] = actual.stride > 0 ? actual.stride : g_width;
        st->in_flight[i] = false;
        st->valid[i] = false;
    }
    fprintf(stderr, "rootspace-linux-display: Direct DisplayLink active (%ux%u, %d AHardwareBuffers)\n",
            g_width, g_height, DL_SLOTS);
    return true;
}

static void dl_record_dirty(struct DlState *st, uint32_t seq, uint32_t y0, uint32_t y1) {
    st->ring[st->ring_pos].seq = seq;
    st->ring[st->ring_pos].y0 = y0;
    st->ring[st->ring_pos].y1 = y1;
    st->ring_pos = (st->ring_pos + 1u) % DL_RING;
    if (st->ring_count < DL_RING) st->ring_count++;
}

/* Returns: 0 = not handled (use PanelLink), 1 = presented via DisplayLink, 2 = retry later. */
static int dl_present(struct DlState *st, struct IlfbHeader *hdr, uint32_t seq1,
                      uint32_t last_seq, uint32_t dy0, uint32_t dy1, bool stuck_odd,
                      uint64_t now_ns, bool *out_full) {
    if (out_full) *out_full = false;
    if (!dl_connect_if_needed(st, now_ns)) return 0;
    dl_drain(st);
    if (st->fd < 0) return 0;

    uint32_t my0 = 0u, my1 = g_height;
    bool partial = !stuck_odd && ilfb_merge_damage(hdr, last_seq, seq1, g_height, &my0, &my1);
    (void)dy0; (void)dy1;
    dl_record_dirty(st, seq1, partial ? my0 : 0u, partial ? my1 : g_height);
    if (!st->showing) return 1;

    int slot = -1;
    for (int i = 0; i < DL_SLOTS; ++i) {
        if (!st->in_flight[i]) { slot = i; break; }
    }
    if (slot < 0) {
        dl_poll_fences(st, 0);
        for (int i = 0; i < DL_SLOTS; ++i) {
            if (!st->in_flight[i]) { slot = i; break; }
        }
    }
    if (slot < 0) {
        struct pollfd pfds[1 + DL_SLOTS];
        int nfds = 0;
        pfds[nfds++] = (struct pollfd){ .fd = st->fd, .events = POLLIN };
        for (int i = 0; i < DL_SLOTS; ++i) {
            if (st->release_fence[i] >= 0) {
                pfds[nfds++] = (struct pollfd){ .fd = st->release_fence[i], .events = POLLIN };
            }
        }
        int pr = poll(pfds, (nfds_t)nfds, 2);
        if (pr > 0) dl_drain(st);
        if (st->fd < 0) return 0;
        for (int i = 0; i < DL_SLOTS; ++i) {
            if (!st->in_flight[i]) { slot = i; break; }
        }
        if (slot < 0) return 2;
    }

    uint32_t uy0 = g_height, uy1 = 0u;
    if (!st->valid[slot] || seq1 <= st->last_fb_seq[slot]
            || (seq1 - st->last_fb_seq[slot]) > (uint32_t)(DL_RING * 2)) {
        uy0 = 0u;
        uy1 = g_height;
    } else {
        uint32_t found = 0;
        for (uint32_t i = 0; i < st->ring_count; ++i) {
            const struct DlDirty *d = &st->ring[i];
            if (d->seq > st->last_fb_seq[slot] && d->seq <= seq1) {
                if (d->y0 < uy0) uy0 = d->y0;
                if (d->y1 > uy1) uy1 = d->y1;
                found++;
            }
        }
        if (found == 0 || uy1 <= uy0 || uy1 > g_height) {
            uy0 = 0u;
            uy1 = g_height;
        }
    }
    if (out_full) *out_full = (uy0 == 0u && uy1 == g_height);

    const ARect dirty = { 0, (int32_t)uy0, (int32_t)g_width, (int32_t)uy1 };
    const ARect *dirty_ptr = (uy0 > 0u || uy1 < g_height) ? &dirty : NULL;
    void *mapped = NULL;
    if (AHardwareBuffer_lock(st->buf[slot], AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, dirty_ptr, &mapped) != 0
            || !mapped) {
        dl_close(st);
        return 0;
    }
    size_t src_row = (size_t)g_width * 4u;
    size_t dst_row = (size_t)st->stride_px[slot] * 4u;
    const uint8_t *src = g_fb_map + ILFB_HEADER_SIZE + (size_t)uy0 * src_row;
    uint8_t *dst = (uint8_t *)mapped + (size_t)uy0 * dst_row;
    if (dst_row == src_row) {
        memcpy(dst, src, (size_t)(uy1 - uy0) * src_row);
    } else {
        for (uint32_t y = uy0; y < uy1; ++y) {
            memcpy(dst, src, src_row);
            src += src_row;
            dst += dst_row;
        }
    }
    atomic_thread_fence(memory_order_acquire);
    uint32_t seq2 = atomic_load_explicit((_Atomic uint32_t *)&hdr->seq, memory_order_acquire);
    AHardwareBuffer_unlock(st->buf[slot], NULL);
    if (seq2 != seq1) {
        st->valid[slot] = false;
        usleep(200);
        return 2;
    }

    uint32_t fseq = st->next_frame_seq++;
    if (fseq == 0) fseq = st->next_frame_seq++;
    struct DisplayPacket fp = {
        (uint32_t)kDisplayFrame,
        (uint32_t)st->id[slot],
        (uint32_t)(st->id[slot] >> 32),
        fseq,
        (uint32_t)kDisplayReleaseFences
    };
    ssize_t sn = send(st->fd, &fp, sizeof(fp), MSG_NOSIGNAL);
    if (sn != (ssize_t)sizeof(fp)) {
        dl_close(st);
        return 0;
    }
    st->in_flight[slot] = true;
    st->sent_seq[slot] = fseq;
    st->last_fb_seq[slot] = seq1;
    st->valid[slot] = true;
    return 1;
}
#endif

static void serve_panel_client(int fd) {
    /* Enlarge Unix socket send buffer so high-res video bursts avoid repeated stalls. */
    int sndbuf = 8 * 1024 * 1024;
    setsockopt(fd, SOL_SOCKET, SO_SNDBUF, &sndbuf, sizeof(sndbuf));

    uint32_t power[4] = { ID_POWER, 1u, g_refresh_hz, 0u };
    if (!write_all(fd, power, sizeof(power))) return;

    struct ClientCtx ctx = { .fd = fd, .alive = true };
    pthread_t rt;
    if (pthread_create(&rt, NULL, panel_reader_thread, &ctx) != 0) return;

    uint32_t last_seq = 0;
    uint64_t last_frame_ns = monotonic_ns();
    uint64_t odd_since_ns = 0;

    uint64_t stat_win_start_ns = last_frame_ns;
    uint64_t stat_frames = 0, stat_partial = 0, stat_full = 0, stat_retries = 0;
    uint64_t stat_frame_ns_sum = 0, stat_frame_ns_max = 0;
    uint64_t stat_in_samples = 0, stat_in_ns_sum = 0, stat_in_ns_max = 0;

    struct IlfbHeader *hdr = (struct IlfbHeader *)g_fb_map;
    uint8_t *px_copy = (uint8_t *)malloc((size_t)g_width * (size_t)g_height * 4u);
    bool sent = false; /* a new client needs a whole frame first */
    if (!px_copy) {
        atomic_store(&ctx.alive, false);
        shutdown(fd, SHUT_RDWR);
        pthread_join(rt, NULL);
        return;
    }

#if defined(__ANDROID__)
    struct DlState dl;
    dl_init(&dl, g_use_display_link);
#endif

    while (!g_stop && atomic_load(&ctx.alive)) {
        uint64_t now_ns = monotonic_ns();
        uint32_t seq1 = atomic_load_explicit((_Atomic uint32_t *)&hdr->seq, memory_order_acquire);
        bool seq_odd = (seq1 & 1u) != 0u;
        bool stuck_odd = false;
        if (seq_odd) {
            if (odd_since_ns == 0) odd_since_ns = now_ns;
            else if ((now_ns - odd_since_ns) > 300000000ull) stuck_odd = true;
        } else {
            odd_since_ns = 0;
        }
        if (seq1 != last_seq && (!seq_odd || stuck_odd) && hdr->magic == ILFB_MAGIC) {
            uint32_t w = hdr->width;
            uint32_t h = hdr->height;
            if (w == g_width && h == g_height) {
                uint32_t dy0 = hdr->dirty_y0;
                uint32_t dy1 = hdr->dirty_y1;
                bool did_present = false;
                bool was_full = false;
                bool via_dl = false;
#if defined(__ANDROID__)
                int dlr = dl_present(&dl, hdr, seq1, last_seq, dy0, dy1, stuck_odd, now_ns, &was_full);
                if (dlr == 1) {
                    did_present = true;
                    via_dl = true;
                } else if (dlr == 2) {
                    stat_retries++;
                    continue;
                }
#endif
                if (!did_present) {
                    /* Merge dirty row spans across skipped publishes using v2 damage ring; otherwise full frame. */
                    uint32_t y0 = 0u, y1 = h;
                    bool partial = sent && !stuck_odd
                            && ilfb_merge_damage(hdr, last_seq, seq1, h, &y0, &y1);
                    if (!partial) { y0 = 0u; y1 = h; }
                    was_full = (y1 - y0 == h);
                    size_t row = (size_t)w * 4u;
                    size_t bytes = (size_t)(y1 - y0) * row;
                    memcpy(px_copy, g_fb_map + ILFB_HEADER_SIZE + (size_t)y0 * row, bytes);
                    atomic_thread_fence(memory_order_acquire);
                    uint32_t seq2 = atomic_load_explicit((_Atomic uint32_t *)&hdr->seq, memory_order_acquire);
                    if (seq2 == seq1) {
                        uint32_t fh[4] = {
                            (y1 - y0 < h) ? ID_ROWS : ID_FRAME,
                            w,
                            h,
                            (y1 - y0 < h) ? (y0 | ((y1 - y0) << 16)) : seq1
                        };
                        if (!write_frame_iov(fd, fh, sizeof(fh), px_copy, bytes)) {
                            break;
                        }
                        did_present = true;
                    } else {
                        stat_retries++;
                        usleep(200);
                        continue;
                    }
                }
                if (did_present) {
                    uint64_t end_ns = monotonic_ns();
                    uint64_t dur_ns = end_ns - now_ns;
                    stat_frames++;
                    if (was_full) stat_full++;
                    else stat_partial++;
                    stat_frame_ns_sum += dur_ns;
                    if (dur_ns > stat_frame_ns_max) stat_frame_ns_max = dur_ns;
                    uint64_t in_ns = atomic_exchange_explicit(&g_pending_input_ns, 0, memory_order_acq_rel);
                    if (in_ns != 0 && end_ns >= in_ns) {
                        uint64_t lag = end_ns - in_ns;
                        /* Ignore stale timestamps that sat idle until an unrelated frame (e.g. 1 Hz clock tick). */
                        if (lag <= 200000000ull) {
                            stat_in_samples++;
                            stat_in_ns_sum += lag;
                            if (lag > stat_in_ns_max) stat_in_ns_max = lag;
                        }
                    }
                    if ((end_ns - stat_win_start_ns) >= 1000000000ull) {
                        double win_s = (double)(end_ns - stat_win_start_ns) / 1e9;
                        double fps = (double)stat_frames / win_s;
                        double avg_ms = stat_frames ? (double)stat_frame_ns_sum / (double)stat_frames / 1e6 : 0.0;
                        double max_ms = (double)stat_frame_ns_max / 1e6;
                        double in_avg = stat_in_samples ? (double)stat_in_ns_sum / (double)stat_in_samples / 1e6 : -1.0;
                        double in_max = stat_in_samples ? (double)stat_in_ns_max / 1e6 : -1.0;
                        fprintf(stderr,
                                "TIMING[%s]: fps=%.1f frame_ms=%.2f/%.2f full=%llu partial=%llu retries=%llu in_ms=%.1f/%.1f\n",
                                via_dl ? "DL" : "PL", fps, avg_ms, max_ms,
                                (unsigned long long)stat_full, (unsigned long long)stat_partial,
                                (unsigned long long)stat_retries, in_avg, in_max);
                        stat_win_start_ns = end_ns;
                        stat_frames = stat_partial = stat_full = stat_retries = 0;
                        stat_frame_ns_sum = stat_frame_ns_max = 0;
                        stat_in_samples = stat_in_ns_sum = stat_in_ns_max = 0;
                    }
                    sent = true;
                    last_seq = seq1;
                    last_frame_ns = end_ns;
                    odd_since_ns = 0;
                    continue;
                }
            }
        }
        bool active = (now_ns - last_frame_ns) < 500000000ull;
        long wait_ms = seq_odd ? 1 : (active ? 8 : 100);
        futex_wait_seq((_Atomic uint32_t *)&hdr->seq, seq1, wait_ms);
    }

#if defined(__ANDROID__)
    dl_close(&dl);
#endif
    free(px_copy);
    atomic_store(&ctx.alive, false);
    shutdown(fd, SHUT_RDWR);
    pthread_join(rt, NULL);
}

int main(int argc, char **argv) {
    const char *panel_socket = NULL;
    const char *fb_path = NULL;
    const char *audio_socket = NULL, *audio_fifo = NULL;
    const char *input_socket = NULL;

    for (int i = 1; i < argc; ++i) {
        if (strcmp(argv[i], "--panel-socket") == 0 && i + 1 < argc) {
            panel_socket = argv[++i];
        } else if (strcmp(argv[i], "--fb") == 0 && i + 1 < argc) {
            fb_path = argv[++i];
        } else if (strcmp(argv[i], "--input-socket") == 0 && i + 1 < argc) {
            input_socket = argv[++i];
        } else if (strcmp(argv[i], "--width") == 0 && i + 1 < argc) {
            g_width = (uint32_t)strtoul(argv[++i], NULL, 10);
        } else if (strcmp(argv[i], "--height") == 0 && i + 1 < argc) {
            g_height = (uint32_t)strtoul(argv[++i], NULL, 10);
        } else if (strcmp(argv[i], "--audio-socket") == 0 && i + 1 < argc) {
            audio_socket = argv[++i];
        } else if (strcmp(argv[i], "--audio-fifo") == 0 && i + 1 < argc) {
            audio_fifo = argv[++i];
        } else if (strcmp(argv[i], "--refresh") == 0 && i + 1 < argc) {
            g_refresh_hz = (uint32_t)strtoul(argv[++i], NULL, 10);
        } else if (strcmp(argv[i], "--display-link") == 0) {
            g_use_display_link = true;
        }
    }

    if (!panel_socket || !fb_path || !input_socket) {
        fprintf(stderr, "Usage: %s --panel-socket PATH --fb PATH --input-socket PATH "
                        "[--width W] [--height H] [--refresh HZ] [--display-link]\n", argv[0]);
        return 2;
    }
    if (audio_socket && audio_fifo) audio_relay_start(audio_socket, audio_fifo);

    if (g_refresh_hz == 0 || g_refresh_hz > 240) g_refresh_hz = 60;
    signal(SIGINT, on_signal);
    signal(SIGTERM, on_signal);
    signal(SIGPIPE, SIG_IGN);

#if defined(__linux__)
    /* On big.LITTLE / DynamIQ SoCs (e.g. Helio G200), keep the display pump on the fast cores
     * so frame copies and futex wakes don't migrate onto efficiency cores. */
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
                if (fast >= 2) {
                    if (sched_setaffinity(0, sizeof(set), &set) == 0) {
                        fprintf(stderr, "rootspace-linux-display: pinned to %d fast CPU cores\n", fast);
                    }
                }
            }
        }
    }
#endif

    if (!init_fb(fb_path, g_width, g_height)) return 1;

    pthread_t input_th;
    if (pthread_create(&input_th, NULL, input_accept_thread, (void *)input_socket) != 0) {
        perror("pthread_create input");
        return 1;
    }

    int ls = listen_unix(panel_socket);
    if (ls < 0) {
        g_stop = 1;
        pthread_join(input_th, NULL);
        return 1;
    }

    fprintf(stderr, "rootspace-linux-display: ready %ux%u@%uHz on %s\n",
            g_width, g_height, g_refresh_hz, panel_socket);

    while (!g_stop) {
        struct pollfd pfd = { .fd = ls, .events = POLLIN };
        int r = poll(&pfd, 1, 250);
        if (r <= 0) continue;
        int cfd = accept4(ls, NULL, NULL, SOCK_CLOEXEC);
        if (cfd < 0) continue;
        if (!check_peer_uid(cfd)) {
            close(cfd);
            continue;
        }
        fprintf(stderr, "rootspace-linux-display: panel client connected\n");
        serve_panel_client(cfd);
        close(cfd);
        fprintf(stderr, "rootspace-linux-display: panel client disconnected\n");
    }

    close(ls);
    unlink(panel_socket);
    g_stop = 1;
    pthread_join(input_th, NULL);
    if (g_fb_map) munmap(g_fb_map, g_fb_map_size);
    return 0;
}
