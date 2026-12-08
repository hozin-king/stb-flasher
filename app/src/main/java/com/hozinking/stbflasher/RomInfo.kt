package com.hozinking.stbflasher

import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

/**
 * Sumber byte sebuah partisi — bisa dari item image Amlogic atau file biasa.
 * Dipakai agar engine burn tidak peduli asal partisi (image / paket / file).
 */
interface PartitionSource {
    fun readChunk(offset: Long, length: Int): ByteArray
    fun size(): Long
}

class AmlItemSource(private val image: AmlImage, private val item: AmlItem) : PartitionSource {
    override fun readChunk(offset: Long, length: Int): ByteArray =
        image.readItemChunk(item, offset, length)
    override fun size(): Long = item.size
}

class FileSource(private val file: File) : PartitionSource {
    override fun readChunk(offset: Long, length: Int): ByteArray {
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(offset)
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
    override fun size(): Long = file.length()
}

data class RomPartition(
    val name: String,
    val size: Long,
    val source: PartitionSource,
    /** Teks "sha1sum <hex>" dari item VERIFY (image Amlogic), atau null. */
    val verifySha1: String? = null,
    val fileType: String = "normal"
)

/**
 * ROM yang dipilih user. Tiga jenis:
 * - [AmlImageRom]: aml_upgrade_package.img (ADNL atau OPTIMUS).
 * - [PartitionPackageRom]: paket custom (CendrawasihTV dkk) berisi
 *   file partisi + flash.sh, diekstrak ke folder.
 * - [RawSdRom]: image SD mentah (misal Armbian) — ditulis ke microSD,
 *   bukan lewat burn mode.
 */
sealed class RomPackage {
    abstract val displayName: String
    abstract val size: Long
    abstract val partitions: List<RomPartition>
    abstract val wifiMarkers: List<String>
    abstract val kindLabel: String
}

class AmlImageRom(val file: File, val image: AmlImage) : RomPackage() {
    val protocol: String get() = image.protocol
    val platform: PlatformConfig? = try {
        image.platformText()?.let { PlatformConfig(it) }
    } catch (e: Exception) {
        null
    }

    override val displayName: String get() = file.name
    override val size: Long get() = file.length()
    override val kindLabel: String get() = "Image Amlogic ($protocol)"
    override val partitions: List<RomPartition> = image.partitions().map { item ->
        val verifyText = image.itemGet("VERIFY", item.subType)
            ?.let { image.readItemBytes(it, 256).toString(Charsets.UTF_8).trim() }
        val sha1 = verifyText
            ?.substringAfter("sha1sum", "")
            ?.trim()
            ?.takeIf { it.matches(Regex("[0-9a-fA-F]{40}")) }
        RomPartition(
            name = item.subType,
            size = item.size,
            source = AmlItemSource(image, item),
            verifySha1 = sha1,
            fileType = item.fileTypeName
        )
    }
    override val wifiMarkers: List<String> = RomInfo.scanWifiMarkers(file, image)
}

class PartitionPackageRom(
    val dir: File,
    override val partitions: List<RomPartition>,
    val hasFlashSh: Boolean
) : RomPackage() {
    override val displayName: String get() = dir.name
    override val size: Long get() = partitions.sumOf { it.size }
    override val kindLabel: String get() = "Paket partisi custom"
    override val wifiMarkers: List<String> = emptyList()
}

class RawSdRom(val file: File) : RomPackage() {
    override val displayName: String get() = file.name
    override val size: Long get() = file.length()
    override val partitions: List<RomPartition> = emptyList()
    override val kindLabel: String get() = "Image SD mentah (Armbian/dll)"
    override val wifiMarkers: List<String> = RomInfo.scanWifiMarkers(file, null)
}

object RomInfo {
    /** Penanda chip WiFi yang umum di board p212 / S905X. */
    private val WIFI_MARKERS = listOf(
        "AP6330", "AP6255", "AP6212", "AP6181",
        "RTL8723", "RTL8189", "RTL8821", "RTL8192",
        "BCM4330", "BCM43438", "BCM43455", "BCM43",
        "SSV6051", "SSV6",
        "MT7601", "MT7668",
        "QCA9377", "QCA6174"
    )

