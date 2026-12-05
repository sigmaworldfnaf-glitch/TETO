
package com.teto.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.InputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Criptografia local do VRM. A chave AES nunca é gravada no armazenamento do app. */
object VrmEncryption {
    private const val KEY_ALIAS = "teto_vrm_aes_key_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_SIZE = 12
    private const val TAG_BITS = 128
    private const val MAX_MODEL_BYTES = 100 * 1024 * 1024

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .build())
        return generator.generateKey()
    }

    fun hasModel(context: Context): Boolean =
        modelFile(context).isFile && modelFile(context).length() > IV_SIZE + 16

    private fun modelFile(context: Context): File =
        File(File(context.filesDir, "secure"), "teto.vrm.enc")

    /** Criptografa em fluxo para evitar manter o VRM inteiro duplicado na RAM. */
    fun importAndEncrypt(
        context: Context,
        input: java.io.InputStream,
        totalBytes: Long,
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ) {
        val buffered = input.buffered()
        buffered.mark(4)
        val header = ByteArray(4)
        val headerRead = buffered.read(header)
        buffered.reset()
        require(headerRead == 4 &&
            header[0] == 0x67.toByte() && header[1] == 0x6c.toByte() &&
            header[2] == 0x54.toByte() && header[3] == 0x46.toByte()) {
            "O arquivo incluído não parece ser um VRM/GLB válido."
        }
        require(totalBytes in 4..MAX_MODEL_BYTES.toLong()) {
            "O VRM excede o limite de 100 MB ou está vazio."
        }

        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val target = modelFile(context)
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, "teto.vrm.enc.tmp")
        var copied = 0L
        try {
            temp.outputStream().buffered().use { fileOut ->
                fileOut.write(cipher.iv)
                javax.crypto.CipherOutputStream(fileOut, cipher).use { encryptedOut ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = buffered.read(buffer)
                        if (count < 0) break
                        copied += count
                        require(copied <= MAX_MODEL_BYTES) { "O VRM excede o limite de 100 MB." }
                        encryptedOut.write(buffer, 0, count)
                        onProgress(copied.coerceAtMost(totalBytes), totalBytes)
                    }
                }
            }
            require(copied == totalBytes) { "A instalação do VRM foi interrompida. Tente novamente." }
            if (target.exists() && !target.delete()) {
                throw IllegalStateException("Não foi possível substituir o modelo antigo.")
            }
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
            onProgress(totalBytes, totalBytes)
        } catch (error: Exception) {
            temp.delete()
            throw error
        } finally {
            buffered.close()
        }
    }


    /**
     * Baixa o modelo da Release pública e o instala criptografado.
     * O arquivo é salvo temporariamente em disco para descobrir o tamanho real
     * mesmo quando o servidor não informa Content-Length.
     */
    fun downloadAndEncrypt(
        context: Context,
        url: String,
        onProgress: (Int, String) -> Unit = { _, _ -> }
    ) {
        val tempDownload = File(context.cacheDir, "teto-download.tmp")
        var connection: HttpURLConnection? = null
        try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 20_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Teto-Android")
                setRequestProperty("Accept", "application/octet-stream")
            }

            val response = connection.responseCode
            if (response != HttpURLConnection.HTTP_OK) {
                throw IllegalStateException(
                    if (response == HttpURLConnection.HTTP_NOT_FOUND || response == HttpURLConnection.HTTP_FORBIDDEN)
                        "Não foi possível acessar a Release. Confira se o repositório está público e se a tag/arquivo estão corretos."
                    else "Falha ao baixar o modelo (HTTP $response)."
                )
            }

            val expected = connection.contentLengthLong
            if (expected > MAX_MODEL_BYTES) {
                throw IllegalStateException("O modelo excede o limite de 100 MB.")
            }

            var downloaded = 0L
            connection.inputStream.use { input ->
                tempDownload.outputStream().buffered().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        downloaded += count
                        if (downloaded > MAX_MODEL_BYTES) {
                            throw IllegalStateException("O modelo excede o limite de 100 MB.")
                        }
                        output.write(buffer, 0, count)
                        val percent = if (expected > 0L)
                            (downloaded * 70L / expected).toInt().coerceIn(0, 70)
                        else 0
                        onProgress(percent, "Baixando modelo…")
                    }
                }
            }

            if (downloaded < 20L) {
                throw IllegalStateException("O download terminou, mas o arquivo está vazio ou incompleto.")
            }

            onProgress(72, "Download concluído. Criptografando modelo…")
            tempDownload.inputStream().buffered().use { input ->
                importAndEncrypt(context, input, downloaded) { done, total ->
                    val encryptedPercent = if (total > 0L)
                        72 + (done * 28L / total).toInt().coerceIn(0, 28)
                    else 72
                    onProgress(encryptedPercent, "Criptografando modelo…")
                }
            }
            onProgress(100, "Modelo instalado.")
        } finally {
            tempDownload.delete()
            connection?.disconnect()
        }
    }

    /** Abre o VRM descriptografado em fluxo, sem criar uma cópia inteira em RAM. */
    fun openDecryptedStream(context: Context): InputStream {
        val file = modelFile(context)
        require(file.isFile && file.length() > IV_SIZE + 16) { "O modelo da Teto ainda não foi instalado." }
        val input = BufferedInputStream(file.inputStream())
        try {
            val iv = ByteArray(IV_SIZE)
            DataInputStream(input).readFully(iv)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, iv))
            return CipherInputStream(input, cipher)
        } catch (error: Exception) {
            input.close()
            throw error
        }
    }

}
