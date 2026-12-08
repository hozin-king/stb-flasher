package com.hozinking.stbflasher

import java.io.File

// Uji unit JVM untuk logika murni (tanpa perangkat Android).
// Dijalankan lewat test/run-tests.sh. Bukan bagian APK.

private var passed = 0
private var failed = 0

private fun check(name: String, cond: Boolean, detail: String = "") {
    if (cond) {
        passed++
        println("PASS: $name")
    } else {
        failed++
        println("FAIL: $name $detail")
    }
}

private fun checkEq(name: String, expected: Any?, actual: Any?) =
    check(name, expected == actual, "(diharapkan=$expected, dapat=$actual)")

class FakeSerialPort : SerialPort {
    val written = ArrayList<ByteArray>()
    override fun write(bytes: ByteArray) { written.add(bytes) }
    override fun readAvailable(maxBytes: Int, timeoutMs: Int): ByteArray = ByteArray(0)
    override fun flushInput() {}
    override fun close() {}
}

fun main() {
    // 1. HuaweiCalc vs nilai referensi Python (dari gist plugnburn).
    checkEq("flash 860783030102677", "37654836", HuaweiCalc.flashCode("860783030102677"))
    checkEq("v1 860783030102677", "36340995", HuaweiCalc.unlockV1("860783030102677"))
    checkEq("flash 867010022091625", "57155528", HuaweiCalc.flashCode("867010022091625"))
    checkEq("v1 867010022091625", "62964622", HuaweiCalc.unlockV1("867010022091625"))
    checkEq("flash 867262021234567", "58799980", HuaweiCalc.flashCode("867262021234567"))
    checkEq("v1 867262021234567", "47340105", HuaweiCalc.unlockV1("867262021234567"))
    checkEq("flash 352099001234567", "62216932", HuaweiCalc.flashCode("352099001234567"))
    checkEq("v1 352099001234567", "41996721", HuaweiCalc.unlockV1("352099001234567"))

    // 2. CRC16 HDLC (X.25): nilai cek "123456789" = 0x906E.
    checkEq("crc16 123456789", 0x906E, HdlcCrc16.crc16("123456789".toByteArray(Charsets.US_ASCII)))
    checkEq("crc16 kosong", 0x0000, HdlcCrc16.crc16(ByteArray(0)))

    // 3. HDLC frame round-trip (payload berisi 0x7E dan 0x7D).
    val port = FakeSerialPort()
    val ch = HdlcChannel(port)
    val payload = byteArrayOf(0x41, 0x7E, 0x7D, 0x01, 0x00, 0xFF.toByte())
    val frame = ch.encodeFrame(payload)
    check("frame diawali 0x7E", frame.first() == 0x7E.toByte())
    check("frame diakhiri 0x7E", frame.last() == 0x7E.toByte())
    val decoded = ch.decodeFrame(frame)
    checkEq("decode round-trip", payload.toList(), decoded.toList())
    // CRC yang ditempel = crc16(payload), little-endian.
    val frameBody = frame.copyOfRange(1, frame.size - 1)
    check("frame berisi escape 0x7D 0x5E", frameBody.toList().containsAll(listOf(0x7D.toByte(), 0x5E.toByte())))
    // Frame dengan CRC rusak harus ditolak.
    val badFrame = frame.copyOf()
    badFrame[badFrame.size - 3] = (badFrame[badFrame.size - 3].toInt() xor 0x01).toByte()
    var rejected = false
    try { ch.decodeFrame(badFrame) } catch (e: BalongException) { rejected = true }
    check("frame CRC rusak ditolak", rejected)

    // 4. Parser firmware Balong pada file sintetis.
    val cacheDir = File("/tmp/balong-cache").apply { mkdirs() }
    val fw = BalongFirmware.parse(File("/tmp/test-balong.bin"), cacheDir)
    checkEq("balong dloadId", 1, fw.dloadId)
    checkEq("balong jumlah partisi", 2, fw.partitions.size)
    checkEq("balong partisi 1", "System", fw.partitions[0].name)
    checkEq("balong partisi 2", "WEBUI", fw.partitions[1].name)
    checkEq("balong versi", "21.200.05.00.00", fw.firmwareVersion)
    checkEq("balong platform", "TEST", fw.platform)
    checkEq("balong ukuran partisi 1", 100L, fw.partitions[0].size)
    checkEq("balong ukuran partisi 2 (zlib)", 1100L, fw.partitions[1].size)
    val head2 = fw.partitions[1].source.readChunk(0, 11).toString(Charsets.UTF_8)
    checkEq("balong isi partisi 2 terdekompresi", "hello webui", head2)
    fw.cleanup()

    // 5. Parser image Amlogic pada file sintetis.
    val aml = AmlImage(File("/tmp/test-aml.img"))
    checkEq("aml versi", 1, aml.version)
    checkEq("aml jumlah item", 3, aml.itemCount)
    val parts = aml.partitions()
    checkEq("aml jumlah partisi", 1, parts.size)
    checkEq("aml nama partisi", "bootloader", parts[0].subType)
    val platText = aml.platformText()
    check("aml platformText ada", platText != null)
    val cfg = PlatformConfig(platText ?: "")
    checkEq("aml platform", 0x0811L, cfg.platform)
    checkEq("aml ddrLoad", 0x10000000L, cfg.ddrLoad)
    checkEq("aml control0", 0xc110419cL, cfg.control0Reg)
    checkEq("aml control0 val", 0xb1L, cfg.control0Val)

    // 6. SocId.
    val soc = SocId(byteArrayOf(0, 0, 0, 16, 1, 0))
    checkEq("socid stage TPL", 16, soc.stageMinor)
    check("socid password locked", soc.isLockedByPassword)
    check("socid stageName TPL", soc.stageName.startsWith("TPL"))

    println("---")
    println("lolos=$passed gagal=$failed")
    if (failed > 0) kotlin.system.exitProcess(1)
}
