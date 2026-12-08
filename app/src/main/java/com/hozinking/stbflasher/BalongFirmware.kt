package com.hozinking.stbflasher

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Inflater

/**
 * Parser file firmware Balong (forth32/balongflash).
 *
 * File (.BIN atau .exe updater) dipindai mencari magic 0xa55aaa55
 * (little-endian). Header pertama harus di offset >= 0x60; 0x5c byte
 * sebelum header pertama adalah prefix file, byte 0 = dload_id
 * (tipe firmware 0..15).
 *
 * Tiap partisi: header 98 byte (pheader) + blok CRC (hdsize-98 byte,
 * CRC16 per blok blocksize) + image (psize byte), lalu align 4 byte.
 * CRC header dan CRC blok diverifikasi; partisi zlib (0x78DA)
 * didekompresi ke file temp; partisi LZMA DITOLAK dengan pesan jelas
 * (tidak ada library LZMA di Android).
 *
 * Tanda tangan digital: 4 byte terakhir image partisi (2 partisi
 * pertama) == 0xffaaaffa -> signsize di psize-12, hash kunci publik
 * 32 byte di psize-signsize+6.
 */
data class BalongHeader(
    val magic: Long,
    val hdsize: Long,
    val hdversion: Long,
    val unlock: ByteArray,
    val code: Long,
    val psize: Long,
    val date: String,
    val time: String,
    val version: String,
    val crc: Int,
    val blocksize: Long
)

data class BalongPartition(
    val name: String,
    val code: Long,
    val size: Long,
    val source: PartitionSource,
    val header: BalongHeader,
    val offset: Long,
    val ztype: Char,
    val zflag: Long
)

class BalongFirmwareFile(
    val file: File,
    val dloadId: Int,
    val partitions: List<BalongPartition>,
    val hasSignature: Boolean,
    val signType: Int,
    val signLen: Int,
    val signHash: String,
    val firmwareVersion: String,
    val platform: String,
    private val tempFiles: List<File>
) {
    val dloadTypeLabel: String
        get() = BalongFirmware.fwDescription(dloadId and 0x7)

    fun cleanup() {
        for (f in tempFiles) {
            try { f.delete() } catch (e: Exception) { }
        }
    }
}

object BalongFirmware {
    const val MAGIC = 0xa55aaa55L
    const val SIGN_MAGIC = 0xffaaaffaL
    const val HEADER_SIZE = 98

    private val FW_TYPES = arrayOf(
        "UNKNOWN", "ONLY_FW", "ONLY_ISO", "FW_ISO",
        "ONLY_WEBUI", "FW_WEBUI", "ISO_WEBUI", "FW_ISO_WEBUI"
    )

    fun fwDescription(code: Int): String = FW_TYPES[code and 0x7]

    fun partitionName(code: Long): String {
        val table = mapOf<Long, String>(
            0x20000L to "M3Boot", 0x10000L to "Ptable",
            0x200000L to "M3Boot_R11", 0x480000L to "Ptable_ext_A",
            0x490000L to "Ptable_ext_B", 0x110000L to "Fastboot",
            0x130000L to "Logo", 0x30000L to "Kernel",
            0x90000L to "Kernel_R11", 0x270000L to "DTS_R11",
            0x40000L to "VxWorks", 0x220000L to "VxWorks_R11",
            0x50000L to "M3Image", 0x230000L to "M3Image_R11",
            0x60000L to "DSP", 0x240000L to "DSP_R11",
            0x70000L to "Nvdload", 0x250000L to "Nvdload_R11",
            0x80000L to "Nvimg", 0x590000L to "System",
            0x100000L to "System", 0x570000L to "APP",
            0x5a0000L to "APP", 0x450000L to "APP_EXT_A",
            0x460000L to "APP_EXT_B", 0xa0000L to "Oeminfo",
            0xb0000L to "CDROMISO", 0x550000L to "Oeminfo",
            0x510000L to "Oeminfo", 0x1a0000L to "Oeminfo",
            0x560000L to "WEBUI", 0x5b0000L to "WEBUI",
            0x170000L to "Wimaxcfg", 0x180000L to "Wimaxcrf",
            0x190000L to "Userdata", 0x1b0000L to "Online",
            0x5d0000L to "Online", 0x5e0000L to "Online",
            0x100L to "Ptable_R1", 0x101L to "Bootloader_R1",
            0x102L to "Bootrom_R1", 0x550103L to "VxWorks_R1",
            0x104L to "Fastboot_R1", 0x105L to "Kernel_R1",
            0x107L to "System_R1", 0x66L to "Nvimage_R1",
            0x113L to "WEBUI_R1", 0x109L to "APP_R1",
            0x280000L to "HIFI_R11", 0x1e0000L to "Modem_fw",
            0x290000L to "Teeos"
        )
        return table[code] ?: "U%08x".format(code)
    }

