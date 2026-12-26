/*
 * Copyright (c) 2024 Christians Martínez Alvarado
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package com.mardous.booming.ui.screen.player.styles.defaultstyle

import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.ImageView
import kotlin.math.max
import kotlin.math.roundToInt
import androidx.appcompat.widget.Toolbar
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsCompat.Type
import androidx.core.view.isInvisible
import androidx.core.view.updatePadding
import com.google.android.material.slider.Slider
import com.mardous.booming.MainActivity
import com.mardous.booming.R
import com.mardous.booming.core.model.action.NowPlayingAction
import com.mardous.booming.core.model.player.PlayerColorScheme
import com.mardous.booming.core.model.player.PlayerColorSchemeMode
import com.mardous.booming.core.model.player.PlayerTintTarget
import com.mardous.booming.core.model.player.surfaceTintTarget
import com.mardous.booming.core.model.player.tintTarget
import com.mardous.booming.core.model.theme.NowPlayingScreen
import com.mardous.booming.databinding.FragmentDefaultPlayerBinding
import com.mardous.booming.extensions.currentFragment
import com.mardous.booming.extensions.launchAndRepeatWithViewLifecycle
import com.mardous.booming.extensions.whichFragment
import com.mardous.booming.playback.dsp.NativeDspRepository
import com.mardous.booming.ui.component.base.AbsPlayerControlsFragment
import com.mardous.booming.ui.component.base.AbsPlayerFragment
import com.mardous.booming.ui.component.base.goToDestination
import com.mardous.booming.ui.screen.dsp.NativeDspFragment
import com.mardous.booming.util.BLEND_DIAGONAL
import com.mardous.booming.util.BLEND_LINEAR_TB
import com.mardous.booming.util.BLEND_OFF
import com.mardous.booming.util.BLEND_RADIAL
import com.mardous.booming.util.BLEND_SOFT_MULTIPLY
import com.mardous.booming.util.DISPLAY_NEXT_SONG
import com.mardous.booming.util.PLAYER_BLUR_BLEND_MODE
import com.mardous.booming.util.PLAYER_BLUR_SCRIM_OPACITY
import com.mardous.booming.util.Preferences
import org.koin.android.ext.android.inject

/**
 * @author Christians M. A. (mardous)
 */
