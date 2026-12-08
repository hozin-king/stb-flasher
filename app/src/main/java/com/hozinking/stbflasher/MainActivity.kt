package com.hozinking.stbflasher

import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.method.ScrollingMovementMethod
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import java.io.File

class MainActivity : AppCompatActivity() {
    private lateinit var usbManager: UsbManager
    private val amlogicEngine = AmlogicEngine()
    private val huaweiEngine = HuaweiE5577Engine()

    private var currentTab = "amlogic"
    private var romPackage: RomPackage? = null
    private var romFile: File? = null
    private var bootloaderFile: File? = null
    private var ubootSdFile: File? = null
    private var sdDevice: SdDevice? = null
    private var passwordFile: File? = null
    private var firmwareFile: File? = null
    private var huaweiImei = ""
    private var lockStatus = LockStatus.UNKNOWN
    private var isRooted = false

    @Volatile private var cancelled = false
    @Volatile private var busy = false

    private val listener = object : BurnListener {
        override fun onLog(line: String) {
            runOnUiThread { appendLog(line) }
        }
        override fun onProgress(label: String, done: Long, total: Long) {
            runOnUiThread {
                findViewById<ProgressBar>(R.id.progressBar).progress =
                    if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else 0
                findViewById<TextView>(R.id.tvProgress).text = "$label: $done / $total byte"
            }
        }
        override fun onPartitionDone(result: PartitionResult) {
            runOnUiThread {
                appendLog(
                    "Partisi ${result.name}: ${result.size} byte, " +
                        "verify=${if (result.verified) "OK" else "tidak"}" +
                        if (result.note.isNotEmpty()) " (${result.note})" else ""
                )
            }
        }
    }

    // ---------- SAF pickers ----------

