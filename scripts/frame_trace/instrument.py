#!/usr/bin/env python3
"""Produce a diagnostic overlay in a separate, disposable checkout."""
import argparse
import difflib
from pathlib import Path
import re
import sys
import tempfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]


def edit(text, *changes):
    for key, replacement in changes:
        if text.count(key) != 1:
            raise ValueError(f"expected one {key!r}, got {text.count(key)}")
        text = text.replace(key, replacement)
    return text


def patch(base, name, content):
    old = (base / name).read_text() if (base / name).exists() else ''
    return ''.join(difflib.unified_diff(old.splitlines(True), content.splitlines(True),
                                        'a/' + name if old else '/dev/null', 'b/' + name))


def mesa(base, header):
    ge = 'src/gfxstream/guest/'
    enc = ge + 'vulkan_enc/'
    out = patch(base, enc + 'od_trace.h', '#define OD_GUEST\n' + header)
    out += patch(base, enc + 'od_sync.h', (HERE / 'od_sync.h').read_text())
    name = 'src/vulkan/runtime/vk_android.c'
    code = edit((base / name).read_text(),
        ('#include "vk_android.h"', '#include "vk_android.h"\n#include "../../gfxstream/guest/vulkan_enc/od_trace.h"'),
        ('   int semaphore_fd = -1, fence_fd = -1;',
         '   od_rec(2, (uintptr_t)image, nativeFenceFd, 0);\n   int semaphore_fd = -1, fence_fd = -1;'),
        ('   if (waitSemaphoreCount == 0) {',
         '   od_rec(3, (uintptr_t)image, waitSemaphoreCount, od_clock(CLOCK_BOOTTIME));\n'
         '   if (waitSemaphoreCount == 0) {'),
        ('   return device->dispatch_table.GetSemaphoreFdKHR(',
         '   result = device->dispatch_table.GetSemaphoreFdKHR('),
        ('&get_fd, pNativeFenceFd);',
         '&get_fd, pNativeFenceFd);\n   od_rec(4, (uintptr_t)image, result, result == VK_SUCCESS ? *pNativeFenceFd : -1);\n'
         '   return result;'))
    out += patch(base, name, code)
    name = enc + 'ResourceTracker.cpp'
    code = edit((base / name).read_text(),
        ('info.hasAnb = (anbInfoPtr != nullptr);',
         '''info.hasAnb = (anbInfoPtr != nullptr);
    if (anbInfoPtr && anbInfoPtr->handle)
        od_rec(1, (uintptr_t)*pImage, mGralloc->getHostHandle((const native_handle_t*)anbInfoPtr->handle), 1);'''),
        ('const uint32_t hostHandle = mGralloc->getHostHandle(ahw);',
         '''const uint32_t hostHandle = mGralloc->getHostHandle(ahw);
        if (dedicatedAllocInfoPtr && dedicatedAllocInfoPtr->image)
            od_rec(1, (uintptr_t)dedicatedAllocInfoPtr->image, hostHandle, 2);'''),
        ('*pFd = (int)osHandle;', '*pFd = (int)osHandle;\n            od_observe(*pFd);'),
        ('*pFd = osHandle;', '*pFd = osHandle;\n            od_observe(*pFd);'),
        ('if (mSyncHelper->wait(fd, 3000) != 0) return VK_ERROR_DEVICE_LOST;',
         '''uint64_t odBefore = od_clock(CLOCK_MONOTONIC);
            if (mSyncHelper->wait(fd, 3000) != 0) return VK_ERROR_DEVICE_LOST;
            if (od_rec(9, odBefore, fd, 0)) od_rec(28, odBefore, fd, od_signal(fd));'''),
        ('cmdBufStream->getWritten(&writtenPtr, &written);',
         'cmdBufStream->getWritten(&writtenPtr, &written);\n        od_rec(25, (uintptr_t)cmdbuf, written, (uintptr_t)queue);'),
        ('flushStagingStreams(context, queue, submitCount, pSubmits);',
         '''OdSpan odSubmit(27, (uintptr_t)queue);
    flushStagingStreams(context, queue, submitCount, pSubmits);'''),
        ('result = acquireSync(syncId, osHandle);',
         '{ OdSpan odAcquire(26, 1); result = acquireSync(syncId, osHandle); }'))
    out += patch(base, name, '#include "od_sync.h"\n' + code)
    name = ge + 'GoldfishAddressSpace/AddressSpaceStream.cpp'
    key = 'AddressSpaceStream::readFully(void *ptr, size_t totalReadSize)\n{'
    out += patch(base, name, '#include "../vulkan_enc/od_trace.h"\n' +
                 edit((base / name).read_text(), (key, key + '\n    OdSpan odRead(6, totalReadSize);')))
    name = enc + 'vkQueueFlushCommandsGOOGLE_encode_impl.cpp.inl'
    key = 'uint32_t seqno = ResourceTracker::nextSeqno();'
    out += patch(base, name, edit((base / name).read_text(), (key, key +
        '\nod_rec(5, seqno, opcode_vkQueueFlushCommandsGOOGLE, packetSize_vkQueueFlushCommandsGOOGLE);')))
    name = 'src/gfxstream/codegen/scripts/cereal/encoder.py'
    seq = '        cgen.stmt("uint32_t seqno; if (queueSubmitWithCommandsEnabled) seqno = ResourceTracker::nextSeqno()")'
    out += patch(base, name, edit((base / name).read_text(),
        ('#include "VkEncoder.cpp.inl"', '#include "od_trace.h"\n#include "VkEncoder.cpp.inl"'),
        ('        def emit_function_impl(cgen):',
         '''        def emit_function_impl(cgen):
            if api.name in ("vkCmdPipelineBarrier", "vkCmdPipelineBarrier2", "vkCmdPipelineBarrier2KHR"):
                pre = "" if api.name == "vkCmdPipelineBarrier" else "pDependencyInfo->"
                cgen.stmt("for (uint32_t i = 0; i < %simageMemoryBarrierCount; ++i) { const auto& b = %spImageMemoryBarriers[i]; od_rec(24, (uintptr_t)commandBuffer, (uintptr_t)b.image, ((uint64_t)b.oldLayout << 32) | (uint32_t)b.newLayout); }" % (pre, pre))'''),
        (seq, seq + '\n        cgen.stmt("if (queueSubmitWithCommandsEnabled) od_rec(5, seqno, opcode_%s, packetSize_%s)" % (api.name,api.name))')))
    return out


