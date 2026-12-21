package zrx.zeroxware.app

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BlurOn
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.LockClock
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.ui.graphics.vector.ImageVector
import zrx.zeroxware.applaunch.AppLaunchMotion
import zrx.zeroxware.glass.GlassMotion
import zrx.zeroxware.glass.GlassShader
import zrx.zeroxware.glass.GlassStyleHook
import zrx.zeroxware.google.CircleSearch
import zrx.zeroxware.google.FcmWake
import zrx.zeroxware.google.GmsGlobal
import zrx.zeroxware.icons.FluxIcons
import zrx.zeroxware.icons.IconLook
import zrx.zeroxware.icons.LiveIconPack
import zrx.zeroxware.icons.ThemedIcons
import zrx.zeroxware.island.BluetoothIsland
import zrx.zeroxware.island.Island
import zrx.zeroxware.island.IslandIcon
import zrx.zeroxware.island.IslandOffset
import zrx.zeroxware.island.LockIslandHook
import zrx.zeroxware.island.ProgressExclusions
import zrx.zeroxware.island.YandexMapsIsland
import zrx.zeroxware.launcher.GoogleFeed
import zrx.zeroxware.launcher.HomeDeclutter
import zrx.zeroxware.launcher.IconJiggle
import zrx.zeroxware.launcher.ShakeToFall
import zrx.zeroxware.launcher.ShortcutResize
import zrx.zeroxware.notificationcenter.ClearAllButton
import zrx.zeroxware.notificationcenter.SheetLock
import zrx.zeroxware.notificationcenter.CoverSheet
import zrx.zeroxware.notificationcenter.SheetList
import zrx.zeroxware.system.EdgeKeys
import zrx.zeroxware.system.ImeSwitchKey
import zrx.zeroxware.system.SoftRebootSlide
import zrx.zeroxware.systemapps.AboutSpecs
import zrx.zeroxware.systemapps.AospInstaller
import zrx.zeroxware.systemui.SystemNotices
import zrx.zeroxware.tilt.IconParallax
import zrx.zeroxware.tilt.ShadeParallax

/** A UI string in both app languages. */
class Txt(val ru: String, val en: String) {
    override fun toString() = if (AppLanguage.current == AppLanguage.RUSSIAN) ru else en
}

fun t(ru: String, en: String) = if (AppLanguage.current == AppLanguage.RUSSIAN) ru else en

/** Raw Settings.Global values of every catalog key; a missing key reads as its default. */
typealias Values = Map<String, String?>

fun Values.on(key: String, default: Boolean = false) = this[key]?.toIntOrNull()?.let { it != 0 } ?: default
fun Values.int(key: String, default: Int) = this[key]?.toFloatOrNull()?.toInt() ?: default
fun Values.text(key: String, default: String) = this[key]?.takeIf { it.isNotEmpty() && it != "null" } ?: default

/**
 * A process the hooks of a setting live in. Hooks that re-read their setting live need none;
 * the rest show a restart bar, so several changes cost one restart ([RootActions.restart]).
 */
enum class Restart(val title: Txt) {
    LAUNCHER(Txt("Рабочий стол", "Home screen")),
    SYSTEMUI(Txt("SystemUI", "SystemUI"))
}

sealed class Option(
    val key: String,
    val title: Txt,
    /** One short line under the title. */
    val summary: Txt?,
    val restart: Restart?,
    val visible: (Values) -> Boolean,
    /** The long story, behind the info button. */
    val help: Txt? = null
)

class SwitchOption(
    key: String, title: Txt, summary: Txt?, val default: Boolean = false, restart: Restart? = null,
    visible: (Values) -> Boolean = { true }, help: Txt? = null,
    /** A second process that needs the restart too. */
    val restartToo: Restart? = null,
    /** What "on" writes: 1 for the module's own keys, another value for a key of Android's own. */
    val onValue: String = "1"
) : Option(key, title, summary, restart, visible, help) {
    fun value(on: Boolean) = if (on) onValue else "0"
}

/** A slider shows its name and value only; what it does goes to [help], behind the info button. */
class SliderOption(
    key: String, title: Txt, val default: Int, val range: IntRange, val unit: String = "",
    restart: Restart? = null, visible: (Values) -> Boolean = { true }, help: Txt? = null,
    /** What the two ends of the slider do, shown under it where the name does not say. */
    val ends: Pair<Txt, Txt>? = null,
    /** What may be typed by hand, past the slider's ends too (with a warning); the hooks take all of it. */
    val typed: IntRange = range.typed()
) : Option(key, title, null, restart, visible, help)

class Choice(val value: String, val title: Txt)

class ChoiceOption(
    key: String, title: Txt, summary: Txt?, val default: String, val choices: List<Choice>,
    restart: Restart? = null, visible: (Values) -> Boolean = { true }, help: Txt? = null,
    /** A second process that needs the restart too. */
    val restartToo: Restart? = null
) : Option(key, title, summary, restart, visible, help)

class TintOption(
    key: String, title: Txt, restart: Restart? = null, visible: (Values) -> Boolean = { true }
) : Option(key, title, null, restart, visible)

/** A block the screen draws itself: icon packs, the Pop Out editor, predictive back. */
class BlockOption(id: String, title: Txt, visible: (Values) -> Boolean = { true }) : Option(id, title, null, null, visible)

/** A row that leads to settings which live on another page; [focus] is the one of them to show. */
class ShortcutOption(val page: String, val focus: String?, title: Txt, summary: Txt) : Option("shortcut:$page:$focus", title, summary, null, { true })

/** A row that opens a page; a page with a [Page.master] switch can be turned on right from the row. */
class PageOption(val page: Page) : Option("page:${page.id}", page.title, page.summary, null, { true })

/** With a [look] the group is there only while the icon page shows that look ([IconLook]). */
class Group(val title: Txt?, val options: List<Option>, val footer: Txt? = null, val look: String? = null)

class Page(
    val id: String,
    val title: Txt,
    val summary: Txt,
    val groups: List<Group>,
    /** Turns the whole page on; shown as the big switch at its top and on the row that opens it. */
    val master: SwitchOption? = null,
    /** A paragraph at the top of the page. */
    val intro: Txt? = null,
    /** A block pinned under the app bar, in sight while its settings scroll. */
    val header: String? = null,
    /** Each group is a tab of its own instead of a part of one list. */
    val tabs: Boolean = false
)

class Section(val icon: ImageVector, val page: Page)

object Keys {
    const val THEMED_ICONS = "zeroxware_themed_launcher_icons"
    const val GLASS_KEEP_ICONS = "zeroxware_glass_keep_icons"
    const val GLASS_DOCK_DIM = "zeroxware_glass_dock_dim"
    const val GLASS_WIDGETS = "zeroxware_glass_widgets"
    const val GLASS_NOTIFICATIONS = "zeroxware_glass_notifications"
    const val GLASS_NOTIF_SYSTEM = "zeroxware_glass_notif_system"
    const val GLASS_NOTIF_AVATARS = "zeroxware_glass_notif_avatars"
    const val GLASS_NOTIF_MEDIA = "zeroxware_glass_notif_media"
    const val MONET_SCALE = "zeroxware_monet_icon_scale"
    const val ISLAND_PLAYBACK_MODE = "zeroxware_island_playback_mode"
    const val ISLAND_LIKE = "zeroxware_island_spotify_like"
    const val PLAYER_LYRICS = "zeroxware_player_lyrics"
    const val LOCK_CLOCK_ANIME = "zeroxware_lock_clock_anime"
    const val LOCK_CLOCK_SCALE = "zeroxware_lock_clock_scale"
    const val LOCK_CLOCK_OFFSET = "zeroxware_lock_clock_offset"
    const val LOCK_CLOCK_DATE = "zeroxware_lock_clock_date"
    const val LOCK_NOTIFICATIONS_ALWAYS = "zeroxware_lock_notifications_always"
    const val LOCK_NOTIFICATIONS_OVERLAP = "zeroxware_lock_notifications_overlap"
    const val AOSP_VOLUME = "zeroxware_aosp_volume"
    const val AOSP_POWER_MENU = "zeroxware_aosp_power_menu"
    /**
     * Android's own setting for power + volume up (`Settings.Global.KEY_CHORD_POWER_VOLUME_UP`):
     * 0 nothing (vivo's default), 1 mute, 2 the power menu. `KeyGestureController` reads it live.
     */
    const val POWER_VOLUME_UP = "key_chord_power_volume_up"
    const val POWER_VOLUME_UP_MENU = "2"
    /** Stamp of the own About phone banner; 0 or missing keeps vivo's. */
    const val ABOUT_BANNER = "zeroxware_about_banner"

    // Workspace icons are stored as bitmaps in launcher.db; with this flag the launcher
    // re-renders them on its next start. Must run while the launcher is stopped.
    const val MARK_LAUNCHER_ICONS_DIRTY =
        "sed -i 's/name=\"icon_in_db_dirty\" value=\"false\"/name=\"icon_in_db_dirty\" value=\"true\"/' " +
            "/data/user_de/0/com.bbk.launcher2/shared_prefs/com.bbk.launcher2.prefs.xml 2>/dev/null;"
}

object FeatureCatalog {
    /** The page of the icons' looks. */
    const val ICONS = "icons"

