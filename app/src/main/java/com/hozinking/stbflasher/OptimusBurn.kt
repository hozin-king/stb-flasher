package com.hozinking.stbflasher

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import java.io.File

/**
 * Engine OPTIMUS untuk image Amlogic tanpa item ('aml','usb_flow').
 *
 * Alur: CheckPassword -> BoardIsSecure -> DownloadSPL (hanya kalau stage
 * IPL, platform harus 0x0811/S905X) -> DownloadUboot -> disk_initial ->
 * DownloadMedia per partisi (TPL cmd download + writeMedia 64KB +
 * verify sha1) -> save_setting -> burn_complete.
 *
 * ERASE BOOTLOADER TIDAK PERNAH DIJALANKAN — langkah itu sengaja tidak
 * ada di engine ini (setara --no-erase-bootloader).
 *
 * Detail yang belum terverifikasi di perangkat dan wajib diuji di HP:
 * - pilihan "mem" vs "store" pada TPL cmd download (dtb -> mem, lain -> store),
 * - alamat run di _update_ddr / akhir DownloadUboot,
 * - register encrypt untuk BoardIsSecure (dipakai Encrypt_reg dari
 *   config, fallback 0xd9040004).
 */
class OptimusBurn(
    private val usbManager: UsbManager,
    private var usb: AmlUsb,
    private val listener: BurnListener,
    private val isCancelled: () -> Boolean
) {
    private fun checkCancelled() {
        if (isCancelled()) throw InterruptedException("Dibatalkan user")
    }

    private fun waitForDevice(lastDeviceName: String?, timeoutSec: Int = 90): UsbDevice {
        val deadline = System.currentTimeMillis() + timeoutSec * 1000L
        while (System.currentTimeMillis() < deadline) {
            checkCancelled()
            val found = AmlUsb.findBurnDevice(usbManager)
            if (found != null && found.deviceName != lastDeviceName) return found
            Thread.sleep(200)
        }
        throw OptimusException("STB tidak muncul lagi di USB setelah $timeoutSec detik")
    }

    private fun reopen(device: UsbDevice) {
        try { usb.close() } catch (e: Exception) { }
        usb = AmlUsb.open(usbManager, device)
    }

    // ---------- password & secure boot ----------

    /** Return true kalau password diterima / tidak dibutuhkan. */
    fun checkPassword(passwordFile: File?): Boolean {
        val socid = usb.identify()
        listener.onLog("SocId: $socid")
        if (socid.stageMinor != SocId.STAGE_MINOR_IPL || socid.major == 0) return true
        if (!socid.needPassword || socid.passwordOk) return true
        if (passwordFile == null) {
            throw OptimusException(
                "STB minta password USB (terkunci). Sediakan file password " +
                    "untuk melanjutkan — tanpa itu flash tidak bisa jalan."
            )
        }
        usb.sendPassword(passwordFile.readBytes())
        val after = usb.identify()
        if (!after.passwordOk) throw OptimusException("Password ditolak STB.")
        listener.onLog("Password diterima.")
        return true
    }

    /**
     * Cek secure boot. Return null kalau tidak bisa ditentukan.
     * IPL: baca register encrypt; TPL: bulk cmd upload mem + readMedia.
     */
    fun boardIsSecure(platform: PlatformConfig?): Boolean? {
        return try {
            val socid = usb.identify()
            val reg = platform?.encryptReg?.takeIf { it != 0L } ?: 0xd9040004L
            val encVal: Long = if (socid.stageMinor == SocId.STAGE_MINOR_IPL) {
                val data = usb.readLargeMemory(reg, 0x200, 0x200)
                if (data.size < 4) return null
                java.nio.ByteBuffer.wrap(data, 0, 4)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
            } else {
                usb.bulkCmd("upload mem 0x${reg.toString(16)} normal 0x4", readStatus = false)
                val data = usb.readMedia(4)
                if (data.size < 4) return null
                java.nio.ByteBuffer.wrap(data, 0, 4)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
            }
            (encVal and 0x10L) != 0L
        } catch (e: Exception) {
            listener.onLog("Cek secure boot gagal: ${e.message} (dianggap tidak diketahui)")
            null
        }
    }

    // ---------- alur penuh ----------

    fun run(image: AmlImage, wipe: Int = 1, reset: Boolean = true): List<PartitionResult> {
        val platformText = image.platformText()
            ?: throw OptimusException("Image tidak punya item conf:platform")
        val platform = PlatformConfig(platformText)
        checkPassword(null)
        val secure = boardIsSecure(platform) ?: false
        listener.onLog("Secure boot: ${if (secure) "AKTIF" else "tidak aktif"}")
        var socid = usb.identify()
        if (socid.stageMinor == SocId.STAGE_MINOR_IPL) {
            downloadSpl(image, platform, secure)
            usb.identify()
        }
        downloadUboot(image, platform, secure)
        usb.checkBulkCmd("disk_initial $wipe", timeoutMs = 60_000)
        val results = ArrayList<PartitionResult>()
        for (item in image.partitions()) {
            checkCancelled()
            if (item.mainType == "dtb" && item.subType == "meson1_ENC") continue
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
            results.add(downloadMedia(part))
        }
        usb.checkBulkCmd("save_setting")
        usb.checkBulkCmd("burn_complete ${if (reset) 1 else 3}")
        return results
    }

    /** Tulis satu partisi di tahap TPL (dipakai juga untuk unlock bootloader). */
    fun writePartition(part: RomPartition): PartitionResult {
        val socid = usb.identify()
        if (socid.stageMinor != SocId.STAGE_MINOR_TPL) {
            throw IllegalStateException(
                "STB masih di tahap ${socid.stageName}, bukan TPL. " +
                    "Tulis partisi langsung hanya bisa kalau U-Boot sudah jalan."
            )
        }
        return downloadMedia(part)
    }

    /** Setelah tulis paket partisi: simpan setting + burn_complete. */
    fun finishPackage(reset: Boolean) {
        usb.checkBulkCmd("save_setting")
        usb.checkBulkCmd("burn_complete ${if (reset) 1 else 3}")
    }

    // ---------- SPL / U-Boot ----------

    private fun downloadFile(address: Long, source: PartitionSource, totalSize: Long) {
        var offset = 0L
        while (offset < totalSize) {
            checkCancelled()
            val n = minOf(0x1000L, totalSize - offset).toInt()
            val buf = source.readChunk(offset, n)
            usb.writeLargeMemory(address + offset, buf, buf.size)
            offset += buf.size
        }
    }

    private fun writePara(platform: PlatformConfig, buf: ByteArray) {
        if (platform.bl2ParaAddr == 0L) {
            listener.onLog("bl2ParaAddr 0 — params tidak ditulis (lanjut apa adanya)")
            return
        }
        usb.writeMemory(platform.bl2ParaAddr, buf)
    }

    private fun checkPara(platform: PlatformConfig, magic: Long) {
        if (platform.bl2ParaAddr == 0L) return
        val data = usb.readLargeMemory(platform.bl2ParaAddr, 0x200, 0x200)
        if (data.size < 4) throw OptimusException("Baca para gagal")
        val value = java.nio.ByteBuffer.wrap(data, 0, 4)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
        if (value != magic) throw OptimusException(
            "Para magic tidak cocok: 0x${value.toString(16)} (diharapkan 0x${magic.toString(16)})"
        )
    }

    private fun downloadSpl(image: AmlImage, platform: PlatformConfig, secure: Boolean) {
        if (platform.platform != PlatformConfig.PLATFORM_S905X) {
            throw OptimusException(
                "Platform 0x${platform.platform.toString(16)} bukan S905X (0x0811) — " +
                    "download SPL tidak didukung."
            )
        }
        val sub = if (secure) "DDR_ENC" else "DDR"
        val item = image.itemGet("DDR", sub)
            ?: throw OptimusException("Item DDR ($sub) tidak ada di image")
        usb.writeSimpleMemory(platform.control0Reg, AmlUsb.pack1(platform.control0Val))
        usb.writeSimpleMemory(platform.control1Reg, AmlUsb.pack1(platform.control1Val))
        val size = if (platform.ddrSize != 0L) platform.ddrSize else item.size
        downloadFile(platform.ddrLoad, AmlItemSource(image, item), size)
        writePara(platform, AmlUsb.packInts(0x3412cdab, 0x200, 0xc0df, 0, 0, 0))
        usb.run(platform.ddrRun)
        Thread.sleep(8000)
        checkPara(platform, 0x7856efab)
        val socid = usb.identify()
        listener.onLog("Setelah SPL: ${socid.stageName}")
        if (socid.stageMinor == SocId.STAGE_MINOR_IPL) {
            listener.onLog("CheckFileRunState: masih IPL (lanjut apa adanya)")
        }
    }

    private fun updateDdr(platform: PlatformConfig, ubootItem: AmlItem, image: AmlImage) {
        val ubootBytes = image.readItemBytes(ubootItem)
        val chksum = AmlUsb.addsum(ubootBytes)
        val buf = AmlUsb.packInts(
            0x3412cdab, 0x200, 0xc0e0, 0, 0, 1,
            platform.ubootLoad, ubootItem.size, chksum
        ) + ByteArray(100 - 36)
        writePara(platform, buf)
        usb.run(platform.ubootRun)
        Thread.sleep(5000)
        checkPara(platform, 0x7856efab)
        val socid = usb.identify()
        if (socid.stageMinor == SocId.STAGE_MINOR_IPL) {
            listener.onLog("U-Boot belum jalan (masih IPL) — download DDR ulang")
            val sub = "DDR"
            val ddrItem = image.itemGet("DDR", sub)
                ?: throw OptimusException("Item DDR tidak ada di image")
            val size = if (platform.ddrSize != 0L) platform.ddrSize else ddrItem.size
            downloadFile(platform.ddrLoad, AmlItemSource(image, ddrItem), size)
        }
    }

    private fun downloadUboot(image: AmlImage, platform: PlatformConfig, secure: Boolean) {
        val socid = usb.identify()
        if (socid.stageMinor == SocId.STAGE_MINOR_TPL) return
        val sub = if (secure) "UBOOT_ENC" else "UBOOT"
        val item = image.itemGet("UBOOT", sub)
            ?: throw OptimusException("Item U-Boot ($sub) tidak ada di image")
        if (socid.stageMajor == 1 && socid.stageMinor == SocId.STAGE_MINOR_SPL) {
            // G12: download lewat AMLC.
            var seq = 0
            while (true) {
                checkCancelled()
                val (length, offset) = usb.getBootAmlc()
                if (length == 0) break
                val data = image.readItemChunk(item, offset.toLong(), length)
                usb.writeAmlcData(seq, offset.toLong(), data)
                seq++
            }
        } else {
            downloadFile(platform.ubootLoad, AmlItemSource(image, item), item.size)
            if (platform.bl2ParaAddr != 0L) updateDdr(platform, item, image)
            val params = AmlUsb.packInts(
                0x3412cdab, 0x200, 0xc0e1, 0, 0, 0, 1,
                platform.ubootLoad, item.size
            )
            writePara(platform, params)
            usb.identify()
            usb.run(if (platform.bl2ParaAddr != 0L) platform.bl2ParaAddr else platform.ubootRun)
        }
        // U-Boot jalan -> device enumerasi ulang.
        val device = waitForDevice(usb.device.deviceName)
        reopen(device)
    }

    // ---------- partisi ----------

    private fun verifyMedia(sha1: String) {
        usb.bulkCmd("verify sha1sum $sha1", readStatus = false)
        val deadline = System.currentTimeMillis() + 150_000
        while (true) {
            val resp: ByteArray = try {
                usb.bulkCmdStat(5000)
            } catch (e: UsbException) {
                if (System.currentTimeMillis() > deadline) {
                    throw BulkCmdException("Timeout verify: ${e.message}")
                }
                Thread.sleep(1000)
                continue
            }
            if (!resp.startsWithAscii("Continue:34")) {
                val text = resp.trimZeros()
                if (text == "Verify success") return
                throw BulkCmdException("Verify gagal: $text")
            }
            if (System.currentTimeMillis() > deadline) {
                throw BulkCmdException("Timeout verify")
            }
            Thread.sleep(3000)
        }
    }

    private fun downloadMedia(part: RomPartition): PartitionResult {
        listener.onLog("Tulis partisi ${part.name} (${part.size} byte)")
        val memOrStore = if (part.name == "dtb") "mem" else "store"
        usb.checkTplCmd("download $memOrStore ${part.name} ${part.fileType} ${part.size}")
        var offset = 0L
        var seq = 0
        while (offset < part.size) {
            checkCancelled()
            val chunkLen = minOf(65536L, part.size - offset).toInt()
            val chunk = part.source.readChunk(offset, chunkLen)
            var attempt = 0
            while (true) {
                attempt++
                usb.writeMedia(chunk, ackLen = 0x200, seq = seq, retryTimes = 0)
                var ack = usb.devRead(0x200, 5000)
                while (ack.startsWithAscii("Continue:32")) ack = usb.devRead(0x200, 5000)
                if (ack.startsWithAscii("OK!!")) break
                if (attempt >= 3) throw OptimusException(
                    "Download ${part.name} gagal: jawaban bukan OK!! " +
                        "(${ack.trimZeros().take(60)})"
                )
            }
            offset += chunk.size
            seq++
            listener.onProgress(part.name, offset, part.size)
        }
        usb.checkBulkCmd("download get_status")
        var verified = false
        if (part.verifySha1 != null) {
            verifyMedia(part.verifySha1)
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

class OptimusException(message: String) : Exception(message)
