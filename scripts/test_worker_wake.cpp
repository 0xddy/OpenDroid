// Linux test for the same interruptible handshake used by the guest HALs.
#include "worker_wake.h"

#include <cassert>
#include <thread>

int main() {
    int pair[2];
    assert(socketpair(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK, 0, pair) == 0);
    WorkerWake wake;
    char line[16];
    assert(wake.send_request(pair[0], "first\nsecond\n", 13));
    assert(wake.read_reply(pair[1], line, sizeof line) == 5 && !strcmp(line, "first"));
    assert(wake.read_reply(pair[1], line, sizeof line) == 6 && !strcmp(line, "second"));
    std::thread stop([&] {
        assert(wake.send_request(pair[0], "half", 4));
        usleep(10000);
        wake.notify();
    });
    const auto start = vine::CompletionPort::now();
    assert(wake.read_reply(pair[1], line, sizeof line) == -1);
    assert(vine::CompletionPort::now() - start < 1000);
    stop.join();
    assert(wake.wait(-1, 100) == 0);
    close(pair[0]);
    close(pair[1]);
    const int server = socket(AF_INET, SOCK_STREAM, 0);
    assert(server >= 0);
    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    assert(!bind(server, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)));
    socklen_t length = sizeof(addr);
    assert(!getsockname(server, reinterpret_cast<sockaddr*>(&addr), &length));
    assert(!listen(server, 1));
    const int client = wake.connect_loopback(ntohs(addr.sin_port));
    assert(client >= 0);
    const int other = accept(server, nullptr, nullptr);
    assert(other >= 0 && wake.send_request(client, "ok\n", 3));
    assert(wake.wait(other, 100) == 1 && wake.read_reply(other, line, sizeof line) == 2);
    close(other);
    assert(wake.read_reply(client, line, sizeof line) == -1);
    close(client);
    close(server);
}