    private fun genie(values: Values) = values.on(AppLaunchMotion.SETTING)
    private fun genieTilts(values: Values) = genie(values) && values.int(AppLaunchMotion.SETTING_TILT, AppLaunchMotion.TILT_DEFAULT) > 0
    private fun iconTilt(values: Values) = values.on(IconParallax.SETTING)
    private fun sheet(values: Values) = values.on(CoverSheet.SETTING)
    /**
     * The sheet's own wallpaper choice, list place and clock give way to the lock screen's in its look
     * ([SheetLock]), but not in landscape, where the sheet is always its own: they stay in sight.
     */
    private val sheetOwn = Txt("При включённом «Как экран блокировки» действует только в альбомной ориентации: там лист всегда свой.",
        "With \"Like the lock screen\" on it works in landscape only: the sheet is always its own there.")
    private fun popOut(values: Values) = values.on(EdgeKeys.SETTING_ENABLED)
    private fun highlights(values: Values) = values.on(GlassStyleHook.SETTING_HIGHLIGHTS, true)
    /** The glass is iOS's ([GlassShader]), not vivo's. */
    private fun apple(values: Values) = values.on(GlassShader.SETTING)
    private fun ownHomeGlass(values: Values) = apple(values) && !values.on(GlassStyleHook.SETTING_ICON_SYNC, true)

    private val APPLE_THEMES = listOf(Choice("0", Txt("Прозрачная", "Clear")), Choice("1", Txt("Светлая", "Light")), Choice("2", Txt("Тёмная", "Dark")))

    /** iOS's glass of the shell: a theme, a transparency for each theme and a tint, the system's or the home screen's own. */
    private fun appleLook(themeKey: String, clarityKeys: List<String>, tintKey: String, strengthKey: String, visible: (Values) -> Boolean): Array<Option> = (
        listOf<Option>(ChoiceOption(themeKey, Txt("Тема", "Theme"), null, "0", APPLE_THEMES, visible = visible)) +
            GlassStyleHook.AppleTheme.entries.map { theme ->
                SliderOption(clarityKeys[theme.ordinal], Txt("Прозрачность", "Transparency"), theme.clarity, 0..100, "%",
                    visible = { visible(it) && it.int(themeKey, 0) == theme.ordinal },
                    ends = Txt("Плотное", "Dense") to Txt("Прозрачное", "Clear"))
            } +
            TintOption(tintKey, Txt("Оттенок", "Tint"), visible = visible) +
            SliderOption(strengthKey, Txt("Сила оттенка", "Tint strength"), 40, 0..100, "%",
                visible = { visible(it) && it.int(tintKey, 0) != 0 },
                ends = Txt("Едва заметно", "Faint") to Txt("Насыщенно", "Rich"))
        ).toTypedArray()
    private fun animeClock(values: Values) = values.on(Keys.LOCK_CLOCK_ANIME)

    /** The Flux colour, written by the swatch row ("flux_colors") rather than shown itself. */
    val FLUX_COLOR = ChoiceOption(FluxIcons.SETTING_COLOR, Txt("Цвет", "Colour"), null, "0",
        (0 until FluxIcons.COLOR_COUNT).map { Choice(it.toString(), Txt("$it", "$it")) }, Restart.LAUNCHER, visible = { false })
    /** The Flux shape, written by the row of shapes ("flux_shapes"): six names do not fit a segmented row. */
    val FLUX_SHAPE = ChoiceOption(FluxIcons.SETTING_SHAPE, Txt("Форма", "Shape"), null, FluxIcons.SHAPE_DEFAULT,
        FluxIcons.SHAPES.map { Choice(it, Txt(it, it)) }, Restart.LAUNCHER, visible = { false })

    // ---------------------------------------------------------------- home screen

    private fun glyphSize(visible: (Values) -> Boolean = { true }) =
        SliderOption(Keys.MONET_SCALE, Txt("Размер глифа", "Glyph size"), 100, ThemedIcons.SCALES, "%", Restart.LAUNCHER, typed = ThemedIcons.SCALES_TYPED, visible = visible)

    /** Every look of the icons on one page: the looks themselves, then what the shown one has to set. */
    private val iconsPage = Page(
        ICONS, Txt("Значки", "Icons"), Txt("Системные, стекло, Flux, AOSP", "System, glass, Flux, AOSP"),
        groups = listOf(
            Group(null, listOf(BlockOption("icon_looks", Txt("Вид значков", "Icon look")))),
            Group(null, listOf(BlockOption("vivo_icon_style", Txt("Стиль значков vivo", "vivo icon style"))), look = IconLook.SYSTEM),
            Group(null, listOf(glyphSize()), look = IconLook.THEMED),
            Group(null, listOf(
                BlockOption("glass_art", Txt("Под стеклом", "Under the glass")),
                ChoiceOption(ThemedIcons.SETTING_GLASS_GLYPH, Txt("Глифы", "Glyphs"), null, "0", listOf(
                    Choice("0", Txt("Тематические", "Themed")), Choice("1", Txt("Как во Flux", "Like Flux")), Choice("2", Txt("Как в iOS", "Like iOS"))
                ), Restart.LAUNCHER, visible = IconLook::glassGlyph,
                    help = Txt("Тематические — монохромный слой значка, у многих приложений это контур. Как во Flux — залитые логотипы OxygenOS 16, а где их нет, логотип приложения в тонах белого. " +
                        "Как в iOS — значок приложения целиком, как на прозрачных значках iOS 26: логотип там же и того же размера, в оттенках белого, у многоцветного свой для каждой части. Значки-картинки (игры, фото) — тематическим глифом.",
                        "Themed: the icon's monochrome layer, an outline for many apps. Like Flux: OxygenOS 16's filled logos, and where it has none the app's logo in shades of white. " +
                        "Like iOS: the app's whole icon, as iOS 26's clear icons show it: the logo where and as large as it is, in shades of white, a many-coloured one with a shade for each part. Picture icons (games, photos) take the themed glyph.")),
                glyphSize(IconLook::glassGlyph),
                SwitchOption(ThemedIcons.SETTING_THEMED_GLASS_TONES, Txt("Оттенки глифа", "Glyph shades"), Txt("Прозрачность частей логотипа", "Parts of a logo keep their opacity"),
                    restart = Restart.LAUNCHER, visible = { IconLook.glassGlyph(it) && it.int(ThemedIcons.SETTING_GLASS_GLYPH, 0) == 0 }),
                SwitchOption(ThemedIcons.SETTING_THEMED_GLASS_FOLDERS, Txt("Стекло в папках", "Glass in folders"), Txt("И под маленькими значками", "Under the small icons too"),
                    restart = Restart.LAUNCHER),
                SwitchOption(Keys.GLASS_DOCK_DIM, Txt("Тёмный док", "Darker dock"), Txt("Стекло значков в доке темнее", "Darker glass on dock icons"),
                    restart = Restart.LAUNCHER)
            ), look = IconLook.GLASS),
            Group(null, listOf(
                BlockOption("flux_colors", Txt("Цвет Flux", "Flux colour")),
                FLUX_COLOR,
                BlockOption("flux_shapes", Txt("Форма Flux", "Flux shape")),
                FLUX_SHAPE,
                SliderOption(FluxIcons.SETTING_RADIUS, Txt("Скругление", "Corner radius"), FluxIcons.RADIUS_DEFAULT, FluxIcons.RADII, "", Restart.LAUNCHER, typed = FluxIcons.RADII_TYPED,
                    visible = { it.text(FluxIcons.SETTING_SHAPE, FluxIcons.SHAPE_DEFAULT) == FluxIcons.SHAPE_SQUARE }),
                SliderOption(FluxIcons.SETTING_SIZE, Txt("Размер значков", "Icon size"), FluxIcons.SIZE_DEFAULT, FluxIcons.SIZES, "", Restart.LAUNCHER, typed = FluxIcons.SIZES_TYPED,
                    help = Txt("Шкала OnePlus: 56 — как значки vivo.", "OnePlus's scale: 56 is as large as vivo's icons."))
            ), Txt("Новые цвета обоев применятся, когда вы уйдёте с рабочего стола.", "New wallpaper colours apply once you leave the home screen."), IconLook.FLUX),
            Group(null, listOf(
                BlockOption("aosp_colour", Txt("Цвет AOSP", "AOSP colour")),
                BlockOption("aosp_size", Txt("Размер глифа AOSP", "AOSP glyph size")),
                BlockOption("aosp_invert", Txt("Инверсия AOSP", "Invert AOSP"))
            ), Txt("Значки рисуются один раз: поставили приложение или сменили цвет — нажмите «Обновить». Нужна любая тема, применённая в «Темах» vivo.",
                "Icons are drawn once: after installing an app or changing the colour tap Redraw. Needs any theme applied in vivo's Themes."), IconLook.AOSP),
            Group(null, listOf(
                BlockOption("pack_recolor", Txt("Докрашивать недостающие", "Colour missing icons")),
                BlockOption("pack_background", Txt("Заменять подложки", "Replace backgrounds"))
            ), look = IconLook.PACK),
            // Whatever the icons look like, iOS's glass of the folders, the dock and the widgets is set here too.
            Group(Txt("Стекло значков", "Icon glass"), listOf(
                SwitchOption(GlassStyleHook.SETTING_ICON_SYNC, Txt("Как в системе", "As the system"), Txt("Тема и оттенок из «Стекла»", "Theme and tint from Glass"),
                    default = true, visible = ::apple,
                    help = Txt("Как в iOS, у значков, папок, дока и виджетов одно стекло. Включено — оно такое же, как у шторки; выключено — своя тема, прозрачность и оттенок ниже.",
                        "As on iOS, icons, folders, the dock and widgets share one glass. On, it is the shade's; off, it has its own theme, transparency and tint below.")),
                *appleLook(GlassStyleHook.SETTING_ICON_THEME, GlassStyleHook.SETTING_ICON_CLARITY, GlassStyleHook.SETTING_ICON_TINT,
                    GlassStyleHook.SETTING_ICON_TINT_STRENGTH, ::ownHomeGlass)
            ), Txt("Для стекла iOS: значки, папки, док и виджеты. Меняется сразу.", "For iOS glass: icons, folders, the dock and widgets. Applies live."))
        )
    )

