package com.example.engine

import com.example.data.GuardSettings

/**
 * Pure Kotlin state machine governing ReelGuard's core rules:
 * 1. DM Reels are playable immediately; attempting to scroll forces the user back to the DM chat.
 * 2. All other Reels require an "Are you sure?" confirmation and a 1–10 minute timer; when time
 *    expires (or if declined), the user is forced back to the main/home page.
 */
class ReelGuardEngine(
    private val timeProvider: () -> Long = { System.currentTimeMillis() },
) {
    private var settings = GuardSettings()
    private var currentContext = InstagramScreenContext.OUTSIDE_INSTAGRAM
    private var overlayState = GuardOverlayState.NONE

    private var lastDirectChatTimeMs = -1L
    private var dmReelEnteredAtMs = 0L
    private var activeDmReelSignature: String? = null

    private var activeTimerRemainingSec = 0
    private var selectedMinutes = 3
    private var leftNonDmReelAtMs = 0L

    private var actionCooldownUntilMs = 0L
    private var toastMessage: String? = null

    fun updateSettings(newSettings: GuardSettings) {
        settings = newSettings
        selectedMinutes = newSettings.defaultTimerMinutes.coerceIn(1, 10)
        if (!newSettings.isGuardEnabled) {
            resetTransientState()
        }
    }

    fun snapshot(): EngineSnapshot = EngineSnapshot(
        currentContext = currentContext,
        overlayState = overlayState,
        selectedMinutes = selectedMinutes,
        remainingSeconds = activeTimerRemainingSec,
        toastMessage = toastMessage,
        activeDmReelId = activeDmReelSignature,
    )

    fun isInDirectChatGraceWindow(now: Long = timeProvider()): Boolean {
        if (lastDirectChatTimeMs < 0L) return false
        return now - lastDirectChatTimeMs in 0..DM_ORIGIN_WINDOW_MS
    }

    fun onScreenObserved(
        rawContext: InstagramScreenContext,
        reelSignature: String? = null,
    ): List<GuardCommand> {
        val now = timeProvider()
        if (!settings.isGuardEnabled) {
            currentContext = rawContext
            return emptyList()
        }

        val resolvedContext = when {
            rawContext == InstagramScreenContext.DIRECT_CHAT -> {
                lastDirectChatTimeMs = now
                InstagramScreenContext.DIRECT_CHAT
            }
            rawContext == InstagramScreenContext.NON_DM_REEL &&
                (currentContext == InstagramScreenContext.DM_REEL || isInDirectChatGraceWindow(now)) -> {
                // If user came directly from a DM thread into a Reel player, treat it as a DM Reel
                // unless they explicitly switched to Reels tab (which analyzer tags directly).
                InstagramScreenContext.DM_REEL
            }
            else -> rawContext
        }

        val commands = mutableListOf<GuardCommand>()
        val previousContext = currentContext
        currentContext = resolvedContext

        when (resolvedContext) {
            InstagramScreenContext.DIRECT_CHAT -> {
                activeDmReelSignature = null
                dmReelEnteredAtMs = 0L
                if (overlayState == GuardOverlayState.CONFIRMATION_PROMPT) {
                    overlayState = if (activeTimerRemainingSec > 0) {
                        GuardOverlayState.ACTIVE_TIMER_PILL
                    } else {
                        GuardOverlayState.NONE
                    }
                }
            }

            InstagramScreenContext.DM_REEL -> {
                if (previousContext != InstagramScreenContext.DM_REEL) {
                    dmReelEnteredAtMs = now
                    activeDmReelSignature = reelSignature
                } else if (
                    settings.dmReelGuardEnabled &&
                    activeDmReelSignature != null &&
                    reelSignature != null &&
                    reelSignature != activeDmReelSignature &&
                    now - dmReelEnteredAtMs > DM_INITIAL_SETTLE_MS &&
                    now >= actionCooldownUntilMs
                ) {
                    // Content/author changed after initial DM Reel settled -> user scrolled to another reel.
                    commands += triggerDmScrollBlock(now)
                }

                // DM Reels are always playable on first open; never gate them with confirmation.
                if (overlayState == GuardOverlayState.CONFIRMATION_PROMPT) {
                    overlayState = GuardOverlayState.NONE
                }
            }

            InstagramScreenContext.NON_DM_REEL -> {
                activeDmReelSignature = null
                leftNonDmReelAtMs = 0L

                if (settings.nonDmReelTimerEnabled && now >= actionCooldownUntilMs) {
                    if (activeTimerRemainingSec > 0) {
                        overlayState = if (settings.showFloatingTimerPill) {
                            GuardOverlayState.ACTIVE_TIMER_PILL
                        } else {
                            GuardOverlayState.NONE
                        }
                    } else if (overlayState != GuardOverlayState.CONFIRMATION_PROMPT) {
                        selectedMinutes = settings.defaultTimerMinutes.coerceIn(1, 10)
                        overlayState = GuardOverlayState.CONFIRMATION_PROMPT
                        commands += GuardCommand.ShowConfirmationPrompt(selectedMinutes)
                    }
                }
            }

            InstagramScreenContext.INSTAGRAM_FEED_OR_OTHER,
            InstagramScreenContext.OUTSIDE_INSTAGRAM -> {
                activeDmReelSignature = null
                if (overlayState == GuardOverlayState.CONFIRMATION_PROMPT) {
                    overlayState = GuardOverlayState.NONE
                }
                if (activeTimerRemainingSec > 0) {
                    if (leftNonDmReelAtMs == 0L) {
                        leftNonDmReelAtMs = now
                    } else if (now - leftNonDmReelAtMs >= REEL_EXIT_RESET_GRACE_MS) {
                        activeTimerRemainingSec = 0
                        overlayState = GuardOverlayState.NONE
                        leftNonDmReelAtMs = 0L
                    }
                }
            }
        }

        return commands
    }

    fun onScrollDetected(
        isSignificantVerticalScroll: Boolean,
        reelSignature: String? = null,
    ): List<GuardCommand> {
        val now = timeProvider()
        if (!settings.isGuardEnabled || !settings.dmReelGuardEnabled) return emptyList()
        if (currentContext != InstagramScreenContext.DM_REEL) return emptyList()
        if (!isSignificantVerticalScroll) return emptyList()
        if (now - dmReelEnteredAtMs <= DM_INITIAL_SETTLE_MS) return emptyList()
        if (now < actionCooldownUntilMs) return emptyList()

        if (reelSignature != null && reelSignature == activeDmReelSignature) {
            // Still verify: a strong vertical swipe inside the DM Reel pager should return to chat.
        }
        return listOf(triggerDmScrollBlock(now)).flatten()
    }

    fun onUserDeclinedReels(): List<GuardCommand> {
        val now = timeProvider()
        activeTimerRemainingSec = 0
        leftNonDmReelAtMs = 0L
        actionCooldownUntilMs = now + POST_EXIT_COOLDOWN_MS
        toastMessage = "Left Reels • Stayed focused"
        overlayState = GuardOverlayState.STATUS_TOAST
        return listOf(
            GuardCommand.ForceToMainPage,
            GuardCommand.ShowToastBanner(
                message = "Left Reels • Stayed focused",
                intervention = InterventionType.REELS_DECLINED,
            ),
        )
    }

    fun onUserConfirmedTimer(minutes: Int): List<GuardCommand> {
        val clamped = minutes.coerceIn(1, 10)
        selectedMinutes = clamped
        activeTimerRemainingSec = clamped * 60
        leftNonDmReelAtMs = 0L
        overlayState = if (settings.showFloatingTimerPill) {
            GuardOverlayState.ACTIVE_TIMER_PILL
        } else {
            GuardOverlayState.NONE
        }
        return listOf(GuardCommand.StartTimerSession(clamped))
    }

    fun onTimerTick(): List<GuardCommand> {
        if (activeTimerRemainingSec <= 0) return emptyList()
        activeTimerRemainingSec -= 1
        if (activeTimerRemainingSec <= 0) {
            val now = timeProvider()
            activeTimerRemainingSec = 0
            leftNonDmReelAtMs = 0L
            actionCooldownUntilMs = now + POST_EXIT_COOLDOWN_MS
            toastMessage = "Time's up • Returned to Home"
            overlayState = GuardOverlayState.STATUS_TOAST
            return listOf(
                GuardCommand.ForceToMainPage,
                GuardCommand.ShowToastBanner(
                    message = "Time's up • Returned to Home",
                    intervention = InterventionType.TIMER_EXPIRED,
                ),
            )
        }
        return emptyList()
    }

    fun dismissToast() {
        if (overlayState == GuardOverlayState.STATUS_TOAST) {
            toastMessage = null
            overlayState = if (activeTimerRemainingSec > 0 && settings.showFloatingTimerPill) {
                GuardOverlayState.ACTIVE_TIMER_PILL
            } else {
                GuardOverlayState.NONE
            }
        }
    }

    private fun triggerDmScrollBlock(now: Long): List<GuardCommand> {
        actionCooldownUntilMs = now + DM_RETURN_COOLDOWN_MS
        activeDmReelSignature = null
        currentContext = InstagramScreenContext.DIRECT_CHAT
        lastDirectChatTimeMs = now
        toastMessage = "DM scroll blocked • Returned to chat"
        overlayState = GuardOverlayState.STATUS_TOAST
        return listOf(
            GuardCommand.ReturnToChat,
            GuardCommand.ShowToastBanner(
                message = "DM scroll blocked • Returned to chat",
                intervention = InterventionType.DM_SCROLL_BLOCKED,
            ),
        )
    }

    private fun resetTransientState() {
        overlayState = GuardOverlayState.NONE
        activeTimerRemainingSec = 0
        activeDmReelSignature = null
        toastMessage = null
        leftNonDmReelAtMs = 0L
    }

    companion object {
        const val DM_ORIGIN_WINDOW_MS = 6_000L
        const val DM_INITIAL_SETTLE_MS = 750L
        const val DM_RETURN_COOLDOWN_MS = 1_500L
        const val POST_EXIT_COOLDOWN_MS = 2_000L
        const val REEL_EXIT_RESET_GRACE_MS = 4_000L
    }
}
