package com.cepheus.perappvolume.xposed

import android.content.Context
import android.media.AudioPlaybackConfiguration
import android.os.Binder
import android.os.Handler
import android.os.Looper
import android.os.Parcel
import android.os.Process
import android.provider.Settings
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import com.cepheus.perappvolume.shared.SharedContract
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

object SystemServerHook {
    private const val TAG = "PerAppVolume[SysServer]"
    private val CONFIG_FILE = File("/data/system/perappvolume.json")

    private val lock = Any()
    private val fileWriteLock = Any()
    private val volumePresets = ConcurrentHashMap<String, Float>()
    private val mutedPackages = ConcurrentHashMap<String, Boolean>()
    private val allowedUids = ConcurrentHashMap<Int, Boolean>()
    private val uidToPkgCache = ConcurrentHashMap<Int, String>()

    @Volatile private var multiFocusEnabled = false
    @Volatile private var autoExpandEnabled = true
    @Volatile private var ignoreSystemEnabled = true
    @Volatile private var overlayScalePct = SharedContract.DEFAULT_OVERLAY_SCALE_PCT
    @Volatile private var overlayOpacityPct = SharedContract.DEFAULT_OVERLAY_OPACITY_PCT
    @Volatile private var sysuiLastPing = 0L
    @Volatile private var lastPublishedContentKey = ""
    @Volatile private var presetsVersion = 1L
    @Volatile private var cachedPresetsVersion = -1L
    @Volatile private var cachedPresetsArray = JSONArray()

    @Volatile private var playbackMonitor: Any? = null
    @Volatile private var appContext: Context? = null
    @Volatile private var eventHandler: Handler? = null
    @Volatile private var mediaFocusControl: Any? = null

    private val initialPublished = AtomicBoolean(false)
    private val publishScheduled = AtomicBoolean(false)
    private val saveRunnable = Runnable { saveConfigToDisk() }

    private val mGetPlayerState: Method? by lazy { findMethod(AudioPlaybackConfiguration::class.java, "getPlayerState") }
    private val mGetClientUid: Method? by lazy { findMethod(AudioPlaybackConfiguration::class.java, "getClientUid") }
    private val mGetClientPkg: Method? by lazy { findMethod(AudioPlaybackConfiguration::class.java, "getClientPackageName") }
    private val mGetPlayerType: Method? by lazy { findMethod(AudioPlaybackConfiguration::class.java, "getPlayerType") }
    private val mGetPlayerProxy: Method? by lazy { findMethod(AudioPlaybackConfiguration::class.java, "getPlayerProxy") }
    @Volatile private var mProxySetVolume: Method? = null

    fun hook(lpparam: XC_LoadPackage.LoadPackageParam) {
        loadConfigFromDisk()
        hookPlaybackActivityMonitor(lpparam.classLoader)
        hookMediaFocusControl(lpparam.classLoader)
        hookAudioServiceBinder(lpparam.classLoader)
    }