    private val geniePage = Page(
        "genie", Txt("Джин", "Genie"), Txt("Окно вытекает из значка воронкой", "Windows pour out of their icon"),
        master = SwitchOption(AppLaunchMotion.SETTING, Txt("Джин", "Genie"), null),
        intro = Txt("Окно вытекает из значка, как в ColorOS 16, а закрываясь, наклоняется в него карточкой, как в iOS.",
            "The window pours out of its icon as on ColorOS 16 and tilts back into it like a card, as on iOS."),
        groups = listOf(
            Group(null, listOf(
                ChoiceOption(AppLaunchMotion.SETTING_SCOPE, Txt("Для каких значков", "Which icons"), null, "0", listOf(
                    Choice("0", Txt("Док", "Dock")), Choice("1", Txt("Все", "All"))
                ), visible = ::genie),
                ChoiceOption(AppLaunchMotion.SETTING_STYLE, Txt("Полёт в значок", "Flight into the icon"), null,
                    AppLaunchMotion.STYLE_DEFAULT.toString(), listOf(
                        Choice(AppLaunchMotion.STYLE_V1.toString(), Txt("Прежний", "Former")), Choice(AppLaunchMotion.STYLE_V2.toString(), Txt("Мягкий", "Soft"))
                    ), visible = ::genie,
                    help = Txt("Прежний — как в 2.4.0: карточка держит наклон до самого значка, значок проявляется в её середине. Мягкий — карточка мягче летит в значок и ложится в него своим контуром.",
                        "The former is 2.4.0's: the card keeps its tilt down to the icon, which comes in at the card's middle. The soft one flies into the icon more softly and turns into it in its own outline."))
            )),
            Group(Txt("Форма", "Shape"), listOf(
                SliderOption(AppLaunchMotion.SETTING_STRENGTH, Txt("Сила изгиба", "Funnel depth"), AppLaunchMotion.STRENGTH_DEFAULT, AppLaunchMotion.STRENGTHS, "%", visible = ::genie,
                    help = Txt("Насколько дальний край окна обгоняет ближний к значку.", "How far the window's far edge runs ahead of the edge near the icon.")),
                SliderOption(AppLaunchMotion.SETTING_TILT, Txt("Вид закрытия", "Close look"), AppLaunchMotion.TILT_DEFAULT, AppLaunchMotion.TILTS, "%", typed = AppLaunchMotion.TILTS_TYPED, visible = ::genie,
                    help = Txt("0 % — окно втягивается воронкой, как в macOS; 100 % — наклоняется карточкой с прямыми краями, как в iOS.",
                        "0 % draws the window back as a funnel, as on macOS; 100 % tilts it like a card with straight sides, as on iOS."),
                    ends = Txt("Воронка", "Funnel") to Txt("Карточка", "Card")),
                SliderOption(AppLaunchMotion.SETTING_PERSPECTIVE, Txt("Перспектива", "Perspective"), AppLaunchMotion.PERSPECTIVE_DEFAULT, AppLaunchMotion.PERSPECTIVES, "%", visible = ::genieTilts,
                    help = Txt("Насколько содержимое закрывающегося окна сжимается к узкому краю, как у карточки, наклонённой от вас.",
                        "How much a closing window's content bunches up toward its narrow end, like a card tilted away from you.")),
                SliderOption(AppLaunchMotion.SETTING_HOLD, Txt("Наклон у значка", "Tilt at the icon"), AppLaunchMotion.HOLD_DEFAULT, AppLaunchMotion.HOLDS, "%", visible = ::genieTilts,
                    help = Txt("Сколько наклона окно сохраняет у самого значка: 0 % — выпрямляется заранее, 100 % — держит до посадки.",
                        "How much tilt the window keeps right at the icon: 0 % straightens it out early, 100 % keeps it until it lands."))
            )),
            Group(Txt("Жест", "Gesture"), listOf(
                SliderOption(AppLaunchMotion.SETTING_THROW, Txt("Реакция на силу свайпа", "Swipe response"), AppLaunchMotion.THROW_DEFAULT, AppLaunchMotion.THROWS, "%", visible = ::genie,
                    help = Txt("Насколько скорость свайпа уносит окно, закрытое жестом, — открытое и ещё открывающееся: 0 % — всегда с места, 100 % — как у vivo, 200 % — вдвое сильнее.",
                        "How far the swipe's speed carries a window closed by the gesture, an open app and one still opening alike: 0 % always starts from rest, 100 % is vivo's own, 200 % twice as hard."))
            ))
        )
    )

    private val iconTiltPage = Page(
        "icon_tilt", Txt("Значки от наклона", "Icons follow tilt"), Txt("Рабочий стол и док, как в iOS 26", "Home screen and dock, as in iOS 26"),
        master = SwitchOption(IconParallax.SETTING, Txt("Значки от наклона", "Icons follow tilt"), null),
        groups = listOf(Group(null, listOf(
            SliderOption(IconParallax.SETTING_STRENGTH, Txt("Смещение значков", "Icon shift"), 100, 25..300, "%", visible = ::iconTilt),
            SwitchOption(IconParallax.SETTING_DOCK, Txt("Плашка дока", "Dock bar"), Txt("Смещается вместе со значками", "Shifts together with the icons"), visible = ::iconTilt),
            SliderOption(IconParallax.SETTING_DOCK_STRENGTH, Txt("Смещение плашки", "Dock bar shift"), 100, 0..300, "%",
                visible = { iconTilt(it) && it.on(IconParallax.SETTING_DOCK) },
                help = Txt("Доля от смещения значков: меньше 100 % — плашка отстаёт, больше — обгоняет.", "Share of the icons' shift: under 100 % the plate lags behind, over it leads.")),
            SwitchOption(IconParallax.SETTING_SEARCH, Txt("Кнопка «Поиск»", "Search pill"), Txt("Смещается вместе со значками", "Shifts together with the icons"), visible = ::iconTilt)
        )))
    )

    private val desktop = Section(Icons.Rounded.GridView, Page(
        "desktop", Txt("Рабочий стол", "Home screen"), Txt("Значки, анимации, движение, виджеты", "Icons, animations, motion, widgets"),
        groups = listOf(
            Group(Txt("Значки, ярлыки и папки", "Icons, shortcuts & folders"), listOf(
                PageOption(iconsPage),
                SwitchOption(HomeDeclutter.SETTING_SHORTCUT_BADGE, Txt("Ярлыки без значка", "Shortcuts without badge"),
                    Txt("Без значка приложения в углу", "No app icon in the corner"), restart = Restart.LAUNCHER),
                SwitchOption(ShortcutResize.SETTING, Txt("Размер ярлыков", "Shortcut size"),
                    Txt("1×1, 2×1, 1×2 и 2×2, как у приложений", "1×1, 2×1, 1×2 and 2×2, like apps"), restart = Restart.LAUNCHER,
                    help = Txt("Ярлыки на рабочем столе получают кнопку размера, как приложения. Большой ярлык vivo рисует из его картинки так же, как приложение без значков темы. " +
                        "Ярлык, который уже больше 1×1, остаётся большим и с выключенной настройкой.",
                        "Shortcuts on the home screen get the size button apps have. vivo draws a big shortcut from its own picture, the way it draws an app without theme icons. " +
                        "A shortcut already bigger than 1×1 stays big with the setting off.")),
                SwitchOption(HomeDeclutter.SETTING_FOLDER_PLATE, Txt("Папки без подложки", "Folders without plate"),
                    Txt("Мини-значки в углу большой папки", "Small icons in a big folder's corner"))
            )),
            Group(Txt("Открытие приложений", "App launch"), listOf(
                PageOption(geniePage),
                SliderOption(AppLaunchMotion.SETTING_DURATION, Txt("Длительность анимации", "Animation length"), AppLaunchMotion.DURATION_DEFAULT, AppLaunchMotion.DURATIONS, "%", typed = AppLaunchMotion.DURATIONS_TYPED,
                    help = Txt("Открытие и закрытие приложений с рабочего стола, с джином и без; 100 % — как у vivo.", "Opening and closing apps from the home screen, with the genie or without; 100 % is vivo's own."))
            )),
            Group(Txt("Движение", "Motion"), listOf(
                PageOption(iconTiltPage),
                SwitchOption(IconJiggle.SETTING, Txt("Тряска значков", "Jiggling icons"), Txt("При редактировании, как в iOS", "While editing, as on iOS"),
                    help = Txt("Пока рабочий стол редактируется или значок перетаскивается, значки, папки и виджеты покачиваются, каждый в своём ритме.",
                        "While the home screen is being edited or an icon is dragged, icons, folders and widgets rock, each to its own beat.")),
                SliderOption(IconJiggle.SETTING_STRENGTH, Txt("Сила тряски", "Jiggle strength"), IconJiggle.STRENGTH_DEFAULT, IconJiggle.STRENGTHS, "%", visible = { it.on(IconJiggle.SETTING) }),
                SwitchOption(ShakeToFall.SETTING_ENABLED, Txt("Падение значков", "Falling icons"), Txt("Встряхните телефон", "Shake the phone"),
                    help = Txt("Встряхните ещё раз или коснитесь дважды — всё вернётся на место.", "Shake again or double tap to put everything back."))
            )),
            Group(Txt("Виджеты и экран слева", "Widgets & left screen"), listOf(
                SwitchOption(Keys.GLASS_WIDGETS, Txt("Стеклянные виджеты", "Glass widgets"), Txt("Кольцо заряда, дата и стрелки часов", "Battery ring, date and clock hands"), restart = Restart.LAUNCHER),
                SwitchOption(GoogleFeed.SETTING, Txt("Лента Google", "Google feed"), Txt("Discover вместо экрана vivo", "Discover instead of vivo's screen"), restart = Restart.LAUNCHER,
                    help = Txt("Свайп вправо с первого экрана, как на Pixel. Нужно приложение Google, а экран слева должен быть включён в настройках рабочего стола.",
                        "Swipe right from the first page, as on a Pixel. Needs the Google app, and the left screen must be on in the home screen settings."))
            ))
        )
    ))

