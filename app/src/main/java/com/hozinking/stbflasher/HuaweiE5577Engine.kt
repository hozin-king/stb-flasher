package com.hozinking.stbflasher

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import java.io.File

/** Info perangkat E5577 yang dibaca lewat AT command. */
data class HuaweiDeviceInfo(
    val imei: String,
    val model: String,
    val firmware: String,
    val lockRaw: String,
    val raw: String
)

/**
 * Engine Huawei E5577 (MiFi) — implementasi [VendorModule].
 *
 * Yang bisa dilakukan di dalam apk (nyata, bukan stub):
 * - deteksi E5577 via USB OTG (modem 0x12D1:0x1C05 / download 0x12D1:0x1442),
 * - baca IMEI/model/firmware/status kunci lewat AT command,
 * - hitung flash code dari IMEI (algo v1 publik),
 * - baca NV hash (AT^NVRDEX=50503,0,128) untuk unlock V4,
 * - masukkan kode unlock (AT^CARDLOCK),
 * - masuk download mode (AT^GODLOAD) + flash firmware Balong
 *   (21.180.99.05.00 lalu 21.200.05.00.00) lewat protokol HDLC
 *   forth32/balongflash yang di-port ke Kotlin.
 *
 * Yang TIDAK bisa dilakukan di apk (jujur, bukan disembunyikan):
 * - menghitung NCK V4 dari hash: tidak ada kalkulasi publik V4;
 *   hash harus dikonversi lewat layanan (DC-Unlocker / situs unlock).
 * - partisi firmware LZMA: tidak ada library LZMA di Android.
 *
 * Firmware Huawei TIDAK dibundle — user yang sediakan filenya.
 */
class HuaweiE5577Engine : VendorModule {
    override val vendorKey: String = "huawei"
    override val displayName: String = "Huawei E5577 (MiFi)"
    override val isReady: Boolean = true
    override val notReadyReason: String? = null

    override fun detectDevice(usbManager: UsbManager): UsbDevice? {
        var download: UsbDevice? = null
        for (device in usbManager.deviceList.values) {
            if (device.vendorId != VENDOR_HUAWEI) continue
            if (device.productId == PID_MODEM) return device
            if (device.productId == PID_DOWNLOAD) download = device
        }
        return download
    }

    fun isDownloadMode(device: UsbDevice): Boolean =
        device.productId == PID_DOWNLOAD

    /** Cari port AT yang menjawab: coba semua interface USB, lalu node tty root. */
    fun openAtPort(usbManager: UsbManager, device: UsbDevice): SerialPort? {
        for (port in UsbSerialPort.openCandidates(usbManager, device)) {
            try {
                val channel = HdlcChannel(port)
                if (channel.atcmd("", timeoutMs = 3000).contains("OK")) return port
            } catch (e: Exception) {
            }
            try { port.close() } catch (e: Exception) { }
        }
        if (RootShell.isRooted()) {
            for (node in TtySerialPort.listNodes()) {
                try {
                    val port = TtySerialPort(node)
                    val channel = HdlcChannel(port)
                    if (channel.atcmd("", timeoutMs = 3000).contains("OK")) return port
                    port.close()
                } catch (e: Exception) {
                }
            }
        }
        return null
    }

    fun readDeviceInfo(port: SerialPort): HuaweiDeviceInfo {
        val ch = HdlcChannel(port)
        val ati = ch.atcmd("I")
        val imeiRaw = ch.atcmd("+CGSN")
        val imei = Regex("[0-9]{15}").find(imeiRaw)?.value ?: ""
        val modelRaw = ch.atcmd("+CGMM")
        val fwRaw = ch.atcmd("+CGMR")
        val lockRaw = ch.atcmd("^CARDLOCK?")
        val model = modelRaw.lines().firstOrNull { it.isNotBlank() && !it.startsWith("AT") }?.trim() ?: ""
        val firmware = fwRaw.lines().firstOrNull { it.isNotBlank() && !it.startsWith("AT") }?.trim() ?: ""
        val raw = listOf(ati, imeiRaw, modelRaw, fwRaw, lockRaw).joinToString("\n")
        return HuaweiDeviceInfo(imei, model, firmware, lockRaw.trim(), raw)
    }

    /** Baca NV hash untuk unlock V4. Hanya jalan di firmware 21.180.99.05.00. */
    fun readNvHash(port: SerialPort): String {
        val ch = HdlcChannel(port)
        val res = ch.atcmd("^NVRDEX=50503,0,128", timeoutMs = 15_000)
        val m = Regex("\\^NVRDEX:\\s*50503,0,128,([0-9A-Fa-f ]+)").find(res)
            ?: throw HuaweiException(
                "AT^NVRDEX gagal — jawaban: ${res.trim().take(120)}. " +
                    "Perintah ini hanya jalan setelah flash firmware 21.180.99.05.00."
            )
        return m.groupValues[1].replace(" ", "").uppercase()
    }

