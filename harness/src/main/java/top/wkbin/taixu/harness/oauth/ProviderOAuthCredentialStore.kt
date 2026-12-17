package top.wkbin.taixu.harness.oauth

import android.content.Context
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import top.wkbin.taixu.core.security.SecretManager

/** Provider OAuth 凭据持久化契约；明文令牌严禁进 Room/DataStore/系统备份。 */
interface ProviderOAuthStorage {
    fun loadAll(): Map<String, ProviderOAuthCredential>
    fun save(credential: ProviderOAuthCredential)
    fun delete(providerId: String)
}

/**
 * 生产加密存储：使用 [SecretManager]（AndroidKeyStore AES-GCM）加密序列化后原子写入
 * `noBackupFilesDir/provider-oauth/credentials.enc`（排除在 Android 自动备份之外）。
 */
class EncryptedProviderOAuthStore(
    private val context: Context,
    private val secretManager: SecretManager,
    private val json: Json = Json { ignoreUnknownKeys = true },
) : ProviderOAuthStorage {
    private val lock = Any()
    private val file: File
        get() = File(context.noBackupFilesDir, "provider-oauth/credentials.enc")

    override fun loadAll(): Map<String, ProviderOAuthCredential> = synchronized(lock) {
        val target = file
        if (!target.isFile) return@synchronized emptyMap()
        val ciphertext = runCatching { target.readText() }.getOrNull().orEmpty()
        if (ciphertext.isBlank()) return@synchronized emptyMap()
        val plain = secretManager.decrypt(ciphertext) ?: return@synchronized emptyMap()
        runCatching { json.decodeFromString<Map<String, ProviderOAuthCredential>>(plain) }
            .getOrDefault(emptyMap())
    }

    override fun save(credential: ProviderOAuthCredential): Unit = synchronized(lock) {
        val current = loadAll().toMutableMap()
        current[credential.providerId] = credential
        writeAtomic(current)
    }

    override fun delete(providerId: String): Unit = synchronized(lock) {
        val current = loadAll().toMutableMap()
        if (current.remove(providerId) != null) {
            writeAtomic(current)
        }
    }

    private fun writeAtomic(entries: Map<String, ProviderOAuthCredential>) {
        val target = file
        target.parentFile?.mkdirs()
        val encoded = json.encodeToString(entries)
        val encrypted = secretManager.encrypt(encoded)
        val temp = File(target.parentFile, "${target.name}.tmp")
        temp.writeText(encrypted)
        if (!temp.renameTo(target)) {
            target.writeText(encrypted)
            temp.delete()
        }
    }
}

/** 纯 JVM 单元测试用内存凭据仓储。 */
class InMemoryProviderOAuthStore : ProviderOAuthStorage {
    private val map = ConcurrentHashMap<String, ProviderOAuthCredential>()

    override fun loadAll(): Map<String, ProviderOAuthCredential> = map.toMap()

    override fun save(credential: ProviderOAuthCredential) {
        map[credential.providerId] = credential
    }

    override fun delete(providerId: String) {
        map.remove(providerId)
    }
}
