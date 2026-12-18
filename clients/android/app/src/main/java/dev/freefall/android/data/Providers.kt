package dev.freefall.android.data

import dev.freefall.android.core.Mode

/**
 * The models the app offers (app/Sources/FreefallCore/BrainLaunch.swift),
 * plus Custom: any server that speaks the OpenAI chat API (Ollama or LM Studio
 * on a computer, vLLM, Groq, Together, Mistral, a company gateway...). The
 * brain is the same Python brain the desktop app runs, so every model it
 * supports works here.
 */
data class Provider(
    val name: String,
    /** The brain's vendor prefix: `vendor:model`. */
    val vendor: String,
    /** The environment variable the brain reads the key from; null = no key. */
    val keyEnv: String?,
    val defaultModel: String,
    val keyHint: String,
    /** Needs a server address (Custom). */
    val needsUrl: Boolean = false,
    /** The key may be left empty (Custom servers without auth). */
    val keyOptional: Boolean = false,
) {
    /** Replays a fixed script without looking at the screen: dry run only. */
    val scripted: Boolean get() = vendor == "fake"

    fun spec(model: String): String = "$vendor:${model.trim().ifEmpty { defaultModel }}"
}

object Providers {
    val all = listOf(
        Provider("OpenRouter", "openrouter", "OPENROUTER_API_KEY", "anthropic/claude-haiku-5.5",
            "One key for many models: openrouter.ai/keys"),
        Provider("OpenAI", "openai", "OPENAI_API_KEY", "gpt-6-luna", "platform.openai.com/api-keys"),
        Provider("Anthropic", "anthropic", "ANTHROPIC_API_KEY", "claude-haiku-5-5",
            "console.anthropic.com/settings/keys"),
        Provider("Gemini", "gemini", "GEMINI_API_KEY", "gemini-3.1-flash-lite", "aistudio.google.com/apikey"),
        Provider("DeepSeek", "deepseek", "DEEPSEEK_API_KEY", "deepseek-flash", "platform.deepseek.com/api_keys"),
        Provider("Vercel AI Gateway", "vercel", "AI_GATEWAY_API_KEY", "anthropic/claude-haiku-5.5",
            "vercel.com/ai-gateway"),
        Provider("Custom (OpenAI-compatible)", "openai-compatible", "OPENAI_COMPATIBLE_API_KEY", "",
            "Any server with the OpenAI chat API: Ollama or LM Studio on your computer, vLLM, Groq, Together...",
            needsUrl = true, keyOptional = true),
        Provider("Demo", "fake", null, "demo", "A scripted model for a first look: no key, no network"),
    )

    fun named(name: String?): Provider = all.firstOrNull { it.name == name } ?: all.last()

    val keyEnvs: List<String> get() = all.mapNotNull { it.keyEnv }.distinct()

    /** The brain's Live (realtime voice) providers and the key each needs. */
    val live = listOf(
        "gemini-live:gemini-live-1" to "GEMINI_API_KEY",
        "openai-realtime:gpt-realtime-2.1" to "OPENAI_API_KEY",
    )

    /**
     * The keys handed to the brain: the model's, the Live model's and the
     * OpenAI key (push-to-talk speech-to-text and the safety checker), as on
     * the Mac. Other saved keys stay in the phone's keystore.
     */
    fun brainKeyEnvs(provider: Provider, liveProvider: String): List<String> {
        val liveVendor = liveProvider.substringBefore(':').lowercase()
        val liveKey = mapOf(
            "gemini-live" to "GEMINI_API_KEY", "gemini" to "GEMINI_API_KEY",
            "openai-realtime" to "OPENAI_API_KEY", "realtime" to "OPENAI_API_KEY", "openai" to "OPENAI_API_KEY",
        )[liveVendor]
        // OpenAI or else Gemini: the brain's speech-to-text (and OpenAI its safety checker).
        return listOfNotNull(provider.keyEnv, liveKey, "OPENAI_API_KEY", "GEMINI_API_KEY").distinct()
    }

    /**
     * The brain's speech-to-text, from the same company as the chosen model
     * when it has a key: Gemini's with Gemini, OpenAI's (the brain's default)
     * with OpenAI. Any other model: OpenAI's with an OpenAI key, else
     * Gemini's, else none (the phone's own recognizer).
     */
    fun sttArgs(hasOpenAi: Boolean, hasGemini: Boolean, provider: Provider? = null): List<String> = when {
        provider?.vendor == "gemini" && hasGemini -> listOf("--stt", "gemini")
        provider?.vendor == "openai" && hasOpenAi -> emptyList()
        hasOpenAi -> emptyList()
        hasGemini -> listOf("--stt", "gemini")
        else -> emptyList()
    }

    /**
     * The brain's safety checker (the decider: "is this step done?", "may this
     * line run?"). Its default is an OpenAI model, which needs an OpenAI key
     * with credit even when the user picked another company; a checker that
     * fails falls back to offline rules. So it runs on the model the user
     * chose (`structured:<spec>`, JSON answers), except with OpenAI (the
     * brain's own default) and the scripted demo (offline rules).
     */
    fun deciderArgs(provider: Provider, spec: String): List<String> = when (provider.vendor) {
        "openai" -> emptyList()
        "fake" -> listOf("--decider", "local")
        else -> listOf("--decider", "structured:$spec")
    }

    /**
     * The mode a session really gets. Fails closed: the scripted demo only plans
     * (or guides); Phone without consent, and One app without a chosen app, fall
     * back to the narrowest mode that is still allowed, never to the whole phone.
     */
    fun effectiveMode(
        requested: Mode, provider: Provider, driveConsent: Boolean, hasApp: Boolean,
    ): Mode {
        return when {
            provider.scripted -> if (requested == Mode.GUIDE) requested else Mode.DRY_RUN
            requested == Mode.DRIVE && !driveConsent -> if (hasApp) Mode.BACKGROUND else Mode.DRY_RUN
            requested == Mode.BACKGROUND && !hasApp -> Mode.DRY_RUN
            else -> requested
        }
    }
}
