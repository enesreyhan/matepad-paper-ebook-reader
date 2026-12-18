package com.paperreader.kindle.drive

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom

class DriveAuthManager(private val context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var clientId: String
        get() = prefs.getString(KEY_CLIENT_ID, "")?.replace(Regex("\\s+"), "").orEmpty()
        set(value) = prefs.edit().putString(KEY_CLIENT_ID, value.replace(Regex("\\s+"), "")).apply()

    var clientSecret: String
        get() = prefs.getString(KEY_CLIENT_SECRET, "")?.replace(Regex("\\s+"), "").orEmpty()
        set(value) = prefs.edit().putString(KEY_CLIENT_SECRET, value.replace(Regex("\\s+"), "")).apply()

    fun isSignedIn(): Boolean = !prefs.getString(KEY_REFRESH_TOKEN, null).isNullOrBlank() ||
        !prefs.getString(KEY_ACCESS_TOKEN, null).isNullOrBlank()

    fun hasDriveWriteScope(): Boolean = prefs.getBoolean(KEY_WRITE_SCOPE, false)

    fun signOut() {
        prefs.edit()
            .remove(KEY_ACCESS_TOKEN)
            .remove(KEY_REFRESH_TOKEN)
            .remove(KEY_EXPIRES_AT)
            .remove(KEY_WRITE_SCOPE)
            .apply()
    }

    fun getValidAccessToken(): String? {
        val token = prefs.getString(KEY_ACCESS_TOKEN, null)
        val expiresAt = prefs.getLong(KEY_EXPIRES_AT, 0L)
        if (!token.isNullOrBlank() && System.currentTimeMillis() < expiresAt - 60_000L) {
            return token
        }
        val refresh = prefs.getString(KEY_REFRESH_TOKEN, null) ?: return null
        return refreshAccessToken(refresh)
    }

    /**
     * Runs OAuth 2.0 Authorization Code + PKCE flow via a loopback HTTP listener on 127.0.0.1.
     * Works on HarmonyOS / MatePad Paper without Google Play Services.
     * Must be called from a background thread.
     */
    fun signInWithLoopback(onLaunchBrowser: (Intent) -> Unit): Result<Unit> {
        val cid = clientId
        if (cid.isBlank()) {
            return Result.failure(IllegalStateException("Lütfen önce Google OAuth Client ID girin."))
        }

        val verifier = generateCodeVerifier()
        val challenge = generateCodeChallenge(verifier)
        val state = generateCodeVerifier().take(24)

        var server: ServerSocket? = null
        return try {
            server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
            server.soTimeout = 120_000
            val port = server.localPort
            val redirectUri = "http://127.0.0.1:$port"

            val authUrl = Uri.parse("https://accounts.google.com/o/oauth2/v2/auth").buildUpon()
                .appendQueryParameter("client_id", cid)
                .appendQueryParameter("redirect_uri", redirectUri)
                .appendQueryParameter("response_type", "code")
                .appendQueryParameter("scope", "https://www.googleapis.com/auth/drive")
                .appendQueryParameter("code_challenge", challenge)
                .appendQueryParameter("code_challenge_method", "S256")
                .appendQueryParameter("access_type", "offline")
                .appendQueryParameter("prompt", "consent")
                .appendQueryParameter("state", state)
                .build()

            val intent = Intent(Intent.ACTION_VIEW, authUrl).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            onLaunchBrowser(intent)

            val socket = server.accept()
            socket.use { client ->
                val reader = BufferedReader(InputStreamReader(client.getInputStream()))
                val requestLine = reader.readLine().orEmpty()
                val query = requestLine.substringAfter("GET ", "")
                    .substringBefore(" HTTP/")
                    .substringAfter("?", "")
                val params = parseQueryParams(query)

                val htmlResponse: String
                val code = params["code"]
                val returnedState = params["state"]
                val error = params["error"]

                val result: Result<Unit> = if (!error.isNullOrBlank()) {
                    htmlResponse = "<html><body><h2>Giriş iptal edildi: $error</h2></body></html>"
                    Result.failure(IllegalStateException("Google girişi başarısız: $error"))
                } else if (code.isNullOrBlank() || returnedState != state) {
                    htmlResponse = "<html><body><h2>Geçersiz yanıt.</h2></body></html>"
                    Result.failure(IllegalStateException("OAuth doğrulama kodu alınamadı."))
                } else {
                    htmlResponse = "<html><body style='font-family:sans-serif;text-align:center;padding:40px;'>" +
                        "<h2>Giriş Başarılı</h2><p>PaperReader uygulamasına dönebilirsiniz.</p></body></html>"
                    exchangeCodeForTokens(cid, clientSecret, code, verifier, redirectUri)
                }

                val writer = OutputStreamWriter(client.getOutputStream(), Charsets.UTF_8)
                writer.write("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nConnection: close\r\n\r\n$htmlResponse")
                writer.flush()
                result
            }
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            try {
                server?.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun exchangeCodeForTokens(
        cid: String,
        csecret: String,
        code: String,
        verifier: String,
        redirectUri: String
    ): Result<Unit> {
        val body = buildString {
            append("client_id=").append(enc(cid))
            if (csecret.isNotBlank()) {
                append("&client_secret=").append(enc(csecret))
            }
            append("&code=").append(enc(code))
            append("&code_verifier=").append(enc(verifier))
            append("&redirect_uri=").append(enc(redirectUri))
            append("&grant_type=authorization_code")
        }
        return postTokenRequest(body)
    }

    private fun refreshAccessToken(refreshToken: String): String? {
        val cid = clientId
        if (cid.isBlank()) return null
        val body = buildString {
            append("client_id=").append(enc(cid))
            if (clientSecret.isNotBlank()) {
                append("&client_secret=").append(enc(clientSecret))
            }
            append("&refresh_token=").append(enc(refreshToken))
            append("&grant_type=refresh_token")
        }
        val res = postTokenRequest(body)
        return if (res.isSuccess) prefs.getString(KEY_ACCESS_TOKEN, null) else null
    }

    private fun postTokenRequest(formBody: String): Result<Unit> {
        return try {
            val conn = (URL("https://oauth2.googleapis.com/token").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 15_000
                readTimeout = 15_000
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            }
            conn.outputStream.use { it.write(formBody.toByteArray(Charsets.UTF_8)) }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream.bufferedReader().use { it.readText() }
            if (code !in 200..299) {
                return Result.failure(IllegalStateException("Token hatası ($code): $text"))
            }

            val json = JSONObject(text)
            val accessToken = json.getString("access_token")
            val expiresIn = json.optLong("expires_in", 3600L)
            val refreshToken = json.optString("refresh_token", "")

            val editor = prefs.edit()
                .putString(KEY_ACCESS_TOKEN, accessToken)
                .putLong(KEY_EXPIRES_AT, System.currentTimeMillis() + expiresIn * 1000L)
                .putBoolean(KEY_WRITE_SCOPE, true)
            if (refreshToken.isNotBlank()) {
                editor.putString(KEY_REFRESH_TOKEN, refreshToken)
            }
            editor.apply()
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun generateCodeVerifier(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    private fun generateCodeChallenge(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        return Base64.encodeToString(digest, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    private fun parseQueryParams(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        return query.split("&").mapNotNull { pair ->
            val idx = pair.indexOf('=')
            if (idx <= 0) null
            else {
                val k = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
                val v = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                k to v
            }
        }.toMap()
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    companion object {
        private const val PREFS_NAME = "paper_reader_drive_auth"
        private const val KEY_CLIENT_ID = "client_id"
        private const val KEY_CLIENT_SECRET = "client_secret"
        private const val KEY_ACCESS_TOKEN = "access_token"
        private const val KEY_REFRESH_TOKEN = "refresh_token"
        private const val KEY_EXPIRES_AT = "expires_at"
        private const val KEY_WRITE_SCOPE = "has_write_scope"
    }
}
