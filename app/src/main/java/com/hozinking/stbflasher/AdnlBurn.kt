package com.hozinking.stbflasher

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Engine ADNL (Amlogic Download) untuk image yang mengandung item
 * ('aml','usb_flow'). Perintah ASCII lewat bulk OUT, jawaban 512 byte
 * lewat bulk IN dengan header 4 byte OKAY/FAIL/INFO/DATA.
 *
 * Alur: BootROM (IPL) -> kirim SPL (DDR/DDR_ENC) -> BL2 (SPL) -> kirim
 * U-Boot (UBOOT/UBOOT_ENC) -> TPL (U-Boot jalan) -> tulis partisi
 * (oem mwrite + verify sha1) -> save_setting -> reboot.
 *
 * Detail yang belum terverifikasi di perangkat dan wajib diuji di HP:
 * - format balasan getvar:downloadsize (diasumsikan hex ASCII),
 * - burnstep ketiga tahap TPL (dipakai "oem setvar burnsteps 0xC0041032").
 */
class AdnlBurn(
    private val usbManager: UsbManager,
    private var usb: AmlUsb,
    private val listener: BurnListener,
    private val isCancelled: () -> Boolean
) {
    private fun checkCancelled() {
        if (isCancelled()) throw InterruptedException("Dibatalkan user")
    }

    // ---------- perintah dasar ----------

    private fun sendCmd(cmd: ByteArray, expected: String = "OKAY"): ByteArray {
        usb.bulkWrite(cmd, 5000)
        val reply = usb.bulkRead(512, 5000)
        val header = reply.copyOfRange(0, minOf(4, reply.size)).toString(Charsets.UTF_8)
        if (header != expected) throw AdnlException(
            "ADNL: diharapkan '$expected', dapat '$header' (${reply.trimZeros().take(120)})"
        )
        return reply
    }

    private fun sendCmdStr(cmd: String, expected: String = "OKAY"): ByteArray =
        sendCmd(cmd.toByteArray(Charsets.UTF_8), expected)

    /** getvar:identify -> stage (0 ROM, 8 SPL, 16 TPL). */
    fun identifyStage(): Int {
        val reply = sendCmdStr("getvar:identify", "DATA")
        if (reply.size < 8 || reply[4] != 0x05.toByte()) {
            throw AdnlException("Identify ADNL tidak valid")
        }
        return reply[7].toInt() and 0xFF
    }

    fun getChipInfo(page: Int): ByteArray {
        val reply = sendCmdStr("getvar:getchipinfo-$page", "DATA")
        if (reply.size < 68) throw AdnlException("getchipinfo-$page terlalu pendek")
        return reply.copyOfRange(4, 68)
    }

    /**
     * Secure boot hanya bisa ditanya di tahap ROM. FEAT di offset 0x24,
     * family SoC di offset 0x4. Mask per family (A1/C1/C2 = 0x1,
     * T5/T5D = 0x10) — karena tabel family tidak tersedia di sumber yang
     * dibaca, kedua bit dicek.
     */
    fun checkSecureBoot(): Boolean {
        val page1 = getChipInfo(1)
        val bb = ByteBuffer.wrap(page1).order(ByteOrder.LITTLE_ENDIAN)
        bb.position(0x24)
        val feat = bb.int.toLong() and 0xFFFFFFFFL
        return (feat and 0x1L) != 0L || (feat and 0x10L) != 0L
    }

    private fun sendBurnsteps(value: Long) {
        sendCmdStr("setvar:burnsteps", "DATA")
        usb.bulkWrite(AmlUsb.pack1(value), 5000)
        val reply = usb.bulkRead(512, 5000)
        val header = reply.copyOfRange(0, minOf(4, reply.size)).toString(Charsets.UTF_8)
        if (header != "OKAY") throw AdnlException("burnsteps gagal: $header")
    }

    private data class Cbw(val seq: Long, val size: Long, val offs: Long, val needChecksum: Boolean, val end: Boolean)

    private fun getCbw(): Cbw {
        val reply = sendCmdStr("getvar:cbw", "DATA")
        if (reply.size < 22 || !reply.copyOfRange(4, 8).toString(Charsets.UTF_8).equals("AMLC")) {
            throw AdnlException("CBW tidak valid")
        }
        val bb = ByteBuffer.wrap(reply).order(ByteOrder.LITTLE_ENDIAN)
        bb.position(8)
        val seq = bb.int.toLong() and 0xFFFFFFFFL
        val size = bb.int.toLong() and 0xFFFFFFFFL
        val offs = bb.int.toLong() and 0xFFFFFFFFL
        val needChecksum = reply[20] == 0.toByte()
        val end = reply[21] != 0.toByte()
        return Cbw(seq, size, offs, needChecksum, end)
    }

    // ---------- tunggu enumerasi ulang ----------

    private fun waitForDevice(lastDeviceName: String?, timeoutSec: Int = 120): UsbDevice {
        val deadline = System.currentTimeMillis() + timeoutSec * 1000L
        while (System.currentTimeMillis() < deadline) {
            checkCancelled()
            val found = AmlUsb.findBurnDevice(usbManager)
            if (found != null && found.deviceName != lastDeviceName) return found
            Thread.sleep(1000)
        }
        throw AdnlException("STB tidak muncul lagi di USB setelah 120 detik")
    }

    private fun reopen(device: UsbDevice) {
        try { usb.close() } catch (e: Exception) { }
        usb = AmlUsb.open(usbManager, device)
    }

    // ---------- alur penuh ----------

    fun run(image: AmlImage, wipe: Int = 1, reset: Boolean = true): List<PartitionResult> {
        val stage = identifyStage()
        listener.onLog("ADNL stage awal: $stage")
        when (stage) {
            SocId.STAGE_MINOR_IPL -> {
                val secure = checkSecureBoot()
                listener.onLog("Secure boot: ${if (secure) "AKTIF" else "tidak aktif"}")
                runBootromStage(image, secure)
                val splDevice = waitForDevice(usb.device.deviceName)
                reopen(splDevice)
                runBl2Stage(image, secure)
                val tplDevice = waitForDevice(usb.device.deviceName)
                reopen(tplDevice)
                return runTplStage(image, wipe, reset)
            }
            SocId.STAGE_MINOR_SPL -> {
                runBl2Stage(image, false)
                val tplDevice = waitForDevice(usb.device.deviceName)
                reopen(tplDevice)
                return runTplStage(image, wipe, reset)
            }
            SocId.STAGE_MINOR_TPL -> {
                return runTplStage(image, wipe, reset)
            }
            else -> throw AdnlException("Stage ADNL tidak dikenal: $stage")
        }
    }

    private fun runBootromStage(image: AmlImage, secure: Boolean) {
        sendCmdStr("getvar:serialno", "DATA")
        getChipInfo(1)
        getChipInfo(0)
        getChipInfo(1)
        getChipInfo(2)
        getChipInfo(3)
        sendBurnsteps(0)
        getChipInfo(1)
        sendBurnsteps(1)
        val sizeReply = sendCmdStr("getvar:downloadsize", "DATA")
        val payload = sizeReply.copyOfRange(4, sizeReply.size).trimZeros().trim()
        val downloadSize = try {
            payload.toLong(16)
        } catch (e: NumberFormatException) {
            payload.toLong(10)
        }
        val sub = if (secure) "DDR_ENC" else "DDR"
        val item = image.itemGet("USB", sub)
            ?: image.itemGet("DDR", sub)
            ?: throw AdnlException("Item SPL ($sub) tidak ada di image")
        val spl = image.readItemBytes(item)
        if (spl.size.toLong() != downloadSize) {
            listener.onLog("Peringatan: ukuran SPL ${spl.size} != downloadsize $downloadSize")
        }
        sendCmdStr("download:%08x".format(downloadSize), "DATA")
        usb.bulkWrite(spl, 5000)
        val ack = usb.bulkRead(512, 5000)
        val header = ack.copyOfRange(0, minOf(4, ack.size)).toString(Charsets.UTF_8)
        if (header != "OKAY") throw AdnlException("Kirim SPL gagal: $header")
        sendBurnsteps(2)
        sendCmdStr("boot")
        listener.onLog("SPL dikirim, STB boot ke BL2")
    }

    private fun runBl2Stage(image: AmlImage, secure: Boolean) {
        val stage = identifyStage()
        if (stage != SocId.STAGE_MINOR_SPL) throw AdnlException("Diharapkan stage SPL, dapat $stage")
        val sub = if (secure) "UBOOT_ENC" else "UBOOT"
        val item = image.itemGet("UBOOT", sub)
            ?: image.itemGet("UBOOT", "UBOOT")
            ?: throw AdnlException("Item U-Boot ($sub) tidak ada di image")
        sendBurnsteps(3)
        var totalChecksum = 0L
        while (true) {
            checkCancelled()
            val cbw = getCbw()
            if (cbw.end) break
            if (cbw.size == 0L) continue
            val chunk = image.readItemChunk(item, cbw.offs, cbw.size.toInt())
            sendCmdStr("download:%08x".format(chunk.size), "DATA")
            usb.bulkWrite(chunk, 5000)
            val ack = usb.bulkRead(512, 5000)
            val header = ack.copyOfRange(0, minOf(4, ack.size)).toString(Charsets.UTF_8)
            if (header != "OKAY") throw AdnlException("Kirim U-Boot gagal: $header")
            totalChecksum = (totalChecksum + AmlUsb.addsum(chunk)) and 0xFFFFFFFFL
            listener.onProgress("uboot", cbw.offs + chunk.size, item.size)
        }
        sendCmdStr("setvar:checksum", "DATA")
        usb.bulkWrite(AmlUsb.pack1(totalChecksum), 5000)
        val ack = usb.bulkRead(512, 5000)
        val header = ack.copyOfRange(0, minOf(4, ack.size)).toString(Charsets.UTF_8)
        if (header != "OKAY") throw AdnlException("Checksum U-Boot ditolak: $header")
        listener.onLog("U-Boot dikirim, STB boot ke TPL")
    }

    private fun runTplStage(image: AmlImage, wipe: Int, reset: Boolean): List<PartitionResult> {
        val stage = identifyStage()
        if (stage != SocId.STAGE_MINOR_TPL) throw AdnlException("Diharapkan stage TPL, dapat $stage")
        sendCmdStr("oem setvar burnsteps 0xC0041030")
        sendCmdStr("oem setvar burnsteps 0xC0041031")
        sendCmdStr("oem disk_initial $wipe")
        // Burnstep ketiga tahap TPL (belum terverifikasi di perangkat).
        sendCmdStr("oem setvar burnsteps 0xC0041032")
        val results = ArrayList<PartitionResult>()
        var hasBootloader = false
        for (item in image.partitions()) {
            checkCancelled()
            if (item.subType == "bootloader") hasBootloader = true
            val verifyText = image.itemGet("VERIFY", item.subType)
                ?.let { image.readItemBytes(it, 256).toString(Charsets.UTF_8).trim() }
            val sha1 = verifyText?.substringAfter("sha1sum", "")?.trim()
                ?.takeIf { it.matches(Regex("[0-9a-fA-F]{40}")) }
            val part = RomPartition(
                name = item.subType,
                size = item.size,
                source = AmlItemSource(image, item),
                verifySha1 = sha1,
                fileType = item.fileTypeName
            )
            results.add(tplBurnPartition(part))
        }
        if (hasBootloader) sendCmdStr("oem save_setting")
        if (reset) sendCmdStr("reboot")
        return results
    }

    /** Tulis satu partisi di tahap TPL (dipakai juga untuk unlock bootloader). */
    fun writePartition(part: RomPartition): PartitionResult {
        val stage = identifyStage()
        if (stage != SocId.STAGE_MINOR_TPL) {
            throw IllegalStateException(
                "STB masih di tahap $stage, bukan TPL. " +
                    "Tulis partisi langsung hanya bisa kalau U-Boot sudah jalan."
            )
        }
        return tplBurnPartition(part)
    }

    /** Setelah tulis paket partisi: simpan setting + reboot (kalau diminta). */
    fun saveAndReboot(hasBootloader: Boolean, reset: Boolean) {
        if (hasBootloader) sendCmdStr("oem save_setting")
        if (reset) sendCmdStr("reboot")
    }

    private fun tplBurnPartition(part: RomPartition): PartitionResult {
        listener.onLog("Tulis partisi ${part.name} (${part.size} byte)")
        sendCmdStr("oem mwrite 0x${part.size.toString(16)} normal store ${part.name}")
        while (true) {
            checkCancelled()
            usb.bulkWrite("mwrite:verify=addsum".toByteArray(Charsets.UTF_8), 5000)
            val reply = usb.bulkRead(512, 5000).trimZeros()
            if (reply.startsWith("OKAY")) break
            if (reply.startsWith("DATAOUT")) {
                val m = Regex("DATAOUT([0-9a-fA-F]+):([0-9a-fA-F]+)").find(reply)
                    ?: throw AdnlException("DATAOUT tidak bisa diparse: $reply")
                val size = m.groupValues[1].toLong(16)
                val offs = m.groupValues[2].toLong(16)
                var sent = 0L
                var chunkChecksum = 0L
                while (sent < size) {
                    val n = minOf(16384L, size - sent).toInt()
                    val bytes = part.source.readChunk(offs + sent, n)
                    usb.bulkWrite(bytes, 5000)
                    chunkChecksum = (chunkChecksum + AmlUsb.addsum(bytes)) and 0xFFFFFFFFL
                    sent += bytes.size
                    listener.onProgress(part.name, offs + sent, part.size)
                }
                usb.bulkWrite(AmlUsb.pack1(chunkChecksum), 5000)
            } else {
                throw AdnlException("mwrite tidak dikenal: $reply")
            }
        }
        var verified = false
        if (part.verifySha1 != null) {
            usb.bulkWrite(
                "oem verify sha1sum ${part.verifySha1}".toByteArray(Charsets.UTF_8), 5000
            )
            while (true) {
                val r = usb.bulkRead(512, 5000).trimZeros()
                if (r.startsWith("OKAY")) break
                if (r.startsWith("INFO")) {
                    Thread.sleep(1000)
                    continue
                }
                throw AdnlException("Verify ${part.name} gagal: $r")
            }
            verified = true
        }
        val result = PartitionResult(part.name, part.size, verified)
        listener.onPartitionDone(result)
        return result
    }

    fun close() {
        try { usb.close() } catch (e: Exception) { }
    }
}

class AdnlException(message: String) : Exception(message)
