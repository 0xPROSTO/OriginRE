package zrx.zeroxware

import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam

/** API 101 lifecycle enables the service; Vector 102 permits legacy hooks for target API 101. */
class OriginOs7Entry : XposedModule() {
    private var process = ""
    private val installed = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<ClassLoader, Boolean>())
    override fun onModuleLoaded(param: ModuleLoadedParam) {
        process = param.processName
        HookDiagnostics.processName = process
        HookDiagnostics.event("entry", "MODULE_LOADED", process)
    }
    override fun onPackageReady(param: PackageReadyParam) {
        if (param.packageName == "android" && process != "system_server") return
        if (param.packageName !in ScopeTargets.allowed) {
            // Any other package in the scope is a keyboard asked for by the AOSP switch key ([ScopeTargets.required]), or a new app
            // Vector's "include new apps" took in until the app removes it ([ScopeTargets.unused]): the switch key hook only, which
            // acts in an input method's own bar alone.
            if (param.isFirstPackage && installed.add(param.classLoader)) runCatching { ImeSwitchKey.install() }
                .onFailure { HookDiagnostics.event("entry", "INSTALL_ERROR", param.packageName, it) }
            return
        }
        if (!installed.add(param.classLoader)) return
        runCatching { HookRouter.handle(HookPackage(param.packageName, process, param.classLoader)) }
            .onFailure { HookDiagnostics.event("entry", "INSTALL_ERROR", param.packageName, it) }
    }
    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        if (!installed.add(param.classLoader)) return
        runCatching { HookRouter.handle(HookPackage("android", "system_server", param.classLoader)) }
            .onFailure { HookDiagnostics.event("entry", "INSTALL_ERROR", "system_server", it) }
    }
}

data class HookPackage(val packageName: String, val processName: String?, val classLoader: ClassLoader)
