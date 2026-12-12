package zrx.zeroxware.app

/** The most a slider's number can be typed as, whatever the slider's own range ([typed]). */
internal const val TYPED_MAX = 1000

/**
 * What may be typed by hand for a slider of this range: up to [TYPED_MAX] past its ends, but no sign
 * and no zero the slider does not have. The app warns of a number outside the slider and the hooks
 * take it; where something breaks sooner, the setting has a narrower range beside its slider's.
 */
internal fun IntRange.typed(): IntRange = minOf(first, if (first < 0) -TYPED_MAX else if (first == 0) 0 else 1)..maxOf(last, TYPED_MAX)

/** The app's own interface scale, percent; typed bigger, its dialogs would no longer fit the screen. */
internal val UI_SCALES = 85..120
internal val UI_SCALES_TYPED = 50..150