    private fun hookPlaybackActivityMonitor(cl: ClassLoader) {
        val pamClass = XposedHelpers.findClassIfExists(
            "com.android.server.audio.PlaybackActivityMonitor", cl
        ) ?: run {
            XposedBridge.log("$TAG: PlaybackActivityMonitor class not found")
            return
        }

        XposedBridge.hookAllConstructors(pamClass, object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                try {
                    playbackMonitor = param.thisObject
                    appContext = XposedHelpers.getObjectField(param.thisObject, "mContext") as? Context
                    eventHandler = (try {
                        XposedHelpers.getObjectField(param.thisObject, "mEventHandler") as? Handler
                    } catch (_: Throwable) {
                        null
                    }) ?: Handler(Looper.getMainLooper())
                    scheduleInitialPublish(delayMs = 4000L)
                } catch (t: Throwable) {
                    XposedBridge.log("$TAG: pam ctor hook error: $t")
                }
            }
        })

        XposedBridge.hookAllMethods(pamClass, "trackPlayer", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                try {
                    val piid = param.result as? Int ?: return
                    if (piid > 0) {
                        applyForPiid(piid)
                        schedulePublishState()
                    }
                } catch (t: Throwable) {
                    XposedBridge.log("$TAG: trackPlayer error: $t")
                }
            }
        })

        XposedBridge.hookAllMethods(pamClass, "playerEvent", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                try {
                    val piid = param.args.getOrNull(0) as? Int ?: return
                    applyForPiid(piid)
                    schedulePublishState()
                } catch (t: Throwable) {
                    XposedBridge.log("$TAG: playerEvent error: $t")
                }
            }
        })

        XposedBridge.hookAllMethods(pamClass, "releasePlayer", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                try {
                    schedulePublishState()
                } catch (_: Throwable) {
                }
            }
        })
    }

    private fun hookMediaFocusControl(cl: ClassLoader) {
        val mfcClass = XposedHelpers.findClassIfExists(
            "com.android.server.audio.MediaFocusControl", cl
        ) ?: return

        XposedBridge.hookAllConstructors(mfcClass, object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                mediaFocusControl = param.thisObject
                applyMultiFocusFlag()
            }
        })

        XposedBridge.hookAllMethods(mfcClass, "requestAudioFocus", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (multiFocusEnabled) {
                    try {
                        XposedHelpers.setBooleanField(param.thisObject, "mMultiAudioFocusEnabled", true)
                    } catch (_: Throwable) {
                    }
                }
            }
        })
    }

    private fun hookAudioServiceBinder(cl: ClassLoader) {
        val audioServiceClass = XposedHelpers.findClassIfExists(
            "com.android.server.audio.AudioService", cl
        ) ?: run {
            XposedBridge.log("$TAG: AudioService class not found")
            return
        }

        var targetCls: Class<*>? = audioServiceClass
        var foundOnTransact = false
        while (targetCls != null && targetCls != Any::class.java) {
            if (targetCls.declaredMethods.any { it.name == "onTransact" }) {
                foundOnTransact = true
                break
            }
            targetCls = targetCls.superclass
        }

        val hookCls = if (foundOnTransact && targetCls != null) targetCls else audioServiceClass
        XposedBridge.hookAllMethods(hookCls, "onTransact", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val code = param.args.getOrNull(0) as? Int ?: return
                if (code != SharedContract.BINDER_TX_CODE) return
                val self = param.thisObject ?: return
                if (!audioServiceClass.isInstance(self)) return

                val data = param.args.getOrNull(1) as? Parcel ?: return
                val reply = param.args.getOrNull(2) as? Parcel
                try {
                    data.enforceInterface(SharedContract.BINDER_TOKEN)
                    val ctx = appContext ?: return
                    val callingUid = Binder.getCallingUid()
                    if (!isAllowedUid(ctx, callingUid)) {
                        XposedBridge.log("$TAG: rejected binder cmd from uid=$callingUid")
                        reply?.writeException(SecurityException("Unauthorized caller"))
                        param.result = true
                        return
                    }

                    val cmd = data.readString() ?: return
                    val pkg = data.readString() ?: ""
                    val vol = data.readFloat().coerceIn(0f, 2f)
                    val muted = data.readInt() != 0
                    val enabled = data.readInt() != 0

                    val token = Binder.clearCallingIdentity()
                    try {
                        executeCommand(cmd, pkg, vol, muted, enabled)
                    } finally {
                        Binder.restoreCallingIdentity(token)
                    }

                    reply?.writeNoException()
                    reply?.writeInt(1)
                    param.result = true
                } catch (t: Throwable) {
                    XposedBridge.log("$TAG: onTransact error: $t")
                    try {
                        reply?.writeException(IllegalStateException(t.message ?: "Error"))
                    } catch (_: Throwable) {
                    }
                    param.result = true
                }
            }
        })
        XposedBridge.log("$TAG: Hooked Binder onTransact on ${hookCls.name}")
    }

    private fun applyMultiFocusFlag() {
        val mfc = mediaFocusControl ?: return
        try {
            XposedHelpers.callMethod(mfc, "updateMultiAudioFocus", multiFocusEnabled)
        } catch (_: Throwable) {
            try {
                XposedHelpers.setBooleanField(mfc, "mMultiAudioFocusEnabled", multiFocusEnabled)
            } catch (_: Throwable) {
            }
        }
    }

    private fun scheduleInitialPublish(delayMs: Long) {
        val handler = eventHandler ?: return
        handler.postDelayed({
            if (initialPublished.get()) return@postDelayed
            if (publishStateNow()) {
                initialPublished.set(true)
            } else {
                scheduleInitialPublish(2000L)
            }
        }, delayMs)
    }

    private fun isAllowedUid(ctx: Context, uid: Int): Boolean {
        if (uid == Process.SYSTEM_UID || uid == 0) return true
        allowedUids[uid]?.let { return it }
        val allowed = try {
            val pkgs = ctx.packageManager.getPackagesForUid(uid)
            pkgs?.any { it == SharedContract.MODULE_PKG || it == "com.android.systemui" } == true
        } catch (_: Throwable) {
            false
        }
        if (allowed) {
            allowedUids[uid] = true
        }
        return allowed
    }

    private fun executeCommand(
        cmd: String,
        pkg: String,
        vol: Float,
        muted: Boolean,
        enabled: Boolean
    ) {
        when (cmd) {
            SharedContract.CMD_SET_VOL -> {
                if (pkg.isBlank()) return
                val clampedVol = vol.coerceIn(0f, 1f)
                synchronized(lock) {
                    if (!muted && clampedVol >= 0.999f) {
                        volumePresets.remove(pkg)
                        mutedPackages.remove(pkg)
                    } else {
                        volumePresets[pkg] = clampedVol
                        if (muted) mutedPackages[pkg] = true else mutedPackages.remove(pkg)
                    }
                    presetsVersion++
                }
                scheduleSaveConfigToDisk()
                applyForPackage(pkg)
                publishStateNow()
            }
            SharedContract.CMD_REMOVE_PRESET -> {
                if (pkg.isBlank()) return
                synchronized(lock) {
                    volumePresets.remove(pkg)
                    mutedPackages.remove(pkg)
                    presetsVersion++
                }
                scheduleSaveConfigToDisk()
                applyForPackage(pkg)
                publishStateNow()
            }
            SharedContract.CMD_CLEAR_PRESETS -> {
                synchronized(lock) {
                    volumePresets.clear()
                    mutedPackages.clear()
                    presetsVersion++
                }
                scheduleSaveConfigToDisk()
                applyAllActivePlayers(forceDefault = true)
                publishStateNow()
            }
            SharedContract.CMD_SET_MULTI_FOCUS -> {
                multiFocusEnabled = enabled
                applyMultiFocusFlag()
                scheduleSaveConfigToDisk()
                publishStateNow()
            }
            SharedContract.CMD_SET_AUTO_EXPAND -> {
                autoExpandEnabled = enabled
                scheduleSaveConfigToDisk()
                publishStateNow()
            }
            SharedContract.CMD_SET_IGNORE_SYSTEM -> {
                ignoreSystemEnabled = enabled
                scheduleSaveConfigToDisk()
                publishStateNow()
            }
            SharedContract.CMD_SET_OVERLAY_SCALE -> {
                val pct = (vol * 100f).roundToInt().coerceIn(80, 110)
                overlayScalePct = pct
                scheduleSaveConfigToDisk()
                publishStateNow()
            }
            SharedContract.CMD_SET_OVERLAY_OPACITY -> {
                val pct = (vol * 100f).roundToInt().coerceIn(20, 100)
                overlayOpacityPct = pct
                scheduleSaveConfigToDisk()
                publishStateNow()
            }
            SharedContract.CMD_PING_SYSUI -> {
                sysuiLastPing = System.currentTimeMillis()
                publishStateNow(force = true)
            }
            SharedContract.CMD_REFRESH -> {
                uidToPkgCache.clear()
                applyAllActivePlayers(forceDefault = false)
                publishStateNow(force = true)
            }
        }
    }

    private fun getSnapshotPlayers(): List<AudioPlaybackConfiguration> {
        val pam = playbackMonitor ?: return emptyList()
        return try {
            val playerLock = XposedHelpers.getObjectField(pam, "mPlayerLock")
            @Suppress("UNCHECKED_CAST")
            val mPlayers = XposedHelpers.getObjectField(pam, "mPlayers") as? Map<Int, AudioPlaybackConfiguration>
                ?: return emptyList()
            synchronized(playerLock) {
                mPlayers.values.toList()
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun applyForPiid(piid: Int) {
        val pam = playbackMonitor ?: return
        val ctx = appContext ?: return
        val apc = try {
            val playerLock = XposedHelpers.getObjectField(pam, "mPlayerLock")
            @Suppress("UNCHECKED_CAST")
            val mPlayers = XposedHelpers.getObjectField(pam, "mPlayers") as? Map<Int, AudioPlaybackConfiguration>
                ?: return
            synchronized(playerLock) { mPlayers[piid] }
        } catch (_: Throwable) {
            null
        } ?: return

        applyVolumeToConfig(ctx, apc, skipDefault = true)
    }

    private fun applyForPackage(targetPkg: String) {
        val ctx = appContext ?: return
        for (apc in getSnapshotPlayers()) {
            val pkg = resolvePackageName(ctx, apc) ?: continue
            if (pkg == targetPkg) {
                applyVolumeToConfig(ctx, apc, skipDefault = false)
            }
        }
    }

    private fun applyAllActivePlayers(forceDefault: Boolean = false) {
        val ctx = appContext ?: return
        for (apc in getSnapshotPlayers()) {
            applyVolumeToConfig(ctx, apc, skipDefault = !forceDefault)
        }
    }

    private fun applyVolumeToConfig(
        ctx: Context,
        apc: AudioPlaybackConfiguration,
        skipDefault: Boolean
    ) {
        val pkg = resolvePackageName(ctx, apc) ?: return
        val muted = mutedPackages[pkg] == true
        val vol = volumePresets[pkg]
        if (skipDefault && !muted && vol == null) return
        val target = when {
            muted -> 0f
            vol != null -> vol.coerceIn(0f, 1f)
            else -> 1f
        }
        try {
            val proxy = getApcPlayerProxy(apc) ?: return
            setProxyVolume(proxy, target)
        } catch (_: Throwable) {
        }
    }

    private fun resolvePackageName(ctx: Context, apc: AudioPlaybackConfiguration, knownUid: Int = getApcUid(apc)): String? {
        val uid = knownUid
        try {
            val pkg = getApcPackageName(apc)
            if (!pkg.isNullOrBlank()) {
                if (uid >= Process.FIRST_APPLICATION_UID) {
                    if (uidToPkgCache.size >= 256) uidToPkgCache.clear()
                    uidToPkgCache[uid] = pkg
                }
                return pkg
            }
        } catch (_: Throwable) {
        }
        if (uid < 0) return null
        if (uid >= Process.FIRST_APPLICATION_UID) {
            uidToPkgCache[uid]?.let { return it }
        }
        return try {
            val resolved = ctx.packageManager.getPackagesForUid(uid)?.firstOrNull()
            if (resolved != null && uid >= Process.FIRST_APPLICATION_UID) {
                if (uidToPkgCache.size >= 256) uidToPkgCache.clear()
                uidToPkgCache[uid] = resolved
            }
            resolved
        } catch (_: Throwable) {
            null
        }
    }

    private fun findMethod(cls: Class<*>, name: String, vararg paramTypes: Class<*>): Method? {
        return try {
            cls.getMethod(name, *paramTypes).apply { isAccessible = true }
        } catch (_: Throwable) {
            try {
                cls.getDeclaredMethod(name, *paramTypes).apply { isAccessible = true }
            } catch (_: Throwable) {
                null
            }
        }
    }

    private fun getApcState(apc: AudioPlaybackConfiguration): Int {
        return try {
            (mGetPlayerState?.invoke(apc) ?: XposedHelpers.callMethod(apc, "getPlayerState")) as? Int ?: -1
        } catch (_: Throwable) {
            -1
        }
    }

    private fun getApcUid(apc: AudioPlaybackConfiguration): Int {
        return try {
            (mGetClientUid?.invoke(apc) ?: XposedHelpers.callMethod(apc, "getClientUid")) as? Int ?: -1
        } catch (_: Throwable) {
            -1
        }
    }

    private fun getApcPackageName(apc: AudioPlaybackConfiguration): String? {
        return try {
            (mGetClientPkg?.invoke(apc) ?: XposedHelpers.callMethod(apc, "getClientPackageName")) as? String
        } catch (_: Throwable) {
            null
        }
    }

    private fun getApcPlayerType(apc: AudioPlaybackConfiguration): Int {
        return try {
            (mGetPlayerType?.invoke(apc) ?: XposedHelpers.callMethod(apc, "getPlayerType")) as? Int ?: -1
        } catch (_: Throwable) {
            -1
        }
    }

    private fun getApcPlayerProxy(apc: AudioPlaybackConfiguration): Any? {
        return try {
            mGetPlayerProxy?.invoke(apc) ?: XposedHelpers.callMethod(apc, "getPlayerProxy")
        } catch (_: Throwable) {
            null
        }
    }

    private fun setProxyVolume(proxy: Any, target: Float) {
        var m = mProxySetVolume
        if (m == null || !m.declaringClass.isInstance(proxy)) {
            m = findMethod(proxy.javaClass, "setVolume", Float::class.javaPrimitiveType!!)
            if (m != null) mProxySetVolume = m
        }
        if (m != null) {
            m.invoke(proxy, target)
        } else {
            XposedHelpers.callMethod(proxy, "setVolume", target)
        }
    }

    private fun playerTypeLabel(type: Int): String = when (type) {
        1 -> "AudioTrack"
        2 -> "MediaPlayer"
        3 -> "SoundPool"
        11, 12 -> "OpenSL"
        13 -> "AAudio"
        else -> "Type$type"
    }

    private fun schedulePublishState() {
        val handler = eventHandler ?: return
        if (publishScheduled.compareAndSet(false, true)) {
            handler.postDelayed({
                publishScheduled.set(false)
                publishStateNow()
            }, 120L)
        }
    }

    private fun getPresetsArraySnapshot(ver: Long): JSONArray {
        if (cachedPresetsVersion == ver) return cachedPresetsArray
        val rebuilt = synchronized(lock) {
            val arr = JSONArray()
            val allPkgs = (volumePresets.keys + mutedPackages.keys).toSortedSet()
            for (pkg in allPkgs) {
                arr.put(JSONObject().apply {
                    put("pkg", pkg)
                    put("vol", (volumePresets[pkg] ?: 1f).toDouble())
                    put("muted", mutedPackages[pkg] == true)
                })
            }
            cachedPresetsArray = arr
            cachedPresetsVersion = presetsVersion
            arr
        }
        return rebuilt
    }

    private fun publishStateNow(force: Boolean = false): Boolean {
        val ctx = appContext ?: return false
        val token = Binder.clearCallingIdentity()
        return try {
            val players = getSnapshotPlayers()
            data class Group(
                val pkg: String,
                val uid: Int,
                val types: LinkedHashSet<String> = linkedSetOf(),
                var count: Int = 0
            )
            val grouped = linkedMapOf<String, Group>()
            for (apc in players) {
                val state = getApcState(apc)
                // Include started (2) or paused (3) players; skip idle (1) or released (0) SoundPools unless started
                if (state != 2 && state != 3) {
                    continue
                }
                val uid = getApcUid(apc)
                val pkg = resolvePackageName(ctx, apc, uid) ?: continue
                val pType = playerTypeLabel(getApcPlayerType(apc))
                val g = grouped.getOrPut(pkg) { Group(pkg, uid) }
                g.types.add(pType)
                g.count++
            }

            val pVer = presetsVersion
            val keySb = StringBuilder(128)
            keySb.append(sysuiLastPing).append('|')
                .append(multiFocusEnabled).append('|')
                .append(autoExpandEnabled).append('|')
                .append(ignoreSystemEnabled).append('|')
                .append(overlayScalePct).append('|')
                .append(overlayOpacityPct).append('|')
                .append(pVer)

            for (g in grouped.values) {
                val muted = mutedPackages[g.pkg] == true
                val vol = volumePresets[g.pkg] ?: 1f
                keySb.append(';').append(g.pkg)
                    .append(':').append(g.uid)
                    .append(':').append(g.count)
                    .append(':').append(vol)
                    .append(':').append(muted)
                for (t in g.types) {
                    keySb.append(',').append(t)
                }
            }

            val contentKey = keySb.toString()
            if (!force && contentKey == lastPublishedContentKey) {
                return true
            }

            val root = JSONObject().apply {
                put("sysuiTs", sysuiLastPing)
                put("multiFocus", multiFocusEnabled)
                put("autoExpand", autoExpandEnabled)
                put("ignoreSystem", ignoreSystemEnabled)
                put("overlayScale", overlayScalePct)
                put("overlayOpacity", overlayOpacityPct)

                val activeArr = JSONArray()
                for (g in grouped.values) {
                    val isSys = g.pkg in SharedContract.SYSTEM_NOISE_PACKAGES ||
                        g.uid == Process.SYSTEM_UID
                    val muted = mutedPackages[g.pkg] == true
                    val vol = volumePresets[g.pkg] ?: 1f
                    activeArr.put(JSONObject().apply {
                        put("pkg", g.pkg)
                        put("uid", g.uid)
                        put("count", g.count)
                        put("vol", vol.toDouble())
                        put("muted", muted)
                        put("sys", isSys)
                        put("types", JSONArray(g.types.toList()))
                    })
                }
                put("active", activeArr)
                put("presets", getPresetsArraySnapshot(pVer))
                put("ts", System.currentTimeMillis())
            }

            Settings.Global.putString(
                ctx.contentResolver,
                SharedContract.SETTINGS_STATE_KEY,
                root.toString()
            )
            lastPublishedContentKey = contentKey
            true
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: publishState error: $t")
            false
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun scheduleSaveConfigToDisk() {
        val handler = eventHandler
        if (handler == null) {
            saveConfigToDisk()
            return
        }
        handler.removeCallbacks(saveRunnable)
        handler.postDelayed(saveRunnable, 500L)
    }

    private fun loadConfigFromDisk() {
        try {
            if (!CONFIG_FILE.exists()) return
            val obj = JSONObject(CONFIG_FILE.readText())
            multiFocusEnabled = obj.optBoolean("multiFocus", false)
            autoExpandEnabled = obj.optBoolean("autoExpand", true)
            ignoreSystemEnabled = obj.optBoolean("ignoreSystem", true)
            overlayScalePct = obj.optInt("overlayScale", SharedContract.DEFAULT_OVERLAY_SCALE_PCT).coerceIn(80, 110)
            overlayOpacityPct = obj.optInt("overlayOpacity", SharedContract.DEFAULT_OVERLAY_OPACITY_PCT).coerceIn(20, 100)
            val vols = obj.optJSONObject("vols")
            if (vols != null) {
                for (k in vols.keys()) {
                    volumePresets[k] = vols.optDouble(k, 1.0).toFloat().coerceIn(0f, 1f)
                }
            }
            val muted = obj.optJSONArray("muted")
            if (muted != null) {
                for (i in 0 until muted.length()) {
                    val pkg = muted.optString(i, "")
                    if (pkg.isNotBlank()) mutedPackages[pkg] = true
                }
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: loadConfig error: $t")
        }
    }

    private fun saveConfigToDisk() {
        try {
            val payload = synchronized(lock) {
                JSONObject().apply {
                    put("multiFocus", multiFocusEnabled)
                    put("autoExpand", autoExpandEnabled)
                    put("ignoreSystem", ignoreSystemEnabled)
                    put("overlayScale", overlayScalePct)
                    put("overlayOpacity", overlayOpacityPct)
                    put("vols", JSONObject().apply {
                        for ((k, v) in volumePresets) put(k, v.toDouble())
                    })
                    put("muted", JSONArray(mutedPackages.keys.toList()))
                }.toString()
            }
            synchronized(fileWriteLock) {
                val tmp = File("${CONFIG_FILE.absolutePath}.tmp")
                tmp.writeText(payload)
                tmp.renameTo(CONFIG_FILE)
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: saveConfig error: $t")
        }
    }
}