    // ---------------------------------------------------------------- lock screen

    private val lockClockPage = Page(
        "lock_clock", Txt("Аниме-часы", "Anime clock"), Txt("Пиксельные девочки держат цифры", "Pixel-art girls hold the digits"),
        master = SwitchOption(Keys.LOCK_CLOCK_ANIME, Txt("Аниме-часы", "Anime clock"), null),
        header = "clock_preview",
        groups = listOf(Group(null, listOf(
            SwitchOption(Keys.LOCK_CLOCK_DATE, Txt("Дата над часами", "Date above the clock"), null, visible = ::animeClock),
            SliderOption(Keys.LOCK_CLOCK_SCALE, Txt("Размер", "Size"), 100, 50..160, "%", visible = ::animeClock),
            SliderOption(Keys.LOCK_CLOCK_OFFSET, Txt("Сдвиг по высоте", "Vertical shift"), 0, -120..120, " dp", visible = ::animeClock)
        ), Txt("Часы встают на место часов выбранного стиля OriginOS.", "The clock takes the place of the chosen OriginOS clock style.")))
    )

    private val lockscreen = Section(Icons.Rounded.LockClock, Page(
        "lockscreen", Txt("Экран блокировки", "Lock screen"), Txt("Часы, наклон, уведомления", "Clock, tilt, notifications"),
        groups = listOf(
            Group(Txt("Вид", "Look"), listOf(
                PageOption(lockClockPage),
                SwitchOption(ShadeParallax.SETTING_LOCK, Txt("Экран от наклона", "Screen follows tilt"), Txt("Часы, виджеты, кнопки, уведомления", "Clock, widgets, buttons, notifications"),
                    help = Txt("Работает и в центре уведомлений: там смещаются шапка с часами и список.", "Works in the notification center too: its header with the clock and the list shift there.")),
                SliderOption(ShadeParallax.SETTING_LOCK_STRENGTH, Txt("Смещение экрана", "Screen shift"), 100, 25..300, "%", visible = { it.on(ShadeParallax.SETTING_LOCK) }),
                SwitchOption(LockIslandHook.SETTING, Txt("Замок в островке", "Lock in the island"), Txt("Замок и скан лица вокруг камеры", "Lock and face scan around the camera"),
                    help = Txt("Как на iPhone: пока телефон заблокирован, островок показывает замок, при сканировании лица — кольцо, при неудаче замок покачивается. Значок лица vivo и подсказки над часами скрываются.",
                        "Like the iPhone: while the phone is locked the island shows a lock, a ring while the face is scanned, and the lock shakes when it fails. vivo's face icon and its tips above the clock are hidden."))
            )),
            Group(Txt("Уведомления", "Notifications"), listOf(
                SwitchOption(Keys.LOCK_NOTIFICATIONS_ALWAYS, Txt("Не убирать уведомления", "Keep notifications"), Txt("Остаются и после разблокировки", "They stay after an unlock"),
                    help = Txt("Остальные правила vivo сохраняются: переключатель у приложения, тихие уведомления, фокус-режим и скрытие деталей.",
                        "vivo's other rules stay: the app's own switch, silent notifications, focus mode and hidden details.")),
                SwitchOption(Keys.LOCK_NOTIFICATIONS_OVERLAP, Txt("Список поверх часов", "List over the clock"), Txt("Длинный список не обрезается", "A long list is not cut off"))
            ))
        )
    ))

    // ---------------------------------------------------------------- shade

    private val sheetPage = Page(
        "cover_sheet", Txt("Центр уведомлений iOS", "iOS notification center"), Txt("Стеклянный лист с часами", "A sheet of glass with the clock"),
        master = SwitchOption(CoverSheet.SETTING, Txt("Центр уведомлений iOS", "iOS notification center"), null),
        intro = Txt("Свайп сверху опускает лист с крупными часами и уведомлениями, свайп вверх поднимает его. Только на разблокированном телефоне; пункт управления остаётся как у vivo.",
            "A swipe from the top brings the sheet down with a big clock and the notifications, a swipe up sends it back. Only on an unlocked phone; the control center stays vivo's."),
        groups = listOf(
            Group(Txt("Лист", "Sheet"), listOf(
                SwitchOption(SheetLock.SETTING, Txt("Как экран блокировки", "Like the lock screen"), Txt("Часы, виджеты, фонарик и камера", "Clock, widgets, torch and camera"),
                    visible = ::sheet,
                    help = Txt("Лист выглядит как экран блокировки vivo: те же часы, виджеты, кнопки фонарика и камеры (нажать и подержать) и строка зарядки. " +
                        "Уведомления лежат стопкой, как там: потяните стопку вниз — она сложится в плашку с числом, нажатие на плашку возвращает стопку.",
                        "The sheet looks like vivo's lock screen: the same clock, widgets, torch and camera buttons (press and hold) and charging line. " +
                        "The notifications lie in a stack as there: pull the stack down to fold it into a pill with their count, a tap on the pill brings the stack back.")),
                SwitchOption(CoverSheet.GLASS_ONLY, Txt("Лист без обоев", "Sheet without wallpaper"), Txt("Вместо них стекло", "Glass in its place"), visible = ::sheet, help = sheetOwn),
                SwitchOption(CoverSheet.UNLOCK, Txt("Закрытие как разблокировка", "Closes like an unlock"), Txt("Значки влетают на места", "The icons fly in"),
                    default = true, visible = { sheet(it) && (it.on(SheetLock.SETTING) || !it.on(CoverSheet.GLASS_ONLY)) },
                    help = Txt("На рабочем столе значки влетают в стиле анимации разблокировки из настроек vivo, приложение приближается на место.",
                        "On the home screen the icons fly in the style of vivo's unlock animation setting, an app zooms into place.")),
                SwitchOption(SheetList.BOTTOM, Txt("Уведомления снизу", "Notifications at the bottom"), Txt("Список прижат к низу листа", "The list stands at the bottom"), visible = ::sheet, help = sheetOwn),
                ChoiceOption(CoverSheet.LANDSCAPE, Txt("Часы в альбомной ориентации", "Clock in landscape"), null, CoverSheet.CLOCK_MIDDLE.toString(), listOf(
                    Choice(CoverSheet.CLOCK_MIDDLE.toString(), Txt("Над списком", "Above the list")),
                    Choice(CoverSheet.CLOCK_LEFT.toString(), Txt("Слева", "On the left")),
                    Choice(CoverSheet.CLOCK_RIGHT.toString(), Txt("Справа", "On the right"))
                ), visible = ::sheet,
                    help = Txt("Слева или справа экран делится пополам: в одной половине часы и виджеты экрана блокировки под ними, в другой уведомления. Кнопки очистки там нет. " +
                        "В альбомной ориентации лист всегда свой, и с видом экрана блокировки.",
                        "On the left or on the right the screen is split in two: the clock with the lock screen's widgets under it in one half, the notifications in the other. There is no clear button there. " +
                        "In landscape the sheet is always its own, also with the lock screen look."))
            )),
            Group(Txt("Часы", "Clock"), listOf(
                SwitchOption(CoverSheet.ANIME, Txt("Аниме-часы", "Anime clock"), Txt("Вместо крупных цифр", "Instead of the big digits"), visible = ::sheet, help = sheetOwn),
                SliderOption(CoverSheet.CLOCK_SCALE, Txt("Размер часов", "Clock size"), CoverSheet.CLOCK_SCALE_DEFAULT, CoverSheet.CLOCK_SCALES, "%", typed = CoverSheet.CLOCK_SCALES_TYPED, visible = ::sheet,
                    help = Txt("Крупнее 100 % — список уведомлений опускается под часы. Нажатие на время открывает часы, на дату — календарь. ${sheetOwn.ru}",
                        "Above 100 % the notification list moves down below the clock. Tapping the time opens the clock, the date the calendar. ${sheetOwn.en}"))
            ))
        )
    )

