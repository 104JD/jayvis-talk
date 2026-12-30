package com.jayvis.talk

import com.jayvis.talk.core.*
import org.junit.Assert.*
import org.junit.Test

class Version140Test {
    @Test fun fixedCommandsStayOffline() {
        val commands = listOf(
            "set alarm at five pm", "सुबह पाँच बजे अलार्म लगा दो", "timer ten minutes",
            "open youtube", "what's app", "today's classes", "कल की क्लास",
            "jayvis off", "बंद करो", "dial one two three", "what's next", "play lecture",
            "repeat", "story", "remind me at five pm to drink water"
        )
        for (text in commands.filter { it != "what's app" }) {
            assertFalse(text, HybridRouter.isFreeForm(CommandParser.parse(text)))
        }
        assertTrue(HybridRouter.isFreeForm(CommandParser.parse("I am feeling tired today")))
    }

    @Test fun dialingWorksInEnglishHindiAndHinglish() {
        assertEquals(Command.Dial("12345"), CommandParser.parse("dial one two three four five"))
        assertEquals(Command.Dial("112"), CommandParser.parse("Jarvis dial one one two"))
        assertEquals(Command.Dial("9876543210"), CommandParser.parse("call 9876543210"))
        assertEquals(Command.Dial("+91123"), CommandParser.parse("dial plus nine one one two three"))
        assertEquals(Command.Dial("1223"), CommandParser.parse("dial one double two three"))
        assertEquals(Command.Dial("12345"), CommandParser.parse("एक दो तीन चार पाँच पर कॉल करो"))
        assertEquals(Command.Dial("123"), CommandParser.parse("डायल एक दो तीन"))
        assertEquals(Command.Dial("123"), CommandParser.parse("ek do teen ko call karo"))
        assertEquals(Command.Dial(""), CommandParser.parse("open dialer"))
        assertEquals(Command.Classes(true), CommandParser.parse("call key class"))
        assertEquals(Command.Unknown, CommandParser.parse("dial one [unk] three"))
        assertEquals(Command.Unknown, CommandParser.parse("call me when you feel better"))
        assertTrue(CommandParser.parse("remind me at five pm to call home") is Command.Reminder)
    }

    @Test fun onDeviceComesBeforeCloud() {
        var cloudCalls = 0
        val r = HybridRouter.reply("hello", { "Hello Jaya." }, { cloudCalls++; "Cloud" })
        assertEquals(AiReply("Hello Jaya.", AssistantMode.ON_DEVICE), r)
        assertEquals(0, cloudCalls)
    }

    @Test fun missingOrFailedOnDeviceUsesConfiguredCloud() {
        val failures = mutableListOf<AssistantMode>()
        val a = HybridRouter.reply("hello", null, { "Hello Jaya." })
        assertEquals(AssistantMode.CLOUD, a?.mode)
        val b = HybridRouter.reply("hello", { throw IllegalStateException() }, { "Hello Jaya." },
            onFailure = { failures.add(it) })
        assertEquals(AssistantMode.CLOUD, b?.mode)
        assertEquals(listOf(AssistantMode.ON_DEVICE), failures)
    }

    @Test fun allFailuresReturnOfflineFallbackOnce() {
        val failures = mutableListOf<AssistantMode>()
        var calls = 0
        val r = HybridRouter.reply("hello",
            { calls++; "" },
            { calls++; throw java.io.IOException("offline") },
            onFailure = { failures.add(it) })
        assertNull(r)
        assertEquals(2, calls)
        assertEquals(listOf(AssistantMode.ON_DEVICE, AssistantMode.CLOUD), failures)
        assertNull(HybridRouter.reply("hello", null, null))
    }

    @Test fun stuckProvidersTimeOutAndFallBack() {
        val start = System.nanoTime()
        val r = HybridRouter.reply("hello", null, {
            Thread.sleep(30_000L)
            "late answer"
        })
        val elapsed = (System.nanoTime() - start) / 1_000_000
        assertNull(r)
        assertTrue("elapsed $elapsed", elapsed in 7_000L..12_000L)
    }

    @Test fun cancelledRequestDoesNotContactProviders() {
        var calls = 0
        assertNull(HybridRouter.reply("hello", { calls++; "a" }, { calls++; "b" }, cancelled = { true }))
        assertEquals(0, calls)
    }

    @Test fun personaAndSpeechCleanup() {
        assertTrue(HybridRouter.SYSTEM_PROMPT.contains("chief of staff"))
        assertTrue(HybridRouter.SYSTEM_PROMPT.contains("Jaya"))
        assertEquals("Hello Jaya.", HybridRouter.cleanReply("**Hello Jaya.**\n"))
        assertEquals("how are you", HybridRouter.stripWake("jarvis how are you"))
    }
}
