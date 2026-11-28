package zrx.zeroxware

/**
 * Obfuscated names in vivo's launcher (com.bbk.launcher2). Each launcher build may shift them: 17.0.0.402
 * (firmware 17.1.11.8) moved most (c9.c -> d9.c, ItemIcon.C7 -> I7, model x9 -> w9, ...), 17.0.0.422
 * (firmware 17.1.13.6) moved many back to the older names and some to new ones (MaterialEffectManager
 * c9.d, its utils bn.l, ItemIcon.J7, DragLayer.S1). Old names often belong to other classes or methods in
 * another build, so names are picked by the launcher's generation, not by trying them in turn.
 */
internal object LauncherNames {
    /** Launchers before 17.0.0.402. */
    const val OLD = 0
    /** 17.0.0.402. */
    const val G402 = 1
    /** 17.0.0.422. */
    const val G422 = 2

    @Volatile
    private var generation: Int? = null

    fun generation(loader: ClassLoader?): Int = generation ?: run {
        fun has(vararg names: String) = names.all { runCatching { Class.forName(it, false, loader) }.isSuccess }
        when {
            // Both appear only from 17.0.0.422 on (e1.b and v1.g exist there too, as other classes).
            has("c9.d", "bn.l") -> G422
            has("e1.b", "v1.g") -> G402
            else -> OLD
        }.also { generation = it }
    }

    /** Whether the launcher is 17.0.0.402 or newer. */
    fun renamed(loader: ClassLoader?): Boolean = generation(loader) >= G402

    /** The name for the launcher's generation: [old] before 17.0.0.402, [g402] on it, [g422] from 17.0.0.422 on. */
    fun pick(loader: ClassLoader?, old: String, g402: String, g422: String): String = when (generation(loader)) {
        G422 -> g422
        G402 -> g402
        else -> old
    }

    /** Model getters (launcherCommon.mode.f): component, span X, span Y. */
    fun componentGetter(loader: ClassLoader?) = pick(loader, "M2", "N2", "O2")
    fun spanXGetter(loader: ClassLoader?) = pick(loader, "x9", "w9", "A9")
    fun spanYGetter(loader: ClassLoader?) = pick(loader, "m9", "l9", "p9")

    /** The launcher's bridge to SurfaceFlinger's app window animations (log tag "AnimationServer"). */
    fun animationServer(loader: ClassLoader?) = pick(loader, "u.m", "v.m", "u.m")
}
