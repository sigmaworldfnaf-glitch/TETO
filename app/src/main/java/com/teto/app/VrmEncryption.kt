
package com.teto.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.InputStream
import java.io.File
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
