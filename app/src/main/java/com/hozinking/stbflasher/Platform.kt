package com.hozinking.stbflasher

/**
 * Parser config platform dari item ('conf','platform') di dalam image.
 * Format tiap baris: "Key: value" atau "Key=value".
 * Wajib ada: Platform, DDRLoad, DDRRun, Control0, Control1.
 * Default: UbootLoad = DDRLoad, UbootRun = DDRRun.
 */
class PlatformConfig(text: String) {
    var platform: Long = 0
    var ddrLoad: Long = 0
    var ddrRun: Long = 0
    var ubootLoad: Long = 0
    var ubootRun: Long = 0
    var binPara: Long = 0
    var ubootDown: Long = 0
    var ubootDecomp: Long = 0
    var ubootEncDown: Long = 0
    var ubootEncRun: Long = 0
    var uboot: Long = 0
    var encryptReg: Long = 0
    var bl2ParaAddr: Long = 0
    var control0Reg: Long = 0
    var control0Val: Long = 0
    var control1Reg: Long = 0
    var control1Val: Long = 0
    var encryptReg0: Long = 0
    var encryptReg1: Long = 0
    var encryptReg2: Long = 0
    var needPassword: Long = 0
    var ddrSize: Long = 0
    var encChipId1: Long = 0
    var encChipId2: Long = 0

    init {
        val seen = HashSet<String>()
        for (raw in text.split("\n")) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            for ((key, fn) in parsers()) {
                if (line.startsWith(key)) {
                    fn(line.substring(key.length))
                    seen.add(key)
                    break
                }
            }
        }
        if (ubootLoad == 0L) ubootLoad = ddrLoad
        if (ubootRun == 0L) ubootRun = ddrRun
        if (control0Reg == 0L) { control0Reg = 0xc110419c; control0Val = 0xb1 }
        if (control1Reg == 0L) { control1Reg = 0xc1104174; control1Val = 0x5183 }
        val missing = listOf("Platform:", "DDRLoad:", "DDRRun:")
            .filter { it !in seen }
        if (missing.isNotEmpty()) throw IllegalArgumentException(
            "Config platform tidak lengkap, kurang: ${missing.joinToString()}"
        )
    }

    private fun parsers(): List<Pair<String, (String) -> Unit>> = listOf(
        "Platform:" to { v: String -> platform = v.trim().parseNum() },
        "DDRLoad:" to { v: String -> ddrLoad = v.trim().parseNum() },
        "DDRRun:" to { v: String -> ddrRun = v.trim().parseNum() },
        "UbootLoad:" to { v: String -> ubootLoad = v.trim().parseNum() },
        "UbootRun:" to { v: String -> ubootRun = v.trim().parseNum() },
        "BinPara:" to { v: String -> binPara = v.trim().parseNum() },
        "Uboot_down:" to { v: String -> ubootDown = v.trim().parseNum() },
        "Uboot_decomp:" to { v: String -> ubootDecomp = v.trim().parseNum() },
        "Uboot_enc_down:" to { v: String -> ubootEncDown = v.trim().parseNum() },
        "Uboot_enc_run:" to { v: String -> ubootEncRun = v.trim().parseNum() },
        "Uboot:" to { v: String -> uboot = v.trim().parseNum() },
        "Encrypt_reg:" to { v: String -> encryptReg = v.trim().parseNum() },
        "bl2ParaAddr=" to { v: String -> bl2ParaAddr = v.trim().parseNum() },
        "Control0=" to { v: String ->
            val p = v.trim().split(":")
            control0Reg = p[0].parseNum(); control0Val = p[1].parseNum()
        },
        "Control1=" to { v: String ->
            val p = v.trim().split(":")
            control1Reg = p[0].parseNum(); control1Val = p[1].parseNum()
        },
        "Encrypt_reg0=" to { v: String -> encryptReg0 = v.trim().parseNum() },
        "Encrypt_reg1=" to { v: String -> encryptReg1 = v.trim().parseNum() },
        "Encrypt_reg2=" to { v: String -> encryptReg2 = v.trim().parseNum() },
        "needPassword=" to { v: String -> needPassword = v.trim().parseNum() },
        "DDRSize:" to { v: String -> ddrSize = v.trim().parseNum() },
        "enc_chip_id1:" to { v: String -> encChipId1 = v.trim().parseNum() },
        "enc_chip_id2:" to { v: String -> encChipId2 = v.trim().parseNum() }
    )

    private fun String.parseNum(): Long {
        val s = trim()
        return try {
            if (s.startsWith("0x") || s.startsWith("0X")) s.substring(2).toLong(16)
            else s.toLong(10)
        } catch (e: NumberFormatException) {
            0L
        }
    }

    companion object {
        /** Platform S905X (GXL) yang didukung jalur download SPL. */
        const val PLATFORM_S905X = 0x0811L
    }
}
