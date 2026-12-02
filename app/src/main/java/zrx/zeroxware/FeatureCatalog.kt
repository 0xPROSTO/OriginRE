package zrx.zeroxware

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Android
import androidx.compose.material.icons.rounded.BlurOn
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.LockClock
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.SmartButton
import androidx.compose.material.icons.rounded.ToggleOn
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.ui.graphics.vector.ImageVector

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
 * the rest show a restart bar, so several changes cost one restart.
 */
enum class Restart(val title: Txt, val command: String) {
    LAUNCHER(Txt("Рабочий стол", "Home screen"),
        "am force-stop com.bbk.launcher2; ${Keys.MARK_LAUNCHER_ICONS_DIRTY} am start -a android.intent.action.MAIN -c android.intent.category.HOME >/dev/null"),
    SYSTEMUI(Txt("SystemUI", "SystemUI"),
        "am force-stop com.vivo.systemuiplugin; killall com.android.systemui 2>/dev/null || true")
}

sealed class Option(
    val key: String,
    val title: Txt,
    val summary: Txt?,
    val restart: Restart?,
    val visible: (Values) -> Boolean
)

class SwitchOption(
    key: String, title: Txt, summary: Txt?, val default: Boolean = false, restart: Restart? = null,
    visible: (Values) -> Boolean = { true },
    /** Extra root commands for a new value, run before the restart. */
    val extra: ((Boolean) -> String)? = null,
    /** A second process that needs the restart too. */
    val restartToo: Restart? = null
) : Option(key, title, summary, restart, visible)

class SliderOption(
    key: String, title: Txt, val default: Int, val range: IntRange, val unit: String = "",
    restart: Restart? = null, visible: (Values) -> Boolean = { true },
    summary: Txt? = null,
    /** What the two ends of the slider do, shown under it. */
    val ends: Pair<Txt, Txt>? = null,
    /** What may be typed by hand, past the slider's ends too (with a warning); the hooks take all of it. */
    val typed: IntRange = range.typed()
) : Option(key, title, summary, restart, visible)

class Choice(val value: String, val title: Txt)

class ChoiceOption(
    key: String, title: Txt, summary: Txt?, val default: String, val choices: List<Choice>,
    restart: Restart? = null, visible: (Values) -> Boolean = { true }
) : Option(key, title, summary, restart, visible)

class TintOption(
    key: String, title: Txt, restart: Restart? = null, visible: (Values) -> Boolean = { true }
) : Option(key, title, null, restart, visible)

/** A block the screen draws itself: icon packs, the Pop Out editor, predictive back, clock preview. */
class BlockOption(id: String, visible: (Values) -> Boolean = { true }) : Option(id, Txt("", ""), null, null, visible)

class Group(val title: Txt?, val options: List<Option>, val footer: Txt? = null)

class Category(
    val id: String,
    val title: Txt,
    val summary: Txt,
    val icon: ImageVector,
    /** Packages whose hooks the page configures. */
    val apps: List<String>,
    val groups: List<Group>
) {
    val options get() = groups.flatMap { it.options }
    /** Switches that count as "features" on the overview. */
    val features get() = options.filterIsInstance<SwitchOption>()
}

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
    /** Stamp of the own About phone banner; 0 or missing keeps vivo's. */
    const val ABOUT_BANNER = "zeroxware_about_banner"

    // Workspace icons are stored as bitmaps in launcher.db; with this flag the launcher
    // re-renders them on its next start. Must run while the launcher is stopped.
    const val MARK_LAUNCHER_ICONS_DIRTY =
        "sed -i 's/name=\"icon_in_db_dirty\" value=\"false\"/name=\"icon_in_db_dirty\" value=\"true\"/' " +
            "/data/user_de/0/com.bbk.launcher2/shared_prefs/com.bbk.launcher2.prefs.xml 2>/dev/null;"
}

object FeatureCatalog {
    private const val LAUNCHER = "com.bbk.launcher2"
    private const val SYSTEM_UI = "com.android.systemui"
    private const val PLUGIN = "com.vivo.systemuiplugin"

    private fun glassIcons(values: Values) = values.on(ThemedIcons.SETTING_THEMED_GLASS)
    private fun apple(values: Values) = values.on(GlassShader.SETTING)
    private fun flux(values: Values) = values.on(FluxIcons.SETTING)

    /** The Flux colour, written by the swatch row ("flux_colors") rather than shown itself. */
    val FLUX_COLOR = ChoiceOption(FluxIcons.SETTING_COLOR, Txt("Цвет", "Colour"), null, "0",
        (0 until FluxIcons.COLOR_COUNT).map { Choice(it.toString(), Txt("$it", "$it")) }, Restart.LAUNCHER, visible = { false })
    /** The Flux shape, written by the row of shapes ("flux_shapes"): six names do not fit a segmented row. */
    val FLUX_SHAPE = ChoiceOption(FluxIcons.SETTING_SHAPE, Txt("Форма", "Shape"), null, FluxIcons.SHAPE_DEFAULT,
        FluxIcons.SHAPES.map { Choice(it, Txt(it, it)) }, Restart.LAUNCHER, visible = { false })

