package com.cepheus.perappvolume.shared

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.Parcel
import org.json.JSONArray
import org.json.JSONObject

object SharedContract {
    const val MODULE_PKG = "com.cepheus.perappvolume"
    const val SETTINGS_STATE_KEY = "perappvol_state"
    const val ACTION_CMD = "com.cepheus.perappvolume.ACTION_CMD"

    const val BINDER_TX_CODE = 0x00504156 // 'PAV'
    const val BINDER_TOKEN = "com.cepheus.perappvolume.IPC"

    const val EXTRA_CMD = "cmd"
    const val EXTRA_PKG = "pkg"
    const val EXTRA_VOL = "vol"
    const val EXTRA_MUTED = "muted"
    const val EXTRA_BOOL = "enabled"

    const val CMD_SET_VOL = "set_vol"
    const val CMD_REMOVE_PRESET = "remove_preset"
    const val CMD_CLEAR_PRESETS = "clear_presets"
    const val CMD_SET_MULTI_FOCUS = "set_multi_focus"
    const val CMD_SET_AUTO_EXPAND = "set_auto_expand"
    const val CMD_SET_IGNORE_SYSTEM = "set_ignore_system"
    const val CMD_SET_OVERLAY_SCALE = "set_overlay_scale"
    const val CMD_SET_OVERLAY_OPACITY = "set_overlay_opacity"
    const val CMD_PING_SYSUI = "ping_sysui"
    const val CMD_REFRESH = "refresh"

    const val DEFAULT_OVERLAY_SCALE_PCT = 100
    const val DEFAULT_OVERLAY_OPACITY_PCT = 65

    val SYSTEM_NOISE_PACKAGES = setOf(
        "com.android.systemui",
        "com.android.inputdevices",
        "android",
        "com.android.settings"
    )

    data class ActiveApp(
        val pkg: String,
        val uid: Int,
        val types: List<String>,
        val count: Int,
        val vol: Float,
        val muted: Boolean,
        val isSystemNoise: Boolean
    )

    data class AppPreset(
        val pkg: String,
        val vol: Float,
        val muted: Boolean
    )

    data class ModuleState(
        val hookAlive: Boolean,
        val hookTimestamp: Long,
        val sysuiTimestamp: Long,
        val multiFocus: Boolean,
        val autoExpand: Boolean,
        val ignoreSystem: Boolean,
        val overlayScalePct: Int,
        val overlayOpacityPct: Int,
        val active: List<ActiveApp>,
        val presets: List<AppPreset>
    ) {
        companion object {
            fun fromJson(raw: String?, parsePresets: Boolean = true): ModuleState {
                if (raw.isNullOrBlank()) {
                    return ModuleState(
                        hookAlive = false,
                        hookTimestamp = 0L,
                        sysuiTimestamp = 0L,
                        multiFocus = false,
                        autoExpand = true,
                        ignoreSystem = true,
                        overlayScalePct = DEFAULT_OVERLAY_SCALE_PCT,
                        overlayOpacityPct = DEFAULT_OVERLAY_OPACITY_PCT,
                        active = emptyList(),
                        presets = emptyList()
                    )
                }
                return try {
                    val root = JSONObject(raw)
                    val activeArr = root.optJSONArray("active") ?: JSONArray()
                    val activeList = buildList {
                        for (i in 0 until activeArr.length()) {
                            val obj = activeArr.optJSONObject(i) ?: continue
                            val pkg = obj.optString("pkg", "")
                            if (pkg.isBlank()) continue
                            val typesArr = obj.optJSONArray("types") ?: JSONArray()
                            val types = buildList {
                                for (j in 0 until typesArr.length()) {
                                    val t = typesArr.optString(j, "")
                                    if (t.isNotBlank()) add(t)
                                }
                            }
                            add(
                                ActiveApp(
                                    pkg = pkg,
                                    uid = obj.optInt("uid", -1),
                                    types = types,
                                    count = obj.optInt("count", 1),
                                    vol = obj.optDouble("vol", 1.0).toFloat().coerceIn(0f, 1f),
                                    muted = obj.optBoolean("muted", false),
                                    isSystemNoise = obj.optBoolean("sys", false)
                                )
                            )
                        }
                    }
                    val presetList = if (!parsePresets) {
                        emptyList()
                    } else {
                        val presetsArr = root.optJSONArray("presets") ?: JSONArray()
                        buildList {
                            for (i in 0 until presetsArr.length()) {
                                val obj = presetsArr.optJSONObject(i) ?: continue
                                val pkg = obj.optString("pkg", "")
                                if (pkg.isBlank()) continue
                                add(
                                    AppPreset(
                                        pkg = pkg,
                                        vol = obj.optDouble("vol", 1.0).toFloat().coerceIn(0f, 1f),
                                        muted = obj.optBoolean("muted", false)
                                    )
                                )
                            }
                        }
                    }
                    ModuleState(
                        hookAlive = root.optLong("ts", 0L) > 0L,
                        hookTimestamp = root.optLong("ts", 0L),
                        sysuiTimestamp = root.optLong("sysuiTs", 0L),
                        multiFocus = root.optBoolean("multiFocus", false),
                        autoExpand = root.optBoolean("autoExpand", true),
                        ignoreSystem = root.optBoolean("ignoreSystem", true),
                        overlayScalePct = root.optInt("overlayScale", DEFAULT_OVERLAY_SCALE_PCT).coerceIn(80, 110),
                        overlayOpacityPct = root.optInt("overlayOpacity", DEFAULT_OVERLAY_OPACITY_PCT).coerceIn(20, 100),
                        active = activeList,
                        presets = presetList
                    )
                } catch (_: Throwable) {
                    ModuleState(
                        hookAlive = false,
                        hookTimestamp = 0L,
                        sysuiTimestamp = 0L,
                        multiFocus = false,
                        autoExpand = true,
                        ignoreSystem = true,
                        overlayScalePct = DEFAULT_OVERLAY_SCALE_PCT,
                        overlayOpacityPct = DEFAULT_OVERLAY_OPACITY_PCT,
                        active = emptyList(),
                        presets = emptyList()
                    )
                }
            }
        }
    }

