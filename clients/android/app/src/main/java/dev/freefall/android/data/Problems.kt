package dev.freefall.android.data

/**
 * The brain's error text, with what to do about it in plain words first when
 * it is a known account or key problem. The original text stays at the end,
 * so Diagnostics and a screenshot still show exactly what the service said.
 */
object Problems {
    fun explain(message: String): String {
        val m = message.lowercase()
        val gemini = "generativelanguage" in m || "(gemini" in m || "gemini:" in m || "gemini-" in m
        val limited = "exceeded your current quota" in m || "resource_exhausted" in m || "http 429" in m || "(429)" in m
        val hint = when {
            gemini && limited && "[daily limit]" in m ->
                "Your Gemini key has used up today's free requests. They come back at midnight Pacific time. To go on " +
                    "now, turn on billing for the key at aistudio.google.com, or pick another model in Settings > Model."
            gemini && limited ->
                "Your Gemini key reached its limit (free keys allow only a few requests a minute, and a number a day). " +
                    "Wait a minute and ask again. If it keeps happening, turn on billing for the key at aistudio.google.com, " +
                    "or pick another model in Settings > Model."
            "credit_balance_exhausted" in m || "insufficient_quota" in m || "no credits remaining" in m ||
                "exceeded your current quota" in m ->
                "This API key's account has no credit left. A ChatGPT plan (Go, Plus, Pro) does not include API use: " +
                    "API credit is bought separately at platform.openai.com > Billing. A free Gemini key from " +
                    "aistudio.google.com/apikey works too (Settings > Model > Gemini)."
            "api key not valid" in m || "invalid_api_key" in m || "incorrect api key" in m ||
                "invalid x-api-key" in m || "http 401" in m || "(401)" in m ||
                "transcription failed (http 400)" in m ->
                "The model's service refused this key. Copy it again into Settings > Model (keys start with " +
                    "sk- for OpenAI, AIza for Gemini, sk-ant- for Anthropic, sk-or- for OpenRouter)."
            "resource_exhausted" in m || "rate limit" in m || "http 429" in m || "(429)" in m ->
                "The service says too many requests, or no quota or credit left on this key's account. Wait a " +
                    "minute; if it keeps happening, check the account's billing (a key from a ChatGPT plan has no API credit)."
            "http 403" in m || "(403)" in m || "permission_denied" in m ->
                "This key may not use this model. Pick another model, or check the key's permissions."
            "http 404" in m || "(404)" in m || "not found" in m && "model" in m ->
                "The model's service does not know this model name. Clear the Model field in Settings to use the default."
            "no gemini api key" in m || "no openai api key" in m || "has no key" in m || "missing" in m && "key" in m ->
                "A key is missing for this. Save it in Settings > Model."
            else -> null
        }
        return if (hint == null) message else "$hint\n($message)"
    }
}
