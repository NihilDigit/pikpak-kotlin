package io.github.nihildigit.pikpak

import io.github.nihildigit.pikpak.internal.AccountState
import io.github.nihildigit.pikpak.internal.ActiveAuthContext
import io.github.nihildigit.pikpak.internal.AuthApi
import io.github.nihildigit.pikpak.internal.FolderIdCache
import io.github.nihildigit.pikpak.internal.ForegroundStreams
import io.github.nihildigit.pikpak.internal.HostHealth
import io.github.nihildigit.pikpak.internal.HttpEngine
import io.github.nihildigit.pikpak.internal.PriorityGate
import io.github.nihildigit.pikpak.internal.TransferScheduler
import io.github.nihildigit.pikpak.internal.TransportMemoryBudget
import io.github.nihildigit.pikpak.internal.defaultCdnHttpClient
import io.github.nihildigit.pikpak.internal.defaultWebSocketHttpClient
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.plugin
import io.ktor.client.plugins.pluginOrNull
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlin.concurrent.Volatile
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import org.kotlincrypto.hash.md.MD5

/**
 * Entry point to the PikPak SDK.
 *
 * One [PikPakClient] represents one logical authenticated session against the
 * PikPak API. Construction is cheap (no I/O), so consumers wanting multi-account
 * rotation should just hold a list of clients and pick one per request — the
 * SDK deliberately does not bake in an account pool.
 *
 * Credentials: the primary constructor takes a *supplier*, not a password.
 * It is invoked only on a full sign-in — never on a cached-session or
 * refresh-token path — so an app that keeps its password in a keychain or asks
 * the user for it never has to hold plaintext for the client's lifetime. The
 * `password: String` constructor is the convenience form and does retain it.
 *
 * Concurrency: every public method is a `suspend` function and is safe to call
 * from many coroutines concurrently. Internal mutation (session refresh,
 * captcha refresh) is serialized through a mutex.
 *
 * Injected [HttpClient]: the SDK parses JSON by hand and runs its own retry
 * loop, so a client passed in here must NOT install ContentNegotiation (it adds
 * an `Accept` header the CDN answers with 406) or HttpRequestRetry (it
 * compounds with [retryPolicy]). App-wide clients usually have both; give the
 * SDK its own.
 *
 * Lifecycle: call [close] when done if you let the SDK construct the
 * underlying HTTP client (the default). If you passed your own [HttpClient],
 * you own its lifecycle.
 */
