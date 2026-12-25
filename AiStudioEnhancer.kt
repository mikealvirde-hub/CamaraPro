package com.mike.camara

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.max

object AiStudioEnhancer {

    private const val PREFS_NAME = "camara_studio_ia_prefs"
    private const val KEY_API = "gemini_api_key"
    private const val KEY_AUTO_MODE = "auto_ia_mode" // OFF, FRONT, ALL

    private val CANDIDATE_MODELS = listOf(
        "gemini-2.5-flash-image",
        "gemini-2.0-flash-exp-image-generation"
    )

    private const val STUDIO_PROMPT =
        "Remove all digital camera noise, red and green chroma speckles, and dark grainy artifacts from this photo. " +
        "Give it a clean, smooth, professional studio photographic finish while keeping realistic natural skin texture, " +
        "sharp eyes, hair, and clothing fabric detail. Keep the exact same person, facial structure, expression, framing, " +
        "and natural balanced colors without oversaturating or applying artificial filters."

    data class EnhanceResult(
        val success: Boolean,
        val message: String,
        val thumbnail: Bitmap? = null
    )

    fun saveApiKey(context: Context, key: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_API, key.trim())
            .apply()
    }

    fun getApiKey(context: Context): String {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_API, "")
            ?.trim()
            .orEmpty()
    }

    fun saveAutoMode(context: Context, mode: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_AUTO_MODE, mode)
            .apply()
    }

    fun getAutoMode(context: Context): String {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_AUTO_MODE, "OFF")
            ?: "OFF"
    }

    fun isOnline(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } catch (_: Throwable) {
            false
        }
    }

    suspend fun enhanceAndOverwriteUri(context: Context, imageUri: Uri): EnhanceResult = withContext(Dispatchers.IO) {
        val apiKey = getApiKey(context)
        if (apiKey.isBlank()) {
            return@withContext EnhanceResult(
                success = false,
                message = "Configura tu API Key en Equipo (•••)"
            )
        }
        if (!isOnline(context)) {
            return@withContext EnhanceResult(
                success = false,
                message = "Sin internet • Foto limpia con OpenCV local"
            )
        }

        try {
            val rawBytes = context.contentResolver.openInputStream(imageUri)?.use { it.readBytes() }
                ?: return@withContext EnhanceResult(false, "No se pudo leer la fotografía")

            val preparedJpeg = prepareJpegForUpload(rawBytes, maxSide = 1600)
                ?: return@withContext EnhanceResult(false, "Imagen inválida")

            val base64In = Base64.encodeToString(preparedJpeg, Base64.NO_WRAP)

            var enhancedBytes: ByteArray? = null
            var lastError = "Sin respuesta de Estudio IA"

            for (model in CANDIDATE_MODELS) {
                val (bytes, err) = callGeminiImageEdit(apiKey, model, base64In)
                if (bytes != null) {
                    enhancedBytes = bytes
                    break
                } else if (err != null) {
                    lastError = err
                    if (!err.contains("404") && !err.contains("not found", ignoreCase = true)) {
                        break
                    }
                }
            }

            if (enhancedBytes == null) {
                return@withContext EnhanceResult(false, lastError)
            }

            val decoded = BitmapFactory.decodeByteArray(enhancedBytes, 0, enhancedBytes.size)
                ?: return@withContext EnhanceResult(false, "Error decodificando resultado IA")

            val outStream = ByteArrayOutputStream()
            decoded.compress(Bitmap.CompressFormat.JPEG, 96, outStream)
            val finalJpeg = outStream.toByteArray()

            val thumb = Bitmap.createScaledBitmap(decoded, 128, 128, true)
            decoded.recycle()

            val overwritten = overwriteUriBytes(context, imageUri, finalJpeg)
            if (!overwritten) {
                thumb.recycle()
                return@withContext EnhanceResult(false, "No se pudo sobrescribir el archivo")
            }

            EnhanceResult(
                success = true,
                message = "Estudio IA aplicado (Sobrescrita)",
                thumbnail = thumb
            )
        } catch (e: Exception) {
            val reason = e.message?.take(48) ?: "Conexión"
            EnhanceResult(false, "Error Estudio IA: $reason")
        }
    }

    private fun prepareJpegForUpload(rawBytes: ByteArray, maxSide: Int): ByteArray? {
        val bmp = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size) ?: return null
        val longest = max(bmp.width, bmp.height)
        val target = if (longest > maxSide) {
            val scale = maxSide.toFloat() / longest.toFloat()
            val w = max(1, (bmp.width * scale).toInt())
            val h = max(1, (bmp.height * scale).toInt())
            val scaled = Bitmap.createScaledBitmap(bmp, w, h, true)
            bmp.recycle()
            scaled
        } else {
            bmp
        }
        val out = ByteArrayOutputStream()
        target.compress(Bitmap.CompressFormat.JPEG, 92, out)
        target.recycle()
        return out.toByteArray()
    }

    private fun overwriteUriBytes(context: Context, uri: Uri, bytes: ByteArray): Boolean {
        return try {
            context.contentResolver.openOutputStream(uri, "wt")?.use { os ->
                os.write(bytes)
                os.flush()
                true
            } ?: context.contentResolver.openOutputStream(uri, "w")?.use { os ->
                os.write(bytes)
                os.flush()
                true
            } ?: false
        } catch (_: Throwable) {
            try {
                context.contentResolver.openOutputStream(uri)?.use { os ->
                    os.write(bytes)
                    os.flush()
                    true
                } ?: false
            } catch (_: Throwable) {
                false
            }
        }
    }

    private fun callGeminiImageEdit(
        apiKey: String,
        model: String,
        base64Image: String
    ): Pair<ByteArray?, String?> {
        val endpoint =
            "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 20_000
            readTimeout = 45_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        }

        return try {
            val payload = JSONObject().apply {
                put(
                    "contents",
                    JSONArray().put(
                        JSONObject().apply {
                            put(
                                "parts",
                                JSONArray()
                                    .put(JSONObject().put("text", STUDIO_PROMPT))
                                    .put(
                                        JSONObject().put(
                                            "inline_data",
                                            JSONObject().apply {
                                                put("mime_type", "image/jpeg")
                                                put("data", base64Image)
                                            }
                                        )
                                    )
                            )
                        }
                    )
                )
                put(
                    "generationConfig",
                    JSONObject().apply {
                        put("responseModalities", JSONArray().put("TEXT").put("IMAGE"))
                    }
                )
            }

            conn.outputStream.use { os ->
                os.write(payload.toString().toByteArray(Charsets.UTF_8))
                os.flush()
            }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()

            if (code !in 200..299) {
                val errMsg = try {
                    JSONObject(body).optJSONObject("error")?.optString("message") ?: "HTTP $code"
                } catch (_: Throwable) {
                    "HTTP $code"
                }
                val shortErr = errMsg.take(50)
                return Pair(null, "API $code: $shortErr")
            }

            val root = JSONObject(body)
            val candidates = root.optJSONArray("candidates") ?: return Pair(null, "Sin imagen en respuesta")
            for (i in 0 until candidates.length()) {
                val parts = candidates.optJSONObject(i)
                    ?.optJSONObject("content")
                    ?.optJSONArray("parts") ?: continue
                for (j in 0 until parts.length()) {
                    val part = parts.optJSONObject(j) ?: continue
                    val inlineData = part.optJSONObject("inlineData") ?: part.optJSONObject("inline_data")
                    val b64 = inlineData?.optString("data").orEmpty()
                    if (b64.isNotEmpty()) {
                        return Pair(Base64.decode(b64, Base64.DEFAULT), null)
                    }
                }
            }
            Pair(null, "El modelo no devolvió imagen")
        } finally {
            conn.disconnect()
        }
    }
}
