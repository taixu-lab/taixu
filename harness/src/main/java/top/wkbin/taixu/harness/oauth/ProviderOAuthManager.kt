package top.wkbin.taixu.harness.oauth

import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import top.wkbin.taixu.harness.ModelConfig

/**
 * 订阅 OAuth 运行期协调器：
 * - 单飞刷新：每个 Provider 一把 [Mutex] + 原子递增代次 [generations]，登出或重新登录时递增代次，
 *   正在途中的旧刷新返回时若代次已过期，绝不覆盖新凭据或复活已登出账号；
 * - 主机白名单硬守卫：仅允许把订阅 Bearer 令牌与 `ChatGPT-Account-Id` 发往各自官方域，
 *   防止用户或外部修改 `baseUrl` 将订阅凭据泄漏至第三方中转站。
 */
class ProviderOAuthManager internal constructor(
    private val storage: ProviderOAuthStorage,
    private val client: ProviderOAuthClient,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val mutexes = ConcurrentHashMap<SubscriptionOAuthProvider, Mutex>()
    private val generations = ConcurrentHashMap<SubscriptionOAuthProvider, AtomicLong>()
    private val _summaries = MutableStateFlow(buildSummaries(storage.loadAll()))
    val summaries: StateFlow<Map<SubscriptionOAuthProvider, ProviderOAuthAccountSummary>> = _summaries.asStateFlow()

    private val _loginState = MutableStateFlow<ProviderOAuthLoginState>(ProviderOAuthLoginState.Idle)
    val loginState: StateFlow<ProviderOAuthLoginState> = _loginState.asStateFlow()

    fun isSubscriptionProvider(model: ModelConfig): Boolean =
        SubscriptionOAuthProvider.resolve(model.provider, model.baseUrl) != null

    suspend fun login(
        provider: SubscriptionOAuthProvider,
        onAuthorizationReady: (url: String, userCode: String?) -> Unit,
    ): ProviderOAuthAccountSummary {
        val lock = mutexFor(provider)
        val gen = genFor(provider)
        val cred = try {
            val promptHandler: (ProviderOAuthPrompt) -> Unit = { prompt ->
                _loginState.value = ProviderOAuthLoginState.Authorizing(
                    provider = provider,
                    authorizationUrl = prompt.authorizationUrl,
                    userCode = prompt.userCode,
                )
                onAuthorizationReady(prompt.authorizationUrl, prompt.userCode)
            }
            when (provider) {
                SubscriptionOAuthProvider.OPENAI_CODEX -> client.loginCodex(promptHandler)
                SubscriptionOAuthProvider.XAI_GROK -> client.loginGrok(promptHandler)
            }
        } catch (cancelled: CancellationException) {
            _loginState.value = ProviderOAuthLoginState.Idle
            throw cancelled
        } catch (error: Throwable) {
            _loginState.value = ProviderOAuthLoginState.Failed(provider, error.message ?: "登录失败")
            throw error
        }

        lock.withLock {
            gen.incrementAndGet()
            storage.save(cred)
            refreshSummariesLocked()
        }
        _loginState.value = ProviderOAuthLoginState.Idle
        return _summaries.value.getValue(provider)
    }

    suspend fun logout(provider: SubscriptionOAuthProvider) {
        mutexFor(provider).withLock {
            genFor(provider).incrementAndGet()
            storage.delete(provider.providerId)
            refreshSummariesLocked()
        }
        _loginState.value = ProviderOAuthLoginState.Idle
    }

    suspend fun syncModels(provider: SubscriptionOAuthProvider): List<String> {
        val cred = validCredential(provider, forceRefresh = false)
        return client.fetchAccountModels(provider, cred)
    }

    suspend fun prepareAuthorizedModel(model: ModelConfig, forceRefresh: Boolean = false): ModelConfig {
        val provider = SubscriptionOAuthProvider.resolve(model.provider, model.baseUrl) ?: return model
        validateApiTarget(provider, model.baseUrl)
        val cred = validCredential(provider, forceRefresh)
        val mergedHeaders = buildCustomHeaders(model.customHeaders, provider, cred)
        return model.copy(
            apiKey = cred.accessToken,
            apiKeys = listOf(cred.accessToken),
            responseApiEnabled = true,
            customHeaders = mergedHeaders,
        )
    }

    internal suspend fun validCredential(
        provider: SubscriptionOAuthProvider,
        forceRefresh: Boolean,
    ): ProviderOAuthCredential {
        val currentBeforeLock = storage.loadAll()[provider.providerId]
            ?: throw IllegalStateException("请先登录 ${provider.displayName} 订阅账号")
        val now = nowMs()
        if (!forceRefresh && currentBeforeLock.expiresAtMs > now + REFRESH_SKEW_MS) {
            return currentBeforeLock
        }

        val capturedGen = genFor(provider).get()
        return mutexFor(provider).withLock {
            if (genFor(provider).get() != capturedGen) {
                throw IllegalStateException("${provider.displayName} 登录状态已变更，请重新发起请求")
            }
            val latest = storage.loadAll()[provider.providerId]
                ?: throw IllegalStateException("请先登录 ${provider.displayName} 订阅账号")
            if (!forceRefresh && latest.expiresAtMs > nowMs() + REFRESH_SKEW_MS) {
                return@withLock latest
            }
            val refreshToken = latest.refreshToken?.takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("${provider.displayName} 登录已过期且无刷新令牌，请重新登录")
            val refreshed = try {
                client.refresh(provider, refreshToken)
            } catch (terminal: ProviderOAuthTerminalException) {
                storage.delete(provider.providerId)
                refreshSummariesLocked()
                throw terminal
            }
            if (genFor(provider).get() != capturedGen) {
                throw IllegalStateException("${provider.displayName} 登录已退出，刷新结果已丢弃")
            }
            storage.save(refreshed)
            refreshSummariesLocked()
            refreshed
        }
    }

    private fun validateApiTarget(provider: SubscriptionOAuthProvider, baseUrl: String) {
        val uri = runCatching { URI(baseUrl.trim()) }.getOrNull()
        val host = uri?.host?.lowercase().orEmpty()
        val scheme = uri?.scheme?.lowercase().orEmpty()
        require(scheme == "https" && host in provider.allowedApiHosts) {
            "${provider.displayName} 订阅令牌仅允许发送至官方端点 (${provider.allowedApiHosts.joinToString()})，拒绝发送至：${baseUrl.take(80)}"
        }
    }

    private fun buildCustomHeaders(
        existing: String,
        provider: SubscriptionOAuthProvider,
        cred: ProviderOAuthCredential,
    ): String {
        if (provider != SubscriptionOAuthProvider.OPENAI_CODEX) return existing
        val accountId = cred.accountId?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Codex 凭据缺少工作区 accountId，请重新登录")
        val filtered = existing.lineSequence()
            .filterNot { it.trim().startsWith("ChatGPT-Account-Id:", ignoreCase = true) }
            .filter { it.isNotBlank() }
            .toMutableList()
        filtered += "ChatGPT-Account-Id: $accountId"
        return filtered.joinToString("\n")
    }

    private fun refreshSummariesLocked() {
        _summaries.value = buildSummaries(storage.loadAll())
    }

    private fun mutexFor(provider: SubscriptionOAuthProvider): Mutex =
        mutexes.getOrPut(provider) { Mutex() }

    private fun genFor(provider: SubscriptionOAuthProvider): AtomicLong =
        generations.getOrPut(provider) { AtomicLong(0L) }

    private fun buildSummaries(stored: Map<String, ProviderOAuthCredential>): Map<SubscriptionOAuthProvider, ProviderOAuthAccountSummary> =
        SubscriptionOAuthProvider.entries.associateWith { provider ->
            val cred = stored[provider.providerId]
            if (cred == null) {
                ProviderOAuthAccountSummary(provider = provider, signedIn = false)
            } else {
                ProviderOAuthAccountSummary(
                    provider = provider,
                    signedIn = true,
                    email = cred.email,
                    displayName = cred.displayName,
                    accountId = cred.accountId,
                    needsReauth = cred.accessToken.isBlank() ||
                        (provider == SubscriptionOAuthProvider.OPENAI_CODEX && cred.accountId.isNullOrBlank()),
                )
            }
        }

    companion object {
        const val REFRESH_SKEW_MS = 60_000L
    }
}
