package com.happ.proxyfinder

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.KeyStore
import java.security.spec.MGF1ParameterSpec
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource

internal data class GitHubDeviceAuthorization(
    val deviceCode: String,
    val userCode: String,
    val verificationUri: String,
    val expiresInSeconds: Int,
    val intervalSeconds: Int
)

internal data class GitHubPublishResult(val commitSha: String, val uploadedCount: Int)

internal fun selectVerifiedForPublication(items: Iterable<ProxyItem>, limit: Int): List<ProxyItem> {
    require(limit in 1..500) { "Количество конфигураций должно быть от 1 до 500." }
    return rankExportableProxies(items)
        .filter { singBoxOutboundForProbe(it) != null }
        .take(limit)
}

internal class GitHubPublisher(context: Context) {
    companion object {
        const val CLIENT_ID = "Iv23liFE5Z4pwFcBLtST"
        const val SUBSCRIPTION_URL = "https://kinderdmitry.github.io/Scaner-proxy/sub/all.txt"
        private const val REPO = "kinderDmitry/Scaner-proxy"
        private const val DEVICE_URL = "https://github.com/login/device/code"
        private const val TOKEN_URL = "https://github.com/login/oauth/access_token"
        private const val CONTENT_URL = "https://api.github.com/repos/" + REPO + "/contents/incoming/upload.json"
        private const val KEY_ALIAS = "scaner_proxy_github_token_v1"
        private const val PREFS = "github_device_auth"
        private const val TOKEN = "encrypted_bundle"
        private const val PUBLIC_KEY = """-----BEGIN PUBLIC KEY-----
MIIBojANBgkqhkiG9w0BAQEFAAOCAY8AMIIBigKCAYEA0SRXwL2hJWw8LTVdflP9
rd867ijvDyg4IRX0fc3AAN9NC9UZL2wPU0+7ZSzrSon5+wR3CfOsLp9UGnzo1Ks+
ZPJkWE2aDSs80WpNgzD5Ca7dqOLvVnRQa+KCT9zxWc9LdY3ksyNwZ3n7wFfskLdW
Uy9L4e3+vn+tGGexZJ4ddoffTF2oz+XLhQZTrjTYBp3o8HKoq87R54GMCWn48tbQ
vUaYFgPT2Y6A5gRxkbo+AjkBNHyU2PW4uavJsh+gD1UFbKtD9YeXVxdZKxsJxd+3
/JlflR8UBWqiGQLACHsDso8+U8DWz9MGEgvft+9EAHnb/YgWwGQ+4cDX7XiUBDXl
4kTlCBwJThtGO+xTZnKXVcR3OnTBOUf3m0muNYXI+QbD1pKZnqvmSL13rdRcT4o3
U5IFvLE1CKuORQoDqlU13SF9cI5XK8q1/e7R3lvkVWwFO0cs/gj9UTTThCHcMzw/
gvlzQSpXKkeq1vtZwT7FzJUWU9PO3/b+8Fd3KHINwc//AgMBAAE=
-----END PUBLIC KEY-----"""
    }

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isConnected() = prefs.contains(TOKEN)
    fun disconnect() { prefs.edit().remove(TOKEN).apply() }

    suspend fun beginDeviceAuthorization() = withContext(Dispatchers.IO) {
        val json = postForm(DEVICE_URL, mapOf("client_id" to CLIENT_ID, "scope" to "offline_access"))
        GitHubDeviceAuthorization(
            json.getString("device_code"),
            json.getString("user_code"),
            json.getString("verification_uri"),
            json.optInt("expires_in", 900),
            json.optInt("interval", 5).coerceAtLeast(1)
        )
    }

