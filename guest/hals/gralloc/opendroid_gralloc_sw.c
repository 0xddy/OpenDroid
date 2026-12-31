/*
 * opendroid-gralloc-sw.so: Software-mode gralloc0 wrapper extending Waydroid's gralloc.default
 * with memfd-backed HAL_PIXEL_FORMAT_BLOB (JPEG) and HAL_PIXEL_FORMAT_YCbCr_420_888 / YV12
 * buffers + lock_ycbcr(), so standard Android Camera2 preview & JPEG capture work natively
 * even under RendererMode.SOFTWARE (without modifying third_party/wayondroid).
 *
 * - In GPU mode (ro.vendor.vine.gpu=1): delegates transparently to /vendor/lib64/hw/gralloc.vine.so.
 * - In SOFTWARE mode: delegates standard RGB/RAW/Y8 buffers to /vendor/lib64/hw/gralloc.default_real.so
 *   with PAD_ROWS=16 height padding (preserving lavapipe/ANGLE 4x4 block safety), and serves
 *   BLOB / YCbCr_420_888 / YV12 buffers via shared memfd + lock_ycbcr().
 */
#include <dlfcn.h>
#include <errno.h>
#include <limits.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <sys/system_properties.h>
#include <unistd.h>

#define PAD_ROWS 16

#define FMT_BLOB 0x21
#define FMT_YCBCR_420_888 0x23
#define FMT_YV12 0x32315659

#define OD_GRALLOC_MAGIC 0x4F444752u /* "ODGR" */

struct hw_module_t;
struct hw_device_t;

typedef struct hw_module_methods_t {
    int (*open)(const struct hw_module_t*, const char* id, struct hw_device_t** device);
} hw_module_methods_t;

typedef struct hw_module_t {
    uint32_t tag;
    uint16_t module_api_version;
    uint16_t hal_api_version;
    const char* id;
    const char* name;
    const char* author;
    hw_module_methods_t* methods;
    void* dso;
    uint64_t reserved[32 - 7];
} hw_module_t;

typedef struct hw_device_t {
    uint32_t tag;
    uint32_t version;
    struct hw_module_t* module;
    uint64_t reserved[12];
    int (*close)(struct hw_device_t* device);
} hw_device_t;

typedef const void* buffer_handle_t;

struct android_ycbcr {
    void* y;
    void* cb;
    void* cr;
    size_t ystride;
    size_t cstride;
    size_t chroma_step;
    uint32_t reserved[8];
};

typedef struct gralloc_module_t {
    hw_module_t common;
    int (*registerBuffer)(const struct gralloc_module_t*, buffer_handle_t);
    int (*unregisterBuffer)(const struct gralloc_module_t*, buffer_handle_t);
    int (*lock)(const struct gralloc_module_t*, buffer_handle_t, int, int, int, int, int, void**);
    int (*unlock)(const struct gralloc_module_t*, buffer_handle_t);
    int (*perform)(const struct gralloc_module_t*, int, ...);
    int (*lock_ycbcr)(const struct gralloc_module_t*, buffer_handle_t, int, int, int, int, int, struct android_ycbcr*);
    int (*lockAsync)(const struct gralloc_module_t*, buffer_handle_t, int, int, int, int, int, void**, int);
    int (*unlockAsync)(const struct gralloc_module_t*, buffer_handle_t, int*);
    int (*lockAsync_ycbcr)(const struct gralloc_module_t*, buffer_handle_t, int, int, int, int, int,
                           struct android_ycbcr*, int);
    int32_t (*getTransportSize)(const struct gralloc_module_t*, buffer_handle_t, uint32_t*, uint32_t*);
    int32_t (*validateBufferSize)(const struct gralloc_module_t*, buffer_handle_t, uint32_t, uint32_t, int32_t,
                                  int, uint32_t, uint32_t);
    void* reserved_proc[1];
} gralloc_module_t;

typedef struct alloc_device_t {
    hw_device_t common;
    int (*alloc)(struct alloc_device_t*, int w, int h, int format, int usage, buffer_handle_t* handle, int* stride);
    int (*free)(struct alloc_device_t*, buffer_handle_t);
    void (*dump)(struct alloc_device_t*, char*, int);
    void* reserved_proc[7];
} alloc_device_t;

