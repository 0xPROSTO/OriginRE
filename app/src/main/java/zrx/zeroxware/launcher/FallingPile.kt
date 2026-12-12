package zrx.zeroxware.launcher

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.RectF
import android.os.SystemClock
import android.view.Choreographer
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.OvershootInterpolator
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random
import zrx.zeroxware.app.t
import zrx.zeroxware.app.text
import zrx.zeroxware.core.HookDiagnostics

/**
 * The fallen pile: an overlay over the stage that runs a small rigid-body simulation and moves
 * the real views along. Every piece is made of rounded rectangles (an icon's tile and label, a
 * widget's card); pairs collide by separating axes with clipped reference faces, and a
 * sequential-impulse solver with warm starting keeps stacks at rest.
 */
internal class PileView(context: Context, private val shaker: Shaker) : View(context) {
    /** A rounded rectangle in the piece's frame: a core box of half size (hx, hy) grown by [r]. */
    private class Part(val cx: Float, val cy: Float, val hx: Float, val hy: Float, val r: Float) {
        val width get() = 2f * (hx + r)
        val height get() = 2f * (hy + r)
    }

    /** A part's core box in pile space: corners v0..v3 and the outward normal of each edge vi → vi+1. */
    private class WorldBox {
        val v = FloatArray(8)
        val n = FloatArray(8)
        var r = 0f
    }

    /**
     * One launcher item as a rigid body. (x, y) is its centre of mass in pile space; the real
     * view is moved there through its translation and rotation.
     */
    private class Piece(
        val view: View,
        val index: Int,
        val parts: Array<Part>,
        val restX: Float,
        val restY: Float,
        /** The view's centre seen from the centre of mass, unturned. */
        private val centreDx: Float,
        private val centreDy: Float,
    ) {
        private val baseTx = view.translationX
        private val baseTy = view.translationY
        private val baseRotation = view.rotation
        /** From the view's pivot to its centre, scaled: the view turns about its pivot, the piece about its centre. */
        private val pivotDx = (view.width / 2f - view.pivotX) * view.scaleX
        private val pivotDy = (view.height / 2f - view.pivotY) * view.scaleY
        val boxes = Array(parts.size) { WorldBox() }

        var x = restX
        var y = restY
        var vx = 0f
        var vy = 0f
        var angle = 0f
        var spin = 0f
        var invMass = 0f
        var invInertia = 0f
        /** Radius around the centre of mass that holds every part: the broad phase. */
        var extent = 0f

        /** Pile-space point of ([lx], [ly]) in the piece's frame. */
        fun world(lx: Float, ly: Float): Pair<Float, Float> {
            val c = cos(angle)
            val s = sin(angle)
            return Pair(x + lx * c - ly * s, y + lx * s + ly * c)
        }

        /** The piece's frame point under pile-space ([px], [py]). */
        fun local(px: Float, py: Float): Pair<Float, Float> {
            val c = cos(angle)
            val s = sin(angle)
            val dx = px - x
            val dy = py - y
            return Pair(dx * c + dy * s, dy * c - dx * s)
        }

        fun covers(px: Float, py: Float): Boolean {
            val (lx, ly) = local(px, py)
            return parts.any { abs(lx - it.cx) <= it.hx + it.r && abs(ly - it.cy) <= it.hy + it.r }
        }

        /** Moves the real view to where the piece is. */
        fun place() {
            val (centreX, centreY) = world(centreDx, centreDy)
            val c = cos(angle)
            val s = sin(angle)
            // Turning about the pivot shifts the centre; take that back out.
            view.translationX = baseTx + centreX - (restX + centreDx) + pivotDx - (pivotDx * c - pivotDy * s)
            view.translationY = baseTy + centreY - (restY + centreDy) + pivotDy - (pivotDx * s + pivotDy * c)
            view.rotation = baseRotation + Math.toDegrees(angle.toDouble()).toFloat()
        }

        fun reset() {
            view.translationX = baseTx
            view.translationY = baseTy
            view.rotation = baseRotation
        }

        /**
         * Mass from the parts' area, but only its square root: a 4×2 widget weighs about four
         * icons, not seventeen. Sequential impulses cannot hold up large mass ratios, and a widget
         * lying on icons used to press them into each other.
         */
        fun weigh(density: Float) {
            val area = parts.sumOf { (it.width * it.height).toDouble() }.toFloat()
            val moment = parts.sumOf { p ->
                (p.width * p.height * ((p.width * p.width + p.height * p.height) / 12f + p.cx * p.cx + p.cy * p.cy)).toDouble()
            }.toFloat()
            val mass = sqrt(area / (1000f * density * density))
            invMass = 1f / mass
            invInertia = area / (mass * moment)
            extent = parts.maxOf { hypot(abs(it.cx) + it.hx + it.r, abs(it.cy) + it.hy + it.r) }
        }

        /** Puts the parts' boxes where the piece is now. */
        fun pose() {
            val c = cos(angle)
            val s = sin(angle)
            parts.forEachIndexed { i, p ->
                val box = boxes[i]
                val mx = x + p.cx * c - p.cy * s
                val my = y + p.cx * s + p.cy * c
                // Half axes of the turned box.
                val ax = p.hx * c
                val ay = p.hx * s
                val bx = -p.hy * s
                val by = p.hy * c
                for (k in 0 until 4) {
                    box.v[2 * k] = mx + CORNER_SIGNS[2 * k] * ax + CORNER_SIGNS[2 * k + 1] * bx
                    box.v[2 * k + 1] = my + CORNER_SIGNS[2 * k] * ay + CORNER_SIGNS[2 * k + 1] * by
                }
                // Edge normals: up, right, down, left of the turned box.
                box.n[0] = s; box.n[1] = -c
                box.n[2] = c; box.n[3] = s
                box.n[4] = -s; box.n[5] = c
                box.n[6] = -c; box.n[7] = -s
                box.r = p.r
            }
        }

        /** Applies impulse ([jx], [jy]) at ([rx], [ry]) from the centre of mass. */
        fun kick(jx: Float, jy: Float, rx: Float, ry: Float) {
            vx += jx * invMass
            vy += jy * invMass
            spin += (rx * jy - ry * jx) * invInertia
        }
    }

