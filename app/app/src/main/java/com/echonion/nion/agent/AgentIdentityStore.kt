package com.echonion.nion.agent

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 手机身份的持久化 —— 两枚 32 字节种子（Ed25519 sign、X25519 box）用 Android Keystore 的
 * AES-GCM 密钥包裹后存本地（协议 §1「手机放在 Keystore 包裹的加密存储里」）。
 *
 * 为什么不用 EncryptedSharedPreferences：security-crypto 已废弃且不再维护，直接用 Keystore
 * 生成不可导出的 AES-256 密钥、自己管 IV 更小更可控。
 *
 * 密钥不出 Keystore，种子只在解密后的内存里出现；App 被卸载、Keystore 被清空或系统换锁屏导致
 * 密钥失效时身份一并失效，电脑需要重新扫码（与「换手机要重新扫码」的 1.0 约定一致）。
 *
 * @param context 任意 Context（内部取 applicationContext）
 */
class AgentIdentityStore(context: Context) {

    /** 存 IV 与密文的本地文件（里面只有密文，没有种子） */
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Keystore 里的 AES-GCM 密钥；第一次使用时创建（不可导出、不需要用户认证） */
    private val secretKey: SecretKey by lazy {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keyStore.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey ?: generateKey()
    }

    /**
     * 读出本机身份；第一次访问时生成两枚随机种子并落盘。
     *
     * @return 身份（角色固定为 user）
     */
    fun identity(): AgentCrypto.Identity {
        val stored = readSeeds()
        val signSeed = stored?.first ?: AgentCrypto.randomBytes(32)
        val boxSeed = stored?.second ?: AgentCrypto.randomBytes(32)
        if (stored == null) writeSeeds(signSeed, boxSeed)
        return AgentCrypto.Identity(AgentRole.USER, signSeed, boxSeed)
    }

    /**
     * 解出库里保存的两枚种子。
     *
     * @return sign 种子与 box 种子；还没生成过、或 Keystore 密钥已失效时返回 null（调用方重新生成）
     */
    private fun readSeeds(): Pair<ByteArray, ByteArray>? {
        val iv = prefs.getString(KEY_IV, null) ?: return null
        val cipherText = prefs.getString(KEY_SEEDS, null) ?: return null
        val rawIv = AgentCrypto.decode(iv) ?: return null
        val rawCipherText = AgentCrypto.decode(cipherText) ?: return null
        val plain = try {
            Cipher.getInstance(TRANSFORMATION).run {
                init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, rawIv))
                doFinal(rawCipherText)
            }
        } catch (_: Exception) {
            // 密钥被系统清掉（换锁屏、恢复备份等）后旧密文永远解不开，只能重新生成身份
            return null
        }
        if (plain.size != 64) return null
        return plain.copyOfRange(0, 32) to plain.copyOfRange(32, 64)
    }

    /**
     * 把两枚种子加密后落盘（sign 种子在前，box 种子在后）。
     *
     * @param signSeed Ed25519 种子
     * @param boxSeed X25519 种子
     */
    private fun writeSeeds(signSeed: ByteArray, boxSeed: ByteArray) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        val cipherText = cipher.doFinal(signSeed + boxSeed)
        prefs.edit()
            .putString(KEY_IV, AgentCrypto.b64(cipher.iv))
            .putString(KEY_SEEDS, AgentCrypto.b64(cipherText))
            .apply()
    }

    /**
     * 生成 Keystore AES-256-GCM 密钥。
     *
     * @return 新密钥
     */
    private fun generateKey(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "nion-agent-identity"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val PREFS_NAME = "nion_agent_identity"
        const val KEY_IV = "iv"
        const val KEY_SEEDS = "seeds"
    }
}