    suspend fun awaitDeviceAuthorization(auth: GitHubDeviceAuthorization, onWaiting: suspend (String) -> Unit) =
        withContext(Dispatchers.IO) {
            val deadline = System.currentTimeMillis() + auth.expiresInSeconds * 1000L
            var interval = auth.intervalSeconds
            while (System.currentTimeMillis() < deadline) {
                delay(interval * 1000L)
                val response = postForm(TOKEN_URL, mapOf(
                    "client_id" to CLIENT_ID,
                    "device_code" to auth.deviceCode,
                    "grant_type" to "urn:ietf:params:oauth:grant-type:device_code",
                    "repository_id" to "1431997529"
                ))
                when (response.optString("error")) {
                    "" -> {
                        val access = response.optString("access_token")
                        check(access.isNotBlank()) { "GitHub не вернул токен авторизации." }
                        val now = System.currentTimeMillis()
                        val bundle = JSONObject()
                            .put("access_token", access)
                            .put("refresh_token", response.optString("refresh_token"))
                            .put("expires_at", now + response.optLong("expires_in", 28800L) * 1000L)
                            .put("refresh_expires_at", now + response.optLong("refresh_token_expires_in", 15897600L) * 1000L)
                        storeBundle(bundle.toString())
                        return@withContext
                    }
                    "authorization_pending" -> onWaiting("Ожидаем подтверждения на GitHub…")
                    "slow_down" -> { interval += 5; onWaiting("GitHub просит опрашивать реже…") }
                    "access_denied" -> error("Авторизация отклонена на GitHub.")
                    "expired_token" -> error("Одноразовый код истёк. Начни подключение заново.")
                    else -> error(response.optString("error_description").ifBlank { "Ошибка GitHub Device Flow." })
                }
            }
            error("Время действия кода истекло. Начни подключение заново.")
        }

    suspend fun publish(payload: String, count: Int): GitHubPublishResult = withContext(Dispatchers.IO) {
        require(count in 1..500)
        require(payload.isNotBlank() && payload.toByteArray(Charsets.UTF_8).size <= 2 * 1024 * 1024) {
            "JSON пустой или превышает лимит 2 МБ."
        }
        val token = validToken()
        val envelope = encryptPayload(payload)
        val existing = apiRequest("GET", token, null, setOf(200, 404))
        val sha = if (existing.first == 200) JSONObject(existing.second).optString("sha") else ""
        if (existing.first == 200) check(sha.isNotBlank()) { "GitHub не вернул SHA предыдущей загрузки." }
        val body = JSONObject()
            .put("message", "Publish verified multi-protocol HAPP catalog from Scaner Proxy X Android")
            .put("content", Base64.encodeToString((envelope.toString(2) + "\n").toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
            .put("branch", "main")
        if (sha.isNotBlank()) body.put("sha", sha)
        val saved = apiRequest("PUT", token, body.toString(), setOf(200, 201))
        val result = JSONObject(saved.second)
        val commit = result.optJSONObject("commit")?.optString("sha").orEmpty()
        val file = result.optJSONObject("content")?.optString("sha").orEmpty()
        check(commit.isNotBlank() && file.isNotBlank()) { "GitHub не подтвердил запись файла." }
        GitHubPublishResult(commit, count)
    }

    private suspend fun validToken(): String {
        val bundle = readBundle() ?: error("GitHub не подключён.")
        if (bundle.optLong("expires_at") > System.currentTimeMillis() + 60000L) return bundle.getString("access_token")
        val refresh = bundle.optString("refresh_token")
        if (refresh.isBlank() || bundle.optLong("refresh_expires_at") <= System.currentTimeMillis()) {
            disconnect()
            error("Срок авторизации GitHub истёк. Подключи аккаунт повторно.")
        }
        return try {
            val updated = postForm(TOKEN_URL, mapOf(
                "client_id" to CLIENT_ID,
                "grant_type" to "refresh_token",
                "refresh_token" to refresh
            ))
            val access = updated.optString("access_token")
            check(access.isNotBlank()) { "GitHub не выдал обновлённый токен." }
            val now = System.currentTimeMillis()
            val next = JSONObject()
                .put("access_token", access)
                .put("refresh_token", updated.optString("refresh_token", refresh))
                .put("expires_at", now + updated.optLong("expires_in", 28800L) * 1000L)
                .put("refresh_expires_at", now + updated.optLong("refresh_token_expires_in", 15552000L) * 1000L)
            storeBundle(next.toString())
            access
        } catch (e: Exception) {
            disconnect()
            throw IllegalStateException("Не удалось обновить авторизацию GitHub. Подключи аккаунт повторно.", e)
        }
    }

    private fun postForm(url: String, fields: Map<String, String>): JSONObject {
        val data = fields.entries.joinToString("&") {
            URLEncoder.encode(it.key, "UTF-8") + "=" + URLEncoder.encode(it.value, "UTF-8")
        }
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.connectTimeout = 15000
            c.readTimeout = 20000
            c.doOutput = true
            c.setRequestProperty("Accept", "application/json")
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            c.outputStream.use { it.write(data.toByteArray(Charsets.UTF_8)) }
            val status = c.responseCode
            val stream = if (status in 200..299) c.inputStream else c.errorStream
            val raw = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            val json = JSONObject(raw.ifBlank { "{}" })
            if (status !in 200..299 && json.optString("error").isBlank()) error("GitHub OAuth HTTP " + status)
            return json
        } finally { c.disconnect() }
    }

    private fun apiRequest(method: String, token: String, body: String?, accepted: Set<Int>): Pair<Int, String> {
        val c = URL(CONTENT_URL).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 15000
            c.readTimeout = 30000
            c.setRequestProperty("Authorization", "Bearer " + token)
            c.setRequestProperty("Accept", "application/vnd.github+json")
            c.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val status = c.responseCode
            val stream = if (status in 200..299) c.inputStream else c.errorStream
            val raw = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (status !in accepted) {
                val message = runCatching { JSONObject(raw).optString("message") }.getOrNull().orEmpty()
                when (status) {
                    401 -> error("GitHub отклонил авторизацию. Подключи аккаунт заново.")
                    403 -> error("Нет права Contents: Read and write у GitHub App.")
                    404 -> error("GitHub не видит репозиторий. Проверь установку GitHub App.")
                    409, 422 -> error("Конфликт записи в main: " + message)
                    else -> error("GitHub API HTTP " + status + ": " + message)
                }
            }
            return status to raw
        } finally { c.disconnect() }
    }

