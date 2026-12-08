package com.hozinking.stbflasher

import android.os.Bundle
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

class GuideActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_guide)
        val which = intent.getStringExtra("guide") ?: "amlogic"
        val asset = if (which == "huawei") "guide_huawei_id.txt" else "guide_amlogic_id.txt"
        val text = try {
            assets.open(asset).bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (e: Exception) {
            "Panduan tidak ditemukan: $asset"
        }
        findViewById<TextView>(R.id.tvGuideText).text = text
    }
}
