package io.opendroid.app.state

import android.content.Context
import android.graphics.Bitmap
import io.opendroid.app.ui.DisplayPreferences
import io.opendroid.app.ui.theme.ThemeMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Manages persisted UI preferences (theme, immersive display overlay settings) and
 * in-memory display thumbnail snapshots per instance.
 */
internal class AppPreferencesStore(context: Context) {
    private val prefs = context.getSharedPreferences("opendroid_ui", Context.MODE_PRIVATE)

    private val _themeMode = MutableStateFlow(ThemeMode.fromKey(prefs.getString("theme_mode", null)))
    val themeMode: StateFlow<ThemeMode> = _themeMode.asStateFlow()

    private val _displayPreferences = MutableStateFlow(
        DisplayPreferences(
            edgeHandleEnabled = prefs.getBoolean("display_edge_handle", true),
            avoidCutout = prefs.getBoolean("display_avoid_cutout", false),
            keepScreenOn = prefs.getBoolean("display_keep_screen_on", true),
            edgeHandleOnRight = prefs.getBoolean("display_edge_on_right", true),
            edgeHandleYFraction = prefs.getFloat("display_edge_y_fraction", 0.50f).coerceIn(0.15f, 0.82f),
            seenFullscreenGuide = prefs.getBoolean("display_seen_guide", false),
        ),
    )
    val displayPreferences: StateFlow<DisplayPreferences> = _displayPreferences.asStateFlow()

    private val _displaySnapshots = MutableStateFlow<Map<String, Bitmap>>(emptyMap())
    val displaySnapshots: StateFlow<Map<String, Bitmap>> = _displaySnapshots.asStateFlow()

    fun setThemeMode(mode: ThemeMode) {
        _themeMode.value = mode
        prefs.edit().putString("theme_mode", mode.key).apply()
    }

    fun updateDisplayPreferences(transform: (DisplayPreferences) -> DisplayPreferences) {
        val next = transform(_displayPreferences.value).let {
            it.copy(edgeHandleYFraction = it.edgeHandleYFraction.coerceIn(0.15f, 0.82f))
        }
        _displayPreferences.value = next
        prefs.edit()
            .putBoolean("display_edge_handle", next.edgeHandleEnabled)
            .putBoolean("display_avoid_cutout", next.avoidCutout)
            .putBoolean("display_keep_screen_on", next.keepScreenOn)
            .putBoolean("display_edge_on_right", next.edgeHandleOnRight)
            .putFloat("display_edge_y_fraction", next.edgeHandleYFraction)
            .putBoolean("display_seen_guide", next.seenFullscreenGuide)
            .apply()
    }

    fun markFullscreenGuideSeen() {
        if (!_displayPreferences.value.seenFullscreenGuide) {
            updateDisplayPreferences { it.copy(seenFullscreenGuide = true) }
        }
    }

    fun saveDisplaySnapshot(instanceId: String, bitmap: Bitmap?) {
        if (bitmap == null) return
        _displaySnapshots.value = _displaySnapshots.value + (instanceId to bitmap)
    }

    fun clearDisplaySnapshot(instanceId: String) {
        if (instanceId in _displaySnapshots.value) {
            _displaySnapshots.value = _displaySnapshots.value - instanceId
        }
    }
}
