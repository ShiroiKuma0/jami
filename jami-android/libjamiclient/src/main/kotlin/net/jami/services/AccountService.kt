/*
 *  Copyright (C) 2004-2025 Savoir-faire Linux Inc.
 *
 *  This program is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  This program is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with this program. If not, see <https://www.gnu.org/licenses/>.
 */
package net.jami.services

import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import io.reactivex.rxjava3.core.Completable
import io.reactivex.rxjava3.core.Flowable
import io.reactivex.rxjava3.core.Maybe
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.core.Single
import io.reactivex.rxjava3.processors.PublishProcessor
import io.reactivex.rxjava3.schedulers.Schedulers
import io.reactivex.rxjava3.subjects.BehaviorSubject
import io.reactivex.rxjava3.subjects.PublishSubject
import io.reactivex.rxjava3.subjects.SingleSubject
import io.reactivex.rxjava3.subjects.Subject
import net.jami.daemon.*
import net.jami.model.*
import net.jami.model.Call.Direction
import net.jami.model.interaction.*
import net.jami.model.interaction.Interaction.TransferStatus
import net.jami.services.ConversationFacade.SearchResult
import net.jami.utils.Log
import net.jami.utils.SwigNativeConverter
import net.jami.utils.TimestampUtils
import java.io.File
import java.io.UnsupportedEncodingException
import java.net.URLEncoder
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.collections.ArrayList
import kotlin.collections.HashMap

/**
 * This service handles the accounts
 * - Load and manage the accounts stored in the daemon
 * - Keep a local cache of the accounts
 * - handle the callbacks that are send by the daemon
 */
