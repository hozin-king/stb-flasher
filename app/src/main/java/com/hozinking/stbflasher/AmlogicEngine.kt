package com.hozinking.stbflasher

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import java.io.File

/**
 * Engine Amlogic S905X (p212) — implementasi [FlashEngine].
 * Murni Kotlin, tanpa Termux/chroot, tanpa Python: protokol burn Amlogic
 * (ADNL + OPTIMUS) diimplementasi langsung di atas Android USB Host API.
 */
class AmlogicEngine : FlashEngine {
    override val vendorKey: String = "amlogic"
    override val displayName: String = "Amlogic S905X (p212)"
    override val isReady: Boolean = true
    override val notReadyReason: String? = null

    override fun detectDevice(usbManager: UsbManager): UsbDevice? =
        AmlUsb.findBurnDevice(usbManager)

    override fun checkLock(
        usbManager: UsbManager,
        device: UsbDevice,
        listener: BurnListener,
        isCancelled: () -> Boolean
    ): LockStatus {
        val usb = AmlUsb.open(usbManager, device)
        try {
            val socid = usb.identify()
            listener.onLog("SocId: $socid")
            if (socid.isLockedByPassword) return LockStatus.PASSWORD_LOCKED
            if (usb.isAdnlPid) {
                if (socid.stageMinor == SocId.STAGE_MINOR_IPL) {
                    val burn = AdnlBurn(usbManager, usb, listener, isCancelled)
                    val secure = burn.checkSecureBoot()
                    listener.onLog("Secure boot: ${if (secure) "AKTIF" else "tidak aktif"}")
                    if (secure) return LockStatus.SECURE_BOOT
                }
                return LockStatus.UNLOCKED
            }
            // OPTIMUS: cek secure boot (opsional — gagal cek = tidak diketahui).
            val burn = OptimusBurn(usbManager, usb, listener, isCancelled)
            val platform = try {
                null // platform butuh image; cek secure boot pakai reg default.
            } catch (e: Exception) {
                null
            }
            val secure = burn.boardIsSecure(platform) ?: false
            if (secure) return LockStatus.SECURE_BOOT
            return LockStatus.UNLOCKED
        } catch (e: Exception) {
            listener.onLog("Cek kunci gagal: ${e.message}")
            return LockStatus.ERROR
        } finally {
            try { usb.close() } catch (e: Exception) { }
        }
    }

    /** Kirim file password ke STB yang terkunci (OPTIMUS saja). */
    fun submitPassword(
        usbManager: UsbManager,
        device: UsbDevice,
        passwordFile: File,
        listener: BurnListener
    ): Boolean {
        val usb = AmlUsb.open(usbManager, device)
        try {
            usb.sendPassword(passwordFile.readBytes())
            val after = usb.identify()
            listener.onLog("Setelah password: $after")
            return after.passwordOk
        } finally {
            try { usb.close() } catch (e: Exception) { }
        }
    }

    override fun unlockViaBurnMode(
        usbManager: UsbManager,
        device: UsbDevice,
        bootloader: RomPartition,
        listener: BurnListener,
        isCancelled: () -> Boolean
    ) {
        val usb = AmlUsb.open(usbManager, device)
        try {
            val socid = usb.identify()
            if (socid.stageMinor != SocId.STAGE_MINOR_TPL) {
                throw IllegalStateException(
                    "STB masih di tahap ${socid.stageName}, bukan TPL. " +
                        "Unlock lewat burn mode butuh U-Boot sudah jalan — " +
                        "pakai jalur microSD (u-boot-sd.bin) dulu, " +
                        "atau flash ROM lengkap yang membawa DDR+U-Boot."
                )
            }
            if (usb.isAdnlPid) {
                AdnlBurn(usbManager, usb, listener, isCancelled).writePartition(bootloader)
            } else {
                OptimusBurn(usbManager, usb, listener, isCancelled).writePartition(bootloader)
            }
            listener.onLog("Bootloader tidak terkunci berhasil ditulis.")
        } finally {
            try { usb.close() } catch (e: Exception) { }
        }
    }

    override fun flash(
        usbManager: UsbManager,
        device: UsbDevice,
        rom: RomPackage,
        listener: BurnListener,
        isCancelled: () -> Boolean
    ): List<PartitionResult> {
        if (rom is RawSdRom) {
            throw IllegalStateException(
                "Image SD mentah (${rom.displayName}) tidak di-flash lewat burn mode. " +
                    "Tulis langsung ke microSD lewat menu microSD."
            )
        }
        val usb = AmlUsb.open(usbManager, device)
        try {
            when (rom) {
                is AmlImageRom -> {
                    return if (rom.image.isAdnl) {
                        AdnlBurn(usbManager, usb, listener, isCancelled).run(rom.image)
                    } else {
                        OptimusBurn(usbManager, usb, listener, isCancelled).run(rom.image)
                    }
                }
                is PartitionPackageRom -> {
                    // Paket partisi: STB harus sudah di tahap TPL
                    // (U-Boot tidak terkunci sudah jalan, misal lewat SD).
                    val socid = usb.identify()
                    if (socid.stageMinor != SocId.STAGE_MINOR_TPL) {
                        throw IllegalStateException(
                            "Paket partisi butuh STB di tahap TPL " +
                                "(U-Boot tidak terkunci sudah jalan). " +
                                "Saat ini: ${socid.stageName}. " +
                                "Jalankan unlock bootloader lewat microSD dulu."
                        )
                    }
                    val results = ArrayList<PartitionResult>()
                    var hasBootloader = false
                    for (part in rom.partitions) {
                        if (part.name == "bootloader") hasBootloader = true
                        // SHA-1 dihitung di HP untuk verify.
                        listener.onLog("Hitung SHA-1 ${part.name}...")
                        val sha1 = RomInfo.sha1Of(part.source)
                        val withVerify = part.copy(verifySha1 = sha1)
                        if (usb.isAdnlPid) {
                            results.add(
                                AdnlBurn(usbManager, usb, listener, isCancelled)
                                    .writePartition(withVerify)
                            )
                        } else {
                            results.add(
                                OptimusBurn(usbManager, usb, listener, isCancelled)
                                    .writePartition(withVerify)
                            )
                        }
                    }
                    if (usb.isAdnlPid) {
                        AdnlBurn(usbManager, usb, listener, isCancelled)
                            .saveAndReboot(hasBootloader, reset = true)
                    } else {
                        OptimusBurn(usbManager, usb, listener, isCancelled)
                            .finishPackage(reset = true)
                    }
                    return results
                }
                else -> throw IllegalStateException("Jenis ROM tidak dikenal")
            }
        } finally {
            try { usb.close() } catch (e: Exception) { }
        }
    }
}
