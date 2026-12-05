
package com.teto.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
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

    fun importAndEncrypt(context: Context, input: java.io.InputStream) {
        val output = ByteArrayOutputStream()
        input.use { stream ->
            val buffer = ByteArray(64 * 1024)
            var total = 0
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                total += count
                require(total <= MAX_MODEL_BYTES) {
                    "O VRM excede o limite de 100 MB."
                }
                output.write(buffer, 0, count)
            }
        }

        val plain = output.toByteArray()
        require(plain.size >= 4 &&
            plain[0] == 0x67.toByte() &&
            plain[1] == 0x6c.toByte() &&
            plain[2] == 0x54.toByte() &&
            plain[3] == 0x46.toByte()) {
            "O arquivo selecionado não parece ser um VRM/GLB válido."
        }

        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.doFinal(plain)

        val target = modelFile(context)
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, "teto.vrm.enc.tmp")

        temp.outputStream().use { stream ->
            stream.write(cipher.iv)
            stream.write(encrypted)
            stream.flush()
        }

        if (target.exists() && !target.delete()) {
            throw IllegalStateException("Não foi possível substituir o modelo antigo.")
        }

        if (!temp.renameTo(target)) {
            temp.copyTo(target, overwrite = true)
            temp.delete()
        }
    }

    fun decryptToBase64(context: Context): String {
        val file = modelFile(context)
        if (!file.isFile || file.length() <= IV_SIZE + 16) return ""

        val bytes = file.readBytes()
        val iv = bytes.copyOfRange(0, IV_SIZE)
        val encrypted = bytes.copyOfRange(IV_SIZE, bytes.size)

        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            key(),
            GCMParameterSpec(TAG_BITS, iv)
        )

        val plain = cipher.doFinal(encrypted)
        return Base64.encodeToString(plain, Base64.NO_WRAP)
    }
}
