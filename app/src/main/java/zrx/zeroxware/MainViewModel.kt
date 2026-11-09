package zrx.zeroxware

import android.app.Application
import android.content.SharedPreferences
import android.graphics.Color
import android.net.Uri
import android.provider.Settings
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The icon screen: where the icons come from, the look chosen for them, and a conversion in progress. */
data class IconPackState(
    val source: IconSource = IconSource.SYSTEM,
    val packs: List<IconPack> = emptyList(),
    val selected: IconPack? = null,
    /** Preview and counts for the current choice; null until computed. */
    val coverage: IconPreview? = null,
    val loading: Boolean = true,
    val applying: Boolean = false,
    /** 0..1 while [applying]. */
    val progress: Float = 0f,
    // Pack options.
    val fullConversion: Boolean = false,
    val autoRecolor: Boolean = true,
    val replaceIconBackground: Boolean = false,
    // Palette look.
    val paletteHue: Float = DEFAULT_HUE,
    val paletteTone: Float = DEFAULT_TONE,
    // AOSP themed look; a null tint keeps the glyphs uncoloured.
    val aospTint: Int? = DEFAULT_TINT,
    val aospInverted: Boolean = false,
    val aospScale: Float = 1f,
) {
    companion object {
        const val DEFAULT_HUE = 258f
        const val DEFAULT_TONE = 0.62f
        const val DEFAULT_TINT = 0xFFA5C8E8.toInt()
    }
}

/** Everything the settings screen shows. */
data class UiState(
    val language: String = AppLanguage.current,
    val showIntro: Boolean = true,
    val appThemeMode: Int = 0,
    val monetColors: Boolean = false,
    val uiScale: Float = 100f,
    /** Settings.Global values of every catalog key. */
    val values: Values = emptyMap(),
    /** Processes that must restart before changed options take effect. */
    val pendingRestart: Set<Restart> = emptySet(),
    val restarting: Restart? = null,
    val root: Boolean? = null,
    val moduleActive: Boolean? = null,
    val scopeStatus: String = "",
    val grantedScope: List<String> = emptyList(),
    val predictiveBack: Boolean = false,
    val icons: IconPackState = IconPackState(),
    val hookStatus: HookStatus? = null,
    val hookStatusLoading: Boolean = false,
    /** Last result line; [success] colours it and is null while a root call runs. */
    val message: String? = null,
    val success: Boolean? = null,
)

/**
 * Holds [UiState] and runs what the screen asks for. Settings.Global writes and everything else
 * that needs root go through [RootActions] off the main thread; the app's own preferences
 * (look, icon options) live in SharedPreferences.
 */