    /**
     * Parse file firmware. Melempar [BalongException] kalau file bukan
     * firmware Balong, CRC rusak, atau ada partisi LZMA.
     */
    fun parse(file: File, cacheDir: File): BalongFirmwareFile {
        RandomAccessFile(file, "r").use { raf ->
            val firstMagic = scanMagic(raf, 0)
                ?: throw BalongException("Tidak ada partisi Balong di file (magic 0xa55aaa55 tidak ditemukan)")
            if (firstMagic < 0x60) {
                throw BalongException("Header file tidak valid (header pertama di offset 0x${firstMagic.toString(16)}, harus >= 0x60)")
            }
            raf.seek(firstMagic - 0x60)
            val prefix = ByteArray(0x5c)
            raf.readFully(prefix)
            val dloadId = prefix[0].toInt() and 0xFF
            if (dloadId > 0x0F) {
                throw BalongException("dload_id tidak valid: 0x${dloadId.toString(16)}")
            }
            val partitions = ArrayList<BalongPartition>()
            val tempFiles = ArrayList<File>()
            var pos = firstMagic
            while (true) {
                raf.seek(pos)
                val probe = ByteArray(4)
                if (raf.read(probe) != 4) break
                val value = ByteBuffer.wrap(probe).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
                if (value != MAGIC) break
                raf.seek(pos)
                val (part, nextPos) = extract(raf, pos, file, cacheDir, tempFiles)
                partitions.add(part)
                pos = nextPos
                if (partitions.size >= 120) break
            }
            if (partitions.isEmpty()) {
                throw BalongException("Tidak ada partisi yang bisa dibaca dari file")
            }
            // Cari tanda tangan digital (2 partisi pertama).
            var hasSignature = false
            var signLen = -1
            var signHash = ""
            for (i in 0 until minOf(2, partitions.size)) {
                val part = partitions[i]
                val tail = part.source.readChunk(part.size - 4, 4)
                val tailValue = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
                if (tailValue == SIGN_MAGIC) {
                    hasSignature = true
                    val sizeBytes = part.source.readChunk(part.size - 12, 4)
                    signLen = ByteBuffer.wrap(sizeBytes).order(ByteOrder.LITTLE_ENDIAN).int
                    val hashBytes = part.source.readChunk(part.size - signLen + 6, 32)
                    signHash = hashBytes.joinToString("") { "%02X".format(it) }
                    break
                }
            }
            val (fwVersion, platform) = parseVersion(partitions[0].header.version)
            return BalongFirmwareFile(
                file = file,
                dloadId = dloadId,
                partitions = partitions,
                hasSignature = hasSignature,
                signType = dloadId and 0x7,
                signLen = signLen,
                signHash = signHash,
                firmwareVersion = fwVersion,
                platform = platform,
                tempFiles = tempFiles
            )
        }
    }

    private fun parseVersion(raw: String): Pair<String, String> {
        val ver = raw.trimEnd('\u0000').trim()
        if (!ver.startsWith(":")) return Pair(ver, "")
        val sep = ver.lastIndexOf(':')
        if (sep <= 0) return Pair(ver, "")
        return Pair(ver.substring(sep + 1), ver.substring(1, sep))
    }