    @Volatile
    private var cachedAudioBinder: IBinder? = null

    @SuppressLint("PrivateApi")
    private fun getAudioBinder(): IBinder? {
        val current = cachedAudioBinder
        if (current != null && current.isBinderAlive) return current
        return try {
            val smClass = Class.forName("android.os.ServiceManager")
            val getService = smClass.getMethod("getService", String::class.java)
            val binder = getService.invoke(null, "audio") as? IBinder
            if (binder != null) cachedAudioBinder = binder
            binder
        } catch (_: Throwable) {
            null
        }
    }

    fun sendCmdDirect(
        cmd: String,
        pkg: String = "",
        vol: Float = 1f,
        muted: Boolean = false,
        enabled: Boolean = false
    ): Boolean {
        val binder = getAudioBinder() ?: return false
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(BINDER_TOKEN)
            data.writeString(cmd)
            data.writeString(pkg)
            data.writeFloat(vol.coerceIn(0f, 2f))
            data.writeInt(if (muted) 1 else 0)
            data.writeInt(if (enabled) 1 else 0)
            val handled = binder.transact(BINDER_TX_CODE, data, reply, 0)
            if (handled) {
                reply.readException()
                reply.readInt() == 1
            } else {
                false
            }
        } catch (_: Throwable) {
            cachedAudioBinder = null
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun sendCmd(@Suppress("UNUSED_PARAMETER") context: Context, cmd: String, block: Intent.() -> Unit = {}): Boolean {
        val extras = Intent().apply(block)
        return sendCmdDirect(
            cmd = cmd,
            pkg = extras.getStringExtra(EXTRA_PKG) ?: "",
            vol = extras.getFloatExtra(EXTRA_VOL, 1f),
            muted = extras.getBooleanExtra(EXTRA_MUTED, false),
            enabled = extras.getBooleanExtra(EXTRA_BOOL, false)
        )
    }

    fun sendSetVolume(@Suppress("UNUSED_PARAMETER") context: Context, pkg: String, vol: Float, muted: Boolean): Boolean {
        return sendCmdDirect(
            cmd = CMD_SET_VOL,
            pkg = pkg,
            vol = vol.coerceIn(0f, 1f),
            muted = muted
        )
    }
}
