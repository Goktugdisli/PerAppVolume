package com.cepheus.perappvolume.xposed

import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.callbacks.XC_LoadPackage

class XposedEntry : IXposedHookLoadPackage {
    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        when (lpparam.packageName) {
            "android" -> {
                XposedBridge.log("PerAppVolume: hooking android (system_server)")
                SystemServerHook.hook(lpparam)
            }
            "com.android.systemui" -> {
                if (!lpparam.isFirstApplication) return
                XposedBridge.log("PerAppVolume: hooking com.android.systemui")
                SystemUiHook.hook(lpparam)
            }
        }
    }
}
