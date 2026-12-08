package com.hozinking.stbflasher

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager

/**
 * Kontrak modul vendor di dalam apk ini.
 *
 * Apk ini SATU apk yang menampung beberapa modul vendor (engine per
 * vendor), dipilih dari layar utama (tab). Setiap vendor yang didukung
 * mengimplementasikan [VendorModule]; modul flash (STB) memakai
 * [FlashEngine], modul modem memakai operasinya sendiri.
 * Modul yang belum siap TIDAK didaftarkan sebagai engine — dicatat
 * sebagai [UpcomingModule] saja, tanpa kode palsu/stub.
 */
interface VendorModule {
    /** Kunci unik modul, misal "amlogic" / "huawei". */
    val vendorKey: String

    /** Nama tampil, misal "Amlogic S905X (p212)" / "Huawei E5577 (MiFi)". */
    val displayName: String

    /** True kalau modul ini sudah bisa dipakai penuh. */
    val isReady: Boolean

    /** Alasan kalau belum bisa dipakai (null kalau isReady). */
    val notReadyReason: String?

    /** Cari perangkat vendor ini yang sedang terhubung lewat USB OTG. */
    fun detectDevice(usbManager: UsbManager): UsbDevice?
}

/** Kontrak modul flash (STB) — turunan dari [VendorModule]. */
interface FlashEngine : VendorModule {
    /**
     * Cek status kunci bootloader. Mengembalikan [LockStatus].
     * Tidak mengubah apa pun di STB.
     */
    fun checkLock(
        usbManager: UsbManager,
        device: UsbDevice,
        listener: BurnListener,
        isCancelled: () -> Boolean
    ): LockStatus

    /**
     * Tulis bootloader.img yang tidak terkunci ke partisi bootloader lewat
     * burn mode. Hanya jalan kalau STB sudah di tahap TPL (U-Boot jalan);
     * kalau masih di BootROM, lempar [IllegalStateException] yang jelas.
     */
    fun unlockViaBurnMode(
        usbManager: UsbManager,
        device: UsbDevice,
        bootloader: RomPartition,
        listener: BurnListener,
        isCancelled: () -> Boolean
    )

    /**
     * Flash ROM penuh. Mengembalikan hasil per partisi (termasuk status
     * verify). TIDAK PERNAH menghapus bootloader.
     */
    fun flash(
        usbManager: UsbManager,
        device: UsbDevice,
        rom: RomPackage,
        listener: BurnListener,
        isCancelled: () -> Boolean
    ): List<PartitionResult>
}

/** Status kunci bootloader, netral terhadap vendor. */
enum class LockStatus(val label: String) {
    UNKNOWN("BELUM DICEK"),
    UNLOCKED("TIDAK TERKUNCI"),
    PASSWORD_LOCKED("TERKUNCI (PASSWORD)"),
    SECURE_BOOT("SECURE BOOT AKTIF"),
    ERROR("GAGAL DICEK")
}

/** Hasil per partisi setelah flash + verify. */
data class PartitionResult(
    val name: String,
    val size: Long,
    val verified: Boolean,
    val note: String = ""
)

/** Callback jalannya proses burn ke UI. */
interface BurnListener {
    fun onLog(line: String)
    fun onProgress(label: String, done: Long, total: Long)
    fun onPartitionDone(result: PartitionResult)
}

/**
 * Modul vendor yang BELUM dibangun — hanya metadata untuk layar pilih
 * perangkat. Bukan engine, bukan stub: tidak ada kode flash vendor itu
 * di apk ini sampai modelnya diketahui.
 */
data class UpcomingModule(
    val vendorKey: String,
    val displayName: String,
    val note: String
)

/** Daftar modul yang ada di apk ini. */
object ModuleRegistry {
    val engines: List<VendorModule> = listOf(
        AmlogicEngine(),
        HuaweiE5577Engine()
    )

    val upcoming: List<UpcomingModule> = emptyList()

    fun engineFor(key: String): VendorModule? =
        engines.firstOrNull { it.vendorKey == key }

    /** Semua tab yang tampil di layar utama: modul siap + modul menyusul. */
    fun allTabs(): List<Pair<String, String>> =
        engines.map { it.vendorKey to it.displayName } +
            upcoming.map { it.vendorKey to it.displayName }
}
