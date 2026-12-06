package com.teto.app

import android.content.Context
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Armazenamento permanente do VRM no espaço PRIVADO do app (filesDir/secure/).
 *
 * - As pastas são criadas automaticamente (ensureStorage).
 * - O modelo é baixado uma única vez, criptografado (AES-GCM) e verificado.
 * - Nas próximas inicializações o modelo é lido direto do celular.
 * - A chave AES nunca é gravada no armazenamento do app (fica no Android Keystore).
 */
object VrmEncryption {
    private const val KEY_ALIAS = "teto_vrm_aes_key_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_SIZE = 12
    private const val TAG_BITS = 128
    private const val TAG_BYTES = TAG_BITS / 8
    /** Cada bloco de 128 KB é criptografado/autenticado separadamente (leitura rápida e em fluxo). */
    private const val CHUNK = 128 * 1024
    private const val WRAP_LEN = 32 + TAG_BYTES      // chave do arquivo (32) + tag
    private const val NONCE_BASE = 8
    /** Cabeçalho v2: magic(4) + IV da chave(12) + chave protegida(48) + nonce base(8). */
    private const val HEADER_SIZE = 4 + IV_SIZE + WRAP_LEN + NONCE_BASE
    private val MAGIC = byteArrayOf(0x54, 0x56, 0x52, 0x32) // "TVR2"
    private const val MAX_MODEL_BYTES = 100 * 1024 * 1024

    private const val DIR_NAME = "secure"
    private const val FILE_NAME = "teto.vrm.enc"
    private const val STORE_PREFS = "teto_model_store"
    private const val PREF_PLAIN_SIZE = "plain_size"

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

    private fun keyExists(): Boolean = try {
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.containsAlias(KEY_ALIAS)
    } catch (_: Exception) {
        false
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(STORE_PREFS, Context.MODE_PRIVATE)

    private fun modelFile(context: Context): File =
        File(File(context.filesDir, DIR_NAME), FILE_NAME)

    /** Cria a pasta privada do modelo, se ainda não existir. */
    fun ensureStorage(context: Context): File {
        val dir = File(context.filesDir, DIR_NAME)
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
            throw IOException("Não foi possível criar a pasta privada do modelo.")
        }
        return dir
    }

    /** Remove o modelo salvo (e seus metadados) para permitir um novo download limpo. */
    fun deleteModel(context: Context) {
        val file = modelFile(context)
        file.delete()
        File(file.parentFile, "$FILE_NAME.tmp").delete()
        prefs(context).edit().remove(PREF_PLAIN_SIZE).apply()
    }

    private fun chunkCount(plain: Long): Long = (plain + CHUNK - 1) / CHUNK

    private fun encryptedLength(plain: Long): Long =
        HEADER_SIZE + plain + TAG_BYTES * chunkCount(plain)

    private fun nonceFor(base: ByteArray, index: Long): ByteArray {
        val n = ByteArray(IV_SIZE)
        System.arraycopy(base, 0, n, 0, NONCE_BASE)
        val i = index.toInt()
        n[8] = (i ushr 24).toByte(); n[9] = (i ushr 16).toByte()
        n[10] = (i ushr 8).toByte(); n[11] = i.toByte()
        return n
    }

    private fun hasV2Magic(file: File): Boolean = try {
        file.inputStream().use {
            val h = ByteArray(4)
            DataInputStream(it).readFully(h)
            h.contentEquals(MAGIC)
        }
    } catch (_: Exception) {
        false
    }

    /**
     * Verificação rápida (sem descriptografar): o arquivo existe, está no formato atual,
     * a chave ainda existe no Keystore e o tamanho bate com o registrado na instalação.
     * Se algo estiver inconsistente (ex.: formato antigo, backup restaurado em outro
     * aparelho), o modelo é apagado e o app volta a oferecer o download.
     */
    fun hasModel(context: Context): Boolean {
        val file = modelFile(context)
        if (!file.isFile) return false
        val stored = prefs(context).getLong(PREF_PLAIN_SIZE, -1L)
        if (file.length() <= HEADER_SIZE || stored <= 0L || !keyExists() ||
            !hasV2Magic(file) || file.length() != encryptedLength(stored)) {
            deleteModel(context)
            return false
        }
        return true
    }

    /** Tamanho do VRM já descriptografado, em bytes (ou -1 se não houver modelo). */
    fun modelSizeBytes(context: Context): Long =
        if (hasModel(context)) prefs(context).getLong(PREF_PLAIN_SIZE, -1L) else -1L

