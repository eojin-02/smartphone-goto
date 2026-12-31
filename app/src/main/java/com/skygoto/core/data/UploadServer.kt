package com.skygoto.core.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.net.URI
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.*

internal object UploadServer {
    const val REMOTE = "https://175.196.179.73:8247"
    const val LOCAL = "http://127.0.0.1:8080"
    private const val ALIAS = "goto.upload.v1"
    fun current(ctx: Context) = DngUploadWorker.prefs(ctx).getString("destination", LOCAL) ?: LOCAL

    fun address(input: String): String {
        val value = input.trim().trimEnd('/')
        val uri = runCatching { URI(value) }.getOrNull()
        require(uri != null && uri.scheme == "https" && uri.host != null &&
            uri.host.matches(Regex("[a-zA-Z0-9.-]+")) &&
            (uri.port == -1 || uri.port in 1..65535) && value == "https://" + uri.host +
            (if (uri.port == -1) "" else ":${uri.port}")) { "HTTPS 주소와 포트만 입력하세요." }
        return value
    }

    @Synchronized private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return store.getKey(ALIAS, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }

    fun save(ctx: Context, base: String, token: String) {
        val edit = DngUploadWorker.prefs(ctx).edit()
        if (base != LOCAL) {
            address(base).also { require(it == base) }
            if (token.isNotEmpty()) {
                require(token.matches(Regex("[A-Za-z0-9._~+/-]+=*"))) { "Bearer 없이 접속 키만 입력하세요." }
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, key())
                cipher.updateAAD(base.toByteArray())
                check(cipher.iv.size == 12)
                edit.putString("key:$base", Base64.encodeToString(cipher.iv + cipher.doFinal(token.toByteArray()), Base64.NO_WRAP))
            } else readToken(ctx, base)
        }
        check(edit.putString("destination", base).commit())
    }

    private fun readToken(ctx: Context, base: String): String = runCatching {
        val bytes = Base64.decode(checkNotNull(DngUploadWorker.prefs(ctx).getString("key:$base", null)), Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(base.toByteArray())
        String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8)
    }.getOrElse { error("이 주소의 접속 키를 다시 입력하세요.") }

    fun client(ctx: Context, base: String): DngApi {
        if (base == LOCAL) return DngApi(LOCAL)
        require(address(base) == base)
        val token = readToken(ctx, base)
        val ca = ctx.assets.open("goto-ca.crt").use {
            CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate
        }
        ca.checkValidity()
        val roots = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("goto", ca)
        }
        val managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(roots) }
        val tls = SSLContext.getInstance("TLS").apply { init(null, managers.trustManagers, null) }
        return DngApi(base) { connection ->
            require(connection is HttpsURLConnection)
            connection.sslSocketFactory = tls.socketFactory
            connection.setRequestProperty("Authorization", "Bearer $token")
        }
    }
}
