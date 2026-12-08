package com.hozinking.stbflasher

/**
 * SocId: 6+ byte identifikasi dari bootROM Amlogic.
 * Byte 0: major, 1: minor, 2: stage_major, 3: stage_minor,
 * byte 4: need_password, byte 5: password_ok.
 * Dipakai untuk deteksi unit yang terkunci password / secure boot.
 */
class SocId(data: ByteArray) {
    val major: Int = data.getOrElse(0) { 0 }.toInt() and 0xFF
    val minor: Int = data.getOrElse(1) { 0 }.toInt() and 0xFF
    val stageMajor: Int = data.getOrElse(2) { 0 }.toInt() and 0xFF
    val stageMinor: Int = data.getOrElse(3) { 0 }.toInt() and 0xFF
    val needPassword: Boolean = data.size > 4 && data[4] != 0.toByte()
    val passwordOk: Boolean = data.size > 5 && data[5] != 0.toByte()

    val stageName: String
        get() = when (stageMinor) {
            STAGE_MINOR_IPL -> "IPL (BootROM)"
            STAGE_MINOR_SPL -> "SPL (BL2)"
            STAGE_MINOR_TPL -> "TPL (U-Boot)"
            else -> "UNKNOWN ($stageMinor)"
        }

    val isLockedByPassword: Boolean
        get() = needPassword && !passwordOk

    override fun toString(): String =
        "$major-$minor-$stageMajor-$stageMinor ($stageName)" +
            " need_password=$needPassword password_ok=$passwordOk"

    companion object {
        const val STAGE_MINOR_IPL = 0
        const val STAGE_MINOR_SPL = 8
        const val STAGE_MINOR_TPL = 16
    }
}
