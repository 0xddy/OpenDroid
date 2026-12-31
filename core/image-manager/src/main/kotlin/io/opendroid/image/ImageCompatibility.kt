package io.opendroid.image

import io.opendroid.engine.api.EngineErrorCode
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** Old manifests default to 4 KB at deserialization. An explicitly invalid list is never a fallback. */
fun List<Int>.isValidPageSizeDeclaration(): Boolean =
    size in 1..ImageCompatibility.supportedPageSizes.size &&
        all { it in ImageCompatibility.supportedPageSizes } && distinct().size == size

fun List<Int>.supportsPageSize(hostBytes: Int): Boolean =
    hostBytes in this && isValidPageSizeDeclaration()

object ImageCompatibility {
    const val PAGE_4K = 4096
    const val PAGE_16K = 16384
    val supportedPageSizes = setOf(PAGE_4K, PAGE_16K)

    fun pageSizeError(pageSizes: List<Int>, hostBytes: Int): String? = when {
        hostBytes !in supportedPageSizes -> "无法使用当前宿主页大小（$hostBytes 字节），仅支持 4 KB 或 16 KB。"
        !pageSizes.isValidPageSizeDeclaration() -> "镜像的 pageSizes 声明无效，请检查 manifest.json。"
        hostBytes !in pageSizes -> {
            val supported = pageSizes.joinToString("、") { "${it / 1024} KB" }
            "镜像仅支持 $supported 页，本机需要 ${hostBytes / 1024} KB 兼容镜像。已保留原文件。"
        }
        else -> null
    }

    /** The runtime always verifies both binaries after extraction. Only preflight can defer a missing APEX linker. */
    fun verifyGuestElf(instanceDir: File, hostBytes: Int, preflight: Boolean = false) {
        if (hostBytes == PAGE_4K) return
        require(hostBytes == PAGE_16K)
        val work = instanceDir.toPath().resolve("rootless")
        val root = work.resolve("rootfs")
        for (name in listOf("system/bin/init", "system/bin/linker64")) {
            try {
                if (!Files.isDirectory(work, NOFOLLOW_LINKS) || !Files.isDirectory(root, NOFOLLOW_LINKS)) {
                    throw IOException("根文件系统无效")
                }
                val file = resolveGuestPath(root, name)
                if (preflight && name == "system/bin/linker64" &&
                    file == root.resolve("system/apex/com.android.runtime/bin/linker64") &&
                    Files.notExists(file, NOFOLLOW_LINKS) &&
                    Files.isDirectory(work.resolve("apex.pending"), NOFOLLOW_LINKS)
                ) continue
                if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) throw IOException("文件不存在")
                RandomAccessFile(file.toFile(), "r").use { verifyArm64(it, hostBytes.toLong()) }
            } catch (e: IOException) {
                throw ImageException(
                    EngineErrorCode.INSTANCE_INCOMPATIBLE,
                    "/$name 无法通过 16 KB 页校验（${e.message ?: "ELF 文件损坏"}）。请使用 16 KB 对齐的 ARM64 镜像，原文件已保留。",
                )
            }
        }
    }

    // Guest absolute links (notably /apex/...) must never resolve against the host's /.
    private fun resolveGuestPath(root: Path, name: String): Path {
        val pending = ArrayDeque(name.split('/'))
        var current = root
        var links = 0
        while (pending.isNotEmpty()) {
            val part = pending.removeFirst()
            when (part) {
                "", "." -> continue
                ".." -> {
                    if (current == root) throw IOException("链接超出镜像目录")
                    current = current.parent
                    continue
                }
            }
            val next = current.resolve(part)
            if (Files.isSymbolicLink(next)) {
                if (++links > 40) throw IOException("符号链接过多")
                val target = Files.readSymbolicLink(next)
                if (target.isAbsolute) current = root
                target.toString().split('/').asReversed().forEach { pending.addFirst(it) }
            } else if (next == root.resolve("apex/com.android.runtime") && Files.notExists(next, NOFOLLOW_LINKS)) {
                // On first boot prepare_rootfs has not yet linked flattened APEX directories.
                current = root
                pending.addFirst("com.android.runtime")
                pending.addFirst("apex")
                pending.addFirst("system")
            } else {
                current = next
            }
        }
        return current
    }

    private fun verifyArm64(file: RandomAccessFile, page: Long) {
        val size = file.length()
        if (size < 64) throw IOException("ELF 文件头不完整")
        val header = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
        file.readFully(header.array())
        if (header.getInt(0) != 0x464c457f || header.get(4).toInt() != 2 || header.get(5).toInt() != 1 ||
            header.getShort(16).toInt() !in 2..3 || header.getShort(18).toInt() != 183 ||
            header.getShort(52).toInt() != 64 || header.getShort(54).toInt() != 56
        ) throw IOException("非 ARM64 ELF64 文件")
        val offset = header.getLong(32)
        val count = header.getShort(56).toInt()
        if (count !in 1..1024 || offset < 64 || offset > size - count * 56L) {
            throw IOException("ELF 程序头表无效")
        }
        val ph = ByteBuffer.allocate(56).order(ByteOrder.LITTLE_ENDIAN)
        file.seek(offset)
        var hasLoad = false
        repeat(count) {
            file.readFully(ph.array())
            if (ph.getInt(0) != 1) return@repeat // PT_LOAD
            val start = ph.getLong(8)
            val address = ph.getLong(16)
            val length = ph.getLong(32)
            val align = ph.getLong(48)
            if (length < 0 || start < 0 || start > size - length || ph.getLong(40) < length) {
                throw IOException("PT_LOAD 范围无效")
            }
            if (align < page || align and (align - 1) != 0L || (start xor address) and (page - 1) != 0L) {
                throw IOException("PT_LOAD 对齐不兼容，p_align=$align")
            }
            hasLoad = true
        }
        if (!hasLoad) throw IOException("缺少 PT_LOAD 段")
    }
}
