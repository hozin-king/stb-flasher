package com.hozinking.stbflasher

/**
 * Lapisan HDLC untuk protokol download Balong (forth32/balongflash).
 *
 * Frame: 0x7E + perintah (byte pertama tanpa escape, sisanya: 0x7E ->
 * 0x7D 0x5E, 0x7D -> 0x7D 0x5D) + CRC16 (X.25: poly pantul 0x8408,
 * init 0xFFFF, xorout 0xFFFF, disimpan little-endian) + 0x7E.
 * Jawaban dibaca sampai 0x7E penutup, lalu di-unescape (0x7D ->
 * byte berikutnya | 0x20).
 *
 * Perintah download: 0x41 mulai partisi, 0x42 kirim blok (4096 byte),
 * 0x43 tutup partisi. Jawaban sukses: byte[1] == 2, byte[3] = errcode.
 * Perintah sesi: 0x0C versi protokol, 0x45 identifikasi, 0x01 keluar
 * HDLC, 0x0A reset.
 */
object HdlcCrc16 {
    private val table: IntArray = IntArray(256).also { t ->
        for (i in 0 until 256) {
            var crc = i
            repeat(8) {
                crc = if ((crc and 1) != 0) (crc ushr 1) xor 0x8408 else crc ushr 1
            }
            t[i] = crc
        }
    }

