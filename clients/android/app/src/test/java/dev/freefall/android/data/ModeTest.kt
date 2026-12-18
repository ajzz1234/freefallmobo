package dev.freefall.android.data

import dev.freefall.android.core.Mode
import org.junit.Assert.assertEquals
import org.junit.Test

/** The mode a session gets never widens what the user agreed to. */
class ModeTest {
    private val real = Providers.named("OpenRouter")
    private val demo = Providers.named("Demo")

    @Test fun demoOnlyPlansOrGuides() {
        assertEquals(Mode.DRY_RUN, Providers.effectiveMode(Mode.DRIVE, demo, true, true))
        assertEquals(Mode.DRY_RUN, Providers.effectiveMode(Mode.BACKGROUND, demo, true, true))
        assertEquals(Mode.GUIDE, Providers.effectiveMode(Mode.GUIDE, demo, false, false))
    }

    @Test fun phoneNeedsConsent() {
        assertEquals(Mode.DRIVE, Providers.effectiveMode(Mode.DRIVE, real, true, false))
        assertEquals(Mode.BACKGROUND, Providers.effectiveMode(Mode.DRIVE, real, false, true))
        assertEquals(Mode.DRY_RUN, Providers.effectiveMode(Mode.DRIVE, real, false, false))
    }

    @Test fun oneAppNeedsAnApp() {
        assertEquals(Mode.BACKGROUND, Providers.effectiveMode(Mode.BACKGROUND, real, false, true))
        assertEquals(Mode.DRY_RUN, Providers.effectiveMode(Mode.BACKGROUND, real, true, false))
        assertEquals(Mode.GUIDE, Providers.effectiveMode(Mode.GUIDE, real, false, false))
        assertEquals(Mode.DRY_RUN, Providers.effectiveMode(Mode.DRY_RUN, real, false, false))
    }
}

class SttTest {
    @Test fun brainSpeechFollowsTheKeys() {
        assertEquals(emptyList<String>(), Providers.sttArgs(hasOpenAi = true, hasGemini = true))
        assertEquals(listOf("--stt", "gemini"), Providers.sttArgs(hasOpenAi = false, hasGemini = true))
        assertEquals(emptyList<String>(), Providers.sttArgs(hasOpenAi = false, hasGemini = false))
        val gemini = Providers.named("Gemini")
        assertEquals(listOf("--stt", "gemini"), Providers.sttArgs(hasOpenAi = true, hasGemini = true, provider = gemini))
        assertEquals(emptyList<String>(), Providers.sttArgs(hasOpenAi = true, hasGemini = true, provider = Providers.named("OpenAI")))
        assertEquals(listOf("--decider", "structured:gemini:gemini-3.1-flash-lite"),
            Providers.deciderArgs(gemini, gemini.spec("")))
        assertEquals(emptyList<String>(), Providers.deciderArgs(Providers.named("OpenAI"), "openai:gpt-6-luna"))
        assertEquals(listOf("--decider", "local"), Providers.deciderArgs(Providers.named("Demo"), "fake:demo"))
        assertEquals(true, Providers.brainKeyEnvs(Providers.named("OpenRouter"), "gemini-live:gemini-live-1").contains("GEMINI_API_KEY"))
    }
}