    /** Clipping and z order changed for the fall, to be put back afterwards. */
    private class Freed {
        private val groups = LinkedHashMap<ViewGroup, BooleanArray>()
        private val depths = ArrayList<Pair<View, Float>>()
        private var lifted: Pair<View, ViewOutlineProvider?>? = null

        /** Lets [view] leave its cell: no ancestor up to [root] clips it. */
        fun unclip(view: View, root: ViewGroup) {
            var group = view.parent as? ViewGroup
            while (group != null) {
                groups.getOrPut(group) {
                    booleanArrayOf(group.clipChildren, group.clipToPadding, group.clipToOutline).also {
                        group.clipChildren = false
                        group.clipToPadding = false
                        group.clipToOutline = false
                    }
                }
                if (group === root) break
                group = group.parent as? ViewGroup
            }
        }

        fun shift(view: View, dz: Float) {
            depths += view to view.translationZ
            view.translationZ += dz
        }

        /** Over everything, with no outline that would cast or clip. */
        fun lift(view: View) {
            lifted = view to view.outlineProvider
            view.outlineProvider = null
            shift(view, 2f)
        }

        fun restore() {
            for ((group, flags) in groups) {
                group.clipChildren = flags[0]
                group.clipToPadding = flags[1]
                group.clipToOutline = flags[2]
            }
            groups.clear()
            for ((view, z) in depths.asReversed()) view.translationZ = z
            depths.clear()
            lifted?.let { (view, outline) -> view.outlineProvider = outline }
            lifted = null
        }
    }

    /** A piece held by a finger: the point taken, in the piece's frame, and where the finger is now. */
    private class Grip(val piece: Piece, val lx: Float, val ly: Float, var x: Float, var y: Float)

