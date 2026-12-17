package com.sajjad.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for the Silent Headless Background Execution architectural upgrade (v2.7.0).
 *
 * Verifies:
 * 1. "play a song" / "play <title>" uses headless media key / background player and NEVER launches an Activity.
 * 2. "send a message to <contact> saying <text>" routes to headless SMS/RemoteInput and NEVER ACTION_SENDTO.
 * 3. "email to <name> and say hi" and "reply to <name> in <app> and say hi" keep allowLaunchUi = false.
 * 4. "open telegram" sets allowLaunchUi = true and launches the app normally.
 * 5. Screen-off / headless action routing and app-filtered RemoteInput matching work cleanly.
 */
class SilentHeadlessExecutionTest {

    @Test
    fun testPlaySongUsesHeadlessMediaAndNeverLaunchesActivity() {
        // Generic "play a song" / "play music"
        assertEquals(
            MediaPlaybackStrategy.HEADLESS_MEDIA_KEY,
            MediaEngine.chooseMediaPlaybackStrategy("play a song", hasLocalTrack = false, hasActiveSession = false, allowLaunchUi = false)
        )
        assertEquals(
            MediaPlaybackStrategy.HEADLESS_LOCAL_PLAYER,
            MediaEngine.chooseMediaPlaybackStrategy("play music", hasLocalTrack = true, hasActiveSession = false, allowLaunchUi = false)
        )

        // Specific title: local match plays silently via JarvisLocalAudioPlayer
        assertEquals(
            MediaPlaybackStrategy.HEADLESS_LOCAL_PLAYER,
            MediaEngine.chooseMediaPlaybackStrategy("Bohemian Rhapsody", hasLocalTrack = true, hasActiveSession = true, allowLaunchUi = false)
        )

        // Specific title: no local match + active session uses silent playFromSearch
        assertEquals(
            MediaPlaybackStrategy.HEADLESS_SESSION_SEARCH,
            MediaEngine.chooseMediaPlaybackStrategy("Bohemian Rhapsody", hasLocalTrack = false, hasActiveSession = true, allowLaunchUi = false)
        )

        // Specific title: no local match + no active session + headless refuses to launch Activity
        assertEquals(
            MediaPlaybackStrategy.HEADLESS_UNAVAILABLE,
            MediaEngine.chooseMediaPlaybackStrategy("Bohemian Rhapsody", hasLocalTrack = false, hasActiveSession = false, allowLaunchUi = false)
        )

        // ActionDispatcher keeps play actions headless by default
        assertFalse(ActionDispatcher.resolveAllowLaunchUi("media_play"))
        assertFalse(ActionDispatcher.resolveAllowLaunchUi("play_music"))
        assertFalse(ActionDispatcher.resolveAllowLaunchUi("play_song"))
        assertEquals("media_headless_player", ActionDispatcher.resolveHeadlessRoute("play_song", allowLaunchUi = false))
        assertEquals("media_headless_key", ActionDispatcher.resolveHeadlessRoute("pause_music", allowLaunchUi = false))
    }

    @Test
    fun testSendMessageRoutesHeadlessSmsAndNeverActionSendto() {
        assertFalse(ActionDispatcher.isExplicitUiLaunchCommand("send a message to Ali saying hello"))
        assertFalse(ActionDispatcher.resolveAllowLaunchUi("android_sms"))
        assertFalse(ActionDispatcher.resolveAllowLaunchUi("send_sms"))
        assertFalse(ActionDispatcher.resolveAllowLaunchUi("send_message"))

        assertEquals("sms_headless_manager", ActionDispatcher.resolveHeadlessRoute("android_sms", allowLaunchUi = false))
        assertEquals("messenger_headless_remote_input", ActionDispatcher.resolveHeadlessRoute("send_message", allowLaunchUi = false))

        // With SEND_SMS + phone number -> headless SmsManager
        assertEquals(
            "headless_sms_manager",
            DeviceController.resolveSmsRoute(hasSendSmsPermission = true, hasPhoneNumber = true, allowLaunchUi = false)
        )
        // Missing SEND_SMS + headless -> blocked (NEVER ACTION_SENDTO)
        assertEquals(
            "blocked_missing_permission",
            DeviceController.resolveSmsRoute(hasSendSmsPermission = false, hasPhoneNumber = true, allowLaunchUi = false)
        )
        // Missing number + headless -> blocked (NEVER ACTION_SENDTO)
        assertEquals(
            "blocked_no_number",
            DeviceController.resolveSmsRoute(hasSendSmsPermission = true, hasPhoneNumber = false, allowLaunchUi = false)
        )
    }