    private val notificationGlassPage = Page(
        "notification_glass", Txt("Стекло в уведомлениях", "Glass in notifications"), Txt("Значки, аватарки, медиапревью", "Icons, avatars, media previews"),
        groups = listOf(
            Group(Txt("На стеклянной подложке", "On a glass plate"), listOf(
                SwitchOption(Keys.GLASS_NOTIFICATIONS, Txt("Значки приложений", "App icons"), Txt("Строка состояния, шторка, блокировка", "Status bar, shade, lock screen"), restart = Restart.SYSTEMUI),
                SwitchOption(Keys.GLASS_NOTIF_SYSTEM, Txt("Значки системы", "System icons"), Txt("Зарядка, USB, загрузки", "Charging, USB, downloads"), restart = Restart.SYSTEMUI)
            )),
            Group(Txt("Монохромные и прозрачные", "Monochrome and see-through"), listOf(
                SwitchOption(Keys.GLASS_NOTIF_AVATARS, Txt("Аватарки", "Avatars"), null, restart = Restart.SYSTEMUI),
                SwitchOption(Keys.GLASS_NOTIF_MEDIA, Txt("Медиапревью", "Media previews"), null, restart = Restart.SYSTEMUI)
            ))
        )
    )

    private val shade = Section(Icons.Rounded.Notifications, Page(
        "shade", Txt("Шторка", "Shade"), Txt("Уведомления и пункт управления", "Notifications and control center"),
        groups = listOf(
            Group(Txt("Центр уведомлений", "Notification center"), listOf(
                PageOption(sheetPage),
                PageOption(notificationGlassPage),
                SwitchOption(ClearAllButton.SETTING, Txt("Скрыть кнопку очистки", "Hide the clear button"), Txt("Крестик под списком", "The cross under the list"))
            )),
            Group(Txt("Пункт управления", "Control center"), listOf(
                SwitchOption(ShadeParallax.SETTING_PANEL, Txt("Плитки от наклона", "Tiles follow tilt"), Txt("Смещаются, как значки стола", "They shift like the home screen icons")),
                SliderOption(ShadeParallax.SETTING_PANEL_STRENGTH, Txt("Смещение плиток", "Tile shift"), 100, 25..300, "%", visible = { it.on(ShadeParallax.SETTING_PANEL) }),
                SwitchOption(ShakeToFall.SETTING_CONTROL_CENTER, Txt("Падение плиток", "Falling tiles"), Txt("Встряхните телефон", "Shake the phone"),
                    help = Txt("Пока плитки лежат, свайпы не закрывают панель: верните их встряхиванием или двойным касанием либо закройте жестом домой от самого края.",
                        "While the tiles lie there swipes keep the panel open: shake or double tap to put them back, or close with a home gesture from the very edge."))
            )),
            Group(Txt("Фон", "Backdrop"), listOf(
                SliderOption(GlassStyleHook.SETTING_SHADE_BLUR, Txt("Размытие шторки", "Shade blur"), 100, 0..200, "%",
                    help = Txt("Фон шторки и пункта управления, поверх общего размытия стекла.", "The shade and control center backdrop, on top of the glass blur.")),
                SwitchOption(GlassStyleHook.SETTING_SHADE_NO_ZOOM, Txt("Не отдалять экран", "No zoom out"), Txt("Экран за шторкой остаётся на месте", "The screen behind stays in place"))
            ))
        )
    ))

    // ---------------------------------------------------------------- glass

    private val glass = Section(Icons.Rounded.BlurOn, Page(
        "glass", Txt("Стекло", "Glass"), Txt("OriginOS или iOS, цвет, материал, блики", "OriginOS or iOS, colour, material, highlights"),
        header = "glass_preview", tabs = true,
        groups = listOf(
            Group(Txt("Вид", "Kind"), listOf(
                ChoiceOption(GlassShader.SETTING, Txt("Стекло", "Glass"), null, "0", listOf(Choice("0", Txt("OriginOS", "OriginOS")), Choice("1", Txt("iOS", "iOS"))),
                    Restart.LAUNCHER, restartToo = Restart.SYSTEMUI,
                    help = Txt("OriginOS — стекло vivo как есть. iOS — линза, кайма и блики iOS 26 в лаунчере и SystemUI, под пальцем стекло прогибается; шторка и рабочий стол — одно стекло с темой ниже. «Преломление» и «Ширина изгиба» меняют обе линзы.",
                        "OriginOS: vivo's glass as it is. iOS: the lens, fringes and highlights of iOS 26 in the launcher and SystemUI, giving under a finger; the shade and the home screen wear one glass with the theme below. Refraction and Bend width change either lens.")),
                SwitchOption(GlassShader.SETTING_ORIGIN_FRINGE, Txt("Хроматические аберрации", "Chromatic aberration"), Txt("Радужная кайма по краю стекла", "A rainbow along the glass's edge"),
                    restart = Restart.LAUNCHER, restartToo = Restart.SYSTEMUI, visible = { !apple(it) },
                    help = Txt("Стекло vivo остаётся прежним, только по всему краю, где оно преломляет фон, идёт цветная кайма: красный изнутри, фиолетовый снаружи. Видна, когда фон за стеклом не слишком размыт.",
                        "vivo's glass stays as it is, with a colour fringe all round the edge where it bends the backdrop: red inside, violet outside. It shows when the backdrop is not too blurred.")),
                *appleLook(GlassStyleHook.SETTING_APPLE_THEME, GlassStyleHook.SETTING_APPLE_CLARITY, GlassStyleHook.SETTING_APPLE_TINT,
                    GlassStyleHook.SETTING_APPLE_TINT_STRENGTH, ::apple),
                SliderOption(GlassStyleHook.SETTING_FRINGE, Txt("Аберрации", "Colour fringes"), 100, 0..300, "%", visible = ::apple,
                    ends = Txt("Нет", "None") to Txt("Радуга", "Rainbow"),
                    help = Txt("Радужная кайма по краю. Видна, когда фон за стеклом не слишком размыт.", "The rainbow at the edge. It shows when the backdrop is not too blurred.")),
                SliderOption(GlassStyleHook.SETTING_BACKDROP_TONE, Txt("Тон по фону", "Tone from the backdrop"), 100, 0..200, "%", visible = ::apple,
                    ends = Txt("Как у vivo", "As vivo") to Txt("Сильнее", "Stronger"),
                    help = Txt("Как в iOS: стекло меню и панелей ближе к серому, над тёмным светлее, над светлым темнее.", "As on iOS: menus and panels move towards a middle grey, lighter over dark and darker over light."))
            ), Txt("Тема, прозрачность и оттенок iOS — для шторки, а пока в «Значках» включено «Как в системе», и для рабочего стола. Меняются сразу.",
                "iOS's theme, transparency and tint are the shade's and, while Icons keeps «As the system» on, the home screen's. They apply live.")),
            Group(Txt("Цвет", "Colour"), listOf(
                TintOption(GlassStyleHook.SETTING_TINT, Txt("Оттенок", "Tint")),
                SliderOption(GlassStyleHook.SETTING_TINT_STRENGTH, Txt("Сила оттенка", "Tint strength"), 40, 0..100, "%",
                    visible = { it.int(GlassStyleHook.SETTING_TINT, 0) != 0 },
                    help = Txt("Оттенок меняет только цвет стекла, яркость остаётся прежней.", "The tint changes only the colour; the glass keeps its brightness.")),
                SliderOption(GlassStyleHook.SETTING_TONE, Txt("Тон", "Tone"), 0, -100..100,
                    ends = Txt("Темнее", "Darker") to Txt("Светлее", "Lighter")),
                SliderOption(GlassStyleHook.SETTING_SATURATION, Txt("Цвета за стеклом", "Colours behind"), 100, 0..200, "%",
                    help = Txt("Насколько цветными выглядят обои и приложения сквозь стекло.", "How colourful the wallpaper and apps look through the glass."))
            ), Txt("Со стеклом iOS шторка и рабочий стол берут цвет из «Вида», остальное стекло — отсюда.",
                "With iOS glass the shade and the home screen take their colour from Kind, the rest of the glass from here.")),
            Group(Txt("Материал", "Material"), listOf(
                SliderOption(GlassStyleHook.SETTING_BLUR, Txt("Размытие", "Blur"), 100, 0..200, "%",
                    help = Txt("Насколько размыто то, что за стеклом. Со стеклом iOS ниже половины не опускается: дальше у vivo за стеклом видна сетка.",
                        "How blurred things behind the glass are. With iOS glass it stops at half: below that vivo shows a grid behind the glass.")),
                SliderOption(GlassStyleHook.SETTING_FROST, Txt("Матовость", "Frost"), 100, 0..300, "%",
                    help = Txt("Плотность стекла: прозрачное, как в iOS 26, или молочное.", "Density: clear like iOS 26, or milky.")),
                SliderOption(GlassStyleHook.SETTING_REFRACTION, Txt("Преломление", "Refraction"), 100, 0..250, "%",
                    help = Txt("Насколько сильно стекло искажает фон у краёв, как линза.", "How strongly the edges bend the backdrop, like a lens.")),
                SliderOption(GlassStyleHook.SETTING_LIQUID, Txt("Ширина изгиба", "Bend width"), 100, 25..250, "%",
                    help = Txt("Как далеко от края идёт изгиб: узкая кромка или «жидкая» капля.", "How far in from the edge the bend reaches: a thin rim or a liquid drop."))
            )),
            Group(Txt("Блики", "Highlights"), listOf(
                SwitchOption(GlassStyleHook.SETTING_HIGHLIGHTS, Txt("Блики", "Highlights"), Txt("Светлая кромка по краю стекла", "The light edge of the glass"), default = true),
                SwitchOption(GlassMotion.SETTING, Txt("Блики от наклона", "Highlights follow tilt"), Txt("Кромка поворачивается, как в iOS 26", "The edge turns, as in iOS 26"), visible = ::highlights),
                SliderOption(GlassStyleHook.SETTING_STROKE_WIDTH, Txt("Толщина", "Thickness"), 100, 50..400, "%", visible = ::highlights),
                SliderOption(GlassStyleHook.SETTING_STROKE_ALPHA, Txt("Яркость", "Brightness"), 100, 0..300, "%", visible = ::highlights)
            )),
            Group(Txt("Где", "Where"), listOf(
                ShortcutOption(ICONS, IconLook.FOCUS + IconLook.GLASS, Txt("Значки", "Icons"), Txt("Рабочий стол", "Home screen")),
                ShortcutOption("desktop", Keys.GLASS_WIDGETS, Txt("Виджеты", "Widgets"), Txt("Рабочий стол", "Home screen")),
                ShortcutOption("notification_glass", null, Txt("Уведомления", "Notifications"), Txt("Шторка", "Shade"))
            ))
        )
    ))