/* native_handle_t header (3 ints) + 1 fd + 9 ints = 52 bytes (distinct from gralloc.default_real's 8 ints) */
typedef struct {
    int version;
    int numFds;
    int numInts;
    int fd;
    uint32_t magic;
    uint32_t format;
    uint32_t width;
    uint32_t height;
    uint32_t stride;
    uint32_t size;
    uint32_t base_lo;
    uint32_t base_hi;
    uint32_t pad;
} od_handle_t;

_Static_assert(sizeof(od_handle_t) == 52, "od_handle_t size check");

#define GRALLOC_HARDWARE_GPU0 "gpu0"

static const gralloc_module_t* g_real = NULL;
static const gralloc_module_t* g_gpu = NULL;
static int g_use_gpu = 0;

typedef struct {
    alloc_device_t base;
    alloc_device_t* real_dev;
} od_alloc_device_t;

static od_handle_t* as_od_handle(buffer_handle_t h) {
    if (!h) return NULL;
    od_handle_t* oh = (od_handle_t*)h;
    if (oh->version == 12 && oh->numFds == 1 && oh->numInts == 9 && oh->magic == OD_GRALLOC_MAGIC) {
        return oh;
    }
    return NULL;
}

static uintptr_t od_get_base(const od_handle_t* oh) {
    return ((uintptr_t)oh->base_hi << 32) | (uintptr_t)oh->base_lo;
}

static void od_set_base(od_handle_t* oh, uintptr_t p) {
    oh->base_lo = (uint32_t)(p & 0xffffffffu);
    oh->base_hi = (uint32_t)(p >> 32);
}

static int od_ensure_mapped(od_handle_t* oh) {
    if (od_get_base(oh)) return 0;
    if (oh->fd < 0 || oh->size == 0) return -EINVAL;
    void* p = mmap(NULL, oh->size, PROT_READ | PROT_WRITE, MAP_SHARED, oh->fd, 0);
    if (p == MAP_FAILED) return -errno;
    od_set_base(oh, (uintptr_t)p);
    return 0;
}

static void od_unmap(od_handle_t* oh) {
    uintptr_t p = od_get_base(oh);
    if (p) {
        munmap((void*)p, oh->size);
        od_set_base(oh, 0);
    }
}

static const gralloc_module_t* load_real(void) {
    if (g_real) return g_real;
    void* dso = dlopen("/vendor/lib64/hw/gralloc.default_real.so", RTLD_NOW);
    if (!dso) return NULL;
    g_real = (const gralloc_module_t*)dlsym(dso, "HMI");
    return g_real;
}

static const gralloc_module_t* load_gpu(void) {
    if (g_gpu) return g_gpu;
    void* dso = dlopen("/vendor/lib64/hw/gralloc.vine.so", RTLD_NOW);
    if (!dso) return NULL;
    g_gpu = (const gralloc_module_t*)dlsym(dso, "HMI");
    return g_gpu;
}

static int alloc_media_buffer(int w, int h, int format, buffer_handle_t* handle, int* stride) {
    if (w <= 0 || h <= 0 || !handle || !stride) return -EINVAL;
    const uint64_t s = format == FMT_BLOB ? (uint64_t)w : ((uint64_t)w + 15u) & ~15ull;
    const uint64_t chroma_rows = ((uint64_t)h + 1u) / 2u;
    uint64_t bytes = s * h;
    if (format == FMT_YV12) {
        const uint64_t chroma_stride = (s / 2u + 15u) & ~15ull;
        bytes += 2u * chroma_stride * chroma_rows;
    } else if (format == FMT_YCBCR_420_888) {
        bytes += s * chroma_rows;
    } else if (format != FMT_BLOB) {
        return -EINVAL;
    }
    // Sizes travel through a 32-bit native_handle field. Round in wide
    // arithmetic so that a large request cannot yield an undersized mapping.
    const uint64_t page = (uint64_t)getpagesize();
    const uint64_t sz = (bytes + page - 1u) & ~(page - 1u);
    if (sz > UINT32_MAX || s > INT_MAX) return -EOVERFLOW;
    int fd = (int)syscall(__NR_memfd_create, "gralloc-buf", 1u /* MFD_CLOEXEC */);
    if (fd < 0) return -errno;
    if (ftruncate(fd, (off_t)sz) != 0) {
        int e = -errno;
        close(fd);
        return e;
    }
    od_handle_t* oh = (od_handle_t*)calloc(1, sizeof(*oh));
    if (!oh) {
        close(fd);
        return -ENOMEM;
    }
    oh->version = 12;
    oh->numFds = 1;
    oh->numInts = 9;
    oh->fd = fd;
    oh->magic = OD_GRALLOC_MAGIC;
    oh->format = (uint32_t)format;
    oh->width = (uint32_t)w;
    oh->height = (uint32_t)h;
    oh->stride = s;
    oh->size = sz;
    *handle = oh;
    *stride = (int)s;
    return 0;
}

