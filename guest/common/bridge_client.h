/*
 * Guest Hardware Bridge Client Helper (GPL-3.0)
 *
 * Reads the loopback hardware bridge descriptor from /data/vendor/.hw_bridge
 * (neutral internal path with zero container/vendor naming fingerprints) and provides
 * IPv4 127.0.0.1 TCP I/O and minimal JSON extraction utilities.
 */
#ifndef GUEST_BRIDGE_CLIENT_H
#define GUEST_BRIDGE_CLIENT_H

#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <unistd.h>

#define HW_BRIDGE_DESCRIPTOR_PATH "/data/vendor/.hw_bridge"

typedef struct {
    int version;
    int port;
    int camera_port;
    bool motion_enabled;
    bool location_enabled;
    char instance_id[128];
    char run_id[128];
} hw_bridge_desc_t;

static inline bool hw_json_extract_string(const char *json, const char *key, char *out, size_t out_sz) {
    if (!json || !key || !out || out_sz == 0) return false;
    char pat[128];
    int n = snprintf(pat, sizeof(pat), "\"%s\"", key);
    if (n <= 0 || (size_t)n >= sizeof(pat)) return false;
    const char *p = strstr(json, pat);
    if (!p) return false;
    p += n;
    while (*p == ' ' || *p == '\t' || *p == ':') ++p;
    if (*p != '"') return false;
    ++p;
    size_t i = 0;
    while (*p && *p != '"' && i + 1 < out_sz) {
        if (*p == '\\' && p[1]) {
            ++p;
            switch (*p) {
                case 'n': out[i++] = '\n'; break;
                case 'r': out[i++] = '\r'; break;
                case 't': out[i++] = '\t'; break;
                default: out[i++] = *p; break;
            }
        } else {
            out[i++] = *p;
        }
        ++p;
    }
    out[i] = '\0';
    return *p == '"';
}

static inline bool hw_json_extract_int64(const char *json, const char *key, int64_t *out) {
    if (!json || !key || !out) return false;
    char pat[128];
    int n = snprintf(pat, sizeof(pat), "\"%s\"", key);
    if (n <= 0 || (size_t)n >= sizeof(pat)) return false;
    const char *p = strstr(json, pat);
    if (!p) return false;
    p += n;
    while (*p == ' ' || *p == '\t' || *p == ':') ++p;
    char *end = NULL;
    long long v = strtoll(p, &end, 10);
    if (end == p) return false;
    *out = (int64_t)v;
    return true;
}

static inline bool hw_json_extract_double(const char *json, const char *key, double *out) {
    if (!json || !key || !out) return false;
    char pat[128];
    int n = snprintf(pat, sizeof(pat), "\"%s\"", key);
    if (n <= 0 || (size_t)n >= sizeof(pat)) return false;
    const char *p = strstr(json, pat);
    if (!p) return false;
    p += n;
    while (*p == ' ' || *p == '\t' || *p == ':') ++p;
    char *end = NULL;
    double v = strtod(p, &end);
    if (end == p) return false;
    *out = v;
    return true;
}

static inline bool hw_json_extract_bool(const char *json, const char *key, bool *out) {
    if (!json || !key || !out) return false;
    char pat[128];
    int n = snprintf(pat, sizeof(pat), "\"%s\"", key);
    if (n <= 0 || (size_t)n >= sizeof(pat)) return false;
    const char *p = strstr(json, pat);
    if (!p) return false;
    p += n;
    while (*p == ' ' || *p == '\t' || *p == ':') ++p;
    if (strncmp(p, "true", 4) == 0) {
        *out = true;
        return true;
    }
    if (strncmp(p, "false", 5) == 0) {
        *out = false;
        return true;
    }
    return false;
}

static inline bool hw_read_bridge_descriptor(hw_bridge_desc_t *desc) {
    if (!desc) return false;
    memset(desc, 0, sizeof(*desc));
    int fd = open(HW_BRIDGE_DESCRIPTOR_PATH, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    char buf[2048];
    ssize_t n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    if (n <= 0) return false;
    buf[n] = '\0';

    int64_t ver = 0, port = 0, cam_port = 0;
    if (!hw_json_extract_int64(buf, "version", &ver) || ver != 1) return false;
    if (!hw_json_extract_int64(buf, "port", &port) || port <= 0 || port > 65535) return false;
    if (!hw_json_extract_string(buf, "runId", desc->run_id, sizeof(desc->run_id)) || desc->run_id[0] == '\0') {
        return false;
    }
    hw_json_extract_string(buf, "instanceId", desc->instance_id, sizeof(desc->instance_id));
    if (hw_json_extract_int64(buf, "cameraPort", &cam_port) && cam_port > 0 && cam_port <= 65535) {
        desc->camera_port = (int)cam_port;
    }
    // Older descriptors have no hints. Authorization always happens on OPEN.
    desc->motion_enabled = desc->location_enabled = true;
    hw_json_extract_bool(buf, "motionEnabled", &desc->motion_enabled);
    hw_json_extract_bool(buf, "locationEnabled", &desc->location_enabled);
    desc->version = (int)ver;
    desc->port = (int)port;
    return true;
}

static inline int hw_connect_loopback(int port, int rcv_timeout_sec, int snd_timeout_sec) {
    if (port <= 0 || port > 65535) return -1;
    int fd = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;

    int one = 1;
    setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
    if (rcv_timeout_sec > 0) {
        struct timeval tv = { .tv_sec = rcv_timeout_sec, .tv_usec = 0 };
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    }
    if (snd_timeout_sec > 0) {
        struct timeval tv = { .tv_sec = snd_timeout_sec, .tv_usec = 0 };
        setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
    }

    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_port = htons((uint16_t)port);
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);

    if (connect(fd, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
        close(fd);
        return -1;
    }
    return fd;
}

static inline bool hw_write_all(int fd, const void *buf, size_t len) {
    const uint8_t *p = (const uint8_t *)buf;
    size_t sent = 0;
    while (sent < len) {
        ssize_t w = send(fd, p + sent, len - sent, MSG_NOSIGNAL);
        if (w < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (w == 0) return false;
        sent += (size_t)w;
    }
    return true;
}

static inline bool hw_read_exact(int fd, void *buf, size_t len) {
    uint8_t *p = (uint8_t *)buf;
    size_t got = 0;
    while (got < len) {
        ssize_t r = recv(fd, p + got, len - got, 0);
        if (r < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (r == 0) return false;
        got += (size_t)r;
    }
    return true;
}

static inline ssize_t hw_read_line(int fd, char *buf, size_t cap) {
    if (!buf || cap < 2) return -1;
    size_t n = 0;
    while (n + 1 < cap) {
        // Consume only this line. The next record can already be a binary frame.
        ssize_t r = recv(fd, buf + n, cap - 1 - n, MSG_PEEK);
        if (r < 0 && errno == EINTR) continue;
        if (r < 0) return -1;
        if (r == 0) break;
        char* end = (char*)memchr(buf + n, '\n', (size_t)r);
        size_t count = end ? (size_t)(end - buf - n) + 1 : (size_t)r;
        if (!hw_read_exact(fd, buf + n, count)) return -1;
        n += count;
        if (end) {
            --n;
            if (n && buf[n-1] == '\r') --n;
            break;
        }
    }
    buf[n] = '\0';
    return (ssize_t)n;
}

#endif // GUEST_BRIDGE_CLIENT_H