    // ---------------------------------------------------------------- island and player

    private val progressPage = Page(
        "island_progress", Txt("Прогресс из уведомлений", "Notification progress"), Txt("Загрузки и таймеры карточками", "Downloads and timers as cards"),
        master = SwitchOption(Island.SETTING_ANY_PROGRESS, Txt("Прогресс из уведомлений", "Notification progress"), null, restart = Restart.SYSTEMUI),
        groups = listOf(Group(null, listOf(
            BlockOption("progress_exclusions", Txt("Приложения без островка", "Apps kept out of the island"), visible = { it.on(Island.SETTING_ANY_PROGRESS) })
        )))
    )

    private val bluetoothPage = Page(
        "island_bluetooth", Txt("Bluetooth-устройства", "Bluetooth devices"), Txt("Имя и заряд при подключении", "Name and battery on connect"),
        master = SwitchOption(BluetoothIsland.SETTING_ENABLED, Txt("Bluetooth-устройства", "Bluetooth devices"), null),
        groups = listOf(Group(null, listOf(
            BlockOption("bluetooth_devices", Txt("Список устройств", "Device list"), visible = { it.on(BluetoothIsland.SETTING_ENABLED) })
        )))
    )

    private val yandexMapsPage = Page(
        "island_yandex_maps", Txt("Яндекс Карты", "Yandex Maps"), Txt("Навигатор и ведение в островке", "Navigation and guidance in the island"),
        master = SwitchOption(YandexMapsIsland.SETTING_ENABLED, Txt("Яндекс Карты", "Yandex Maps"), null),
        intro = Txt("Показывает подсказки Яндекс Карт и Навигатора в Origin Island, пока приложение свёрнуто: манёвр, расстояние, время в пути, полосы и светофоры. В Яндекс Картах должно быть включено фоновое ведение.",
            "Shows Yandex Maps and Navigator guidance in Origin Island while the app is in the background: maneuver, distance, remaining time, lanes and traffic lights. Background guidance must be enabled in Yandex Maps."),
        groups = listOf(Group(null, listOf(
            ChoiceOption(YandexMapsIsland.SETTING_RIGHT, Txt("В свёрнутом островке", "In collapsed island"), null, YandexMapsIsland.RIGHT_MANEUVER.toString(), listOf(
                Choice(YandexMapsIsland.RIGHT_MANEUVER.toString(), Txt("До манёвра", "To maneuver")),
                Choice(YandexMapsIsland.RIGHT_TIME.toString(), Txt("В пути", "Time left")),
                Choice(YandexMapsIsland.RIGHT_ETA.toString(), Txt("Прибытие", "Arrival"))
            ), visible = { it.on(YandexMapsIsland.SETTING_ENABLED) }),
            SwitchOption(YandexMapsIsland.SETTING_LANES, Txt("Полосы движения", "Lane guidance"), Txt("Ряд полос в раскрытой карточке", "Lane row in the expanded card"),
                default = true, visible = { it.on(YandexMapsIsland.SETTING_ENABLED) }),
            SwitchOption(YandexMapsIsland.SETTING_TRAFFIC_LIGHT, Txt("Светофор", "Traffic light"), Txt("Таймер светофора в раскрытой карточке", "Traffic light timer in the expanded card"),
                default = true, visible = { it.on(YandexMapsIsland.SETTING_ENABLED) })
        )))
    )

    private val island = Section(IslandIcon, Page(
        "island", Txt("Origin Island", "Origin Island"), Txt("Карточки, события, положение", "Cards, events, position"),
        groups = listOf(
            Group(Txt("Карточки", "Cards"), listOf(
                SwitchOption(Island.SETTING_LIVE_UPDATES, Txt("Live Updates", "Live Updates"), Txt("Живые уведомления Android 16", "Android 16 live notifications"), restart = Restart.SYSTEMUI),
                PageOption(progressPage),
                PageOption(bluetoothPage),
                PageOption(yandexMapsPage),
                SwitchOption(Island.SETTING_FLASHLIGHT, Txt("Фонарик", "Flashlight"), Txt("Яркость в раскрытом островке", "Brightness in the expanded island"), restart = Restart.SYSTEMUI)
            )),
            Group(Txt("События", "Events"), listOf(
                ChoiceOption(SystemNotices.SETTING_SCREENSHOT, Txt("Обнаружение скриншота", "Screenshot detection"), null, "0", listOf(
                    Choice("0", Txt("Выкл", "Off")), Choice("1", Txt("Островок", "Island")), Choice("2", Txt("Шторка", "Shade"))
                ), help = Txt("Когда приложение на экране узнаёт о вашем скриншоте (API Android 14): карточка в островке или уведомление. При первом включении подтвердите доступ к SmartShot в Vector.",
                    "When an app on screen learns about your screenshot (Android 14 API): an island card or a notification. Allow SmartShot in Vector on first use.")),
                ChoiceOption(SystemNotices.SETTING_CLIPBOARD, Txt("Копирование", "Copying"), null, "0", listOf(
                    Choice("0", Txt("Выкл", "Off")), Choice("1", Txt("Островок", "Island")), Choice("2", Txt("Android", "Android"))
                ), help = Txt("Островок с началом скопированного текста или окно копирования Android с правкой и «Поделиться». Пароли из менеджеров паролей не показываются.",
                    "An island card with the start of the copied text, or Android's copy preview with edit and share. Passwords from password managers are hidden."))
            )),
            Group(Txt("Положение", "Position"), listOf(
                SliderOption(IslandOffset.SETTING, Txt("Сдвиг по высоте", "Vertical shift"), 0, IslandOffset.MIN_PX..IslandOffset.MAX_PX, " px",
                    ends = Txt("Выше", "Higher") to Txt("Ниже", "Lower"),
                    help = Txt("Вместе с раскрытыми карточками и замком на экране блокировки. В альбомной ориентации островок остаётся на месте.",
                        "Together with expanded cards and the lock screen lock. In landscape the island stays put."))
            ))
        )
    ))

    private val player = Section(Icons.Rounded.MusicNote, Page(
        "player", Txt("Плеер", "Player"), Txt("Режим, лайки, текст песни", "Playback mode, likes, lyrics"),
        groups = listOf(
            Group(Txt("Spotify", "Spotify"), listOf(
                SwitchOption(Keys.ISLAND_PLAYBACK_MODE, Txt("Режим воспроизведения", "Playback mode"), Txt("Вместо значка приложения", "Instead of the app icon"),
                    help = Txt("В островке и плеере пункта управления: по порядку, повтор, повтор трека, перемешивание, умное перемешивание. Нажатие переключает дальше.",
                        "In the island and the control center player: in order, repeat, repeat one, shuffle, smart shuffle. Tap for the next one.")),
                SwitchOption(Keys.ISLAND_LIKE, Txt("Лайки", "Likes"), Txt("Сердце сохраняет в «Любимые треки»", "The heart saves to Liked Songs"))
            )),
            Group(Txt("Полноэкранный плеер", "Full screen player"), listOf(
                SwitchOption(Keys.PLAYER_LYRICS, Txt("Текст песни", "Lyrics"), Txt("Spotify, Tidal и AIMP", "Spotify, Tidal and AIMP"))
            ), Txt("Текст ищется в открытой базе LRCLIB: при смене трека его название, исполнитель, альбом и длительность уходят на lrclib.net. Работает со следующего трека.",
                "Lyrics come from the open LRCLIB database: on each track change its title, artist, album and length are sent to lrclib.net. Starts with the next track."))
        )
    ))

