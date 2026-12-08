package com.hozinking.stbflasher

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Parser format image Amlogic aml_upgrade_package.img.
 *
 * Header (64 byte, little-endian):
 *   crc u32, version u32, magic u32 (0x27B51956), size u64,
 *   item_align_size u32, item_num u32, reserve 36 byte.
 * Item info v1 (128 byte): id, file_type, cur_offset, offset_in_img,
 *   size, main_type[32], sub_type[32], verify u32, is_backup u16,
 *   backup_id u16, reserve 24.
 * Item info v2 (576 byte): main_type[256], sub_type[256], sisanya sama.
 *
 * file_type: 0x00 = normal, 0xFE = sparse.
 * Image ADNL kalau ada item ('aml','usb_flow'), selain itu OPTIMUS.
 */
class AmlImage(private val file: File) {
    val version: Int
    val itemCount: Int
    val items: List<AmlItem>

    init {
        RandomAccessFile(file, "r").use { raf ->
            val head = ByteArray(64)
            if (raf.read(head) != 64) throw IllegalArgumentException("File terlalu kecil untuk header Amlogic")
            val hb = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
            hb.int // crc
            version = hb.int
            val magic = hb.int
            if (magic != MAGIC) throw IllegalArgumentException(
                "Magic tidak cocok: 0x${magic.toUInt().toString(16)} (bukan image Amlogic)"
            )
            hb.long // size
            hb.int // item_align_size
            itemCount = hb.int
            if (itemCount <= 0 || itemCount > 4096) throw IllegalArgumentException(
                "Jumlah item tidak masuk akal: $itemCount"
            )
            val parsed = ArrayList<AmlItem>(itemCount)
            repeat(itemCount) { index ->
                val infoSize = if (version == 1) 128 else if (version == 2) 576 else
                    throw IllegalArgumentException("Versi image tidak dikenal: $version")
                val info = ByteArray(infoSize)
                if (raf.read(info) != infoSize) throw IllegalArgumentException(
                    "Item $index terpotong"
                )
                val ib = ByteBuffer.wrap(info).order(ByteOrder.LITTLE_ENDIAN)
                val id = ib.int
                val fileType = ib.int
                ib.long // cur_offset
                val offsetInImg = ib.long
                val size = ib.long
                val mainLen = if (version == 1) 32 else 256
                val subLen = if (version == 1) 32 else 256
                val mainRaw = ByteArray(mainLen).also { ib.get(it) }
                val subRaw = ByteArray(subLen).also { ib.get(it) }
                val verify = ib.int
                val main = mainRaw.toString(Charsets.UTF_8).trimEnd('\u0000').trim()
                val sub = subRaw.toString(Charsets.UTF_8).trimEnd('\u0000').trim()
                parsed.add(
                    AmlItem(
                        id = id,
                        fileType = fileType,
                        offsetInImg = offsetInImg,
                        size = size,
                        mainType = main,
                        subType = sub,
                        verify = verify != 0
                    )
                )
            }
            items = parsed
        }
    }

    /** ADNL kalau ada item ('aml','usb_flow'), selain itu OPTIMUS. */
    val isAdnl: Boolean
        get() = items.any { it.mainType == "aml" && it.subType == "usb_flow" }

    val protocol: String get() = if (isAdnl) "ADNL" else "OPTIMUS"

    fun itemGet(mainType: String, subType: String): AmlItem? =
        items.firstOrNull { it.mainType == mainType && it.subType == subType }

    fun partitions(): List<AmlItem> =
        items.filter { it.mainType == "PARTITION" || it.mainType == "dtb" }

    fun platformText(): String? {
        val item = itemGet("conf", "platform") ?: return null
        return readItemBytes(item).toString(Charsets.UTF_8)
    }

    fun readItemBytes(item: AmlItem, maxBytes: Long = 4L * 1024 * 1024): ByteArray {
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(item.offsetInImg)
            val n = minOf(item.size, maxBytes).toInt()
            val buf = ByteArray(n)
            var read = 0
            while (read < n) {
                val r = raf.read(buf, read, n - read)
                if (r < 0) break
                read += r
            }
            return if (read == n) buf else buf.copyOf(read)
        }
    }

    /** Baca byte dari item mulai offset tertentu (untuk streaming saat flash). */
    fun readItemChunk(item: AmlItem, offset: Long, length: Int): ByteArray {
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(item.offsetInImg + offset)
            val buf = ByteArray(length)
            var read = 0
            while (read < length) {
                val r = raf.read(buf, read, length - read)
                if (r < 0) break
                read += r
            }
            return if (read == length) buf else buf.copyOf(read)
        }
    }

    companion object {
        const val MAGIC = 0x27B51956
    }
}

data class AmlItem(
    val id: Int,
    val fileType: Int,
    val offsetInImg: Long,
    val size: Long,
    val mainType: String,
    val subType: String,
    val verify: Boolean
) {
    val fileTypeName: String
        get() = when (fileType) {
            0x00 -> "normal"
            0xFE -> "sparse"
            else -> "0x${fileType.toString(16)}"
        }
}
