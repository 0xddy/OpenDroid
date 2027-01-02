// Use Mesa's IOStream and the production ownership functions. No GPU is
// needed to simulate a short-lived thread and its last queue submission.
#include <cassert>
#include <memory>
#include <vector>
#include "gfxstream/guest/IOStream.h"

struct Stream final : gfxstream::guest::IOStream {
    static inline int live = 0;
    Stream() : IOStream(0) { ++live; }
    ~Stream() override { --live; }
    void* allocBuffer(size_t) override { return nullptr; }
    int commitBuffer(size_t) override { return 0; }
    const unsigned char* readFully(void*, size_t) override { return nullptr; }
    const unsigned char* commitBufferAndReadFully(size_t, void*, size_t) override { return nullptr; }
    const unsigned char* read(void*, size_t*) override { return nullptr; }
    int writeFully(const void*, size_t) override { return 0; }
};

struct VkEncoder {
    // Model VkEncoder::Impl's independent reference to the stream.
    Stream* stream;
    explicit VkEncoder(Stream* s) : stream(s) { s->incRef(); }
    ~VkEncoder() { stream->decRef(); }
    uint32_t refCount = 1;
    void incRef();
    bool decRef();
    void flush() {}
    void vkQueueHostSyncGOOGLE(void*, bool, uint32_t, bool) {}
    void vkCommandBufferHostSyncGOOGLE(void*, bool, uint32_t, bool) {}
};

struct GfxStreamVulkanConnection {
    std::unique_ptr<VkEncoder> mVkEnc;
    ~GfxStreamVulkanConnection();
};

struct GfxStreamConnectionManager {
    Stream* mStream = nullptr;
    std::vector<std::unique_ptr<GfxStreamVulkanConnection>> mConnections;
    VkEncoder* open() {
        mStream = new Stream;
        auto& connection = mConnections.emplace_back(std::make_unique<GfxStreamVulkanConnection>());
        connection->mVkEnc = std::make_unique<VkEncoder>(mStream);
        return connection->mVkEnc.get();
    }
    ~GfxStreamConnectionManager();
};

struct goldfish_VkQueue { VkEncoder* lastUsedEncoder; uint32_t sequenceNumber; };
struct goldfish_VkCommandBuffer { VkEncoder* lastUsedEncoder; uint32_t sequenceNumber; };
using VkQueue = goldfish_VkQueue*;
using VkCommandBuffer = goldfish_VkCommandBuffer*;
VkQueue as_goldfish_VkQueue(VkQueue q) { return q; }
VkCommandBuffer as_goldfish_VkCommandBuffer(VkCommandBuffer cb) { return cb; }
struct ResourceTracker {
    bool supportsAsyncQueueSubmit() { return true; }
    uint32_t syncEncodersForCommandBuffer(VkCommandBuffer, VkEncoder*);
    uint32_t syncEncodersForQueue(VkQueue, VkEncoder*);
};

#include "lifetime.inc"

int main() {
    { GfxStreamConnectionManager failed; }
    for (int i = 0; i < 32; ++i) {
        GfxStreamConnectionManager worker;
        worker.open();
        assert(Stream::live == 1);
    }
    assert(Stream::live == 0);
    ResourceTracker tracker;
    auto handoff = [&](auto& object, auto sync) {
        for (int i = 0; i < 3; ++i) {
            GfxStreamConnectionManager worker;
            auto* current = worker.open();
            (tracker.*sync)(&object, current);
            (tracker.*sync)(&object, current);
            assert(object.lastUsedEncoder == current && current->refCount == 2);
            assert(Stream::live == 1);
        }
        // The worker has exited. The remaining owner is the queue or buffer.
        assert(Stream::live == 1 && object.sequenceNumber == 4);
        object.lastUsedEncoder->decRef();
        assert(Stream::live == 0);
    };
    goldfish_VkQueue queue{};
    goldfish_VkCommandBuffer buffer{};
    handoff(queue, &ResourceTracker::syncEncodersForQueue);
    handoff(buffer, &ResourceTracker::syncEncodersForCommandBuffer);
}
