package com.mardous.booming.ui.screen.player.cover

import android.os.Bundle
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.fragment.app.Fragment
import com.mardous.booming.MainActivity
import com.mardous.booming.R
import com.mardous.booming.extensions.currentFragment
import com.mardous.booming.ui.component.base.goToDestination
import com.mardous.booming.ui.screen.lyrics.CoverLyricsScreen
import com.mardous.booming.ui.screen.lyrics.LyricsFragment
import com.mardous.booming.ui.screen.lyrics.LyricsViewModel
import com.mardous.booming.ui.screen.player.PlayerViewModel
import com.mardous.booming.ui.theme.BoomingMusicTheme
import org.koin.androidx.viewmodel.ext.android.activityViewModel
import kotlin.math.abs

class CoverLyricsFragment : Fragment() {

    private val lyricsViewModel: LyricsViewModel by activityViewModel()
    private val playerViewModel: PlayerViewModel by activityViewModel()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val ctx = requireContext()
        val viewConfig = ViewConfiguration.get(ctx)
        val touchSlop = viewConfig.scaledTouchSlop
        val minFlingVelocity = viewConfig.scaledMinimumFlingVelocity
        val dismissDistancePx = (48f * ctx.resources.displayMetrics.density)

        val root = object : FrameLayout(ctx) {
            private var downX = 0f
            private var downY = 0f
            private var horizontalDragActive = false
            private var velocityTracker: VelocityTracker? = null

            override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = ev.rawX
                        downY = ev.rawY
                        horizontalDragActive = false
                        velocityTracker?.recycle()
                        velocityTracker = VelocityTracker.obtain().apply { addMovement(ev) }
                    }

                    MotionEvent.ACTION_MOVE -> {
                        velocityTracker?.addMovement(ev)
                        val dx = ev.rawX - downX
                        val dy = ev.rawY - downY
                        if (!horizontalDragActive &&
                            abs(dx) > touchSlop &&
                            abs(dx) > abs(dy) * 1.1f
                        ) {
                            horizontalDragActive = true
                            // Prevent ViewPager underneath (track skip) or parent sheet from stealing horizontal swipe.
                            parent?.requestDisallowInterceptTouchEvent(true)
                        }
                    }

                    MotionEvent.ACTION_UP -> {
                        velocityTracker?.let { vt ->
                            vt.addMovement(ev)
                            vt.computeCurrentVelocity(1000)
                        }
                        val dx = ev.rawX - downX
                        val vx = velocityTracker?.xVelocity ?: 0f
                        val shouldDismiss = horizontalDragActive && (
                            abs(dx) >= dismissDistancePx ||
                                (abs(vx) >= minFlingVelocity && abs(dx) > touchSlop)
                        )
                        parent?.requestDisallowInterceptTouchEvent(false)
                        velocityTracker?.recycle()
                        velocityTracker = null
                        horizontalDragActive = false
                        if (shouldDismiss) {
                            val cancelEvent = MotionEvent.obtain(ev).apply {
                                action = MotionEvent.ACTION_CANCEL
                            }
                            super.dispatchTouchEvent(cancelEvent)
                            cancelEvent.recycle()
                            (parentFragment as? CoverPagerFragment)?.hideLyrics(true)
                            return true
                        }
                    }

                    MotionEvent.ACTION_CANCEL -> {
                        parent?.requestDisallowInterceptTouchEvent(false)
                        velocityTracker?.recycle()
                        velocityTracker = null
                        horizontalDragActive = false
                    }
                }
                return super.dispatchTouchEvent(ev)
            }
        }

        val composeView = ComposeView(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setViewCompositionStrategy(
                ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed
            )
            setContent {
                BoomingMusicTheme {
                    CoverLyricsScreen(
                        lyricsViewModel,
                        playerViewModel,
                        onExpandClick = {
                            if (currentFragment(R.id.fragment_container) is LyricsFragment) {
                                (activity as? MainActivity)?.collapsePanel()
                            } else {
                                goToDestination(requireActivity(), R.id.nav_lyrics)
                            }
                        }
                    )
                }
            }
        }

        root.layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        root.addView(composeView)
        return root
    }
}
