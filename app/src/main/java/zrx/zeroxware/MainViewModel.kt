package zrx.zeroxware

import android.app.Application
import android.graphics.Color
import android.net.Uri
import android.provider.Settings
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

data class IconPackState(
    val packs: List<IconPack> = emptyList(),
    val source: IconSource = IconSource.SYSTEM,
    val selected: IconPack? = null,
    val coverage: Coverage? = null,
    val loading: Boolean = true,
    val applying: Boolean = false,
    val progress: Float = 0f,
    val fullConversion: Boolean = false,
    val autoRecolor: Boolean = true,
    val replaceIconBackground: Boolean = false,
    val paletteHue: Float = 258f,
    val paletteTone: Float = 0.62f,
    val aospTint: Int? = 0xFFA5C8E8.toInt(),
    val aospInverted: Boolean = false,
    val aospScale: Float = 1f
)

data class UiState(
    val values: Values = emptyMap(),
    val pendingRestart: Set<Restart> = emptySet(),
    val restarting: Restart? = null,
    val root: Boolean? = null,
    val moduleActive: Boolean? = null,
    val scopeStatus: String = "",
    val grantedScope: List<String> = emptyList(),
    val predictiveBack: Boolean = false,
    /** Last result line; [success] says how to colour it, null while a root call runs. */
    val message: String? = null,
    val success: Boolean? = null,
    val icons: IconPackState = IconPackState(),
    val appThemeMode: Int = 0,
    val monetColors: Boolean = false,
    val uiScale: Float = 100f,
    val language: String = AppLanguage.current,
    val showIntro: Boolean = true,
    val hookStatus: HookStatus? = null,
    val hookStatusLoading: Boolean = false
)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val engine = IconPackEngine(application)
    private val installer = RootThemeInstaller(application)
    private val preferences = application.getSharedPreferences("settings", 0)
    private val pending = mutableMapOf<String, Job>()
    private var iconOptionsJob: Job? = null

    private val mutableState = MutableStateFlow(
        UiState(
            values = readValues(),
            icons = IconPackState(
                fullConversion = preferences.getBoolean("full_conversion", false),
                autoRecolor = preferences.getBoolean("auto_recolor", true),
                replaceIconBackground = preferences.getBoolean("replace_icon_background", false),
                paletteHue = preferences.getFloat("palette_hue", 258f),
                paletteTone = preferences.getFloat("palette_tone", 0.62f),
                aospTint = if (preferences.getBoolean("aosp_filter", true)) preferences.getInt("aosp_tint", 0xFFA5C8E8.toInt()) else null,
                aospInverted = preferences.getBoolean("aosp_inverted", false),
                aospScale = preferences.getFloat("aosp_scale", 1f)
            ),
            appThemeMode = preferences.getInt("app_theme_mode", 0),
            monetColors = preferences.getBoolean("monet_colors", false),
            uiScale = preferences.getFloat("ui_scale", 100f),
            showIntro = !preferences.getBoolean("intro_seen", false)
        )
    )
    val state: StateFlow<UiState> = mutableState.asStateFlow()

    init {
        viewModelScope.launch {
            LsposedScopeSync.state.collect { scope ->
                mutableState.update { it.copy(moduleActive = scope.connected, scopeStatus = scope.message, grantedScope = scope.granted) }
            }
        }
        refreshPredictiveBack()
        if (!mutableState.value.showIntro) checkRoot()
        reloadIconPacks()
    }

    private fun readValues(): Values {
        val resolver = getApplication<Application>().contentResolver
        return FeatureCatalog.keys.associateWith { Settings.Global.getString(resolver, it) }
    }

    fun refreshValues() = mutableState.update { it.copy(values = readValues()) }

    /** Writes [option] = [value]; sliders call this per frame, so the root write waits for the value to settle. */
    fun set(option: Option, value: String) {
        mutableState.update { it.copy(values = it.values + (option.key to value)) }
        pending[option.key]?.cancel()
        pending[option.key] = viewModelScope.launch {
            if (option is SliderOption) delay(250)
            val extra = (option as? SwitchOption)?.extra?.invoke(value == "1").orEmpty()
            val result = withContext(Dispatchers.IO) { installer.put(option.key, value, extra) }
            mutableState.update {
                if (!result.success) it.copy(message = result.message, success = false, values = it.values + (option.key to readValues()[option.key]))
                else it.copy(pendingRestart = option.restart?.let { r -> it.pendingRestart + r } ?: it.pendingRestart)
            }
        }
    }

    /** Writes a list setting edited by a block (exclusions); it has no catalog option of its own. */
    fun setRaw(key: String, value: String) {
        mutableState.update { it.copy(values = it.values + (key to value)) }
        pending[key]?.cancel()
        pending[key] = viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { installer.putList(key, value) }
            if (!result.success) mutableState.update { it.copy(message = result.message, success = false, values = it.values + (key to readValues()[key])) }
        }
    }

    fun loadHookStatus() {
        viewModelScope.launch {
            mutableState.update { it.copy(hookStatusLoading = true) }
            val result = withContext(Dispatchers.IO) { installer.hookLogs() }
            val status = if (result.success || result.message.contains("@@ ")) HookStatus.parse(result.message)
            else HookStatus(emptyList(), result.message)
            mutableState.update { it.copy(hookStatus = status, hookStatusLoading = false) }
        }
    }

    fun exportSettings(uri: Uri) {
        viewModelScope.launch {
            val app = getApplication<Application>()
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val listing = installer.globalSettings()
                    check(listing.success) { listing.message }
                    val text = SettingsBackup.export(SettingsBackup.parseGlobal(listing.message), preferences)
                    app.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(text.toByteArray()) }
                    SettingsBackup.parseGlobal(listing.message).size
                }
            }
            mutableState.update {
                result.fold(
                    { count -> it.copy(message = t("Сохранено настроек: $count", "Saved $count settings"), success = true) },
                    { error -> it.copy(message = error.message ?: "Export failed", success = false) }
                )
            }
        }
    }

    fun importSettings(uri: Uri) {
        viewModelScope.launch {
            val app = getApplication<Application>()
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val text = app.contentResolver.openInputStream(uri)!!.use { it.readBytes().decodeToString() }
                    val parsed = SettingsBackup.parse(text)
                    val written = installer.importGlobal(SettingsBackup.importCommand(parsed.global))
                    check(written.success) { written.message }
                    parsed.prefs?.let { SettingsBackup.restorePreferences(it, preferences) }
                    parsed.global.size
                }
            }
            mutableState.update {
                result.fold(
                    { count -> it.copy(values = readValues(), pendingRestart = it.pendingRestart + Restart.LAUNCHER + Restart.SYSTEMUI,
                        message = t("Загружено настроек: $count", "Loaded $count settings"), success = true) },
                    { error -> it.copy(message = error.message ?: "Import failed", success = false) }
                )
            }
        }
    }

    fun restart(target: Restart) {
        viewModelScope.launch {
            mutableState.update { it.copy(restarting = target) }
            val result = withContext(Dispatchers.IO) { installer.restart(target) }
            mutableState.update {
                it.copy(restarting = null, pendingRestart = if (result.success) it.pendingRestart - target else it.pendingRestart,
                    message = if (result.success) t("${target.title} перезапущен", "${target.title} restarted") else result.message, success = result.success)
            }
        }
    }

    /** Crops [uri] to the About phone banner and installs it; the preview reads the app's own copy. */
    fun setAboutBanner(uri: Uri) {
        viewModelScope.launch {
            mutableState.update { it.copy(message = t("Ставлю картинку в «О телефоне»…", "Setting the About phone picture…"), success = null) }
            val app = getApplication<Application>()
            val result = withContext(Dispatchers.IO) {
                runCatching { AboutBannerPicture.prepare(app, uri) }.fold({ file ->
                    installer.installAboutBanner(file, System.currentTimeMillis() / 1000)
                        .also { AboutBannerPicture.commit(app, file, it.success) }
                }, { RootResult(false, it.message ?: it.toString()) })
            }
            refreshValues()
            mutableState.update {
                it.copy(message = if (result.success) t("Картинка установлена: откройте «О телефоне»", "Picture set: open About phone") else result.message, success = result.success)
            }
        }
    }

    /** Writes the About phone spec texts and restarts Settings; an empty text keeps vivo's. */
    fun setAboutSpecs(texts: Map<String, String>) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { installer.setAboutSpecs(texts.mapValues { AboutSpecs.encode(it.value.trim()) }) }
            refreshValues()
            // A write that "succeeded" but left the keys empty must not look applied.
            val written = texts.filterValues { it.isNotBlank() }.keys.all { !mutableState.value.values[it].isNullOrEmpty() }
            mutableState.update {
                it.copy(message = when {
                    !result.success -> result.message
                    !written -> t("Root ответил, но характеристики не записались", "Root answered but the specs were not written")
                    else -> t("Характеристики применены: откройте «О телефоне»", "Specs applied: open About phone")
                }, success = result.success && written)
            }
        }
    }

    fun resetAboutBanner() {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { installer.resetAboutBanner() }
            if (result.success) AboutBannerPicture.local(getApplication()).delete()
            refreshValues()
            mutableState.update {
                it.copy(message = if (result.success) t("Вернул баннер OriginOS", "OriginOS banner restored") else result.message, success = result.success)
            }
        }
    }

    fun dismissMessage() = mutableState.update { it.copy(message = null, success = null) }

    fun requestVectorScope() = LsposedScopeSync.requestAgain()

    fun checkRoot() {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { installer.check() }
            mutableState.update { it.copy(root = result.success) }
        }
    }

    fun refreshPredictiveBack() {
        viewModelScope.launch {
            val value = withContext(Dispatchers.IO) { PredictiveBack.read() }
            if (value != null) mutableState.update { it.copy(predictiveBack = value) }
            // Older versions did not remember the choice: take it from the property once.
            if (value != null && Settings.Global.getString(getApplication<Application>().contentResolver, "zeroxware_predictive_back") == null) {
                withContext(Dispatchers.IO) { PredictiveBack.remember(getApplication(), value) }
            }
        }
    }

    fun setPredictiveBack(enabled: Boolean) {
        mutableState.update { it.copy(predictiveBack = enabled) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                PredictiveBack.set(enabled).also { if (it.success) PredictiveBack.remember(getApplication(), enabled) }
            }
            val actual = withContext(Dispatchers.IO) { PredictiveBack.read() }
            mutableState.update { it.copy(predictiveBack = actual ?: !enabled, message = if (result.success) null else result.message, success = result.success.takeIf { s -> !s }) }
        }
    }

    // ------------------------------------------------------------------ app preferences

    fun acceptIntro() {
        preferences.edit().putBoolean("intro_seen", true).apply()
        mutableState.update { it.copy(showIntro = false) }
        checkRoot()
        LsposedScopeSync.requestAgain()
    }

    fun setAppThemeMode(value: Int) {
        preferences.edit().putInt("app_theme_mode", value.coerceIn(0, 2)).apply()
        mutableState.update { it.copy(appThemeMode = value.coerceIn(0, 2)) }
    }

    fun setMonetColors(enabled: Boolean) {
        preferences.edit().putBoolean("monet_colors", enabled).apply()
        mutableState.update { it.copy(monetColors = enabled) }
    }

    fun setUiScale(value: Float) {
        preferences.edit().putFloat("ui_scale", value.coerceIn(85f, 120f)).apply()
        mutableState.update { it.copy(uiScale = value.coerceIn(85f, 120f)) }
    }

    fun setLanguage(language: String) {
        AppLanguage.set(getApplication(), language)
        mutableState.update { it.copy(language = language) }
    }

    // ------------------------------------------------------------------ icon packs

    private fun icons(change: (IconPackState) -> IconPackState) = mutableState.update { it.copy(icons = change(it.icons)) }

    fun reloadIconPacks() {
        viewModelScope.launch {
            icons { it.copy(loading = true) }
            val packs = withContext(Dispatchers.IO) { engine.findPacks() }
            val active = packs.firstOrNull { it.packageName == Settings.Global.getString(getApplication<Application>().contentResolver, LauncherIconPack.SETTING_PACK) }
            icons { it.copy(packs = packs, source = if (active != null) IconSource.PACK else IconSource.SYSTEM, selected = active, coverage = null, loading = false) }
        }
    }

    fun selectSystem() = icons { it.copy(source = IconSource.SYSTEM, selected = null, coverage = null, loading = false) }

    fun selectPalette() {
        icons { it.copy(source = IconSource.PALETTE, selected = null, loading = true) }
        refreshPreview()
    }

    fun selectAospThemed() {
        icons { it.copy(source = IconSource.AOSP_THEMED, selected = null, loading = true) }
        refreshPreview()
    }

    fun select(pack: IconPack) {
        icons { it.copy(source = IconSource.PACK, selected = pack, coverage = null, loading = true) }
        viewModelScope.launch {
            val coverage = runCatching { withContext(Dispatchers.IO) { engine.coverage(pack, mutableState.value.icons.fullConversion) } }.getOrNull()
            icons { if (it.selected == pack) it.copy(coverage = coverage, loading = false) else it }
        }
    }

    fun setPaletteHue(hue: Float) { preferences.edit().putFloat("palette_hue", hue).apply(); icons { it.copy(paletteHue = hue) }; refreshPreview() }
    fun setPaletteTone(tone: Float) { preferences.edit().putFloat("palette_tone", tone).apply(); icons { it.copy(paletteTone = tone) }; refreshPreview() }
    fun setAospTint(tint: Int?) {
        preferences.edit().putBoolean("aosp_filter", tint != null).apply { if (tint != null) putInt("aosp_tint", tint) }.apply()
        icons { it.copy(aospTint = tint) }; refreshPreview()
    }
    fun setAospInverted(enabled: Boolean) { preferences.edit().putBoolean("aosp_inverted", enabled).apply(); icons { it.copy(aospInverted = enabled) }; refreshPreview() }
    fun setAospScale(scale: Float) { preferences.edit().putFloat("aosp_scale", scale).apply(); icons { it.copy(aospScale = scale) }; refreshPreview() }
    fun setFullConversion(enabled: Boolean) {
        preferences.edit().putBoolean("full_conversion", enabled).apply()
        icons { it.copy(fullConversion = enabled) }
        mutableState.value.icons.selected?.let(::select)
    }
    fun setAutoRecolor(enabled: Boolean) { preferences.edit().putBoolean("auto_recolor", enabled).apply(); icons { it.copy(autoRecolor = enabled) }; updateLivePackOptions() }
    fun setReplaceIconBackground(enabled: Boolean) { preferences.edit().putBoolean("replace_icon_background", enabled).apply(); icons { it.copy(replaceIconBackground = enabled) }; updateLivePackOptions() }

    private fun updateLivePackOptions() {
        val icons = mutableState.value.icons
        val pack = icons.selected ?: return
        if (icons.source != IconSource.PACK || Settings.Global.getString(getApplication<Application>().contentResolver, LauncherIconPack.SETTING_PACK) != pack.packageName) return
        iconOptionsJob?.cancel()
        iconOptionsJob = viewModelScope.launch {
            delay(150)
            val result = withContext(Dispatchers.IO) { installer.setLiveIconPackOptions(icons.autoRecolor, icons.replaceIconBackground) }
            if (!result.success) mutableState.update { it.copy(message = result.message, success = false) }
        }
    }

    private fun refreshPreview() {
        val snapshot = mutableState.value.icons
        if (snapshot.source != IconSource.PALETTE && snapshot.source != IconSource.AOSP_THEMED) return
        viewModelScope.launch {
            val coverage = withContext(Dispatchers.IO) {
                if (snapshot.source == IconSource.PALETTE) engine.paletteCoverage(paletteColor(snapshot.paletteHue), snapshot.paletteTone)
                else engine.aospThemedCoverage(snapshot.aospTint, snapshot.aospInverted, snapshot.aospScale)
            }
            icons { if (it.source == snapshot.source && it.paletteHue == snapshot.paletteHue && it.paletteTone == snapshot.paletteTone &&
                it.aospTint == snapshot.aospTint && it.aospInverted == snapshot.aospInverted && it.aospScale == snapshot.aospScale) it.copy(coverage = coverage, loading = false) else it }
        }
    }

    fun applyIcons() {
        viewModelScope.launch {
            val snapshot = mutableState.value.icons
            icons { it.copy(applying = true, progress = 0f) }
            val result = withContext(Dispatchers.IO) {
                when (snapshot.source) {
                    IconSource.PACK -> snapshot.selected?.let { installer.applyIconPack(it.packageName, snapshot.autoRecolor, snapshot.replaceIconBackground) }
                        ?: RootResult(false, t("Набор не выбран", "No icon pack selected"))
                    IconSource.SYSTEM -> installer.resetIcons()
                    else -> runCatching {
                        val conversion = if (snapshot.source == IconSource.PALETTE) engine.convertPalette(paletteColor(snapshot.paletteHue), snapshot.paletteTone, ::updateProgress)
                            else engine.convertAospThemed(snapshot.aospTint, snapshot.aospInverted, snapshot.aospScale, ::updateProgress)
                        installer.apply(conversion, if (snapshot.source == IconSource.AOSP_THEMED) snapshot.aospTint else null)
                    }.getOrElse { RootResult(false, t("Не удалось собрать значки", "Conversion failed")) }
                }
            }
            icons { it.copy(applying = false, progress = if (result.success) 1f else 0f) }
            mutableState.update { it.copy(message = if (result.success) t("Значки применены", "Icons applied") else result.message, success = result.success) }
            if (result.success && snapshot.source == IconSource.PACK) refreshValues()
        }
    }

    private fun updateProgress(current: Int, total: Int) = icons { it.copy(progress = if (total == 0) 0f else current.toFloat() / total) }

    private fun paletteColor(hue: Float): Int = Color.HSVToColor(floatArrayOf(hue, 0.92f, 1f))
}