    val categories: List<Category> = listOf(
        Category(
            "glass", Txt("Стекло", "Glass"), Txt("Тон, оттенок и блики стекла vivo, стекло на виджетах и в уведомлениях", "Tone, tint and highlights of vivo glass, glass on widgets and notifications"),
            Icons.Rounded.BlurOn, listOf(LAUNCHER, SYSTEM_UI), listOf(
                Group(Txt("Цвет", "Colour"), listOf(
                    BlockOption("glass_preview"),
                    SliderOption(GlassStyleHook.SETTING_TONE, Txt("Тон", "Tone"), 0, -100..100,
                        summary = Txt("Делает стекло темнее или светлее", "Makes the glass darker or lighter"),
                        ends = Txt("Темнее", "Darker") to Txt("Светлее", "Lighter")),
                    TintOption(GlassStyleHook.SETTING_TINT, Txt("Оттенок", "Tint")),
                    SliderOption(GlassStyleHook.SETTING_TINT_STRENGTH, Txt("Сила оттенка", "Tint strength"), 40, 0..100, "%",
                        visible = { it.int(GlassStyleHook.SETTING_TINT, 0) != 0 },
                        summary = Txt("Оттенок меняет только цвет стекла, яркость остаётся прежней", "The tint changes only the colour; the glass keeps its brightness"),
                        ends = Txt("Едва заметно", "Faint") to Txt("Насыщенно", "Rich")),
                    SliderOption(GlassStyleHook.SETTING_SATURATION, Txt("Яркость цветов за стеклом", "Colours behind the glass"), 100, 0..200, "%",
                        summary = Txt("Насколько цветными выглядят обои и приложения сквозь стекло", "How colourful the wallpaper and apps look through the glass"),
                        ends = Txt("Серые", "Grey") to Txt("Сочные", "Vivid"))
                ), Txt("Меняется сразу, без перезапуска: значки, папки, док, виджеты и панели SystemUI; с «Как у Apple» рабочий стол и шторка берут цвет из его настроек. Нажмите на значение, чтобы ввести его, удерживайте — чтобы вернуть как у vivo.",
                    "Applies live to icons, folders, dock, widgets and SystemUI panels; with Like Apple the home screen and the shade take their colour from its settings. Tap a value to type it, hold it to reset to vivo's.")),
                Group(Txt("Блики", "Highlights"), listOf(
                    SwitchOption(GlassStyleHook.SETTING_HIGHLIGHTS, Txt("Блики", "Highlights"), Txt("Светлая кромка по краю стекла и свечение по времени суток", "The light edge of the glass and the time-of-day glow"), default = true),
                    SwitchOption(GlassMotion.SETTING, Txt("Блики от наклона", "Highlights follow tilt"), Txt("Кромка поворачивается, когда наклоняешь телефон, как в iOS 26. В энергосбережении стоит на месте", "The light edge turns as you tilt the phone, as in iOS 26. Still in battery saver"),
                        visible = { it.on(GlassStyleHook.SETTING_HIGHLIGHTS, true) }),
                    SliderOption(GlassStyleHook.SETTING_STROKE_WIDTH, Txt("Толщина", "Thickness"), 100, 50..400, "%",
                        visible = { it.on(GlassStyleHook.SETTING_HIGHLIGHTS, true) },
                        summary = Txt("Ширина светлой кромки. Если блик плохо видно, сделайте толще", "Width of the light edge. Make it thicker if the highlight is hard to see"),
                        ends = Txt("Тоньше", "Thinner") to Txt("Толще", "Thicker")),
                    SliderOption(GlassStyleHook.SETTING_STROKE_ALPHA, Txt("Яркость", "Brightness"), 100, 0..300, "%",
                        visible = { it.on(GlassStyleHook.SETTING_HIGHLIGHTS, true) },
                        summary = Txt("Насколько ярко светится кромка", "How bright the light edge is"),
                        ends = Txt("Тусклее", "Dimmer") to Txt("Ярче", "Brighter"))
                )),
                Group(Txt("Как у Apple", "Like Apple"), listOf(
                    SwitchOption(GlassShader.SETTING, Txt("Как у Apple", "Like Apple"),
                        Txt("Линза, кайма и блики как в iOS 26, в лаунчере и SystemUI; под пальцем стекло прогибается. Рабочий стол и шторка — одно стекло", "Lens, fringes and highlights as in iOS 26, in the launcher and SystemUI; the glass gives under a finger. The home screen and the shade wear one glass"),
                        restart = Restart.LAUNCHER, restartToo = Restart.SYSTEMUI),
                    ChoiceOption(GlassStyleHook.SETTING_APPLE_THEME, Txt("Тема", "Theme"), null, "0", listOf(
                        Choice("0", Txt("Прозрачная", "Clear")), Choice("1", Txt("Светлая", "Light")), Choice("2", Txt("Тёмная", "Dark"))
                    ), visible = ::apple),
                    *GlassStyleHook.AppleTheme.entries.map { theme ->
                        SliderOption(GlassStyleHook.SETTING_APPLE_CLARITY[theme.ordinal], Txt("Прозрачность", "Transparency"), theme.clarity, 0..100, "%",
                            visible = { apple(it) && it.int(GlassStyleHook.SETTING_APPLE_THEME, 0) == theme.ordinal },
                            ends = Txt("Плотное", "Dense") to Txt("Прозрачное", "Clear"))
                    }.toTypedArray(),
                    TintOption(GlassStyleHook.SETTING_APPLE_TINT, Txt("Оттенок", "Tint"), visible = ::apple),
                    SliderOption(GlassStyleHook.SETTING_APPLE_TINT_STRENGTH, Txt("Сила оттенка", "Tint strength"), 40, 0..100, "%",
                        visible = { apple(it) && it.int(GlassStyleHook.SETTING_APPLE_TINT, 0) != 0 },
                        ends = Txt("Едва заметно", "Faint") to Txt("Насыщенно", "Rich")),
                    TintOption(GlassStyleHook.SETTING_ICON_TINT, Txt("Оттенок значков", "Icon tint"), visible = ::apple),
                    SliderOption(GlassStyleHook.SETTING_ICON_TINT_STRENGTH, Txt("Сила оттенка значков", "Icon tint strength"), 40, 0..100, "%",
                        visible = { apple(it) && it.int(GlassStyleHook.SETTING_ICON_TINT, 0) != 0 },
                        ends = Txt("Едва заметно", "Faint") to Txt("Насыщенно", "Rich")),
                    SliderOption(GlassStyleHook.SETTING_FRINGE, Txt("Аберрации", "Colour fringes"), 100, 0..300, "%",
                        visible = ::apple,
                        summary = Txt("Радужная кайма по краю. Видна, когда фон за стеклом не слишком размыт", "The rainbow at the edge. It shows when the backdrop is not too blurred"),
                        ends = Txt("Нет", "None") to Txt("Радуга", "Rainbow")),
                    SliderOption(GlassStyleHook.SETTING_BACKDROP_TONE, Txt("Тон по фону", "Tone from the backdrop"), 100, 0..200, "%",
                        visible = ::apple,
                        summary = Txt("Как в iOS: стекло меню и панелей ближе к серому, над тёмным светлее, над светлым темнее", "As on iOS: menus and panels move towards a middle grey, lighter over dark and darker over light"),
                        ends = Txt("Как у vivo", "As vivo") to Txt("Сильнее", "Stronger"))
                ), Txt("Тема, прозрачность и оттенок — для рабочего стола и шторки, оттенок значков — только для рабочего стола; меняются сразу.",
                    "Theme, transparency and tint apply to the home screen and the shade, the icon tint to the home screen alone; they apply live.")),
                Group(Txt("Стекло", "Glass"), listOf(
                    SliderOption(GlassStyleHook.SETTING_BLUR, Txt("Размытие", "Blur"), 100, 0..200, "%",
                        summary = Txt("Насколько размыто то, что за стеклом. С включённым «Как у Apple» ниже половины не опускается: дальше у vivo за стеклом видна сетка", "How blurred things behind the glass are. With «Like Apple» on it stops at half: below that vivo shows a grid behind the glass"),
                        ends = Txt("Чётко", "Sharp") to Txt("Сильно размыто", "Very blurred")),
                    SliderOption(GlassStyleHook.SETTING_FROST, Txt("Матовость", "Frost"), 100, 0..300, "%",
                        summary = Txt("Плотность стекла: прозрачное, как в iOS 26, или молочное", "Density: clear like iOS 26, or milky"),
                        ends = Txt("Прозрачное", "Clear") to Txt("Молочное", "Milky")),
                    SliderOption(GlassStyleHook.SETTING_REFRACTION, Txt("Преломление", "Refraction"), 100, 0..250, "%",
                        summary = Txt("Насколько сильно стекло искажает фон у краёв, как линза", "How strongly the edges bend the backdrop, like a lens"),
                        ends = Txt("Плоское", "Flat") to Txt("Линза", "Lens")),
                    SliderOption(GlassStyleHook.SETTING_LIQUID, Txt("Ширина изгиба", "Bend width"), 100, 25..250, "%",
                        summary = Txt("Как далеко от края идёт изгиб: узкая кромка или «жидкая» капля", "How far in from the edge the bend reaches: a thin rim or a liquid drop"),
                        ends = Txt("У самого края", "Rim only") to Txt("Капля", "Drop")),
                    SliderOption(GlassStyleHook.SETTING_SHADE_BLUR, Txt("Размытие шторки", "Shade blur"), 100, 0..200, "%",
                        summary = Txt("Фон шторки и пункта управления, поверх общего размытия", "The shade and control center backdrop, on top of the global blur"),
                        ends = Txt("Виден экран", "Screen shows") to Txt("Сильно размыто", "Very blurred")),
                    SwitchOption(GlassStyleHook.SETTING_SHADE_NO_ZOOM, Txt("Убрать зум в шторке", "No shade zoom"),
                        Txt("Экран за шторкой не отдаляется, когда она открывается", "The screen behind the shade does not zoom out as it opens"))
                ), Txt("100 % — как у vivo.", "100 % is vivo's.")),
                // iOS-style folders (FolderGlassHook) are parked: hidden and not installed, see
                // FolderGlassHook.ENABLED.
                Group(Txt("Где ещё стекло", "More glass"), listOf(
                    SwitchOption(Keys.GLASS_WIDGETS, Txt("Виджеты", "Widgets"), Txt("Кольцо заряда, подчёркивание даты и стрелки часов становятся стеклянными вместо цветных", "Battery ring, date underline and clock hands turn to glass instead of colour"), restart = Restart.LAUNCHER)
                )),
                Group(Txt("Уведомления", "Notifications"), listOf(
                    SwitchOption(Keys.GLASS_NOTIFICATIONS, Txt("Значки приложений", "App icons"), Txt("В строке состояния, шторке и на экране блокировки — на стеклянной подложке", "In the status bar, shade and lock screen, on a glass plate"), restart = Restart.SYSTEMUI),
                    SwitchOption(Keys.GLASS_NOTIF_SYSTEM, Txt("Значки системы", "System icons"), Txt("Собственные значки системных приложений: зарядка, USB, загрузки", "System apps' own icons: charging, USB, downloads"), restart = Restart.SYSTEMUI),
                    SwitchOption(Keys.GLASS_NOTIF_AVATARS, Txt("Аватарки", "Avatars"), Txt("Фото собеседников становятся монохромными и прозрачными", "Contact pictures turn monochrome and see-through"), restart = Restart.SYSTEMUI),
                    SwitchOption(Keys.GLASS_NOTIF_MEDIA, Txt("Медиапревью", "Media previews"), Txt("Картинки и превью в уведомлениях становятся монохромными и прозрачными", "Pictures and previews in notifications turn monochrome and see-through"), restart = Restart.SYSTEMUI)
                ))
            )
        ),
        Category(
            "desktop", Txt("Рабочий стол", "Home screen"), Txt("Тематические и стеклянные значки, наборы значков, джин при открытии, сдвиг от наклона, тряска, физика, лента Google", "Themed and glass icons, icon packs, genie app launch, tilt shift, jiggle, physics, Google feed"),
            Icons.Rounded.GridView, listOf(LAUNCHER), listOf(
                Group(Txt("Значки", "Icons"), listOf(
                    SwitchOption(Keys.THEMED_ICONS, Txt("Тематические значки", "Themed icons"), Txt("Цвета Material You для значков рабочего стола", "Material You colours for launcher icons"), restart = Restart.LAUNCHER, extra = { on ->
                        val v = if (on) 1 else 0
                        "settings delete global ${LiveIconPack.SETTING_PACK}; settings delete global zeroxware_force_monet_icons; settings put system themed_icon_enabled $v; settings put secure themed_icon_enabled $v; settings put system key_icon_color_follow_system $v; settings put system key_system_color_change \$(date +%s);"
                    }),
                    SwitchOption(ThemedIcons.SETTING_THEMED_GLASS, Txt("Стеклянные значки", "Glass icons"), Txt("Прозрачные стеклянные подложки, как у виджетов", "Clear glass plates like the widgets"), restart = Restart.LAUNCHER),
                    SwitchOption(Keys.GLASS_KEEP_ICONS, Txt("Не менять значки", "Keep icons"), Txt("Стекло маской поверх исходных значков приложений, без тематической перекраски", "Glass as a mask over the original app icons, without themed recolouring"), restart = Restart.LAUNCHER, visible = ::glassIcons),
                    SwitchOption(Keys.GLASS_DOCK_DIM, Txt("Затемнить значки в доке", "Darker dock icons"), Txt("Стекло значков в доке темнее, как было в первых версиях", "Darker glass on dock icons, as in the first versions"), restart = Restart.LAUNCHER, visible = ::glassIcons),
                    SwitchOption(ThemedIcons.SETTING_THEMED_GLASS_FOLDERS, Txt("Стекло в папках", "Glass in folders"), Txt("Живое стекло и под маленькими значками папок", "Live glass under the small icons of folders too"), restart = Restart.LAUNCHER, visible = ::glassIcons),
                    SwitchOption(ThemedIcons.SETTING_THEMED_GLASS_TONES, Txt("Оттенки глифа", "Glyph shades"), Txt("Части цветного логотипа сохраняют свою прозрачность, как прозрачные значки iOS", "Parts of a coloured logo keep their own opacity, like iOS clear icons"), restart = Restart.LAUNCHER,
                        visible = { glassIcons(it) && !it.on(Keys.GLASS_KEEP_ICONS) }),
                    SliderOption(Keys.MONET_SCALE, Txt("Размер глифа", "Glyph size"), 100, ThemedIcons.SCALES, "%", Restart.LAUNCHER, typed = ThemedIcons.SCALES_TYPED,
                        visible = { it.on(Keys.THEMED_ICONS) && !it.on(Keys.GLASS_KEEP_ICONS) })
                )),
                Group(Txt("Значки OxygenOS", "OxygenOS icons"), listOf(
                    SwitchOption(FluxIcons.SETTING, Txt("Flux", "Flux"), Txt("Двухцветные значки под цвет обоев, как стиль Flux в OxygenOS 16. Заменяет тематические и стеклянные", "Two-tone icons matching the wallpaper, like OxygenOS 16's Flux style. Takes over from themed and glass icons"), restart = Restart.LAUNCHER),
                    BlockOption("flux_colors", visible = ::flux),
                    FLUX_COLOR,
                    BlockOption("flux_shapes", visible = ::flux),
                    FLUX_SHAPE,
                    SliderOption(FluxIcons.SETTING_RADIUS, Txt("Скругление", "Corner radius"), FluxIcons.RADIUS_DEFAULT, FluxIcons.RADII, "", Restart.LAUNCHER, typed = FluxIcons.RADII_TYPED,
                        visible = { flux(it) && it.text(FluxIcons.SETTING_SHAPE, FluxIcons.SHAPE_DEFAULT) == FluxIcons.SHAPE_SQUARE },
                        ends = Txt("Квадрат", "Square") to Txt("Круг", "Circle")),
                    SliderOption(FluxIcons.SETTING_SIZE, Txt("Размер значков", "Icon size"), FluxIcons.SIZE_DEFAULT, FluxIcons.SIZES, "", Restart.LAUNCHER, typed = FluxIcons.SIZES_TYPED,
                        visible = ::flux, summary = Txt("Шкала OnePlus: 56 — по умолчанию, как значки vivo", "OnePlus's scale: 56 is the default, as large as vivo's icons"),
                        ends = Txt("Меньше", "Smaller") to Txt("Больше", "Larger"))
                ), Txt("Значки без монохромного слоя перекрашиваются по яркости картинки, как в OxygenOS. Цвета меняются вместе с обоями: рабочий стол перезапустится сам, когда вы с него уйдёте.",
                    "Icons without a monochrome layer are recoloured by the picture's lightness, as on OxygenOS. Colours follow the wallpaper: the home screen restarts itself once you leave it.")),
                Group(Txt("Наборы значков", "Icon packs"), listOf(BlockOption("icon_packs"))),
                Group(Txt("Открытие приложений", "App launch"), listOf(
                    SwitchOption(AppLaunchMotion.SETTING, Txt("Джин", "Genie"), Txt("Окно вытекает из значка воронкой, как в ColorOS 16, а закрываясь, наклоняется в него карточкой, как в iOS", "The window pours out of the icon like a funnel, as on ColorOS 16, and tilts back into it like a card on close, as on iOS")),
                    ChoiceOption(AppLaunchMotion.SETTING_SCOPE, Txt("Для каких значков", "Which icons"), null, "0", listOf(
                        Choice("0", Txt("Док", "Dock")), Choice("1", Txt("Все", "All"))
                    ), visible = { it.on(AppLaunchMotion.SETTING) }),
                    ChoiceOption(AppLaunchMotion.SETTING_STYLE, Txt("Анимация закрытия", "Close animation"),
                        Txt("v1 — как в 2.4.0: карточка держит наклон до самого значка, значок проявляется в её середине. v2 — карточка мягче летит в значок и ложится в него своим контуром",
                            "v1 is 2.4.0's: the card keeps its tilt down to the icon, which comes in at the card's middle. v2 flies into the icon more softly and turns into it in its own outline"),
                        AppLaunchMotion.STYLE_DEFAULT.toString(), listOf(
                            Choice(AppLaunchMotion.STYLE_V1.toString(), Txt("v1", "v1")), Choice(AppLaunchMotion.STYLE_V2.toString(), Txt("v2", "v2"))
                        ), visible = { it.on(AppLaunchMotion.SETTING) }),
                    SliderOption(AppLaunchMotion.SETTING_STRENGTH, Txt("Сила изгиба", "Funnel depth"), AppLaunchMotion.STRENGTH_DEFAULT, AppLaunchMotion.STRENGTHS, "%",
                        visible = { it.on(AppLaunchMotion.SETTING) },
                        summary = Txt("Насколько дальний край окна обгоняет ближний к значку", "How far the window's far edge runs ahead of the edge near the icon"),
                        ends = Txt("Едва заметно", "Faint") to Txt("Сильно", "Strong")),
                    SliderOption(AppLaunchMotion.SETTING_TILT, Txt("Закрытие", "Close"), AppLaunchMotion.TILT_DEFAULT, AppLaunchMotion.TILTS, "%", typed = AppLaunchMotion.TILTS_TYPED,
                        visible = { it.on(AppLaunchMotion.SETTING) },
                        summary = Txt("0 % — окно втягивается воронкой, как в macOS; 100 % — наклоняется карточкой с прямыми краями, как в iOS", "0 % draws the window back as a funnel, as on macOS; 100 % tilts it like a card with straight sides, as on iOS"),
                        ends = Txt("Воронка", "Funnel") to Txt("Карточка", "Card")),
                    SliderOption(AppLaunchMotion.SETTING_PERSPECTIVE, Txt("Перспектива", "Perspective"), AppLaunchMotion.PERSPECTIVE_DEFAULT, AppLaunchMotion.PERSPECTIVES, "%",
                        visible = { it.on(AppLaunchMotion.SETTING) && it.int(AppLaunchMotion.SETTING_TILT, AppLaunchMotion.TILT_DEFAULT) > 0 },
                        summary = Txt("Насколько содержимое закрывающегося окна сжимается к узкому краю, как у карточки, наклонённой от вас", "How much a closing window's content bunches up toward its narrow end, like a card tilted away from you"),
                        ends = Txt("Плоско", "Flat") to Txt("Глубоко", "Deep")),
                    SliderOption(AppLaunchMotion.SETTING_HOLD, Txt("Наклон до значка", "Tilt to the icon"), AppLaunchMotion.HOLD_DEFAULT, AppLaunchMotion.HOLDS, "%",
                        visible = { it.on(AppLaunchMotion.SETTING) && it.int(AppLaunchMotion.SETTING_TILT, AppLaunchMotion.TILT_DEFAULT) > 0 },
                        summary = Txt("Сколько наклона окно сохраняет у самого значка: 0 % — выпрямляется заранее, 100 % — держит до посадки", "How much tilt the window keeps right at the icon: 0 % straightens it out early, 100 % keeps it until it lands"),
                        ends = Txt("Выпрямляется", "Straightens") to Txt("Держит", "Keeps")),
                    SliderOption(AppLaunchMotion.SETTING_THROW, Txt("Реакция на силу свайпа", "Swipe strength response"), AppLaunchMotion.THROW_DEFAULT, AppLaunchMotion.THROWS, "%",
                        visible = { it.on(AppLaunchMotion.SETTING) },
                        summary = Txt("Насколько скорость свайпа уносит окно, закрытое жестом, — и открытое приложение, и ещё открывающееся: 0 % — всегда с места, 100 % — как у vivo, 200 % — вдвое сильнее", "How far the swipe's speed carries a window closed by the gesture, an open app and one still opening alike: 0 % always starts from rest, 100 % is vivo's own, 200 % twice as hard"),
                        ends = Txt("С места", "From rest") to Txt("Сильнее", "Harder")),
                    SliderOption(AppLaunchMotion.SETTING_DURATION, Txt("Длительность анимации", "Animation length"), AppLaunchMotion.DURATION_DEFAULT, AppLaunchMotion.DURATIONS, "%", typed = AppLaunchMotion.DURATIONS_TYPED,
                        summary = Txt("Открытие и закрытие приложений с рабочего стола; 100 % — как у vivo", "Opening and closing apps from the home screen; 100 % is vivo's own"),
                        ends = Txt("Быстрее", "Faster") to Txt("Медленнее", "Slower"))
                ), Txt("Окно рисует модуль, а пружины и время берёт у анимации vivo. Поэтому прерывание, разворот открытия в закрытие, свайп в недавние, быстрое повторное открытие и перелистывание стола во время закрытия работают как обычно. Воронка тянется к значку: вниз к доку, вверх к верхним рядам, вбок к значкам у края. Форма — по мотивам HyperSpring. Применяется сразу.",
                    "The module draws the window and takes the springs and timing from vivo's own animation. So interrupting it, turning an open into a close, the recents gesture, quick reopening and paging the home screen during a close behave as usual. The funnel reaches for the icon: down to the dock, up to the top rows, sideways to icons at the edge. The shape follows HyperSpring. Applies live.")),
                Group(Txt("Наклон", "Tilt"), listOf(
                    SwitchOption(IconParallax.SETTING, Txt("Значки от наклона", "Icons follow tilt"), Txt("Значки рабочего стола и дока чуть смещаются, когда наклоняешь телефон, как в iOS 26", "Home screen and dock icons shift a little as you tilt the phone, as in iOS 26")),
                    SliderOption(IconParallax.SETTING_STRENGTH, Txt("Смещение значков", "Icon shift"), 100, 25..300, "%",
                        visible = { it.on(IconParallax.SETTING) },
                        summary = Txt("Как далеко значки уходят при наклоне", "How far the icons travel as you tilt"),
                        ends = Txt("Едва заметно", "Faint") to Txt("Сильно", "Strong")),
                    SwitchOption(IconParallax.SETTING_DOCK, Txt("Док-бар от наклона", "Dock bar follows tilt"), Txt("Стеклянная плашка дока смещается вместе со значками", "The dock's glass plate shifts together with the icons"),
                        visible = { it.on(IconParallax.SETTING) }),
                    SliderOption(IconParallax.SETTING_DOCK_STRENGTH, Txt("Смещение док-бара", "Dock bar shift"), 100, 0..300, "%",
                        visible = { it.on(IconParallax.SETTING) && it.on(IconParallax.SETTING_DOCK) },
                        summary = Txt("Доля от смещения значков: меньше 100 % — плашка отстаёт от значков, больше — обгоняет", "Share of the icons' shift: under 100 % the plate lags behind the icons, over it leads"),
                        ends = Txt("Отстаёт", "Lags") to Txt("Обгоняет", "Leads")),
                    SwitchOption(IconParallax.SETTING_SEARCH, Txt("Поиск от наклона", "Search follows tilt"), Txt("Кнопка «Поиск» над доком смещается вместе со значками", "The search pill above the dock shifts together with the icons"),
                        visible = { it.on(IconParallax.SETTING) })
                )),
                Group(Txt("Редактирование", "Editing"), listOf(
                    SwitchOption(IconJiggle.SETTING, Txt("Тряска значков", "Jiggling icons"), Txt("Как в iOS: пока рабочий стол редактируется или значок перетаскивается, значки, папки и виджеты покачиваются, каждый в своём ритме", "As on iOS: while the home screen is being edited or an icon is dragged, icons, folders and widgets rock, each to its own beat")),
                    SliderOption(IconJiggle.SETTING_STRENGTH, Txt("Сила тряски", "Jiggle strength"), IconJiggle.STRENGTH_DEFAULT, IconJiggle.STRENGTHS, "%",
                        visible = { it.on(IconJiggle.SETTING) },
                        summary = Txt("Как сильно значки покачиваются; 100 % — как в iOS", "How far the icons rock; 100 % is as on iOS"),
                        ends = Txt("Едва заметно", "Faint") to Txt("Сильно", "Strong"))
                )),
                Group(Txt("Физика", "Physics"), listOf(
                    SwitchOption(ShakeToFall.SETTING_ENABLED, Txt("Встряхнуть — и всё упадёт", "Shake to fall"), Txt("Значки, папки и виджеты падают по настоящей гравитации. Встряхните ещё раз или коснитесь дважды — вернутся на место", "Icons, folders and widgets fall with real gravity. Shake again or double tap to put them back"))
                )),
                Group(Txt("Экран слева", "Left screen"), listOf(
                    SwitchOption(GoogleFeed.SETTING, Txt("Лента Google", "Google feed"), Txt("Свайп вправо с первого экрана открывает ленту Google (Discover), как на Pixel, вместо экрана vivo. Нужно приложение Google, а экран слева должен быть включён в настройках рабочего стола", "Swiping right from the first page opens Google's feed (Discover), as on a Pixel, instead of vivo's screen. Needs the Google app, and the left screen must be on in the home screen settings"), restart = Restart.LAUNCHER)
                ))
            )
        ),
        Category(
            "control_center", Txt("Пункт управления", "Control center"), Txt("Плитки от наклона и падающие плитки", "Tiles that follow tilt and falling tiles"),
            Icons.Rounded.ToggleOn, listOf(PLUGIN, SYSTEM_UI), listOf(
                Group(null, listOf(
                    SwitchOption(ShadeParallax.SETTING_PANEL, Txt("Плитки от наклона", "Tiles follow tilt"), Txt("Плитки пункта управления чуть смещаются, когда наклоняешь телефон, как значки рабочего стола", "Control center tiles shift a little as you tilt the phone, like the home screen icons")),
                    SliderOption(ShadeParallax.SETTING_PANEL_STRENGTH, Txt("Смещение плиток", "Tile shift"), 100, 25..300, "%",
                        visible = { it.on(ShadeParallax.SETTING_PANEL) },
                        summary = Txt("Как далеко плитки уходят при наклоне", "How far the tiles travel as you tilt"),
                        ends = Txt("Едва заметно", "Faint") to Txt("Сильно", "Strong")),
                    SwitchOption(ShakeToFall.SETTING_CONTROL_CENTER, Txt("Встряхнуть плитки", "Shake to drop tiles"), Txt("Плитки падают внутри пункта управления. Пока они лежат, свайпы не закрывают панель: верните плитки встряхиванием или двойным касанием, либо закройте жестом домой от самого края", "Tiles fall inside the panel. While they lie there swipes keep it open: shake or double tap to put them back, or close with a home gesture from the very edge"))
                ))
            )
        ),
        Category(
            "island", Txt("Origin Island", "Origin Island"), Txt("Live Updates, прогресс, фонарик, экран блокировки, Bluetooth и плеер", "Live Updates, progress, flashlight, lock screen, Bluetooth and the player"),
            Icons.Rounded.SmartButton, listOf(PLUGIN), listOf(
                Group(Txt("Островок", "Island"), listOf(
                    SwitchOption(Island.SETTING_LIVE_UPDATES, Txt("Live Updates", "Live Updates"), Txt("Живые уведомления Android 16 через родной конвейер островка", "Android 16 live notifications through the island's own pipeline"), restart = Restart.SYSTEMUI),
                    SwitchOption(Island.SETTING_ANY_PROGRESS, Txt("Любой прогресс", "Any progress"), Txt("Уведомления с прогрессом становятся карточками SuperX", "Progress notifications become SuperX cards"), restart = Restart.SYSTEMUI),
                    BlockOption("progress_exclusions", visible = { it.on(Island.SETTING_ANY_PROGRESS) }),
                    SwitchOption(Island.SETTING_FLASHLIGHT, Txt("Фонарик", "Flashlight"), Txt("Яркость фонарика в раскрытом островке", "Flashlight brightness in the expanded island"), restart = Restart.SYSTEMUI)
                )),
                Group(Txt("Положение", "Position"), listOf(
                    SliderOption(IslandOffset.SETTING, Txt("Сдвиг по высоте", "Vertical shift"), 0, IslandOffset.MIN_PX..IslandOffset.MAX_PX, " px",
                        ends = Txt("Выше", "Higher") to Txt("Ниже", "Lower"))
                ), Txt("Двигает островок вверх или вниз от камеры по пикселям вместе с раскрытыми карточками и замком на экране блокировки. Нажмите на значение, чтобы ввести точное число, удержите — чтобы вернуть 0. Применяется сразу; в альбомной ориентации островок остаётся на месте.",
                    "Moves the island up or down from the camera by pixels, together with expanded cards and the lock screen lock. Tap the value to type an exact number, hold it to reset to 0. Applies live; in landscape the island stays put.")),
                Group(Txt("Экран блокировки", "Lock screen"), listOf(
                    SwitchOption(LockIslandHook.SETTING, Txt("Замок в островке", "Lock in the island"), Txt("Как на iPhone: пока телефон заблокирован, островок вокруг камеры показывает замок, а при сканировании лица — кольцо Face ID (при неудаче замок покачивается); при разблокировке замок открывается и островок уходит в камеру. Значок лица vivo и его подсказки над часами скрываются", "Like the iPhone: while the phone is locked, the island around the camera shows a lock, and a Face ID ring while the face is scanned (the lock shakes when it fails); on unlock the lock opens and the island shrinks into the camera. vivo's face icon and its tips above the clock are hidden"))
                )),
                Group(Txt("Bluetooth", "Bluetooth"), listOf(
                    SwitchOption(BluetoothIsland.SETTING_ENABLED, Txt("Подключение устройств", "Connected devices"), Txt("Когда подключаются наушники, часы или любое другое устройство, островок на несколько секунд показывает его имя и заряд", "When headphones, a watch or any other device connects, the island shows its name and battery for a few seconds")),
                    BlockOption("bluetooth_devices", visible = { it.on(BluetoothIsland.SETTING_ENABLED) })
                )),
                Group(Txt("Скриншоты и буфер обмена", "Screenshots & clipboard"), listOf(
                    ChoiceOption(SystemNotices.SETTING_SCREENSHOT, Txt("Обнаружение скриншота", "Screenshot detection"), Txt("Когда приложение на экране узнаёт о вашем скриншоте (API Android 14)", "When an app on screen learns about your screenshot (Android 14 API)"), "0", listOf(
                        Choice("0", Txt("Выкл", "Off")), Choice("1", Txt("Островок", "Island")), Choice("2", Txt("Уведомление", "Notification"))
                    )),
                    ChoiceOption(SystemNotices.SETTING_CLIPBOARD, Txt("Копирование", "Copying"), Txt("Островок с началом скопированного текста или окно копирования Android с правкой и «Поделиться»", "An island card with the start of the copied text, or Android's copy preview with edit and share"), "0", listOf(
                        Choice("0", Txt("Выкл", "Off")), Choice("1", Txt("Островок", "Island")), Choice("2", Txt("Как в Android", "Android style"))
                    ))
                ), Txt("Пароли из менеджеров паролей не показываются. Применяется сразу; для скриншотов при первом включении подтвердите доступ к SmartShot в Vector.", "Passwords from password managers are hidden. Applies live; for screenshots, allow SmartShot in Vector on first use.")),
                Group(Txt("Плеер", "Player"), listOf(
                    SwitchOption(Keys.ISLAND_PLAYBACK_MODE, Txt("Режим воспроизведения", "Playback mode"), Txt("Spotify: в островке и плеере пункта управления вместо значка приложения — текущий режим (по порядку, повтор, повтор трека, перемешивание, умное перемешивание); нажатие переключает дальше", "Spotify: the island and the control center player show the current mode instead of the app icon (in order, repeat, repeat one, shuffle, smart shuffle); tap for the next one")),
                    SwitchOption(Keys.ISLAND_LIKE, Txt("Лайки Spotify", "Spotify likes"), Txt("Сердце в плеере Origin (островок, экран блокировки, пункт управления) сохраняет трек в «Любимые треки» Spotify", "The heart in the Origin player (island, lock screen, control center) saves the track to Spotify's Liked Songs")),
                    SwitchOption(Keys.PLAYER_LYRICS, Txt("Текст песни", "Lyrics"), Txt("Spotify, Tidal и AIMP: синхронный текст в полноэкранном плеере Origin вместо «No lyrics provided». Текст ищется в открытой базе LRCLIB: при смене трека его название, исполнитель, альбом и длительность уходят на lrclib.net. Работает со следующего трека", "Spotify, Tidal and AIMP: synced lyrics in the full Origin player instead of \"No lyrics provided\". They come from the open LRCLIB database: on each track change its title, artist, album and length are sent to lrclib.net. Starts with the next track"))
                ))
            )
        ),
        Category(
            "lockscreen", Txt("Экран блокировки", "Lock screen"), Txt("Аниме-часы, сдвиг от наклона, центр уведомлений как в iOS и уведомления, которые не пропадают", "Anime clock, tilt shift, an iOS-style notification center and notifications that stay"),
            Icons.Rounded.LockClock, listOf(SYSTEM_UI, PLUGIN), listOf(
                Group(null, listOf(
                    BlockOption("clock_preview"),
                    SwitchOption(Keys.LOCK_CLOCK_ANIME, Txt("Аниме-часы", "Anime clock"), Txt("Пиксельные девочки держат цифры вместо системных часов", "Pixel-art girls hold the digits instead of the system clock")),
                    SwitchOption(Keys.LOCK_CLOCK_DATE, Txt("Дата над часами", "Date above the clock"), Txt("День недели и число над девочками, как в AniTime", "Weekday and date above the girls, as in AniTime"), visible = { it.on(Keys.LOCK_CLOCK_ANIME) }),
                    SliderOption(Keys.LOCK_CLOCK_SCALE, Txt("Размер", "Size"), 100, 50..160, "%", visible = { it.on(Keys.LOCK_CLOCK_ANIME) }),
                    SliderOption(Keys.LOCK_CLOCK_OFFSET, Txt("Сдвиг по высоте", "Vertical shift"), 0, -120..120, " dp", visible = { it.on(Keys.LOCK_CLOCK_ANIME) })
                ), Txt("Часы встают туда, где стоят часы выбранного стиля OriginOS: по середине высоких часов, выше вместе с ними при уведомлениях и скрываются в полноэкранном плеере. Применяется сразу.",
                    "The clock takes the place of the chosen OriginOS clock style: centred on tall clocks, moving up with them for notifications and hidden in the full screen player. Applies live.")),
                Group(Txt("Наклон", "Tilt"), listOf(
                    SwitchOption(ShadeParallax.SETTING_LOCK, Txt("Сдвиг от наклона", "Shift with tilt"), Txt("Часы, виджеты, кнопки внизу и уведомления чуть смещаются, когда наклоняешь телефон", "The clock, the widgets, the bottom buttons and the notifications shift a little as you tilt the phone")),
                    SliderOption(ShadeParallax.SETTING_LOCK_STRENGTH, Txt("Смещение", "Shift"), 100, 25..300, "%",
                        visible = { it.on(ShadeParallax.SETTING_LOCK) },
                        summary = Txt("Как далеко всё уходит при наклоне", "How far everything travels as you tilt"),
                        ends = Txt("Едва заметно", "Faint") to Txt("Сильно", "Strong"))
                ), Txt("Работает и в центре уведомлений: там смещаются шапка с часами и список. Применяется сразу.",
                    "Works in the notification center too: its header with the clock and the list shift there. Applies live.")),
                Group(Txt("Центр уведомлений", "Notification center"), listOf(
                    SwitchOption(CoverSheet.SETTING, Txt("Как в iOS", "Like iOS"), Txt("Свайп сверху опускает экран блокировки стеклянным листом: нижний край идёт за пальцем, на листе крупные часы и уведомления, а когда лист встанет — обои блокировки. Свайп вверх поднимает его обратно стеклом", "A swipe from the top brings the lock screen down as a pane of glass: its bottom edge follows the finger, the sheet carries a big clock and the notifications, and the lock wallpaper once it settles. Swipe up to send it back as glass")),
                    SwitchOption(CoverSheet.GLASS_ONLY, Txt("Без обоев", "No wallpaper"), Txt("Лист остаётся стеклом и после остановки: обои блокировки не проявляются", "The sheet stays glass once it settles: the lock wallpaper does not fade in"), visible = { it.on(CoverSheet.SETTING) }),
                    SwitchOption(CoverSheet.UNLOCK, Txt("Закрытие как разблокировка", "Closes like an unlock"), Txt("Свайп вверх убирает лист, как vivo убирает экран блокировки: на рабочем столе значки влетают на места (в стиле анимации разблокировки из настроек vivo), приложение приближается на место", "Swiping the sheet away brings the screen back as vivo does after an unlock: on the home screen the icons fly in (in the style of vivo's unlock animation setting), an app zooms into place"),
                        default = true, visible = { it.on(CoverSheet.SETTING) && !it.on(CoverSheet.GLASS_ONLY) }),
                    SwitchOption(SheetList.BOTTOM, Txt("Уведомления снизу", "Notifications at the bottom"), Txt("Как на экране блокировки: список прижат к низу листа, длинный начинается с середины экрана и прокручивается вверх до часов", "As on the lock screen: the list stands at the bottom of the sheet, a long one starts halfway down and scrolls up to the clock"), visible = { it.on(CoverSheet.SETTING) }),
                    SwitchOption(CoverSheet.ANIME, Txt("Аниме-часы", "Anime clock"), Txt("Пиксельные девочки с экрана блокировки вместо крупных часов; дата над ними — как на экране блокировки", "The lock screen's pixel-art girls instead of the big clock; the date above them as on the lock screen"), visible = { it.on(CoverSheet.SETTING) }),
                    SliderOption(CoverSheet.CLOCK_SCALE, Txt("Размер часов", "Clock size"), CoverSheet.CLOCK_SCALE_DEFAULT, CoverSheet.CLOCK_SCALES, "%", typed = CoverSheet.CLOCK_SCALES_TYPED,
                        visible = { it.on(CoverSheet.SETTING) },
                        summary = Txt("Часы и дата на листе; крупнее 100 % — список уведомлений опускается под них. Нажатие на время открывает часы, на дату — календарь", "The clock and date on the sheet; above 100 % the notification list moves down below them. Tapping the time opens the clock, the date the calendar"),
                        ends = Txt("Мельче", "Smaller") to Txt("Крупнее", "Bigger"))
                ), Txt("Только на разблокированном телефоне; пункт управления справа остаётся как у vivo. Применяется сразу.",
                    "Only on an unlocked phone; the control center on the right stays vivo's. Applies live.")),
                Group(Txt("Уведомления", "Notifications"), listOf(
                    SwitchOption(Keys.LOCK_NOTIFICATIONS_ALWAYS, Txt("Всегда показывать уведомления", "Always show notifications"), Txt("Уведомления остаются на экране блокировки, пока они есть, а не только до первой разблокировки", "Notifications stay on the lock screen while they exist, not only until the first unlock")),
                    SwitchOption(Keys.LOCK_NOTIFICATIONS_OVERLAP, Txt("Список поверх часов", "List over the clock"), Txt("Длинный список при прокрутке не обрезается под часами, а уходит поверх них до края экрана", "A long list is not cut under the clock while scrolling, it goes over it up to the screen edge")),
                    SwitchOption(ClearAllButton.SETTING, Txt("Убрать крестик", "No clear all button"), Txt("Круглая кнопка «очистить всё» под списком в шторке не показывается, уведомления убираются свайпом", "The round \"clear all\" button under the shade's list does not show, notifications go with a swipe"))
                ), Txt("Остальные правила vivo сохраняются: переключатель экрана блокировки у приложения, тихие уведомления, фокус-режим и скрытие деталей. Применяется сразу.",
                    "vivo's other rules stay: the app's lock screen switch, silent notifications, focus mode and hidden details. Applies live."))
            )
        ),
        Category(
            "controls", Txt("Кнопки и жесты", "Buttons & gestures"), Txt("Жест назад, выдвижные кнопки и ассистент", "Back gesture, Pop Out buttons and the assistant"),
            Icons.Rounded.TouchApp, listOf(SYSTEM_UI, "android"), listOf(
                Group(Txt("Жесты", "Gestures"), listOf(BlockOption("predictive_back"))),
                Group(Txt("Выдвижные кнопки", "Pop Out buttons"), listOf(
                    SwitchOption(EdgeKeys.SETTING_ENABLED, Txt("Выдвижные кнопки", "Pop Out buttons"), Txt("Край экрана вдавливается у нажатой кнопки питания или громкости", "The screen edge dents next to a pressed power or volume key")),
                    SwitchOption(EdgeKeys.SETTING_POWER_ASSISTANT, Txt("Ассистент на кнопке питания", "Assistant on power hold"), Txt("Удержание 0,5 с открывает Gemini вместо меню питания. Питание + громкость вверх по-прежнему открывают меню", "Hold for 0.5 s to open Gemini instead of the power menu. Power + volume up still opens the menu")),
                    SliderOption(EdgeKeys.SETTING_DEPTH, Txt("Глубина", "Depth"), EdgeKeys.DEFAULT_DEPTH.toInt(), EdgeKeys.DEPTHS, " dp", visible = { it.on(EdgeKeys.SETTING_ENABLED) }),
                    SliderOption(EdgeKeys.SPOTS[0].position, Txt("Громкость вверх", "Volume up"), EdgeKeys.SPOTS[0].defaultPx, 0..EdgeKeys.MAX_POSITION_PX, " px", visible = { it.on(EdgeKeys.SETTING_ENABLED) }),
                    SliderOption(EdgeKeys.SPOTS[1].position, Txt("Громкость вниз", "Volume down"), EdgeKeys.SPOTS[1].defaultPx, 0..EdgeKeys.MAX_POSITION_PX, " px", visible = { it.on(EdgeKeys.SETTING_ENABLED) }),
                    SliderOption(EdgeKeys.SPOTS[2].position, Txt("Питание", "Power"), EdgeKeys.SPOTS[2].defaultPx, 0..EdgeKeys.MAX_POSITION_PX, " px", visible = { it.on(EdgeKeys.SETTING_ENABLED) }),
                    BlockOption("pop_out_editor", visible = { it.on(EdgeKeys.SETTING_ENABLED) })
                ), Txt("Положение — пиксели от верха экрана. Перенести кнопку на левый край можно в «Настроить на экране»: перетащите её метку пальцем.", "Position is in pixels from the top of the screen. To move a key to the left edge, drag its marker across in Edit on screen."))
            )
        ),
        Category(
            "settings", Txt("Настройки", "Settings"), Txt("Своя картинка или GIF вместо баннера OriginOS и свои характеристики в «О телефоне»", "Your own picture or GIF instead of the OriginOS banner and your own specs in About phone"),
            Icons.Rounded.PhoneAndroid, listOf(HookRouter.SETTINGS), listOf(
                Group(Txt("О телефоне", "About phone"), listOf(BlockOption("about_banner")),
                    Txt("Картинка обрезается по центру под размер баннера, скругление и свечение под ним рисует система. GIF и анимированный WebP играют по кругу, свечение берётся из первого кадра. Настройки перезапускаются сами; при первом включении подтвердите доступ к «Настройкам» в Vector.",
                        "The picture is centre-cropped to the banner, the system rounds it and draws the glow below. GIFs and animated WebP loop, the glow comes from the first frame. Settings restarts by itself; on first use, allow Settings in Vector.")),
                Group(Txt("Характеристики", "Specs"), listOf(BlockOption("about_specs")),
                    Txt("Пустое поле — значение системы. Меняется только текст на экране «О телефоне», настоящие характеристики и то, что видят другие приложения, остаются прежними. «Применить» перезапускает Настройки.",
                        "An empty field keeps the system value. Only the text on the About phone screen changes: the real specs and what other apps see stay the same. Apply restarts Settings."))
            )
        ),
        Category(
            "aosp", Txt("Элементы AOSP", "AOSP elements"), Txt("Чистые панели Android вместо панелей vivo, по отдельности", "Stock Android panels instead of vivo's, one by one"),
            Icons.Rounded.Android, listOf(SYSTEM_UI), listOf(
                Group(null, listOf(
                    SwitchOption(Keys.AOSP_VOLUME, Txt("Панель громкости", "Volume panel"), Txt("Штатная панель громкости Android", "Android's own volume panel"), restart = Restart.SYSTEMUI),
                    SwitchOption(Keys.AOSP_POWER_MENU, Txt("Меню питания", "Power menu"), Txt("Штатное меню питания Android", "Android's own power menu"), restart = Restart.SYSTEMUI)
                ), Txt("Шторку AOSP в этой прошивке не вернуть: вместо панели vivo SystemUI подставляет пустой фрагмент. Если SystemUI дважды подряд упадёт с панелью AOSP, модуль сам вернёт панель vivo.",
                    "The AOSP shade cannot come back on this firmware: without vivo's panel SystemUI uses an empty fragment. If SystemUI crashes twice in a row with an AOSP panel, the module restores vivo's."))
            )
        )
    )

    val keys: List<String> = categories.flatMap { c -> c.options.filter { it !is BlockOption }.map { it.key } } + Keys.ABOUT_BANNER + AboutSpecs.rows.map { it.key } +
        ProgressExclusions.SETTING + BluetoothIsland.SETTING_EXCLUDED + BluetoothIsland.SETTING_SEEN

    fun category(id: String) = categories.firstOrNull { it.id == id }
}
