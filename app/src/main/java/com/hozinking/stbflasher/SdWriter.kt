package com.hozinking.stbflasher

import java.io.File

/** Satu perangkat block removable (microSD) yang terlihat lewat sysfs. */
data class SdDevice(val node: String, val sizeBytes: Long, val label: String)

/**
 * Tulis image ke microSD lewat root dd. Dipakai untuk:
 * - u-boot-sd.bin (bootcard unlock bootloader ala CendrawasihTV),
 * - image SD mentah (Armbian).
 * TIDAK PERNAH menulis ke storage internal HP: hanya node block yang
 * removable==1 yang ditawarkan ke user.
 */
object SdWriter {
    /** Daftar block device removable (microSD), beserta ukurannya. */
    fun listSdDevices(): List<SdDevice> {
        val out = ArrayList<SdDevice>()
        val result = RootShell.runSu(
            "for d in /sys/block/mmcblk* /sys/block/sd*; do " +
                "[ -f \"\$d/removable\" ] && [ \"\$(cat \$d/removable)\" = \"1\" ] && " +
                "echo \"\$(basename \$d) \$(cat \$d/size)\"; done"
        )
        if (result.exitCode != 0) return out
        for (line in result.stdout.lines()) {
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size < 2) continue
            val sectors = parts[1].toLongOrNull() ?: continue
            val node = "/dev/block/${parts[0]}"
            out.add(SdDevice(node, sectors * 512, parts[0]))
        }
        return out
    }

    /**
     * Tulis file image ke node block dengan dd. Mengembalikan true kalau
     * dd selesai dengan exit 0. Progres dilaporkan sebagai byte tertulis.
     */
    fun writeImage(
        device: SdDevice,
        imageFile: File,
        onProgress: (written: Long, total: Long) -> Unit
    ): Boolean {
        val total = imageFile.length()
        val cmd = "dd if='${imageFile.absolutePath}' of='${device.node}' " +
            "bs=4M status=progress conv=fsync"
        val progressRegex = Regex("(\\d+) bytes")
        val code = RootShell.runSuStreaming(cmd, onStderrLine = { line ->
            // dd status=progress menulis "\r<bytes> bytes ... copied".
            progressRegex.find(line)?.let { m ->
                val written = m.groupValues[1].toLongOrNull() ?: return@let
                onProgress(written, total)
            }
        })
        if (code != 0) return false
        // Verifikasi ringan: baca 1 MB pertama dan bandingkan.
        val check = RootShell.runSu(
            "cmp -n 1048576 '${imageFile.absolutePath}' '${device.node}'"
        )
        return check.exitCode == 0
    }
}
