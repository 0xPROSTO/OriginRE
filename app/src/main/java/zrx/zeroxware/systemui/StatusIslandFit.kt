package zrx.zeroxware.systemui

import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import java.util.WeakHashMap
import zrx.zeroxware.core.HookDiagnostics

/** The capsule lives in another window. Keep both status bars clear during the unlock crossfade. */
internal object StatusIslandFit {
    private val rows = WeakHashMap<ViewGroup, Unit>()
    private var edge = 0f

    fun track(row: ViewGroup) {
        if (rows.put(row, Unit) != null) return
        val listener = Fit(row)
        row.addOnAttachStateChangeListener(listener)
        if (row.isAttachedToWindow) listener.onViewAttachedToWindow(row)
    }

    fun onEdge(right: Float) {
        if (edge == right) return
        edge = right
        // The separate island window can animate without any traversal of the status bar.
        for (row in rows.keys) if (row.isAttachedToWindow) row.invalidate()
    }

    private class Fit(private val row: ViewGroup) : View.OnAttachStateChangeListener, ViewTreeObserver.OnPreDrawListener {
        private val position = IntArray(2)
        private var scaled = false

        override fun onViewAttachedToWindow(v: View) {
            v.viewTreeObserver.addOnPreDrawListener(this)
        }

        override fun onViewDetachedFromWindow(v: View) {
            v.viewTreeObserver.removeOnPreDrawListener(this)
            restore()
        }

        override fun onPreDraw(): Boolean {
            if (edge > 0f || scaled) HookDiagnostics.attempt("IosStatusIcons", "island clearance") { fit() }
            return true
        }

        private fun restore() {
            if (!scaled) return
            val group = row.parent as? View ?: return
            group.scaleX = 1f
            group.scaleY = 1f
            group.resetPivot()
            scaled = false
        }

        private fun fit() {
            if (edge <= 0f) return restore()
            val group = row.parent as? ViewGroup ?: return
            val parent = group.parent as? View ?: return
            if (group.width == 0 || !group.isShown) return
            // The row spans the whole half-screen. Only its visible, translated slots count.
            var start = row.width.toFloat()
            for (i in 0 until row.childCount) {
                val slot = row.getChildAt(i)
                if (slot.visibility == View.VISIBLE && slot.alpha > 0f && slot.width > 0) start = minOf(start, slot.x)
            }
            val occupied = group.width - row.left - start
            parent.getLocationOnScreen(position)
            val available = position[0] + group.right - edge - row.paddingEnd
            if (occupied <= 0f || available >= occupied) return restore()
            val scale = (available / occupied).coerceIn(0f, 1f)
            group.pivotX = group.width.toFloat()
            group.pivotY = group.height * .5f
            group.scaleX = scale
            group.scaleY = scale
            scaled = true
        }
    }
}