    private fun scanMagic(raf: RandomAccessFile, start: Long): Long? {
        val magicBytes = byteArrayOf(0x55, 0xAA.toByte(), 0x5A, 0xA5.toByte())
        raf.seek(start)
        val buf = ByteArray(1024 * 1024)
        var base = start
        var carry = ByteArray(0)
        while (true) {
            val n = raf.read(buf)
            if (n <= 0) return null
            val hay = carry + buf.copyOf(n)
            for (i in 0 until hay.size - 3) {
                if (hay[i] == magicBytes[0] && hay[i + 1] == magicBytes[1] &&
                    hay[i + 2] == magicBytes[2] && hay[i + 3] == magicBytes[3]
                ) {
                    return base - carry.size + i
                }
            }
            carry = hay.copyOfRange(maxOf(0, hay.size - 3), hay.size)
            base += n
        }
    }

    private fun extract(
        raf: RandomAccessFile,
        pos: Long,
        file: File,
        cacheDir: File,
        tempFiles: MutableList<File>
    ): Pair<BalongPartition, Long> {
        val headerBytes = ByteArray(HEADER_SIZE)
        raf.seek(pos)
        raf.readFully(headerBytes)
        val bb = ByteBuffer.wrap(headerBytes).order(ByteOrder.LITTLE_ENDIAN)
        val magic = bb.int.toLong() and 0xFFFFFFFFL
        val hdsize = bb.int.toLong() and 0xFFFFFFFFL
        val hdversion = bb.int.toLong() and 0xFFFFFFFFL
        val unlock = ByteArray(8).also { bb.get(it) }
        val code = bb.int.toLong() and 0xFFFFFFFFL
        val psize = bb.int.toLong() and 0xFFFFFFFFL
        val date = ByteArray(16).also { bb.get(it) }.toString(Charsets.UTF_8).trimEnd('\u0000').trim()
        val time = ByteArray(16).also { bb.get(it) }.toString(Charsets.UTF_8).trimEnd('\u0000').trim()
        val version = ByteArray(32).also { bb.get(it) }.toString(Charsets.UTF_8).trimEnd('\u0000').trim()
        val storedCrc = bb.short.toInt() and 0xFFFF
        val blocksize = bb.int.toLong() and 0xFFFFFFFFL
        if (magic != MAGIC) throw BalongException("Magic partisi rusak di offset 0x${pos.toString(16)}")
        if (hdsize < HEADER_SIZE.toLong() || hdsize > 1024 * 1024) {
            throw BalongException("hdsize tidak masuk akal: $hdsize")
        }
        val header = BalongHeader(magic, hdsize, hdversion, unlock, code, psize, date, time, version, storedCrc, blocksize)
        // Verifikasi CRC header (field crc di-nol-kan dulu: offset 92-93).
        val headerForCrc = headerBytes.copyOf()
        headerForCrc[92] = 0
        headerForCrc[93] = 0
        val calcHeaderCrc = HdlcCrc16.crc16(headerForCrc)
        if (calcHeaderCrc != storedCrc) {
            throw BalongException(
                "CRC header partisi ${partitionName(code)} rusak " +
                    "(hitung 0x${calcHeaderCrc.toString(16)}, tersimpan 0x${storedCrc.toString(16)})"
            )
        }
        val csumSize = (hdsize - HEADER_SIZE).toInt()
        val csumBlock = ByteArray(csumSize)
        raf.readFully(csumBlock)
        val imageOffset = pos + HEADER_SIZE + csumSize
        val name = partitionName(code)
        // Verifikasi CRC blok terhadap image TERSIMPAN (terkompresi).
        val storedSource: PartitionSource = OffsetFileSource(file, imageOffset, psize)
        verifyBlockCrcs(storedSource, psize, blocksize, csumBlock, name)
        // Deteksi kompresi dari 2 byte pertama image.
        val head2 = ByteArray(2)
        raf.seek(imageOffset)
        raf.readFully(head2)
        var source: PartitionSource = storedSource
        var ztype = ' '
        var zflag = 0L
        var size = psize
        if (head2[0] == 0x78.toByte() && head2[1] in
            byteArrayOf(0x01, 0x5E, 0x9C.toByte(), 0xDA.toByte())
        ) {
            // zlib (semua level: 0x78 01/5E/9C/DA). Kalau inflate gagal,
            // anggap image mentah — jangan batalkan flash karena tebakan
            // header yang salah.
            val tmp = File(cacheDir, "balong-${name}-${code.toString(16)}.bin")
            try {
                decompressZlib(file, imageOffset, psize, tmp)
                source = FileSource(tmp)
                size = tmp.length()
                tempFiles.add(tmp)
                ztype = 'Z'
                zflag = psize
            } catch (e: Exception) {
                try { tmp.delete() } catch (ignored: Exception) { }
            }
        } else if (head2[0] == 0x5D.toByte()) {
            // Cek LZMA: byte 5..12 == 0xFF.
            val probe = ByteArray(13)
            raf.seek(imageOffset)
            raf.readFully(probe)
            if ((5 until 13).all { probe[it] == 0xFF.toByte() }) {
                throw BalongException(
                    "Partisi $name terkompresi LZMA — tidak bisa didekompresi di apk " +
                        "(tidak ada library LZMA di Android). Flash dibatalkan."
                )
            }
        }
        val part = BalongPartition(name, code, size, source, header, pos, ztype, zflag)
        var nextPos = imageOffset + psize
        if ((nextPos and 3) != 0L) nextPos = (nextPos + 4) and 3L.inv()
        return Pair(part, nextPos)
    }