class AccountService(
    private val mExecutor: ScheduledExecutorService,
    private val mHistoryService: HistoryService,
    private val mDeviceRuntimeService: DeviceRuntimeService,
    private val mVCardService: VCardService,
    private val fileTransferInfoProvider: FileTransferInfoProvider = JamiFileTransferInfoProvider
) {
    private val scheduler = Schedulers.from(mExecutor)
    private val conversationCallbacks = ConversationCallbackDispatcher()
    private class ConversationLoad(
        val conversation: Conversation,
        val subject: SingleSubject<Conversation>
    )
    private val conversationLoadingTasks = HashMap<Long, ConversationLoad>()
    private val pendingTransferDestinations = ConcurrentHashMap<Triple<String, String, String>, File>()

    /** Crash-safe re-register ledger hook (the app wires it to persistent prefs; the watchdog heals
     *  from it at startup). Called (id, true) synchronously BEFORE the disable half of an
     *  unregister→register nudge and (id, false) after the re-enable half. sendRegister PERSISTS
     *  ACCOUNT_ENABLE to the account config, so a process death inside the 1.5-s window leaves the
     *  account disabled ON DISK (2026-07-23: an install kill during a recovery burst left two
     *  accounts disabled); a marker surviving into the next process marks the account for healing. */
    @Volatile var reregisterMarker: ((accountId: String, inFlight: Boolean) -> Unit)? = null
    /**
     * @return the current Account from the local cache
     */
    var currentAccount: Account?
        get() = mAccountList.getOrNull(0)
        set(account) {
            // the account order is changed
            // the current Account is now on the top of the list
            val accounts: List<Account> = mAccountList
            if (account == null || accounts.isEmpty() || accounts[0] === account)
                return
            val orderedAccountIdList: MutableList<String> = ArrayList(accounts.size)
            val selectedID = account.accountId
            orderedAccountIdList.add(selectedID)
            for (a in accounts) {
                if (a.accountId == selectedID)
                    continue
                orderedAccountIdList.add(a.accountId)
            }
            setAccountOrder(orderedAccountIdList)
        }

    private var mAccountList: List<Account> = ArrayList()
    private var mHasSipAccount = false
    private var mHasRingAccount = false
    private val accountsSubject = BehaviorSubject.create<List<Account>>()
    private val observableAccounts: Subject<Account> = PublishSubject.create()

    private val activeCallsSubject: Subject<ConversationActiveCalls> =
        PublishSubject.create()
    val activeCallsObservable: Observable<ConversationActiveCalls> =
        activeCallsSubject

    private val authResultSubject: Subject<AuthResult> = PublishSubject.create()
    val authResultObservable: Observable<AuthResult> = authResultSubject

    // This variable should only be used for testing purposes.
    var customNameServer: String? = null

    data class ConversationActiveCalls(
        val accountId: String,
        val conversationUri: Uri,
        val activeCalls: List<Conversation.ActiveCall>
    )

    val currentAccountSubject: Observable<Account> = accountsSubject
        .filter { l -> l.isNotEmpty() }
        .map { l -> l[0] }
        .distinctUntilChanged()

    data class Message(
        val accountId: String,
        val messageId: String?,
        val callId: String?,
        val author: String,
        val messages: Map<String, String>
    )

    class Location(
        val account: String,
        val callId: String?,
        val peer: Uri,
        var date: Long) {
        enum class Type {
            Position, Stop
        }

        lateinit var type: Type
        var latitude = 0.0
        var longitude = 0.0

        override fun toString(): String = "Location{$type $latitude $longitude $date account:$account callId:$callId peer:$peer}"

        companion object {
            /**
             * A location message, as peers send it in an "application/geo" payload,
             * or null if it is not one.
             */
            fun parse(account: String, callId: String?, peer: Uri, json: String,
                      now: Long = System.currentTimeMillis()): Location? {
                val obj = JsonParser.parseString(json).asJsonObject
                val type = obj["type"]?.asString
                // Jami for desktop sends its Stop without a time: date it on reception.
                val date = obj["time"]?.asLong ?: now
                return when {
                    type.equals(Type.Stop.toString(), ignoreCase = true) ->
                        Location(account, callId, peer, date).apply { this.type = Type.Stop }
                    (type == null || type.equals(Type.Position.toString(), ignoreCase = true))
                            && obj.has("lat") && obj.has("long") ->
                        Location(account, callId, peer, date).apply {
                            this.type = Type.Position
                            latitude = obj["lat"].asDouble
                            longitude = obj["long"].asDouble
                        }
                    else -> null
                }
            }
        }
    }

    private val incomingMessageSubject: Subject<Message> = PublishSubject.create()
    private val incomingSwarmMessageSubject: Subject<Interaction> = PublishSubject.create()
    val incomingMessages: Observable<Pair<Account, TextMessage>> = incomingMessageSubject
        .concatMapMaybe { msg -> getAccountSingle(msg.accountId)
          .flatMapMaybe { a: Account ->
            val message = msg.messages[CallService.MIME_TEXT_PLAIN]
            if (a.isSip && message != null) {
                return@flatMapMaybe mHistoryService
                    .incomingMessage(msg.accountId, msg.messageId, msg.author, message)
                    .map { Pair(a, it) }
                    .toMaybe()
            }
            Maybe.empty()
        }}
        .share()
    val locationUpdates: Observable<Location> = incomingMessageSubject
        .flatMapMaybe { msg: Message ->
            try {
                val loc = msg.messages[CallService.MIME_GEOLOCATION] ?: return@flatMapMaybe Maybe.empty<Location>()
                Location.parse(msg.accountId, msg.callId, Uri.fromId(msg.author), loc)
                    ?.let { Maybe.just(it) } ?: Maybe.empty()
            } catch (e: Exception) {
                Log.w(TAG, "Failed to receive geolocation", e)
                Maybe.empty()
            }
        }
        .share()
    private val messageSubject: Subject<Interaction> = PublishSubject.create()
    private val dataTransfersProcessor = PublishProcessor.create<DataTransfer>().toSerialized()
    val dataTransfers: Flowable<DataTransfer>
        get() = dataTransfersProcessor
    private val incomingRequestsSubject: Subject<TrustRequest> = PublishSubject.create()

    enum class LookupState(state: Int) {
        Success(0),
        Invalid(1),
        NotFound(2),
        NetworkError(3);
        companion object {
            fun fromInt(state: Int) = entries[state]
        }
    }
    data class RegisteredName(
        val accountId: String,
        val query: String,
        val name: String,
        val address: String? = null,
        val state: LookupState = LookupState.Success
    )

    data class ConversationSearchResult(val results: List<Interaction>)
    private val conversationSearches: MutableMap<Long, Subject<ConversationSearchResult>> = ConcurrentHashMap()
    private val loadingTasks: MutableMap<Long, SingleSubject<List<Interaction>>> = ConcurrentHashMap()

    class UserSearchResult(val accountId: String, val query: String, val state: Int = 0, val results: List<Contact> = emptyList())

    private val registeredNameSubject: Subject<RegisteredName> = PublishSubject.create()
    private val searchResultSubject: Subject<UserSearchResult> = PublishSubject.create()

    private data class DeviceRevocationResult (
        val accountId: String,
        val deviceId: String,
        val code: Int
    )

    private data class MigrationResult (
        val accountId: String,
        val state: String
    )

    private val mDeviceRevocationSubject: Subject<DeviceRevocationResult> = PublishSubject.create()
    private val mMigrationSubject: Subject<MigrationResult> = PublishSubject.create()
    private val registeredNames: Observable<RegisteredName>
        get() = registeredNameSubject
    private val searchResults: Observable<UserSearchResult>
        get() = searchResultSubject
    val incomingSwarmMessages: Observable<TextMessage>
        get() = incomingSwarmMessageSubject
            .filter { i: Interaction -> i is TextMessage }
            .map { i: Interaction -> i as TextMessage }
    val messageStateChanges: Observable<Interaction>
        get() = messageSubject
    val incomingRequests: Observable<TrustRequest>
        get() = incomingRequestsSubject

    /**
     * @return true if at least one of the loaded accounts is a SIP one
     */
    fun hasSipAccount(): Boolean = mHasSipAccount

    /**
     * @return true if at least one of the loaded accounts is a Jami one
     */
    fun hasJamiAccount(): Boolean = mHasRingAccount

    /**
     * Loads the accounts from the daemon and then builds the local cache (also sends ACCOUNTS_CHANGED event)
     *
     * @param isConnected sets the initial connection state of the accounts
     */
    fun loadAccountsFromDaemon(isConnected: Boolean) {
        refreshAccountsCacheFromDaemon()
        // Called on the daemon executor during bootstrap. Do not enqueue activation behind
        // pushes already waiting for bootstrap to finish.
        setAccountsActiveOnExecutor(isConnected)
    }

    private fun refreshAccountsCacheFromDaemon() {
        val curList: List<Account> = mAccountList
        val toLoad: MutableList<Account> = ArrayList()
        val newAccounts: List<Account> = JamiService.getAccountList().map { id ->
            curList.find { it.accountId == id } ?: Account(id, JamiService.getAccountDetails(id), JamiService.getCredentials(id), JamiService.getVolatileAccountDetails(id)).apply {
                toLoad.add(this)
            }
        }
        mAccountList = newAccounts
        val scheduler = Schedulers.computation()
        toLoad.forEach { account ->
            account.registrationStateObservable
                .filter {
                    it != AccountConfig.RegistrationState.UNLOADED &&
                        it != AccountConfig.RegistrationState.INITIALIZING &&
                        it != AccountConfig.RegistrationState.ERROR_NEED_MIGRATION
                }
                .firstElement()
                .observeOn(scheduler)
                .flatMapCompletable { Completable.fromAction { loadAccount(account) } }
                .subscribe(account.loadedSubject)
        }
        // Cleanup removed accounts
        for (acc in curList) if (!newAccounts.contains(acc)) acc.cleanup()
        accountsSubject.onNext(newAccounts)
    }

    private fun refreshConversationPermissions(conversation: Conversation) {
        conversation.setPermissions(
            JamiService.getConversationPermissions(conversation.accountId, conversation.uri.rawRingId)
        )
    }

    private fun loadAccount(account: Account) {
        if (!account.isJami) {
            return
        }
        Log.w(TAG, "${account.accountId} loading devices")
        account.devices = loadAccountDevices(account.accountId)
        Log.w(TAG, "${account.accountId} loading contacts")
        val contacts = JamiService.getContacts(account.accountId).toNative()
        account.setContacts(contacts)
        Completable.fromAction {
            for (contact in account.contacts.values.toList()) {
                loadContactMetadata(account, contact.uri)
            }
        }.subscribeOn(scheduler).blockingAwait()
        val conversations: List<String> = JamiService.getConversations(account.accountId)
        Log.w(TAG, "${account.accountId} loading ${conversations.size} conversations: ")
        for (conversationId in conversations) {
            try {
                val info: Map<String, String> = JamiService.conversationInfos(account.accountId, conversationId).toNativeFromUtf8()
                //info.forEach { (key, value) -> Log.w(TAG, "conversation info: $key $value") }
                val isSyncing = "true" == info["syncing"]
                val daemonMode = parseConversationMode(
                    account.accountId, conversationId, info["mode"],
                    if (isSyncing) Conversation.Mode.OneToOne else null
                ) ?: continue
                val mode = if (isSyncing) Conversation.Mode.Syncing else daemonMode
                val conversation = account.newSwarm(conversationId, mode)
                if (isSyncing) {
                    conversation.requestMode = daemonMode
                }
                conversation.updateTimestamps(info)
                conversation.setProfile(mVCardService.loadConversationProfile(info))
                refreshConversationPermissions(conversation)
                if (mode == Conversation.Mode.Syncing) {
                    conversation.lastEvent = ContactEvent(TimestampUtils.fromDetails(info, "created"))
                }
                JamiService.getActiveCalls(account.accountId, conversationId)
                    .map { Conversation.ActiveCall(it) }
                    .let { conversation.setActiveCalls(it) }

                val preferences = // Load conversation preferences (color, symbol, etc.)
                    JamiService.getConversationPreferences(account.accountId, conversationId)
                conversation.updatePreferences(preferences)

                conversation.setLastMessageNotified(mHistoryService.getLastMessageNotified(account.accountId, conversation.uri))
                for (member in JamiService.getConversationMembers(account.accountId, conversationId)) {
                    /*for (Map.Entry<String, String> i : member.entrySet()) {
                        Log.w(TAG, "conversation member: " + i.getKey() + " " + i.getValue());
                    }*/
                    val uri = Uri.fromId(member["uri"]!!)
                    val role = MemberRole.fromString(member["role"] ?: "")
                    val lastDisplayed = member["lastDisplayed"]
                    var contact = conversation.findContact(uri)
                    if (contact == null) {
                        contact = account.getContactFromCache(uri)
                        conversation.addContact(contact, role)
                    }
                    if (!lastDisplayed.isNullOrEmpty()) {
                        if (contact.isUser) {
                            conversation.setLastMessageRead(lastDisplayed)
                        } else {
                            conversation.setLastMessageDisplayed(uri.host, lastDisplayed)
                        }
                    }
                }
                if (!conversation.isSyncing() && !conversation.lastElementLoadedSubject.hasValue())
                    conversation.lastElementLoadedSubject.onSuccess(loadMore(conversation, 8).ignoreElement().cache())
                account.conversationStarted(conversation)
            } catch (e: Exception) {
                Log.w(TAG, "Error loading conversation", e)
            }
        }
        Log.w(TAG, "${account.accountId} loading conversation requests")
        for (requestData in JamiService.getConversationRequests(account.accountId).map { it.toNativeFromUtf8() }) {
            try {
                /* for ((key, value) in requestData.entries)
                Log.e(TAG, "Request: $key $value") */
                val from = Uri.fromString(requestData["from"]!!)
                val conversationId = requestData["id"] ?: continue
                val mode = parseConversationMode(
                    account.accountId, conversationId, requestData["mode"], Conversation.Mode.OneToOne
                ) ?: continue
                account.addRequest(TrustRequest(
                    account.accountId,
                    from,
                    requestData["received"]!!.toLong() * 1000L,
                    Uri(Uri.SWARM_SCHEME, conversationId),
                    mVCardService.loadConversationProfile(requestData),
                    mode))
            } catch (e: Exception) {
                Log.w(TAG, "Error loading request", e)
            }
        }
        account.setHistoryLoaded()
    }

    fun getNewAccountName(prefix: String): String {
        val accountList = mAccountList
        var name = String.format(prefix, "").trim { it <= ' ' }
        if (accountList.firstOrNull { it.alias == name } == null) {
            return name
        }
        var num = 1
        do {
            num++
            name = String.format(prefix, num).trim { it <= ' ' }
        } while (accountList.firstOrNull { it.alias == name } != null)
        return name
    }

    /**
     * Adds a new Account in the Daemon (also sends an ACCOUNT_ADDED event)
     * Sets the new account as the current one
     *
     * @param map the account details
     * @return the created Account
     */
    fun addAccount(map: Map<String, String>): Observable<Account> =
        Single.fromCallable {
            JamiService.addAccount(StringMap.toSwig(map)).apply {
            if (isEmpty()) throw RuntimeException("Unable to create account.") }
        }
        .flatMapObservable { accountId ->
            Observable.merge(observableAccountList.mapOptional { Optional.ofNullable(it.firstOrNull { a -> a.accountId == accountId }) },
                observableAccounts.filter { account: Account -> account.accountId == accountId })
        }
        .subscribeOn(scheduler)

    /**
     * @return the Account from the local cache that matches the accountId
     */
    fun getAccount(accountId: String?): Account? =
        if (!accountId.isNullOrEmpty()) mAccountList.find { accountId == it.accountId } else null

    fun getAccountSingle(accountId: String): Single<Account> = accountsSubject
        .firstOrError()
        .map { accounts -> accounts.first { it.accountId == accountId } }

    val observableAccountList: Observable<List<Account>>
        get() = accountsSubject

    fun getObservableAccountUpdates(accountId: String): Observable<Account> =
        observableAccounts.filter { acc -> acc.accountId == accountId }

    fun getObservableAccountProfile(accountId: String): Observable<Pair<Account, Profile>> =
        getObservableAccount(accountId).flatMap { a: Account ->
            mVCardService.loadProfile(a).map { profile -> Pair(a, profile) }
        }

    fun getObservableAccount(accountId: String): Observable<Account> =
        Observable.fromCallable<Account> { getAccount(accountId)!! }
            .concatWith(getObservableAccountUpdates(accountId))

    fun getObservableAccount(account: Account): Observable<Account> =
        Observable.just(account)
            .concatWith(observableAccounts.filter { acc -> acc === account })

    val currentProfileAccountSubject: Observable<Pair<Account, Profile>>
        get() = currentAccountSubject
            .switchMap { a -> getObservableAccount(a) }
            .switchMap { a: Account ->
                mVCardService.loadProfile(a).map { profile -> Pair(a, profile) }
            }

    fun subscribeBuddy(accountID: String, uri: String, flag: Boolean) {
        if (flag) net.jami.utils.InboundEvidence.noteSubscribe()   // its cached-presence echo isn't real inbound
        mExecutor.execute { JamiService.subscribeBuddy(accountID, uri, flag) }
    }

    /** One-off presence refresh that RELEASES itself again.
     *
     *  A bare `subscribeBuddy(…, true)` is a permanent +1 on the daemon's per-URI presence
     *  refcount (presence_manager.cpp starts a DHT listen on 0→1 and only cancels on ≤0), so an
     *  unbalanced call pins a listener for the life of the process. Worse, it prevents
     *  [resubscribeAccountPresence]'s own release from ever reaching 0 for that contact, which is
     *  exactly how the 68-listener set of +149 became permanent. Any caller wanting a momentary
     *  presence refresh must use this instead of calling subscribeBuddy directly.
     *
     *  The +1/−1 pair is invisible to [presenceHeld], which does its own counting — so this cannot
     *  desynchronise the bounded set. */
    fun refreshBuddyPresence(accountId: String, uri: String) {
        subscribeBuddy(accountId, uri, true)
        scheduler.scheduleDirect({ subscribeBuddy(accountId, uri, false) },
            PRESENCE_REFRESH_HOLD_MS, TimeUnit.MILLISECONDS)
    }

    fun setMessageDisplayed(accountId: String?, conversationUri: Uri, messageId: String) {
        mExecutor.execute { JamiService.setMessageDisplayed(accountId, conversationUri.uri, messageId, 3) }
    }

    fun startConversation(accountId: String, initialMembers: Collection<String>): Single<Conversation> =
        getAccountSingle(accountId).flatMap { account ->
            Log.w(TAG, "startConversation")
            val id = JamiService.startConversation(accountId)
            if (id.isEmpty())
                return@flatMap Single.error(IllegalStateException("Daemon failed to create conversation"))
            // conversationReady was routed for this id before startConversation returned;
            // the route is FIFO, so this runs once conversationReadyNow has registered it.
            conversationCallbacks.submit(accountId, id) {
                val conversation = account.getSwarm(id)
                    ?: throw IllegalStateException("Conversation $id was not registered")
                for (member in initialMembers) {
                    Log.w(TAG, "addConversationMember $member")
                    JamiService.addConversationMember(accountId, id, member)
                    conversation.addContact(account.getContactFromCache(member), MemberRole.INVITED)
                }
                conversation
            }
        }.subscribeOn(scheduler)

    fun startFeedConversation(accountId: String): Single<Conversation> =
        getAccountSingle(accountId).flatMap { account ->
            if (account.isSip)
                return@flatMap Single.error(IllegalArgumentException("Feeds require a Jami account"))
            val id = JamiService.startFeedConversation(accountId)
            if (id.isEmpty())
                return@flatMap Single.error(IllegalStateException("Daemon failed to create Feed"))
            conversationCallbacks.submit(accountId, id) {
                account.getSwarm(id)
                    ?: throw IllegalStateException("Feed $id was not registered")
            }
        }.subscribeOn(scheduler)

    fun removeConversation(accountId: String, conversationUri: Uri): Completable =
        Completable.fromAction { JamiService.removeConversation(accountId, conversationUri.rawRingId) }
            .subscribeOn(scheduler)

    // SK-OPENDIAG: who keeps asking for more history? Logged for the first 3 calls per
    // conversation and then every 50th, with the calling frames.
    private val replyLoadsInFlight: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val replyLoadIds = java.util.concurrent.ConcurrentHashMap<Long, String>()
    private val replyLoadsAnswered: MutableSet<Long> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val skLoadMoreCalls = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
    private fun skTraceCaller(kind: String, conversation: Conversation, n: Int) {
        if (!net.jami.utils.SkTrace.enabled) return   // a stack capture per load is not free
        val c = skLoadMoreCalls.getOrPut(conversation.uri.rawRingId) { java.util.concurrent.atomic.AtomicInteger() }.incrementAndGet()
        if (c <= 3 || c % 50 == 0) {
            val frames = Throwable().stackTrace.drop(2).filter { it.className.startsWith("cx.ring") || it.className.startsWith("net.jami") }
                .take(6).joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
            net.jami.utils.SkTrace.log { "SK-OPENDIAG $kind #$c conv=${conversation.uri.rawRingId.take(8)} acct=${conversation.accountId.take(6)} n=$n from $frames" }
        }
    }

    fun loadMore(conversation: Conversation, n: Int = 32): Single<Conversation> {
        skTraceCaller("loadMore", conversation, n)
        synchronized(conversation.loadingLock()) {
            val mode = conversation.mode.blockingFirst()
            if (mode == Conversation.Mode.Syncing || mode == Conversation.Mode.Request) {
                Log.w(TAG, "loadMore: conversation is syncing")
                return Single.just(conversation)
            }
            conversation.loading?.let { return it }
            val ret = SingleSubject.create<Conversation>()
            conversation.loading = ret
            val load = ConversationLoad(conversation, ret)
            val tReq = System.currentTimeMillis()
            Single.fromCallable {
                synchronized(conversationLoadingTasks) {
                    JamiService.loadConversation(conversation.accountId, conversation.uri.rawRingId, "", n.toLong()).also { id ->
                        net.jami.utils.SkTrace.log { "SK-OPENDIAG loadConversation conv=${conversation.uri.rawRingId.take(8)} id=$id (queued ${System.currentTimeMillis() - tReq} ms)" }
                        if (id != 0L)
                            conversationLoadingTasks[id] = load
                    }
                }
            }.subscribeOn(Schedulers.io()).subscribe({ id ->
                if (id == 0L)
                    failConversationLoad(load, IllegalStateException("Conversation is unavailable"))
            }, { error ->
                failConversationLoad(load, error)
            })
            return ret
        }
    }

    private fun failConversationLoad(load: ConversationLoad, error: Throwable) {
        synchronized(load.conversation.loadingLock()) {
            if (load.conversation.loading === load.subject)
                load.conversation.stopLoading()?.onError(error)
        }
    }

    fun loadUntil(conversation: Conversation, from: String = "", until: String = ""): Single<List<Interaction>> {
        skTraceCaller("loadUntil from=${from.take(8)} until=${until.take(8)}", conversation, 0)
        val mode = conversation.mode.blockingFirst()
        if (mode == Conversation.Mode.Syncing || mode == Conversation.Mode.Request) {
            Log.w(TAG, "loadUntil: conversation is syncing")
            return Single.just(emptyList())
        }
        return SingleSubject.create<List<Interaction>>().apply {
            loadingTasks[JamiService.loadSwarmUntil(conversation.accountId, conversation.uri.rawRingId, from, until)] = this
        }
    }

    fun searchConversation(
        accountId: String,
        conversationUri: Uri,
        query: String = "",
        author: String = "",
        type: String = "",
        lastId: String = "",
        after: Long = 0,
        before: Long = 0,
        maxResult: Long = 0
    ): Observable<ConversationSearchResult> = PublishSubject.create<ConversationSearchResult>().apply {
        conversationSearches[JamiService.searchConversation(
            accountId, conversationUri.rawRingId, author, lastId, query, type, after, before, maxResult, 0)] = this
    }

    fun messagesFound(id: Long, accountId: String, conversationId: String, messages: List<Map<String, String>>) {
        if (conversationId.isEmpty()) {
            conversationSearches.remove(id)?.onComplete()
        } else if (messages.isNotEmpty()) {
            val account = getAccount(accountId) ?: return
            val conversation = account.getSwarm(conversationId) ?: return
            conversationSearches[id]?.onNext(ConversationSearchResult(messages.map { getInteraction(account, conversation, it) }))
        }
    }

    fun sendConversationMessage(accountId: String, conversationUri: Uri, txt: String, replyTo: String?, flag: Int = 0) {
        val conversation = checkNotNull(getAccount(accountId)?.getByUri(conversationUri)) {
            "Conversation is unavailable: ${conversationUri.uri}"
        }
        when (flag) {
            0 -> conversation.requirePermission(
                if (replyTo.isNullOrEmpty()) Conversation.Permission.Text else Conversation.Permission.TextReply)
            1 -> {
                val target = replyTo?.let(conversation::getMessage)
                if (txt.isEmpty()) conversation.requireMessageDeletion(target)
                else if (target?.type != Interaction.InteractionType.COLLAB_DOC)
                    conversation.requirePermission(Conversation.Permission.Edit)
            }
            2 -> conversation.requirePermission(Conversation.Permission.Reaction)
            else -> throw IllegalArgumentException("Unsupported message flag: $flag")
        }
        mExecutor.execute {
            Log.w(TAG, "sendConversationMessage ${conversationUri.rawRingId} $txt $replyTo $flag")
            JamiService.sendMessage(accountId, conversationUri.rawRingId, txt, replyTo ?: "", flag)
        }
    }

    fun deleteConversationMessage(accountId: String, conversationUri: Uri, messageId: String) {
        sendConversationMessage(accountId, conversationUri, "", messageId, 1)
    }
    fun editConversationMessage(accountId: String, conversationUri: Uri, txt: String, messageId: String) {
        sendConversationMessage(accountId, conversationUri, txt, messageId, 1)
    }
    fun sendConversationReaction(accountId: String, conversationUri: Uri, txt: String, replyTo: String) {
        sendConversationMessage(accountId, conversationUri, txt, replyTo, 2)
    }

    /**
     * Sets the order of the accounts in the Daemon
     *
     * @param accountOrder The ordered list of account ids
     */
    private fun setAccountOrder(accountOrder: List<String>) {
        mExecutor.execute {
            val order = StringBuilder()
            for (accountId in accountOrder) {
                order.append(accountId)
                order.append(File.separator)
            }
            JamiService.setAccountsOrder(order.toString())
        }
    }

    /**
     * Sets the account details in the Daemon
     */
    fun setAccountDetails(accountId: String, map: Map<String, String>) {
        Log.i(TAG, "setAccountDetails() $accountId")
        mExecutor.execute { JamiService.setAccountDetails(accountId, StringMap.toSwig(map)) }
    }

    fun migrateAccount(accountId: String, password: String): Single<String> {
        return mMigrationSubject
            .filter { r: MigrationResult -> r.accountId == accountId }
            .map { r: MigrationResult -> r.state }
            .firstOrError()
            .doOnSubscribe {
                val details = getAccount(accountId)!!.details
                details[ConfigKey.ARCHIVE_PASSWORD.key] = password
                mExecutor.execute { JamiService.setAccountDetails(accountId, StringMap.toSwig(details)) }
            }
            .subscribeOn(scheduler)
    }

    fun setAccountEnabled(accountId: String, active: Boolean) {
        mExecutor.execute { JamiService.sendRegister(accountId, active) }
    }

    // --- backup import (shiroikuma fork) --------------------------------------------------------
    // The importer has to sequence daemon calls exactly: quiesce the account, move directories on
    // disk, then have the daemon re-scan. These are therefore blocking, and the pause deliberately
    // does NOT touch explicitlyDeactivatedAccounts — it lasts seconds and is ours, not a user
    // intent to disable the account, which the watchdog would otherwise honour indefinitely.

    /** Creates an account under a chosen id, so a restored backup keeps the id its data uses.
     *  Bounded: a creation that never returns must not stall the rest of a multi-account restore
     *  (the unbounded version left an import with nothing to show for itself). */
    fun addAccountWithId(map: Map<String, String>, accountId: String, timeoutSec: Long = 60): String =
        mExecutor.submit<String> {
            JamiService.addAccount(StringMap.toSwig(map), accountId)
        }.get(timeoutSec, java.util.concurrent.TimeUnit.SECONDS)

    // All three are bounded. setAccountActive(shutdownConnections=true) on a live account can take
    // a long time, and an unbounded wait here is indistinguishable from a hang to anyone watching
    // (白い熊, 2026-07-28). A timeout leaves the task running; it does not abandon the account.

    fun pauseAccountForImport(accountId: String, timeoutSec: Long = 30) {
        mExecutor.submit { JamiService.setAccountActive(accountId, false, true) }
            .get(timeoutSec, java.util.concurrent.TimeUnit.SECONDS)
    }

    fun resumeAccountAfterImport(accountId: String, timeoutSec: Long = 30) {
        mExecutor.submit { JamiService.setAccountActive(accountId, true) }
            .get(timeoutSec, java.util.concurrent.TimeUnit.SECONDS)
    }

    /** Re-reads conversations and requests from disk — the daemon only scans at account load. */
    fun reloadConversationsAndRequests(accountId: String, timeoutSec: Long = 30) {
        mExecutor.submit { JamiService.reloadConversationsAndRequests(accountId) }
            .get(timeoutSec, java.util.concurrent.TimeUnit.SECONDS)
    }

    /**
     * Sets the activation state of the account in the Daemon
     */
    fun setAccountActive(accountId: String, active: Boolean) {
        // Mark the explicit intent synchronously so a queued background deactivation/restore
        // (which checks this marker, not the asynchronously-updated isActive) cannot undo it.
        if (active) {
            explicitlyDeactivatedAccounts.remove(accountId)
        } else {
            explicitlyDeactivatedAccounts.add(accountId)
            backgroundDeactivatedAccounts.remove(accountId)
        }
        mExecutor.execute { JamiService.setAccountActive(accountId, active) }
    }

    /**
     * Sets the activation state of all the accounts in the Daemon.
     * This preserves the original contract: proxy-enabled accounts are kept active
     * regardless of the requested state, as they rely on the proxy for connectivity.
     * Use deactivateProxyAccountsForBackground()/restoreProxyAccountsAfterBackground()
     * for battery-saving background optimization.
     */
    fun setAccountsActive(active: Boolean) {
        mExecutor.execute { setAccountsActiveOnExecutor(active) }
    }

    private fun setAccountsActiveOnExecutor(active: Boolean) {
        Log.i(TAG, "setAccountsActive() running… $active")
        // Keep explicit-deactivation markers consistent with bulk transitions.
        if (active) {
            explicitlyDeactivatedAccounts.clear()
        } else {
            for (a in mAccountList)
                if (!a.isDhtProxyEnabled) explicitlyDeactivatedAccounts.add(a.accountId)
        }
        for (a in mAccountList) {
            JamiService.setAccountActive(a.accountId, active || a.isDhtProxyEnabled)
        }
    }

    // Account ids deactivated by the background optimization, restored on foreground return
    // or push receipt. In-memory only: the in-process daemon resets every account to active
    // on (re)load, so nothing survives a process kill and persisted ids would only be stale.
    private val backgroundDeactivatedAccounts: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // Account ids explicitly deactivated via setAccountActive(id, false), set synchronously
    // so it stays authoritative regardless of executor ordering or stale isActive reads.
    private val explicitlyDeactivatedAccounts: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // Background deactivations enqueued but not yet completed, incremented before enqueue so
    // the restore fast path never skips while a deactivation is in flight.
    private val pendingBackgroundDeactivations = AtomicInteger(0)

    /**
     * Deactivates proxy-enabled accounts for background battery optimization.
     * Only accounts currently active are deactivated and recorded for restoration:
     * the proxy/FCM handles wakeup while they are offline. Accounts deliberately set
     * inactive (or disabled) by the user are not touched, and will not be reactivated
     * by restoreProxyAccountsAfterBackground().
     */
    fun deactivateProxyAccountsForBackground() {
        pendingBackgroundDeactivations.incrementAndGet()
        mExecutor.execute {
            try {
                Log.i(TAG, "deactivateProxyAccountsForBackground() running…")
                for (a in mAccountList) {
                    if (a.isDhtProxyEnabled && a.isEnabled && a.isActive
                        && a.accountId !in explicitlyDeactivatedAccounts
                    ) {
                        // shutdownConnections=true closes P2P connections with a proper TLS
                        // termination while the process still runs, so peers stop retrying
                        // before an OEM freezer resets the sockets. Record only after the
                        // call so a throw leaves no stale restore intent.
                        JamiService.setAccountActive(a.accountId, false, true)
                        backgroundDeactivatedAccounts.add(a.accountId)
                        backgroundSleepAt[a.accountId] = System.currentTimeMillis()
                        net.jami.utils.PresenceTrace.note("acct ${a.accountId.take(6)}  put to sleep (background) — its connections and presence listeners close")
                    }
                }
            } finally {
                pendingBackgroundDeactivations.decrementAndGet()
            }
        }
    }

    /**
     * Restores the accounts deactivated by deactivateProxyAccountsForBackground(),
     * on push receipt or foreground return. Only that recorded set is reactivated,
     * preserving any deliberate user-set inactive state on other accounts. Ids are
     * dropped on successful restore and on terminal user configuration changes
     * (account disabled, proxy turned off, removeAccount()); they are kept only
     * while the account is temporarily absent from the list (startup/reload).
     */
    fun restoreProxyAccountsAfterBackground() {
        // Fast path: nothing to restore. Read the recorded set before the pending counter so
        // a deactivation enqueued between the two reads is still caught (counter incremented
        // before enqueue) and its ids are never left unrestored.
        if (backgroundDeactivatedAccounts.isEmpty() && pendingBackgroundDeactivations.get() == 0) return
        mExecutor.execute { restoreProxyAccountsOnExecutor() }
    }

    /** Is this account currently asleep because of the background battery optimization, rather
     *  than because anything is wrong with it? A deactivated account receives nothing by design —
     *  the push leg is what wakes it — so the connection watchdog must not read its silence as
     *  deafness, probe it, or "recover" it (which would reactivate everything it just put to
     *  sleep, on every maintenance window). See [deactivateProxyAccountsForBackground].
     *
     *  Deliberately verified against the account's ACTUAL state, not just the restore ledger:
     *  [setAccountsActive] runs on every connectivity change and reactivates proxy accounts
     *  unconditionally (`active || a.isDhtProxyEnabled`), which would otherwise leave the ledger
     *  claiming an account is asleep while it is wide awake — and the watchdog blind to a real
     *  wedge on it. Requiring both means we only ever stand down for a genuinely inactive account. */
    fun isBackgroundDeactivated(accountId: String): Boolean =
        accountId in backgroundDeactivatedAccounts &&
            mAccountList.firstOrNull { it.accountId == accountId }?.isActive == false

    /**
     * SK-SENDHOLD (2026-11-30). How long the newest outgoing message that nobody has received yet
     * still asks the accounts to stay awake: [windowMs] from the moment it was sent, 0 when every
     * conversation's last outgoing message is delivered or older than that. Read from the model at
     * the moment of the decision, so every way of sending is covered — the chat, a bubble, a share.
     */
    fun undeliveredOutgoingHoldLeftMs(windowMs: Long): Long {
        val now = System.currentTimeMillis()
        var left = 0L
        try {
            for (a in ArrayList(mAccountList)) for (c in ArrayList(a.getConversations())) {
                val e = c.lastUndeliveredOutgoing() ?: continue
                // A stamp slightly ahead of this clock still counts; one far ahead is not ours to trust.
                val l = e.timestamp + windowMs - now
                if (l > 0 && l <= windowMs + 5_000L) left = maxOf(left, minOf(l, windowMs))
            }
        } catch (e: Exception) {
            // The conversation maps are plain HashMaps written on the daemon executor; a scan
            // that collides with a write is simply repeated at the next recheck.
            Log.w(TAG, "undeliveredOutgoingHoldLeftMs", e)
        }
        return left
    }

    // When the background optimization last put each account to sleep, and last woke it.
    private val backgroundSleepAt = ConcurrentHashMap<String, Long>()
    private val backgroundWakeAt = ConcurrentHashMap<String, Long>()

    /** When the background optimization last put this account to sleep; 0 if it never did. */
    fun lastBackgroundSleepMs(accountId: String): Long = backgroundSleepAt[accountId] ?: 0L

    /** When this account was last woken from that sleep; 0 if it never slept. */
    fun lastBackgroundWakeMs(accountId: String): Long = backgroundWakeAt[accountId] ?: 0L

    /** The most recent wake of any account from that sleep; 0 if none ever slept. */
    fun lastAnyBackgroundWakeMs(): Long = backgroundWakeAt.values.maxOrNull() ?: 0L

    /** Snapshot of the accounts the background optimization currently has asleep. */
    fun backgroundDeactivatedIds(): Set<String> =
        backgroundDeactivatedAccounts.filterTo(HashSet()) { isBackgroundDeactivated(it) }

    /** True while every enabled Jami account is asleep for the background optimization — the
     *  whole-daemon quiet state, in which the watchdog's detectors must stand down entirely
     *  instead of reading a designed silence as a network-wide wedge. */
    fun allJamiAccountsBackgroundDeactivated(): Boolean {
        val jami = mAccountList.filter { it.isJami && it.isEnabled }
        return jami.isNotEmpty() && jami.all { isBackgroundDeactivated(it.accountId) }
    }

    // Runs on mExecutor only.
    private fun restoreProxyAccountsOnExecutor() {
        Log.i(TAG, "restoreProxyAccountsAfterBackground() running… (${backgroundDeactivatedAccounts.size} accounts)")
        // Snapshot and remove only processed ids, so ids recorded by a concurrent
        // deactivation are never skipped or dropped.
        val accountsToRestore = backgroundDeactivatedAccounts.toList()
        for (id in accountsToRestore) {
            // An explicit deactivation may have marked this id mid-loop: never restore it.
            if (id in explicitlyDeactivatedAccounts) {
                backgroundDeactivatedAccounts.remove(id)
                continue
            }
            val account = mAccountList.firstOrNull { it.accountId == id }
            when {
                // Temporarily absent (startup/reload): keep the id for a later attempt.
                account == null -> Unit
                account.isEnabled && account.isDhtProxyEnabled -> {
                    JamiService.setAccountActive(id, true)
                    backgroundDeactivatedAccounts.remove(id)
                    net.jami.utils.PresenceTrace.note("acct ${id.take(6)}  woken (push or foreground)")
                    backgroundWakeAt[id] = System.currentTimeMillis()
                }
                // Disabled or proxy off: a terminal user config change, drop the id.
                else -> backgroundDeactivatedAccounts.remove(id)
            }
        }
    }

    /**
     * Recover Jami accounts that have silently fallen off the DHT (stale swarms,
     * lost presence) by replaying the manual "toggle account off/on": a sendRegister
     * unregister→register cycle. The lighter setAccountActive flag used on plain
     * connectivity changes does NOT rebuild the swarm/peer connections, so we
     * re-register here instead.
     *
     * @param force when true (a network transport change), re-register every enabled
     *   Jami account — existing peer/swarm connections are presumed dead even if the
     *   account still reports REGISTERED. When false (the periodic watchdog) only
     *   accounts that are genuinely STUCK are re-registered: an in-progress TRYING
     *   attempt and a healthy REGISTERED account are left alone, and unrecoverable
     *   states (ERROR_AUTH / ERROR_NEED_MIGRATION) are skipped since re-registering
     *   can't fix them.
     */
    fun reconnectStaleAccounts(force: Boolean) {
        mExecutor.execute {
            for (a in mAccountList) {
                if (!a.isJami || !a.isEnabled || a.isDhtProxyEnabled) continue
                val state = a.registrationState
                if (!force) {
                    val stuck = when (state) {
                        AccountConfig.RegistrationState.UNREGISTERED,
                        AccountConfig.RegistrationState.ERROR_GENERIC,
                        AccountConfig.RegistrationState.ERROR_NETWORK,
                        AccountConfig.RegistrationState.ERROR_HOST,
                        AccountConfig.RegistrationState.ERROR_SERVICE_UNAVAILABLE -> true
                        else -> false  // REGISTERED / TRYING / INITIALIZING / ERROR_AUTH / ERROR_NEED_MIGRATION
                    }
                    if (!stuck) continue
                }
                val id = a.accountId
                Log.w(TAG, "reconnectStaleAccounts: re-registering $id (state=$state, force=$force)")
                reregisterMarker?.invoke(id, true)   // sendRegister(false) persists the disable — mark first
                JamiService.sendRegister(id, false)
                scheduler.scheduleDirect({
                    // Re-registering replays the swarm history; mute the stale "new message"
                    // notifications that replay would otherwise raise on already-read conversations.
                    NotificationService.suppressNewMessageNotificationsUntil =
                        System.currentTimeMillis() + 15_000L
                    JamiService.sendRegister(id, true)
                    reregisterMarker?.invoke(id, false)
                }, 1500, TimeUnit.MILLISECONDS)
            }
        }
    }

    /**
     * User-initiated "Reconnect now" (the connection-status dialog / status-dot long-press):
     * idempotently bring **every** Jami account fully online from whatever state it is in —
     * including an account left Offline/disabled (ACCOUNT_ENABLE == false) or merely inactive
     * after an airplane-mode cycle.
     *
     * Unlike [reconnectStaleAccounts] (the automatic watchdog / transport-change path, which
     * deliberately skips disabled accounts so it never re-enables one the user turned off), this
     * is an explicit recovery tap: a disabled account is re-enabled first, then registered. That
     * is the only thing that recovers the "zero sockets / Offline and won't re-register" state —
     * the connectivity nudge alone is a no-op on an account that isn't active.
     */
    fun forceReconnectAllAccounts() {
        mExecutor.execute {
            for (a in mAccountList) {
                if (!a.isJami) continue
                reconnectOne(a)
            }
        }
    }

    /**
     * "Sync now" (the top-bar sync icon). Proven manual fix (白い熊): under DHT-proxy mode a
     * same-device receiver's connection stalls, so swarm commits strand; dropping every account to
     * the full-DHT path (Use DHT proxy OFF) completes the connection and flushes the stranded
     * commits, then restoring proxy returns to low-power mode.
     *
     * CRITICAL: toggling all accounts' proxy at once / too fast (1 s) crashed the daemon (native
     * SIGSEGV in libjami-core-jni). So we mirror the SAFE manual sequence — toggle ONE account at a
     * time, spaced by SYNC_STAGGER_MS, all OFF, then after a SYNC_SETTLE_MS window (full-DHT delivers
     * the stranded messages here) toggle them back ON, again one at a time.
     */
    fun syncAllAccounts() = recoverFromWedge(SYNC_SETTLE_MS)

    /**
     * The proxy-wedge recovery, used by both the manual Sync button and the online-recovery watchdog:
     * drop every proxy account to the full DHT (Use DHT proxy OFF), let it settle for [settleMs] (the
     * full DHT establishes connections and flushes the stranded swarm commits — in AND out), then
     * restore proxy. Staggered/spaced (never all-at-once — that SIGSEGV'd the daemon). [onDone] runs
     * after the last account is re-enabled, so a caller can confirm/log recovery.
     */
    fun recoverFromWedge(settleMs: Long = SYNC_SETTLE_MS, onDone: (() -> Unit)? = null) {
        mExecutor.execute {
            restoreProxyAccountsOnExecutor()
            val ids = mAccountList.filter { it.isJami && it.isDhtProxyEnabled }.map { it.accountId }
            if (ids.isEmpty()) { onDone?.invoke(); return@execute }
            ids.forEachIndexed { i, id ->
                scheduler.scheduleDirect({ setAccountProxy(id, false) }, i * SYNC_STAGGER_MS, TimeUnit.MILLISECONDS)
            }
            val onStart = ids.size * SYNC_STAGGER_MS + settleMs
            ids.forEachIndexed { i, id ->
                scheduler.scheduleDirect({ setAccountProxy(id, true) }, onStart + i * SYNC_STAGGER_MS, TimeUnit.MILLISECONDS)
            }
            onDone?.let { cb -> scheduler.scheduleDirect({ cb() }, onStart + ids.size * SYNC_STAGGER_MS + 500, TimeUnit.MILLISECONDS) }
        }
    }

    /** What an account's DHT proxy client has received, straight from the daemon (SK-PROXYRX). */
    data class ProxyRxStats(
        val accountId: String,
        val proxy: String,
        /** ms since the last inbound on the proxy connection (listen body or push); null = none yet. */
        val lastRxAgeMs: Long?,
        val listeners: Int,
        val pushRx: Long,
    )

    /**
     * The proxy figures of one account, or null when the daemon has no proxy client for it (full
     * DHT, account not started, daemon not loaded). Null is "don't know", never "dead".
     *
     * A plain daemon call on purpose (2026-11-27). The watchdog used to lift these figures out of a
     * diagnostic log line, so with that diagnostic switched off — the default — it could no longer
     * acquit a quiet account and painted it deaf. A diagnostics switch must never decide a verdict.
     */
    fun proxyRxStats(accountId: String): ProxyRxStats? = try {
        val m = JamiService.getProxyRxStats(accountId)
        if (m == null || m.isEmpty()) null
        else ProxyRxStats(
            accountId = accountId,
            proxy = m["proxy"] ?: "",
            lastRxAgeMs = m["lastRxAgeMs"]?.toLongOrNull()?.takeIf { it >= 0 },
            listeners = m["listeners"]?.toIntOrNull() ?: 0,
            pushRx = m["pushRx"]?.toLongOrNull() ?: 0L,
        )
    } catch (e: Throwable) {
        null
    }

    /** When each contact was last dialled silently — see [dialPeer]. */
    private val peerDialledAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * Asks every device of a contact for a channel, without sending anything (daemon patch
     * SK-DIALPEER). Called when a conversation is on screen whose contact is announced on the DHT
     * but has no channel to us (blue dot): the dot then shows within seconds whether the contact's
     * devices answer. A sleeping phone is woken by it, so at most once a minute per contact.
     */
    fun dialPeer(accountId: String, peerUri: String, force: Boolean = false) {
        if (peerUri.isEmpty()) return
        val key = "$accountId:$peerUri"
        val now = System.currentTimeMillis()
        val last = peerDialledAt[key]
        // [force]: the watchdog's paced retry and its dial after a network change keep their own
        // pace; the interval is for the on-screen dial, which fires on every blue dot.
        if (!force && last != null && now - last < PEER_DIAL_MIN_INTERVAL_MS) return
        peerDialledAt[key] = now
        mExecutor.execute {
            try {
                JamiService.dialPeer(accountId, peerUri)
            } catch (e: Throwable) {
                Log.w(TAG, "dialPeer failed", e)
            }
        }
    }

    /**
     * Moves an account to another DHT proxy and registers it again (daemon patch SK-PROXYSWITCH).
     *
     * The daemon draws one proxy at random, keeps it for two weeks and returns to it at every
     * re-registration; when that proxy refuses the network the phone is on, the account stays
     * offline (2026-12-05: two of four accounts, on one proxy that reset every connection from a
     * hotel's address). [proxy] is `host:port`; empty makes the daemon draw again from its list.
     * Never touches an account that is switched off. [onDone] gets the proxy the account had.
     */
    fun switchProxyServer(accountId: String, proxy: String, onDone: ((String) -> Unit)? = null) {
        mExecutor.execute {
            val acc = mAccountList.firstOrNull { it.accountId == accountId && it.isJami }
            if (acc == null || !acc.isEnabled) { onDone?.invoke(""); return@execute }
            val previous = try {
                JamiService.switchProxyServer(accountId, proxy) ?: ""
            } catch (e: Throwable) {
                Log.w(TAG, "switchProxyServer failed", e)
                onDone?.invoke(""); return@execute
            }
            reconnectOne(acc)
            onDone?.invoke(previous)
        }
    }

    /**
     * Renew this account's presence announcement on the DHT now (daemon patch SK-REANNOUNCE).
     *
     * The daemon announces a device once and leaves the refreshing to the DHT's own timer, which
     * re-sends it ten seconds before the storing nodes drop it. A phone on the full DHT that sleeps
     * misses that moment, and its contacts then see it offline although it is registered. The
     * keep-alive timer of a full-DHT phone on battery calls this (cx.ring.utils.FullDhtKeepAlive).
     */
    fun reannouncePresence(accountId: String) {
        mExecutor.execute {
            try {
                JamiService.reannouncePresence(accountId)
            } catch (e: Throwable) {
                Log.w(TAG, "reannouncePresence failed", e)
            }
        }
    }

    /** The enabled Jami accounts that run the full DHT (no proxy) — a snapshot, for the keep-alive. */
    fun fullDhtAccountIds(): List<String> =
        mAccountList.filter { it.isJami && it.isEnabled && !it.isDhtProxyEnabled }.map { it.accountId }

    /** Synchronous snapshot for the watchdog heuristic: (any peer Connected, any connection attempt). */
    fun accountConnectionSnapshot(accountId: String): Pair<Boolean, Boolean> {
        val conns = JamiService.getConnectionList(accountId, "")
        var connected = false
        var attempts = false
        for (c in conns) {
            val status = ConnectionStatus.fromInt(c["status"]?.toInt() ?: 4)
            if (status == ConnectionStatus.Connected) connected = true else attempts = true
        }
        return Pair(connected, attempts)
    }

    /** Current account list snapshot (for the online-recovery watchdog's per-account heuristic). */
    fun getAccounts(): List<Account> = mAccountList

    // ---- All-accounts connection poll: DECLARED HERE ON PURPOSE ------------------------------
    //
    // These two MUST stay above connectionStatusMap, immediately below, because that property's own
    // initializer calls monitorAllConnections(true) — and Kotlin runs property initializers in
    // DECLARATION order. Declared after it (where they naturally belonged, next to
    // monitorAllConnections ~1350 lines down) the field is still null when connectionStatusMap runs,
    // and AccountService's constructor throws inside Dagger: the whole application fails to create
    // and the app crashes on every launch. That happened twice — +157 with an eager initializer
    // (NPE calling switchMap on null) and +158 with `by lazy` (NPE on Lazy.getValue(), because the
    // DELEGATE field is itself initialized in declaration order). `by lazy` is kept as a second
    // belt, but position is what actually fixes it.
    //
    // Why the poll changed at all: it was a COLD Observable.interval at 2 s, so each of its five
    // subscribers span up its own timer, and one is the background dead-link alarm — four accounts
    // walked over JNI every two seconds with nothing on screen. Profiled idle: 58% of samples under
    // ArtMethod::Invoke, 31% under ObservableInterval$IntervalObserver, plus the malloc/ICU/GC churn
    // of rebuilding a Map<String,String> per connection each round. Now one shared stream
    // (replay(1).refCount() — the timer stops when the last subscriber leaves, and a new subscriber
    // paints from the cached value instead of waiting for the next tick) at a cadence that follows
    // whether anything is actually being looked at.
    private val connectionPollPeriodMs: BehaviorSubject<Long> by lazy {
        BehaviorSubject.createDefault(MONITOR_POLL_SLOW_MS)
    }

    // Every current caller asks for includeFailing = true, so that is the variant worth sharing;
    // a false caller falls back to its own stream rather than silently getting the wrong data.
    private val allConnectionsShared: Observable<List<AccountConnections>> by lazy {
        connectionPollPeriodMs.distinctUntilChanged()
            .switchMap { period -> Observable.interval(0, period, TimeUnit.MILLISECONDS, scheduler) }
            .map { allConnectionsSnapshot(true) }
            .replay(1)
            .refCount()
    }

    /** Shared peer → live-connection-status map for the presence dot's "best status" union (one poll,
     *  replay + refCount, so it costs nothing when nothing observes it — i.e. chat list not foreground).
     *  CONNECTED if any connection to the peer is Connected, AVAILABLE if any is attempting; peers absent
     *  = no live connection. Unioned with each member's DHT presence in ConversationFacade so own /
     *  same-daemon accounts (a live link, but no broadcast presence) still read connected. */
    val connectionStatusMap: Observable<Map<String, net.jami.model.Contact.PresenceStatus>> =
        monitorAllConnections(true)
            .map<Map<String, net.jami.model.Contact.PresenceStatus>> { accounts ->
                val m = HashMap<String, net.jami.model.Contact.PresenceStatus>()
                for (acc in accounts) {
                    // My own registered accounts are reachable on this daemon even with no remote
                    // connection and no broadcast presence — so a swarm between two of my own accounts
                    // reads connected (they appear in neither the connection list nor DHT presence).
                    if (acc.registered) net.jami.model.Uri.fromString(acc.uri).rawRingId
                        .takeIf { it.isNotEmpty() }?.let { m[it] = net.jami.model.Contact.PresenceStatus.CONNECTED }
                    // Remote peers — key by RAW RING-ID so it matches a conversation member's rawRingId
                    // (the daemon's "peer" string may carry a scheme; normalise both sides).
                    for ((peer, conns) in acc.peers) {
                        val key = net.jami.model.Uri.fromString(peer).rawRingId
                        if (key.isEmpty() || m[key] == net.jami.model.Contact.PresenceStatus.CONNECTED) continue
                        m[key] = if (conns.any { it.status == ConnectionStatus.Connected })
                            net.jami.model.Contact.PresenceStatus.CONNECTED
                        else net.jami.model.Contact.PresenceStatus.AVAILABLE
                    }
                }
                m
            }
            .replay(1).refCount()

    /**
     * Tell the daemon the network changed → it re-evaluates connectivity and rebuilds every peer
     * connection (re-gathers ICE candidates, reconnects the DHT/proxy). This is the same signal the
     * daemon receives when a VPN or Wi-Fi toggles, and it recovers a stuck state that a proxy
     * re-toggle alone can't (e.g. peers that couldn't establish while a filtering VPN was up at the
     * time the connection was first attempted). Wired to the Sync icon's long-press.
     */
    fun nudgeConnectivity() {
        mExecutor.execute { JamiService.connectivityChanged() }
    }

    /** Toggle one account's DHT proxy (used by the staggered syncAllAccounts; never all-at-once). */
    private fun setAccountProxy(accountId: String, enabled: Boolean) {
        val acc = mAccountList.firstOrNull { it.accountId == accountId } ?: return
        if (acc.isDhtProxyEnabled == enabled) return
        Log.d(TAG, (if (enabled) "Sync: re-enabling" else "Sync: disabling") + " proxy for $accountId")
        acc.isDhtProxyEnabled = enabled
        val details = JamiService.getAccountDetails(accountId)
        details[ConfigKey.PROXY_ENABLED.key] = if (enabled) "true" else "false"
        JamiService.setAccountDetails(accountId, details)
    }

    /** Force-reconnect a single account (used by the per-account Reconnect in the monitor). */
    fun forceReconnectAccount(accountId: String) {
        mExecutor.execute {
            val a = mAccountList.firstOrNull { it.accountId == accountId } ?: return@execute
            if (a.isJami) reconnectOne(a)
        }
    }

    /** Re-arm DHT presence listens for one account's contacts. A re-register brings the account
     *  back but does NOT re-subscribe buddy presence, so the presence dots (and the watchdog's
     *  presence-based triage) stay dead after a recovery until this runs. */
    // ---- Bounded presence tracking (2026-07-29) ----------------------------------------------
    //
    // This used to subscribe EVERY contact of EVERY conversation, on every recovery and every
    // presence re-arm, and never release any of them. Measured that evening on +149: 68 permanent
    // proxy listeners across four accounts (18/24/17/9), flat.
    //
    // CORRECTION (2026-07-31, code audit): this comment used to continue "each listener is
    // re-subscribed by our own SK-SUBREFRESH patch every 3 minutes, so ~1360 requests an hour …
    // the ~21 MiB/h floor". That was true of the pre-2026-07-25 unconditional patch and is NOT
    // true of the shipped one: the blanket resubscribe is gated on SK_SUBREFRESH_QUIET_MS (10 min
    // of no inbound), and every listen response body — including the server's bare "{}" — stamps
    // the rx clock, so the gate is shut whenever anything at all is arriving. The real ceiling is
    // about one blanket per 12 minutes, and zero while inbound exists. Bounding the set is still
    // right (it is a standing cost, and it pins listeners the daemon would otherwise release),
    // but do not reason from that 21 MiB/h number — it was never measured, only inferred from a
    // version of the patch that no longer exists.
    //
    // Two changes:
    //  · Bound the set to what is actually watched — contacts of conversations with activity inside
    //    PRESENCE_RECENT_MS, always at least the PRESENCE_MIN_CONVERSATIONS most recent so a quiet
    //    account still tracks something, and never more than PRESENCE_MAX_PER_ACCOUNT.
    //  · Release what falls out of the set, which the old code never did.
    //
    // Repeat subscribeBuddy(…, true) on a buddy we already hold is deliberately skipped. It does
    // nothing on the wire — the daemon only starts listening on refCount 0→1 — while still
    // incrementing that refCount, so the old re-arm inflated the count without re-arming anything
    // and made a later release impossible with a single call. We now track our own count per uri
    // and release exactly as many times as we added.
    //
    // Behavioural consequence, accepted deliberately (白い熊, 2026-07-29): presence dots for
    // contacts in long-idle conversations go STALE rather than wrong while backgrounded. Anything
    // on screen is unaffected — the UI has its own refCounted subscribe path in ContactService.
    private val presenceHeld: MutableMap<String, MutableMap<String, Int>> = ConcurrentHashMap()

    private fun boundedPresenceUris(a: Account): Set<String> {
        val convs = a.getConversations()
            .filter { it.contacts.any { c -> !c.isUser } }
            .sortedByDescending { it.lastEvent?.timestamp ?: 0L }
        val cutoff = System.currentTimeMillis() - PRESENCE_RECENT_MS
        val wanted = LinkedHashSet<String>()
        for ((i, conv) in convs.withIndex()) {
            val recent = (conv.lastEvent?.timestamp ?: 0L) >= cutoff
            // Keep the N most recent regardless of age, so an account whose conversations are all
            // old is still watched rather than going completely dark.
            if (!recent && i >= PRESENCE_MIN_CONVERSATIONS) continue
            for (c in conv.contacts) {
                if (c.isUser) continue
                wanted.add(c.uri.uri)
                if (wanted.size >= PRESENCE_MAX_PER_ACCOUNT) return wanted
            }
        }
        return wanted
    }

    /** Read-only view of the presence URIs this account currently holds, for diagnostics
     *  (cx.ring.utils.PresenceMap). Not for control flow — [presenceHeld] is the authority. */
    fun presenceTrackedUris(accountId: String): Set<String> =
        presenceHeld[accountId]?.keys?.toSet() ?: emptySet()

    fun resubscribeAccountPresence(accountId: String) {
        mExecutor.execute {
            val a = mAccountList.firstOrNull { it.accountId == accountId } ?: return@execute
            if (!a.isJami) return@execute
            net.jami.utils.InboundEvidence.noteSubscribe()   // suppress the cached-presence echoes this batch triggers
            val wanted = boundedPresenceUris(a)
            val held = presenceHeld.getOrPut(accountId) { ConcurrentHashMap() }
            for (uri in wanted) {
                if (held.containsKey(uri)) continue          // already listening; a repeat is a no-op + a refCount leak
                JamiService.subscribeBuddy(accountId, uri, true)
                held[uri] = 1
            }
            // Release what we hold and no longer want, exactly as many times as we added it.
            val stale = held.keys.filter { it !in wanted }
            for (uri in stale) {
                repeat(held.remove(uri) ?: 0) { JamiService.subscribeBuddy(accountId, uri, false) }
            }
            if (stale.isNotEmpty())
                Log.d(TAG, "presence: account ${accountId.take(6)} tracking ${held.size} (released ${stale.size})")
        }
    }

    /** Per-account wedge recovery: drop THIS account to the full DHT (proxy off), let it settle,
     *  then restore proxy — the single-account form of recoverFromWedge. One account at a time is
     *  the safe unit (toggling ALL proxies at once SIGSEGV'd the daemon). onDone runs after restore. */
    fun recoverAccountFromWedge(accountId: String, settleMs: Long = SYNC_SETTLE_MS, onDone: (() -> Unit)? = null) {
        mExecutor.execute {
            // Restore first, exactly as recoverFromWedge does. A background-deactivated account
            // would otherwise be dropped from the restore ledger as a "terminal config change" by
            // the setAccountProxy below and never woken. This was missing here while its
            // all-accounts sibling had it; harmless only while background deactivation was off,
            // which stopped being true when it was re-enabled on 2026-07-31.
            restoreProxyAccountsOnExecutor()
            val acc = mAccountList.firstOrNull { it.accountId == accountId && it.isJami } ?: run { onDone?.invoke(); return@execute }
            if (!acc.isDhtProxyEnabled) { reconnectOne(acc); onDone?.invoke(); return@execute }
            setAccountProxy(accountId, false)
            scheduler.scheduleDirect({ setAccountProxy(accountId, true); onDone?.let { cb -> scheduler.scheduleDirect(cb, 500, TimeUnit.MILLISECONDS) } },
                settleMs, TimeUnit.MILLISECONDS)
        }
    }

    /** Open / wake a P2P channel to a single contact (NOT account-wide): refresh presence and send a
     *  small probe message — only real content forces the daemon to establish a swarm channel to that
     *  contact's device, so a stuck link starts a fresh ICE attempt that shows up in the connection
     *  monitor (a typing nudge alone does not). The probe is visible in the conversation. */
    fun openConnectionTo(accountId: String, conversation: Conversation) {
        // contacts.filter, NOT conversation.contact — the latter throws check(size<=2) for group swarms.
        conversation.contacts.filter { !it.isUser }.forEach { refreshBuddyPresence(accountId, it.uri.uri) }
        val probe = "Connection refresh:\n⌁ " + java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        sendConversationMessage(accountId, conversation.uri, probe, null)
    }

    private fun reconnectOne(a: Account) {
        val id = a.accountId
        // Ensure the volatile active flag is set (an airplane on/off cycle can leave it false).
        JamiService.setAccountActive(id, true)
        if (!a.isEnabled) {
            // Offline/disabled: re-enable (sendRegister persists ACCOUNT_ENABLE) and register.
            Log.w(TAG, "forceReconnect: re-enabling Offline account $id")
            a.isEnabled = true
            NotificationService.suppressNewMessageNotificationsUntil =
                System.currentTimeMillis() + 15_000L
            JamiService.sendRegister(id, true)
        } else {
            // Enabled but possibly stuck: unregister -> re-register nudge.
            Log.w(TAG, "forceReconnect: re-registering $id (state=${a.registrationState})")
            reregisterMarker?.invoke(id, true)   // sendRegister(false) persists the disable — mark first
            JamiService.sendRegister(id, false)
            scheduler.scheduleDirect({
                NotificationService.suppressNewMessageNotificationsUntil =
                    System.currentTimeMillis() + 15_000L
                JamiService.sendRegister(id, true)
                reregisterMarker?.invoke(id, false)
            }, 1500, TimeUnit.MILLISECONDS)
        }
    }

    /**
     * Unregister several accounts TOGETHER, hold them down, then register them again — the
     * equivalent of switching each account off in Settings and back on (both call sendRegister).
     *
     * This exists because that manual toggle demonstrably fixes a state that every automatic
     * recovery we have could not (白い熊, 2026-09-15). Over three days, sibling accounts on one
     * phone refused each other's device certificates — "[TLS-SOCKET] Refusing peer certificate",
     * nothing delivered between his own four accounts, external contacts unaffected. The watchdog
     * detected it correctly and ran forceReconnectAccount, several verified-wedge recoveries and
     * two hard resets against it; none worked. Toggling all four accounts off and on by hand
     * cleared it immediately.
     *
     * Two things differ from [reconnectOne]'s nudge, and one of them is the reason:
     *  · ALL implicated accounts are down at the same time, so no half of a sibling pair can keep
     *    stale state alive while the other restarts. reconnectOne only ever touches one account.
     *  · The down period is [offMs] (default 8 s) instead of 1.5 s.
     * Which of the two matters is not yet known — measure before trimming either.
     *
     * Accounts that are DISABLED are skipped and never re-enabled: an account 白い熊 switched off
     * himself must stay off, which is the standing complaint against fullRecover. The crash-safe
     * re-register ledger is marked exactly as in [reconnectOne], since sendRegister(false)
     * persists ACCOUNT_ENABLE and a process death inside the window would otherwise leave the
     * accounts disabled on disk.
     */
    fun toggleAccountsRegistration(
        accountIds: Collection<String>,
        offMs: Long = 8_000L,
        onDone: (() -> Unit)? = null,
    ) {
        mExecutor.execute {
            val ids = accountIds.filter { id ->
                mAccountList.firstOrNull { it.accountId == id }?.let { it.isJami && it.isEnabled } == true
            }
            if (ids.isEmpty()) { onDone?.invoke(); return@execute }
            Log.w(TAG, "toggleAccountsRegistration: ${ids.size} account(s) down for ${offMs}ms")
            for (id in ids) {
                reregisterMarker?.invoke(id, true)   // mark BEFORE: sendRegister(false) persists
                JamiService.sendRegister(id, false)
            }
            scheduler.scheduleDirect({
                NotificationService.suppressNewMessageNotificationsUntil =
                    System.currentTimeMillis() + 15_000L
                for (id in ids) {
                    JamiService.sendRegister(id, true)
                    reregisterMarker?.invoke(id, false)
                }
                Log.w(TAG, "toggleAccountsRegistration: ${ids.size} account(s) back up")
                onDone?.let { cb -> scheduler.scheduleDirect(cb, 1500, TimeUnit.MILLISECONDS) }
            }, offMs, TimeUnit.MILLISECONDS)
        }
    }

    /**
     * Sets the video activation state of all the accounts in the local cache
     */
    fun setAccountsVideoEnabled(isEnabled: Boolean) {
        for (account in mAccountList) {
            account.setDetail(ConfigKey.VIDEO_ENABLED, isEnabled)
        }
    }

    /**
     * @return the default template (account details) for a type of account
     */
    fun getAccountTemplate(accountType: String): Single<HashMap<String, String>> {
        Log.i(TAG, "getAccountTemplate() $accountType")
        return Single.fromCallable {
            JamiService.getAccountTemplate(accountType).toNative()
        }.map { accountDetails ->
            customNameServer?.let { // Use custom name server (only for testing)
                if (it.isNotEmpty()) accountDetails[ConfigKey.RINGNS_HOST.key] = it
            }
            accountDetails
        }.subscribeOn(scheduler)
    }

    /**
     * Removes the account in the Daemon as well as local history
     */
    fun removeAccount(accountId: String) {
        Log.i(TAG, "removeAccount() $accountId")
        pendingTransferDestinations.keys.removeIf { it.first == accountId }
        mExecutor.execute {
            // Terminal case: drop any background-restore intent and explicit marker.
            backgroundDeactivatedAccounts.remove(accountId)
            explicitlyDeactivatedAccounts.remove(accountId)
            JamiService.removeAccount(accountId)
        }
        mHistoryService.clearHistory(accountId).subscribe()
    }

    fun updateProfile(accountId: String, displayName: String, avatarBase64: String, fileType: String) {
        JamiService.updateProfile(accountId, displayName, avatarBase64, fileType, "", if (avatarBase64.isEmpty()) 2 else 1)
    }
    fun updateProfile(accountId: String, displayName: String, avatarPath: File, fileType: String) {
        JamiService.updateProfile(accountId, displayName, avatarPath.absolutePath, fileType, "", 0)
    }
    fun updateProfile(accountId: String, displayName: String) {
        JamiService.updateProfile(accountId, displayName, "", "", "", 0)
    }

    internal fun loadAccountDevices(accountId: String): Map<String, AccountDevice> =
        JamiService.getDeviceList(accountId).associate { details ->
            val device = AccountDevice.fromMap(details.toNativeFromUtf8())
            device.id to device
        }

    /**
     * @return the list of the account's devices from the Daemon
     */
    fun getKnownRingDevices(accountId: String): Map<String, String> {
        Log.i(TAG, "getKnownRingDevices() $accountId")
        return try {
             mExecutor.submit<HashMap<String, String>> {
                JamiService.getKnownRingDevices(accountId).toNative()
            }.get()
        } catch (e: Exception) {
            Log.e(TAG, "Error running getKnownRingDevices()", e)
            return HashMap()
        }
    }

    /**
     * @param accountId id of the account used with the device
     * @param deviceId  id of the device to revoke
     * @param password  password of the account
     */
    fun revokeDevice(accountId: String, deviceId: String, scheme: String, password: String): Single<Int> =
        mDeviceRevocationSubject
            .filter { r: DeviceRevocationResult -> r.accountId == accountId && r.deviceId == deviceId }
            .firstOrError()
            .map { r: DeviceRevocationResult -> r.code }
            .doOnSubscribe { mExecutor.execute {
                JamiService.revokeDevice(accountId, deviceId, scheme, password)
            }}
            .subscribeOn(Schedulers.io())

    /**
     * @param accountId id of the account used with the device
     * @param newName   new device name
     */
    fun renameDevice(accountId: String, newName: String) {
        val account = getAccount(accountId)
        mExecutor.execute {
            Log.i(TAG, "renameDevice() thread running… $newName")
            val details = JamiService.getAccountDetails(accountId)
            details[ConfigKey.ACCOUNT_DEVICE_NAME.key] = newName
            JamiService.setAccountDetails(accountId, details)
            account?.setDetail(ConfigKey.ACCOUNT_DEVICE_NAME, newName)
            account?.devices = loadAccountDevices(accountId)
        }
    }

    fun exportToFile(accountId: String, absolutePath: String, scheme: String, password: String): Completable =
        Completable.fromAction {
            Log.w(TAG, "exportToFile() $accountId $absolutePath $scheme")
            require(JamiService.exportToFile(accountId, absolutePath, scheme, password)) { "Unable to export archive" }
        }.subscribeOn(scheduler)

    /**
     * @param accountId   id of the account
     * @param oldPassword old account password
     */
    fun setAccountPassword(accountId: String, oldPassword: String, newPassword: String): Completable =
        Completable.fromAction {
            require(JamiService.changeAccountPassword(accountId, oldPassword, newPassword)) { "Unable to change password" }
        }.subscribeOn(scheduler)

    fun getAccountPasswordKey(accountId: String, password: String): Single<ByteArray> =
        Single.fromCallable { JamiService.getPasswordKey(accountId, password).bytes }
            .subscribeOn(Schedulers.computation())

    /**
     * Sets the active codecs list of the account in the Daemon
     */
    fun setActiveCodecList(accountId: String, codecs: List<Long>) {
        mExecutor.execute {
            val list = UintVect()
            list.reserve(codecs.size)
            list.addAll(codecs)
            JamiService.setActiveCodecList(accountId, list)
            observableAccounts.onNext(getAccount(accountId) ?: return@execute)
        }
    }

    /**
     * @return The account's codecs list from the Daemon
     */
    fun getCodecList(accountId: String): Single<List<Codec>> = Single.fromCallable {
        val activePayloads = JamiService.getActiveCodecList(accountId)
        JamiService.getCodecList()
            .map { Codec(it, JamiService.getCodecDetails(accountId, it), activePayloads.contains(it)) }
    }

    fun validateCertificatePath(
        accountID: String,
        certificatePath: String,
        privateKeyPath: String,
        privateKeyPass: String
    ): Map<String, String>? {
        try {
            return mExecutor.submit<HashMap<String, String>> {
                Log.i(TAG, "validateCertificatePath() running…")
                JamiService.validateCertificatePath(accountID, certificatePath, privateKeyPath, privateKeyPass, "").toNative()
            }.get()
        } catch (e: Exception) {
            Log.e(TAG, "Error running validateCertificatePath()", e)
        }
        return null
    }

    fun validateCertificate(accountId: String, certificate: String): Map<String, String>? {
        try {
            return mExecutor.submit<HashMap<String, String>> {
                Log.i(TAG, "validateCertificate() running…")
                JamiService.validateCertificate(accountId, certificate).toNative()
            }.get()
        } catch (e: Exception) {
            Log.e(TAG, "Error running validateCertificate()", e)
        }
        return null
    }

    fun getCertificateDetailsPath(accountId: String, certificatePath: String): Map<String, String>? {
        try {
            return mExecutor.submit<HashMap<String, String>> {
                Log.i(TAG, "getCertificateDetailsPath() running…")
                JamiService.getCertificateDetails(accountId, certificatePath).toNative()
            }.get()
        } catch (e: Exception) {
            Log.e(TAG, "Error running getCertificateDetailsPath()", e)
        }
        return null
    }

    fun getCertificateDetails(accountId: String, certificateRaw: String): Map<String, String>? {
        try {
            return mExecutor.submit<HashMap<String, String>> {
                Log.i(TAG, "getCertificateDetails() running…")
                JamiService.getCertificateDetails(accountId, certificateRaw).toNative()
            }.get()
        } catch (e: Exception) {
            Log.e(TAG, "Error running getCertificateDetails()", e)
        }
        return null
    }

    /**
     * @return the supported TLS methods from the Daemon
     */
    val tlsSupportedMethods: List<String>
        get() {
            Log.i(TAG, "getTlsSupportedMethods()")
            return SwigNativeConverter.toJava(JamiService.getSupportedTlsMethod())
        }

    /**
     * @return the account's credentials from the Daemon
     */
    fun getCredentials(accountId: String): List<Map<String, String>>? {
        try {
            return mExecutor.submit<ArrayList<Map<String, String>>> {
                Log.i(TAG, "getCredentials() running…")
                JamiService.getCredentials(accountId).toNative()
            }.get()
        } catch (e: Exception) {
            Log.e(TAG, "Error running getCredentials()", e)
        }
        return null
    }

    /**
     * Sets the account's credentials in the Daemon
     */
    fun setCredentials(accountId: String, credentials: List<Map<String, String>>) {
        Log.i(TAG, "setCredentials() $accountId")
        mExecutor.execute { JamiService.setCredentials(accountId, SwigNativeConverter.toSwig(credentials)) }
    }

    /**
     * Sets the registration state to true for all the accounts in the Daemon
     */
    fun registerAllAccounts() {
        Log.i(TAG, "registerAllAccounts()")
        mExecutor.execute { registerAllAccounts() }
    }

    /**
     * Registers a new name on the blockchain for the account
     */
    fun registerName(account: Account, name: String, scheme: String, password: String) {
        if (account.registeringUsername) {
            Log.w(TAG, "Already attempting to register username")
            return
        }
        account.registeringUsername = true
        registerName(account.accountId, name, scheme, password)
    }

    /**
     * Register a new name on the blockchain for the account Id
     */
    fun registerName(account: String, name: String, scheme: String, password: String) {
        Log.i(TAG, "registerName()")
        mExecutor.execute { JamiService.registerName(account, name, scheme, password) }
    }
    /* contact requests */
    /**
     * @return all trust requests from the daemon for the account Id
     */
    fun getTrustRequests(accountId: String): List<Map<String, String>>? {
        try {
            return mExecutor.submit<ArrayList<Map<String, String>>> {
                JamiService.getTrustRequests(accountId).toNative()
            }.get()
        } catch (e: Exception) {
            Log.e(TAG, "Error running getTrustRequests()", e)
        }
        return null
    }

    /**
     * Accepts a pending trust request
     */
    fun acceptTrustRequest(accountId: String, from: Uri) {
        Log.i(TAG, "acceptRequest() $accountId $from")
        mExecutor.execute {
            if (from.isSwarm)
                JamiService.acceptConversationRequest(accountId, from.rawRingId)
            else {
                JamiService.acceptTrustRequest(accountId, from.rawRingId)
                /*getAccount(accountId)?.let { account -> account.getRequest(from)?.vCard?.let{ vcard ->
                    VCardUtils.savePeerProfileToDisk(vcard, accountId, from.rawRingId + ".vcf", mDeviceRuntimeService.provideFilesDir())
                }}*/
            }
        }
    }

    /**
     * Refuses and blocks a pending trust request
     */
    fun discardTrustRequest(accountId: String, contactUri: Uri): Boolean =
        if (contactUri.isSwarm)  {
            JamiService.declineConversationRequest(accountId, contactUri.rawRingId)
            true
        } else {
            val account = getAccount(accountId)
            var removed = false
            if (account != null) {
                removed = account.removeRequest(contactUri) != null
                mHistoryService.clearHistory(contactUri.rawRingId, accountId, true).subscribe()
            }
            mExecutor.execute { JamiService.discardTrustRequest(accountId, contactUri.rawRingId) }
            removed
        }

    /**
     * Sends a new trust request
     */
    fun sendTrustRequest(conversation: Conversation, to: Uri, message: Blob = Blob()) {
        Log.i(TAG, "sendTrustRequest() " + conversation.accountId + " " + to)
        mExecutor.execute { JamiService.sendTrustRequest(conversation.accountId, to.rawRingId, message) }
    }

    /**
     * Add a new contact for the account Id on the Daemon
     */
    fun addContact(accountId: String, uri: String) {
        Log.i(TAG, "addContact() $accountId $uri")
        mExecutor.execute { JamiService.addContact(accountId, uri) }
    }

    /**
     * Remove an existing contact for the account Id on the Daemon
     */
    fun removeContact(accountId: String, uri: String, block: Boolean) {
        Log.i(TAG, "removeContact() $accountId $uri block:$block")
        mExecutor.execute { JamiService.removeContact(accountId, uri, block) }
    }

    fun findRegistrationByName(account: String, nameserver: String, name: String): Single<RegisteredName> =
        if (name.isEmpty())
            Single.just(RegisteredName(account, name, name))
        else findRegistration(account, name) {
            JamiService.lookupName(account, nameserver, name)
        }

    private fun findRegistration(account: String, query: String, lookup: () -> Boolean): Single<RegisteredName> =
        Single.create<RegisteredName> { emitter ->
            val result = registeredNames
                .filter { it.accountId == account && it.query == query }
                .firstOrError()
                .subscribe(emitter::onSuccess) { emitter.tryOnError(it) }
            emitter.setDisposable(result)
            if (!emitter.isDisposed && !lookup()) {
                emitter.onSuccess(failedLookup(account, query))
            }
        }.subscribeOn(scheduler)

    private fun failedLookup(account: String, query: String): RegisteredName {
        Log.w(TAG, "Unable to start name lookup for account $account")
        return RegisteredName(account, query, "", state = LookupState.NetworkError)
    }

    fun findRegistrationByAddress(account: String, nameserver: String, address: String): Single<RegisteredName> =
        if (address.isEmpty())
            Single.error(IllegalArgumentException())
        else findRegistration(account, address) {
            JamiService.lookupAddress(account, nameserver, address)
        }

    fun searchUser(account: String, query: String): Single<UserSearchResult> {
        if (query.isEmpty()) {
            return Single.just(UserSearchResult(account, query))
        }
        val encodedUrl: String = try {
            URLEncoder.encode(query, "UTF-8")
        } catch (e: UnsupportedEncodingException) {
            return Single.error(e)
        }
        return searchResults
            .filter { r: UserSearchResult -> account == r.accountId && encodedUrl == r.query }
            .firstOrError()
            .doOnSubscribe {
                mExecutor.execute { JamiService.searchUser(account, encodedUrl) }
            }
            .subscribeOn(scheduler)
    }

    /**
     * Reverse looks up the address in the blockchain to find the name
     */
    fun lookupAddress(account: String, nameserver: String, address: String) {
        //Log.w(TAG, "lookupAddress $address")
        mExecutor.execute {
            if (!JamiService.lookupAddress(account, nameserver, address))
                registeredNameSubject.onNext(failedLookup(account, address))
        }
    }

    fun getConversationByUri(account: Account, conversationUri: Uri): Single<Conversation> =
        if (conversationUri.isHexId || account.isSip) {
            val conversation = account.getByUri(conversationUri)
            if (conversation != null) {
                Single.just(conversation)
            } else {
                Single.error(IllegalArgumentException())
            }
        } else if (conversationUri.isJami) {
            findRegistrationByName(account.accountId, "", conversationUri.uri)
                .map { result ->
                    if (result.state != LookupState.Success) {
                        throw IllegalArgumentException()
                    }
                    account.getByKey(Uri(Uri.DEFAULT_CONTACT_SCHEME, result.address!!))
                }
        } else Single.error(IllegalArgumentException())

    fun getConversationSearchResults(account: Account, query: String): Single<SearchResult> {
        val uri = Uri.fromString(query)
        return if (uri.isEmpty) {
            Single.just(SearchResult.EMPTY_RESULT)
        } else if (account.isSip || uri.isHexId) {
            Single.just(SearchResult(query, listOf(account.getByUri(uri)!!)))
        } else if (account.canSearch() && !query.contains("@")) {
            searchUser(account.accountId, query)
                .map { results -> SearchResult(query, results.results.map { contact -> account.getByUri(contact.conversationUri.blockingFirst())!! }) }
        } else {
            findRegistrationByName(account.accountId, "", query)
                .map { result: RegisteredName ->
                    if (result.state == LookupState.Success)
                        SearchResult(query, listOf(account.getByKey(Uri(Uri.DEFAULT_CONTACT_SCHEME, result.address!!)).apply {
                            contact?.let { c -> synchronized(c) {
                                if (c.username == null)
                                    c.username = Single.just(result.name)
                            }}
                        }))
                    else
                        SearchResult.EMPTY_RESULT
                }
        }
    }

    fun pushNotificationReceived(from: String, data: Map<String, String>) {
        // Log.i(TAG, "pushNotificationReceived() $data");
        mExecutor.execute { JamiService.pushNotificationReceived(from, StringMap.toSwig(data)) }
    }

    fun setPushNotificationToken(pushNotificationToken: String) {
        Log.i(TAG, "setPushNotificationToken()")
        mExecutor.execute { JamiService.setPushNotificationToken(pushNotificationToken) }
    }
    fun setPushNotificationConfig(token: String = "", topic: String = "", platform: String = "") {
        Log.i(TAG, "setPushNotificationConfig() $token $topic $platform")
        mExecutor.execute { JamiService.setPushNotificationConfig(StringMap().apply {
            put("token", token)
            put("topic", topic)
            put("platform", platform)
        }) }
    }

    fun volumeChanged(device: String, value: Int) {
        Log.w(TAG, "volumeChanged $device $value")
    }

    fun accountsChanged() {
        // Accounts have changed in Daemon, we have to update our local cache
        refreshAccountsCacheFromDaemon()
    }

    fun stunStatusFailure(accountId: String) {
        Log.d(TAG, "stun status failure: $accountId")
    }

    fun registrationStateChanged(accountId: String, newState: String, code: Int, detailString: String?) {
        Log.d(TAG, "registrationStateChanged: $accountId, $newState, $code, $detailString")
        val account = getAccount(accountId) ?: return
        val state = AccountConfig.RegistrationState.valueOf(newState)
        val oldState = account.registrationState
        if (oldState == AccountConfig.RegistrationState.INITIALIZING && state != AccountConfig.RegistrationState.INITIALIZING) {
            account.setDetails(JamiService.getAccountDetails(account.accountId).toNative())
            account.setCredentials(JamiService.getCredentials(account.accountId).toNative())
            account.devices = loadAccountDevices(account.accountId)
            // sets the registration state
            account.setVolatileDetails(JamiService.getVolatileAccountDetails(account.accountId).toNative())
        } else {
            account.setRegistrationState(state, code)
        }
        if (oldState != state) {
            observableAccounts.onNext(account)
        }
    }

    fun accountDetailsChanged(accountId: String, details: Map<String, String>) {
        val account = getAccount(accountId) ?: return
        Log.d(TAG, "accountDetailsChanged: $accountId ${details.size}")
        account.setDetails(details)
        observableAccounts.onNext(account)
    }

    fun volatileAccountDetailsChanged(accountId: String, details: Map<String, String>) {
        val account = getAccount(accountId) ?: return
        //Log.d(TAG, "volatileAccountDetailsChanged: " + accountId + " " + details.size());
        account.setVolatileDetails(details)
        observableAccounts.onNext(account)
    }

    fun activeCallsChanged(
        accountId: String,
        conversationId: String,
        activeCalls: List<Map<String, String>>,
    ) {
        val activeCallList = activeCalls.map { Conversation.ActiveCall(it) }
        activeCallsSubject.onNext(
            ConversationActiveCalls(
                accountId,
                Uri(Uri.SWARM_SCHEME, conversationId),
                activeCallList
            )
        )
        getAccount(accountId)?.setActiveCalls(conversationId, activeCallList)
    }

    fun accountProfileReceived(accountId: String, name: String?, photo: String?) {
        val account = getAccount(accountId) ?: return
        mVCardService.saveVCardProfile(accountId, account.uri, name, photo)
            .subscribeOn(Schedulers.io())
            .subscribe({ vcard -> account.loadedProfile = mVCardService.loadVCardProfile(vcard).cache() })
                { e -> Log.e(TAG, "Error saving profile", e) }
    }

    fun profileReceived(accountId: String, peerId: String, vcardPath: String) {
        val account = getAccount(accountId) ?: return
        Log.w(TAG, "profileReceived: $accountId, $peerId, $vcardPath")
        val contact = account.getContactFromCache(peerId)
        val vcard = mVCardService.loadVCard(File(vcardPath))
        if (contact.isUser) {
            account.loadedProfile = vcard
        } else {
            contact.loadedProfile = vcard
        }
    }

    fun incomingAccountMessage(accountId: String, messageId: String?, callId: String?, from: String, messages: Map<String, String>) {
        Log.d(TAG, "incomingAccountMessage ---> accountId: $accountId , messageId: $messageId, from: $from, messages.size: ${messages.size} messages: $messages")
        if (callId == null) BridgeTaps.fire { it.onAccountMessage(accountId, from, messages) }
        incomingMessageSubject.onNext(Message(accountId, messageId, callId, from, messages))
    }

    fun accountMessageStatusChanged(
        accountId: String,
        conversationId: String,
        messageId: String,
        contactId: String,
        status: Int,
    ) {
        BridgeTaps.fire { it.onStatus(accountId, conversationId, messageId, contactId, status) }
        val account = getAccount(accountId) ?: return
        val interactionStatus = Interaction.InteractionStatus.fromIntTextMessage(status)
        val messageState = Interaction.MessageStates.fromInt(status)

        if (conversationId.isEmpty() && !account.isJami) {
            mHistoryService
                .accountMessageStatusChanged(
                    accountId, messageId, contactId, interactionStatus, messageState
                )
                .blockingSubscribe({ t: TextMessage -> messageSubject.onNext(t) })
                { e: Throwable -> Log.e(TAG, "Error updating message: " + e.localizedMessage) }
        } else {
            account.getSwarm(conversationId)
                ?.updateSwarmInteraction(messageId, Uri.fromId(contactId), messageState)
        }
    }

    fun composingStatusChanged(accountId: String, conversationId: String, contactUri: String, status: Int) {
        Log.d(TAG, "composingStatusChanged: $accountId, $contactUri, $conversationId, $status")
        getAccount(accountId)?.composingStatusChanged(conversationId, Uri.fromId(contactUri), Account.ComposingStatus.fromInt(status))
    }

    fun errorAlert(alert: Int) {
        Log.d(TAG, "errorAlert : $alert")
    }

    fun knownDevicesChanged(accountId: String) {
        getAccount(accountId)?.let { account ->
            account.devices = loadAccountDevices(accountId)
            observableAccounts.onNext(account)
        }
    }

    fun nameRegistrationEnded(accountId: String, state: Int, name: String) {
        Log.d(TAG, "nameRegistrationEnded: $accountId, $state, $name")
        val acc = getAccount(accountId)
        if (acc == null) {
            Log.w(TAG, "Unable to find account for name registration callback")
            return
        }
        acc.registeringUsername = false
        acc.setVolatileDetails(JamiService.getVolatileAccountDetails(acc.accountId).toNative())
        if (state == 0) {
            acc.setDetail(ConfigKey.ACCOUNT_REGISTERED_NAME, name)
        }
        observableAccounts.onNext(acc)
    }

    fun migrationEnded(accountId: String, state: String) {
        Log.d(TAG, "migrationEnded: $accountId, $state")
        mMigrationSubject.onNext(MigrationResult(accountId, state))
    }

    fun deviceRevocationEnded(accountId: String, device: String, state: Int) {
        Log.d(TAG, "deviceRevocationEnded: $accountId, $device, $state")
        if (state == 0) {
            getAccount(accountId)?.let { account ->
                val devices = HashMap(account.devices)
                devices.remove(device)
                account.devices = devices
                observableAccounts.onNext(account)
            }
        }
        mDeviceRevocationSubject.onNext(DeviceRevocationResult(accountId, device, state))
    }

    fun refreshAccount(accountId: String) {
        getAccount(accountId)?.let { observableAccounts.onNext(it) }
    }

    fun setConversationPreferences(accountId: String, conversationId: String, info: Map<String, String>) {
        JamiService.setConversationPreferences(accountId, conversationId, StringMap.toSwig(info))
    }

    /**
     * Daemon interface to get conversation preferences (color, emoji, etc.)
     * @param accountId account id
     * @param conversationId conversation id
     * @return map of preferences
     */
    fun getConversationPreferences(accountId: String, conversationId: String): Map<String, String> {
        return JamiService.getConversationPreferences(accountId, conversationId)
    }

    fun updateConversationInfo(accountId: String, conversationId: String, info: Map<String, String>): Completable =
        Completable.fromAction {
            val conversation = getAccount(accountId)?.getSwarm(conversationId)
            if (conversation == null || conversation.isSwarmGroup())
                requireConversationPermission(accountId, conversationId, Conversation.Permission.UpdateProfile)
            JamiService.updateConversationInfos(accountId, conversationId, StringMap.toSwig(info))
        }.subscribeOn(scheduler)

    fun addConversationMembers(accountId: String, conversationId: String, uris: List<Uri>): Completable =
        Completable.fromAction {
            val conversation = getAccount(accountId)?.getSwarm(conversationId)
            uris.map { uri ->
                if (conversation?.roles?.get(uri.uri) == MemberRole.BLOCKED)
                    Conversation.Permission.BanUnbanMember
                else Conversation.Permission.AddMember
            }.distinct().forEach { requireConversationPermission(accountId, conversationId, it) }
            for (uri in uris)
                JamiService.addConversationMember(accountId, conversationId, uri.rawRingId)
        }.subscribeOn(scheduler)

    fun removeConversationMember(accountId: String, conversationId: String, uri: Uri): Completable =
        Completable.fromAction {
            requireConversationPermission(accountId, conversationId, Conversation.Permission.BanUnbanMember)
            JamiService.removeConversationMember(accountId, conversationId, uri.rawRingId)
        }.subscribeOn(scheduler)

    fun unbanConversationMember(accountId: String, conversationId: String, uri: Uri): Completable =
        Completable.fromAction {
            requireConversationPermission(accountId, conversationId, Conversation.Permission.BanUnbanMember)
            JamiService.addConversationMember(accountId, conversationId, uri.rawRingId)
        }.subscribeOn(scheduler)

    fun contactAdded(accountId: String, uri: String, confirmed: Boolean) {
        getAccount(accountId)?.let { account ->
            val details: Map<String, String> = JamiService.getContactDetails(accountId, uri)
            val contact = account.addContact(details)
            loadContactMetadata(account, contact.uri)
            val conversationUri = contact.conversationUri.blockingFirst()
            if (conversationUri.isSwarm) {
                var conversation = account.getByUri(conversationUri)
                if (conversation == null) {
                    conversation = account.newSwarm(conversationUri.rawRingId, Conversation.Mode.Syncing)
                    conversation.addContact(contact, MemberRole.MEMBER)
                }
            }
            //account.addContact(uri, confirmed);
            if (account.isEnabled) lookupAddress(accountId, "", uri)
        }
    }

    private fun loadContactMetadata(account: Account, uri: Uri) {
        val metadata = BlobMap()
        try {
            if (!JamiService.getContactMetadata(account.accountId, uri.rawRingId, metadata)) {
                Log.e(TAG, "Cannot load contact metadata for ${account.accountId}")
                return
            }
            val native = metadata.entries.associate { it.key to it.value.bytes }
            applyContactMetadata(account, uri, native)
        } finally {
            metadata.delete()
        }
    }

    fun contactMetadataChanged(accountId: String, uri: String, metadata: Map<String, ByteArray>) {
        getAccount(accountId)?.let { applyContactMetadata(it, Uri.fromString(uri), metadata) }
    }

    private fun applyContactMetadata(account: Account, uri: Uri, metadata: Map<String, ByteArray>) {
        try {
            account.setContactLists(uri, ContactLists.decode(metadata[ContactLists.METADATA_KEY]))
        } catch (e: JsonParseException) {
            Log.e(TAG, "Invalid contact list metadata", e)
        } catch (e: IllegalArgumentException) {
            Log.e(TAG, "Invalid contact list metadata", e)
        }
    }

    fun setContactLists(accountId: String, uri: Uri, listNames: Collection<String>): Completable =
        Completable.fromAction {
            saveContactLists(checkNotNull(getAccount(accountId)) { "Account is unavailable" }, uri, listNames)
        }.subscribeOn(scheduler)

    private fun saveContactLists(account: Account, uri: Uri, listNames: Collection<String>) {
        require(account.isJami && account.isContact(uri)) { "Contact lists require an existing Jami contact" }
        val normalized = ContactLists.normalize(listNames)
        val encoded = ContactLists.encode(normalized)
        val updates = BlobMap()
        try {
            updates[ContactLists.METADATA_KEY] = Blob().apply { bytes = encoded }
            check(JamiService.setContactMetadata(account.accountId, uri.rawRingId, updates)) {
                "Cannot save contact lists"
            }
            account.setContactLists(uri, normalized)
        } finally {
            updates.delete()
        }
    }

    fun addContactList(accountId: String, uris: Collection<Uri>, listName: String): Completable =
        Completable.fromAction {
            val account = checkNotNull(getAccount(accountId)) { "Account is unavailable" }
            val name = requireNotNull(ContactLists.normalize(listOf(listName)).singleOrNull()) { "A contact list name is required" }
            require(account.isJami && uris.isNotEmpty() && uris.all(account::isContact)) {
                "Contact lists require existing Jami contacts"
            }
            val updates = uris.distinct().map { uri ->
                val listNames = account.getContactFromCache(uri).contactLists + name
                ContactLists.encode(listNames)
                uri to listNames
            }
            updates.forEach { (uri, listNames) -> saveContactLists(account, uri, listNames) }
        }.subscribeOn(scheduler)

    fun contactRemoved(accountId: String, uri: String, blocked: Boolean) {
        Log.d(TAG, "Contact removed: $uri User is blocked: $blocked")
        getAccount(accountId)?.let { account ->
            account.getContactFromCache(Uri.fromId(uri))
                .updateDates(JamiService.getContactDetails(accountId, uri))
            mHistoryService.clearHistory(uri, accountId, true).subscribe()
            account.removeContact(uri, blocked)
        }
    }

    fun registeredNameFound(accountId: String, query: String, state: Int, address: String, name: String) {
        try {
            registeredNameSubject.onNext(RegisteredName(accountId, query, name, address, LookupState.fromInt(state)))
        } catch (e: Exception) {
            Log.w(TAG, "registeredNameFound exception", e)
        }
    }

    fun userSearchEnded(accountId: String, state: Int, query: String, results: List<Map<String, String>>) {
        val account = getAccount(accountId) ?: return
        val r = UserSearchResult(accountId, query, state, results.map { m ->
            val uri = m["id"]!!
            account.getContactFromCache(uri).apply {
                synchronized(this) {
                    m["username"]?.let { name ->
                        if (this.username == null)
                            this.username = Single.just(name)
                    }
                    loadedProfile = Single.fromCallable {
                        val firstName = m["firstName"]
                        val lastName = m["lastName"]
                        val profilePicture = m["profilePicture"]
                        Profile("$firstName $lastName", mVCardService.base64ToBitmap(profilePicture))
                    }.cache()
                }
            }
        })
        searchResultSubject.onNext(r)
    }

    /**
     * Retrieves the Interaction object from the given account, conversation, and message data.
     *
     * @param account      The account associated with the interaction.
     * @param conversation The conversation in which the interaction occurred.
     * @param message      The message data containing information about the interaction.
     * @return The Interaction object representing the interaction.
     */
    private fun getInteraction(
        account: Account, conversation: Conversation, message: Map<String, String>
    ): Interaction {
        val id = message["id"]!!
        val type = message["type"]!!
        val author = message["author"]!!
        val parent = message["linearizedParent"]
        val authorUri = Uri.fromId(author)
        val timestamp = message["timestamp"]!!.toLong() * 1000
        val replyTo = message["reply-to"]
        val reactTo = message["react-to"]
        val edit = message["edit"]
        val contact = conversation.findContact(authorUri) ?: account.getContactFromCache(authorUri)
        val interaction: Interaction = when (type) {
            "initial" -> when (conversation.effectiveMode) {
                Conversation.Mode.OneToOne -> {
                    val invited = message["invited"]!!
                    val invitedContact = conversation.findContact(Uri.fromId(invited)) ?: account.getContactFromCache(invited)
                    ContactEvent(account.accountId, invitedContact, timestamp).setEvent(ContactEvent.Event.INVITED)
                }
                Conversation.Mode.Feed ->
                    ContactEvent(account.accountId, contact, timestamp).setEvent(ContactEvent.Event.FEED_CREATED)
                else -> Interaction(conversation, Interaction.InteractionType.INVALID)
            }
            "member" -> {
                val action = message["action"]!!
                val uri = message["uri"]!!
                val member = conversation.findContact(Uri.fromId(uri)) ?: account.getContactFromCache(uri)
                ContactEvent(account.accountId, member, timestamp).setEvent(ContactEvent.Event.fromConversationAction(action))
            }
            "application/edited-message",
            "text/plain" -> TextMessage(author, account.accountId, timestamp, conversation, message["body"]!!, !contact.isUser)
            "application/data-transfer+json" -> {
                try {
                    val fileName = message["displayName"]!!
                    val fileId = message["fileId"]
                    val total = message["totalSize"]?.toLongOrNull() ?: 0L
                    DataTransfer(fileId, account.accountId, author, fileName, contact.isUser, timestamp, total, 0).apply {
                        transferStatus = if (fileId.isNullOrEmpty()) TransferStatus.FILE_REMOVED
                        else TransferStatus.FILE_AVAILABLE
                    }
                } catch (e: Exception) {
                    Interaction(conversation, Interaction.InteractionType.INVALID)
                }
            }
            "application/call-history+json" -> {
                val callDirection =
                    if (contact.isUser) Direction.OUTGOING else Direction.INCOMING
                CallHistory(null, account.accountId, authorUri.rawUriString, callDirection, timestamp)
                    .apply {
                        message["duration"]?.let { d -> duration = d.toLong() }
                        message["confId"]?.let { c -> confId = c }
                        message["device"]?.let { d -> hostDevice = d }
                        message["uri"]?.let { u -> hostUri = u }
                    }
            }
            "application/collab-doc+json" -> {
                val documentId = message["uri"]
                if (documentId.isNullOrEmpty())
                    Interaction(conversation, Interaction.InteractionType.INVALID)
                else CollabDocument(
                    author, account.accountId, timestamp, conversation, documentId,
                    message["displayName"] ?: "", message["mimeType"] ?: "text/html",
                    !contact.isUser
                )
            }
            "application/update-profile" -> Interaction(conversation, Interaction.InteractionType.INVALID)
            else -> Interaction(conversation, Interaction.InteractionType.INVALID)
        }
        interaction.replyToId = replyTo
        interaction.reactToId = reactTo
        interaction.edit = edit
        if (replyTo != null) {
            interaction.replyTo = conversation.loadMessage(replyTo) {
                // SK-REPLYLOAD (2026-11-01): at most ONE reply-target history load per conversation in
                // flight. Each distinct missing target used to fire its own loadSwarmUntil, and each of
                // those walks the whole history under the conversation's lock on the daemon's io pool.
                // A 5,621-message chat with many replies queued hundreds of them, exhausted every io
                // worker for minutes, and froze everything else that needs one (opening any
                // conversation, committing a sent message). One load back to a target also brings in
                // everything newer, so it resolves most of the others; one still missing afterwards
                // just shows no quote preview.
                val key = account.accountId + "|" + conversation.uri.rawRingId
                if (replyLoadsInFlight.add(key)) {
                    mExecutor.execute {
                        val id = JamiService.loadSwarmUntil(account.accountId, conversation.uri.rawRingId, "", replyTo)
                        // The answer can beat us here: if it already arrived, release the gate now.
                        if (id == 0L || replyLoadsAnswered.remove(id)) replyLoadsInFlight.remove(key)
                        else replyLoadIds[id] = key
                    }
                }
            }
        }
        if (interaction.contact == null)
            interaction.contact = contact
        interaction.setSwarmInfo(conversation.uri.rawRingId, id, if (parent.isNullOrEmpty()) null else parent)
        interaction.conversation = conversation
        return interaction
    }

    /**
     * Converts a swarm message from the daemon into an interaction including it's edits and reactions.
     * @param account The account the conversation is from.
     * @param conversation The conversation the message is from.
     * @param message The message to convert to an interaction.
     * @return The swarm message as an interaction.
     */
    private fun getInteractionFromSwarmMessage(account: Account, conversation: Conversation, message: SwarmMessageData): Interaction {
        val body = HashMap(message.body)
        body["id"] = message.id
        body["type"] = message.type
        body["linearizedParent"] = message.linearizedParent

        val interaction = getInteraction(account, conversation, body)
        val edits = message.editions.map { getInteraction(account, conversation, it) }
        val reactions = message.reactions.map { getInteraction(account, conversation, it) }
        val statusMap = message.status.mapValues { Interaction.MessageStates.fromInt(it.value) }

        interaction.addEdits(edits)
        interaction.addReactions(reactions)
        interaction.statusMap = statusMap

        return interaction
    }

    internal fun swarmLoaded(id: Long, accountId: String, conversationId: String, messages: List<SwarmMessageData>, permissions: Set<String>) {
        val grantedPermissions = permissions.toSet()
        // SK-REPLYLOAD: a reply-target load finished — let the next one for this conversation go.
        val gateKey = replyLoadIds.remove(id)
        if (gateKey != null) replyLoadsInFlight.remove(gateKey)
        else if (replyLoadsInFlight.isNotEmpty()) {
            replyLoadsAnswered.add(id)   // may be ours, arriving before its id was recorded
            if (replyLoadsAnswered.size > 256) replyLoadsAnswered.clear()
        }
        val tIn = System.currentTimeMillis()
        net.jami.utils.SkTrace.log { "SK-OPENDIAG swarmLoaded from daemon conv=${conversationId.take(8)} id=$id n=${messages.size}" }
        conversationCallbacks.dispatch(accountId, conversationId) {
            net.jami.utils.SkTrace.log { "SK-OPENDIAG swarmLoaded handled conv=${conversationId.take(8)} id=$id after ${System.currentTimeMillis() - tIn} ms in queue" }
            swarmLoadedNow(id, accountId, conversationId, messages, grantedPermissions)
        }
    }

    private fun swarmLoadedNow(id: Long, accountId: String, conversationId: String, messages: List<SwarmMessageData>, permissions: Set<String>) {
        var conversationLoad: ConversationLoad? = null
        try {
            val task = loadingTasks.remove(id)
            conversationLoad = synchronized(conversationLoadingTasks) {
                conversationLoadingTasks.remove(id)
            }
            val account = getAccount(accountId)
            val conversation = account?.getSwarm(conversationId)
            if (account == null || conversation == null) {
                conversationLoad?.let { failConversationLoad(it, IllegalStateException("Conversation is unavailable")) }
                return
            }
            val interactions = messages.map { getInteractionFromSwarmMessage(account, conversation, it) }
            val subject = synchronized(conversation) {
                conversation.setPermissions(permissions)
                interactions.forEach { conversation.addSwarmElement(it, false) }
                conversationLoad?.takeIf { it.conversation === conversation }?.let { load ->
                    synchronized(conversation.loadingLock()) {
                        if (conversation.loading === load.subject) conversation.stopLoading() else null
                    }
                }
            }
            subject?.onSuccess(conversation)
            task?.onSuccess(interactions)
            interactions.filterIsInstance<DataTransfer>().forEach {
                // History load: refresh the model only, these are not new transfer events.
                hydrateDataTransfer(accountId, conversationId, it, emitEvent = false)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Exception loading message", e)
            conversationLoad?.let { failConversationLoad(it, e) }
        }
    }

    fun conversationProfileUpdated(accountId: String, conversationId: String, info: Map<String, String>) {
        conversationCallbacks.dispatch(accountId, conversationId) {
            getAccount(accountId)?.getSwarm(conversationId)?.let { conversation ->
                conversation.updateTimestamps(info)
                conversation.setProfile(mVCardService.loadConversationProfile(info))
            }
        }
    }

    fun conversationPreferencesUpdated(accountId: String, conversationId: String, preferences: Map<String, String>) {
        conversationCallbacks.dispatch(accountId, conversationId) {
            getAccount(accountId)?.getSwarm(conversationId)?.updatePreferences(preferences)
        }
    }

    private enum class ConversationMemberEvent {
        Add, Join, Remove, Block, Unblock
    }

    fun conversationMemberEvent(accountId: String, conversationId: String, peerUri: String, event: Int) {
        conversationCallbacks.dispatch(accountId, conversationId) {
            conversationMemberEventNow(accountId, conversationId, peerUri, event)
        }
    }

    private fun conversationMemberEventNow(accountId: String, conversationId: String, peerUri: String, event: Int) {
        Log.w(TAG, "ConversationCallback: conversationMemberEvent $accountId/$conversationId")
        getAccount(accountId)?.let { account -> account.getSwarm(conversationId)?.let { conversation ->
            val uri = Uri.fromId(peerUri)
            synchronized(conversation) {
                when (val memberEvent = ConversationMemberEvent.entries[event]) {
                    ConversationMemberEvent.Add,
                    ConversationMemberEvent.Join,
                    ConversationMemberEvent.Unblock -> {
                        val contact = conversation.findContact(uri) ?: account.getContactFromCache(uri)
                        val role = if (memberEvent == ConversationMemberEvent.Add)
                            MemberRole.INVITED else MemberRole.MEMBER
                        conversation.addContact(contact, role)
                    }
                    ConversationMemberEvent.Remove, ConversationMemberEvent.Block -> {
                        val role = if (memberEvent == ConversationMemberEvent.Remove)
                            MemberRole.LEFT else MemberRole.BLOCKED
                        val contact = conversation.findContact(uri) ?: account.getContactFromCache(uri)
                        conversation.removeContact(contact, role)
                    }
                }
            }
            refreshConversationPermissions(conversation)
        }}
    }

    fun conversationAdded(accountId: String, conversationId: String) {
        conversationCallbacks.dispatch(accountId, conversationId) {
            val account = getAccount(accountId)
            if (account == null) {
                Log.w(TAG, "conversationAdded: unable to find account $accountId")
                return@dispatch
            }
            val uri = Uri(Uri.SWARM_SCHEME, conversationId)
            val existing = account.getByUri(uri)
            if (existing != null && !existing.isSyncing() && existing.mode.blockingFirst() != Conversation.Mode.Request) {
                account.removeRequest(uri)
                return@dispatch
            }
            val info = JamiService.conversationInfos(accountId, conversationId).toNativeFromUtf8()
            if (info.isEmpty()) {
                Log.d(TAG, "conversationAdded: $accountId/$conversationId is no longer available")
                return@dispatch
            }
            // If the repository is already usable, ConversationReady registers it.
            if (info["syncing"] != "true")
                return@dispatch
            val mode = parseConversationMode(
                accountId, conversationId, info["mode"], existing?.requestMode ?: Conversation.Mode.OneToOne
            ) ?: return@dispatch
            val conversation = existing ?: account.newSwarm(conversationId, Conversation.Mode.Syncing)
            conversation.requestMode = mode
            conversation.setProfile(mVCardService.loadConversationProfile(info))
            conversation.updateTimestamps(info)
            val timestamp = TimestampUtils.fromDetails(info, "created")
                .takeIf { it > 0L } ?: conversation.request?.timestamp
            if (timestamp != null)
                conversation.lastEvent = ContactEvent(timestamp)
            conversation.setLastMessageNotified(mHistoryService.getLastMessageNotified(accountId, uri))
            account.conversationStarted(conversation, Conversation.Mode.Syncing)
        }
    }

    fun conversationReady(accountId: String, conversationId: String) {
        conversationCallbacks.dispatch(accountId, conversationId) {
            conversationReadyNow(accountId, conversationId)
        }
    }

    private fun conversationReadyNow(accountId: String, conversationId: String) {
        Log.w(TAG, "ConversationCallback: conversationReady $accountId/$conversationId")
        val account = getAccount(accountId)
        if (account == null) {
            Log.w(TAG, "conversationReady: unable to find account")
            return
        }
        val info = JamiService.conversationInfos(accountId, conversationId).toNativeFromUtf8()
        /*for (Map.Entry<String, String> i : info.entrySet()) {
            Log.w(TAG, "conversation info: " + i.getKey() + " " + i.getValue());
        }*/
        val mode = parseConversationMode(accountId, conversationId, info["mode"]) ?: return
        val members = JamiService.getConversationMembers(accountId, conversationId).map { HashMap(it) }
        val uri = Uri(Uri.SWARM_SCHEME, conversationId)
        var c = account.getByUri(uri)//getSwarm(conversationId) ?: account.getByUri(Uri(Uri.SWARM_SCHEME, conversationId))
        var setMode = false
        if (c == null) {
            c = account.newSwarm(conversationId, mode).apply {
                setLastMessageNotified(mHistoryService.getLastMessageNotified(accountId, uri))
            }
        } else {
            c.loaded = null
            setMode = mode != c.mode.blockingFirst()
        }
        val conversation = c
        refreshConversationPermissions(conversation)
        synchronized(conversation) {
            conversation.updateTimestamps(info)
            conversation.setProfile(mVCardService.loadConversationProfile(info))
            // Making sure to add contacts before changing the mode
            for (member in members) {
                val memberUri = Uri.fromId(member["uri"]!!)
                val role = MemberRole.fromString(member["role"]!!)
                var contact = conversation.findContact(memberUri)
                if (contact == null) {
                    contact = account.getContactFromCache(memberUri)
                    conversation.addContact(contact, role)
                }
            }
        }
        account.conversationStarted(conversation, if (setMode) mode else null)
        if (!conversation.lastElementLoadedSubject.hasValue())
            conversation.lastElementLoadedSubject.onSuccess(loadMore(conversation, 8).ignoreElement().cache())
        loadMore(conversation, 2)
    }

    fun conversationRemoved(accountId: String, conversationId: String) {
        conversationCallbacks.dispatchAndClose(accountId, conversationId) {
            conversationRemovedNow(accountId, conversationId)
        }
    }

    private fun conversationRemovedNow(accountId: String, conversationId: String) {
        pendingTransferDestinations.keys.removeIf { it.first == accountId && it.second == conversationId }
        val account = getAccount(accountId)
        if (account == null) {
            Log.w(TAG, "conversationRemoved: unable to find account")
            return
        }
        account.removeSwarm(conversationId)
    }

    fun conversationRequestDeclined(accountId: String, conversationId: String) {
        conversationCallbacks.dispatch(accountId, conversationId) {
            Log.d(TAG, "conversation request for $conversationId is declined")
            getAccount(accountId)?.removeRequest(Uri(Uri.SWARM_SCHEME, conversationId))
        }
    }

    private fun parseConversationMode(
        accountId: String,
        conversationId: String,
        value: String?,
        missingMode: Conversation.Mode? = null
    ): Conversation.Mode? {
        if (value == null && missingMode != null) return missingMode
        val mode = value?.toIntOrNull()?.let { Conversation.Mode.fromDaemonOrNull(it) }
        if (mode == null) {
            Log.w(TAG, "Invalid or unsupported daemon mode '$value' for $accountId/$conversationId; skipping")
        }
        return mode
    }

    fun conversationRequestReceived(accountId: String, conversationId: String, metadata: Map<String, String>) {
        conversationCallbacks.dispatch(accountId, conversationId) {
            conversationRequestReceivedNow(accountId, conversationId, metadata)
        }
    }

    private fun conversationRequestReceivedNow(accountId: String, conversationId: String, metadata: Map<String, String>) {
        Log.w(TAG, "ConversationCallback: conversationRequestReceived $accountId/$conversationId ${metadata.size}")
        val account = getAccount(accountId)
        if (account == null || conversationId.isEmpty()) {
            Log.w(TAG, "conversationRequestReceived: unable to find account")
            return
        }
        val mode = parseConversationMode(
            accountId, conversationId, metadata["mode"], Conversation.Mode.OneToOne
        ) ?: return
        val from = Uri.fromId(metadata["from"]!!)
        account.addRequest(TrustRequest(
            account.accountId,
            from,
            metadata["received"]!!.toLong() * 1000L,
            Uri(Uri.SWARM_SCHEME, conversationId),
            mVCardService.loadConversationProfile(metadata),
            mode))
    }

    internal fun swarmMessageReceived(accountId: String, conversationId: String, message: SwarmMessageData) {
        BridgeTaps.fire { it.onMessage(accountId, conversationId, message.id, message.type, message.body, message.editions.size, false) }
        conversationCallbacks.dispatch(accountId, conversationId) {
            swarmMessageReceivedNow(accountId, conversationId, message)
        }
    }

    private fun swarmMessageReceivedNow(accountId: String, conversationId: String, message: SwarmMessageData) {
        getAccount(accountId)?.let { account -> account.getSwarm(conversationId)?.let { conversation ->
            val interaction = synchronized(conversation) {
                val interaction = getInteractionFromSwarmMessage(account, conversation, message)
                if (interaction is DataTransfer) {
                    pendingTransferDestinations.remove(Triple(accountId, conversationId, message.id))?.let {
                        interaction.destination = it
                    }
                }
                conversation.addSwarmElement(interaction, true)
                interaction
            }
            val isIncoming = !interaction.contact!!.isUser
            if (isIncoming)
                incomingSwarmMessageSubject.onNext(interaction)
            if (interaction is DataTransfer) {
                hydrateDataTransfer(accountId, conversationId, interaction, emitAlways = true)
            }
        }}
    }

    internal fun swarmMessageUpdated(accountId: String, conversationId: String, message: SwarmMessageData) {
        BridgeTaps.fire { it.onMessage(accountId, conversationId, message.id, message.type, message.body, message.editions.size, true) }
        conversationCallbacks.dispatch(accountId, conversationId) {
            swarmMessageUpdatedNow(accountId, conversationId, message)
        }
    }

    private fun swarmMessageUpdatedNow(accountId: String, conversationId: String, message: SwarmMessageData) {
        getAccount(accountId)?.let { account -> account.getSwarm(conversationId)?.let { conversation ->
            synchronized(conversation) {
                val interaction = getInteractionFromSwarmMessage(account, conversation, message)
                conversation.updateSwarmMessage(interaction)
            }
        }}
    }

    fun reactionAdded(accountId: String, conversationId: String, messageId: String, reaction: Map<String, String>) {
        BridgeTaps.fire { it.onReaction(accountId, conversationId, messageId, reaction) }
        conversationCallbacks.dispatch(accountId, conversationId) {
            reactionAddedNow(accountId, conversationId, messageId, reaction)
        }
    }

    private fun reactionAddedNow(accountId: String, conversationId: String, messageId: String, reaction: Map<String, String>) {
        getAccount(accountId)?.let { account -> account.getSwarm(conversationId)?.let { conversation ->
            synchronized(conversation) {
                val interaction = getInteraction(account, conversation, reaction)
                conversation.addReaction(interaction, messageId)
            }
        }}
    }

    fun reactionRemoved(accountId: String, conversationId: String, messageId: String, reactionId: String) {
        BridgeTaps.fire { it.onReactionRemoved(accountId, conversationId, messageId, reactionId) }
        conversationCallbacks.dispatch(accountId, conversationId) {
            reactionRemovedNow(accountId, conversationId, messageId, reactionId)
        }
    }

    private fun reactionRemovedNow(accountId: String, conversationId: String, messageId: String, reactionId: String) {
        getAccount(accountId)?.let { account -> account.getSwarm(conversationId)?.let { conversation ->
            synchronized(conversation) {
                conversation.removeReaction(messageId, reactionId)
            }
        }}
    }

    private fun hydrateDataTransfer(
        accountId: String,
        conversationId: String,
        transfer: DataTransfer,
        emitEvent: Boolean = true,
        emitAlways: Boolean = false,
        attempt: Int = 0,
        expectedStatus: TransferStatus? = null
    ) {
        val statusAtStart = expectedStatus ?: synchronized(transfer) { transfer.transferStatus }

        fun emitIfCurrent() {
            if (!emitEvent)
                return
            val conversation = getAccount(accountId)?.getSwarm(conversationId) ?: return
            val isCurrent = synchronized(conversation) {
                conversation.getMessage(transfer.messageId ?: return@synchronized false) === transfer &&
                    synchronized(transfer) { transfer.transferStatus == statusAtStart }
            }
            if (isCurrent)
                dataTransfersProcessor.onNext(transfer)
        }

        fun retry() {
            val delay = DATA_TRANSFER_REFRESH_PERIOD * (1L shl attempt)
            mExecutor.schedule(
                {
                    hydrateDataTransfer(
                        accountId, conversationId, transfer, emitEvent, emitAlways, attempt + 1, statusAtStart
                    )
                },
                delay,
                TimeUnit.MILLISECONDS
            )
        }

        val fileId = transfer.fileId?.takeIf(String::isNotEmpty)
        if (fileId == null) {
            if (emitAlways)
                emitIfCurrent()
            return
        }
        val maxRetries = if (emitAlways) DATA_TRANSFER_INFO_MAX_RETRIES else 1
        Single.fromCallable {
            fileTransferInfoProvider.get(accountId, conversationId, fileId)
        }
            .subscribeOn(Schedulers.io())
            .subscribe({ info ->
                if (!info.isSuccess) {
                    Log.w(TAG, "Unable to load data transfer info: native error ${info.error}")
                    val shouldRetry = attempt < maxRetries && info.isRetryable
                    if (shouldRetry)
                        retry()
                    else if (emitAlways)
                        emitIfCurrent()
                    return@subscribe
                }
                val account = getAccount(accountId) ?: return@subscribe
                val conversation = account.getSwarm(conversationId) ?: return@subscribe
                val shouldEmit = synchronized(conversation) {
                    if (conversation.getMessage(transfer.messageId ?: return@synchronized false) !== transfer)
                        return@synchronized false
                    if (synchronized(transfer) { transfer.transferStatus != statusAtStart })
                        return@synchronized false
                    val updated = transfer.applyDaemonInfo(info.path?.let { File(it) }, info.total, info.progress)
                    if (updated && !emitEvent)
                        conversation.notifyDataTransferUpdated(transfer)
                    updated || emitAlways
                }
                if (shouldEmit && emitEvent)
                    dataTransfersProcessor.onNext(transfer)
            }, { error ->
                Log.w(TAG, "Unable to load data transfer info", error)
                if (attempt < maxRetries)
                    retry()
                else if (emitAlways)
                    emitIfCurrent()
            })
    }

    fun sendFile(conversation: Conversation, file: File, replyTo: String? = null) {
        conversation.requirePermission(
            if (replyTo.isNullOrEmpty()) Conversation.Permission.File else Conversation.Permission.FileReply)
        mExecutor.execute {
            JamiService.sendFile(
                conversation.accountId, conversation.uri.rawRingId,
                file.absolutePath, file.name, replyTo.orEmpty()
            )
        }
    }

    fun acceptFileTransfer(accountId: String, conversationUri: Uri, messageId: String?, fileId: String) {
        getAccount(accountId)?.let { account -> account.getByUri(conversationUri)?.let { conversation ->
            val transfer = if (conversation.isSwarm)
                conversation.getMessage(messageId ?: return) as DataTransfer?
            else
                account.getDataTransfer(fileId)
            if (transfer == null) return
            acceptFileTransfer(conversation, fileId, transfer)
        }}
    }

    fun acceptFileTransfer(conversation: Conversation, fileId: String, transfer: DataTransfer) {
        if (conversation.isSwarm && !transfer.hasExactContent) {
            val conversationId = conversation.uri.rawRingId
            val newPath = mDeviceRuntimeService.getNewConversationPath(conversation.accountId, conversationId, transfer.displayName)
            transfer.destination = newPath
            Log.i(TAG, "downloadFile() id=" + conversation.accountId + ", path=" + conversationId + " " + fileId + " to -> " + newPath.absolutePath)
            val accountId = conversation.accountId
            val messageId = transfer.messageId
            // Callers include the main thread (DRingService), and the daemon may block
            // on the conversation lock while it reads the repository.
            mExecutor.execute { JamiService.downloadFile(accountId, conversationId, messageId, fileId, newPath.absolutePath) }
        }
    }

    fun cancelDataTransfer(accountId: String, conversationId: String, messageId: String?, fileId: String) {
        Log.i(TAG, "cancelDataTransfer() id=$fileId")
        mExecutor.execute { JamiService.cancelDataTransfer(accountId, conversationId, fileId) }
    }

    private inner class DataTransferRefreshTask(
        private val account: Account,
        private val conversation: Conversation,
        private val toUpdate: DataTransfer
    ) : Runnable {
        val scheduledTask: ScheduledFuture<*> = mExecutor.scheduleWithFixedDelay(
            this,
            DATA_TRANSFER_REFRESH_PERIOD,
            DATA_TRANSFER_REFRESH_PERIOD, TimeUnit.MILLISECONDS
        )
        override fun run() {
            if (synchronized(toUpdate) { toUpdate.transferStatus == TransferStatus.TRANSFER_ONGOING })
                dataTransferEvent(account, conversation, toUpdate.messageId, toUpdate.fileId!!, 5)
            else
                scheduledTask.cancel(false)
        }
    }

    fun dataTransferEvent(accountId: String, conversationId: String, interactionId: String, fileId: String, eventCode: Int) {
        BridgeTaps.fire { it.onTransfer(accountId, conversationId, interactionId, fileId, eventCode) }
        conversationCallbacks.dispatch(accountId, conversationId) {
            dataTransferEventNow(accountId, conversationId, interactionId, fileId, eventCode)
        }
    }

    private fun dataTransferEventNow(accountId: String, conversationId: String, interactionId: String, fileId: String, eventCode: Int) {
        val account = getAccount(accountId)
        if (account != null) {
            val conversation = account.getSwarm(conversationId) ?: return
            dataTransferEvent(account, conversation, interactionId, fileId, eventCode)
        }
    }

    fun dataTransferEvent(account: Account, conversation: Conversation, interactionId: String?, fileId: String, eventCode: Int) {
        val transferStatus = TransferStatus.fromIntFile(eventCode)
        Log.d(TAG, "Data Transfer $interactionId $fileId $transferStatus")
        val senderPath = File(fileId).takeIf(File::isAbsolute)
        val transfer = account.getDataTransfer(fileId)
            ?: interactionId?.let { conversation.getMessage(it) as? DataTransfer }
        if (transfer == null) {
            if (senderPath != null && interactionId != null)
                pendingTransferDestinations[Triple(account.accountId, conversation.uri.rawRingId, interactionId)] = senderPath
            return
        }
        if (transfer.isOutgoing && senderPath != null)
            transfer.destination = senderPath
        if (transferStatus == TransferStatus.TRANSFER_CREATED && transfer.isOutgoing) {
            hydrateDataTransfer(account.accountId, conversation.uri.rawRingId, transfer, emitEvent = false)
            return
        }
        val transferFileId = transfer.fileId ?: fileId
        val info = try {
            fileTransferInfoProvider.get(account.accountId, conversation.uri.rawRingId, transferFileId)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to load data transfer info", e)
            null
        }
        synchronized(transfer) {
            val oldState = transfer.transferStatus
            if (!transfer.canTransitionTo(transferStatus))
                return
            if (eventCode == 9)
                transfer.destination = null
            transfer.conversation = conversation
            if (info?.isSuccess == true)
                transfer.applyDaemonInfo(info.path?.let { File(it) }, info.total, info.progress)
            transfer.transferStatus = transferStatus
            if (oldState != transferStatus) {
                if (transferStatus == TransferStatus.TRANSFER_ONGOING)
                    DataTransferRefreshTask(account, conversation, transfer)
            }
            // Hack to prevent notifications from being sent for data transfer uploads done on
            // images which aren't owned by the local account
            if (oldState == TransferStatus.TRANSFER_FINISHED && oldState == transferStatus)
                return
        }
        Log.d(TAG, "Data Transfer dataTransferSubject.onNext")
        dataTransfersProcessor.onNext(transfer)
    }

    fun setProxyEnabled(enabled: Boolean) {
        mExecutor.execute {
            // Restore background-deactivated accounts BEFORE isDhtProxyEnabled turns false,
            // on the same task, so the restore does not treat them as a terminal config
            // change and drop them while still inactive.
            if (!enabled)
                restoreProxyAccountsOnExecutor()
            for (acc in mAccountList) {
                if (acc.isJami && acc.isDhtProxyEnabled != enabled) {
                    Log.d(TAG, (if (enabled) "Enabling" else "Disabling") + " proxy for account " + acc.accountId)
                    acc.isDhtProxyEnabled = enabled
                    val details = JamiService.getAccountDetails(acc.accountId)
                    details[ConfigKey.PROXY_ENABLED.key] = if (enabled) "true" else "false"
                    JamiService.setAccountDetails(acc.accountId, details)
                }
            }
        }
    }

    enum class ConnectionStatus(val value: Int) {
        Connected(0), TLS(1), ICE(2), Connecting(3), Waiting(4);
        companion object {
            fun fromInt(state: Int) = ConnectionStatus.entries[state]
        }
    }

    data class DeviceConnection(
        val accountId: String,
        val id: String,
        val device: String,
        val status: ConnectionStatus,
        val peer: String,
        val remoteAddress: String?,
        val channels: List<String>,
        val connectionTime: Long
    )

    fun monitorConnections(includeFailing: Boolean = false): Observable<Pair<String, List<Pair<String, List<DeviceConnection>>>>> =
        currentAccountSubject
            .switchMap { monitorConnections(it.accountId, includeFailing) }

    private fun monitorConnections(accountId: String, includeFailing: Boolean): Observable<Pair<String, List<Pair<String, List<DeviceConnection>>>>> =
        Observable.interval(0, 2, TimeUnit.SECONDS, scheduler)
            .map { _ ->
                Pair(accountId, JamiService.getConnectionList(accountId, "")
                    .mapNotNull { it: Map<String, String> ->
                        val status = ConnectionStatus.fromInt(it["status"]?.toInt() ?: 4)
                        if (!includeFailing && (status == ConnectionStatus.Waiting || status == ConnectionStatus.Connecting)) {
                            null
                        } else {
                            DeviceConnection(
                                accountId=accountId,
                                id=it["id"]!!,
                                device=it["device"]!!,
                                status=status,
                                peer=it["peer"]!!,
                                remoteAddress=it["remoteAddress"],
                                channels=JamiService.getChannelList(accountId, it["id"]!!).map { c -> c["name"]!! },
                                connectionTime=it["created"]?.toLongOrNull()?.apply {
                                    System.currentTimeMillis() - this
                                } ?: 0L
                            )
                        }
                    }
                    .groupBy { it.peer }
                    .map { Pair(it.key, it.value) }
                    .sortedBy { it.first }
                )
            }

    data class AccountConnections(
        val accountId: String,
        val name: String,
        val uri: String,
        val registered: Boolean,
        val peers: List<Pair<String, List<DeviceConnection>>>
    )

    private fun connectionListFor(accountId: String, includeFailing: Boolean): List<Pair<String, List<DeviceConnection>>> =
        JamiService.getConnectionList(accountId, "")
            .mapNotNull { it: Map<String, String> ->
                val status = ConnectionStatus.fromInt(it["status"]?.toInt() ?: 4)
                if (!includeFailing && (status == ConnectionStatus.Waiting || status == ConnectionStatus.Connecting)) null
                else DeviceConnection(
                    accountId = accountId,
                    id = it["id"]!!,
                    device = it["device"]!!,
                    status = status,
                    peer = it["peer"]!!,
                    remoteAddress = it["remoteAddress"],
                    channels = JamiService.getChannelList(accountId, it["id"]!!).map { c -> c["name"]!! },
                    connectionTime = it["created"]?.toLongOrNull()?.let { c -> System.currentTimeMillis() - c } ?: 0L
                )
            }
            .groupBy { it.peer }
            .map { Pair(it.key, it.value) }
            .sortedBy { it.first }

    // ---- All-accounts connection poll (2026-07-30) ---------------------------------------------
    //
    // Profiled idle on battery: this poll was a large share of the app's ~13.6% of a core. It was a
    // COLD Observable.interval at 2 s, so each of its five subscribers span up its own timer, and one
    // of them is the background dead-link alarm — so four accounts were being walked over JNI every
    // two seconds with no UI on screen. The profile showed it plainly: 58% of samples under
    // ArtMethod::Invoke/InvokeWithArgArray, 31% under ObservableInterval$IntervalObserver, plus the
    // malloc/ICU/GC churn from rebuilding a Map<String,String> per connection each round.
    //
    // Now: ONE shared stream (replay(1).refCount() — the timer stops when the last subscriber
    // leaves, and a new subscriber paints immediately from the cached value instead of waiting for
    // the next tick), at a cadence that follows whether anything is actually being looked at.
    // [setConnectionPollFast] is driven from the app's process lifecycle observer.

    /** Foreground → poll at [MONITOR_POLL_FAST_MS]; background → [MONITOR_POLL_SLOW_MS]. */
    fun setConnectionPollFast(fast: Boolean) {
        val want = if (fast) MONITOR_POLL_FAST_MS else MONITOR_POLL_SLOW_MS
        if (connectionPollPeriodMs.value != want) connectionPollPeriodMs.onNext(want)
    }

    private fun allConnectionsSnapshot(includeFailing: Boolean): List<AccountConnections> =
        mAccountList.filter { it.isJami }.map { acc ->
            AccountConnections(
                accountId = acc.accountId,
                name = acc.registeredName.ifBlank { acc.alias.orEmpty() }.ifBlank { acc.accountId },
                uri = acc.uri ?: "",
                registered = acc.isRegistered,
                peers = connectionListFor(acc.accountId, includeFailing)
            )
        }


    /** Every Jami account's connections, polled together — for the multi-account connection monitor,
     *  the dot dialog, and the dead-link alarm (so they reflect ALL accounts, not just the current one). */
    fun monitorAllConnections(includeFailing: Boolean = false): Observable<List<AccountConnections>> =
        if (includeFailing) allConnectionsShared
        else connectionPollPeriodMs.distinctUntilChanged()
            .switchMap { period -> Observable.interval(0, period, TimeUnit.MILLISECONDS, scheduler) }
            .map { allConnectionsSnapshot(false) }

    enum class AuthState(val value: Int) {
        INIT(0),
        TOKEN_AVAILABLE(1),
        CONNECTING(2),
        AUTHENTICATING(3),
        IN_PROGRESS(4),
        DONE(5);

        companion object {
            fun fromInt(value: Int) = AuthState.entries[value]
        }
    }

    data class AuthResult(
        val accountId: String,
        val state: AuthState,
        val details: Map<String, String> = emptyMap(),
        val operationId: Long? = null
    )

    enum class AuthError {
        NETWORK,
        AUTHENTICATION,
        TIMEOUT,
        CANCELED,
        UNKNOWN;
        companion object {
            fun fromString(value: String) = when (value) {
                "network" -> NETWORK
                "auth_error" -> AUTHENTICATION
                "timeout" -> TIMEOUT
                "canceled" -> CANCELED
                "unknown" -> UNKNOWN
                else -> UNKNOWN
            }
        }
    }

    /**
     * Related to add device feature (import side).
     * Updates the state of the account import.
     */
    fun deviceAuthStateChanged(accountId: String, state: Int, details: Map<String, String>) {
        val authState = AuthState.fromInt(state)
        Log.d(TAG, "Device auth state changed: $accountId::$authState $details")
        authResultSubject.onNext(AuthResult(accountId, authState, details))
    }

    /**
     * Related to add device feature (import side).
     * Confirmation that the imported account is indeed the one the user want to import.
     * Unlocks the account if a password is required.
     * @param password: password for the account
     */
    fun provideAccountAuthentication(accountId: String, password: String) {
        Log.d(TAG, "Provide account authentication")
        val scheme = if (password.isEmpty()) "" else "password"
        JamiService.provideAccountAuthentication(accountId, password, scheme)
    }

    /**
     * Related to add device feature (export side).
     * Updates the state of the account export.
     * @param operationId Used to identify the operation if there is several at the same time.
     * @param details Additional details about the state. Specific to the state and to the side.
     */
    fun addDeviceStateChanged(
        accountId: String, operationId: Long, state: Int, details: Map<String, String>
    ) {
        val authState = AuthState.fromInt(state)
        Log.i(TAG, "Add device state changed $accountId:$operationId:${authState.name} $details")
        authResultSubject.onNext(
            AuthResult(accountId, AuthState.fromInt(state), details, operationId)
        )
    }

    /**
     * Related to add device feature (export side).
     * Starts the account export process.
     * @param token: A URI that identifies a device on the DHT to connect to.
     */
    fun addDevice(accountId: String, token: String): Long {
        Log.i(TAG, "Add device")
        return JamiService.addDevice(accountId, token)
    }

    /**
     * Related to add device feature (export side).
     * Confirm the address of the device to export the account to.
     * @param operationId Account can be exported to multiple devices at the same time.
     */
    fun confirmAddDevice(accountId: String, operationId: Long) {
        Log.i(TAG, "Confirm add device")
        mExecutor.execute { JamiService.confirmAddDevice(accountId, operationId) }
    }

    /**
     * Related to add device feature (export side).
     * Cancel the account exportation process.
     * @param operationId Account can be exported to multiple devices at the same time.
     */
    fun cancelAddDevice(accountId: String, operationId: Long) {
        Log.i(TAG, "Cancel add device")
        mExecutor.execute { JamiService.cancelAddDevice(accountId, operationId) }
    }

    companion object {
        private val TAG = AccountService::class.java.simpleName
        internal fun requireConversationPermission(
            accountId: String, conversationId: String, vararg anyOf: Conversation.Permission
        ) {
            val grants = JamiService.getConversationPermissions(accountId, conversationId).toSet()
            if (anyOf.none { it.key in grants })
                throw SecurityException("Conversation does not grant ${anyOf.joinToString { it.key }}")
        }

        private const val VCARD_CHUNK_SIZE = 1000
        private const val DATA_TRANSFER_REFRESH_PERIOD: Long = 500
        private const val DATA_TRANSFER_INFO_MAX_RETRIES = 4
        // "Sync now" timing (ms). Per-account proxy toggles are spaced by STAGGER (sequential, gentle
        // on the daemon — simultaneous/fast toggling crashed it); SETTLE is the full-DHT window between
        // all-off and all-on, during which the stranded messages deliver.
        private const val SYNC_STAGGER_MS: Long = 400
        // Full-DHT settle window: long enough for the distributed DHT to establish connections and
        // flush the stranded swarm commits (in + out) before proxy is restored. 3 s was too short.
        private const val SYNC_SETTLE_MS: Long = 15000

        // Bounded presence tracking (see resubscribeAccountPresence). Each tracked contact is a
        // permanent proxy subscription that SK-SUBREFRESH re-subscribes every 3 min, so this set's
        // size sets the idle data floor: 68 listeners measured ≈ 21 MiB/h on 2026-07-29.
        private const val PRESENCE_RECENT_MS: Long = 7L * 24 * 60 * 60 * 1000  // "recently active"
        private const val PRESENCE_MIN_CONVERSATIONS = 8   // always watch this many, however old
        private const val PRESENCE_MAX_PER_ACCOUNT = 24
/** How long a one-off [AccountService.refreshBuddyPresence] holds its subscription before releasing. */
private const val PRESENCE_REFRESH_HOLD_MS = 60_000L    // hard ceiling per account

        // All-accounts connection poll cadence (see monitorAllConnections). Fast only while a UI
        // surface is actually on screen; the background consumer is the dead-link alarm, which does
        // not need two-second resolution and was the reason this ran flat out with nothing visible.
        private const val PEER_DIAL_MIN_INTERVAL_MS = 60_000L
        private const val MONITOR_POLL_FAST_MS = 2_000L
        private const val MONITOR_POLL_SLOW_MS = 180_000L

        const val ACCOUNT_SCHEME_NONE = ""
        const val ACCOUNT_SCHEME_PASSWORD = "password"
        const val ACCOUNT_SCHEME_KEY = "key"
    }
}