    // ---------------------------------------------------------------- keys and About phone

    private val popOutPage = Page(
        "pop_out", Txt("Прогиб у кнопок", "Pop Out buttons"), Txt("Край экрана прогибается у нажатой", "The edge dents next to a pressed key"),
        master = SwitchOption(EdgeKeys.SETTING_ENABLED, Txt("Прогиб у кнопок", "Pop Out buttons"), null),
        groups = listOf(
            Group(null, listOf(
                SliderOption(EdgeKeys.SETTING_DEPTH, Txt("Глубина", "Depth"), EdgeKeys.DEFAULT_DEPTH.toInt(), EdgeKeys.DEPTHS, " dp", visible = ::popOut),
                BlockOption("pop_out_editor", Txt("Настроить на экране", "Edit on screen"), visible = ::popOut)
            )),
            Group(Txt("Положение от верха экрана", "Position from the top"), listOf(
                SliderOption(EdgeKeys.SPOTS[0].position, Txt("Громкость вверх", "Volume up"), EdgeKeys.SPOTS[0].defaultPx, 0..EdgeKeys.MAX_POSITION_PX, " px", visible = ::popOut),
                SliderOption(EdgeKeys.SPOTS[1].position, Txt("Громкость вниз", "Volume down"), EdgeKeys.SPOTS[1].defaultPx, 0..EdgeKeys.MAX_POSITION_PX, " px", visible = ::popOut),
                SliderOption(EdgeKeys.SPOTS[2].position, Txt("Питание", "Power"), EdgeKeys.SPOTS[2].defaultPx, 0..EdgeKeys.MAX_POSITION_PX, " px", visible = ::popOut)
            ))
        )
    )

    private val circleSearchPage = Page(
        "circle_search", Txt("Circle to Search", "Circle to Search"), Txt("Поиск Google по удержанию полосы жестов", "Google search on a gesture bar hold"),
        master = SwitchOption(CircleSearch.SETTING, Txt("Circle to Search", "Circle to Search"), Txt("Удержание полосы жестов", "Hold the gesture bar")),
        intro = Txt("Удержание середины полосы жестов (0,4 с, до лёгкой вибрации) открывает Circle to Search приложения Google — как на глобальных vivo, и со скрытой полосой тоже. " +
            "Поиск vivo на этом жесте больше не открывается. Нужно приложение Google. В Vector отметьте «Системный фреймворк» и Google. Служба поиска живёт в системном сервере: он берёт модуль, его новую версию и новую отметку только при загрузке телефона.",
            "Holding the middle of the gesture bar (0.4 s, until a light buzz) opens the Google app's Circle to Search, as on global vivo phones, with the bar hidden too. " +
            "vivo's own search no longer opens on this gesture. Needs the Google app. In Vector tick System Framework and Google. The search service lives in the system server, which takes the module, a new version of it and a new tick only when the phone boots."),
        groups = listOf(
            Group(null, listOf(
                SwitchOption(CircleSearch.SETTING_PIXEL, Txt("Google видит Pixel", "Google sees a Pixel"), Txt("Модель Pixel 9 Pro для приложения Google", "A Pixel 9 Pro's make and model for the Google app"),
                    default = true, visible = { it.on(CircleSearch.SETTING) },
                    help = Txt("Google включает Circle to Search на своих серверах не для всех телефонов. С этим переключателем приложение Google (и только оно) видит производителя и модель Pixel 9 Pro. " +
                        "Если удержание вибрирует, а поиск не открывается, остановите Google в настройках приложений и попробуйте снова; иногда помогает очистка его данных.",
                        "Google turns Circle to Search on per phone on its servers. With this switch the Google app (and only it) sees a Pixel 9 Pro's make and model. " +
                        "If the hold buzzes but no search opens, force-stop Google in the app settings and try again; clearing its data sometimes helps."))
            ), Txt("Live-перевод: в Circle to Search нажмите «Перевести», затем кнопку перевода при прокрутке (Scroll and translate) — перевод идёт дальше, пока вы листаете и переключаете приложения. " +
                "Захват экрана и право рисовать перевод поверх приложений даёт сам Android, а модуль показывает Google телефон с Circle to Search и live-переводом; кнопку Google включает своими флагами, поэтому она может появиться не сразу.",
                "Live translation: in Circle to Search tap Translate, then Scroll and translate; it keeps translating as you scroll and switch apps. " +
                "Android itself gives the screen capture and the right to draw the translation over apps, and the module shows Google a phone with Circle to Search and live translation; Google turns the button on with its own flags, so it may take a while to show."))
        )
    )

    private val googleRegionPage = Page(
        "google_region", Txt("Google без ограничений", "Google without limits"), Txt("Quick Share, Fast Pair, Find Hub и другое", "Quick Share, Fast Pair, Find Hub and more"),
        master = SwitchOption(GmsGlobal.SETTING, Txt("Google без ограничений", "Google without limits"), Txt("Сервисы Google как на глобальной прошивке", "Google services as on global firmware")),
        intro = Txt("Китайская прошивка объявляет функцию cn.google.services. Увидев её, сервисы Google Play считают телефон китайским и выключают у себя всё, чего Google не даёт в Китае. " +
            "С переключателем системный сервер прячет эту функцию от сервисов Google (и только от них) и сам перезапускает их при каждом переключении.\n\n" +
            "Что Google включает у себя:\n" +
            "• Quick Share — обмен файлами с телефонами и компьютерами рядом: «Поделиться» → Quick Share и плитка быстрых настроек.\n" +
            "• Fast Pair — окно подключения наушников и часов, когда открываешь их рядом с телефоном.\n" +
            "• Find Hub — сеть поиска устройств: телефон помогает находить потерянные устройства и метки поблизости.\n" +
            "• Передача геопозиции в Google Картах.\n" +
            "• Цифровой ключ автомобиля в Google Кошельке.\n\n" +
            "Что остаётся как было: место по сети по-прежнему определяет vivo, а Play Маркет остаётся в китайском режиме — иначе он может начать ставить системные обновления Google Play на китайскую прошивку.\n\n" +
            "В Vector отметьте «Системный фреймворк»: системный сервер берёт модуль, его новую версию и новую отметку только при загрузке телефона.",
            "The Chinese firmware declares the feature cn.google.services. Seeing it, Google Play services take the phone for a Chinese one and turn off everything Google does not offer in China. " +
            "With this switch the system server hides that feature from Google services (and only from them) and restarts them on every change.\n\n" +
            "What Google turns on:\n" +
            "• Quick Share: sharing files with phones and computers nearby, from Share → Quick Share and a quick settings tile.\n" +
            "• Fast Pair: the pop-up that connects headphones and watches when you open them next to the phone.\n" +
            "• Find Hub: the device finding network, where the phone helps find lost devices and tags nearby.\n" +
            "• Location sharing in Google Maps.\n" +
            "• Digital car keys in Google Wallet.\n\n" +
            "What stays as it was: vivo still finds the location from networks, and the Play Store stays in China mode, or it might start installing Google Play system updates on the Chinese firmware.\n\n" +
            "In Vector tick System Framework: the system server takes the module, a new version of it and a new tick only when the phone boots."),
        groups = emptyList()
    )

    private val controls = Section(Icons.Rounded.TouchApp, Page(
        "controls", Txt("Кнопки и жесты", "Buttons & gestures"), Txt("Жест «назад», Circle to Search, кнопки, панели AOSP", "Back gesture, Circle to Search, keys, AOSP panels"),
        groups = listOf(
            Group(Txt("Жесты", "Gestures"), listOf(
                BlockOption("predictive_back", Txt("Предиктивный жест «назад»", "Predictive back gesture")),
                PageOption(circleSearchPage)
            )),
            Group(Txt("Боковые кнопки", "Side keys"), listOf(
                PageOption(popOutPage),
                SwitchOption(EdgeKeys.SETTING_POWER_ASSISTANT, Txt("Gemini на кнопке питания", "Gemini on power hold"), Txt("Удержание 0,5 с вместо меню питания", "0.5 s hold instead of the power menu"),
                    help = Txt("Меню питания тогда открывает сочетание питания и громкости вверх, если оно включено ниже.", "The power menu is then on power + volume up, if that is on below.")),
                SwitchOption(Keys.POWER_VOLUME_UP, Txt("Питание + громкость вверх", "Power + volume up"), Txt("Открывает меню питания, как на Pixel", "Opens the power menu, as on a Pixel"),
                    onValue = Keys.POWER_VOLUME_UP_MENU,
                    help = Txt("Нажмите питание и громкость вверх вместе — откроется меню питания. Это настройка самого Android, у vivo она выключена: модуль для неё не нужен, действует сразу и без перезагрузки.",
                        "Press power and volume up together to open the power menu. It is Android's own setting, off on vivo: it needs no module and works at once, without a reboot.")),
                SwitchOption(SoftRebootSlide.SETTING, Txt("Мягкая перезагрузка", "Soft restart"), Txt("Ползунок в меню питания", "A slider in the power menu"), default = true,
                    help = Txt("В меню питания vivo над «Выключением» появляется «Проведите для мягкой перезагрузки». Перезапускается только Android (system_server и zygote), ядро и root остаются, это быстрее полной перезагрузки. Ползунок занимает место «Обновить и выключить», которое vivo показывает при скачанном обновлении. Если включено подтверждение выключения паролем, на заблокированном телефоне сначала нужно разблокировать его. Действует со следующего открытия меню.",
                        "vivo's power menu gets \"Swipe to soft restart\" above Power off. Only Android restarts (system_server and zygote): the kernel and root stay, and it is quicker than a full restart. The slider takes the place of \"Update and power off\", which vivo shows when an update is downloaded. With the password required to power off, a locked phone asks to unlock first. Works from the next time the menu opens."))
            )),
            Group(Txt("Панели AOSP", "AOSP panels"), listOf(
                SwitchOption(Keys.AOSP_VOLUME, Txt("Панель громкости", "Volume panel"), Txt("Штатная панель Android", "Android's own panel"), restart = Restart.SYSTEMUI),
                SwitchOption(Keys.AOSP_POWER_MENU, Txt("Меню питания", "Power menu"), Txt("Штатное меню Android", "Android's own menu"), restart = Restart.SYSTEMUI)
            ), Txt("Если SystemUI дважды подряд упадёт с панелью AOSP, модуль сам вернёт панель vivo.", "If SystemUI crashes twice in a row with an AOSP panel, the module restores vivo's."))
        )
    ))

