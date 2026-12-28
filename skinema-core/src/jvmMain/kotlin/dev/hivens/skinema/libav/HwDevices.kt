package dev.hivens.skinema.libav

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.nio.file.Files
import java.nio.file.Path

/**
 * Opens the graphics card where nobody named one.
 *
 * Over VAAPI FFmpeg takes the first render node there is and stops at it,
 * whether or not a driver answers behind it. The nodes are numbered in the order
 * the kernel loaded its drivers, so on a machine with two cards the first can be
 * one without VAAPI, as NVIDIA's own driver is, and every file was decoded on the
 * CPU beside a card that would have taken it. So where the default does not open,
 * the nodes are asked one by one.
 */
internal object HwDevices {

    /** Opens a device of [type] into [out]. The answer is FFmpeg's, negative where no card opens. */
    fun open(arena: Arena, out: MemorySegment, type: Int): Int =
        openFirst({ if (type == LibavAbi.AV_HWDEVICE_TYPE_VAAPI) renderNodes() else emptyList() }) { node ->
            Libav.avHwdeviceCtxCreate(out, type, node?.let { arena.allocateFrom(it) } ?: MemorySegment.NULL)
        }

    /**
     * What [open] answers for the default, which is null, or for the first of
     * [nodes] that opens after it. Where none does the default's answer stands,
     * since that is the card the system would have used.
     */
    internal fun openFirst(nodes: () -> List<String>, open: (String?) -> Int): Int {
        val default = open(null)
        if (default >= 0) return default
        return nodes().firstNotNullOfOrNull { node -> open(node).takeIf { it >= 0 } } ?: default
    }

    /** The render nodes in [folder] by their number. None where there is no such folder. */
    internal fun renderNodes(folder: Path = Path.of("/dev/dri")): List<String> = runCatching {
        Files.list(folder).use { found ->
            found.toList()
                .mapNotNull { node -> RENDER_NODE.matchEntire(node.fileName.toString())?.let { it.groupValues[1].toInt() to node } }
                .sortedBy { it.first }
                .map { it.second.toString() }
        }
    }.getOrDefault(emptyList())

    private val RENDER_NODE = Regex("renderD(\\d{1,9})")
}