class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val app get() = getApplication<Application>()
    private val converter = IconConverter(application)
    private val root = RootActions(application)
    private val prefs: SharedPreferences = application.getSharedPreferences("settings", 0)
    /** Writes still waiting, by key: a newer value for the same key cancels the older one. */
    private val writes = HashMap<String, Job>()
    private var packOptionsWrite: Job? = null

    private val ui = MutableStateFlow(initialState())
    val state: StateFlow<UiState> = ui.asStateFlow()

    init {
        viewModelScope.launch {
            LsposedScopeSync.state.collect { scope ->
                ui.update { it.copy(moduleActive = scope.connected, scopeStatus = scope.message, grantedScope = scope.granted) }
            }
        }
        refreshPredictiveBack()
        // Root is first asked for after the intro, where the user learns why.
        if (!ui.value.showIntro) checkRoot()
        reloadIconPacks()
    }

    private fun initialState() = UiState(
        showIntro = !prefs.getBoolean(PREF_INTRO_SEEN, false),
        appThemeMode = prefs.getInt(PREF_THEME, 0),
        monetColors = prefs.getBoolean(PREF_MONET, false),
        uiScale = prefs.getFloat(PREF_SCALE, 100f),
        values = readValues(),
        icons = with(prefs) {
            IconPackState(
                fullConversion = getBoolean(PREF_FULL, false),
                autoRecolor = getBoolean(PREF_RECOLOR, true),
                replaceIconBackground = getBoolean(PREF_BACKGROUND, false),
                paletteHue = getFloat(PREF_HUE, IconPackState.DEFAULT_HUE),
                paletteTone = getFloat(PREF_TONE, IconPackState.DEFAULT_TONE),
                aospTint = getInt(PREF_TINT, IconPackState.DEFAULT_TINT).takeIf { getBoolean(PREF_TINTED, true) },
                aospInverted = getBoolean(PREF_INVERTED, false),
                aospScale = getFloat(PREF_AOSP_SCALE, 1f),
            )
        },
    )

    private fun remember(key: String, value: Any) = prefs.edit {
        when (value) {
            is Boolean -> putBoolean(key, value)
            is Int -> putInt(key, value)
            is Float -> putFloat(key, value)
            else -> putString(key, value.toString())
        }
    }

    /** Runs [work] on the IO dispatcher and hands its result to [then] back on the main thread. */
    private fun <T> background(work: () -> T, then: (T) -> Unit) {
        viewModelScope.launch { then(withContext(Dispatchers.IO) { work() }) }
    }

    private fun report(result: RootResult, done: String? = null) =
        ui.update { it.copy(message = if (result.success) done else result.message, success = result.success) }

    private fun fail(message: String) = ui.update { it.copy(message = message, success = false) }

    private fun readValues(): Values {
        val resolver = app.contentResolver
        return FeatureCatalog.keys.associateWith { Settings.Global.getString(resolver, it) }
    }

    fun refreshValues() = ui.update { it.copy(values = readValues()) }

    private fun showValue(key: String, value: String?) = ui.update { it.copy(values = it.values + (key to value)) }

    // Settings.Global

    /** Writes [option]; sliders send every frame, so their write waits until the value rests. */
    fun set(option: Option, value: String) {
        showValue(option.key, value)
        val extra = (option as? SwitchOption)?.extra?.invoke(value == "1").orEmpty()
        queueWrite(option.key, if (option is SliderOption) SLIDER_SETTLE_MS else 0L, { root.put(option.key, value, extra) }) {
            option.restart?.let { needed -> ui.update { it.copy(pendingRestart = it.pendingRestart + needed) } }
        }
    }

    /** Writes a list a block edits (exclusions, Bluetooth devices); it has no catalog option. */
    fun setRaw(key: String, value: String) {
        showValue(key, value)
        queueWrite(key, 0L, { root.putList(key, value) })
    }

    /** A newer write of [key] replaces this one; a failed write shows its error and the stored value again. */
    private fun queueWrite(key: String, wait: Long, write: () -> RootResult, written: () -> Unit = {}) {
        writes.remove(key)?.cancel()
        writes[key] = viewModelScope.launch {
            if (wait > 0) delay(wait)
            val result = withContext(Dispatchers.IO) { write() }
            if (result.success) return@launch written()
            fail(result.message)
            showValue(key, readValues()[key])
        }
    }

    fun restart(target: Restart) {
        ui.update { it.copy(restarting = target) }
        background({ root.restart(target) }) { result ->
            ui.update { it.copy(restarting = null, pendingRestart = if (result.success) it.pendingRestart - target else it.pendingRestart) }
            report(result, t("${target.title} перезапущен", "${target.title} restarted"))
        }
    }

    fun checkRoot() = background({ root.check().success }) { granted -> ui.update { it.copy(root = granted) } }

    fun requestVectorScope() = LsposedScopeSync.requestAgain()

    fun dismissMessage() = ui.update { it.copy(message = null, success = null) }

    fun loadHookStatus() {
        ui.update { it.copy(hookStatusLoading = true) }
        background({ root.hookLogs() }) { result ->
            // A partial listing still has sections worth showing.
            val status = if (result.success || "@@ " in result.message) HookStatus.parse(result.message) else HookStatus(emptyList(), result.message)
            ui.update { it.copy(hookStatus = status, hookStatusLoading = false) }
        }
    }

    // Backup

    fun exportSettings(uri: Uri) = background({
        runCatching {
            val listing = root.globalSettings()
            check(listing.success) { listing.message }
            val global = SettingsBackup.parseGlobal(listing.message)
            app.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(SettingsBackup.export(global, prefs).toByteArray()) }
            global.size
        }
    }) { result ->
        result.onSuccess { count -> ui.update { it.copy(message = t("Сохранено настроек: $count", "Saved $count settings"), success = true) } }
            .onFailure { fail(it.message ?: "Export failed") }
    }

    fun importSettings(uri: Uri) = background({
        runCatching {
            val backup = SettingsBackup.parse(app.contentResolver.openInputStream(uri)!!.use { it.readBytes().decodeToString() })
            val written = root.importGlobal(SettingsBackup.importCommand(backup.global))
            check(written.success) { written.message }
            backup.prefs?.let { SettingsBackup.restorePreferences(it, prefs) }
            backup.global.size
        }
    }) { result ->
        result.onSuccess { count ->
            ui.update {
                it.copy(values = readValues(), pendingRestart = it.pendingRestart + Restart.LAUNCHER + Restart.SYSTEMUI,
                    message = t("Загружено настроек: $count", "Loaded $count settings"), success = true)
            }
        }.onFailure { fail(it.message ?: "Import failed") }
    }

    // About phone

    /** Crops [uri] to the About phone banner and installs it; the preview reads the app's own copy. */
    fun setAboutBanner(uri: Uri) {
        ui.update { it.copy(message = t("Ставлю картинку в «О телефоне»…", "Setting the About phone picture…"), success = null) }
        background({
            runCatching { AboutBannerPicture.prepare(app, uri) }.fold(
                { file -> root.installAboutBanner(file, System.currentTimeMillis() / 1000).also { AboutBannerPicture.commit(app, file, it.success) } },
                { RootResult(false, it.message ?: it.toString()) },
            )
        }) { result ->
            refreshValues()
            report(result, t("Картинка установлена: откройте «О телефоне»", "Picture set: open About phone"))
        }
    }

    /** Writes the About phone spec texts and restarts Settings; an empty text keeps vivo's. */
    fun setAboutSpecs(texts: Map<String, String>) = background({
        root.setAboutSpecs(texts.mapValues { AboutSpecs.encode(it.value.trim()) })
    }) { result ->
        refreshValues()
        // Root may answer fine and still leave the keys empty: that is not applied.
        val stored = texts.filterValues { it.isNotBlank() }.keys.all { !ui.value.values[it].isNullOrEmpty() }
        ui.update {
            it.copy(message = when {
                !result.success -> result.message
                !stored -> t("Root ответил, но характеристики не записались", "Root answered but the specs were not written")
                else -> t("Характеристики применены: откройте «О телефоне»", "Specs applied: open About phone")
            }, success = result.success && stored)
        }
    }

    fun resetAboutBanner() = background({ root.resetAboutBanner() }) { result ->
        if (result.success) AboutBannerPicture.local(app).delete()
        refreshValues()
        report(result, t("Вернул баннер OriginOS", "OriginOS banner restored"))
    }

    // Predictive back

    fun refreshPredictiveBack() = background({ PredictiveBack.read() }) { value ->
        if (value == null) return@background
        ui.update { it.copy(predictiveBack = value) }
        // Older builds did not store the choice: take it from the property once.
        if (Settings.Global.getString(app.contentResolver, "zeroxware_predictive_back") == null) {
            background({ PredictiveBack.remember(app, value) }) {}
        }
    }

    fun setPredictiveBack(enabled: Boolean) {
        ui.update { it.copy(predictiveBack = enabled) }
        background({
            val result = PredictiveBack.set(enabled)
            if (result.success) PredictiveBack.remember(app, enabled)
            result to PredictiveBack.read()
        }) { (result, actual) ->
            ui.update {
                it.copy(predictiveBack = actual ?: !enabled, message = result.message.takeUnless { result.success },
                    success = false.takeUnless { result.success })
            }
        }
    }

    // The app's own look

    fun acceptIntro() {
        remember(PREF_INTRO_SEEN, true)
        ui.update { it.copy(showIntro = false) }
        checkRoot()
        LsposedScopeSync.requestAgain()
    }

    fun setAppThemeMode(value: Int) {
        val mode = value.coerceIn(0, 2)
        remember(PREF_THEME, mode)
        ui.update { it.copy(appThemeMode = mode) }
    }

    fun setMonetColors(enabled: Boolean) {
        remember(PREF_MONET, enabled)
        ui.update { it.copy(monetColors = enabled) }
    }

    fun setUiScale(value: Float) {
        val scale = value.coerceIn(85f, 120f)
        remember(PREF_SCALE, scale)
        ui.update { it.copy(uiScale = scale) }
    }

    fun setLanguage(language: String) {
        AppLanguage.set(app, language)
        ui.update { it.copy(language = language) }
    }

    // Icons

    private fun icons(change: (IconPackState) -> IconPackState) = ui.update { it.copy(icons = change(it.icons)) }

    private fun activePack(): String? = Settings.Global.getString(app.contentResolver, LiveIconPack.SETTING_PACK)

    fun reloadIconPacks() {
        icons { it.copy(loading = true) }
        background({ converter.installedPacks() }) { packs ->
            val active = activePack()?.let { name -> packs.firstOrNull { it.packageName == name } }
            icons {
                it.copy(packs = packs, source = if (active == null) IconSource.SYSTEM else IconSource.PACK, selected = active,
                    coverage = null, loading = false)
            }
        }
    }

    fun selectSystem() = icons { it.copy(source = IconSource.SYSTEM, selected = null, coverage = null, loading = false) }

    fun selectPalette() = switchLook(IconSource.PALETTE)

    fun selectAospThemed() = switchLook(IconSource.AOSP_THEMED)

    private fun switchLook(source: IconSource) {
        icons { it.copy(source = source, selected = null, loading = true) }
        refreshPreview()
    }

    fun select(pack: IconPack) {
        icons { it.copy(source = IconSource.PACK, selected = pack, coverage = null, loading = true) }
        val full = ui.value.icons.fullConversion
        background({ runCatching { converter.previewPack(pack, full) }.getOrNull() }) { coverage ->
            icons { if (it.selected != pack) it else it.copy(coverage = coverage, loading = false) }
        }
    }

    /** Stores one icon option, shows it, and redraws the preview or updates the live pack. */
    private fun iconOption(key: String, value: Any, change: (IconPackState) -> IconPackState, after: () -> Unit) {
        remember(key, value)
        icons(change)
        after()
    }

    fun setPaletteHue(hue: Float) = iconOption(PREF_HUE, hue, { it.copy(paletteHue = hue) }, ::refreshPreview)
    fun setPaletteTone(tone: Float) = iconOption(PREF_TONE, tone, { it.copy(paletteTone = tone) }, ::refreshPreview)
    fun setAospInverted(enabled: Boolean) = iconOption(PREF_INVERTED, enabled, { it.copy(aospInverted = enabled) }, ::refreshPreview)
    fun setAospScale(scale: Float) = iconOption(PREF_AOSP_SCALE, scale, { it.copy(aospScale = scale) }, ::refreshPreview)
    fun setAutoRecolor(enabled: Boolean) = iconOption(PREF_RECOLOR, enabled, { it.copy(autoRecolor = enabled) }, ::pushPackOptions)
    fun setReplaceIconBackground(enabled: Boolean) = iconOption(PREF_BACKGROUND, enabled, { it.copy(replaceIconBackground = enabled) }, ::pushPackOptions)

    fun setAospTint(tint: Int?) {
        if (tint != null) remember(PREF_TINT, tint)
        iconOption(PREF_TINTED, tint != null, { it.copy(aospTint = tint) }, ::refreshPreview)
    }

    fun setFullConversion(enabled: Boolean) =
        iconOption(PREF_FULL, enabled, { it.copy(fullConversion = enabled) }) { ui.value.icons.selected?.let(::select) }

    /** The live pack's options change at once when that pack is the one in use. */
    private fun pushPackOptions() {
        val icons = ui.value.icons
        val pack = icons.selected ?: return
        if (icons.source != IconSource.PACK || activePack() != pack.packageName) return
        packOptionsWrite?.cancel()
        packOptionsWrite = viewModelScope.launch {
            delay(PACK_OPTIONS_SETTLE_MS)
            val result = withContext(Dispatchers.IO) { root.setLiveIconPackOptions(icons.autoRecolor, icons.replaceIconBackground) }
            if (!result.success) fail(result.message)
        }
    }

    /** The look as it was asked for; a preview counts only while the look is still the same. */
    private fun IconPackState.look() = listOf(source, paletteHue, paletteTone, aospTint, aospInverted, aospScale)

    private fun refreshPreview() {
        val asked = ui.value.icons
        if (asked.source != IconSource.PALETTE && asked.source != IconSource.AOSP_THEMED) return
        background({
            if (asked.source == IconSource.PALETTE) converter.previewPalette(hueColor(asked.paletteHue), asked.paletteTone)
            else converter.previewThemed(asked.aospTint, asked.aospInverted, asked.aospScale)
        }) { coverage ->
            icons { if (it.look() == asked.look()) it.copy(coverage = coverage, loading = false) else it }
        }
    }

    fun applyIcons() {
        val asked = ui.value.icons
        icons { it.copy(applying = true, progress = 0f) }
        background({ installIcons(asked) }) { result ->
            icons { it.copy(applying = false, progress = if (result.success) 1f else 0f) }
            report(result, t("Значки применены", "Icons applied"))
            if (result.success && asked.source == IconSource.PACK) refreshValues()
        }
    }

    private fun installIcons(asked: IconPackState): RootResult = when (asked.source) {
        IconSource.SYSTEM -> root.resetIcons()
        IconSource.PACK -> asked.selected?.let { root.applyIconPack(it.packageName, asked.autoRecolor, asked.replaceIconBackground) }
            ?: RootResult(false, t("Набор не выбран", "No icon pack selected"))
        IconSource.PALETTE, IconSource.AOSP_THEMED -> runCatching {
            val result = if (asked.source == IconSource.PALETTE) converter.buildPalette(hueColor(asked.paletteHue), asked.paletteTone, ::showProgress)
            else converter.buildThemed(asked.aospTint, asked.aospInverted, asked.aospScale, ::showProgress)
            root.apply(result, asked.aospTint.takeIf { asked.source == IconSource.AOSP_THEMED })
        }.getOrElse { RootResult(false, t("Не удалось собрать значки", "Conversion failed")) }
    }

    private fun showProgress(done: Int, total: Int) = icons { it.copy(progress = if (total > 0) done.toFloat() / total else 0f) }

    private fun hueColor(hue: Float): Int = Color.HSVToColor(floatArrayOf(hue, 0.92f, 1f))

    private companion object {
        const val SLIDER_SETTLE_MS = 250L
        const val PACK_OPTIONS_SETTLE_MS = 150L
        const val PREF_INTRO_SEEN = "intro_seen"
        const val PREF_THEME = "app_theme_mode"
        const val PREF_MONET = "monet_colors"
        const val PREF_SCALE = "ui_scale"
        const val PREF_FULL = "full_conversion"
        const val PREF_RECOLOR = "auto_recolor"
        const val PREF_BACKGROUND = "replace_icon_background"
        const val PREF_HUE = "palette_hue"
        const val PREF_TONE = "palette_tone"
        const val PREF_TINTED = "aosp_filter"
        const val PREF_TINT = "aosp_tint"
        const val PREF_INVERTED = "aosp_inverted"
        const val PREF_AOSP_SCALE = "aosp_scale"
    }
}
