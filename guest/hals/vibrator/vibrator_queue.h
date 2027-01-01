#pragma once

#include "../../common/bridge_client.h"
#include "completion_port.h"
#include <atomic>
#include <string>
#include <deque>
#include <mutex>
#include <sys/eventfd.h>
#include <thread>

// One service-lifetime owner of the loopback connection and callback timers.
// Binder callers never sleep, connect, or hold a lock across I/O.
class VibratorQueue {
    using Port = vine::CompletionPort;
    struct Command {
        const char* action;
        int duration, amplitude, effect;
        std::function<void()> complete;
    };
    std::mutex lock_;
    std::deque<Command> queued_;
    std::atomic<unsigned> outstanding_{0};
    int wake_ = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    int socket_ = -1;
    int64_t expires_ = 0;
    std::string pending_;
    hw_bridge_desc_t peer_{};

    void disconnect() {
        if (socket_ >= 0) close(socket_);
        socket_ = -1;
        pending_.clear();
        expires_ = 0;
    }

    void queue_write(const Command& command) {
        if (socket_ < 0) {
            if (!hw_read_bridge_descriptor(&peer_)) return;
            socket_ = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
            if (socket_ < 0) return;
            sockaddr_in addr{};
            addr.sin_family = AF_INET;
            addr.sin_port = htons(peer_.port);
            addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
            if (connect(socket_, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) && errno != EINPROGRESS) {
                disconnect();
                return;
            }
        }
        char line[512];
        int n = snprintf(line, sizeof line,
            "{\"version\":1,\"type\":\"VIBRATOR\",\"runId\":\"%s\","
            "\"params\":{\"action\":\"%s\",\"durationMs\":\"%d\",\"amplitude\":\"%d\",\"effect\":\"%d\"}}\n",
            peer_.run_id, command.action, command.duration, command.amplitude, command.effect);
        if (n <= 0 || n >= (int)sizeof line) return;
        if (pending_.size() + n > 64 * 1024) {
            disconnect();
            return;
        }
        if (pending_.empty()) expires_ = Port::now() + 2000;
        pending_.append(line, n);
    }

public:
    bool submit(const char* action, int ms, int amplitude, int effect, std::function<void()> done = {}) {
        if (wake_ < 0) return false;
        {
            std::lock_guard<std::mutex> guard(lock_);
            // Reserve one slot for an explicit stop.
            if (outstanding_.load() >= (ms == 0 ? 65u : 64u)) return false;
            ++outstanding_;
            queued_.push_back({action, ms, amplitude, effect, std::move(done)});
        }
        const uint64_t one = 1;
        while (write(wake_, &one, sizeof one) < 0 && errno == EINTR) {}
        return true;
    }

    void run() {
        Port port;
        std::vector<pollfd> wait;
        for (;;) {
            wait = {{wake_, POLLIN, 0}, {socket_, (short)(POLLIN | (pending_.empty() ? 0 : POLLOUT)), 0}};
            int ms = expires_ ? (int)std::max<int64_t>(0, expires_ - Port::now()) : -1;
            if (port.wait(wait, ms) < 0) {
                if (errno == EINTR) continue;
                break;
            }
            const short events = wait[1].revents;
            if (events & (POLLERR | POLLHUP) || (expires_ && expires_ <= Port::now())) disconnect();
            if (socket_ >= 0 && (events & POLLIN)) {
                char acks[4096];
                auto n = recv(socket_, acks, sizeof acks, 0);
                if (!n || (n < 0 && errno != EAGAIN && errno != EINTR)) disconnect();
            }
            if (socket_ >= 0 && (events & POLLOUT)) {
                auto n = send(socket_, pending_.data(), pending_.size(), MSG_NOSIGNAL);
                if (n > 0) pending_.erase(0, n);
                else if (errno != EINTR && errno != EAGAIN) disconnect();
                if (pending_.empty()) expires_ = 0;
            }
            if (!wait[0].revents) continue;
            uint64_t count;
            (void)!read(wake_, &count, sizeof count);
            std::deque<Command> batch;
            {
                std::lock_guard<std::mutex> guard(lock_);
                batch.swap(queued_);
            }
            for (auto& command : batch) {
                queue_write(command);
                if (!command.complete) { --outstanding_; continue; }
                port.at(Port::now() + std::clamp(command.duration, 0, 10000),
                        [this, done = std::move(command.complete)] { done(); --outstanding_; });
            }
        }
        disconnect();
    }
};
