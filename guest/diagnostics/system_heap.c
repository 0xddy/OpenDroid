// Run inside the guest. A visible device node does not prove the allocator
// works through the guest's fd and ioctl path.
#include <fcntl.h>
#include <linux/dma-buf.h>
#include <linux/dma-heap.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <unistd.h>

static bool check_mapping(int fd, size_t len, bool write) {
    void* mapping = mmap(NULL, len, PROT_READ | (write ? PROT_WRITE : 0), MAP_SHARED, fd, 0);
    if (mapping == MAP_FAILED) return false;
    const uint64_t mode = write ? DMA_BUF_SYNC_WRITE : DMA_BUF_SYNC_READ;
    struct dma_buf_sync sync = {.flags = DMA_BUF_SYNC_START | mode};
    bool ok = ioctl(fd, DMA_BUF_IOCTL_SYNC, &sync) == 0;
    if (ok) {
        volatile unsigned char* data = mapping;
        if (write) {
            data[0] = 0x5a;
            data[len - 1] = 0xa5;
        } else {
            ok = data[0] == 0x5a && data[len - 1] == 0xa5;
        }
        sync.flags = DMA_BUF_SYNC_END | mode;
        if (ioctl(fd, DMA_BUF_IOCTL_SYNC, &sync)) ok = false;
    }
    munmap(mapping, len);
    return ok;
}

static bool probe(void) {
    int heap = open("/dev/dma_heap/system", O_RDONLY | O_CLOEXEC);
    if (heap < 0) return false;
    struct dma_heap_allocation_data request = {
        .len = (uint64_t)getpagesize(),
        .fd_flags = O_RDWR | O_CLOEXEC,
    };
    int rc = ioctl(heap, DMA_HEAP_IOCTL_ALLOC, &request);
    close(heap);
    if (rc != 0) return false;
    int fd = (int)request.fd;
    bool ok = fcntl(fd, F_GETFD) == FD_CLOEXEC &&
              check_mapping(fd, request.len, true) && check_mapping(fd, request.len, false);
    close(fd);
    return ok;
}

int main(void) {
    bool ok = probe();
    puts(ok ? "system_heap=1" : "system_heap=0");
    return ok ? 0 : 1;
}
