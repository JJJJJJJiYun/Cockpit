package io.github.hypercar.shizuku.adb

import android.content.Context
import android.util.Log
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPrivateCrtKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec

/**
 * 单文件原子持久化本机无线调试 RSA-2048 密钥对与 X.509 证书（`noBackupFilesDir/internal_adb/adb_identity.bin`）。
 *
 * 原子与故障语义：
 * 1. 私钥与证书封装在同一个二进制容器文件中，先写 `.tmp` 并校验 `0600` 权限返回值，
 *    再执行单次 `StandardCopyOption.ATOMIC_MOVE` 替换，杜绝半更新或错配文件；
 * 2. 严格区分三类状态：
 *    - 首次创建（文件不存在）：生成并原子落盘；
 *    - 临时读取 I/O 失败：保留原文件不动并直接抛出 [IOException]，不误删已有配对密钥；
 *    - 文件内容损坏或密钥/证书校验不匹配：重新生成原子替换并触发 [onKeyRegenerated] 清除旧配对标记。
 */
internal class LocalAdbKeyStore internal constructor(
    private val dir: File,
    private val onKeyRegenerated: () -> Unit = {},
    private val readFileBytes: (File) -> ByteArray = { it.readBytes() },
    private val atomicMove: (File, File) -> Unit = { src, dst ->
        Files.move(src.toPath(), dst.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    },
    private val logWarn: (String) -> Unit = { msg -> runCatching { Log.w(TAG, msg) } },
) {
    constructor(
        context: Context,
        onKeyRegenerated: () -> Unit = {},
    ) : this(
        dir = File(context.applicationContext.noBackupFilesDir, "internal_adb"),
        onKeyRegenerated = onKeyRegenerated,
    )

    private val identityFile = File(dir, "adb_identity.bin")
    private val lock = Any()
    private var cachedKey: PrivateKey? = null
    private var cachedCert: Certificate? = null

    @Throws(IOException::class)
    fun loadOrCreate(): Pair<PrivateKey, Certificate> = synchronized(lock) {
        val k = cachedKey
        val c = cachedCert
        if (k != null && c != null) return k to c

        if (identityFile.exists()) {
            // 临时读取失败直接抛出 IOException 并保留原文件，绝不静默删旧密钥重生成。
            val raw = readFileBytes(identityFile)
            val parsed = parseAndVerifyContainer(raw)
            if (parsed != null) {
                cachedKey = parsed.first
                cachedCert = parsed.second
                return parsed
            }
            logWarn("stored ADB identity container corrupted or mismatched, regenerating and clearing pairing state")
            return generateAndPersist(regenerated = true)
        }

        return generateAndPersist(regenerated = false)
    }

    @Throws(IOException::class)
    private fun generateAndPersist(regenerated: Boolean): Pair<PrivateKey, Certificate> {
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048)
        val kp = kpg.generateKeyPair()
        val cert = SelfSignedX509Cert.generate(kp, commonName = "Cockpit")

        val encoded = encodeContainer(kp.private.encoded, cert.encoded)
        persistSingleFileAtomically(encoded)

        if (regenerated) {
            runCatching(onKeyRegenerated)
        }
        cachedKey = kp.private
        cachedCert = cert
        return kp.private to cert
    }

    internal fun encodeContainer(keyBytes: ByteArray, certBytes: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream(16 + keyBytes.size + certBytes.size)
        DataOutputStream(baos).use { out ->
            out.writeInt(MAGIC)
            out.writeInt(FORMAT_VERSION)
            out.writeInt(keyBytes.size)
            out.write(keyBytes)
            out.writeInt(certBytes.size)
            out.write(certBytes)
        }
        return baos.toByteArray()
    }

    private fun parseAndVerifyContainer(raw: ByteArray): Pair<PrivateKey, Certificate>? = runCatching {
        DataInputStream(ByteArrayInputStream(raw)).use { input ->
            val magic = input.readInt()
            val ver = input.readInt()
            if (magic != MAGIC || ver != FORMAT_VERSION) return null
            val keyLen = input.readInt()
            if (keyLen !in 1..MAX_BLOB_BYTES) return null
            val keyBytes = ByteArray(keyLen)
            input.readFully(keyBytes)
            val certLen = input.readInt()
            if (certLen !in 1..MAX_BLOB_BYTES) return null
            val certBytes = ByteArray(certLen)
            input.readFully(certBytes)
            if (input.read() != -1) return null

            val privateKey = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyBytes))
            val cert = CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(certBytes)) as X509Certificate
            if (!matchesKeyPair(privateKey, cert)) {
                throw IllegalStateException("stored private key and certificate modulus mismatch")
            }
            cert.verify(cert.publicKey)
            privateKey to cert
        }
    }.onFailure {
        logWarn("ADB identity container verify failed: ${it.javaClass.simpleName}: ${it.message}")
    }.getOrNull()

    @Throws(IOException::class)
    private fun persistSingleFileAtomically(bytes: ByteArray) {
        if (!dir.exists() && !dir.mkdirs()) {
            throw IOException("Cannot create ADB keystore directory: ${dir.absolutePath}")
        }
        val tmp = File(dir, "adb_identity.bin.tmp")
        try {
            tmp.writeBytes(bytes)
            val permsOk = tmp.setReadable(false, false) &&
                tmp.setWritable(false, false) &&
                tmp.setReadable(true, true) &&
                tmp.setWritable(true, true)
            if (!permsOk) {
                throw IOException("Failed to enforce owner-only permissions on ${tmp.name}")
            }
            atomicMove(tmp, identityFile)
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            if (t is IOException) throw t
            throw IOException("Failed to persist ADB keypair atomically: ${t.message}", t)
        }
    }

    internal fun matchesKeyPair(privateKey: PrivateKey, cert: X509Certificate): Boolean {
        val rsaPriv = privateKey as? RSAPrivateCrtKey ?: return false
        val rsaPub = cert.publicKey as? RSAPublicKey ?: return false
        return rsaPriv.modulus == rsaPub.modulus && rsaPriv.publicExponent == rsaPub.publicExponent
    }

    companion object {
        private const val TAG = "LocalAdbKeyStore"
        private const val MAGIC = 0x43414442 // "CADB"
        private const val FORMAT_VERSION = 1
        private const val MAX_BLOB_BYTES = 64 * 1024
    }
}
