package cn.wbphone.agent

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 加密的小抽屉：按名字存一段字符串。
 *
 * 存的是**用户的 API key**——那是最不能明文落盘的一类东西：手机丢了、备份被拷走、
 * 或者某个应用读到了我们的 prefs，明文 key 就等于把用户的账单交出去。
 *
 * 做法和 [Auth] 里的令牌存储一模一样（AES-256/GCM，密钥在 AndroidKeyStore 的 TEE 里，
 * 导不出来），但刻意**没有合并成一份**：登录链路是全局最关键的一条路，
 * 不值得为了省三十行把它和「用户自定义 key」绑在一起改动。两套键各自独立，
 * 一边坏了不会连累另一边。
 *
 * 加密失败（换机、清凭据、Keystore 被系统重置）时返回 null 而不是抛——
 * 表现是「这个 key 没了，请重新填」，比整个设置页崩掉好。
 */
object Vault {

    private const val PREFS = "wb_agent_vault"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"

    /** 全局一把密钥。按条独立密钥会让「清单里还剩哪些」需要遍历 alias，得不偿失。 */
    private const val ALIAS = "wb-agent-vault"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    /** 进程内缓存：Keystore 第一次取密钥要几十毫秒，而发请求时会读它。 */
    private val cache = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun put(context: Context, key: String, value: String) {
        val blob = runCatching { encrypt(value) }.getOrNull() ?: return
        prefs(context).edit().putString(key, blob).apply()
        cache[key] = value
    }

    fun get(context: Context, key: String): String? {
        cache[key]?.let { return it }
        val blob = prefs(context).getString(key, null) ?: return null
        val plain = runCatching { decrypt(blob) }.getOrNull()
        if (plain == null) {
            // 解不开就当它不存在：留着只会每次读都失败一次
            prefs(context).edit().remove(key).apply()
            return null
        }
        cache[key] = plain
        return plain
    }

    fun remove(context: Context, key: String) {
        prefs(context).edit().remove(key).apply()
        cache.remove(key)
    }

    /** 界面上判断「这条通道配没配 key」，不把 key 本身读出来。 */
    fun has(context: Context, key: String): Boolean = get(context, key) != null

    /**
     * 日志脱敏。规则在 [KeyScrub]（纯 JVM，能被 harness 钉住）——
     * 这里只留一个入口，免得两个地方各写一套正则、越改越不像。
     */
    fun scrub(text: String): String = KeyScrub.scrub(text)

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                // 不要求解锁才可用：后台任务也得能读 key 去发请求
                .setUserAuthenticationRequired(false)
                .build()
        )
        return generator.generateKey()
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = cipher.iv
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(ct, Base64.NO_WRAP)
    }

    private fun decrypt(blob: String): String {
        val sep = blob.indexOf(':')
        require(sep > 0) { "密文格式不正确" }
        val iv = Base64.decode(blob.substring(0, sep), Base64.NO_WRAP)
        val ct = Base64.decode(blob.substring(sep + 1), Base64.NO_WRAP)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(ct), Charsets.UTF_8)
    }
}

/**
 * 自定义通道的读写：清单走 [ProviderCodec]（明文 JSON，没有秘密），key 走 [Vault]。
 *
 * 分开存是刻意的：清单要能被日志、导出、分享看见（排查「为什么这个模型不认」时，
 * 要知道用户填的 baseUrl 是什么），key 一个字都不能出现。
 */
object ProviderStore {

    private const val KEY_PREFIX = "provider-"
    private const val KEY_SUFFIX = "-key"

    fun list(settings: AgentSettings?): List<Provider> =
        ProviderCodec.fromJson(settings?.providerList)

    fun save(settings: AgentSettings?, list: List<Provider>) {
        settings?.providerList = ProviderCodec.toJson(list)
    }

    fun key(context: Context, providerId: String): String? =
        Vault.get(context, KEY_PREFIX + providerId + KEY_SUFFIX)?.takeIf { it.isNotBlank() }

    fun setKey(context: Context, providerId: String, key: String) {
        val k = key.trim()
        if (k.isEmpty()) Vault.remove(context, KEY_PREFIX + providerId + KEY_SUFFIX)
        else Vault.put(context, KEY_PREFIX + providerId + KEY_SUFFIX, k)
    }

    fun hasKey(context: Context, providerId: String): Boolean =
        key(context, providerId) != null

    /** 删通道时连 key 一起删——否则用户以为删了，密钥还躺在加密抽屉里。 */
    fun forget(context: Context, providerId: String) {
        Vault.remove(context, KEY_PREFIX + providerId + KEY_SUFFIX)
    }
}