static int sw_alloc(alloc_device_t* dev, int w, int h, int format, int usage, buffer_handle_t* handle, int* stride) {
    if (format == FMT_BLOB || format == FMT_YCBCR_420_888 || format == FMT_YV12) {
        return alloc_media_buffer(w, h, format, handle, stride);
    }
    od_alloc_device_t* od = (od_alloc_device_t*)dev;
    if (w <= 0 || h <= 0 || h > INT_MAX - (PAD_ROWS - 1)) return -EINVAL;
    int padded_h = (h + PAD_ROWS - 1) / PAD_ROWS * PAD_ROWS;
    return od->real_dev->alloc(od->real_dev, w, padded_h, format, usage, handle, stride);
}

static int sw_free(alloc_device_t* dev, buffer_handle_t handle) {
    od_handle_t* oh = as_od_handle(handle);
    if (oh) {
        od_unmap(oh);
        if (oh->fd >= 0) close(oh->fd);
        free(oh);
        return 0;
    }
    od_alloc_device_t* od = (od_alloc_device_t*)dev;
    return od->real_dev->free(od->real_dev, handle);
}

static int sw_close(hw_device_t* dev) {
    od_alloc_device_t* od = (od_alloc_device_t*)dev;
    int r = 0;
    if (od->real_dev && od->real_dev->common.close) {
        r = od->real_dev->common.close(&od->real_dev->common);
    }
    free(od);
    return r;
}

static int shim_open(const hw_module_t* module, const char* id, hw_device_t** device) {
    if (g_use_gpu) {
        const gralloc_module_t* g = load_gpu();
        return g ? g->common.methods->open(&g->common, id, device) : -ENODEV;
    }
    const gralloc_module_t* rmod = load_real();
    if (!rmod) return -ENODEV;
    if (strcmp(id, GRALLOC_HARDWARE_GPU0) != 0) {
        return rmod->common.methods->open(&rmod->common, id, device);
    }
    hw_device_t* inner = NULL;
    int rc = rmod->common.methods->open(&rmod->common, id, &inner);
    if (rc != 0 || !inner) return rc ? rc : -ENODEV;

    od_alloc_device_t* od = (od_alloc_device_t*)calloc(1, sizeof(*od));
    if (!od) {
        inner->close(inner);
        return -ENOMEM;
    }
    od->base.common.tag = 0x48574454u; /* HARDWARE_DEVICE_TAG */
    od->base.common.version = inner->version;
    od->base.common.module = (hw_module_t*)module;
    od->base.common.close = sw_close;
    od->base.alloc = sw_alloc;
    od->base.free = sw_free;
    od->real_dev = (alloc_device_t*)inner;
    *device = &od->base.common;
    return 0;
}

static int shim_register(const gralloc_module_t* m, buffer_handle_t h) {
    (void)m;
    if (g_use_gpu) {
        const gralloc_module_t* g = load_gpu();
        return g ? g->registerBuffer(g, h) : -ENODEV;
    }
    od_handle_t* oh = as_od_handle(h);
    if (oh) {
        od_set_base(oh, 0);
        return 0;
    }
    const gralloc_module_t* r = load_real();
    return r ? r->registerBuffer(r, h) : -ENODEV;
}

static int shim_unregister(const gralloc_module_t* m, buffer_handle_t h) {
    (void)m;
    if (g_use_gpu) {
        const gralloc_module_t* g = load_gpu();
        return g ? g->unregisterBuffer(g, h) : -ENODEV;
    }
    od_handle_t* oh = as_od_handle(h);
    if (oh) {
        od_unmap(oh);
        return 0;
    }
    const gralloc_module_t* r = load_real();
    return r ? r->unregisterBuffer(r, h) : -ENODEV;
}

