package zrx.zeroxware

/**
 * Obfuscated names in vivo's launcher (com.bbk.launcher2). The launcher of firmware 17.1.11.8
 * (17.0.0.402) shifted most of them (c9.c -> d9.c, ItemIcon.C7 -> I7, model x9 -> w9, ...), and
 * several old names now belong to other classes or methods, so names are picked by the launcher's
 * generation, not by trying them in turn. e1.b and v1.g appear only in the newer launcher.
 */
internal object LauncherNames {
    @Volatile
    private var renamed: Boolean? = null

    fun renamed(loader: ClassLoader?): Boolean = renamed ?: runCatching {
        Class.forName("e1.b", false, loader)
        Class.forName("v1.g", false, loader)
    }.isSuccess.also { renamed = it }

    /** [old] on launchers before 17.0.0.402, [new] from it on. */
    fun pick(loader: ClassLoader?, old: String, new: String): String = if (renamed(loader)) new else old

    /** Model getters (launcherCommon.mode.f): component, span X, span Y. */
    fun componentGetter(loader: ClassLoader?) = pick(loader, "M2", "N2")
    fun spanXGetter(loader: ClassLoader?) = pick(loader, "x9", "w9")
    fun spanYGetter(loader: ClassLoader?) = pick(loader, "m9", "l9")
}
