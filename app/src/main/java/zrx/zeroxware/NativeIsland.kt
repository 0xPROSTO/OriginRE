package zrx.zeroxware

import android.service.notification.StatusBarNotification
import java.util.Collections

/**
 * Putting cards on vivo's island and taking them off through its own policy, as if the
 * notification had just arrived; the hooks in [Island] see these calls like any other.
 */
internal object NativeIsland {
    private const val TAG = "Island"
    /** Keys whose island card is a rebuilt progress card: the next one updates it. */
    private val shown: MutableSet<String> = Collections.synchronizedSet(HashSet())

    fun isShown(key: String) = key in shown

    fun forget(key: String) {
        shown.remove(key)
    }

    /** The policy singleton: on OriginOS 7 it sits in a holder class, `INNER.INSTANCE`. */
    fun policy(loader: ClassLoader): Any =
        HookDiagnostics.findClass("${Island.POLICY}\$INNER", true, loader).getDeclaredField("INSTANCE")
            .apply { isAccessible = true }.get(null) ?: error("policy not created yet")

    fun listener(policy: Any): Any = read(policy, "mSuperXListener") ?: error("policy has no listener yet")

    /** Notification keys on the island now, each to the business id vivo shows it under. */
    @Suppress("UNCHECKED_CAST")
    private fun chips(policy: Any) = read(policy, "mCurrentShowChipsNotisInfo") as? MutableMap<Any?, Any?>

    private fun read(target: Any, field: String): Any? =
        target.javaClass.getDeclaredField(field).apply { isAccessible = true }.get(target)

    /** After the policy has seen [sbn], which the island should have taken when [wanted]. */
    fun settle(policy: Any, sbn: StatusBarNotification, wanted: Boolean) {
        if (!wanted) {
            if (IslandProgress.isFinished(sbn.notification)) shown.remove(sbn.key)
            return
        }
        val converted = IslandProgress.isConverted(sbn.notification)
        if (chips(policy)?.containsKey(sbn.key) == true) {
            if (converted) shown.add(sbn.key)
            HookDiagnostics.applied(TAG, if (converted) "progress card taken" else "live update taken")
        } else HookDiagnostics.event(TAG, "NOT_APPLIED", "policy turned the card down")
    }

    /** Hands [card] to the policy's listener as a SuperX progress card. */
    fun post(loader: ClassLoader, card: StatusBarNotification) {
        val policy = policy(loader)
        val sbn = IslandProgress.convert(card, isShown(card.key))
        // Called through the interface: the implementation may not be public.
        HookDiagnostics.findClass("${Island.LISTENER}\$SuperXListener", false, loader)
            .diagnosticMethod("onSuperXNotificationArrived", StatusBarNotification::class.java)
            .invoke(listener(policy), sbn)
        if (chips(policy)?.containsKey(sbn.key) == true) shown.add(card.key)
        else HookDiagnostics.event(TAG, "NOT_APPLIED", "policy turned ${card.tag} down")
    }

    /** Takes the card for [key] off the island, if it is up. */
    fun take(loader: ClassLoader, key: String) {
        shown.remove(key)
        val business = chips(policy(loader))?.remove(key) as? String ?: return
        HookDiagnostics.findClass(Island.POLICY, false, loader)
            .diagnosticMethod("sendIslandDelete", String::class.java)
            .apply { isAccessible = true }
            .invoke(null, business)
        HookDiagnostics.applied(TAG, "card taken down")
    }
}
