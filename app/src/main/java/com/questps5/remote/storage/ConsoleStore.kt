package com.questps5.remote.storage

import android.content.Context
import android.content.res.Configuration
import androidx.annotation.StringRes
import com.questps5.remote.R
import com.questps5.remote.protocol.Ps5Registration
import com.questps5.remote.protocol.RegisteredConsole
import com.questps5.remote.protocol.VideoCodec
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

data class SavedConsole(
    val hostAddress: String,
    val nickname: String,
    val macHex: String,
    val registKeyHex: String,
    val rpKeyHex: String
) {
    fun registKeyBytes(): ByteArray {
        val raw = Ps5Registration.hexToBytes(registKeyHex)
        return ByteArray(16).also { System.arraycopy(raw, 0, it, 0, minOf(raw.size, 16)) }
    }

    fun rpKeyBytes(): ByteArray = Ps5Registration.hexToBytes(rpKeyHex)
}

data class StreamPreset(
    @StringRes val labelRes: Int,
    val width: Int,
    val height: Int,
    val maxFps: Int,
    val bitrateKbps: Int,
    val codec: VideoCodec
) {
    fun label(ctx: Context): String = ctx.getString(labelRes)

    companion object {
        val ALL = listOf(
            StreamPreset(R.string.preset_1080_h265_high, 1920, 1080, 60, 25000, VideoCodec.H265),
            StreamPreset(R.string.preset_1080_h265_ultra, 1920, 1080, 60, 35000, VideoCodec.H265),
            StreamPreset(R.string.preset_1080_h265_max, 1920, 1080, 60, 50000, VideoCodec.H265),
            StreamPreset(R.string.preset_1080_h264_high, 1920, 1080, 60, 25000, VideoCodec.H264),
            StreamPreset(R.string.preset_1080_h265_hdr, 1920, 1080, 60, 35000, VideoCodec.H265_HDR),
            StreamPreset(R.string.preset_720_h265, 1280, 720, 60, 12000, VideoCodec.H265)
        )
    }
}

class ConsoleStore(context: Context) {
    private val prefs = context.getSharedPreferences("quest_ps5_remote", Context.MODE_PRIVATE)

    /** Returns the user-entered PSN Account ID saved locally on device, or empty string by default. */
    fun getSavedAccountId(): String =
        prefs.getString("account_id", "")?.trim() ?: ""

    fun saveAccountId(accountId: String) {
        val clean = accountId.trim()
        if (clean.isNotEmpty()) {
            prefs.edit().putString("account_id", clean).apply()
        }
    }

    /** Returns persisted UI language ("en" or "es"), defaulting to the Quest system language (EN fallback). */
    fun getLanguageCode(): String {
        val saved = prefs.getString("app_lang", null)
        if (saved == "en" || saved == "es") return saved
        return if (Locale.getDefault().language.equals("es", ignoreCase = true)) "es" else "en"
    }

    fun toggleLanguage(): String {
        val next = if (getLanguageCode() == "es") "en" else "es"
        prefs.edit().putString("app_lang", next).apply()
        return next
    }

    fun localizedContext(base: Context): Context {
        val lang = getLanguageCode()
        val cfg = Configuration(base.resources.configuration)
        cfg.setLocale(Locale(lang))
        return base.createConfigurationContext(cfg)
    }

    fun listConsoles(): List<SavedConsole> {
        val raw = prefs.getString("consoles", "[]") ?: "[]"
        val arr = JSONArray(raw)
        val out = ArrayList<SavedConsole>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out.add(
                SavedConsole(
                    hostAddress = o.getString("host"),
                    nickname = o.optString("nickname", "PS5"),
                    macHex = o.optString("mac", ""),
                    registKeyHex = o.getString("registKeyHex"),
                    rpKeyHex = o.getString("rpKeyHex")
                )
            )
        }
        return out
    }

    fun saveConsole(console: RegisteredConsole) {
        val list = listConsoles().filterNot {
            it.hostAddress == console.hostAddress || (it.macHex.isNotEmpty() && it.macHex == console.macHex)
        }.toMutableList()
        list.add(
            0,
            SavedConsole(
                hostAddress = console.hostAddress,
                nickname = console.nickname,
                macHex = console.macHex,
                registKeyHex = console.registKeyHex,
                rpKeyHex = console.rpKeyHex
            )
        )
        persistList(list)
    }

    fun deleteConsole(hostAddress: String) {
        persistList(listConsoles().filterNot { it.hostAddress == hostAddress })
    }

    fun getSelectedPresetIndex(): Int =
        prefs.getInt("preset_idx", 1).coerceIn(0, StreamPreset.ALL.lastIndex)

    fun setSelectedPresetIndex(idx: Int) {
        prefs.edit().putInt("preset_idx", idx.coerceIn(0, StreamPreset.ALL.lastIndex)).apply()
    }

    private fun persistList(list: List<SavedConsole>) {
        val arr = JSONArray()
        for (c in list) {
            arr.put(
                JSONObject().apply {
                    put("host", c.hostAddress)
                    put("nickname", c.nickname)
                    put("mac", c.macHex)
                    put("registKeyHex", c.registKeyHex)
                    put("rpKeyHex", c.rpKeyHex)
                }
            )
        }
        prefs.edit().putString("consoles", arr.toString()).apply()
    }
}
