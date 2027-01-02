package com.jayvis.talk

import com.jayvis.talk.core.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class Version141Test {
    private fun file(path: String): File =
        listOf(File(path), File("app/$path")).firstOrNull { it.exists() }
            ?: throw AssertionError("Missing $path")

    private fun source(path: String) = file("src/main/java/com/jayvis/talk/$path").readText()

    private fun spoken(t: StateTransition) =
        t.actions.filterIsInstance<AssistantAction.Speak>().map { it.text }

    @Test fun wakeWordsReplyOnlyYesMaamThenListen() {
        for (phrase in listOf(
            "Jayvis", "MyJayvis", "My Jayvis", "get up Jayvis", "hey Jayvis",
            "jarvis", "javis", "jayvish", "javish", "my jarvis", "jay vis",
            "माय जार्विस", "हे जार्विस", "गेट अप जार्विस"
        )) {
            assertEquals(phrase, WakeMatch(true, ""), CommandParser.wake(phrase))
            val sm = ConversationStateMachine(wakePhraseEnabled = true)
            sm.returnToStandby()
            assertEquals(phrase, listOf("Yes ma'am?"), spoken(sm.onWakeSpeechHeard(phrase)))
            val next = sm.onTtsFinished()
            assertEquals(AssistantState.LISTENING, next.newState)
            assertTrue(next.actions.any { it is AssistantAction.StartListening })
        }
    }

    @Test fun sameBreathCommandsSkipThePrompt() {
        for (prefix in listOf("Jayvis", "MyJayvis", "get up Jayvis", "hey Jayvis", "my jarvis")) {
            val text = "$prefix play YouTube"
            assertEquals(text, WakeMatch(true, "play youtube"), CommandParser.wake(text))
            assertEquals(text, Command.OpenApp("YouTube"), CommandParser.parse(text))
            val sm = ConversationStateMachine(wakePhraseEnabled = true)
            val t = sm.onWakeSpeechHeard(text)
            assertTrue(text, spoken(t).isEmpty())
            assertTrue(text, t.actions.any { it is AssistantAction.SendToLlm })
        }
        assertEquals(Command.OpenApp("YouTube"), CommandParser.parse("play YouTube"))
        assertEquals(Command.OpenApp("YouTube"), CommandParser.parse("जार्विस यूट्यूब चलाओ"))
    }

    @Test fun proactiveRemindersStillAskPermission() {
        val sm = ConversationStateMachine(wakePhraseEnabled = true)
        assertEquals(
            listOf("Ma'am, can I talk to you?"),
            spoken(sm.onProactiveReminder(DayReminder(8, 0, "Today's class", "https://example.com")))
        )
        assertNotNull(sm.awaitingConsent)
    }

    @Test fun existingCommandsRemainAvailable() {
        val prefix = "MyJayvis "
        assertEquals(Command.OpenApp("YouTube"), CommandParser.parse(prefix + "open youtube"))
        assertEquals(Command.OpenApp("WhatsApp"), CommandParser.parse(prefix + "open whatsapp"))
        assertEquals(Command.Play, CommandParser.parse(prefix + "play lecture"))
        assertEquals(Command.Classes(false), CommandParser.parse(prefix + "today's classes"))
        assertEquals(Command.Story, CommandParser.parse(prefix + "bedtime story"))
        assertTrue(CommandParser.parse(prefix + "set alarm at five pm") is Command.Alarm)
        assertEquals(Command.Timer(10), CommandParser.parse(prefix + "timer ten minutes"))
        assertTrue(CommandParser.parse(prefix + "remind me at five pm to drink water") is Command.Reminder)
        assertEquals(Command.Dial("123"), CommandParser.parse(prefix + "call one two three"))
    }

    @Test fun offCommandsCoverEveryName() {
        for (text in listOf(
            "Jayvis off", "MyJayvis off", "my jayvis off", "my jarvis off",
            "hey Jayvis off", "get up Jayvis off", "band karo", "stop listening",
            "Jayvis stop listening", "MyJayvis stop listening", "बंद करो",
            "माय जार्विस बंद करो", "javish off", "jayvish off"
        )) {
            assertTrue(text, VoiceRules.isOffCommand(text))
            assertEquals(text, Command.Off, CommandParser.parse(text))
        }
        assertFalse(VoiceRules.isOffCommand("off"))
        assertFalse(VoiceRules.isOffCommand("MyJayvis play YouTube"))
    }

    @Test fun offStateBlocksAllSpeechAndSourcesRespectIt() {
        for (text in listOf("Yes ma'am?", VoiceRules.OPENER, "Opening YouTube.", "No internet connection")) {
            assertEquals(text, SpeechDecision.OFF, SpeechPolicy.decide(text, off = true))
        }
        val tts = source("service/AlarmTtsManager.kt")
        assertTrue(tts.contains("SpeechPolicy.decide(text, com.jayvis.talk.data.AssistantControl.isOff(context))"))
        val boot = source("service/BootReceiver.kt")
        assertTrue(boot.contains("StartupSupport.restore(context)"))
        val startup = source("service/StartupSupport.kt")
        assertTrue(startup.contains("if (AssistantControl.isOff(context)) return"))
        val service = source("service/JayvisVoiceService.kt")
        val off = service.substringAfter("private fun powerOff(").substringBefore("private fun scheduleListenAfterSpeech(")
        assertTrue(off.contains("tts.stop()"))
        assertTrue(off.contains("AssistantControl.setOff(this, true)"))
        assertTrue(off.contains("DirectAudioController.block()"))
        assertTrue(off.contains("releaseWakeLock()"))
        assertTrue(off.contains("stopSelf()"))
        val reminders = source("service/ReminderReceiver.kt")
        assertTrue(reminders.contains("AssistantControl.isOff"))
    }

    @Test fun networkErrorsAreSilentAndNormalSpeechIsAllowed() {
        for (text in listOf(
            "No internet connection", "There is no internet", "Network error",
            "Gemini is unavailable", "Gemini failed", "Please check your internet connection",
            "I couldn't connect to the server", "You are offline", "इंटरनेट नहीं है",
            "इंटरनेट कनेक्शन की समस्या", "internet nahi hai"
        )) {
            assertEquals(text, SpeechDecision.SILENT_NETWORK_ERROR, SpeechPolicy.decide(text, off = false))
        }
        for (text in listOf(
            "Yes ma'am?", VoiceRules.OPENER, "Opening YouTube.", "Opening your lecture.",
            "Your next class is at nine.", "Setting a timer for ten minutes.", CommandParser.UNKNOWN
        )) {
            assertEquals(text, SpeechDecision.SPEAK, SpeechPolicy.decide(text, off = false))
        }
        assertTrue(source("service/AlarmTtsManager.kt").contains("SpeechDecision.SILENT_NETWORK_ERROR"))
        assertNull(HybridRouter.reply("hello", null, { throw java.io.IOException("no internet") }))
    }

    @Test fun weakOrUnrelatedWakeMatchesAreRejected() {
        assertTrue(WakeDetection.accepted("jarvis", 0.9))
        assertTrue(WakeDetection.accepted("my jay vis", 0.68))
        assertFalse(WakeDetection.accepted("jarvis", 0.5))
        assertFalse(WakeDetection.accepted("[unk] jarvis", 1.0))
        assertFalse(WakeDetection.accepted("the service", 1.0))
        assertFalse(WakeDetection.accepted("jarvis stop listening [unk]", 0.4))
        assertTrue(WakeDetection.contradicts("travis is going home", 1.0))
        assertTrue(WakeDetection.contradicts("harvest the vegetables today", 1.0))
        assertFalse(WakeDetection.contradicts("cheers", 1.0))
        assertFalse(WakeDetection.contradicts("jarvis play youtube", 1.0))
        assertFalse(WakeDetection.needsCommandPass("jarvis", 900))
        assertTrue(WakeDetection.needsCommandPass("jay vis class you", 1900))
        assertTrue(WakeDetection.needsCommandPass("jarvis", 2500))
    }

    @Test fun keywordGrammarsContainWakeWords() {
        val en = file("src/main/assets/grammar/en-keyword.json").readText()
        for (p in listOf("jarvis", "my jarvis", "get up jarvis", "hey jarvis", "jarvis off", "[unk]")) {
            assertTrue(p, en.contains("\"$p\""))
        }
        val wake = file("src/main/assets/grammar/en-wake.json").readText()
        assertTrue(wake.contains("\"my jarvis play youtube\""))
        val hi = file("src/main/assets/grammar/hi-keyword.json").readText()
        assertTrue(hi.contains("\"माय जार्विस\""))
    }

    @Test fun appNameAndUpdateIdentity() {
        val strings = file("src/main/res/values/strings.xml").readText()
        assertTrue(strings.contains("<string name=\"app_name\">MyJayvis</string>"))
        val gradle = file("build.gradle.kts").readText()
        assertTrue(gradle.contains("applicationId = \"com.jayvis.talk\""))
    }
}