    private fun encryptPayload(clearText: String): JSONObject {
        val aes = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val iv = ByteArray(12).also { java.security.SecureRandom().nextBytes(it) }
        val aesCipher = Cipher.getInstance("AES/GCM/NoPadding")
        aesCipher.init(Cipher.ENCRYPT_MODE, aes, GCMParameterSpec(128, iv))
        val cipherText = aesCipher.doFinal(clearText.toByteArray(Charsets.UTF_8))
        val keyData = Base64.decode(
            PUBLIC_KEY.replace("-----BEGIN PUBLIC KEY-----", "").replace("-----END PUBLIC KEY-----", ""),
            Base64.DEFAULT
        )
        val publicKey = java.security.KeyFactory.getInstance("RSA")
            .generatePublic(java.security.spec.X509EncodedKeySpec(keyData))
        val rsa = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding")
        rsa.init(Cipher.ENCRYPT_MODE, publicKey, OAEPParameterSpec(
            "SHA-256", "MGF1", MGF1ParameterSpec.SHA256, javax.crypto.spec.PSource.PSpecified.DEFAULT
        ))
        return JSONObject()
            .put("encrypted", true)
            .put("algorithm", "AES-256-GCM+RSA-OAEP-256")
            .put("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
            .put("ciphertext", Base64.encodeToString(cipherText, Base64.NO_WRAP))
            .put("wrappedKey", Base64.encodeToString(rsa.doFinal(aes.encoded), Base64.NO_WRAP))
    }

    private fun storeBundle(value: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keystoreKey())
        val packed = cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        prefs.edit().putString(TOKEN, Base64.encodeToString(packed, Base64.NO_WRAP)).apply()
    }

    private fun readBundle(): JSONObject? {
        val packedText = prefs.getString(TOKEN, null) ?: return null
        return try {
            val packed = Base64.decode(packedText, Base64.NO_WRAP)
            require(packed.size > 12)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, keystoreKey(), GCMParameterSpec(128, packed.copyOfRange(0, 12)))
            JSONObject(String(cipher.doFinal(packed.copyOfRange(12, packed.size)), Charsets.UTF_8))
        } catch (e: Exception) {
            disconnect()
            throw IllegalStateException("Сохранённая авторизация повреждена. Подключи GitHub заново.", e)
        }
    }

    private fun keystoreKey(): java.security.Key {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        store.getKey(KEY_ALIAS, null)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(
            KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true).build())
        return generator.generateKey()
    }

    fun openVerificationPage(context: Context, url: String) {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