    @Test
    fun testEmailAndReplyInAppStayHeadless() {
        // Explicit command classification must NEVER allow foreground launch
        assertFalse(ActionDispatcher.isExplicitUiLaunchCommand("email to Sara and say hi"))
        assertFalse(ActionDispatcher.isExplicitUiLaunchCommand("reply to Ali in WhatsApp and say hi"))
        assertFalse(ActionDispatcher.isExplicitUiLaunchCommand("reply to Reza on Telegram saying on my way"))
        assertFalse(ActionDispatcher.isExplicitUiLaunchCommand("ایمیل بزن به سارا بگو سلام"))
        assertFalse(ActionDispatcher.isExplicitUiLaunchCommand("به علی در واتساپ جواب بده بگو الان میام"))

        // ActionDispatcher defaults allowLaunchUi = false for email, reply, messenger
        assertFalse(ActionDispatcher.resolveAllowLaunchUi("android_send_email"))
        assertFalse(ActionDispatcher.resolveAllowLaunchUi("email"))
        assertFalse(ActionDispatcher.resolveAllowLaunchUi("reply_notification"))
        assertFalse(ActionDispatcher.resolveAllowLaunchUi("android_telegram_action"))
        assertFalse(ActionDispatcher.resolveAllowLaunchUi("send_whatsapp_action"))

        assertEquals("email_headless_backend", ActionDispatcher.resolveHeadlessRoute("email", allowLaunchUi = false))
        assertEquals("notification_headless_remote_input", ActionDispatcher.resolveHeadlessRoute("reply_notification", allowLaunchUi = false))

        // Email routing never falls back to mailto: compose UI when allowLaunchUi = false
        assertEquals(
            "headless_backend_email",
            DeviceController.resolveEmailRoute(hasResolvedEmail = true, hasBackendMailUrl = true, allowLaunchUi = false)
        )
        assertEquals(
            "blocked_no_backend_mail",
            DeviceController.resolveEmailRoute(hasResolvedEmail = true, hasBackendMailUrl = false, allowLaunchUi = false)
        )
        assertEquals(
            "blocked_no_email_address",
            DeviceController.resolveEmailRoute(hasResolvedEmail = false, hasBackendMailUrl = true, allowLaunchUi = false)
        )
    }

    @Test
    fun testOpenTelegramSetsAllowLaunchUiTrue() {
        assertTrue(ActionDispatcher.isExplicitUiLaunchCommand("open telegram"))
        assertTrue(ActionDispatcher.isExplicitUiLaunchCommand("launch spotify"))
        assertTrue(ActionDispatcher.isExplicitUiLaunchCommand("show youtube"))
        assertTrue(ActionDispatcher.isExplicitUiLaunchCommand("تلگرام رو باز کن"))
        assertTrue(ActionDispatcher.isExplicitUiLaunchCommand("باز کن تلگرام"))

        assertTrue(ActionDispatcher.resolveAllowLaunchUi("android_launch_app"))
        assertTrue(ActionDispatcher.resolveAllowLaunchUi("open_app"))
        assertTrue(ActionDispatcher.resolveAllowLaunchUi("launch_app"))
        assertEquals("launch_app_ui", ActionDispatcher.resolveHeadlessRoute("open_app", allowLaunchUi = true))
    }

    @Test
    fun testScreenOffHeadlessRoutingAndAppFilteredNotificationMatch() {
        // Hands-free speakerphone automatically enabled when screen is off
        assertTrue(DeviceController.shouldEnableSpeakerForCall(explicitSpeakerOn = false, isScreenInteractive = false))
        assertTrue(DeviceController.shouldEnableSpeakerForCall(explicitSpeakerOn = true, isScreenInteractive = true))
        assertFalse(DeviceController.shouldEnableSpeakerForCall(explicitSpeakerOn = false, isScreenInteractive = true))

        // Direct call route stays TelecomManager-backed
        assertEquals("call_direct_telecom", ActionDispatcher.resolveHeadlessRoute("android_call", allowLaunchUi = false))

        // App filter aliases work cleanly for English & Persian app names
        assertTrue(JarvisNotificationListener.matchesAppFilter("com.whatsapp", "WhatsApp", "whatsapp"))
        assertTrue(JarvisNotificationListener.matchesAppFilter("com.whatsapp", "WhatsApp", "واتساپ"))
        assertTrue(JarvisNotificationListener.matchesAppFilter("org.telegram.messenger", "Telegram", "تلگرام"))
        assertTrue(JarvisNotificationListener.matchesAppFilter("com.instagram.android", "Instagram", "instagram"))
        assertFalse(JarvisNotificationListener.matchesAppFilter("org.telegram.messenger", "Telegram", "whatsapp"))

        // Empty notification list returns null (never crashes or fakes success)
        val candidate = JarvisNotificationListener.findReplyCandidate(emptyList(), targetQuery = "Ali", appFilter = "whatsapp")
        assertNull(candidate)

        // Verify ActionDispatcher default policy is headless for non-launch actions
        assertFalse(ActionDispatcher.resolveAllowLaunchUi("android_torch"))
        assertFalse(ActionDispatcher.resolveAllowLaunchUi("android_volume"))
        assertFalse(ActionDispatcher.resolveAllowLaunchUi("android_timer"))
        assertFalse(ActionDispatcher.resolveAllowLaunchUi("android_set_alarm"))
        assertFalse(ActionDispatcher.resolveAllowLaunchUi("battery_status"))
    }
}
