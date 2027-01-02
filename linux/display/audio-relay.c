// SPDX-License-Identifier: GPL-3.0-or-later

// Linux speaker: PulseAudio's pipe sink writes PCM to a FIFO; this serves it to the app's
// AudioLink on audio.sock, in the format kernel/hostlink.h describes for the iOS speaker.
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>

#include "audio-relay.h"

#define CHUNK 3840 /* 20 ms of 48 kHz stereo s16le */

static char sock_path[108], fifo_path[512];

static int send_all(int fd, const void *p, size_t n) {
    const char *c = p;
    while (n) {
        ssize_t w = send(fd, c, n, MSG_NOSIGNAL);
        if (w < 0 && errno == EINTR) continue;
        if (w <= 0) return -1;
        c += w;
        n -= (size_t)w;
    }
    return 0;
}

static int silent(const unsigned char *p, size_t n) {
    size_t i = 0;
    for (; i + 8 <= n; i += 8) {
        uint64_t w;
        memcpy(&w, p + i, 8);
        if (w) return 0;
    }
    for (; i < n; i++) if (p[i]) return 0;
    return 1;
}

static void *relay(void *arg) {
    (void)arg;
    static const uint32_t header[4] = {0x55414449u /* IDAU */, 48000, 2, 16};
    struct sockaddr_un a = {.sun_family = AF_UNIX};
    memcpy(a.sun_path, sock_path, sizeof(a.sun_path));
    unlink(sock_path);
    int srv = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (srv < 0 || bind(srv, (struct sockaddr *)&a, sizeof(a)) || listen(srv, 1)) {
        perror("audio socket");
        if (srv >= 0) close(srv);
        return NULL;
    }
    chmod(sock_path, 0600);
    unsigned char buf[CHUNK];
    size_t have = 0;
    int fifo = -1, client = -1;
    for (;;) {
        if (fifo < 0) { /* PulseAudio makes the FIFO when it starts */
            struct stat st;
            if (!stat(fifo_path, &st) && S_ISFIFO(st.st_mode))
                fifo = open(fifo_path, O_RDWR | O_NONBLOCK | O_CLOEXEC);
        }
        struct pollfd p[2] = {{.fd = srv, .events = POLLIN}, {.fd = fifo, .events = POLLIN}};
        if (poll(p, 2, 200) <= 0) continue;
        if (p[0].revents & POLLIN) {
            int c = accept4(srv, NULL, NULL, SOCK_CLOEXEC);
            if (c >= 0) {
                if (client >= 0) close(client);
                client = c;
                if (send_all(client, header, sizeof(header))) { close(client); client = -1; }
            }
        }
        if (!(p[1].revents & (POLLIN | POLLHUP))) continue;
        ssize_t n = read(fifo, buf + have, CHUNK - have);
        if (n == 0 || (n < 0 && errno != EAGAIN && errno != EINTR)) { /* writer gone */
            close(fifo);
            fifo = -1;
            have = 0;
            usleep(200000);
            continue;
        }
        if (n < 0 || (have += (size_t)n) < CHUNK) continue;
        have = 0;
        /* Silence is not sent: it would take Android's audio focus. A slow client loses
         * whole chunks. */
        struct pollfd out = {.fd = client, .events = POLLOUT};
        if (client >= 0 && !silent(buf, CHUNK) && poll(&out, 1, 0) > 0
                && send_all(client, buf, CHUNK)) {
            close(client);
            client = -1;
        }
    }
}

void audio_relay_start(const char *socket_path, const char *fifo) {
    pthread_t t;
    if (strlen(socket_path) >= sizeof(sock_path) || strlen(fifo) >= sizeof(fifo_path)) return;
    strcpy(sock_path, socket_path);
    strcpy(fifo_path, fifo);
    if (!pthread_create(&t, NULL, relay, NULL)) pthread_detach(t);
}