    private val specsPage = Page(
        "about_specs", Txt("Характеристики", "Specs"), Txt("Свой текст в строках экрана", "Your own text in the screen's rows"),
        intro = Txt("Меняется только текст на экране «О телефоне». Пустое поле — значение системы. «Применить» перезапускает Настройки.",
            "Only the text on the About phone screen changes. An empty field keeps the system value. Apply restarts Settings."),
        groups = listOf(Group(null, listOf(BlockOption("about_specs", Txt("Характеристики", "Specs")))))
    )

    private val aboutPage = Page(
        "settings", Txt("Экран «О телефоне»", "About phone screen"), Txt("Баннер и характеристики", "Banner and specs"),
        groups = listOf(
            Group(Txt("Баннер", "Banner"), listOf(BlockOption("about_banner", Txt("Своя картинка или GIF", "Your own picture or GIF"))),
                Txt("Обрезается по центру, GIF и анимированный WebP играют по кругу. При первом включении подтвердите доступ к «Настройкам» в Vector.",
                    "Centre-cropped; GIFs and animated WebP loop. On first use, allow Settings in Vector.")),
            Group(null, listOf(PageOption(specsPage)))
        )
    )

    // ---------------------------------------------------------------- system

    /** What is neither a look nor a key: Google services, the keyboard, installs, About phone. */
    private val system = Section(Icons.Rounded.PhoneAndroid, Page(
        "system", Txt("Система", "System"), Txt("Google, клавиатура, установщик, «О\u00A0телефоне»", "Google, keyboard, installer, About\u00A0phone"),
        groups = listOf(
            Group(Txt("Google", "Google"), listOf(
                PageOption(googleRegionPage),
                SwitchOption(FcmWake.SETTING, Txt("Уведомления закрытых приложений", "Notifications of closed apps"), Txt("Пуш Google запускает приложение, как на глобалке", "A Google push starts the app, as on global firmware"),
                    help = Txt("vivo не даёт закрытому приложению без «Автозапуска» в i Manager запуститься по пушу. Сообщение Google (FCM) для него выбрасывается, и уведомление не придёт, пока не откроешь приложение сам. " +
                        "С переключателем пуш от сервисов Google запускает любое закрытое приложение, как vivo делает сам на тайваньской прошивке. Остальные запреты автозапуска vivo остаются. " +
                        "В Vector отметьте «Системный фреймворк»: системный сервер берёт модуль, его новую версию и новую отметку только при загрузке телефона.",
                        "vivo does not let a closed app without Autostart in i Manager start for a push. Google's message (FCM) for it is thrown away, and no notification comes until you open the app yourself. " +
                        "With this switch a push from Google services starts any closed app, as vivo itself does on its Taiwan firmware. vivo's other autostart limits stay. " +
                        "In Vector tick System Framework: the system server takes the module, a new version of it and a new tick only when the phone boots."))
            )),
            Group(Txt("Клавиатура", "Keyboard"), listOf(
                SwitchOption(ImeSwitchKey.SETTING, Txt("Глобус меняет язык", "Globe switches language"), Txt("Без списка клавиатур vivo", "Without vivo's keyboard list"),
                    help = Txt("Касание значка клавиатуры под клавиатурой, в полосе жестов, переключает на следующий язык этой клавиатуры; удержание открывает список vivo, чтобы сменить клавиатуру. У клавиатуры с одним языком список открывает и касание. " +
                        "Кнопка — часть самой клавиатуры, поэтому клавиатура должна быть в scope ZeroXWare: отметьте её в Vector → Модули → ZeroXWare (и каждую новую тоже), после этого она перезапустится сама.",
                        "Tapping the keyboard button under the keyboard, in the gesture strip, switches to the keyboard's next language; holding it opens vivo's list to change the keyboard. For a keyboard with one language a tap opens the list too. " +
                        "The button is part of the keyboard itself, so the keyboard must be in ZeroXWare's scope: tick it in Vector → Modules → ZeroXWare (each new one too); it then restarts by itself.")),
                SwitchOption(ImeSwitchKey.SETTING_SWAP, Txt("Глобус справа", "Globe on the right"), Txt("«Свернуть клавиатуру» — слева", "Hide keyboard on the left"),
                    help = Txt("Меняет местами две кнопки под клавиатурой: у vivo глобус слева, а «свернуть» справа. Действует сразу, и в уже открытой клавиатуре. " +
                        "Кнопки — часть самой клавиатуры, поэтому, как и для «Глобус меняет язык», клавиатура должна быть отмечена в Vector → Модули → ZeroXWare.",
                        "Swaps the two buttons under the keyboard: vivo has the globe on the left and hide on the right. Takes effect at once, in an open keyboard too. " +
                        "The buttons are part of the keyboard itself, so, as for \"Globe switches language\", the keyboard must be ticked in Vector → Modules → ZeroXWare."))
            )),
            Group(Txt("Установка приложений", "App installs"), listOf(
                SwitchOption(AospInstaller.SETTING, Txt("Установщик AOSP", "AOSP installer"), Txt("Без проверки приложений vivo", "Without vivo's app check"),
                    help = Txt("Установка APK идёт через экраны Android, как у Google Play: без внешнего источника vivo, облачной регистрации и проверки на вирусы, SuperGuard и списка запрета vivo. " +
                        "Android сам спросит разрешение «Установка неизвестных приложений» у того, кто ставит. Удаление остаётся как у vivo. При включении подтвердите в Vector доступ к установщику.",
                        "APKs install through Android's own screens, as Google Play's do: no vivo external-source prompt, cloud registration and virus check, SuperGuard or vivo's blocklist. " +
                        "Android itself asks the installing app for \"Install unknown apps\". Uninstalling stays vivo's. When turning this on, allow the installer in Vector."))
            )),
            Group(null, listOf(PageOption(aboutPage)))
        )
    ))

    /** The home screen's two lists: what the phone looks like, and what it does. */
    val home: List<List<Section>> = listOf(listOf(desktop, lockscreen, shade, glass), listOf(island, player, controls, system))

    /** One setting with the pages it sits behind, outermost first, and the group it is in (none: the page's own switch). */
    class Found(val option: Option, val pages: List<Page>, val group: Group?) {
        val page get() = pages.last()
    }

    /** Every setting of every page; a page's own switch counts as a setting of that page. */
    val all: List<Found> = home.flatten().flatMap { flatten(it.page, emptyList()) }

    private fun flatten(page: Page, above: List<Page>): List<Found> {
        val path = above + page
        return listOfNotNull(page.master).map { Found(it, path, null) } + page.groups.flatMap { group ->
            group.options.flatMap {
                when (it) {
                    is PageOption -> flatten(it.page, path)
                    // Listed where they live.
                    is ShortcutOption -> emptyList()
                    else -> listOf(Found(it, path, group))
                }
            }
        }
    }

    private val pages: Map<String, Page> = all.flatMap { it.pages }.associateBy { it.id }

    fun page(id: String): Page? = pages[id]

    val keys: List<String> = all.map { it.option }.filter { it !is BlockOption }.map { it.key } +
        LiveIconPack.SETTING_PACK + FluxIcons.SETTING + ThemedIcons.SETTING_THEMED_GLASS + Keys.THEMED_ICONS + Keys.GLASS_KEEP_ICONS + Keys.ABOUT_BANNER + AboutSpecs.rows.map { it.key } +
        ProgressExclusions.SETTING + BluetoothIsland.SETTING_EXCLUDED + BluetoothIsland.SETTING_SEEN

    /** Settings of one look of the icons. */
    val lookOptions: Set<Option> = all.filter { it.group?.look != null }.map { it.option }.toSet()

    /** Switches that count as features on the home screen: not the ones inside a feature, nor those on to begin with. */
    val features: List<SwitchOption> = all.filter { it.group?.look == null && (it.page.master == null || it.option === it.page.master) }
        .mapNotNull { it.option as? SwitchOption }.filter { !it.default }
}