class PikPakClient(
    val account: String,
    passwordSupplier: (suspend () -> String)? = null,
    val sessionStore: SessionStore = FileSessionStore(),
    val rateLimiter: RateLimiter = RateLimiter.default(),
    val retryPolicy: RetryPolicy = RetryPolicy.Default,
    httpClient: HttpClient? = null,
    cdnHttpClient: HttpClient? = null,
    val connectionBudget: Int = DEFAULT_CONNECTION_BUDGET,
    /**
     * Ceiling on concurrent CDN connections across every file this client
     * reads or downloads. See [DEFAULT_ACCOUNT_CONNECTION_BUDGET].
     *
     * Lower it to leave headroom for another client on the same account, or
     * set it to [connectionBudget] to let one file at a time have the line.
     */
    val accountConnectionBudget: Int = DEFAULT_ACCOUNT_CONNECTION_BUDGET,
    /** The initial [PikPakClient.domain]. */
    domain: PikPakDomain = PikPakDomain.MYPIKPAK_COM,
    /**
     * Lets a read move from its link's edge host to a sibling host measured to be much faster,
     * and lets background reads measure siblings now and then so there is something to
     * compare with. Off keeps every read on the host its link names. See [HostHealth].
     */
    steerEdgeHosts: Boolean = true,
    /** Shared download ceiling; pass the same limiter to clients that share one connection. */
    val downloadLimiter: BandwidthLimiter = BandwidthLimiter(),
    /**
     * Shared SDK-owned block, persistence-queue and known pump-page budget across this
     * client's caches. HTTP engine/channel pools, socket buffers, caller buffers and
     * arbitrary custom RangeSource allocations are outside this ownership budget.
     */
    transportMemoryBudgetBytes: Long = DEFAULT_TRANSPORT_MEMORY_BUDGET_BYTES,
    /**
     * Enables concurrent range reads within the account, file and signed-link limits.
     * Capacity follows live demand; playback does not run throughput experiments.
     *
     * When false, each open file or download uses one range connection. Importance,
     * bandwidth shaping and edge-host health steering remain unchanged.
     */
    concurrentAcceleration: Boolean = true,
    internal val timeSource: TimeSource = TimeSource.Monotonic,
    /**
     * Username sent during password `signin` when [account] is a local storage key
     * (such as `"pikpak:<sub>"`) rather than the user's email/phone/username.
     */
    val loginUsername: String = account,
    /**
     * Explicit persistent `X-Device-Id`. When null, resolves from the active [Session.deviceId]
     * if present, otherwise falls back to `MD5(account)` for backward compatibility.
     */
    val explicitDeviceId: String? = null,
    /** Client profile used for new sign-ins and device authorizations on this client. */
    val authProfile: AuthClientProfile = AuthClientProfile.AndroidDefault,
    /** Optional additional client profiles recognized when restoring persisted sessions. */
    val additionalAuthProfiles: List<AuthClientProfile> = emptyList(),
) {
    constructor(
        account: String,
        password: String,
        sessionStore: SessionStore = FileSessionStore(),
        rateLimiter: RateLimiter = RateLimiter.default(),
        retryPolicy: RetryPolicy = RetryPolicy.Default,
        httpClient: HttpClient? = null,
        cdnHttpClient: HttpClient? = null,
        connectionBudget: Int = DEFAULT_CONNECTION_BUDGET,
        accountConnectionBudget: Int = DEFAULT_ACCOUNT_CONNECTION_BUDGET,
        domain: PikPakDomain = PikPakDomain.MYPIKPAK_COM,
        steerEdgeHosts: Boolean = true,
        downloadLimiter: BandwidthLimiter = BandwidthLimiter(),
        transportMemoryBudgetBytes: Long = DEFAULT_TRANSPORT_MEMORY_BUDGET_BYTES,
        concurrentAcceleration: Boolean = true,
        timeSource: TimeSource = TimeSource.Monotonic,
        loginUsername: String = account,
        explicitDeviceId: String? = null,
        authProfile: AuthClientProfile = AuthClientProfile.AndroidDefault,
        additionalAuthProfiles: List<AuthClientProfile> = emptyList(),
    ) : this(
        account = account,
        passwordSupplier = { password },
        sessionStore = sessionStore,
        rateLimiter = rateLimiter,
        retryPolicy = retryPolicy,
        httpClient = httpClient,
        cdnHttpClient = cdnHttpClient,
        connectionBudget = connectionBudget,
        accountConnectionBudget = accountConnectionBudget,
        domain = domain,
        steerEdgeHosts = steerEdgeHosts,
        downloadLimiter = downloadLimiter,
        transportMemoryBudgetBytes = transportMemoryBudgetBytes,
        concurrentAcceleration = concurrentAcceleration,
        timeSource = timeSource,
        loginUsername = loginUsername,
        explicitDeviceId = explicitDeviceId,
        authProfile = authProfile,
        additionalAuthProfiles = additionalAuthProfiles,
    )

    internal val defaultDeviceId: String = MD5().digest(account.encodeToByteArray()).toHex()

    val deviceId: String get() = activeAuthContext().deviceId

    internal fun resolveAuthProfile(profileId: String?): AuthClientProfile =
        AuthClientProfile.resolveOrNull(
            id = profileId,
            primary = authProfile,
            additionalProfiles = additionalAuthProfiles,
        ) ?: throw PikPakException(
            errorCode = -1,
            errorMessage = "unknown_auth_profile",
            errorDescription = "Session requires unknown AuthClientProfile '$profileId'",
        )

    internal fun activeAuthContext(candidateSession: Session? = state.session): ActiveAuthContext {
        val profile = if (candidateSession == null) {
            authProfile
        } else {
            resolveAuthProfile(candidateSession.profileId)
        }
        val resolvedDeviceId = candidateSession?.deviceId?.takeIf { it.isNotBlank() }
            ?: explicitDeviceId?.takeIf { it.isNotBlank() }
            ?: defaultDeviceId
        return ActiveAuthContext(profile = profile, deviceId = resolvedDeviceId)
    }

    /**
     * Optional observer notified whenever a passwordless session cannot authenticate or
     * refresh without interactive user sign-in ([InteractiveLoginRequiredException]),
     * including automatic 401/expiry recovery during ordinary API calls.
     */
    @Volatile
    var onInteractiveLoginRequired: ((InteractiveLoginRequiredException) -> Unit)? = null

    /**
     * Root domain for API calls, and through them for download links. See [PikPakDomain].
     *
     * May be changed at any time; the next API request goes out under the new root. The
     * session carries over, since every root serves the same accounts on the same tokens. Links
     * already minted keep the root they were minted under and stay valid until they expire,
     * so a read in progress is not disturbed. [probeDomain] measures a root without switching.
     */
    @Volatile
    var domain: PikPakDomain = domain

    internal val ownsHttpClient = httpClient == null
    internal val apiClient: HttpClient = httpClient ?: HttpEngine.defaultClient()

    internal val ownsCdnClient = cdnHttpClient == null && httpClient == null

    @Volatile
    private var ownsWsClient: Boolean = false

    internal val wsClient: Lazy<HttpClient> = lazy {
        when {
            ownsHttpClient -> {
                ownsWsClient = true
                defaultWebSocketHttpClient()
            }
            apiClient.pluginOrNull(WebSockets) != null -> apiClient
            else -> {
                ownsWsClient = true
                apiClient.config {
                    install(WebSockets)
                }
            }
        }
    }

    /**
     * Client for signed CDN and OSS URLs.
     *
     * When the SDK owns its clients this is a separate, per-platform-tuned one
     * allowing as many connections per host as the account gate does, because
     * every engine's default cap is lower, the CDN offers no HTTP/2 to
     * multiplex over, and the gates are what should be doing the limiting.
     *
     * An injected [httpClient] is reused here rather than quietly opening a
     * second connection pool behind the caller's back. That costs the tuning:
     * to keep both, pass [tunedCdnClient] as `cdnHttpClient`.
     */
    private val cdn: Lazy<HttpClient> = lazy {
        (cdnHttpClient ?: httpClient ?: defaultCdnHttpClient(maxOf(connectionBudget, accountConnectionBudget))).also { client ->
            client.plugin(HttpSend).intercept { request ->
                val call = execute(request)
                try {
                    if (call.response.status == HttpStatusCode.PartialContent) {
                        val totalSize = call.response.headers[HttpHeaders.ContentRange]
                            ?.substringAfterLast('/', "")
                            ?.trim()
                            ?.toLongOrNull()
                        if (totalSize != null && totalSize > 0L) {
                            currentCoroutineContext()[StreamSizeListener]?.onTotalSize?.invoke(totalSize)
                            notifyStreamSizeByUrl(request.url.toString(), totalSize)
                        }
                    }
                    call
                } catch (t: Throwable) {
                    runCatching { call.response.bodyAsChannel().cancel(t) }
                    throw t
                }
            }
        }
    }
    /**
     * The account-wide half of the two-level connection limit.
     *
     * Every CDN read takes a slot here as well as one from its own file's
     * budget, so a client cannot exceed [accountConnectionBudget] no matter
     * how many files it has open. Priority is honoured across files: a
     * playback read outranks a background download's even though they are
     * reading different URLs, which is the whole reason this is not just N
     * independent per-file gates.
     */
    internal val signedUrlGates = io.github.nihildigit.pikpak.internal.SignedUrlGates(accountConnectionBudget)

    internal val scheduler = TransferScheduler(
        accountConnectionBudget,
        connectionBudget,
        downloadLimiter,
        timeSource = timeSource,
        concurrentAcceleration = concurrentAcceleration,
    )

    internal val transportMemoryBudget = TransportMemoryBudget(transportMemoryBudgetBytes)

    /** Current shared transport storage limit. */
    val transportMemoryBudgetBytes: Long get() = transportMemoryBudget.budgetBytes

    /** Bytes currently charged to the transport budget. */
    val transportMemoryUsedBytes: Long get() = transportMemoryBudget.usedBytes

    /** High water mark of charged transport storage for this client. */
    val transportMemoryPeakBytes: Long get() = transportMemoryBudget.peakBytes

    /**
     * Adjusts the shared budget, for example after Android onTrimMemory.
     * Existing borrowed buffers drain safely; new allocations wait for available credits.
     */
    fun setTransportMemoryBudgetBytes(bytes: Long) = transportMemoryBudget.setBudgetBytes(bytes)

    /** Download ceiling in bytes per second, or null for unlimited. Changes apply to active downloads. */
    var downloadBytesPerSecond: Long?
        get() = downloadLimiter.bytesPerSecond
        set(value) {
            downloadLimiter.bytesPerSecond = value
        }

    /**
     * Multi-connection acceleration toggle for streams and downloads on this client.
     *
     * May be toggled at runtime; disabling it clamps each open file to a single sequential range
     * connection. Route health remains independent.
     */
    var concurrentAcceleration: Boolean
        get() = scheduler.concurrentAcceleration
        set(value) {
            scheduler.concurrentAcceleration = value
        }

    /** Changes only request capacity, preserving importance, byte budgets and routing. */
    var concurrencyMode: ConcurrencyMode
        get() = scheduler.concurrencyMode
        set(value) { scheduler.concurrencyMode = value }

    /**
     * Account-bound consumer lease for preparation and playback. Pass it to cache reads/prefetches
     * or as a coroutine context for direct reads; close it with the session.
     */
    fun openTransferDemand(
        initialIntent: ConsumerIntent = ConsumerIntent(),
    ): TransferDemand = TransferDemand(initialIntent)

    /**
     * Foreground readers open on this account. Priority alone orders the
     * queue but cannot take back a slot a background read already holds, so
     * background readers also shrink their in-flight count while this is
     * non-zero; see [PikPakStreamReader.role].
     */
    internal val foregroundStreams = ForegroundStreams()

    /** Edge hosts that failed or crawled recently, and the siblings reads may move to instead. */
    internal val hostHealth = HostHealth(
        steering = steerEdgeHosts,
        timeSource = timeSource,
    )

    // Keyed by content and variant: a transcode's length is only learned by a probe, and it
    // cannot change while the content exists, whichever file object or link reaches it.
    private val streamSizes = MutableStateFlow<Map<String, Long>>(emptyMap())
    private val streamSizeUrlListeners = MutableStateFlow<Map<String, (Long) -> Unit>>(emptyMap())

    fun knownStreamSize(gcid: String, mediaId: String): Long? =
        streamSizes.value["${gcid.canonicalGcid()}/$mediaId"]

    fun rememberStreamSize(gcid: String, mediaId: String, size: Long) {
        if (size <= 0L) return
        val canonical = gcid.canonicalGcid()
        streamSizes.update { it + ("$canonical/$mediaId" to size) }
    }

    internal fun registerStreamSizeUrls(urls: Iterable<String>, listener: (Long) -> Unit) {
        val entries = urls.filter { it.isNotBlank() }.associateWith { listener }
        if (entries.isEmpty()) return
        streamSizeUrlListeners.update { current ->
            val merged = current + entries
            if (merged.size <= 512) merged else merged.entries.drop(merged.size - 512).associate { it.toPair() }
        }
    }

    private fun notifyStreamSizeByUrl(url: String, totalSize: Long) {
        streamSizeUrlListeners.value[url]?.invoke(totalSize)
    }

    // A handle built from a leased detail is given the object leaseDetail already deletes, as the
    // first object it reports, and used to delete it a second time.
    private val deletedLeases = MutableStateFlow<List<String>>(emptyList())

    /** True the first time [fileId] is claimed for a lease delete, false after. */
    internal fun claimLeaseDelete(fileId: String): Boolean {
        var claimed = false
        deletedLeases.update { ids ->
            claimed = fileId !in ids
            if (claimed) (ids + fileId).takeLast(DELETED_LEASES_KEPT) else ids
        }
        return claimed
    }

    init {
        // A gate of zero never grants its first slot — nothing holds one, so
        // nothing releases one — and every range read parks forever instead of
        // reporting the misconfiguration. RangeReader checks its own budget the
        // same way.
        require(connectionBudget >= 1) { "connectionBudget must be >= 1, got $connectionBudget" }
        require(accountConnectionBudget >= 1) {
            "accountConnectionBudget must be >= 1, got $accountConnectionBudget"
        }
    }

    internal val json: Json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    internal val state = ClientState(passwordSupplier)
    internal val mutex = Mutex()
    internal val http = HttpEngine(apiClient, this) { cdn.value }
    internal val auth = AuthApi(this)
    internal val folderIds = FolderIdCache()

    /**
     * Work nobody waits for, such as deleting a leased object once its link
     * is in hand. Cancelled by [close]; an object whose delete is cut short
     * stays until the caller sweeps its lease folder.
     */
    internal val background = CoroutineScope(SupervisorJob())

    private class PrefetchedDetail(val fileId: String, val at: TimeMark, val deferred: Deferred<FileDetail>)

    private val warmMutex = Mutex()
    private var folderWarmJob: Job? = null
    private val prefetchedDetail = MutableStateFlow<PrefetchedDetail?>(null)

    internal fun cacheDownloadDetail(fileId: String, detail: Deferred<FileDetail>): () -> Unit {
        val entry = PrefetchedDetail(fileId, timeSource.markNow(), detail)
        prefetchedDetail.value = entry
        return { prefetchedDetail.compareAndSet(entry, null) }
    }

    internal fun invalidatePrefetchedDetail() {
        prefetchedDetail.update { old ->
            old?.deferred?.cancel()
            null
        }
    }

    internal fun consumePrefetchedDetail(fileId: String): Deferred<FileDetail>? {
        while (true) {
            val current = prefetchedDetail.value ?: return null
            if (current.fileId != fileId || current.at.elapsedNow() >= 15.seconds || current.deferred.isCancelled) {
                if (prefetchedDetail.compareAndSet(current, null)) {
                    if (current.fileId != fileId) current.deferred.cancel()
                    return null
                }
                continue
            }
            if (prefetchedDetail.compareAndSet(current, null)) return current.deferred
        }
    }

    // Demand owns connection admission. A speculative one-byte request would bypass
    // the signed URL gate and can delay the first useful byte on high-latency edges.
    internal fun warmHostIfCold(@Suppress("UNUSED_PARAMETER") rawUrl: String): Deferred<Unit>? = null

    internal fun onFolderListed(files: List<FileStat>, isFirstPage: Boolean) {
        if (!ownsCdnClient || !isFirstPage) return
        val candidate = files.firstOrNull { it.isFile && it.sizeBytes > 64 * 1024 && !it.trashed }
        background.launch {
            warmMutex.withLock {
                folderWarmJob?.cancel()
                if (candidate == null) {
                    folderWarmJob = null
                    return@withLock
                }
                invalidatePrefetchedDetail()
                val debounce = if (hostHealth.hasAnyWarmHost()) 150.milliseconds else 40.milliseconds
                folderWarmJob = background.launch {
                    delay(debounce)
                    val detailDef = background.async {
                        withApiPriority(ApiRequestPriority.BACKGROUND) { fetchFileDetailLive(candidate.id, usage = FILE_USAGE_FETCH) }
                    }
                    val discard = cacheDownloadDetail(candidate.id, detailDef)
                    try {
                        val detail = detailDef.await()
                        detail.downloadUrl?.let { warmHostIfCold(it)?.await() }
                    } catch (t: Throwable) {
                        discard()
                        detailDef.cancel()
                    }
                }
            }
        }
    }

    /**
     * Bounds the storage leased objects take at once; see [LeaseBudget]. Null
     * leaves leases unbounded, which suits an account with room to spare. Read
     * at each lease, so it can be set once the account's free space is known.
     */
    @Volatile
    var leaseBudget: LeaseBudget? = null

    /**
     * Automatically sets [leaseBudget] to 90 % of the account's remaining storage
     * the first time [getQuota] reports a positive storage limit while [leaseBudget] is null.
     */
    @Volatile
    var autoLeaseBudget: Boolean = true

    /**
     * Reconciles [quotaFlow] and [transferQuotaFlow] in the background after mutations
     * and transfers once the corresponding flow has been observed or seeded.
     */
    @Volatile
    var reconcileAccountStateInBackground: Boolean = ownsHttpClient

    internal val accountState = AccountState(this)

    /** Latest known storage and daily cloud-download quota, including local mutation projections. */
    val quotaFlow: StateFlow<QuotaResponse?> get() = accountState.quotaFlow

    /** Read-only snapshot of [quotaFlow]. */
    val currentQuota: QuotaResponse? get() = quotaFlow.value

    /** Latest known monthly and daily transfer allowances, including live byte projections. */
    val transferQuotaFlow: StateFlow<TransferQuota?> get() = accountState.transferQuotaFlow

    /** Read-only snapshot of [transferQuotaFlow]. */
    val currentTransferQuota: TransferQuota? get() = transferQuotaFlow.value

    /** Latest known user profile (`GET /v1/user/me`). */
    val userProfileFlow: StateFlow<UserProfile?> get() = accountState.userProfileFlow

    /** Read-only snapshot of [userProfileFlow]. */
    val currentUserProfile: UserProfile? get() = userProfileFlow.value

    /**
     * Whether the account is on the free tier (`false` for premium, `true` for free,
     * `null` before either [getTransferQuota] or [getQuota] has reported a tier).
     */
    val isFreeAccountFlow: StateFlow<Boolean?> get() = accountState.isFreeAccountFlow

    /** Read-only snapshot of [isFreeAccountFlow]. */
    val isFreeAccount: Boolean? get() = isFreeAccountFlow.value

    /**
     * Pre-populates [quotaFlow], [transferQuotaFlow] and [userProfileFlow] from cached
     * state without overwriting values already fetched from the network.
     */
    fun seedAccountState(
        quota: QuotaResponse? = null,
        transferQuota: TransferQuota? = null,
        userProfile: UserProfile? = null,
    ) = accountState.seed(quota = quota, transferQuota = transferQuota, userProfile = userProfile)

    /** Records file metadata so subsequent trash, restore and delete calls project exact byte deltas. */
    fun observeFiles(files: Iterable<FileStat>) = accountState.observeFiles(files)

    /** Records a folder's known physical subtree byte size so folder trash/delete/restore projects exact deltas. */
    fun observeFolderSubtree(folderId: String, physicalBytes: Long, trashed: Boolean = false) =
        accountState.observeFolderSubtree(folderId, physicalBytes, trashed)

    /** Optimistically projects moving [ids] to the trash (idempotent with the subsequent [batchTrash] call). */
    fun noteFilesTrashed(ids: Collection<String>, reconcile: Boolean = false) =
        accountState.onFilesTrashed(ids, reconcile = reconcile)

    /** Optimistically projects restoring [ids] from the trash (idempotent with [batchUntrash]). */
    fun noteFilesUntrashed(ids: Collection<String>, reconcile: Boolean = false) =
        accountState.onFilesUntrashed(ids, reconcile = reconcile)

    /** Optimistically projects permanently deleting [ids] (idempotent with [batchDelete] / [deleteFile]). */
    fun noteFilesDeleted(ids: Collection<String>, reconcile: Boolean = false) =
        accountState.onFilesDeleted(ids, reconcile = reconcile)

    /** Reverts optimistic transitions on [snapshots] back to their pre-operation states. */
    fun revertFiles(snapshots: Iterable<FileStat>) = accountState.revertFiles(snapshots)

    /** Projects an authoritative local storage usage figure onto [quotaFlow]. */
    fun noteStorageUsage(usageBytes: Long, reconcile: Boolean = false) =
        accountState.noteStorageUsage(usageBytes, reconcile = reconcile)

    /** Adjusts [quotaFlow] by an explicit storage and trash byte delta. */
    fun adjustStorageUsage(usageDeltaBytes: Long, trashDeltaBytes: Long = 0L, reconcile: Boolean = true) =
        accountState.adjustStorageUsage(usageDeltaBytes, trashDeltaBytes, reconcile)

    /**
     * Drops the memoized path-to-folder-id map. The SDK clears it after every
     * mutation it performs itself; call this when a folder was moved, renamed
     * or deleted through some other client.
     */
    suspend fun clearFolderIdCache() = folderIds.invalidateAll()

    /**
     * Ensures the client has a valid access token: the in-memory session, the
     * stored one, a refresh, and only then a password sign-in. A dead refresh
     * token is cleared from the store before that sign-in. Safe to call
     * repeatedly. Optional: any API call logs in the same way first.
     */
    suspend fun login(): Session = mutex.withLock { auth.loginLocked() }

    /**
     * Initiates a first-party RFC 8628 device authorization flow (`POST /v1/auth/device/code`)
     * and returns the browser URLs (`googleAuthUrl` and `qrLoginUrl`) plus polling parameters.
     */
    suspend fun startDeviceAuthorization(
        scope: String = DEFAULT_OAUTH_SCOPE,
        platformName: String = "Piko",
        deviceId: String = explicitDeviceId?.takeIf { it.isNotBlank() } ?: generateDeviceId(),
    ): DeviceAuthorization = auth.startDeviceAuthorization(
        scope = scope,
        platformName = platformName,
        deviceId = deviceId,
    )

    /**
     * Performs a single RFC 8628 poll step against `POST /v1/auth/token`.
     * When [commit] is true and the user has confirmed sign-in, persists the session to
     * [sessionStore] and updates [currentSession].
     */
    suspend fun pollDeviceAuthorization(
        authorization: DeviceAuthorization,
        commit: Boolean = true,
    ): DevicePollResult = auth.pollDeviceAuthorization(authorization, commit = commit)

    /**
     * Polls [authorization] until the user confirms sign-in in their system browser,
     * the code expires, the user denies access, or the calling coroutine is cancelled.
     */
    suspend fun awaitDeviceAuthorization(
        authorization: DeviceAuthorization,
        commit: Boolean = true,
        onPoll: (suspend (DevicePollResult) -> Unit)? = null,
    ): Session = auth.awaitDeviceAuthorization(authorization, commit = commit, onPoll = onPoll)

    /**
     * Warms the client up: authenticates and performs one cheap API call so the
     * captcha handshake happens now rather than on the first request the user
     * is waiting for. Failures propagate — a caller that wants best-effort
     * warm-up should catch.
     */
    suspend fun prewarm(): QuotaResponse {
        login()
        return getQuota()
    }

    /** Discards the cached session (in-memory and on disk). Next [login] will re-authenticate. */
    suspend fun logout() = mutex.withLock {
        state.session = null
        // The captcha token is bound to the signed-out user id; keeping it
        // would send the next account's requests with the previous one's token.
        state.captchaToken = ""
        accountState.clearOnLogout()
        sessionStore.clear(account)
    }

    /** Currently cached session, if any. Read-only snapshot. */
    val currentSession: Session? get() = state.session

    /**
     * The same value as [currentSession], observable. Emits on every login,
     * refresh and logout, so a UI can follow sign-in state without polling.
     */
    val sessionFlow: StateFlow<Session?> = state.sessionFlow.asStateFlow()

    /** Closes the underlying HTTP clients that were created by this SDK. No-op for injected ones. */
    fun close() {
        background.cancel()
        if (ownsHttpClient) apiClient.close()
        if (ownsCdnClient && cdn.isInitialized()) cdn.value.close()
        if (ownsWsClient && wsClient.isInitialized()) wsClient.value.close()
    }

    companion object {
        /** Shared live block and persistence buffer budget, independent of declared HTTP range size. */
        const val DEFAULT_TRANSPORT_MEMORY_BUDGET_BYTES: Long = 64L * 1024 * 1024

        /**
         * Concurrent connections one file reads over, and the default budget
         * of a [RangeReader].
         *
         * Measured 2026-09-02: one signed PikPak URL accepts exactly 8
         * concurrent connections and answers the 9th onward with 503, the
         * excess count matching n − 8 precisely. Two different URLs get 8 each,
         * so the cap is per URL or per edge host rather than per client.
         * Per-connection throughput sits near 0.8 MB/s regardless of how many
         * are open, so the aggregate scales linearly to that ceiling.
         *
         * See [DEFAULT_ACCOUNT_CONNECTION_BUDGET] for the wider limit above it.
         */
        const val DEFAULT_CONNECTION_BUDGET = 8

        /**
         * Concurrent connections one account may hold across all files at once.
         *
         * A second, wider limit sits above the per-URL one: 8 on each of
         * several URLs is eventually refused too, either with 503 or by
         * dropping the TLS handshake before a status line. Measured 2026-09-10
         * against a 54-file pack spread over 12 distinct edge hosts — 16 were
         * admitted without a single refusal, while 32, 64 and 96 requested all
         * settled at exactly 20 admitted.
         *
         * Measured again 2026-09-26 on 720P transcodes of 12 files: 8 and 16
         * requested were all admitted; 24, 32 and 40 requested got 11, 13 and 9,
         * the rest answered 503. Past the limit, asking for more got fewer, so
         * overshooting it costs connections rather than merely wasting requests.
         *
         * 16 is the largest round number under that ceiling, and it divides
         * into the two consumers that matter: playback holding 8 on one file
         * while a background download holds 8 on another. Nothing has to
         * reserve them — the per-URL cap already stops one file from taking
         * more than half, and priority decides the rest.
         *
         * Not a per-host limit; the refusals appeared with the connections
         * spread across a dozen hosts.
         *
         * What this bounds is what PikPak tolerates, which is not the same as
         * what a consumer's line can carry, and the smaller of the two governs.
         * At the ~0.8 MB/s per connection measured above, eight connections
         * already fill 50 Mbit/s; opening sixteen there does not move more
         * bytes, it only makes each one slower and the slowest ones much
         * slower. A consumer on a constrained line should lower this to roughly
         * its bandwidth divided by that per-connection figure — on such a line
         * playback stalls and long-tail latency were measured getting worse,
         * and total throughput falling by a third, purely from the extra
         * concurrency. Raise it towards this default only with the bandwidth to
         * use it.
         */
        const val DEFAULT_ACCOUNT_CONNECTION_BUDGET = 16

        /**
         * The per-platform CDN client the SDK would build for itself. Pass it
         * as `cdnHttpClient` when you inject your own API client but still
         * want the tuned connection pool for downloads. You own its lifecycle.
         *
         * [perHostLimit] should be at least the client's account budget: the
         * gates are the limit, and an engine cap under them only queues
         * requests where RangeReader cannot see them.
         */
        fun tunedCdnClient(perHostLimit: Int = DEFAULT_ACCOUNT_CONNECTION_BUDGET): HttpClient =
            defaultCdnHttpClient(perHostLimit)
    }
}

/** A duplicate comes within a lease's own lifetime, so the last few hundred ids are plenty. */
private const val DELETED_LEASES_KEPT = 256

internal class ClientState(val passwordSupplier: (suspend () -> String)?) {
    val sessionFlow = MutableStateFlow<Session?>(null)
    var session: Session?
        get() = sessionFlow.value
        set(value) {
            sessionFlow.value = value
        }

    @Volatile var captchaToken: String = ""
}

internal class StreamSizeListener(
    val onTotalSize: (Long) -> Unit,
) : AbstractCoroutineContextElement(StreamSizeListener) {
    companion object Key : CoroutineContext.Key<StreamSizeListener>
}