class DefaultPlayerFragment : AbsPlayerFragment(R.layout.fragment_default_player),
    SharedPreferences.OnSharedPreferenceChangeListener {

    private var _binding: FragmentDefaultPlayerBinding? = null
    private val binding get() = _binding!!

    private val nativeDspRepository: NativeDspRepository by inject()

    private lateinit var controlsFragment: DefaultPlayerControlsFragment

    override val playerControlsFragment: AbsPlayerControlsFragment
        get() = controlsFragment

    override val colorSchemeMode: PlayerColorSchemeMode
        get() = Preferences.getNowPlayingColorSchemeMode(NowPlayingScreen.Default)

    override val playerToolbar: Toolbar
        get() = binding.toolbar

    override val blurView: ImageView
        get() = binding.blur

    private var primaryControlColor: Int = 0
    private var currentSurfaceColor: Int = 0
    private var isDraggingVolume: Boolean = false
    private var lastNonZeroVolumePos: Float = 1.0f
    private var lastScrimKey: String? = null

    private val blurLayoutChangeListener =
        View.OnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if ((right - left) != (oldRight - oldLeft) || (bottom - top) != (oldBottom - oldTop)) {
                if (Preferences.playerBlurBlendMode == BLEND_RADIAL) {
                    applyBlurScrim()
                }
            }
        }

    private val uiHandler = Handler(Looper.getMainLooper())
    private val hideVolumeHintRunnable = Runnable {
        _binding?.volumeDbHint?.isInvisible = true
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        _binding = FragmentDefaultPlayerBinding.bind(view)
        setupToolbar()
        setupDspControls()
        applyBlurScrim()
        _binding?.blur?.addOnLayoutChangeListener(blurLayoutChangeListener)
        inflateMenuInView(playerToolbar)
        ViewCompat.setOnApplyWindowInsetsListener(view) { v: View, insets: WindowInsetsCompat ->
            val systemBars = insets.getInsets(Type.systemBars())
            v.updatePadding(top = systemBars.top, bottom = systemBars.bottom)
            val displayCutout = insets.getInsets(Type.displayCutout())
            v.updatePadding(left = displayCutout.left, right = displayCutout.right)
            WindowInsetsCompat.CONSUMED
        }
        viewLifecycleOwner.launchAndRepeatWithViewLifecycle {
            nativeDspRepository.settings.collect { settings ->
                val pos = settings.masterVolumePos.coerceIn(0f, 1f)
                if (pos > 0.001f) {
                    lastNonZeroVolumePos = pos
                }
                if (!isDraggingVolume) {
                    _binding?.inAppVolumeSlider?.value = pos
                }
                updateVolumeIcon(pos)
            }
        }
        Preferences.registerOnSharedPreferenceChangeListener(this)
    }

    private fun setupToolbar() {
        playerToolbar.setNavigationOnClickListener {
            onQuickActionEvent(NowPlayingAction.SoundSettings)
        }
    }

    private fun setupDspControls() {
        binding.dspButton?.apply {
            isClickable = true
            isFocusable = true
            setOnClickListener {
                if (currentFragment(R.id.fragment_container) is NativeDspFragment) {
                    (activity as? MainActivity)?.collapsePanel()
                } else {
                    goToDestination(
                        activity = requireActivity(),
                        destinationId = R.id.nav_native_dsp
                    )
                }
            }
        }

        val initialPos = nativeDspRepository.settings.value.masterVolumePos.coerceIn(0f, 1f)
        if (initialPos > 0.001f) {
            lastNonZeroVolumePos = initialPos
        }
        binding.inAppVolumeSlider?.apply {
            value = initialPos
            addOnChangeListener { _, value, fromUser ->
                if (fromUser) {
                    val pos = value.coerceIn(0f, 1f)
                    if (pos > 0.001f) {
                        lastNonZeroVolumePos = pos
                    }
                    nativeDspRepository.setMasterVolumePositionImmediate(pos)
                    updateVolumeIcon(pos)
                    showVolumeDbHint(pos, autoHide = false)
                }
            }
            addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
                override fun onStartTrackingTouch(slider: Slider) {
                    isDraggingVolume = true
                    slider.parent?.requestDisallowInterceptTouchEvent(true)
                    showVolumeDbHint(slider.value, autoHide = false)
                }

                override fun onStopTrackingTouch(slider: Slider) {
                    isDraggingVolume = false
                    slider.parent?.requestDisallowInterceptTouchEvent(false)
                    val pos = slider.value.coerceIn(0f, 1f)
                    if (pos > 0.001f) {
                        lastNonZeroVolumePos = pos
                    }
                    nativeDspRepository.setMasterVolumePosition(pos)
                    updateVolumeIcon(pos)
                    showVolumeDbHint(pos, autoHide = true)
                }
            })
        }
        updateVolumeIcon(initialPos)

        binding.volumeIconButton?.apply {
            setOnClickListener {
                val currentPos = binding.inAppVolumeSlider?.value ?: lastNonZeroVolumePos
                val targetPos = if (currentPos > 0.001f) {
                    lastNonZeroVolumePos = currentPos
                    0f
                } else {
                    lastNonZeroVolumePos.coerceIn(0.05f, 1f)
                }
                binding.inAppVolumeSlider?.value = targetPos
                nativeDspRepository.setMasterVolumePosition(targetPos)
                updateVolumeIcon(targetPos)
                showVolumeDbHint(targetPos, autoHide = true)
            }
            setOnLongClickListener {
                onQuickActionEvent(NowPlayingAction.SoundSettings)
            }
        }
    }

    private fun updateVolumeIcon(pos: Float) {
        val iconRes = when {
            pos <= 0.001f -> R.drawable.ic_volume_off_24dp
            else -> R.drawable.ic_volume_up_24dp
        }
        _binding?.volumeIconButton?.setImageResource(iconRes)
    }

    private fun showVolumeDbHint(pos: Float, autoHide: Boolean) {
        val hintView = _binding?.volumeDbHint ?: return
        uiHandler.removeCallbacks(hideVolumeHintRunnable)
        hintView.text = NativeDspRepository.volumePositionToDbLabel(pos)
        hintView.isInvisible = false
        if (autoHide) {
            uiHandler.postDelayed(hideVolumeHintRunnable, VOLUME_HINT_HIDE_DELAY_MS)
        }
    }

    private fun applyBlurScrim() {
        val blur = _binding?.blur ?: return
        val opacity = Preferences.playerBlurScrimOpacity.coerceIn(0, 100) / 100f
        val mode = Preferences.playerBlurBlendMode
        val scrimAlpha = (opacity * 255f).roundToInt().coerceIn(0, 255)
        val surfaceKey = if (mode == BLEND_SOFT_MULTIPLY) currentSurfaceColor else 0
        val wKey = if (mode == BLEND_RADIAL) blur.width else 0
        val hKey = if (mode == BLEND_RADIAL) blur.height else 0
        val nextKey = "$mode|$scrimAlpha|$surfaceKey|$wKey|$hKey"
        if (nextKey == lastScrimKey) return
        lastScrimKey = nextKey

        if (mode == BLEND_OFF || scrimAlpha == 0) {
            blur.clearColorFilter()
            blur.foreground = null
            return
        }

        when (mode) {
            BLEND_LINEAR_TB -> {
                blur.clearColorFilter()
                blur.foregroundTintMode = PorterDuff.Mode.SRC_IN
                blur.foreground = GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(
                        Color.argb((scrimAlpha * 0.65f).roundToInt(), 0, 0, 0),
                        Color.argb((scrimAlpha * 0.35f).roundToInt(), 0, 0, 0),
                        Color.argb(scrimAlpha, 0, 0, 0)
                    )
                )
            }

            BLEND_DIAGONAL -> {
                blur.clearColorFilter()
                blur.foregroundTintMode = PorterDuff.Mode.SRC_IN
                blur.foreground = GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    intArrayOf(
                        Color.argb((scrimAlpha * 0.55f).roundToInt(), 0, 0, 0),
                        Color.argb(scrimAlpha, 0, 0, 0)
                    )
                )
            }

            BLEND_SOFT_MULTIPLY -> {
                val baseColor = if (currentSurfaceColor != 0) currentSurfaceColor else 0xFF1A1A1A.toInt()
                val baseR = Color.red(baseColor)
                val baseG = Color.green(baseColor)
                val baseB = Color.blue(baseColor)
                val factor = opacity * 0.85f
                val mr = (255f + (baseR - 255f) * factor).roundToInt().coerceIn(0, 255)
                val mg = (255f + (baseG - 255f) * factor).roundToInt().coerceIn(0, 255)
                val mb = (255f + (baseB - 255f) * factor).roundToInt().coerceIn(0, 255)
                blur.setColorFilter(Color.rgb(mr, mg, mb), PorterDuff.Mode.MULTIPLY)
                blur.foregroundTintMode = PorterDuff.Mode.SRC_IN
                blur.foreground = GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(
                        Color.argb((scrimAlpha * 0.25f).roundToInt(), 0, 0, 0),
                        Color.argb((scrimAlpha * 0.45f).roundToInt(), 0, 0, 0)
                    )
                )
            }

            else -> {
                blur.clearColorFilter()
                blur.foregroundTintMode = PorterDuff.Mode.SRC_IN
                val maxDim = max(blur.width, blur.height)
                val fallbackRadiusPx = DEFAULT_RADIAL_RADIUS_DP * blur.resources.displayMetrics.density
                val radiusPx = if (maxDim > 0) maxDim * 0.65f else fallbackRadiusPx
                blur.foreground = GradientDrawable().apply {
                    gradientType = GradientDrawable.RADIAL_GRADIENT
                    setGradientCenter(0.5f, 0.5f)
                    gradientRadius = radiusPx
                    colors = intArrayOf(
                        Color.argb((scrimAlpha * 0.78f).roundToInt(), 0, 0, 0),
                        Color.argb(scrimAlpha, 0, 0, 0)
                    )
                }
            }
        }
    }

    override fun getTintTargets(scheme: PlayerColorScheme): List<PlayerTintTarget> {
        val oldPrimaryControlColor = primaryControlColor
        primaryControlColor = scheme.onSurfaceColor
        currentSurfaceColor = scheme.surfaceColor
        applyBlurScrim()
        val onSurfaceList = ColorStateList.valueOf(scheme.onSurfaceColor)
        binding.dspButton?.apply {
            setTextColor(scheme.onSurfaceColor)
            strokeColor = ColorStateList.valueOf(
                scheme.onSurfaceColor.let { c -> (c and 0x00FFFFFF) or 0x55000000 }
            )
        }
        binding.volumeDbHint?.setTextColor(scheme.onSurfaceColor)
        binding.volumeIconButton?.imageTintList = onSurfaceList
        binding.inAppVolumeSlider?.apply {
            thumbTintList = onSurfaceList
            trackActiveTintList = onSurfaceList
            trackInactiveTintList = ColorStateList.valueOf(
                (scheme.onSurfaceColor and 0x00FFFFFF) or 0x3D000000
            )
        }
        return mutableListOf(
            binding.root.surfaceTintTarget(scheme.surfaceColor),
            binding.toolbar.tintTarget(oldPrimaryControlColor, scheme.onSurfaceColor)
        ).also {
            it.addAll(playerControlsFragment.getTintTargets(scheme))
        }
    }

    override fun onMenuInflated(menu: Menu) {
        super.onMenuInflated(menu)
        menu.removeItem(R.id.action_sound_settings)
        menu.removeItem(R.id.action_show_lyrics)
        menu.setShowAsAction(R.id.action_favorite)
        setupQueueMenuItem(menu)
    }

    override fun onCreateChildFragments() {
        super.onCreateChildFragments()
        controlsFragment = whichFragment(R.id.playbackControlsFragment)
    }

    private fun setupQueueMenuItem(menu: Menu = playerToolbar.menu) {
        menu.findItem(R.id.action_playing_queue)?.let {
            it.isVisible = !Preferences.isShowNextSong
            it.setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
        }
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences, key: String?) {
        when (key) {
            DISPLAY_NEXT_SONG -> setupQueueMenuItem()
            PLAYER_BLUR_SCRIM_OPACITY, PLAYER_BLUR_BLEND_MODE -> applyBlurScrim()
        }
    }

    override fun onDestroyView() {
        uiHandler.removeCallbacks(hideVolumeHintRunnable)
        _binding?.blur?.removeOnLayoutChangeListener(blurLayoutChangeListener)
        lastScrimKey = null
        Preferences.unregisterOnSharedPreferenceChangeListener(this)
        super.onDestroyView()
        _binding = null
    }

    companion object {
        private const val VOLUME_HINT_HIDE_DELAY_MS = 1200L
        private const val DEFAULT_RADIAL_RADIUS_DP = 250f
    }
}