    /**
     * Deteksi jenis ROM dari file yang dipilih user.
     * @param extractDir folder kerja untuk mengekstrak paket (akan dibersihkan).
     */
    fun detect(file: File, extractDir: File): RomPackage {
        // 1. Image Amlogic (magic 0x27B51956).
        try {
            val image = AmlImage(file)
            return AmlImageRom(file, image)
        } catch (e: IllegalArgumentException) {
            // Bukan image Amlogic, lanjut ke deteksi lain.
        }
        // 2. Paket partisi (.zip / .tar.gz).
        val lower = file.name.lowercase()
        if (lower.endsWith(".zip") || lower.endsWith(".tar.gz") || lower.endsWith(".tgz")) {
            return detectPackage(file, extractDir)
        }
        // 3. Image SD mentah (MBR / GPT / ext4).
        if (isRawSdImage(file)) return RawSdRom(file)
        throw IllegalArgumentException(
            "Format ROM tidak dikenali: ${file.name}. " +
                "Pakai aml_upgrade_package.img, paket .zip/.tar.gz berisi partisi, " +
                "atau image SD mentah."
        )
    }

    private fun detectPackage(file: File, extractDir: File): PartitionPackageRom {
        if (extractDir.exists()) extractDir.deleteRecursively()
        extractDir.mkdirs()
        val lower = file.name.lowercase()
        var hasFlashSh = false
        if (lower.endsWith(".zip")) {
            java.util.zip.ZipFile(file).use { zip ->
                val entries = zip.entries().toList()
                hasFlashSh = entries.any { it.name.endsWith("flash.sh") }
                for (entry in entries) {
                    if (entry.isDirectory) continue
                    val out = File(extractDir, File(entry.name).name)
                    zip.getInputStream(entry).use { input ->
                        out.outputStream().use { output -> input.copyTo(output) }
                    }
                }
            }
        } else {
            // .tar.gz: butuh root + tar.
            val result = RootShell.runSu("tar -xzf '${file.absolutePath}' -C '${extractDir.absolutePath}'")
            if (result.exitCode != 0) throw IllegalArgumentException(
                "Gagal mengekstrak .tar.gz (butuh root + tar): ${result.stderr.ifBlank { result.stdout }}"
            )
            hasFlashSh = File(extractDir, "flash.sh").exists()
        }
        val parts = extractDir.listFiles()
            ?.filter { it.isFile && it.name.lowercase().endsWith(".img") }
            ?.map { img ->
                RomPartition(
                    name = img.nameWithoutExtension.lowercase(),
                    size = img.length(),
                    source = FileSource(img),
                    verifySha1 = null,
                    fileType = "normal"
                )
            } ?: emptyList()
        if (parts.isEmpty()) throw IllegalArgumentException(
            "Paket tidak berisi file partisi *.img."
        )
        return PartitionPackageRom(extractDir, parts, hasFlashSh)
    }

    private fun isRawSdImage(file: File): Boolean {
        if (file.length() < 2048) return false
        RandomAccessFile(file, "r").use { raf ->
            val head = ByteArray(2048)
            raf.read(head)
            // MBR signature 0x55AA di offset 510.
            if (head[510] == 0x55.toByte() && head[511] == 0xAA.toByte()) return true
            // GPT header "EFI PART" di offset 512.
            if (head.copyOfRange(512, 520).toString(Charsets.UTF_8) == "EFI PART") return true
            // ext4 magic 0xEF53 di offset 1080.
            if (head[1080] == 0x53.toByte() && head[1081] == 0xEF.toByte()) return true
        }
        return false
    }

    /** Cari penanda chip WiFi di partisi dtb + 8 MB pertama file. */
    fun scanWifiMarkers(file: File, image: AmlImage?): List<String> {
        val found = LinkedHashSet<String>()
        val haystacks = ArrayList<ByteArray>()
        image?.itemGet("dtb", "meson1")?.let {
            haystacks.add(image.readItemBytes(it, 1024 * 1024))
        }
        image?.itemGet("dtb", "meson1_ENC")?.let {
            haystacks.add(image.readItemBytes(it, 1024 * 1024))
        }
        RandomAccessFile(file, "r").use { raf ->
            val n = minOf(file.length(), 8L * 1024 * 1024).toInt()
            val buf = ByteArray(n)
            raf.read(buf)
            haystacks.add(buf)
        }
        for (hay in haystacks) {
            val upper = hay.toString(Charsets.ISO_8859_1).uppercase()
            for (marker in WIFI_MARKERS) {
                if (upper.contains(marker)) found.add(marker)
            }
        }
        return found.toList()
    }

    fun sha1Hex(data: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-1")
        return md.digest(data).joinToString("") { "%02x".format(it) }
    }

    /** SHA-1 streaming untuk partisi besar (misal system.img). */
    fun sha1Of(source: PartitionSource): String {
        val md = MessageDigest.getInstance("SHA-1")
        var offset = 0L
        val total = source.size()
        while (offset < total) {
            val n = minOf(1024L * 1024, total - offset).toInt()
            md.update(source.readChunk(offset, n))
            offset += n
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
