package com.example.service

import android.accessibilityservice.AccessibilityService
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.example.data.GuardPreferencesRepository
import com.example.data.GuardSettings
import com.example.engine.GuardCommand
import com.example.engine.GuardOverlayState
import com.example.engine.InterventionType
import com.example.engine.ReelGuardEngine
import com.example.ui.components.FloatingGuardPill
import com.example.ui.components.ReelsConfirmationOverlay
import com.example.ui.theme.ReelGuardTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Privacy-first local AccessibilityService monitoring com.instagram.android.
 * Uses TYPE_ACCESSIBILITY_OVERLAY (no SYSTEM_ALERT_WINDOW needed) to render the
 * "Are you sure?" + 1–10 minute timer prompt and countdown pill directly on-device.
 */
class ReelGuardAccessibilityService : AccessibilityService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var repository: GuardPreferencesRepository
    private val engine = ReelGuardEngine()

    private var currentSettings = GuardSettings()
    private var timerJob: Job? = null
    private var toastDismissJob: Job? = null

    private var windowManager: WindowManager? = null
    private var overlayView: ComposeView? = null
    private var overlayLifecycleOwner: OverlayLifecycleOwner? = null
    private var currentOverlayMode: GuardOverlayState = GuardOverlayState.NONE

    private val overlayUiState = MutableStateFlow(OverlayUiModel())

    private data class OverlayUiModel(
        val mode: GuardOverlayState = GuardOverlayState.NONE,
        val defaultMinutes: Int = 3,
        val remainingSeconds: Int = 0,
        val statusMessage: String? = null,
    )

    override fun onServiceConnected() {
        super.onServiceConnected()
        repository = GuardPreferencesRepository(applicationContext)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        serviceScope.launch {
            repository.settingsFlow.collect { settings ->
                currentSettings = settings
                engine.updateSettings(settings)
                syncOverlayAndSnapshot()
            }
        }

        GuardRuntimeCoordinator.refreshSystemStatus(applicationContext)
        syncOverlayAndSnapshot()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !currentSettings.isGuardEnabled) return

        val packageName = event.packageName
        val rootNode = rootInActiveWindow

        if (event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
            val isSignificant = InstagramNodeAnalyzer.isSignificantScrollEvent(event)
            if (isSignificant) {
                val analysis = InstagramNodeAnalyzer.analyze(
                    rootNode = rootNode,
                    packageName = packageName,
                    wasRecentlyInDmChat = engine.isInDirectChatGraceWindow(),
                )
                // Ensure screen state is synced before checking scroll rule
                handleCommands(engine.onScreenObserved(analysis.context, analysis.reelSignature))
                handleCommands(engine.onScrollDetected(isSignificant, analysis.reelSignature))
                syncOverlayAndSnapshot()
                return
            }
        }

        val analysis = InstagramNodeAnalyzer.analyze(
            rootNode = rootNode,
            packageName = packageName,
            wasRecentlyInDmChat = engine.isInDirectChatGraceWindow(),
        )
        handleCommands(engine.onScreenObserved(analysis.context, analysis.reelSignature))
        syncOverlayAndSnapshot()
    }

    override fun onInterrupt() {
        removeOverlayWindow()
    }

    override fun onDestroy() {
        timerJob?.cancel()
        toastDismissJob?.cancel()
        removeOverlayWindow()
        GuardRuntimeCoordinator.updateFromService(
            connected = false,
            context = engine.snapshot().currentContext,
            overlayState = GuardOverlayState.NONE,
            remainingSec = 0,
            selectedMinutes = currentSettings.defaultTimerMinutes,
            banner = null,
        )
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun handleCommands(commands: List<GuardCommand>) {
        for (command in commands) {
            when (command) {
                GuardCommand.None -> Unit
                GuardCommand.ReturnToChat -> {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                }
                GuardCommand.ForceToMainPage -> {
                    performExitToMainPage()
                }
                is GuardCommand.ShowConfirmationPrompt -> {
                    // Rendered via syncOverlayAndSnapshot()
                }
                is GuardCommand.StartTimerSession -> {
                    startCountdownTimer()
                }
                is GuardCommand.ShowToastBanner -> {
                    recordIntervention(command.intervention)
                    scheduleToastDismissal()
                }
            }
        }
    }

    private fun performExitToMainPage() {
        if (currentSettings.exitToHomeScreen) {
            performGlobalAction(GLOBAL_ACTION_HOME)
        } else {
            val homeTab = InstagramNodeAnalyzer.findInstagramHomeFeedTab(rootInActiveWindow)
            val clicked = homeTab?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
            if (!clicked) {
                performGlobalAction(GLOBAL_ACTION_HOME)
            }
        }
    }

    private fun recordIntervention(intervention: InterventionType?) {
        if (intervention == null) return
        serviceScope.launch {
            when (intervention) {
                InterventionType.DM_SCROLL_BLOCKED -> repository.recordDmScrollBlocked()
                InterventionType.REELS_DECLINED -> repository.recordReelsDeclined()
                InterventionType.TIMER_EXPIRED -> repository.recordTimerExit()
            }
        }
    }

    private fun startCountdownTimer() {
        timerJob?.cancel()
        timerJob = serviceScope.launch {
            while (isActive) {
                delay(1_000L)
                val cmds = engine.onTimerTick()
                handleCommands(cmds)
                syncOverlayAndSnapshot()
                if (engine.snapshot().remainingSeconds <= 0) break
            }
        }
    }

    private fun scheduleToastDismissal() {
        toastDismissJob?.cancel()
        toastDismissJob = serviceScope.launch {
            delay(2_100L)
            engine.dismissToast()
            syncOverlayAndSnapshot()
        }
    }

    private fun syncOverlayAndSnapshot() {
        val snap = engine.snapshot()
        overlayUiState.value = OverlayUiModel(
            mode = snap.overlayState,
            defaultMinutes = snap.selectedMinutes,
            remainingSeconds = snap.remainingSeconds,
            statusMessage = snap.toastMessage,
        )

        GuardRuntimeCoordinator.updateFromService(
            connected = true,
            context = snap.currentContext,
            overlayState = snap.overlayState,
            remainingSec = snap.remainingSeconds,
            selectedMinutes = snap.selectedMinutes,
            banner = snap.toastMessage,
        )

        updateOverlayWindow(snap.overlayState)
    }

    private fun updateOverlayWindow(desiredMode: GuardOverlayState) {
        if (desiredMode == GuardOverlayState.NONE) {
            removeOverlayWindow()
            return
        }

        if (overlayView != null && currentOverlayMode == desiredMode) {
            return
        }

        removeOverlayWindow()
        currentOverlayMode = desiredMode

        val isFullModal = desiredMode == GuardOverlayState.CONFIRMATION_PROMPT
        val flags = if (isFullModal) {
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_DIM_BEHIND
        } else {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        }

        val params = WindowManager.LayoutParams(
            if (isFullModal) WindowManager.LayoutParams.MATCH_PARENT else WindowManager.LayoutParams.WRAP_CONTENT,
            if (isFullModal) WindowManager.LayoutParams.MATCH_PARENT else WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = if (isFullModal) Gravity.CENTER else Gravity.TOP or Gravity.CENTER_HORIZONTAL
            if (isFullModal) {
                dimAmount = 0.72f
            }
        }

        val lifecycleOwner = OverlayLifecycleOwner().apply { onAttach() }
        val composeView = ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            setViewTreeLifecycleOwner(lifecycleOwner)
            setViewTreeSavedStateRegistryOwner(lifecycleOwner)
            setViewTreeViewModelStoreOwner(lifecycleOwner)
            setContent {
                val model by overlayUiState.collectAsState()
                ReelGuardTheme {
                    when (model.mode) {
                        GuardOverlayState.CONFIRMATION_PROMPT -> {
                            ReelsConfirmationOverlay(
                                initialMinutes = model.defaultMinutes,
                                onLeaveReels = {
                                    handleCommands(engine.onUserDeclinedReels())
                                    syncOverlayAndSnapshot()
                                },
                                onConfirmTimer = { minutes ->
                                    handleCommands(engine.onUserConfirmedTimer(minutes))
                                    syncOverlayAndSnapshot()
                                },
                            )
                        }
                        GuardOverlayState.ACTIVE_TIMER_PILL -> {
                            FloatingGuardPill(
                                remainingSeconds = model.remainingSeconds,
                                statusMessage = null,
                            )
                        }
                        GuardOverlayState.STATUS_TOAST -> {
                            FloatingGuardPill(
                                remainingSeconds = null,
                                statusMessage = model.statusMessage,
                            )
                        }
                        GuardOverlayState.NONE -> Unit
                    }
                }
            }
        }

        try {
            windowManager?.addView(composeView, params)
            overlayView = composeView
            overlayLifecycleOwner = lifecycleOwner
        } catch (_: Exception) {
            lifecycleOwner.onDetach()
            currentOverlayMode = GuardOverlayState.NONE
        }
    }

    private fun removeOverlayWindow() {
        val view = overlayView ?: return
        try {
            windowManager?.removeViewImmediate(view)
        } catch (_: Exception) {
            try {
                windowManager?.removeView(view)
            } catch (_: Exception) {
            }
        }
        overlayLifecycleOwner?.onDetach()
        overlayView = null
        overlayLifecycleOwner = null
        currentOverlayMode = GuardOverlayState.NONE
    }
}