static int shim_lock(const gralloc_module_t* m, buffer_handle_t h, int usage, int l, int t, int w, int hh,
                     void** vaddr) {
    (void)m;
    if (g_use_gpu) {
        const gralloc_module_t* g = load_gpu();
        return g ? g->lock(g, h, usage, l, t, w, hh, vaddr) : -ENODEV;
    }
    od_handle_t* oh = as_od_handle(h);
    if (oh) {
        int rc = od_ensure_mapped(oh);
        if (rc == 0 && vaddr) *vaddr = (void*)od_get_base(oh);
        return rc;
    }
    const gralloc_module_t* r = load_real();
    return r ? r->lock(r, h, usage, l, t, w, hh, vaddr) : -ENODEV;
}

static int shim_lock_ycbcr(const gralloc_module_t* m, buffer_handle_t h, int usage, int l, int t, int w, int hh,
                           struct android_ycbcr* out) {
    (void)m;
    if (g_use_gpu) {
        const gralloc_module_t* g = load_gpu();
        return (g && g->lock_ycbcr) ? g->lock_ycbcr(g, h, usage, l, t, w, hh, out) : -EINVAL;
    }
    od_handle_t* oh = as_od_handle(h);
    if (!oh || !out || (oh->format != FMT_YV12 && oh->format != FMT_YCBCR_420_888)) return -EINVAL;
    int rc = od_ensure_mapped(oh);
    if (rc != 0) return rc;
    uint8_t* y = (uint8_t*)od_get_base(oh);
    memset(out, 0, sizeof(*out));
    out->y = y;
    out->ystride = oh->stride;
    if (oh->format == FMT_YV12) {
        uint32_t cs = (oh->stride / 2u + 15u) & ~15u;
        out->cr = y + (size_t)oh->stride * oh->height;
        out->cb = y + (size_t)oh->stride * oh->height + (size_t)cs * ((oh->height + 1u) / 2u);
        out->cstride = cs;
        out->chroma_step = 1;
    } else {
        /* NV12 semi-planar layout (Y followed by interleaved Cb/Cr) */
        out->cb = y + (size_t)oh->stride * oh->height;
        out->cr = y + (size_t)oh->stride * oh->height + 1;
        out->cstride = oh->stride;
        out->chroma_step = 2;
    }
    return 0;
}

static int shim_unlock(const gralloc_module_t* m, buffer_handle_t h) {
    (void)m;
    if (g_use_gpu) {
        const gralloc_module_t* g = load_gpu();
        return g ? g->unlock(g, h) : -ENODEV;
    }
    od_handle_t* oh = as_od_handle(h);
    if (oh) return 0;
    const gralloc_module_t* r = load_real();
    return r ? r->unlock(r, h) : -ENODEV;
}

static int shim_perform(const gralloc_module_t* m, int op, ...) {
    (void)m;
    const gralloc_module_t* target = g_use_gpu ? load_gpu() : load_real();
    if (!target || !target->perform) return -EINVAL;
    va_list ap;
    va_start(ap, op);
    intptr_t a[6];
    for (int i = 0; i < 6; ++i) a[i] = va_arg(ap, intptr_t);
    va_end(ap);
    return target->perform(target, op, a[0], a[1], a[2], a[3], a[4], a[5]);
}

static hw_module_methods_t g_methods = { shim_open };

__attribute__((visibility("default"))) gralloc_module_t HMI = {
    .common = {
        .tag = 0x48574d54u, /* HARDWARE_MODULE_TAG */
        .module_api_version = 2, /* GRALLOC_MODULE_API_VERSION_0_2 (lock_ycbcr) */
        .hal_api_version = 0,
        .id = "gralloc",
        .name = "Android software gralloc",
        .author = "Android",
        .methods = &g_methods,
    },
    .registerBuffer = shim_register,
    .unregisterBuffer = shim_unregister,
    .lock = shim_lock,
    .unlock = shim_unlock,
    .lock_ycbcr = shim_lock_ycbcr,
};

__attribute__((constructor)) static void od_gralloc_init(void) {
    char v[PROP_VALUE_MAX] = "";
    if (__system_property_get("ro.vendor.vine.gpu", v) > 0 && strcmp(v, "1") == 0) {
        g_use_gpu = 1;
        const gralloc_module_t* g = load_gpu();
        if (g) {
            HMI.perform = g->perform ? shim_perform : NULL;
        }
        return;
    }
    const gralloc_module_t* r = load_real();
    if (r) {
        HMI.perform = r->perform ? shim_perform : NULL;
    }
}