    private fun mb(bytes: Long): String =
        String.format(Locale.getDefault(), "%.1f", bytes / 1048576.0)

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
            "O arquivo baixado não parece ser um VRM/GLB válido."
        }
        require(totalBytes in 4..MAX_MODEL_BYTES.toLong()) {
            "O VRM excede o limite de 100 MB ou está vazio."
        }

        val random = SecureRandom()
        val fileKeyBytes = ByteArray(32).also { random.nextBytes(it) }
        val baseNonce = ByteArray(NONCE_BASE).also { random.nextBytes(it) }
        // A chave do arquivo é protegida pela chave do Android Keystore (uma única chamada).
        val wrapCipher = Cipher.getInstance(TRANSFORMATION)
        wrapCipher.init(Cipher.ENCRYPT_MODE, key())
        val wrapIv = wrapCipher.iv
        val wrapped = wrapCipher.doFinal(fileKeyBytes)
        check(wrapIv.size == IV_SIZE && wrapped.size == WRAP_LEN) { "Falha ao proteger a chave do modelo." }
        val fileKey = SecretKeySpec(fileKeyBytes, "AES")

        val dir = ensureStorage(context)
        val target = modelFile(context)
        val temp = File(dir, "$FILE_NAME.tmp")
        var copied = 0L
        try {
            temp.outputStream().buffered(CHUNK).use { fileOut ->
                fileOut.write(MAGIC)
                fileOut.write(wrapIv)
                fileOut.write(wrapped)
                fileOut.write(baseNonce)
                val data = DataInputStream(buffered)
                val chunk = ByteArray(CHUNK)
                var index = 0L
                while (copied < totalBytes) {
                    val want = minOf(CHUNK.toLong(), totalBytes - copied).toInt()
                    try {
                        data.readFully(chunk, 0, want)
                    } catch (_: EOFException) {
                        throw IllegalStateException("A instalação do VRM foi interrompida. Tente novamente.")
                    }
                    val last = copied + want == totalBytes
                    val cipher = Cipher.getInstance(TRANSFORMATION)
                    cipher.init(Cipher.ENCRYPT_MODE, fileKey, GCMParameterSpec(TAG_BITS, nonceFor(baseNonce, index)))
                    cipher.updateAAD(byteArrayOf((if (last) 1 else 0).toByte()))
                    fileOut.write(cipher.doFinal(chunk, 0, want))
                    copied += want
                    index++
                    onProgress(copied, totalBytes)
                }
            }
            prefs(context).edit().remove(PREF_PLAIN_SIZE).apply()
            if (target.exists() && !target.delete()) {
                throw IllegalStateException("Não foi possível substituir o modelo antigo.")
            }
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
            prefs(context).edit().putLong(PREF_PLAIN_SIZE, totalBytes).commit()
            onProgress(totalBytes, totalBytes)
        } catch (error: Exception) {
            temp.delete()
            throw error
        } finally {
            buffered.close()
        }
    }

    /**
     * Confere o arquivo salvo lendo-o por completo: a tag do AES-GCM autentica
     * todos os bytes, então qualquer corrupção é detectada. Também confere a
     * assinatura GLB ("glTF") e o tamanho esperado.
     */
    fun verifyStoredModel(
        context: Context,
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ) {
        val expected = prefs(context).getLong(PREF_PLAIN_SIZE, -1L)
        check(modelFile(context).isFile && expected > 0L) { "O modelo não foi encontrado após salvar." }

        var total = 0L
        openDecryptedStream(context).use { input ->
            val header = ByteArray(4)
            DataInputStream(input).readFully(header)
            check(header[0] == 0x67.toByte() && header[1] == 0x6c.toByte() &&
                header[2] == 0x54.toByte() && header[3] == 0x46.toByte()) {
                "O arquivo salvo não possui assinatura GLB."
            }
            total = 4L
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                onProgress(total.coerceAtMost(expected), expected)
            }
        }
        check(total == expected) { "O arquivo salvo tem $total bytes, mas eram esperados $expected." }
    }

    /**
     * Baixa o modelo da Release pública, instala criptografado e verifica.
     * O arquivo é salvo temporariamente em disco para descobrir o tamanho real
     * mesmo quando o servidor não informa Content-Length.
     *
     * Progresso: 0–60% download, 60–80% criptografia, 80–100% verificação.
     * O texto do estágio já inclui os MB (ex.: "Baixando modelo… 12.3 MB / 45.0 MB").
     */
    fun downloadAndEncrypt(
        context: Context,
        url: String,
        onProgress: (Int, String) -> Unit = { _, _ -> }
    ) {
        var lastEmit = 0L
        fun emit(percent: Int, text: String, force: Boolean = false) {
            val now = SystemClock.elapsedRealtime()
            if (!force && now - lastEmit < 150L) return
            lastEmit = now
            onProgress(percent.coerceIn(0, 100), text)
        }

        ensureStorage(context) // cria as pastas automaticamente
        val tempDownload = File(context.cacheDir, "teto-download.tmp")
        tempDownload.delete()
        var connection: HttpURLConnection? = null
        try {
            emit(0, "Conectando à Release…", force = true)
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
                        if (expected > 0L) {
                            emit(
                                (downloaded * 60L / expected).toInt(),
                                "Baixando modelo… ${mb(downloaded)} MB / ${mb(expected)} MB"
                            )
                        } else {
                            emit(0, "Baixando modelo… ${mb(downloaded)} MB baixados")
                        }
                    }
                }
            }

            if (downloaded < 20L) {
                throw IllegalStateException("O download terminou, mas o arquivo está vazio ou incompleto.")
            }
            if (expected > 0L && downloaded != expected) {
                throw IllegalStateException(
                    "Download incompleto: ${mb(downloaded)} MB de ${mb(expected)} MB. Tente novamente."
                )
            }

            emit(60, "Download concluído (${mb(downloaded)} MB). Salvando com segurança…", force = true)
            tempDownload.inputStream().buffered().use { input ->
                importAndEncrypt(context, input, downloaded) { done, total ->
                    val pct = if (total > 0L) 60 + (done * 20L / total).toInt() else 60
                    emit(pct, "Salvando no celular… ${mb(done)} MB / ${mb(total)} MB")
                }
            }

            emit(80, "Verificando o arquivo salvo…", force = true)
            try {
                verifyStoredModel(context) { done, total ->
                    val pct = if (total > 0L) 80 + (done * 20L / total).toInt() else 80
                    emit(pct, "Verificando o arquivo salvo… ${mb(done)} MB / ${mb(total)} MB")
                }
            } catch (error: Exception) {
                deleteModel(context)
                throw IllegalStateException(
                    "O arquivo salvo não passou na verificação. Tente baixar novamente.", error
                )
            }
            emit(100, "Modelo instalado e verificado (${mb(downloaded)} MB).", force = true)
        } finally {
            tempDownload.delete()
            connection?.disconnect()
        }
    }

    /** Abre o VRM descriptografado em fluxo (blocos de 128 KB), sem cópia inteira em RAM. */
    fun openDecryptedStream(context: Context): InputStream {
        val file = modelFile(context)
        val plain = prefs(context).getLong(PREF_PLAIN_SIZE, -1L)
        require(file.isFile && plain > 0L && file.length() > HEADER_SIZE) {
            "O modelo da Teto ainda não foi instalado."
        }
        val input = BufferedInputStream(file.inputStream(), CHUNK)
        try {
            val data = DataInputStream(input)
            val magic = ByteArray(4).also { data.readFully(it) }
            require(magic.contentEquals(MAGIC)) { "Formato do modelo desconhecido. Baixe novamente." }
            val wrapIv = ByteArray(IV_SIZE).also { data.readFully(it) }
            val wrapped = ByteArray(WRAP_LEN).also { data.readFully(it) }
            val baseNonce = ByteArray(NONCE_BASE).also { data.readFully(it) }
            val unwrap = Cipher.getInstance(TRANSFORMATION)
            unwrap.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, wrapIv))
            val fileKey = SecretKeySpec(unwrap.doFinal(wrapped), "AES")
            return ChunkDecryptStream(input, fileKey, baseNonce, plain)
        } catch (error: Exception) {
            input.close()
            throw error
        }
    }

    /** Lê e autentica um bloco por vez; qualquer corrupção ou truncamento vira IOException. */
    private class ChunkDecryptStream(
        private val input: InputStream,
        private val fileKey: SecretKeySpec,
        private val baseNonce: ByteArray,
        plainSize: Long
    ) : InputStream() {
        private val data = DataInputStream(input)
        private val totalChunks = chunkCount(plainSize)
        private var remainingPlain = plainSize
        private var index = 0L
        private var buf = ByteArray(0)
        private var pos = 0
        private val enc = ByteArray(CHUNK + TAG_BYTES)

        private fun fill(): Boolean {
            if (index >= totalChunks) return false
            val plainLen = minOf(CHUNK.toLong(), remainingPlain).toInt()
            val encLen = plainLen + TAG_BYTES
            try {
                data.readFully(enc, 0, encLen)
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, fileKey, GCMParameterSpec(TAG_BITS, nonceFor(baseNonce, index)))
                cipher.updateAAD(byteArrayOf((if (index == totalChunks - 1) 1 else 0).toByte()))
                buf = cipher.doFinal(enc, 0, encLen)
            } catch (e: GeneralSecurityException) {
                throw IOException("Arquivo do modelo corrompido (bloco $index).", e)
            }
            pos = 0
            index++
            remainingPlain -= plainLen
            return true
        }

        override fun read(): Int {
            if (pos >= buf.size && !fill()) return -1
            return buf[pos++].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (pos >= buf.size && !fill()) return -1
            val n = minOf(len, buf.size - pos)
            System.arraycopy(buf, pos, b, off, n)
            pos += n
            return n
        }

        override fun available(): Int = buf.size - pos
        override fun close() = input.close()
    }
}