    /** Masukkan kode unlock (NCK) lewat AT^CARDLOCK. */
    fun enterUnlockCode(port: SerialPort, code: String): Boolean {
        val ch = HdlcChannel(port)
        val res = ch.atcmd("^CARDLOCK=\"$code\"", timeoutMs = 15_000)
        return res.contains("OK")
    }

    /** Hitung flash code dari IMEI (dipakai updater firmware 21.180.99.05.00). */
    fun computeFlashCode(imei: String): String = HuaweiCalc.flashCode(imei)

    /** Masuk download mode (AT^GODLOAD), tunggu device 0x12D1:0x1442. */
    fun enterDownloadMode(usbManager: UsbManager, atPort: SerialPort): UsbDevice {
        val ch = HdlcChannel(atPort)
        ch.atcmd("^GODLOAD", timeoutMs = 5000)
        val deadline = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < deadline) {
            for (device in usbManager.deviceList.values) {
                if (device.vendorId == VENDOR_HUAWEI && device.productId == PID_DOWNLOAD) {
                    return device
                }
            }
            Thread.sleep(500)
        }
        throw HuaweiException(
            "E5577 tidak muncul di download mode (0x12D1:0x1442) setelah AT^GODLOAD."
        )
    }

    /**
     * Flash firmware Balong dari dalam apk. File firmware (.exe updater
     * atau .bin) disediakan user — TIDAK dibundle.
     */
    fun flashFirmware(
        usbManager: UsbManager,
        downloadDevice: UsbDevice,
        firmwareFile: File,
        cacheDir: File,
        listener: BurnListener,
        isCancelled: () -> Boolean
    ): List<PartitionResult> {
        val fw = BalongFirmware.parse(firmwareFile, cacheDir)
        try {
            listener.onLog("Firmware: ${fw.firmwareVersion} (${fw.dloadTypeLabel}, dload_id ${fw.dloadId})")
            listener.onLog("Platform: ${fw.platform.ifBlank { "-" }}, partisi: ${fw.partitions.size}")
            if (fw.hasSignature) {
                listener.onLog("Tanda tangan digital: ada (${fw.signLen} byte)")
            }
            // Cari port download: coba semua interface USB, lalu node tty root.
            var channel: HdlcChannel? = null
            var usedPort: SerialPort? = null
            var alreadyHdlc = false
            for (port in UsbSerialPort.openCandidates(usbManager, downloadDevice)) {
                try {
                    val ch = HdlcChannel(port, listener::onLog)
                    val ver = ch.dloadVersion()
                    if (ver == 1 || ver == 0) {
                        channel = ch
                        usedPort = port
                        alreadyHdlc = (ver == 0)
                        break
                    }
                } catch (e: Exception) {
                }
                try { port.close() } catch (e: Exception) { }
            }
            if (channel == null && RootShell.isRooted()) {
                for (node in TtySerialPort.listNodes()) {
                    try {
                        val port = TtySerialPort(node)
                        val ch = HdlcChannel(port, listener::onLog)
                        val ver = ch.dloadVersion()
                        if (ver == 1 || ver == 0) {
                            channel = ch
                            usedPort = port
                            alreadyHdlc = (ver == 0)
                            break
                        }
                        port.close()
                    } catch (e: Exception) {
                    }
                }
            }
            val hdlc = channel
                ?: throw HuaweiException("Port download tidak ditemukan / tidak menjawab ^DLOADVER?")
            try {
                if (fw.hasSignature) {
                    listener.onLog("Kirim ^SIGNVER...")
                    if (!hdlc.sendSignver(fw.signType, fw.signHash, fw.signLen)) {
                        throw HuaweiException("^SIGNVER ditolak modem")
                    }
                }
                if (!alreadyHdlc) {
                    listener.onLog("Masuk HDLC (AT^DATAMODE)...")
                    if (!hdlc.enterHdlc()) {
                        throw HuaweiException("AT^DATAMODE ditolak (mungkin butuh mode tanda tangan)")
                    }
                } else {
                    listener.onLog("Modem sudah di HDLC")
                }
                val proto = hdlc.protocolVersion()
                listener.onLog("Versi protokol: $proto")
                val ident = hdlc.devIdent()
                listener.onLog("Identifikasi: ${ident.ifBlank { "-" }}")
                hdlc.flashAll(fw.partitions, { name, done, total ->
                    listener.onProgress(name, done, total)
                }, isCancelled)
                val results = fw.partitions.map { part ->
                    val r = PartitionResult(part.name, part.size, true, "ack per blok HDLC")
                    listener.onPartitionDone(r)
                    r
                }
                hdlc.restartModem()
                listener.onLog("Flash selesai, modem restart")
                return results
            } finally {
                try { usedPort?.close() } catch (e: Exception) { }
            }
        } finally {
            fw.cleanup()
        }
    }

    companion object {
        const val VENDOR_HUAWEI = 0x12d1
        const val PID_MODEM = 0x1c05 // mode normal/modem E5577
        const val PID_DOWNLOAD = 0x1442 // mode download Balong
    }
}

class HuaweiException(message: String) : Exception(message)
