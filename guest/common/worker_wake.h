#pragma once

#include <cerrno>
#include <cstdint>
#include "completion_port.h"
#include <sys/eventfd.h>
#include <arpa/inet.h>
#include <cstring>
#include <netinet/tcp.h>
#include <sys/socket.h>
#include <unistd.h>

// One reader. Configuration is published before notify(), so a change
// between the worker's predicate check and poll remains readable.
class WorkerWake {
    vine::CompletionPort port_;
    std::vector<pollfd> waiting_;
    int event_ = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
    // Leave a control event queued on interruption. The caller's retry
    // wait consumes it immediately, then rechecks lifecycle and settings.
    bool ready(int fd, short events, int64_t end) {
        waiting_ = {{event_, POLLIN, 0}, {fd, events, 0}};
        for (;;) {
            auto left = end - port_.now();
            if (left <= 0) return false;
            int n = port_.wait(waiting_, static_cast<int>(left));
            if (n < 0 && errno == EINTR) continue;
            return n > 0 && !waiting_[0].revents && (waiting_[1].revents & events);
        }
    }
public:
    WorkerWake() = default;
    WorkerWake(const WorkerWake&) = delete;
    WorkerWake& operator=(const WorkerWake&) = delete;
    ~WorkerWake() { if (event_ >= 0) close(event_); }

    void notify() const {
        const uint64_t one = 1;
        while (write(event_, &one, sizeof one) < 0 && errno == EINTR) {}
    }

    int connect_loopback(int port) {
        const int fd = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
        if (fd < 0) return -1;
        const int one = 1;
        setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
        sockaddr_in address{};
        address.sin_family = AF_INET;
        address.sin_port = htons(port);
        address.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
        if (!connect(fd, reinterpret_cast<sockaddr*>(&address), sizeof(address))) return fd;
        int error = 0;
        socklen_t len = sizeof error;
        if (errno == EINPROGRESS && ready(fd, POLLOUT, port_.now() + 2000) &&
            !getsockopt(fd, SOL_SOCKET, SO_ERROR, &error, &len) && !error) return fd;
        close(fd);
        return -1;
    }

    bool send_request(int fd, const char* data, size_t len) {
        const auto end = port_.now() + 2000;
        while (len) {
            const auto n = send(fd, data, len, MSG_NOSIGNAL);
            if (n < 0 && errno == EINTR) continue;
            if (n < 0 && errno == EAGAIN && ready(fd, POLLOUT, end)) continue;
            if (n <= 0) return false;
            len -= n;
            data += n;
        }
        return true;
    }

    // Read exactly one acknowledgement. A first sample can already be
    // buffered after its newline, so leave the rest for the stream owner.
    ssize_t read_reply(int fd, char* line, size_t cap) {
        const auto end = port_.now() + 5000;
        size_t used = 0;
        while (used + 1 < cap) {
            const auto n = recv(fd, line + used, cap - 1 - used, MSG_PEEK);
            if (n < 0 && errno == EINTR) continue;
            if (n < 0 && errno == EAGAIN && ready(fd, POLLIN, end)) continue;
            if (n <= 0) return -1;
            const auto nl = static_cast<char*>(memchr(line + used, '\n', n));
            const size_t count = nl ? nl - line - used + 1 : static_cast<size_t>(n);
            const auto consumed = recv(fd, line + used, count, 0);
            if (consumed < 0 && errno == EINTR) continue;
            if (consumed <= 0) return -1;
            used += consumed;
            if (line[used - 1] == '\n') {
                line[--used] = 0;
                return static_cast<ssize_t>(used);
            }
        }
        return -1;
    }

    // Returns >0 for data, 0 for control/deadline, <0 for an error.
    int wait(int data = -1, int timeout = -1) {
        waiting_ = {{event_, POLLIN, 0}, {data, POLLIN, 0}};
        if (event_ < 0 && (timeout < 0 || timeout > 200)) timeout = 200;
        const int n = port_.wait(waiting_, timeout);
        if (n <= 0) return n;
        if (!waiting_[0].revents) return 1;
        uint64_t count;
        while (read(event_, &count, sizeof count) < 0 && errno == EINTR) {}
        return 0;
    }
};
