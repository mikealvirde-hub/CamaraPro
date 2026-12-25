package com.mike.camara

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max

object AiStudioEnhancer {

    private const val PREFS_NAME = "camara_studio_ia_prefs"
    private const val KEY_API = "gemini_api_key"
    private const val KEY_AUTO_MODE = "auto_ia_mode" // OFF, FRONT, ALL

    // Modelos actuales con soporte de edición de imagen
    private val CANDIDATE_MODELS = listOf(
        "gemini-2.5-flash-image",
        "gemini-2.5-flash-image-preview",
        "gemini-2.0-flash-preview-image-generation"
    )

    private const val STUDIO_PROMPT =
        "Remove all digital camera noise, red and green chroma speckles, and dark grainy artifacts from this photo. " +
        "Give it a clean, smooth, professional studio photographic finish while keeping realistic natural skin texture, " +
        "sharp eyes, hair, and clothing fabric detail. Keep the exact same person, facial structure, expression, framing, " +
        "and natural balanced colors without oversaturating or applying artificial filters."

    data class EnhanceResult(
        val success: Boolean,
        val message: String,
        val thumbnail: Bitmap? = null,
        val resultUri: Uri? = null,
        val missingKey: Boolean = false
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

    suspend fun enhanceAndSave(
        context: Context,
        imageUri: Uri,
        tryOverwrite: Boolean = true
    ): EnhanceResult = withContext(Dispatchers.IO) {
        val apiKey = getApiKey(context)
        if (apiKey.isBlank()) {
            return@withContext EnhanceResult(
                success = false,
                message = "Falta configurar tu API Key en Equipo",
                missingKey = true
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
            var bestError: String? = null

            val endpointsToTry = buildEndpoints(apiKey)
            for (endpoint in endpointsToTry) {
                val (bytes, err) = callGeminiImageEdit(endpoint, base64In)
                if (bytes != null) {
                    enhancedBytes = bytes
                    break
                } else if (err != null) {
                    // No sobrescribir un error de permisos/cuota (400/401/403/429) con un 404
                    if (bestError == null || bestError.startsWith("API 404")) {
                        bestError = err
                    }
                    if (!err.startsWith("API 404")) {
                        break
                    }
                }
            }

            if (enhancedBytes == null) {
                return@withContext EnhanceResult(false, bestError ?: "Sin respuesta de Estudio IA")
            }

            val decoded = BitmapFactory.decodeByteArray(enhancedBytes, 0, enhancedBytes.size)
                ?: return@withContext EnhanceResult(false, "Error decodificando resultado IA")

            val outStream = ByteArrayOutputStream()
            decoded.compress(Bitmap.CompressFormat.JPEG, 96, outStream)
            val finalJpeg = outStream.toByteArray()

            val thumb = Bitmap.createScaledBitmap(decoded, 128, 128, true)
            decoded.recycle()

            if (tryOverwrite && overwriteUriBytes(context, imageUri, finalJpeg)) {
                return@withContext EnhanceResult(
                    success = true,
                    message = "Estudio IA aplicado (Sobrescrita)",
                    thumbnail = thumb,
                    resultUri = imageUri
                )
            }

            val savedUri = saveNewStudioJpeg(context, finalJpeg)
            if (savedUri != null) {
                return@withContext EnhanceResult(
                    success = true,
                    message = "Estudio IA guardado en DCIM/Camara",
                    thumbnail = thumb,
                    resultUri = savedUri
                )
            }

            thumb.recycle()
            EnhanceResult(false, "No se pudo guardar el resultado IA")
        } catch (e: Exception) {
            val reason = e.message?.take(60) ?: "Error de conexión"
            EnhanceResult(false, "Error Estudio IA: $reason")
        }
    }

    private fun buildEndpoints(apiKey: String): List<String> {
        val list = mutableListOf<String>()
        if (apiKey.startsWith("AQ.")) {
            // Clave de Vertex AI Express Mode
            for (model in CANDIDATE_MODELS) {
                list.add("https://aiplatform.googleapis.com/v1/publishers/google/models/$model:generateContent?key=$apiKey")
            }
        } else {
            // Clave estándar de Google AI Studio (AIza...)
            for (model in CANDIDATE_MODELS) {
                list.add("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey")
            }
        }
        return list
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
            } ?: false
        } catch (_: Throwable) {
            false
        }
    }

    private fun saveNewStudioJpeg(context: Context, bytes: ByteArray): Uri? {
        return try {
            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "IMG_STUDIO_IA_$timestamp.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/Camara")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                resolver.openOutputStream(uri)?.use { it.write(bytes) }
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            uri
        } catch (_: Throwable) {
            null
        }
    }

    private fun callGeminiImageEdit(
        endpoint: String,
        base64Image: String
    ): Pair<ByteArray?, String?> {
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
                            put("role", "user")
                            put(
                                "parts",
                                JSONArray()
                                    .put(JSONObject().put("text", STUDIO_PROMPT))
                                    .put(
                                        JSONObject().put(
                                            "inlineData",
                                            JSONObject().apply {
                                                put("mimeType", "image/jpeg")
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
                val shortErr = errMsg.take(65)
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
