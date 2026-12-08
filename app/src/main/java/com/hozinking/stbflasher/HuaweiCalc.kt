package com.hozinking.stbflasher

import java.security.MessageDigest

/**
 * Kalkulator kode Huawei dari IMEI — port dari algoritma publik
 * v1/v2/v201 (gist plugnburn, "Huawei modem unlock/flash code
 * generator for algos v1/v2/v201").
 *
 * Yang dipakai untuk E5577 (Auth V4) HANYA flash code:
 *   flash = encrypt_v1(imei, "e630upgrade")
 * Flash code inilah yang diminta updater firmware 21.180.99.05.00.
 *
 * Kode unlock V1/V2/V3 TIDAK bisa unlock E5577 (Auth V4) — dinyatakan
 * jelas di UI, bukan disembunyikan. Unlock code V4 TIDAK BISA dihitung
 * dari IMEI/hash secara publik: tidak ada kalkulasi langsung V4 yang
 * tersedia; hash NV harus dikonversi lewat layanan (misal DC-Unlocker
 * / situs unlock, berbayar). Aplikasi ini TIDAK berpura-pura bisa
 * menghitung NCK V4.
 *
 * Verifikasi port (disilangkan dengan implementasi Python yang sama):
 *   860783030102677 -> flash 37654836, v1 36340995
 *   867010022091625 -> flash 57155528, v1 62964622
 */
object HuaweiCalc {
    fun flashCode(imei: String): String {
        requireValidImei(imei)
        return encryptV1(imei, "e630upgrade")
    }

    /**
     * Kode unlock V1 (lama). TIDAK BERLAKU untuk E5577 — hanya ditampilkan
     * sebagai referensi dengan label yang jelas di UI.
     */
    fun unlockV1(imei: String): String {
        requireValidImei(imei)
        return encryptV1(imei, "hwe620datacard")
    }

    private fun requireValidImei(imei: String) {
        require(imei.length == 15 && imei.all { it.isDigit() }) {
            "IMEI harus 15 digit angka"
        }
    }

    private fun encryptV1(imei: String, key: String): String {
        val salt = md5Hex(key).substring(8, 24)
        val digest = md5((imei + salt).lowercase().toByteArray(Charsets.UTF_8))
        var code = 0L
        for (i in 0 until 4) {
            val b = (digest[i].toInt() and 0xFF) xor
                (digest[4 + i].toInt() and 0xFF) xor
                (digest[8 + i].toInt() and 0xFF) xor
                (digest[12 + i].toInt() and 0xFF)
            code += b.toLong() shl ((3 - i) * 8)
        }
        return ((code and 0x1ffffffL) or 0x2000000L).toString()
    }

    private fun md5(data: ByteArray): ByteArray =
        MessageDigest.getInstance("MD5").digest(data)

    private fun md5Hex(text: String): String =
        md5(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}