    private val density = resources.displayMetrics.density
    private val pieces = ArrayList<Piece>()
    private val freed = Freed()
    private var running = false
    private var homing = false
    private var lastFrameNs = 0L
    private var lastClick = 0L
    private var grip: Grip? = null
    private val held: Piece? get() = grip?.piece
    private val ticker = Choreographer.FrameCallback(::frame)
    private val doubleTap = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (pieces.any { it.covers(e.x, e.y) }) return false
            shaker.putBack(animated = true)
            return true
        }
    })

    /** One contact point; n points from a to b, a == null is a static wall. */
    private class Contact {
        var a: Piece? = null
        lateinit var b: Piece
        var px = 0f; var py = 0f
        var nx = 0f; var ny = 0f
        var pen = 0f
        var rax = 0f; var ray = 0f; var rbx = 0f; var rby = 0f
        var tx = 0f; var ty = 0f
        var massN = 0f; var massT = 0f
        /** Normal velocity the solver aims for: bounce when touching, gap / dt when speculative. */
        var target = 0f
        var jn = 0f; var jt = 0f
        /** Identifies the same touching feature across steps for warm starting. */
        var key = 0L
    }

    /** Last step's accumulated impulses by contact key (open addressing, no boxing per step). */
    private class ImpulseCache {
        private var keys = LongArray(256)
        private var normal = FloatArray(256)
        private var tangent = FloatArray(256)
        private var used = BooleanArray(256)
        private var size = 0

        fun clear() {
            if (size == 0) return
            used.fill(false)
            size = 0
        }

        private fun slot(key: Long): Int {
            val mask = keys.size - 1
            var i = ((key * -0x61c8864680b583ebL) ushr 40).toInt() and mask
            while (used[i] && keys[i] != key) i = (i + 1) and mask
            return i
        }

        fun put(key: Long, jn: Float, jt: Float) {
            if ((size + 1) * 2 > keys.size) grow()
            val i = slot(key)
            if (!used[i]) { used[i] = true; keys[i] = key; size++ }
            normal[i] = jn
            tangent[i] = jt
        }

        /** Index of [key] or -1; read the values with [normal] / [tangent]. */
        fun find(key: Long): Int {
            if (size == 0) return -1
            val i = slot(key)
            return if (used[i]) i else -1
        }

        fun normal(i: Int) = normal[i]
        fun tangent(i: Int) = tangent[i]

        private fun grow() {
            val oldKeys = keys; val oldN = normal; val oldT = tangent; val oldUsed = used
            keys = LongArray(oldKeys.size * 2); normal = FloatArray(keys.size)
            tangent = FloatArray(keys.size); used = BooleanArray(keys.size)
            size = 0
            for (i in oldKeys.indices) if (oldUsed[i]) put(oldKeys[i], oldN[i], oldT[i])
        }
    }

    private val contacts = ArrayList<Contact>()
    private var contactCount = 0
    /**
     * Overlap a pair already had where it was laid out (labels, widget margins). Contacts of
     * that pair only count penetration beyond it and the allowance shrinks over time, so the
     * pair eases apart instead of jumping in the first frame or sinking further.
     */
    private val allowance = HashMap<Long, Float>()
    private var penOffset = 0f
    private var deepest = 0f
    private val clip = FloatArray(4)
    private var bestEdge = 0
    /** Nearest points on a and b found by [closest]. */
    private val near = FloatArray(4)
    private var nearGap = 0f
    private var nearCorner = false
    private var nearFeature = 0
    private val cache = ImpulseCache()
    private var stepDt = 0f
    private var cachedDt = 0f
    /**
     * Contacts are created this far before touching so fast pieces stop at the surface. Set
     * per pair from how far the two can close in one sub-step, so even a thrown icon meets
     * the contact before it overlaps.
     */
    private var speculative = 0f
    private var minSpeculative = 0f
    private var elapsed = 0f
    private var peakAt = 0f
    private var peakInfo = ""
    private var frameMax = 0f
    private val series = StringBuilder()
    /** Thinnest part of any body, the yardstick for sub-stepping. */
    private var minThickness = Float.MAX_VALUE
    private var peakOverlap = 0f

    /** Frees the stage's views and moves its other views out of the way. */
    fun free(stage: Stage) {
        stage.sink.forEach { freed.shift(it, -4f) }
        stage.pieces.forEach { freed.unclip(it, stage.host) }
        stage.lift?.let(freed::lift)
    }

    /** Adds [view] as a piece; [origin] is this pile's top left on screen. */
    fun add(view: View, origin: IntArray) {
        val sx = view.scaleX
        val sy = view.scaleY
        val w = view.width * sx
        val h = view.height * sy
        if (w < 2f || h < 2f) return
        val at = IntArray(2).also(view::getLocationOnScreen)
        // The parts are measured from the view's visual centre, here in pile space.
        val centreX = at[0] - origin[0] + w / 2f
        val centreY = at[1] - origin[1] + h / 2f
        val halfW = view.width / 2f
        val halfH = view.height / 2f
        val rects = (shaker.glass(view)?.let(::listOf) ?: outline(view)).map { (r, corner) ->
            RectF((r.left - halfW) * sx, (r.top - halfH) * sy, (r.right - halfW) * sx, (r.bottom - halfH) * sy) to corner * min(sx, sy)
        }
        // Centre of mass: the parts' centres weighted by their area.
        val area = rects.sumOf { (r, _) -> (r.width() * r.height()).toDouble() }.toFloat()
        val mx = rects.sumOf { (r, _) -> (r.centerX() * r.width() * r.height()).toDouble() }.toFloat() / area
        val my = rects.sumOf { (r, _) -> (r.centerY() * r.width() * r.height()).toDouble() }.toFloat() / area
        val parts = rects.map { (r, corner) ->
            val round = corner.coerceAtMost(min(r.width(), r.height()) / 2f - 0.5f).coerceAtLeast(0f)
            Part(r.centerX() - mx, r.centerY() - my, max(r.width() / 2f - round, 0.5f), max(r.height() / 2f - round, 0.5f), round)
        }.toTypedArray()
        val piece = Piece(view, pieces.size, parts, centreX + mx, centreY + my, -mx, -my)
        piece.weigh(density)
        // Upright views have no inertia and only slide. The rest start with a barely visible
        // spin, so the pile never looks scripted; nothing is thrown, pieces start where they are.
        if (shaker.upright(view)) piece.invInertia = 0f else piece.spin = (Random.nextFloat() - 0.5f) * 0.6f
        piece.pose()
        pieces += piece
    }

    /**
     * Visible parts of a launcher item in view coordinates with their corner radius:
     * the icon tile and the label for icons and folders, the card for widgets.
     */
    private fun outline(view: View): List<Pair<RectF, Float>> {
        val w = view.width.toFloat()
        val h = view.height.toFloat()
        val parts = ArrayList<Pair<RectF, Float>>(2)
        if (view is TextView) {
            val icon = view.compoundDrawables[1]
            val dw = (icon?.bounds?.width()?.takeIf { it > 0 } ?: icon?.intrinsicWidth ?: 0).toFloat()
            val dh = (icon?.bounds?.height()?.takeIf { it > 0 } ?: icon?.intrinsicHeight ?: 0).toFloat()
            if (dw > 0f && dh > 0f && dw <= w * 1.05f && dh <= h) {
                val space = w - view.compoundPaddingLeft - view.compoundPaddingRight
                val left = view.compoundPaddingLeft + (space - dw) / 2f
                val top = view.paddingTop.toFloat()
                val tile = RectF(left, top, left + dw, top + dh)
                tile.intersect(0f, 0f, w, h)
                parts += tile to min(tile.width(), tile.height()) * 0.24f
                label(view, w, tile.bottom + view.compoundDrawablePadding, h, 0f)?.let { parts += it }
                return parts
            }
        } else if (view is ViewGroup && view.javaClass.name.contains("FolderIcon")) {
            val tile = RectF()
            var labelPart: Pair<RectF, Float>? = null
            for (i in 0 until view.childCount) {
                val child = view.getChildAt(i)
                if (child.visibility != View.VISIBLE || child.width <= 0 || child.height <= 0) continue
                if (child is TextView && !child.text.isNullOrBlank() && labelPart == null) {
                    labelPart = label(child, w, child.top + child.paddingTop.toFloat(), child.bottom.toFloat(), child.left.toFloat())
                } else {
                    tile.union(child.left.toFloat(), child.top.toFloat(), child.right.toFloat(), child.bottom.toFloat())
                }
            }
            if (tile.intersect(0f, 0f, w, h) && tile.width() > 2f && tile.height() > 2f) {
                parts += tile to min(tile.width(), tile.height()) * 0.24f
                labelPart?.takeIf { it.first.top >= tile.bottom - 2f }?.let { parts += it }
                return parts
            }
        }
        // Widgets: the host view is padded past the visible card, so use its content.
        val card = RectF(0f, 0f, w, h)
        if (view is ViewGroup && view.childCount > 0) {
            val content = RectF()
            for (i in 0 until view.childCount) {
                val child = view.getChildAt(i)
                if (child.visibility == View.VISIBLE && child.width > 0 && child.height > 0) {
                    content.union(child.left.toFloat(), child.top.toFloat(), child.right.toFloat(), child.bottom.toFloat())
                }
            }
            val padded = RectF(view.paddingLeft.toFloat(), view.paddingTop.toFloat(), w - view.paddingRight, h - view.paddingBottom)
            if (content.intersect(padded) && content.width() > w * 0.4f && content.height() > h * 0.4f) card.set(content)
        }
        parts += card to min(20f * density, min(card.width(), card.height()) / 4f)
        return parts
    }

    /** The label's text as a pill under the tile; null for hidden or empty labels. */
    private fun label(text: TextView, itemWidth: Float, top: Float, limit: Float, offsetX: Float): Pair<RectF, Float>? {
        val content = text.text?.toString()?.takeIf { it.isNotBlank() } ?: return null
        if (text.currentTextColor ushr 24 == 0) return null
        val lines = text.layout?.lineCount?.coerceIn(1, 2) ?: 1
        val height = min(text.lineHeight * lines.toFloat(), limit - top)
        if (height < 4f * density) return null
        val width = min(text.paint.measureText(content), (text.width - text.compoundPaddingLeft - text.compoundPaddingRight).toFloat())
            .coerceAtMost(itemWidth)
        val center = offsetX + text.width / 2f
        val rect = RectF(center - width / 2f, top, center + width / 2f, top + height)
        if (!rect.intersect(0f, 0f, itemWidth, limit)) return null
        return if (rect.width() > 4f * density) rect to height / 2f else null
    }

    fun start() {
        for (b in pieces) for (sh in b.parts) minThickness = min(minThickness, 2f * (min(sh.hx, sh.hy) + sh.r))
        minThickness = minThickness.coerceAtLeast(8f * density)
        minSpeculative = 1.5f * density
        speculative = minSpeculative
        for (i in pieces.indices) for (j in i + 1 until pieces.size) {
            deepest = 0f
            if (collidePair(pieces[i], pieces[j], record = false) && deepest > 0f) {
                allowance[pairKey(pieces[i], pieces[j])] = deepest + 0.5f * density
            }
        }
        running = true
        lastFrameNs = 0L
        Choreographer.getInstance().postFrameCallback(ticker)
    }

    /** Deepest item-into-item overlap during the drop and in the pile as it is now. */
    private fun reportOverlap() {
        if (pieces.isEmpty() || width <= 0 || height <= 0) return
        var settled = 0f
        for (b in pieces) b.pose()
        detectContacts()
        for (k in 0 until contactCount) if (contacts[k].a != null) settled = max(settled, contacts[k].pen)
        HookDiagnostics.event("ShakeToFall", "OVERLAP",
            "peak=%.1fdp at=%.2fs settled=%.1fdp pieces=%d minT=%.0fdp peak[%s] series[%s]".format(peakOverlap / density, peakAt,
                settled / density, pieces.size, minThickness / density, peakInfo, series))
    }

    /** The flight home, if one is running; [finish] stops it. */
    private var homeFlight: ValueAnimator? = null
    private var finished = false

    /** Puts every view back as it was and removes the pile. Runs once, even if the flight home ends later. */
    fun finish() {
        if (finished) return
        finished = true
        homeFlight?.let { it.removeAllListeners(); it.cancel() }
        homeFlight = null
        if (!homing) reportOverlap()
        running = false
        Choreographer.getInstance().removeFrameCallback(ticker)
        pieces.forEach(Piece::reset)
        pieces.clear()
        freed.restore()
        (parent as? ViewGroup)?.removeView(this)
        shaker.afterReturn()
    }

    /** Every piece flies back to where it was laid out, then [done]. */
    fun flyHome(done: () -> Unit) {
        if (homing) return
        reportOverlap()
        homing = true
        grip = null
        val fromX = FloatArray(pieces.size) { pieces[it].x }
        val fromY = FloatArray(pieces.size) { pieces[it].y }
        // The shorter way round: angles folded into -π..π.
        val fromAngle = FloatArray(pieces.size) { pieces[it].angle.let { a -> atan2(sin(a), cos(a)) } }
        val home = ValueAnimator.ofFloat(0f, 1f)
        home.duration = HOME_MS
        home.interpolator = OvershootInterpolator(1.1f)
        home.addUpdateListener { animation ->
            val t = animation.animatedValue as Float
            for ((i, piece) in pieces.withIndex()) {
                piece.x = fromX[i] + (piece.restX - fromX[i]) * t
                piece.y = fromY[i] + (piece.restY - fromY[i]) * t
                piece.angle = fromAngle[i] * (1f - t)
                piece.place()
            }
        }
        home.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) = done()
        })
        homeFlight = home
        home.start()
    }

    /** A touch from the window above, in screen coordinates. */
    fun forward(event: MotionEvent): Boolean {
        val at = IntArray(2).also(::getLocationOnScreen)
        val local = MotionEvent.obtain(event)
        local.setLocation(event.rawX - at[0], event.rawY - at[1])
        try {
            dispatchTouchEvent(local)
        } finally {
            local.recycle()
        }
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (homing) return true
        doubleTap.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val piece = pieces.lastOrNull { it.covers(event.x, event.y) }
                grip = piece?.let {
                    // Moved to the end: it is the first one hit next time.
                    pieces.remove(it)
                    pieces.add(it)
                    val (lx, ly) = it.local(event.x, event.y)
                    Grip(it, lx, ly, event.x, event.y)
                }
            }
            MotionEvent.ACTION_MOVE -> grip?.let {
                it.x = event.x
                it.y = event.y
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> grip = null
        }
        return true
    }

    private fun frame(now: Long) {
        if (!running) return
        val dt = if (lastFrameNs == 0L) 1f / 120f else ((now - lastFrameNs) / 1e9f).coerceIn(0.002f, 0.033f)
        lastFrameNs = now
        // Before the pile is laid out its walls sit at 0 and would shove everything up and left.
        if (!homing && width > 0 && height > 0) {
            // Enough sub-steps that no point moves more than 30 % of the thinnest part per step,
            // so a thrown or falling icon cannot pass through another.
            val travel = pieces.maxOfOrNull { pointSpeed(it) } ?: 0f
            val steps = ceil(travel * dt / (minThickness * 0.3f)).toInt().coerceIn(4, 16)
            frameMax = 0f
            repeat(steps) { step(dt / steps) }
            if (frameMax > 3f * density && series.length < 600) {
                series.append("%.2f:%.0f/%d/v%.0f ".format(elapsed, frameMax / density, steps, pieces.maxOf { hypot(it.vx, it.vy) } / density))
            }
            pieces.forEach(Piece::place)
        }
        Choreographer.getInstance().postFrameCallback(ticker)
    }

    /** The held point springs toward the finger, so a piece let go flies on at the finger's speed. */
    private fun follow(piece: Piece, grip: Grip) {
        val (px, py) = piece.world(grip.lx, grip.ly)
        piece.vx = (grip.x - px) * GRIP_SPRING
        piece.vy = (grip.y - py) * GRIP_SPRING
        val speed = hypot(piece.vx, piece.vy)
        val limit = MAX_GRAB_SPEED * density
        if (speed > limit) {
            piece.vx *= limit / speed
            piece.vy *= limit / speed
        }
        piece.spin *= 0.85f
    }

    private fun step(dt: Float) {
        val toPixels = PX_PER_METER * density
        for (piece in pieces) {
            val g = grip
            if (g != null && g.piece === piece) follow(piece, g)
            else {
                piece.vx += shaker.gravity[0] * toPixels * dt
                piece.vy += shaker.gravity[1] * toPixels * dt
            }
            piece.vx *= LINEAR_DAMPING
            piece.vy *= LINEAR_DAMPING
            piece.spin *= ANGULAR_DAMPING
            piece.pose()
        }

        if (allowance.isNotEmpty()) {
            val shrink = ALLOWANCE_DECAY * density * dt
            val iter = allowance.entries.iterator()
            while (iter.hasNext()) {
                val e = iter.next()
                val left = e.value - shrink
                if (left <= 0f) iter.remove() else e.setValue(left)
            }
        }

        stepDt = dt
        elapsed += dt
        detectContacts()

        // Warm start from last step's impulses: stacks hold their weight from the first
        // iteration instead of sagging every step. A resting load scales with the sub-step,
        // but never scale up: an impact impulse multiplied by a longer step (fewer sub-steps
        // once things slow down) throws the pile apart, which adds sub-steps again.
        val ratio = if (cachedDt > 0f) min(dt / cachedDt, 1f) else 0f
        for (k in 0 until contactCount) prepare(contacts[k])
        // Bounce targets above read every approach speed before any warm impulse lands.
        for (k in 0 until contactCount) warmStart(contacts[k], ratio)
        repeat(SOLVER_ITERATIONS) {
            for (k in 0 until contactCount) solve(contacts[k])
        }
        cache.clear()
        for (k in 0 until contactCount) {
            val c = contacts[k]
            if (c.jn > 0f) cache.put(c.key, c.jn, c.jt)
        }
        cachedDt = dt

        for (b in pieces) {
            b.x += b.vx * dt
            b.y += b.vy * dt
            b.angle += b.spin * dt
        }

        // Position pass on fresh contacts (non-linear Gauss-Seidel): whatever overlap the
        // velocity solve left is pushed out, capped per pass so nothing visibly jumps.
        repeat(POSITION_ITERATIONS) {
            for (b in pieces) b.pose()
            detectContacts()
            val slop = 0.5f * density
            val maxStep = 4f * density
            for (k in 0 until contactCount) {
                val c = contacts[k]
                val a = c.a
                // The finger wins: a held body is pushed far less than what it presses into.
                val invA = a?.let { if (it === held) it.invMass * 0.1f else it.invMass } ?: 0f
                val invB = if (c.b === held) c.b.invMass * 0.1f else c.b.invMass
                val corr = ((c.pen - slop) * 0.5f).coerceIn(0f, maxStep) / (invA + invB)
                if (a != null) { a.x -= c.nx * corr * invA; a.y -= c.ny * corr * invA }
                c.b.x += c.nx * corr * invB
                c.b.y += c.ny * corr * invB
                if (a != null && it == POSITION_ITERATIONS - 1) {
                    frameMax = max(frameMax, c.pen)
                    if (c.pen > peakOverlap) { peakOverlap = c.pen; peakAt = elapsed; peakInfo = describe(c) }
                }
            }
        }
    }

    private fun describe(c: Contact): String {
        val a = c.a ?: return "wall"
        val b = c.b
        fun part(body: Piece, i: Int): String {
            val sh = body.parts.getOrNull(i) ?: return "?"
            return "%s#%d %.0fx%.0f r%.0f".format(body.view.javaClass.simpleName, i,
                2 * (sh.hx + sh.r) / density, 2 * (sh.hy + sh.r) / density, sh.r / density)
        }
        val ia = ((c.key ushr 12) and 0x7F).toInt()
        val ib = ((c.key ushr 6) and 0x3F).toInt()
        return "%s | %s n=(%.2f,%.2f) flip=%d va=%.0f vb=%.0f".format(part(a, ia), part(b, ib), c.nx, c.ny,
            ((c.key ushr 5) and 1L).toInt(), hypot(a.vx, a.vy) / density, hypot(b.vx, b.vy) / density)
    }

    /** Upper bound of how fast any point of [b] moves. */
    private fun pointSpeed(b: Piece) = hypot(b.vx, b.vy) + abs(b.spin) * b.extent

    private fun margin(speed: Float) = (speed * stepDt + minSpeculative).coerceAtMost(minThickness)

    private fun detectContacts() {
        contactCount = 0
        for (i in pieces.indices) {
            val a = pieces[i]
            for (j in i + 1 until pieces.size) broadPhase(a, pieces[j])
            collideWalls(a)
        }
    }

    /** A pair close enough to meet within this step, its speculative margin included, goes to the narrow phase. */
    private fun broadPhase(a: Piece, b: Piece) {
        speculative = margin(pointSpeed(a) + pointSpeed(b))
        val dx = b.x - a.x
        val dy = b.y - a.y
        val reach = a.extent + b.extent + speculative
        if (dx * dx + dy * dy > reach * reach) return
        val key = if (allowance.isEmpty()) 0L else pairKey(a, b)
        val allowed = if (allowance.isEmpty()) null else allowance[key]
        penOffset = allowed ?: 0f
        deepest = 0f
        collidePair(a, b, record = true)
        penOffset = 0f
        // Only what is left is allowed from now on, so a pair that eased apart cannot sink back.
        if (allowed != null && deepest < allowed) {
            if (deepest <= 0f) allowance.remove(key) else allowance[key] = deepest
        }
    }

    private fun pairKey(a: Piece, b: Piece): Long {
        val low = min(a.index, b.index).toLong()
        val high = max(a.index, b.index).toLong()
        return low shl 32 or high
    }

    /** Narrow phase over all part pairs; returns whether anything touches. */
    private fun collidePair(a: Piece, b: Piece, record: Boolean): Boolean {
        var hit = false
        for (i in a.boxes.indices) for (j in b.boxes.indices) {
            if (collideBoxes(a, i, b, j, record)) hit = true
        }
        return hit
    }

    /** Deepest-gap face of p against q's vertices: (separation, edge index). */
    private fun maxSeparation(p: WorldBox, q: WorldBox): Float {
        var best = -Float.MAX_VALUE
        for (i in 0 until 4) {
            val nx = p.n[2 * i]
            val ny = p.n[2 * i + 1]
            val ox = p.v[2 * i]
            val oy = p.v[2 * i + 1]
            var sep = Float.MAX_VALUE
            for (j in 0 until 4) sep = min(sep, nx * (q.v[2 * j] - ox) + ny * (q.v[2 * j + 1] - oy))
            if (sep > best) { best = sep; bestEdge = i }
        }
        return best
    }

    /**
     * SAT between two rounded boxes with reference-face clipping (Box2D style): up to two
     * contact points, so flat faces rest flat instead of balancing on a single corner.
     * Points within [speculative] of touching are kept too: the solver lets the pieces close
     * that gap in one step but no further, so nothing passes through between two steps.
     * Where the cores are apart and their nearest features are two corners, the rounded
     * corners meet along the line between them (see [collideCorners]).
     * Returns whether the parts actually touch; [deepest] collects the raw penetration.
     */
    private fun collideBoxes(a: Piece, ia: Int, b: Piece, ib: Int, record: Boolean): Boolean {
        val wa = a.boxes[ia]
        val wb = b.boxes[ib]
        val radius = wa.r + wb.r
        val reach = radius + penOffset + if (record) speculative else 0f
        val sepA = maxSeparation(wa, wb)
        val edgeA = bestEdge
        if (sepA > reach) return false
        val sepB = maxSeparation(wb, wa)
        val edgeB = bestEdge
        if (sepB > reach) return false
        if (max(sepA, sepB) > 0f && closest(wa, wb) && nearCorner) {
            return collideCorners(a, ia, b, ib, radius, reach, record)
        }

        val flip = sepB > sepA + 0.1f * density
        val ref = if (flip) wb else wa
        val inc = if (flip) wa else wb
        val edge = if (flip) edgeB else edgeA
        val nx = ref.n[2 * edge]
        val ny = ref.n[2 * edge + 1]
        var incEdge = 0
        var minDot = Float.MAX_VALUE
        for (i in 0 until 4) {
            val d = inc.n[2 * i] * nx + inc.n[2 * i + 1] * ny
            if (d < minDot) { minDot = d; incEdge = i }
        }
        val e2 = (edge + 1) % 4
        val v1x = ref.v[2 * edge]; val v1y = ref.v[2 * edge + 1]
        val v2x = ref.v[2 * e2]; val v2y = ref.v[2 * e2 + 1]
        var tx = v2x - v1x
        var ty = v2y - v1y
        val tl = hypot(tx, ty)
        if (tl < 1e-4f) return false
        tx /= tl; ty /= tl
        val i2 = (incEdge + 1) % 4
        clip[0] = inc.v[2 * incEdge]; clip[1] = inc.v[2 * incEdge + 1]
        clip[2] = inc.v[2 * i2]; clip[3] = inc.v[2 * i2 + 1]
        // An incident edge beside the face: the parts meet at a corner if at all.
        if (!clipSegment(-tx, -ty, -(tx * v1x + ty * v1y)) || !clipSegment(tx, ty, tx * v2x + ty * v2y)) {
            return max(sepA, sepB) > 0f && closest(wa, wb) && collideCorners(a, ia, b, ib, radius, reach, record)
        }

        var hit = false
        for (k in 0 until 2) {
            val px = clip[2 * k]
            val py = clip[2 * k + 1]
            val sep = nx * (px - v1x) + ny * (py - v1y)
            if (sep > reach) continue
            if (sep <= radius) {
                hit = true
                deepest = max(deepest, radius - sep)
            }
            if (!record) continue
            // Midway between the two rounded surfaces.
            val m = (ref.r - inc.r - sep) / 2f
            val feature = (a.index.toLong() shl 40) or (b.index.toLong() shl 20) or (ia.toLong() shl 12) or
                (ib.toLong() shl 6) or ((if (flip) 1L else 0L) shl 5) or (edge.toLong() shl 3) or
                (incEdge.toLong() shl 1) or k.toLong()
            addContact(a, b, px + nx * m, py + ny * m, if (flip) -nx else nx, if (flip) -ny else ny,
                radius - sep - penOffset, feature)
        }
        return hit
    }

    /**
     * Nearest points of the two core boxes, which do not overlap: every corner of one against
     * every edge of the other. Sets [nearA], [nearB], their distance [nearGap] and whether the
     * nearest feature on both sides is a corner ([nearCorner]) rather than a corner on a face.
     */
    private fun closest(p: WorldBox, q: WorldBox): Boolean {
        nearGap = Float.MAX_VALUE
        nearCorner = false
        fun scan(from: WorldBox, to: WorldBox, fromIsA: Boolean) {
            for (i in 0 until 4) {
                val px = from.v[2 * i]
                val py = from.v[2 * i + 1]
                for (j in 0 until 4) {
                    val j2 = (j + 1) % 4
                    val ax = to.v[2 * j]; val ay = to.v[2 * j + 1]
                    val ex = to.v[2 * j2] - ax; val ey = to.v[2 * j2 + 1] - ay
                    val len = ex * ex + ey * ey
                    val t = if (len < 1e-6f) 0f else (((px - ax) * ex + (py - ay) * ey) / len).coerceIn(0f, 1f)
                    val cx = ax + ex * t
                    val cy = ay + ey * t
                    val gap = hypot(px - cx, py - cy)
                    if (gap < nearGap) {
                        nearGap = gap
                        nearCorner = t <= CORNER_T || t >= 1f - CORNER_T
                        if (fromIsA) { near[0] = px; near[1] = py; near[2] = cx; near[3] = cy; nearFeature = i * 4 + j }
                        else { near[0] = cx; near[1] = cy; near[2] = px; near[3] = py; nearFeature = 16 + i * 4 + j }
                    }
                }
            }
        }
        scan(p, q, true)
        scan(q, p, false)
        return nearGap > 1e-3f && nearGap < Float.MAX_VALUE
    }

    /** One contact between two rounded corners (or a corner and a face), from [closest]. */
    private fun collideCorners(a: Piece, ia: Int, b: Piece, ib: Int, radius: Float, reach: Float, record: Boolean): Boolean {
        val gap = nearGap
        if (gap > reach) return false
        val nx = (near[2] - near[0]) / gap
        val ny = (near[3] - near[1]) / gap
        val hit = gap <= radius
        if (hit) deepest = max(deepest, radius - gap)
        if (!record) return hit
        val ra = a.boxes[ia].r
        val rb = b.boxes[ib].r
        // Midway between the two rounded surfaces.
        val px = (near[0] + nx * ra + near[2] - nx * rb) / 2f
        val py = (near[1] + ny * ra + near[3] - ny * rb) / 2f
        val feature = (a.index.toLong() shl 40) or (b.index.toLong() shl 20) or CORNER_KEY or (ia.toLong() shl 12) or
            (ib.toLong() shl 6) or nearFeature.toLong()
        addContact(a, b, px, py, nx, ny, radius - gap - penOffset, feature)
        return hit
    }

    /** Keeps the part of the segment in [clip] where n·p <= offset. */
    private fun clipSegment(nx: Float, ny: Float, offset: Float): Boolean {
        val d0 = nx * clip[0] + ny * clip[1] - offset
        val d1 = nx * clip[2] + ny * clip[3] - offset
        if (d0 > 0f && d1 > 0f) return false
        if (d0 > 0f || d1 > 0f) {
            val t = d0 / (d0 - d1)
            val ix = clip[0] + (clip[2] - clip[0]) * t
            val iy = clip[1] + (clip[3] - clip[1]) * t
            if (d0 > 0f) { clip[0] = ix; clip[1] = iy } else { clip[2] = ix; clip[3] = iy }
        }
        return true
    }

    private fun collideWalls(b: Piece) {
        val w = width.toFloat()
        val h = height.toFloat()
        val s = margin(pointSpeed(b))
        for (si in b.boxes.indices) {
            val box = b.boxes[si]
            val r = box.r
            for (i in 0 until 4) {
                val vx = box.v[2 * i]
                val vy = box.v[2 * i + 1]
                // Wall features: body a = WALL_ID, then part, side and corner.
                val feature = (WALL_ID shl 40) or (b.index.toLong() shl 20) or (si.toLong() shl 12) or i.toLong()
                if (vy + r > h - s) addContact(null, b, vx, h, 0f, -1f, vy + r - h, feature)
                if (vy - r < s) addContact(null, b, vx, 0f, 0f, 1f, r - vy, feature or (1L shl 4))
                if (vx + r > w - s) addContact(null, b, w, vy, -1f, 0f, vx + r - w, feature or (2L shl 4))
                if (vx - r < s) addContact(null, b, 0f, vy, 1f, 0f, r - vx, feature or (3L shl 4))
            }
        }
    }

    private fun addContact(a: Piece?, b: Piece, px: Float, py: Float, nx: Float, ny: Float, pen: Float, key: Long) {
        if (contactCount == contacts.size) contacts += Contact()
        val c = contacts[contactCount++]
        c.a = a; c.b = b
        c.px = px; c.py = py
        c.nx = nx; c.ny = ny
        c.pen = pen
        c.key = key
    }

    private fun prepare(c: Contact) {
        val a = c.a
        val b = c.b
        c.rax = if (a != null) c.px - a.x else 0f
        c.ray = if (a != null) c.py - a.y else 0f
        c.rbx = c.px - b.x
        c.rby = c.py - b.y
        c.tx = -c.ny
        c.ty = c.nx
        val invMA = a?.invMass ?: 0f
        val invIA = a?.invInertia ?: 0f
        val raCn = c.rax * c.ny - c.ray * c.nx
        val rbCn = c.rbx * c.ny - c.rby * c.nx
        c.massN = 1f / (invMA + b.invMass + raCn * raCn * invIA + rbCn * rbCn * b.invInertia)
        val raCt = c.rax * c.ty - c.ray * c.tx
        val rbCt = c.rbx * c.ty - c.rby * c.tx
        c.massT = 1f / (invMA + b.invMass + raCt * raCt * invIA + rbCt * rbCt * b.invInertia)
        val vn = relativeX(c) * c.nx + relativeY(c) * c.ny
        if (c.pen < 0f) {
            // Not touching yet: may approach exactly as fast as closes the gap this step.
            c.target = c.pen / stepDt
        } else {
            val impactSpeed = -vn / density
            c.target = if (impactSpeed > 220f) -RESTITUTION * vn else 0f
            if (impactSpeed > 900f) click()
        }
    }

    private fun warmStart(c: Contact, ratio: Float) {
        val slot = if (ratio > 0f) cache.find(c.key) else -1
        if (slot < 0) {
            c.jn = 0f
            c.jt = 0f
            return
        }
        c.jn = cache.normal(slot) * ratio
        c.jt = cache.tangent(slot) * ratio
        push(c, c.nx * c.jn + c.tx * c.jt, c.ny * c.jn + c.ty * c.jt)
    }

    private fun relativeX(c: Contact): Float {
        val a = c.a
        return c.b.vx - c.b.spin * c.rby - ((a?.vx ?: 0f) - (a?.spin ?: 0f) * c.ray)
    }

    private fun relativeY(c: Contact): Float {
        val a = c.a
        return c.b.vy + c.b.spin * c.rbx - ((a?.vy ?: 0f) + (a?.spin ?: 0f) * c.rax)
    }

    /** Sequential impulses with accumulated clamping: resting stacks settle instead of jittering. */
    private fun solve(c: Contact) {
        val vn = relativeX(c) * c.nx + relativeY(c) * c.ny
        val jnOld = c.jn
        c.jn = max(jnOld + c.massN * (c.target - vn), 0f)
        val dn = c.jn - jnOld
        push(c, c.nx * dn, c.ny * dn)

        val vt = relativeX(c) * c.tx + relativeY(c) * c.ty
        val maxF = FRICTION * c.jn
        val jtOld = c.jt
        c.jt = (jtOld - c.massT * vt).coerceIn(-maxF, maxF)
        val dj = c.jt - jtOld
        push(c, c.tx * dj, c.ty * dj)
    }

    /** Impulse ([jx], [jy]) at contact [c]: onto b, and the opposite onto a. */
    private fun push(c: Contact, jx: Float, jy: Float) {
        c.b.kick(jx, jy, c.rbx, c.rby)
        c.a?.kick(-jx, -jy, c.rax, c.ray)
    }

    /** A light tick for hard impacts, at most one per [CLICK_GAP_MS]. */
    private fun click() {
        val now = SystemClock.uptimeMillis()
        if (now - lastClick < CLICK_GAP_MS) return
        lastClick = now
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    private companion object {
        /** ~600 px (dp) to the metre: a 15 cm fall down the screen feels weighty but quick. */
        const val PX_PER_METER = 600f
        const val SOLVER_ITERATIONS = 8
        const val POSITION_ITERATIONS = 3
        /** How fast a pair laid out overlapping is eased apart, in dp per second. */
        const val ALLOWANCE_DECAY = 24f
        const val WALL_ID = 0xFFFFFL
        /** Key bit of a corner contact; part indices stay far below 0x80. */
        const val CORNER_KEY = 1L shl 19
        /** Share of an edge at either end where the nearest point counts as its corner. */
        const val CORNER_T = 0.001f
        const val MAX_GRAB_SPEED = 4500f
        const val GRIP_SPRING = 28f
        const val RESTITUTION = 0.28f
        const val FRICTION = 0.45f
        const val LINEAR_DAMPING = 0.9995f
        const val ANGULAR_DAMPING = 0.997f
        const val HOME_MS = 520L
        const val CLICK_GAP_MS = 70L
        /** Corner k of a box as signs of its two half axes. */
        val CORNER_SIGNS = floatArrayOf(-1f, -1f, 1f, -1f, 1f, 1f, -1f, 1f)
    }
}