    private fun verifyBlockCrcs(
        source: PartitionSource,
        size: Long,
        blocksize: Long,
        csumBlock: ByteArray,
        name: String
    ) {
        if (blocksize <= 0) return
        val count = ((size + blocksize - 1) / blocksize).toInt()
        if (csumBlock.size < count * 2) {
            throw BalongException("Blok CRC partisi $name terlalu pendek")
        }
        val csum = ByteBuffer.wrap(csumBlock).order(ByteOrder.LITTLE_ENDIAN)
        var offset = 0L
        for (i in 0 until count) {
            val n = minOf(blocksize, size - offset).toInt()
            val chunk = source.readChunk(offset, n)
            val calc = HdlcCrc16.crc16(chunk)
            val stored = csum.short.toInt() and 0xFFFF
            if (calc != stored) {
                throw BalongException(
                    "CRC blok $i partisi $name rusak " +
                        "(hitung 0x${calc.toString(16)}, tersimpan 0x${stored.toString(16)})"
                )
            }
            offset += n
        }
    }

    private fun decompressZlib(file: File, offset: Long, size: Long, outFile: File) {
        val inflater = Inflater()
        RandomAccessFile(file, "r").use { raf ->
            outFile.outputStream().use { out ->
                val inBuf = ByteArray(65536)
                val outBuf = ByteArray(65536)
                raf.seek(offset)
                var remaining = size
                var finished = false
                while (remaining > 0 && !finished) {
                    val n = minOf(inBuf.size.toLong(), remaining).toInt()
                    raf.readFully(inBuf, 0, n)
                    remaining -= n
                    inflater.setInput(inBuf, 0, n)
                    while (!inflater.finished() && !inflater.needsInput()) {
                        val produced = inflater.inflate(outBuf)
                        if (produced > 0) out.write(outBuf, 0, produced)
                        if (produced == 0) break
                    }
                    if (inflater.finished()) finished = true
                }
                if (!inflater.finished()) {
                    throw BalongException("Dekompresi zlib gagal (stream tidak selesai)")
                }
            }
        }
        inflater.end()
    }
}

/** Sumber byte dari file dengan offset dasar (partisi di dalam file firmware). */
class OffsetFileSource(
    private val file: File,
    private val baseOffset: Long,
    private val totalSize: Long
) : PartitionSource {
    override fun readChunk(offset: Long, length: Int): ByteArray {
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(baseOffset + offset)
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
    override fun size(): Long = totalSize
}