    private val pickRom = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let { onRomPicked(it) }
    }
    private val pickBootloader = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let {
            bootloaderFile = copyUriToFile(it, "bootloader.img")
            updateUblFiles()
            appendLog("bootloader.img dipilih: ${bootloaderFile?.length()} byte")
        }
    }
    private val pickUbootSd = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let {
            ubootSdFile = copyUriToFile(it, "u-boot-sd.bin")
            updateUblFiles()
            appendLog("u-boot-sd.bin dipilih: ${ubootSdFile?.length()} byte")
        }
    }
    private val pickPassword = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let {
            passwordFile = copyUriToFile(it, "password.bin")
            appendLog("File password dipilih")
            submitPassword()
        }
    }
    private val pickFirmware = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let { onFirmwarePicked(it) }
    }

    // ---------- USB permission ----------

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    appendLog(if (granted) "Izin USB diberikan" else "Izin USB DITOLAK")
                    refreshStatus()
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED,
                UsbManager.ACTION_USB_DEVICE_DETACHED -> refreshStatus()
            }
        }
    }

    // ---------- lifecycle ----------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager

        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(usbReceiver, filter)
        }

        findViewById<TextView>(R.id.tvLog).movementMethod = ScrollingMovementMethod()
        findViewById<Button>(R.id.btnTabAmlogic).setOnClickListener { showTab("amlogic") }
        findViewById<Button>(R.id.btnTabHuawei).setOnClickListener { showTab("huawei") }
        findViewById<Button>(R.id.btnRefresh).setOnClickListener { refreshStatus() }
        findViewById<Button>(R.id.btnPickRom).setOnClickListener { pickRom.launch("*/*") }
        findViewById<Button>(R.id.btnWriteRawSd).setOnClickListener { writeRawSd() }
        findViewById<Button>(R.id.btnCheckLock).setOnClickListener { checkLock() }
        findViewById<Button>(R.id.btnUnlock).setOnClickListener { showUnlockOptions() }
        findViewById<Button>(R.id.btnPickBootloader).setOnClickListener { pickBootloader.launch("*/*") }
        findViewById<Button>(R.id.btnPickUbootSd).setOnClickListener { pickUbootSd.launch("*/*") }
        findViewById<Button>(R.id.btnWriteSd).setOnClickListener { writeUbootSd() }
        findViewById<Button>(R.id.btnPickPassword).setOnClickListener { pickPassword.launch("*/*") }
        findViewById<Button>(R.id.btnFlash).setOnClickListener { confirmFlash() }
        findViewById<Button>(R.id.btnStop).setOnClickListener {
            cancelled = true
            appendLog("Berhenti diminta user...")
        }
        findViewById<Button>(R.id.btnClearLog).setOnClickListener {
            findViewById<TextView>(R.id.tvLog).text = ""
        }
        findViewById<Button>(R.id.btnGuide).setOnClickListener { openGuide("amlogic") }

        findViewById<Button>(R.id.btnHuaweiDetect).setOnClickListener { refreshHuaweiStatus() }
        findViewById<Button>(R.id.btnHuaweiReadInfo).setOnClickListener { huaweiReadInfo() }
        findViewById<Button>(R.id.btnHuaweiReadHash).setOnClickListener { huaweiReadHash() }
        findViewById<Button>(R.id.btnHuaweiFlashCode).setOnClickListener { huaweiFlashCode() }
        findViewById<Button>(R.id.btnHuaweiEnterCode).setOnClickListener { huaweiEnterCode() }
        findViewById<Button>(R.id.btnHuaweiFlashFw).setOnClickListener { pickFirmware.launch("*/*") }
        findViewById<Button>(R.id.btnHuaweiGuide).setOnClickListener { openGuide("huawei") }

        showTab("amlogic")
        Thread {
            isRooted = RootShell.isRooted()
            runOnUiThread { refreshStatus() }
        }.start()
    }

    override fun onDestroy() {
        try { unregisterReceiver(usbReceiver) } catch (e: Exception) { }
        super.onDestroy()
    }

    // ---------- tab & status ----------

    private fun showTab(tab: String) {
        currentTab = tab
        findViewById<LinearLayout>(R.id.panelAmlogic).visibility =
            if (tab == "amlogic") View.VISIBLE else View.GONE
        findViewById<LinearLayout>(R.id.panelHuawei).visibility =
            if (tab == "huawei") View.VISIBLE else View.GONE
        findViewById<Button>(R.id.btnTabAmlogic).isEnabled = tab != "amlogic"
        findViewById<Button>(R.id.btnTabHuawei).isEnabled = tab != "huawei"
        if (tab == "huawei") refreshHuaweiStatus()
    }

    private fun refreshStatus() {
        findViewById<TextView>(R.id.tvRootStatus).text =
            "Root HP: ${if (isRooted) "YA" else "TIDAK"}"
        val device = amlogicEngine.detectDevice(usbManager)
        if (device != null) {
            val pid = "0x${device.productId.toString(16)}"
            findViewById<TextView>(R.id.tvUsbStatus).text =
                "STB burn mode: terdeteksi ($pid) — ${if (device.productId == 0xc004) "ADNL" else "OPTIMUS"}"
            if (!usbManager.hasPermission(device)) requestUsbPermission(device)
        } else {
            findViewById<TextView>(R.id.tvUsbStatus).text = "STB burn mode: tidak terdeteksi"
        }
        findViewById<TextView>(R.id.tvLockStatus).text = "Bootloader: ${lockStatus.label}"
        findViewById<TextView>(R.id.tvRomStatus).text =
            "ROM: ${romPackage?.displayName ?: "belum dipilih"}"
    }

    private fun refreshHuaweiStatus() {
        val device = huaweiEngine.detectDevice(usbManager)
        if (device != null) {
            val mode = if (huaweiEngine.isDownloadMode(device)) "DOWNLOAD MODE (0x1442)" else "MODEM (0x1C05)"
            findViewById<TextView>(R.id.tvHuaweiStatus).text = "E5577: terdeteksi — $mode"
            if (!usbManager.hasPermission(device)) requestUsbPermission(device)
        } else {
            findViewById<TextView>(R.id.tvHuaweiStatus).text = "E5577: belum terdeteksi"
        }
    }

    private fun requestUsbPermission(device: UsbDevice) {
        val intent = PendingIntent.getBroadcast(
            this, 0, Intent(ACTION_USB_PERMISSION),
            PendingIntent.FLAG_MUTABLE
        )
        usbManager.requestPermission(device, intent)
    }

    // ---------- util ----------

    private fun appendLog(line: String) {
        val tv = findViewById<TextView>(R.id.tvLog)
        tv.append(line + "\n")
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    private fun copyUriToFile(uri: Uri, fallbackName: String): File? {
        return try {
            val name = contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) c.getString(idx) else null
                } else null
            } ?: fallbackName
            val dir = File(cacheDir, "picked")
            dir.mkdirs()
            val out = File(dir, File(name).name)
            contentResolver.openInputStream(uri)?.use { input ->
                out.outputStream().use { output -> input.copyTo(output) }
            }
            out
        } catch (e: Exception) {
            toast("Gagal membaca file: ${e.message}")
            null
        }
    }

    private fun runGuarded(work: () -> Unit) {
        if (busy) {
            toast("Masih ada proses berjalan")
            return
        }
        busy = true
        cancelled = false
        Thread {
            try {
                work()
            } catch (e: InterruptedException) {
                runOnUiThread { appendLog("Dibatalkan.") }
            } catch (e: Exception) {
                runOnUiThread { appendLog("GAGAL: ${e.message}") }
            } finally {
                busy = false
                runOnUiThread { refreshStatus() }
            }
        }.start()
    }

    private fun openGuide(which: String) {
        startActivity(Intent(this, GuideActivity::class.java).apply {
            putExtra("guide", which)
        })
    }

    // ---------- Amlogic: ROM ----------

    private fun onRomPicked(uri: Uri) {
        val file = copyUriToFile(uri, "rom.img") ?: return
        romFile = file
        runGuarded {
            try {
                val extractDir = File(cacheDir, "rom-extract")
                val rom = RomInfo.detect(file, extractDir)
                romPackage = rom
                runOnUiThread {
                    val info = StringBuilder()
                    info.append("Nama: ${rom.displayName}\n")
                    info.append("Jenis: ${rom.kindLabel}\n")
                    info.append("Ukuran: ${formatSize(rom.size)}\n")
                    if (rom is AmlImageRom) {
                        info.append("Protokol: ${rom.protocol}\n")
                        info.append("Platform: ${rom.platform?.platform?.toString(16) ?: "-"}\n")
                    }
                    info.append("Partisi: ${rom.partitions.size}\n")
                    for (p in rom.partitions) info.append("  - ${p.name} (${formatSize(p.size)})\n")
                    val wifi = rom.wifiMarkers
                    info.append("Penanda WiFi: ${if (wifi.isEmpty()) "tidak terdeteksi — pastikan manual" else wifi.joinToString(", ")}\n")
                    if (rom is PartitionPackageRom && rom.hasFlashSh) {
                        info.append("flash.sh ditemukan di paket\n")
                    }
                    findViewById<TextView>(R.id.tvRomInfo).text = info.toString()
                    findViewById<Button>(R.id.btnWriteRawSd).visibility =
                        if (rom is RawSdRom) View.VISIBLE else View.GONE
                    if (rom is RawSdRom) {
                        appendLog("Image SD mentah — pakai tombol 'Tulis image ke microSD'.")
                    } else {
                        appendLog("ROM dipilih: ${rom.displayName} (${rom.kindLabel})")
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    appendLog("ROM tidak dikenali: ${e.message}")
                    toast("ROM tidak dikenali: ${e.message}")
                }
            }
        }
    }

    private fun formatSize(bytes: Long): String {
        return when {
            bytes >= 1024 * 1024 -> "%.1f MB".format(bytes / 1048576.0)
            bytes >= 1024 -> "%.1f KB".format(bytes / 1024.0)
            else -> "$bytes byte"
        }
    }

    // ---------- Amlogic: kunci & UBL ----------

    private fun checkLock() {
        val device = amlogicEngine.detectDevice(usbManager)
        if (device == null) {
            toast("STB belum terdeteksi di burn mode")
            return
        }
        runGuarded {
            val status = amlogicEngine.checkLock(usbManager, device, listener) { cancelled }
            lockStatus = status
            runOnUiThread {
                findViewById<TextView>(R.id.tvLockStatus).text = "Bootloader: ${status.label}"
                findViewById<Button>(R.id.btnPickPassword).visibility =
                    if (status == LockStatus.PASSWORD_LOCKED) View.VISIBLE else View.GONE
                when (status) {
                    LockStatus.UNLOCKED -> appendLog("Bootloader TIDAK TERKUNCI — flash bisa jalan.")
                    LockStatus.PASSWORD_LOCKED -> appendLog("STB TERKUNCI password — pilih file password.")
                    LockStatus.SECURE_BOOT -> appendLog("SECURE BOOT AKTIF — unit ini menolak image unsigned. Flash tidak bisa dipaksakan.")
                    LockStatus.ERROR -> appendLog("Cek kunci gagal — lihat log.")
                    else -> {}
                }
            }
        }
    }

    private fun submitPassword() {
        val device = amlogicEngine.detectDevice(usbManager)
        val pw = passwordFile
        if (device == null || pw == null) return
        runGuarded {
            val ok = amlogicEngine.submitPassword(usbManager, device, pw, listener)
            runOnUiThread {
                if (ok) {
                    lockStatus = LockStatus.UNLOCKED
                    appendLog("Password diterima — bootloader dianggap tidak terkunci.")
                } else {
                    appendLog("Password DITOLAK.")
                }
            }
        }
    }

    private fun updateUblFiles() {
        val sb = StringBuilder()
        bootloaderFile?.let { sb.append("bootloader.img: ${it.name} (${formatSize(it.length())})\n") }
        ubootSdFile?.let { sb.append("u-boot-sd.bin: ${it.name} (${formatSize(it.length())})\n") }
        sdDevice?.let { sb.append("microSD: ${it.node} (${formatSize(it.sizeBytes)})\n") }
        findViewById<TextView>(R.id.tvUblFiles).text = sb.toString()
    }

    private fun showUnlockOptions() {
        AlertDialog.Builder(this)
            .setTitle("Unlock Bootloader")
            .setMessage(
                "Pilih jalur unlock untuk S905X (bukan fastboot oem unlock):\n\n" +
                    "1. Burn mode — tulis bootloader.img langsung ke partisi bootloader. Butuh STB sudah di tahap TPL.\n\n" +
                    "2. microSD — tulis u-boot-sd.bin ke microSD, boot STB dari SD, lalu tulis bootloader.img lewat burn mode."
            )
            .setPositiveButton("Burn mode") { _, _ -> unlockViaBurnMode() }
            .setNegativeButton("microSD") { _, _ -> unlockViaSdStep1() }
            .setNeutralButton("Batal", null)
            .show()
    }

    private fun unlockViaBurnMode() {
        val device = amlogicEngine.detectDevice(usbManager)
        val bl = bootloaderFile
        if (device == null) {
            toast("STB belum terdeteksi di burn mode")
            return
        }
        if (bl == null) {
            toast("Pilih bootloader.img dulu")
            return
        }
        runGuarded {
            val sha1 = RomInfo.sha1Of(FileSource(bl))
            val part = RomPartition("bootloader", bl.length(), FileSource(bl), sha1, "normal")
            amlogicEngine.unlockViaBurnMode(usbManager, device, part, listener) { cancelled }
            lockStatus = LockStatus.UNLOCKED
            runOnUiThread { appendLog("UBL lewat burn mode selesai.") }
        }
    }

    private fun unlockViaSdStep1() {
        if (ubootSdFile == null) {
            toast("Pilih u-boot-sd.bin dulu")
            return
        }
        runGuarded {
            val devices = SdWriter.listSdDevices()
            if (devices.isEmpty()) {
                runOnUiThread { toast("microSD tidak ditemukan (butuh root + kartu terpasang)") }
                return@runGuarded
            }
            runOnUiThread {
                val labels = devices.map { "${it.node} (${formatSize(it.sizeBytes)})" }.toTypedArray()
                AlertDialog.Builder(this)
                    .setTitle("Pilih microSD (PERHATIAN: isinya akan ditimpa)")
                    .setItems(labels) { _, which ->
                        sdDevice = devices[which]
                        updateUblFiles()
                        writeUbootSd()
                    }
                    .show()
            }
        }
    }

    private fun writeUbootSd() {
        val sd = sdDevice
        val bin = ubootSdFile
        if (sd == null) {
            unlockViaSdStep1()
            return
        }
        if (bin == null) {
            toast("Pilih u-boot-sd.bin dulu")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Tulis ke microSD?")
            .setMessage("Seluruh isi ${sd.node} akan DITIMPA dengan u-boot-sd.bin. Lanjutkan?")
            .setPositiveButton("Tulis") { _, _ ->
                runGuarded {
                    val ok = SdWriter.writeImage(sd, bin) { written, total ->
                        listener.onProgress("microSD", written, total)
                    }
                    runOnUiThread {
                        if (ok) {
                            appendLog("u-boot-sd.bin tertulis ke ${sd.node}. Masukkan SD ke STB, nyalakan STB, tunggu burn mode, lalu tulis bootloader.img lewat burn mode.")
                        } else {
                            appendLog("Gagal menulis ke microSD.")
                        }
                    }
                }
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun writeRawSd() {
        val rom = romPackage as? RawSdRom ?: return
        runGuarded {
            val devices = SdWriter.listSdDevices()
            if (devices.isEmpty()) {
                runOnUiThread { toast("microSD tidak ditemukan (butuh root + kartu terpasang)") }
                return@runGuarded
            }
            runOnUiThread {
                val labels = devices.map { "${it.node} (${formatSize(it.sizeBytes)})" }.toTypedArray()
                AlertDialog.Builder(this)
                    .setTitle("Pilih microSD (PERHATIAN: isinya akan ditimpa)")
                    .setItems(labels) { _, which ->
                        val sd = devices[which]
                        runGuarded {
                            val ok = SdWriter.writeImage(sd, rom.file) { written, total ->
                                listener.onProgress("microSD", written, total)
                            }
                            runOnUiThread {
                                appendLog(if (ok) "Image SD tertulis ke ${sd.node}." else "Gagal menulis image SD.")
                            }
                        }
                    }
                    .show()
            }
        }
    }

    // ---------- Amlogic: flash ----------

    private fun confirmFlash() {
        val rom = romPackage
        if (rom == null) {
            toast("Pilih ROM dulu")
            return
        }
        if (rom is RawSdRom) {
            toast("Image SD mentah ditulis ke microSD, bukan di-flash")
            return
        }
        if (lockStatus != LockStatus.UNLOCKED) {
            toast("Flash hanya jalan setelah bootloader tidak terkunci. Cek status kunci dulu.")
            return
        }
        val device = amlogicEngine.detectDevice(usbManager)
        if (device == null) {
            toast("STB belum terdeteksi di burn mode")
            return
        }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.warn_title))
            .setMessage(getString(R.string.warn_body))
            .setPositiveButton(getString(R.string.warn_continue)) { _, _ ->
                runGuarded {
                    val results = amlogicEngine.flash(usbManager, device, rom, listener) { cancelled }
                    runOnUiThread {
                        val ok = results.all { it.verified || it.note.isNotEmpty() }
                        appendLog("Flash selesai: ${results.size} partisi." + if (ok) " Semua ter-verify." else " Ada partisi tanpa verify.")
                    }
                }
            }
            .setNegativeButton(getString(R.string.cancel), null)
            .show()
    }

    // ---------- Huawei ----------

    private fun withHuaweiAtPort(work: (SerialPort) -> Unit) {
        val device = huaweiEngine.detectDevice(usbManager)
        if (device == null) {
            toast("E5577 belum terdeteksi")
            return
        }
        if (huaweiEngine.isDownloadMode(device)) {
            toast("E5577 sedang di download mode — AT tidak tersedia. Restart E5577 dulu.")
            return
        }
        runGuarded {
            val port = huaweiEngine.openAtPort(usbManager, device)
                ?: throw HuaweiException("Port AT tidak ditemukan / tidak menjawab.")
            try {
                work(port)
            } finally {
                try { port.close() } catch (e: Exception) { }
            }
        }
    }

    private fun huaweiReadInfo() {
        withHuaweiAtPort { port ->
            val info = huaweiEngine.readDeviceInfo(port)
            huaweiImei = info.imei
            runOnUiThread {
                findViewById<TextView>(R.id.tvHuaweiInfo).text =
                    "IMEI: ${info.imei.ifBlank { "-" }}\nModel: ${info.model.ifBlank { "-" }}\nFirmware: ${info.firmware.ifBlank { "-" }}\nKunci: ${info.lockRaw.ifBlank { "-" }}"
                if (info.imei.isNotBlank()) {
                    findViewById<EditText>(R.id.etImei).setText(info.imei)
                }
                appendLog("Info E5577 dibaca.")
                appendLog(info.raw.trim().take(500))
            }
        }
    }

    private fun huaweiReadHash() {
        withHuaweiAtPort { port ->
            val hash = huaweiEngine.readNvHash(port)
            runOnUiThread {
                findViewById<TextView>(R.id.tvHuaweiHash).text = "Hash: $hash"
                appendLog("NV hash dibaca (${hash.length} karakter hex). Kirim hash ini ke layanan unlock (DC-Unlocker / situs unlock) untuk mendapat kode NCK — V4 tidak bisa dihitung di HP.")
            }
        }
    }

    private fun huaweiFlashCode() {
        val imei = findViewById<EditText>(R.id.etImei).text.toString().trim()
        if (imei.length != 15 || !imei.all { it.isDigit() }) {
            toast("IMEI harus 15 digit angka")
            return
        }
        try {
            val code = huaweiEngine.computeFlashCode(imei)
            findViewById<TextView>(R.id.tvHuaweiFlashCode).text =
                "Flash code: $code\n(kode ini dipakai updater firmware 21.180.99.05.00 — BUKAN kode unlock)"
            appendLog("Flash code untuk $imei: $code")
        } catch (e: Exception) {
            toast(e.message ?: "Gagal hitung flash code")
        }
    }

    private fun huaweiEnterCode() {
        val code = findViewById<EditText>(R.id.etUnlockCode).text.toString().trim()
        if (code.isEmpty()) {
            toast("Masukkan kode unlock dulu")
            return
        }
        withHuaweiAtPort { port ->
            val ok = huaweiEngine.enterUnlockCode(port, code)
            runOnUiThread {
                appendLog(if (ok) "Kode unlock DITERIMA modem." else "Kode unlock DITOLAK modem (cek sisa percobaan).")
            }
        }
    }

    private fun onFirmwarePicked(uri: Uri) {
        val file = copyUriToFile(uri, "firmware.exe") ?: return
        firmwareFile = file
        runGuarded {
            val fw = BalongFirmware.parse(file, File(cacheDir, "balong"))
            runOnUiThread {
                val info = StringBuilder()
                info.append("File: ${file.name} (${formatSize(file.length())})\n")
                info.append("Firmware: ${fw.firmwareVersion}\n")
                info.append("Platform: ${fw.platform.ifBlank { "-" }}\n")
                info.append("Tipe: ${fw.dloadTypeLabel} (dload_id ${fw.dloadId})\n")
                info.append("Tanda tangan: ${if (fw.hasSignature) "ada (${fw.signLen} byte)" else "tidak ada"}\n")
                info.append("Partisi: ${fw.partitions.size}\n")
                for (p in fw.partitions) info.append("  - ${p.name} (${formatSize(p.size)})\n")
                findViewById<TextView>(R.id.tvHuaweiFwInfo).text = info.toString()
                appendLog("Firmware Balong terbaca: ${fw.firmwareVersion}, ${fw.partitions.size} partisi.")
                fw.cleanup()
                confirmHuaweiFlash(file)
            }
        }
    }

    private fun confirmHuaweiFlash(file: File) {
        AlertDialog.Builder(this)
            .setTitle("Flash firmware E5577?")
            .setMessage(
                "File: ${file.name}\n\n" +
                    "Proses: E5577 masuk download mode (AT^GODLOAD), lalu firmware ditulis lewat protokol Balong HDLC.\n\n" +
                    "PERINGATAN: flash yang terputus bisa membuat E5577 tidak bisa boot (brick). " +
                    "Pastikan baterai E5577 di atas 70%, kabel OTG jangan dicabut, HP tetap menyala. " +
                    "Flash firmware 21.180.99.05.00 dulu, baca hash, dapatkan kode unlock, baru flash 21.200.05.00.00."
            )
            .setPositiveButton("Flash") { _, _ -> runHuaweiFlash(file) }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun runHuaweiFlash(file: File) {
        val device = huaweiEngine.detectDevice(usbManager)
        if (device == null) {
            toast("E5577 belum terdeteksi")
            return
        }
        runGuarded {
            val atPort = huaweiEngine.openAtPort(usbManager, device)
                ?: throw HuaweiException("Port AT tidak ditemukan / tidak menjawab.")
            val downloadDevice: UsbDevice
            try {
                listener.onLog("Masuk download mode (AT^GODLOAD)...")
                downloadDevice = huaweiEngine.enterDownloadMode(usbManager, atPort)
                listener.onLog("E5577 di download mode (0x1442).")
            } finally {
                try { atPort.close() } catch (e: Exception) { }
            }
            val results = huaweiEngine.flashFirmware(
                usbManager, downloadDevice, file,
                File(cacheDir, "balong"), listener
            ) { cancelled }
            runOnUiThread {
                appendLog("Flash firmware selesai: ${results.size} partisi.")
            }
        }
    }

    companion object {
        const val ACTION_USB_PERMISSION = "com.hozinking.stbflasher.USB_PERMISSION"
    }
}
