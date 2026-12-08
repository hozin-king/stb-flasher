package com.hozinking.stbflasher

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbManager
import java.io.File
import java.io.RandomAccessFile

/**
 * Port serial generik untuk bicara ke modem/router Huawei lewat USB.
 * Dua implementasi: USB Host API (utama, tanpa root) dan node tty
 * /dev/ttyUSB* (fallback di HP root).
 *
 * Baud 115200 hanya relevan untuk UART sungguhan; untuk endpoint bulk
 * USB, data mengalir apa adanya — jadi tidak ada pengaturan baud di sini.
 */
interface SerialPort {
    fun write(bytes: ByteArray)
    /** Baca byte yang tersedia, menunggu sampai timeoutMs. Bisa kosong. */
    fun readAvailable(maxBytes: Int, timeoutMs: Int): ByteArray
    fun flushInput()
    fun close()
}

/** Port serial lewat Android USB Host API (bulk IN/OUT). */
class UsbSerialPort private constructor(
    private val connection: UsbDeviceConnection,
    private val epOut: UsbEndpoint,
    private val epIn: UsbEndpoint,
    val interfaceIndex: Int
) : SerialPort {
    override fun write(bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) {
            val n = connection.bulkTransfer(epOut, bytes, offset, bytes.size - offset, 2000)
            if (n < 0) throw SerialException("bulk OUT gagal (interface $interfaceIndex)")
            offset += n
        }
    }

    override fun readAvailable(maxBytes: Int, timeoutMs: Int): ByteArray {
        val buf = ByteArray(maxBytes)
        val n = connection.bulkTransfer(epIn, buf, 0, maxBytes, timeoutMs)
        if (n <= 0) return ByteArray(0)
        return buf.copyOf(n)
    }

    override fun flushInput() {
        // Baca dan buang semua yang sudah menunggu (tanpa blokir lama).
        var guard = 0
        while (guard++ < 20) {
            val buf = ByteArray(4096)
            val n = connection.bulkTransfer(epIn, buf, 0, buf.size, 50)
            if (n <= 0) break
        }
    }

    override fun close() {
        try { connection.close() } catch (e: Exception) { }
    }

    companion object {
        /**
         * Satu port per interface yang punya endpoint bulk IN+OUT.
         * Pemanggil mencoba tiap kandidat sampai ada yang menjawab AT.
         */
        fun openCandidates(usbManager: UsbManager, device: UsbDevice): List<UsbSerialPort> {
            val out = ArrayList<UsbSerialPort>()
            for (i in 0 until device.interfaceCount) {
                val intf = device.getInterface(i)
                var epOut: UsbEndpoint? = null
                var epIn: UsbEndpoint? = null
                for (j in 0 until intf.endpointCount) {
                    val ep = intf.getEndpoint(j)
                    if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                    if (ep.direction == UsbConstants.USB_DIR_OUT && epOut == null) epOut = ep
                    if (ep.direction == UsbConstants.USB_DIR_IN && epIn == null) epIn = ep
                }
                if (epOut == null || epIn == null) continue
                try {
                    val connection = usbManager.openDevice(device) ?: continue
                    if (!connection.claimInterface(intf, true)) {
                        connection.close()
                        continue
                    }
                    // Best-effort: set line coding 115200 8N1 untuk
                    // interface CDC-ACM (diabaikan kalau ditolak).
                    try {
                        val lineCoding = byteArrayOf(
                            0x00, 0xC2.toByte(), 0x01, 0x00, // 115200
                            0x00, 0x00, 0x08 // stop 1, parity none, 8 bit
                        )
                        connection.controlTransfer(0x21, 0x20, 0, i, lineCoding, lineCoding.size, 500)
                        connection.controlTransfer(0x21, 0x22, 0x03, i, null, 0, 500)
                    } catch (e: Exception) {
                    }
                    out.add(UsbSerialPort(connection, epOut, epIn, i))
                } catch (e: Exception) {
                    // Interface ini tidak bisa dibuka, lanjut ke berikutnya.
                }
            }
            return out
        }
    }
}

/** Port serial lewat node /dev/ttyUSB* (HP root, driver option/cdc-acm). */
class TtySerialPort(node: String) : SerialPort {
    private val raf: RandomAccessFile
    private val queue = ArrayDeque<Byte>()
    private val queueLock = Object()
    @Volatile private var closed = false
    private val readerThread: Thread

    init {
        RootShell.runSu("chmod 666 $node; stty -F $node 115200 raw -echo -echoe -echok")
        val file = File(node)
        if (!file.exists()) throw SerialException("Node $node tidak ada")
        raf = RandomAccessFile(file, "rw")
        readerThread = Thread {
            val buf = ByteArray(4096)
            while (!closed) {
                try {
                    val n = raf.read(buf)
                    if (n > 0) {
                        synchronized(queueLock) {
                            for (k in 0 until n) queue.addLast(buf[k])
                            queueLock.notifyAll()
                        }
                    } else if (n < 0) {
                        break
                    }
                } catch (e: Exception) {
                    break
                }
            }
        }
        readerThread.isDaemon = true
        readerThread.start()
    }

    override fun write(bytes: ByteArray) {
        raf.write(bytes)
    }

    override fun readAvailable(maxBytes: Int, timeoutMs: Int): ByteArray {
        val deadline = System.currentTimeMillis() + timeoutMs
        val out = ArrayList<Byte>()
        synchronized(queueLock) {
            while (out.size < maxBytes) {
                while (queue.isNotEmpty() && out.size < maxBytes) {
                    out.add(queue.removeFirst())
                }
                if (out.isNotEmpty()) break
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) break
                queueLock.wait(minOf(remaining, 200))
            }
        }
        return out.toByteArray()
    }

    override fun flushInput() {
        synchronized(queueLock) { queue.clear() }
    }

    override fun close() {
        closed = true
        try { raf.close() } catch (e: Exception) { }
    }

    companion object {
        /** Cari node ttyUSB/ttyACM yang ada (butuh root untuk membacanya). */
        fun listNodes(): List<String> {
            val result = RootShell.runSu(
                "ls /dev/ttyUSB* /dev/ttyACM* 2>/dev/null"
            )
            if (result.exitCode != 0) return emptyList()
            return result.stdout.lines().map { it.trim() }.filter { it.isNotEmpty() }
        }
    }
}

class SerialException(message: String) : Exception(message)