def backend(base, header):
    d = 'host/vulkan/'
    out = patch(base, d + 'od_trace.h', header)
    name = d + 'vk_decoder.cpp'
    seq = 'memcpy(&seqno, *readStreamPtrPtr, sizeof(uint32_t));'
    tag = 'od_rec({}, odSequence, opcode, (uintptr_t)processResources);'
    code = edit((base / name).read_text(),
        ('auto* seqnoPtr =', 'uint32_t odSequence = 0;\n        auto* seqnoPtr ='),
        (seq, seq + '\n            odSequence = seqno;\n            ' + tag.format(10)),
        ('VkSnapshotApiCallHandle snapshotApiCallHandle =', tag.format(11) +
         '\n        VkSnapshotApiCallHandle snapshotApiCallHandle ='),
        ('ptr += packetLen;', tag.format(12) + '\n        ptr += packetLen;'))
    out += patch(base, name, '#include "od_trace.h"\n' + code)
    name = d + 'vk_decoder_global_state.cpp'
    dispatch = 'auto result = dispatchVkQueueSubmit(vk, queue, submitCount, pSubmits, usedFence);'
    code = edit((base / name).read_text(),
        ('return completeStaging(device, vk->vkGetFenceStatus(device, fence));',
         '''const auto odStatus = vk->vkGetFenceStatus(device, fence);
        od_rec(13, (uintptr_t)fence, odStatus, (uintptr_t)device);
        return completeStaging(device, odStatus);'''),
        ('std::vector<VkFence> cleanedFences;',
         '''for (uint32_t j = 0; j < fenceCount; ++j)
            od_rec(14, (uintptr_t)pFences[j], 0, (uintptr_t)device);
        std::vector<VkFence> cleanedFences;'''),
        ('destroyFenceLocked(device, deviceDispatch, fence, pAllocator, true);',
         'od_rec(15, (uintptr_t)fence, 0, (uintptr_t)device);\n        destroyFenceLocked(device, deviceDispatch, fence, pAllocator, true);'),
        ('HandleType cb = imageInfo->boundColorBuffer.value();',
         '''HandleType cb = imageInfo->boundColorBuffer.value();
            od_rec(16, cb, getIMBNewLayout(pImageMemoryBarriers[i]), (uintptr_t)cmdBufferInfo);'''),
        ('std::unordered_set<HandleType> acquiredColorBuffers;',
         '''od_rec(17, (uintptr_t)queue, (uintptr_t)fence, submitCount);
        std::unordered_set<HandleType> acquiredColorBuffers;'''),
        ('acquiredColorBuffers.insert(write.boundColorBuffer.value());',
         'acquiredColorBuffers.insert(write.boundColorBuffer.value());\n                                        od_rec(18, write.boundColorBuffer.value(), (uintptr_t)cmdBufferInfo, 0);'),
        ('m_vkEmulation->setColorBufferCurrentLayout(ite.first, ite.second);',
         '''od_rec(19, ite.first, ite.second, (uintptr_t)cmdBufferInfo);
                            m_vkEmulation->setColorBufferCurrentLayout(ite.first, ite.second);'''),
        ('syncStaged(device, true);',
         '''for (auto cb : acquiredColorBuffers) od_rec(20, cb, 0, 0);
        for (auto cb : releasedColorBuffers) od_rec(21, cb, 0, 0);
        syncStaged(device, true);'''),
        (dispatch, 'od_rec(22, (uintptr_t)queue, (uintptr_t)usedFence, 0);\n                ' + dispatch +
         '\n                od_rec(23, (uintptr_t)queue, (uintptr_t)usedFence, result);'))
    return out + patch(base, name, '#include "od_trace.h"\n' + code)


