package zrx.zeroxware

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val model: MainViewModel = viewModel()
            val state by model.state.collectAsStateWithLifecycle()
            val dark = when (state.appThemeMode) { 1 -> true; 2 -> false; else -> isSystemInDarkTheme() }
            LaunchedEffect(dark) {
                val bar = if (dark) SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                    else SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
                enableEdgeToEdge(bar, bar)
            }
            val density = LocalDensity.current
            val scale = (state.uiScale / 100f).coerceIn(0.85f, 1.2f)
            CompositionLocalProvider(LocalDensity provides Density(density.density * scale, density.fontScale)) {
                ZeroXTheme(dark, state.monetColors) {
                    Box(Modifier.fillMaxSize()) {
                        ZrxApp(state, model)
                        AnimatedVisibility(state.showIntro, enter = fadeIn(), exit = fadeOut(tween(450))) {
                            IntroScreen(state, model)
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Settings the module or the Pop Out editor wrote while the app was away.
        runCatching { androidx.lifecycle.ViewModelProvider(this)[MainViewModel::class.java].refreshValues() }
    }
}
