package com.example.engine

enum class InstagramScreenContext {
    OUTSIDE_INSTAGRAM,
    INSTAGRAM_FEED_OR_OTHER,
    DIRECT_CHAT,
    DM_REEL,
    NON_DM_REEL,
}

enum class GuardOverlayState {
    NONE,
    CONFIRMATION_PROMPT,
    ACTIVE_TIMER_PILL,
    STATUS_TOAST,
}

enum class InterventionType {
    DM_SCROLL_BLOCKED,
    REELS_DECLINED,
    TIMER_EXPIRED,
}

sealed interface GuardCommand {
    data object None : GuardCommand
    data object ReturnToChat : GuardCommand
    data object ForceToMainPage : GuardCommand
    data class ShowConfirmationPrompt(val defaultMinutes: Int) : GuardCommand
    data class StartTimerSession(val minutes: Int) : GuardCommand
    data class ShowToastBanner(val message: String, val intervention: InterventionType?) : GuardCommand
}

data class EngineSnapshot(
    val currentContext: InstagramScreenContext = InstagramScreenContext.OUTSIDE_INSTAGRAM,
    val overlayState: GuardOverlayState = GuardOverlayState.NONE,
    val selectedMinutes: Int = 3,
    val remainingSeconds: Int = 0,
    val toastMessage: String? = null,
    val activeDmReelId: String? = null,
)