def display(folder, header):
    data = {}
    for name, prefix, key, value in (
        ('wayland/wl_server.cpp', '../', 'seq = sink->gpu_seq();',
         'seq = sink->gpu_seq();\n                od_rec(30, seq, b->gpu_resource, b->id);'),
        ('display_bridge.cpp', '', 'if (!gpu_.present(hdr.gpu_resource,',
         'od_rec(31, seq, hdr.gpu_resource, 0);\n        if (!gpu_.present(hdr.gpu_resource,'),
        ('gpu_presenter.cpp', '', '    a.tx_apply(tx);\n    a.tx_delete(tx);\n    shown_ = true;',
         '''    od_rec(32, seq, resource, od_clock(CLOCK_BOOTTIME));
    a.tx_apply(tx);
    od_rec(33, seq, resource, 0);
    a.tx_delete(tx);
    shown_ = true;''')):
        src = (folder / name).read_text()
        data[name] = f'#include "{prefix}od_trace.h"\n' + edit(src, (key, value))
    key = 'void shown(uint32_t seq, uint64_t ns) {'
    data['gpu_presenter.cpp'] = edit(data['gpu_presenter.cpp'], (key, key + '\n        od_rec(34, seq, ns, 0);'))
    data['od_trace.h'] = header
    return data


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('checkout', type=Path, help='fresh disposable clone including wayondroid')
    parser.add_argument('cache', type=Path)
    args = parser.parse_args()
    fork = args.checkout.resolve() / 'third_party/wayondroid'
    if fork.samefile(ROOT / 'third_party/wayondroid'):
        parser.error('use a separate disposable checkout')
    folder = fork / 'app/src/main/cpp/display'
    if (folder / 'od_trace.h').exists():
        parser.error('already instrumented')
    sys.path.insert(0, str(args.checkout.resolve() / 'scripts'))
    from build_guest_vulkan import prepare_mesa
    from build_gfxstream import prepare_source
    header = (HERE / 'od_trace.h').read_text()
    files = {folder / k: v for k, v in display(folder, header).items()}
    with tempfile.TemporaryDirectory() as tmp:
        guest = prepare_mesa(args.cache.resolve(), Path(tmp))
        host = prepare_source(args.cache.resolve(), Path(tmp))
        files[fork / 'deps/mesa-patches/mesa/12-frame-trace.patch'] = mesa(guest, header)
        files[fork / 'deps/gfxstream-patches/gfxstream/15-frame-trace.patch'] = backend(host, header)
        text = (host / 'host/vulkan/cereal/common/goldfish_vk_marshaling.h').read_text()
        codes = re.findall(r'#define OP_(vk\w+)\s+(\d+)', text)
        (args.checkout / 'opcodes.tsv').write_text(''.join(f'{v}\t{k}\n' for k, v in codes))
    for path, data in files.items():
        path.write_text(data)


if __name__ == '__main__':
    main()
