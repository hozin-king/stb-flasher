package com.hozinking.stbflasher

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbManager
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Transport USB untuk protokol boot Amlogic (bootROM).
 *
 * Memakai Android USB Host API (UsbManager/UsbDeviceConnection), bukan
 * libusb: control transfer vendor (0x40 OUT / 0xC0 IN) + bulk transfer.
 * Perintah-perintah di sini mengikuti protokol bootROM Amlogic:
 * REQ_WRITE_MEM 0x01, READ_MEM 0x02, RUN 0x05, WR_LARGE_MEM 0x11,
 * RD_LARGE_MEM 0x12, IDENTIFY 0x20, TPL_CMD 0x30, TPL_STAT 0x31,
 * WRITE_MEDIA 0x32, READ_MEDIA 0x33, BULKCMD 0x34, PASSWORD 0x35,
 * NOP 0x36, GET_AMLC 0x50, WRITE_AMLC 0x60.
 */
class AmlUsb private constructor(
    val device: UsbDevice,
    private val connection: UsbDeviceConnection,
    private val epOut: UsbEndpoint,
    private val epIn: UsbEndpoint
) {
    val productId: Int get() = device.productId
    val isAdnlPid: Boolean get() = productId == PID_ADNL
    val isOptimusPid: Boolean get() = productId == PID_BURN

    fun close() {
        try { connection.releaseInterface(device.getInterface(0)) } catch (e: Exception) { }
        try { connection.close() } catch (e: Exception) { }
    }

    // ---------- primitive control transfer ----------

    private fun ctrlOut(request: Int, value: Int, index: Int, data: ByteArray?, timeout: Int = 1000): Int {
        val n = connection.controlTransfer(REQ_OUT, request, value, index, data, data?.size ?: 0, timeout)
        if (n < 0) throw UsbException("control OUT 0x${request.toString(16)} gagal")
        return n
    }

    private fun ctrlIn(request: Int, value: Int, index: Int, length: Int, timeout: Int = 1000): ByteArray {
        val buf = ByteArray(length)
        val n = connection.controlTransfer(REQ_IN, request, value, index, buf, length, timeout)
        if (n < 0) throw UsbException("control IN 0x${request.toString(16)} gagal")
        return if (n == length) buf else buf.copyOf(n)
    }

    fun bulkWrite(data: ByteArray, timeout: Int = 1000): Int {
        var offset = 0
        while (offset < data.size) {
            val n = connection.bulkTransfer(epOut, data, offset, data.size - offset, timeout)
            if (n < 0) throw UsbException("bulk OUT gagal")
            offset += n
        }
        return offset
    }

    fun bulkRead(length: Int, timeout: Int = 1000): ByteArray {
        val buf = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val n = connection.bulkTransfer(epIn, buf, offset, length - offset, timeout)
            if (n < 0) throw UsbException("bulk IN gagal")
            if (n == 0) break
            offset += n
        }
        return if (offset == length) buf else buf.copyOf(offset)
    }

    // ---------- memori ----------

    fun writeSimpleMemory(address: Long, data: ByteArray) {
        require(data.size <= 64) { "writeSimpleMemory maks 64 byte" }
        ctrlOut(REQ_WRITE_MEM, (address shr 16).toInt(), (address and 0xFFFF).toInt(), data)
    }

    fun writeMemory(address: Long, data: ByteArray) {
        var offset = 0
        var remaining = data.size
        while (remaining > 0) {
            val chunk = minOf(64, remaining)
            writeSimpleMemory(address + offset, data.copyOfRange(offset, offset + chunk))
            remaining -= chunk
            offset += chunk
        }
    }

    fun readSimpleMemory(address: Long, length: Int): ByteArray {
        require(length in 1..64) { "readSimpleMemory 1..64 byte" }
        return ctrlIn(REQ_READ_MEM, (address shr 16).toInt(), (address and 0xFFFF).toInt(), length)
    }

    fun readReg(address: Long): Long {
        val b = readSimpleMemory(address, 4)
        return ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
    }

    fun writeLargeMemory(address: Long, data: ByteArray, blockLength: Int) {
        val blockCount = (data.size + blockLength - 1) / blockLength
        var offset = 0
        var remainingBlocks = blockCount
        // Transfer dibagi per MAX_LARGE_BLOCK_COUNT blok (65535).
        while (remainingBlocks > 0) {
            val blocksNow = minOf(remainingBlocks, MAX_LARGE_BLOCK_COUNT)
            val bytesNow = minOf(blocksNow * blockLength, data.size - offset)
            writeLargeMemoryChunk(address + offset, data.copyOfRange(offset, offset + bytesNow), blockLength)
            offset += bytesNow
            remainingBlocks -= blocksNow
        }
    }

    private fun writeLargeMemoryChunk(address: Long, data: ByteArray, blockLength: Int) {
        val blockCount = (data.size + blockLength - 1) / blockLength
        val padded = if (data.size % blockLength != 0) {
            data + ByteArray(blockLength - data.size % blockLength)
        } else data
        val control = pack4(address, padded.size.toLong(), 0, 0)
        ctrlOut(REQ_WR_LARGE_MEM, blockLength, blockCount, control)
        var offset = 0
        repeat(blockCount) {
            val n = minOf(blockLength, padded.size - offset)
            bulkWrite(padded.copyOfRange(offset, offset + n), 1000)
            offset += n
        }
    }

    fun readLargeMemory(address: Long, length: Int, blockLength: Int = 0x200): ByteArray {
        val out = ByteArray(length)
        var offset = 0
        var remaining = length
        while (remaining > 0) {
            val chunkLen = minOf(remaining, MAX_LARGE_BLOCK_COUNT * blockLength)
            val chunk = readLargeMemoryChunk(address + offset, chunkLen, blockLength)
            chunk.copyInto(out, offset)
            offset += chunk.size
            remaining -= chunk.size
            if (chunk.isEmpty()) break
        }
        return if (offset == length) out else out.copyOf(offset)
    }

    private fun readLargeMemoryChunk(address: Long, length: Int, blockLength: Int): ByteArray {
        val blockCount = (length + blockLength - 1) / blockLength
        val control = pack4(address, length.toLong(), 0, 0)
        ctrlOut(REQ_RD_LARGE_MEM, blockLength, blockCount, control)
        val out = ByteArray(length)
        var offset = 0
        repeat(blockCount) {
            val n = minOf(blockLength, length - offset)
            val got = bulkRead(n, 100)
            got.copyInto(out, offset)
            offset += got.size
        }
        return out.copyOf(offset)
    }

    fun run(address: Long, keepPower: Boolean = true) {
        val data = pack1(if (keepPower) address or FLAG_KEEP_POWER_ON else address)
        ctrlOut(REQ_RUN_IN_ADDR, (address shr 16).toInt(), (address and 0xFFFF).toInt(), data)
    }

    // ---------- identifikasi & status ----------

    /** REQ_IDENTIFY_HOST: 8 byte ASCII -> SocId. */
    fun identify(): SocId {
        val raw = ctrlIn(REQ_IDENTIFY_HOST, 0, 0, 8)
        return SocId(raw)
    }

    fun nop() {
        ctrlOut(REQ_NOP, 0, 0, null)
    }

    fun sendPassword(password: ByteArray) {
        ctrlOut(REQ_PASSWORD, 0, 0, password)
    }

    // ---------- TPL / U-Boot ----------

    fun tplCommand(subcode: Int, command: String) {
        val terminated = (command + "\u0000").toByteArray(Charsets.UTF_8)
        require(terminated.size < 128) { "TPL command maks 127 karakter" }
        ctrlOut(REQ_TPL_CMD, 0, subcode, terminated)
    }

    fun tplStat(timeout: Int = 1000): ByteArray =
        ctrlIn(REQ_TPL_STAT, 0, 0, 0x40, timeout)

    /**
     * Jalankan TPL command dan pastikan statusnya "success".
     * TPL command dieksekusi sebagai perintah U-Boot di sisi box.
     * Status di-poll beberapa kali karena box bisa butuh waktu.
     */
    fun checkTplCmd(cmd: String) {
        tplCommand(1, cmd)
        var lastError: Exception? = null
        repeat(10) {
            try {
                val resp = tplStat().trimZeros()
                if (resp == "success") return
                if (resp.isNotEmpty()) throw TplCmdException("TPL '$cmd' gagal: $resp")
            } catch (e: UsbException) {
                lastError = e
            }
            Thread.sleep(500)
        }
        throw TplCmdException("TPL '$cmd': status tidak kembali (terakhir: ${lastError?.message})")
    }

    // ---------- media (partisi) ----------

    fun writeMedia(data: ByteArray, ackLen: Int = 0x200, seq: Int = 0, retryTimes: Int = 0): Boolean {
        val checksum = addsum(data)
        val control = pack4I2H(retryTimes, data.size, seq, checksum.toInt(), CHECKSUM_ALG_ADDSUM, ackLen)
            .let { it + ByteArray(0x20 - it.size) }
        ctrlOut(REQ_WRITE_MEDIA, 1, 0xFFFF, control)
        var offset = 0
        while (offset < data.size) {
            val n = connection.bulkTransfer(epOut, data, offset, data.size - offset, 5000)
            if (n < 0) return false
            offset += n
        }
        return offset == data.size
    }

    fun readMedia(size: Int, timeout: Int? = null): ByteArray {
        val blocks = (size + 0xFFF) / 0x1000
        // IN control transfer: data_or_wLength = 16 byte buffer (wLength 16).
        ctrlIn(REQ_READ_MEDIA, size, blocks, 16, timeout ?: 1000)
        return bulkRead(size, timeout ?: 1000)
    }

    /** Baca jawaban bulk (dipakai untuk ack writeMedia dan status bulkCmd). */
    fun devRead(size: Int, timeout: Int): ByteArray = bulkRead(size, timeout)

    // ---------- bulk command (U-Boot) ----------

    fun bulkCmd(command: String, readStatus: Boolean = true, timeout: Int? = null): ByteArray? {
        val terminated = (command + "\u0000").toByteArray(Charsets.UTF_8)
        require(terminated.size < 128) { "Bulk command maks 127 karakter" }
        ctrlOut(REQ_BULKCMD, 0, 2, terminated)
        return if (readStatus) bulkCmdStat(timeout) else null
    }

    fun bulkCmdStat(timeout: Int? = null): ByteArray = bulkRead(512, timeout ?: 1000)

    /**
     * bulkCmd + polling status: tunggu sampai jawaban bukan "Continue:34",
     * lalu pastikan isinya "success". Polling toleran terhadap timeout
     * USB sementara (box sibuk) sampai batas waktu.
     */
    fun checkBulkCmd(cmd: String, timeoutMs: Long = 3000) {
        bulkCmd(cmd, readStatus = false)
        val deadline = System.currentTimeMillis() + timeoutMs
        lateinit var response: ByteArray
        while (true) {
            try {
                response = bulkCmdStat(5000)
            } catch (e: UsbException) {
                if (System.currentTimeMillis() > deadline) throw BulkCmdException(
                    "Timeout menunggu status '$cmd': ${e.message}"
                )
                Thread.sleep(1000)
                continue
            }
            if (!response.startsWithAscii("Continue:34")) break
            if (System.currentTimeMillis() > deadline) throw BulkCmdException("Timeout menunggu status '$cmd'")
            Thread.sleep(3000)
        }
        val text = response.trimZeros()
        if (text != "success") throw BulkCmdException("Bulk '$cmd' gagal: $text")
    }

    // ---------- AMLC ----------

    /** Minta blok AMLC berikutnya: return (length, offset). */
    fun getBootAmlc(): Pair<Int, Int> {
        ctrlOut(REQ_GET_AMLC, AMLC_BLOCK_LENGTH, 0, null)
        val data = bulkRead(AMLC_BLOCK_LENGTH, 100)
        if (data.size < 16 || data.copyOfRange(0, 4).toString(Charsets.UTF_8) != "AMLC") {
            throw UsbException("Jawaban AMLC tidak valid")
        }
        val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        bb.position(8)
        val length = bb.int
        val offset = bb.int
        val okay = pack4S("OKAY", 0, 0, 0)
        bulkWrite(okay, 1000)
        return Pair(length, offset)
    }

    fun writeAmlcData(seq: Int, amlcOffset: Long, data: ByteArray) {
        var offset = 0
        while (offset < data.size) {
            val writeLength = minOf(AMLC_MAX_TRANSFER_LENGTH, data.size - offset)
            writeAmlcChunk(offset.toLong(), data.copyOfRange(offset, offset + writeLength))
            offset += writeLength
        }
        val checksum = addsum(data)
        val amls = packAmls(seq, checksum) + data.copyOfRange(16, minOf(512, data.size))
        writeAmlcChunk(amlcOffset, amls)
    }

    private fun writeAmlcChunk(offset: Long, data: ByteArray) {
        var dataOffset = 0
        val blockCount = (data.size + AMLC_MAX_BLOCK_LENGTH - 1) / AMLC_MAX_BLOCK_LENGTH
        ctrlOut(REQ_WRITE_AMLC, (offset / AMLC_BLOCK_LENGTH).toInt(), data.size - 1, null)
        repeat(blockCount) {
            val blockLength = minOf(AMLC_MAX_BLOCK_LENGTH, data.size - dataOffset)
            bulkWrite(data.copyOfRange(dataOffset, dataOffset + blockLength), 1000)
            dataOffset += blockLength
        }
        val ack = bulkRead(16, 1000)
        if (!ack.startsWithAscii("OKAY")) throw UsbException("ACK AMLC tidak valid")
    }

    // ---------- util ----------

    companion object {
        const val VENDOR_AMLOGIC = 0x1b8e
        const val PID_BURN = 0xc003 // bootROM / OPTIMUS
        const val PID_ADNL = 0xc004 // ADNL

        const val REQ_OUT = 0x40
        const val REQ_IN = 0xC0

        const val REQ_WRITE_MEM = 0x01
        const val REQ_READ_MEM = 0x02
        const val REQ_RUN_IN_ADDR = 0x05
        const val REQ_WR_LARGE_MEM = 0x11
        const val REQ_RD_LARGE_MEM = 0x12
        const val REQ_IDENTIFY_HOST = 0x20
        const val REQ_TPL_CMD = 0x30
        const val REQ_TPL_STAT = 0x31
        const val REQ_WRITE_MEDIA = 0x32
        const val REQ_READ_MEDIA = 0x33
        const val REQ_BULKCMD = 0x34
        const val REQ_PASSWORD = 0x35
        const val REQ_NOP = 0x36
        const val REQ_GET_AMLC = 0x50
        const val REQ_WRITE_AMLC = 0x60

        const val FLAG_KEEP_POWER_ON = 0x10L
        const val AMLC_BLOCK_LENGTH = 0x200
        const val AMLC_MAX_BLOCK_LENGTH = 0x4000
        const val AMLC_MAX_TRANSFER_LENGTH = 65536
        const val MAX_LARGE_BLOCK_COUNT = 65535
        const val CHECKSUM_ALG_ADDSUM = 0x00ef

        /** Cari box di burn mode (c003 OPTIMUS atau c004 ADNL). */
        fun findBurnDevice(usbManager: UsbManager): UsbDevice? {
            for (device in usbManager.deviceList.values) {
                if (device.vendorId == VENDOR_AMLOGIC &&
                    (device.productId == PID_BURN || device.productId == PID_ADNL)
                ) return device
            }
            return null
        }

        /** Buka device + claim interface 0 + cari endpoint bulk IN/OUT pertama. */
        fun open(usbManager: UsbManager, device: UsbDevice): AmlUsb {
            val connection = usbManager.openDevice(device)
                ?: throw UsbException("Tidak bisa membuka USB device (izin ditolak?)")
            val intf = device.getInterface(0)
            if (!connection.claimInterface(intf, true)) {
                connection.close()
                throw UsbException("Tidak bisa claim USB interface (coba perbaiki izin USB lewat root)")
            }
            var epOut: UsbEndpoint? = null
            var epIn: UsbEndpoint? = null
            for (i in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(i)
                if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                if (ep.direction == UsbConstants.USB_DIR_OUT && epOut == null) epOut = ep
                if (ep.direction == UsbConstants.USB_DIR_IN && epIn == null) epIn = ep
            }
            if (epOut == null || epIn == null) {
                connection.close()
                throw UsbException("Endpoint bulk tidak ditemukan di interface USB")
            }
            return AmlUsb(device, connection, epOut, epIn)
        }

        /** Checksum addsum: jumlah word u32 little-endian, mod 2^32. */
        fun addsum(data: ByteArray): Long {
            var checksum = 0L
            var offset = 0
            while (offset < data.size) {
                val left = data.size - offset
                val value: Long = when {
                    left >= 4 -> ByteBuffer.wrap(data, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
                    left == 3 -> ((data[offset].toLong() and 0xFF) or
                        ((data[offset + 1].toLong() and 0xFF) shl 8) or
                        ((data[offset + 2].toLong() and 0xFF) shl 16))
                    left == 2 -> ((data[offset].toLong() and 0xFF) or
                        ((data[offset + 1].toLong() and 0xFF) shl 8))
                    else -> data[offset].toLong() and 0xFF
                }
                checksum = (checksum + value) and 0xFFFFFFFFL
                offset += 4
            }
            return checksum
        }

        fun pack1(value: Long): ByteArray =
            ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value.toInt()).array()

        /** Pack N nilai u32 little-endian. */
        fun packInts(vararg values: Long): ByteArray {
            val bb = ByteBuffer.allocate(4 * values.size).order(ByteOrder.LITTLE_ENDIAN)
            for (v in values) bb.putInt(v.toInt())
            return bb.array()
        }

        fun pack4(a: Long, b: Long, c: Long, d: Long): ByteArray =
            ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(a.toInt()).putInt(b.toInt()).putInt(c.toInt()).putInt(d.toInt()).array()

        fun pack4S(tag: String, a: Int, b: Int, c: Int): ByteArray =
            ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
                .put(tag.toByteArray(Charsets.UTF_8)).putInt(a).putInt(b).putInt(c).array()

        fun pack4I2H(a: Int, b: Int, c: Int, d: Int, e: Int, f: Int): ByteArray =
            ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(a).putInt(b).putInt(c).putInt(d).putShort(e.toShort()).putShort(f.toShort()).array()

        fun packAmls(seq: Int, checksum: Long): ByteArray =
            ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
                .put("AMLS".toByteArray(Charsets.UTF_8))
                .put(seq.toByte()).put(0).put(0).put(0)
                .putInt(checksum.toInt()).putInt(0).array()
    }
}

/** Buang byte 0x00 di akhir + trim, untuk jawaban ASCII dari perangkat. */
fun ByteArray.trimZeros(): String =
    toString(Charsets.UTF_8).trimEnd('\u0000').trim()

fun ByteArray.startsWithAscii(prefix: String): Boolean {
    val p = prefix.toByteArray(Charsets.UTF_8)
    if (size < p.size) return false
    for (i in p.indices) if (this[i] != p[i]) return false
    return true
}

class UsbException(message: String) : Exception(message)
class BulkCmdException(message: String) : Exception(message)
class TplCmdException(message: String) : Exception(message)
