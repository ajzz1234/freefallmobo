package dev.freefall.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The brain's real error texts (from a phone's log) get a plain-words fix first. */
class ProblemsTest {
    @Test fun openAiWithoutCredit() {
        val m = "Transcription failed (HTTP 429). RuntimeError: STT HTTP 429: You have no credits remaining. (credit_balance_exhausted)"
        val out = Problems.explain(m)
        assertTrue(out, out.startsWith("This API key's account has no credit left"))
        assertTrue(out.endsWith("($m)"))
    }

    @Test fun aGeminiLimitIsNotCalledAnOpenAiProblem() {
        // Word for word from a phone (0.3.8), where the hint talked about ChatGPT plans.
        val m = "Model call failed (gemini:gemini-3.1-flash-lite): Wait a minute or pick another model. (the model call failed " +
            "after one retry: HTTP 429 from generativelanguage.googleapis.com: You exceeded your current quota, please check " +
            "your plan and billing details."
        val out = Problems.explain(m)
        assertTrue(out, out.startsWith("Your Gemini key reached its limit"))
        assertTrue(!out.contains("ChatGPT") && !out.contains("openai", ignoreCase = true))
        assertTrue(Problems.explain("$m [daily limit]").startsWith("Your Gemini key has used up today's"))
    }

    @Test fun badGeminiKey() {
        val m = "Model call failed (gemini:gemini-3.1-flash-lite): HTTP 400 from generativelanguage.googleapis.com: " +
            "API key not valid. Please pass a valid API key. (400)"
        assertTrue(Problems.explain(m).startsWith("The model's service refused this key"))
    }

    @Test fun speechKeyRefused() {
        assertTrue(Problems.explain("Transcription failed (HTTP 400).").startsWith("The model's service refused this key"))
        assertTrue(Problems.explain("Transcription failed (HTTP 429).").startsWith("The service says too many requests"))
    }

    @Test fun rateLimit() {
        assertTrue(Problems.explain("Model call failed: HTTP 429 RESOURCE_EXHAUSTED").startsWith("The service says too many"))
    }

    @Test fun unknownStaysAsItIs() {
        assertEquals("bad_command: no text field has focus", Problems.explain("bad_command: no text field has focus"))
    }
}
