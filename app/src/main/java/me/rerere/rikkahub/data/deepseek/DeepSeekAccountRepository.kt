package me.rerere.rikkahub.data.deepseek

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.uuid.Uuid

class DeepSeekAccountRepository internal constructor(
    private val store: DeepSeekCredentialStore,
    private val client: DeepSeekWebClient,
) {
    private val mutex = Mutex()
    private val _state = MutableStateFlow(store.read())
    val state: StateFlow<DeepSeekAccountState> = _state.asStateFlow()

    /**
     * 用网页登录拿到的 userToken / cookie 登录。接口会先校验一次 token，
     * 同一账号再次登录时覆盖旧凭据而不是新增一条。
     */
    suspend fun signIn(token: String, cookie: String): DeepSeekAccount = withContext(Dispatchers.IO) {
        val profile = client.fetchProfile(token, cookie)
        mutex.withLock {
            val current = _state.value
            val existing = current.accounts.firstOrNull { account ->
                (profile.userId.isNotBlank() && account.userId == profile.userId) ||
                    (profile.email.isNotBlank() && account.email == profile.email)
            }
            val account = DeepSeekAccount(
                id = existing?.id ?: Uuid.random().toString(),
                userId = profile.userId.ifBlank { existing?.userId.orEmpty() },
                name = profile.name.ifBlank { existing?.name.orEmpty() },
                email = profile.email.ifBlank { existing?.email.orEmpty() },
                token = token,
                cookie = cookie,
                enabled = true,
                status = DeepSeekTokenStatus.AVAILABLE,
                lastUsedAt = existing?.lastUsedAt,
            )
            val accounts = current.accounts.filterNot { it.id == account.id } + account
            // 刚登录的账号优先用：列表里还留着别的失效账号时，第一句话不会先打到它上面
            val candidates = accounts.filter { it.enabled && it.status != DeepSeekTokenStatus.INVALID }
            update(
                current.copy(
                    accounts = accounts,
                    nextAccountIndex = candidates.indexOfFirst { it.id == account.id }.coerceAtLeast(0),
                )
            )
            account
        }
    }

    suspend fun refresh(accountId: String) = withContext(Dispatchers.IO) {
        val account = _state.value.accounts.firstOrNull { it.id == accountId } ?: return@withContext
        val profile = try {
            client.fetchProfile(account.token, account.cookie)
        } catch (error: Throwable) {
            if (error is DeepSeekApiException && error.isAuthError()) {
                markInvalid(accountId)
                return@withContext
            }
            throw error
        }
        mutex.withLock {
            updateAccount(accountId) {
                it.copy(
                    userId = profile.userId.ifBlank { it.userId },
                    name = profile.name.ifBlank { it.name },
                    email = profile.email.ifBlank { it.email },
                    status = DeepSeekTokenStatus.AVAILABLE,
                )
            }
        }
    }

    suspend fun markInvalid(accountId: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            updateAccount(accountId) { it.copy(status = DeepSeekTokenStatus.INVALID) }
        }
    }

    /** 请求成功后清掉之前的“失效”标记和限流冷却：账号又能用了，别让它一直停在过期状态 */
    suspend fun markAvailable(accountId: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            updateAccount(accountId) {
                if (it.status == DeepSeekTokenStatus.INVALID || it.cooldownUntil != null) {
                    it.copy(status = DeepSeekTokenStatus.AVAILABLE, cooldownUntil = null)
                } else {
                    it
                }
            }
        }
    }

    /**
     * 服务端说“太快了”：这个账号先冷却一阵，下一轮自动换别的账号；
     * 全都在冷却时 [acquire] 会给出还要等多久。
     */
    suspend fun markRateLimited(
        accountId: String,
        cooldownMs: Long = RATE_LIMIT_COOLDOWN_MS,
    ) = withContext(Dispatchers.IO) {
        val until = System.currentTimeMillis() + cooldownMs
        mutex.withLock {
            updateAccount(accountId) { it.copy(cooldownUntil = until) }
        }
    }

    /** 最近一个账号冷却结束的时间；没有账号在冷却时为 null */
    fun cooldownUntil(now: Long = System.currentTimeMillis()): Long? =
        _state.value.accounts
            .filter { it.enabled }
            .mapNotNull { it.cooldownUntil }
            .filter { it > now }
            .minOrNull()

    /**
     * 对话接口拒绝了 token 时再确认一次：原始登录凭证还能换到用户信息，就说明只是这一轮
     * 运气不好（网页接口偶发 401 / WAF 拦了一下），不该把账号判死让用户重新登录。
     * 校验本身失败（超时、断网、WAF）时返回 [DeepSeekLoginState.UNKNOWN]，同样不能判死。
     */
    internal suspend fun checkLogin(account: DeepSeekAccount): DeepSeekLoginState = withContext(Dispatchers.IO) {
        val result = runCatching { client.fetchProfile(account.token, account.cookie) }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
        loginStateOf(result)
    }

    suspend fun remove(accountId: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val current = _state.value
            update(current.copy(accounts = current.accounts.filterNot { it.id == accountId }))
        }
    }

    suspend fun setEnabled(accountId: String, enabled: Boolean) = withContext(Dispatchers.IO) {
        mutex.withLock {
            updateAccount(accountId) { it.copy(enabled = enabled) }
        }
    }

    /** 按轮询顺序取一个可用账号，并记录本次使用时间；[exclude] 里的账号本轮已经失败过，跳过 */
    suspend fun acquire(accountId: String? = null, exclude: Set<String> = emptySet()): DeepSeekAccount =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val current = _state.value
                // 换过账号还是没人可用：不是登录问题，是都在限流冷却，直接说还要等多久
                if (exclude.isNotEmpty() &&
                    deepSeekCandidates(current.accounts, exclude).none { !it.isCoolingDown() }
                ) {
                    cooldownUntil()?.let { throw deepSeekRateLimitError(it) }
                }
                val candidates = deepSeekCandidates(current.accounts, exclude)
                if (candidates.isEmpty()) {
                    // 账号还在、只是被判失效时别说“没有登录”，那会让人以为账号被删了
                    if (current.accounts.any { it.enabled }) {
                        throw IllegalStateException(
                            "The DeepSeek session expired. Sign in again in Settings → Providers."
                        )
                    }
                    throw IllegalStateException("No DeepSeek account is signed in")
                }
                val picked = accountId?.let { id -> candidates.firstOrNull { it.id == id } }
                    ?: candidates[current.nextAccountIndex.let { it % candidates.size }]
                val nextIndex = if (accountId == null) {
                    (current.nextAccountIndex + 1) % candidates.size
                } else {
                    current.nextAccountIndex
                }
                val updated = picked.copy(lastUsedAt = System.currentTimeMillis())
                update(
                    current.copy(
                        accounts = current.accounts.map { if (it.id == picked.id) updated else it },
                        nextAccountIndex = nextIndex,
                    )
                )
                updated
            }
        }

    val accounts: List<DeepSeekAccount>
        get() = _state.value.accounts

    private fun updateAccount(accountId: String, transform: (DeepSeekAccount) -> DeepSeekAccount) {
        val current = _state.value
        update(current.copy(accounts = current.accounts.map { if (it.id == accountId) transform(it) else it }))
    }

    private fun update(state: DeepSeekAccountState) {
        store.write(state)
        _state.value = state
    }
}

/**
 * 401、以及明确的登录错误码才算 token 失效；403 只有在响应体里带了业务错误码时才算，
 * 因为 WAF / 网关拦截也是 403，却跟登录没关系。
 */
internal fun DeepSeekApiException.isAuthError(): Boolean =
    httpStatus == 401 || code == 40003 || code == 40001 || (httpStatus == 403 && code != 0)

/** 被限流后让账号歇多久：网页端提示的都是“一分钟”，再长就白白耽误用户 */
internal const val RATE_LIMIT_COOLDOWN_MS = 60_000L
