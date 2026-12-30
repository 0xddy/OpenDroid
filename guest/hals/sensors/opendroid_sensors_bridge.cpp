// OpenDroid Guest Sensors Bridge Client (BridgeWireProtocol v1)
// Reference C++ component for replacing the stock stub android.hardware.sensors@1.0-service.waydroid
// in rebuildable vendor image patches (docs/OpenDroid-DEV.md §5 & §7).
//
// Connects to the per-run loopback endpoint advertised in /data/local/tmp/opendroid-hw-bridge.json,
// sends an OPEN request for MOTION_SENSORS at 50 Hz, and parses incoming MOTION JSON lines
// preserving raw SensorEvent.timestamp nanoseconds and device coordinate axes.

#include <arpa/inet.h>
#include <netinet/in.h>
#include <sys/socket.h>
#include <unistd.h>

#include <cstdio>
#include <cstring>
#include <fstream>
#include <iostream>
#include <sstream>
#include <string>

namespace opendroid::guest {

struct BridgeDescriptor {
    int port = 0;
    std::string run_id;
};

static bool extract_json_string(const std::string& json, const std::string& key, std::string& out) {
    const std::string needle = "\"" + key + "\":\"";
    auto pos = json.find(needle);
    if (pos == std::string::npos) return false;
    pos += needle.size();
    auto end = json.find('"', pos);
    if (end == std::string::npos) return false;
    out = json.substr(pos, end - pos);
    return true;
}

static bool extract_json_int(const std::string& json, const std::string& key, int& out) {
    const std::string needle = "\"" + key + "\":";
    auto pos = json.find(needle);
    if (pos == std::string::npos) return false;
    pos += needle.size();
    out = std::atoi(json.c_str() + pos);
    return out > 0;
}

bool read_bridge_descriptor(const std::string& path, BridgeDescriptor& out) {
    std::ifstream ifs(path);
    if (!ifs.is_open()) return false;
    std::stringstream ss;
    ss << ifs.rdbuf();
    const std::string body = ss.str();
    return extract_json_int(body, "port", out.port) &&
           extract_json_string(body, "runId", out.run_id);
}

int connect_motion_stream(const BridgeDescriptor& desc, int requested_rate_hz) {
    int fd = ::socket(AF_INET, SOCK_STREAM, 0);
    if (fd < 0) return -1;

    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_port = htons(static_cast<uint16_t>(desc.port));
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);

    if (::connect(fd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0) {
        ::close(fd);
        return -1;
    }

    std::ostringstream open_msg;
    open_msg << "{\"version\":1,\"type\":\"OPEN\",\"runId\":\"" << desc.run_id
             << "\",\"channel\":\"MOTION_SENSORS\",\"requestedRateHz\":" << requested_rate_hz << "}\n";
    const std::string payload = open_msg.str();
    if (::send(fd, payload.data(), payload.size(), 0) != static_cast<ssize_t>(payload.size())) {
        ::close(fd);
        return -1;
    }
    return fd;
}

}  // namespace opendroid::guest
