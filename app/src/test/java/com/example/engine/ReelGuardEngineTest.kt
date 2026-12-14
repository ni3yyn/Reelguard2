package com.example.engine

import com.example.data.GuardSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReelGuardEngineTest {

    @Test
    fun dmReel_isPlayableWithoutPrompt_andScrollForcesReturnToChat() {
        var clock = 1_000L
        val engine = ReelGuardEngine(timeProvider = { clock })
        engine.updateSettings(GuardSettings(isGuardEnabled = true, dmReelGuardEnabled = true))

        // User is in DM chat
        val chatCommands = engine.onScreenObserved(InstagramScreenContext.DIRECT_CHAT)
        assertTrue(chatCommands.isEmpty())

        // User opens a Reel from DM -> playable immediately, no confirmation prompt
        clock += 500L
        val dmReelCommands = engine.onScreenObserved(InstagramScreenContext.DM_REEL, "@friend_one")
        assertTrue(dmReelCommands.isEmpty())
        assertEquals(GuardOverlayState.NONE, engine.snapshot().overlayState)

        // Advance past initial settle window and user tries to scroll
        clock += 1_200L
        val scrollCommands = engine.onScrollDetected(isSignificantVerticalScroll = true)
        assertTrue(scrollCommands.any { it is GuardCommand.ReturnToChat })
        assertTrue(scrollCommands.any {
            it is GuardCommand.ShowToastBanner && it.intervention == InterventionType.DM_SCROLL_BLOCKED
        })
    }

    @Test
    fun nonDmReel_requiresConfirmation_andTimerExpiryForcesHome() {
        var clock = 5_000L
        val engine = ReelGuardEngine(timeProvider = { clock })
        engine.updateSettings(
            GuardSettings(
                isGuardEnabled = true,
                nonDmReelTimerEnabled = true,
                defaultTimerMinutes = 4,
            ),
        )

        // Entering Reels tab / Explore Reel prompts "Are you sure?"
        val enterCommands = engine.onScreenObserved(InstagramScreenContext.NON_DM_REEL)
        assertEquals(1, enterCommands.size)
        assertEquals(GuardCommand.ShowConfirmationPrompt(4), enterCommands.first())
        assertEquals(GuardOverlayState.CONFIRMATION_PROMPT, engine.snapshot().overlayState)

        // User chooses 1 minute timer
        val startCommands = engine.onUserConfirmedTimer(1)
        assertEquals(listOf(GuardCommand.StartTimerSession(1)), startCommands)
        assertEquals(60, engine.snapshot().remainingSeconds)
        assertEquals(GuardOverlayState.ACTIVE_TIMER_PILL, engine.snapshot().overlayState)

        // Tick 59 seconds -> still allowed
        repeat(59) {
            val cmds = engine.onTimerTick()
            assertTrue(cmds.isEmpty())
        }
        assertEquals(1, engine.snapshot().remainingSeconds)

        // 60th tick -> time's up -> forced back to main/home screen
        val expiryCommands = engine.onTimerTick()
        assertTrue(expiryCommands.any { it is GuardCommand.ForceToMainPage })
        assertTrue(expiryCommands.any {
            it is GuardCommand.ShowToastBanner && it.intervention == InterventionType.TIMER_EXPIRED
        })
        assertEquals(0, engine.snapshot().remainingSeconds)
    }

    @Test
    fun nonDmReel_decliningConfirmationImmediatelyForcesHome() {
        var clock = 10_000L
        val engine = ReelGuardEngine(timeProvider = { clock })
        engine.updateSettings(GuardSettings(isGuardEnabled = true, nonDmReelTimerEnabled = true))

        engine.onScreenObserved(InstagramScreenContext.NON_DM_REEL)
        val declineCommands = engine.onUserDeclinedReels()

        assertTrue(declineCommands.any { it is GuardCommand.ForceToMainPage })
        assertTrue(declineCommands.any {
            it is GuardCommand.ShowToastBanner && it.intervention == InterventionType.REELS_DECLINED
        })
    }
}
