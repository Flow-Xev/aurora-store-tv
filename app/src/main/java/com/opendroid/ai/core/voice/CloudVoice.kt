package com.opendroid.ai.core.voice

import android.util.Base64
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Extra spoken voices that reuse the AI keys already saved in settings. */
class CloudVoice(val request: Request, val decode: (ByteArray) -> ByteArray) {
    companion object {
        fun from(keys: Map<String, String>, text: String): CloudVoice? {
            fun key(name: String) =
                keys.entries.firstOrNull { it.key.contains(name, true) && it.value.isNotBlank() }?.value
            val json = "application/json".toMediaType()
            key("gemini")?.let { apiKey ->
                val body = JSONObject()
                    .put("contents", JSONArray().put(JSONObject().put("parts",
                        JSONArray().put(JSONObject().put("text", text)))))
                    .put("generationConfig", JSONObject()
                        .put("responseModalities", JSONArray().put("AUDIO"))
                        .put("speechConfig", JSONObject().put("voiceConfig", JSONObject()
                            .put("prebuiltVoiceConfig", JSONObject().put("voiceName", "Kore")))))
                val request = Request.Builder()
                    .url("https://generativelanguage.googleapis.com/v1beta/models/gemini-3.8-flash-tts:generateContent")
                    .addHeader("x-goog-api-key", apiKey)
                    .post(body.toString().toRequestBody(json)).build()
                return CloudVoice(request) { reply ->
                    val data = JSONObject(String(reply)).getJSONArray("candidates").getJSONObject(0)
                        .getJSONObject("content").getJSONArray("parts").getJSONObject(0)
                        .getJSONObject("inlineData").getString("data")
                    wav(Base64.decode(data, Base64.DEFAULT))
                }
            }
            val apiKey = key("openai") ?: return null
            val body = JSONObject().put("model", "gpt-4o-mini-tts").put("voice", "coral")
                .put("input", text).put("response_format", "wav")
                .put("instructions", "Speak warmly, with natural emotion that fits the words.")
            val request = Request.Builder().url("https://api.openai.com/v1/audio/speech")
                .addHeader("Authorization", "Bearer $apiKey")
                .post(body.toString().toRequestBody(json)).build()
            return CloudVoice(request) { it }
        }

        /** Gemini may send raw 24 kHz mono PCM; the player needs a WAV header. */
        private fun wav(audio: ByteArray): ByteArray {
            if (audio.size > 4 && String(audio, 0, 4) == "RIFF") return audio
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            header.put("RIFF".toByteArray()).putInt(36 + audio.size).put("WAVEfmt ".toByteArray())
                .putInt(16).putShort(1).putShort(1).putInt(24000).putInt(48000)
                .putShort(2).putShort(16).put("data".toByteArray()).putInt(audio.size)
            return header.array() + audio
        }
    }
}