    fun crc16(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Int {
        var crc = 0xFFFF
        for (i in offset until offset + length) {
            crc = table[(data[i].toInt() and 0xFF) xor (crc and 0xFF)] xor ((crc ushr 8) and 0xFF)
        }
        return (crc.inv()) and 0xFFFF
    }
}

class HdlcChannel(
    private val port: SerialPort,
    private val log: (String) -> Unit = {}
) {
    // ---------- framing ----------

    fun encodeFrame(cmd: ByteArray): ByteArray {
        val withCrc = cmd + byteArrayOf(
            (HdlcCrc16.crc16(cmd) and 0xFF).toByte(),
            ((HdlcCrc16.crc16(cmd) ushr 8) and 0xFF).toByte()
        )
        val out = ArrayList<Byte>()
        out.add(0x7E.toByte())
        out.add(withCrc[0])
        for (i in 1 until withCrc.size) {
            when (withCrc[i]) {
                0x7E.toByte() -> { out.add(0x7D.toByte()); out.add(0x5E.toByte()) }
                0x7D.toByte() -> { out.add(0x7D.toByte()); out.add(0x5D.toByte()) }
                else -> out.add(withCrc[i])
            }
        }
        out.add(0x7E.toByte())
        return out.toByteArray()
    }

    /**
     * Decode satu frame HDLC: buang 0x7E awal/akhir, unescape (0x7D ->
     * byte berikut | 0x20), buang + verifikasi 2 byte CRC terakhir
     * (little-endian). Kembalian = payload murni (byte 0 = perintah).
     */
    fun decodeFrame(raw: ByteArray): ByteArray {
        val start = raw.indexOf(0x7E.toByte())
        val end = raw.lastIndexOf(0x7E.toByte())
        if (start < 0 || end <= start) return ByteArray(0)
        val out = ArrayList<Byte>()
        var esc = false
        for (i in start + 1 until end) {
            val b = raw[i]
            if (esc) {
                out.add((b.toInt() or 0x20).toByte())
                esc = false
                continue
            }
            if (b == 0x7D.toByte()) {
                esc = true
                continue
            }
            out.add(b)
        }
        if (out.size < 2) return ByteArray(0)
        val payload = out.subList(0, out.size - 2).toByteArray()
        val stored = (out[out.size - 2].toInt() and 0xFF) or
            ((out[out.size - 1].toInt() and 0xFF) shl 8)
        val calc = HdlcCrc16.crc16(payload)
        if (calc != stored) {
            throw BalongException(
                "CRC frame HDLC rusak (hitung 0x${calc.toString(16)}, " +
                    "tersimpan 0x${stored.toString(16)})"
            )
        }
        return payload
    }

    /** Baca sampai buffer diakhiri 0x7E (dan panjang >= 2) atau timeout. */
    private fun readFrame(timeoutMs: Int): ByteArray {
        val deadline = System.currentTimeMillis() + timeoutMs
        val acc = ArrayList<Byte>()
        while (System.currentTimeMillis() < deadline) {
            val remaining = (deadline - System.currentTimeMillis()).toInt().coerceAtLeast(1)
            val chunk = port.readAvailable(4096, minOf(remaining, 1000))
            for (b in chunk) acc.add(b)
            if (acc.size >= 2 && acc.last() == 0x7E.toByte()) break
        }
        return acc.toByteArray()
    }

    // ---------- perintah ----------

    /** Kirim perintah HDLC dan tunggu jawaban (kosong kalau timeout). */
    fun sendCmd(cmd: ByteArray, timeoutMs: Int = 5000): ByteArray {
        port.flushInput()
        port.write(encodeFrame(cmd))
        val raw = readFrame(timeoutMs)
        if (raw.isEmpty()) return ByteArray(0)
        return decodeFrame(raw)
    }

    /** Kirim perintah AT, baca sampai OK/ERROR atau timeout. */
    fun atcmd(cmd: String, timeoutMs: Int = 10_000): String {
        port.flushInput()
        port.write(("AT$cmd\r").toByteArray(Charsets.UTF_8))
        Thread.sleep(100)
        val deadline = System.currentTimeMillis() + timeoutMs
        val acc = StringBuilder()
        while (System.currentTimeMillis() < deadline) {
            val remaining = (deadline - System.currentTimeMillis()).toInt().coerceAtLeast(1)
            val chunk = port.readAvailable(4096, minOf(remaining, 1000))
            if (chunk.isNotEmpty()) acc.append(chunk.toString(Charsets.UTF_8))
            val text = acc.toString()
            if (text.contains("\r\nOK\r\n") || text.contains("\r\nERROR\r\n") ||
                text.contains("ERROR") && text.contains("\r\n")
            ) break
        }
        return acc.toString()
    }

    /** 1 = versi 2.0, 0 = sudah di HDLC (tidak ada jawaban), -1 = versi lain. */
    fun dloadVersion(): Int {
        val res = atcmd("^DLOADVER?")
        if (res.isEmpty()) return 0
        if (res.contains("2.0")) return 1
        log("Versi dload bukan 2.0: ${res.trim().take(120)}")
        return -1
    }

    /** Kirim ^SIGNVER. Jawaban harus "\r\n0\r\n\r\nOK\r\n". */
    fun sendSignver(signType: Int, hash: String, len: Int): Boolean {
        val res = atcmd("^SIGNVER=$signType,0,$hash,$len")
        return res.startsWith("\r\n0\r\n\r\nOK\r\n")
    }

    /** Masuk HDLC lewat AT^DATAMODE. Jawaban harus "\r\nOK\r\n". */
    fun enterHdlc(): Boolean {
        val res = atcmd("^DATAMODE")
        return res.trim() == "OK"
    }

    fun protocolVersion(): String {
        val reply = sendCmd(byteArrayOf(0x0C))
        if (reply.isEmpty()) throw BalongException("Tidak ada jawaban versi protokol (HDLC)")
        if (reply[0] != 0x0D.toByte()) {
            throw BalongException("Jawaban versi protokol tidak valid")
        }
        val len = reply[1].toInt() and 0xFF
        return reply.copyOfRange(2, minOf(2 + len, reply.size)).toString(Charsets.UTF_8)
    }

    fun devIdent(): String {
        val reply = sendCmd(byteArrayOf(0x45))
        if (reply.size <= 2) return ""
        val text = reply.copyOfRange(2, reply.size).toString(Charsets.UTF_8)
        return text.takeWhile { it.code in 0x20..0x7E }.trim()
    }

    fun leaveHdlc() {
        sendCmd(byteArrayOf(0x01))
    }

    fun restartModem() {
        sendCmd(byteArrayOf(0x0A))
        try { atcmd("^RESET", timeoutMs = 3000) } catch (e: Exception) { }
    }

    // ---------- download partisi ----------

    private fun checkAck(reply: ByteArray, what: String) {
        if (reply.isEmpty()) throw BalongException("$what: timeout (tidak ada jawaban)")
        if (reply.size < 4 || reply[1] != 2.toByte()) {
            throw BalongException("$what: jawaban tidak valid (byte[1]=${reply.getOrNull(1)})")
        }
        val err = reply[3].toInt() and 0xFF
        if (err != 0) throw BalongException("$what: ditolak modem, errcode 0x${err.toString(16)}")
    }

    fun dloadStart(code: Long, size: Long) {
        val cmd = byteArrayOf(0x41) +
            be32(code) + be32(size) + byteArrayOf(0, 0, 0)
        checkAck(sendCmd(cmd, timeoutMs = 10_000), "dload_start")
    }

    fun dloadBlock(part: BalongPartition, blk: Int) {
        val remaining = part.size - blk.toLong() * FBLOCK
        val bsize = minOf(FBLOCK.toLong(), remaining).toInt()
        val data = part.source.readChunk(blk.toLong() * FBLOCK, bsize)
        val cmd = byteArrayOf(0x42) +
            be32((blk + 1).toLong()) + be16(bsize.toLong()) + data
        checkAck(sendCmd(cmd, timeoutMs = 10_000), "dload_block #$blk")
    }

    fun dloadEnd(code: Long, size: Long) {
        val cmd = byteArrayOf(0x43) +
            be32(size) + byteArrayOf(0, 0, 0) + be32(code) + ByteArray(11)
        checkAck(sendCmd(cmd, timeoutMs = 10_000), "dload_end")
    }

    /** Tulis semua partisi, dengan progres per partisi. */
    fun flashAll(
        partitions: List<BalongPartition>,
        onPartition: (name: String, done: Long, total: Long) -> Unit,
        isCancelled: () -> Boolean
    ) {
        for (part in partitions) {
            if (isCancelled()) throw InterruptedException("Dibatalkan user")
            log("Flash partisi ${part.name} (${part.size} byte)")
            dloadStart(part.code, part.size)
            val maxBlock = ((part.size + FBLOCK - 1) / FBLOCK).toInt()
            for (blk in 0 until maxBlock) {
                if (isCancelled()) throw InterruptedException("Dibatalkan user")
                dloadBlock(part, blk)
                onPartition(part.name, (blk + 1).toLong() * FBLOCK, part.size)
            }
            dloadEnd(part.code, part.size)
            log("Partisi ${part.name} selesai")
        }
    }

    companion object {
        const val FBLOCK = 4096

        fun be32(value: Long): ByteArray = byteArrayOf(
            ((value ushr 24) and 0xFF).toByte(),
            ((value ushr 16) and 0xFF).toByte(),
            ((value ushr 8) and 0xFF).toByte(),
            (value and 0xFF).toByte()
        )

        fun be16(value: Long): ByteArray = byteArrayOf(
            ((value ushr 8) and 0xFF).toByte(),
            (value and 0xFF).toByte()
        )
    }
}

class BalongException(message: String) : Exception(message)
