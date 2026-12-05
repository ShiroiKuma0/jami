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
package net.jami.conversation

import io.reactivex.rxjava3.core.Completable
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.core.Scheduler
import io.reactivex.rxjava3.disposables.CompositeDisposable
import io.reactivex.rxjava3.schedulers.Schedulers
import io.reactivex.rxjava3.subjects.BehaviorSubject
import io.reactivex.rxjava3.subjects.PublishSubject
import io.reactivex.rxjava3.subjects.Subject
import net.jami.daemon.Blob
import net.jami.services.ConversationFacade
import net.jami.model.*
import net.jami.model.Error
import net.jami.model.Account.ComposingStatus
import net.jami.model.Conversation.ElementStatus
import net.jami.model.Call.CallStatus
import net.jami.model.interaction.CallHistory
import net.jami.model.interaction.DataTransfer
import net.jami.model.interaction.Interaction
import net.jami.model.interaction.TextMessage
import net.jami.mvp.RootPresenter
import net.jami.services.*
import net.jami.smartlist.ConversationItemViewModel
import net.jami.utils.Log
import net.jami.utils.VCardUtils
import java.io.File
import javax.inject.Inject
import javax.inject.Named
import java.util.concurrent.TimeUnit

class ConversationPresenter @Inject constructor(
    val contactService: ContactService,
    private val accountService: AccountService,
    private val hardwareService: HardwareService,
    val conversationFacade: ConversationFacade,
    private val vCardService: VCardService,
    val deviceRuntimeService: DeviceRuntimeService,
    val collaborationService: CollaborationService,
    private val preferencesService: PreferencesService,
    @param:Named("UiScheduler") private val uiScheduler: Scheduler
) : RootPresenter<ConversationView>() {
    private var mConversation: Conversation? = null
    private var mConversationUri: Uri? = null
    private var mConversationDisposable: CompositeDisposable? = null
    private val mVisibilityDisposable = CompositeDisposable().apply {
        mCompositeDisposable.add(this)
    }
    private val mConversationSubject: Subject<Conversation> = BehaviorSubject.create()
    private var searchQuerySubject: Subject<String>? = null

    fun init(conversationUri: Uri, accountId: String) {
        if (conversationUri == mConversationUri) return
        Log.w(TAG, "init $conversationUri $accountId")
        val settings = preferencesService.settings
        view?.setSettings(settings.enableLinkPreviews)
        mConversationUri = conversationUri
        val tOpen = System.currentTimeMillis()
        val tag = conversationUri.rawRingId.take(8)
        net.jami.utils.SkTrace.log { "SK-OPENDIAG open conv=$tag" }
        mCompositeDisposable.add(conversationFacade.getAccountSubject(accountId)
            .doOnSuccess { net.jami.utils.SkTrace.log { "SK-OPENDIAG account ready conv=$tag +${System.currentTimeMillis() - tOpen} ms" } }
            .flatMap { account: Account -> accountService.getConversationByUri(account, conversationUri).map { Pair(it, account) } }
            .doOnSuccess { net.jami.utils.SkTrace.log { "SK-OPENDIAG conversation found conv=$tag mode=${it.first.mode.blockingFirst()} +${System.currentTimeMillis() - tOpen} ms" } }
            .flatMapObservable { (conversation: Conversation, account: Account) ->
                conversation.mode.flatMap { conversationMode: Conversation.Mode ->
                    if (conversationMode === Conversation.Mode.Legacy)
                        conversation.contact!!.conversationUri.switchMapSingle { uri ->
                            conversationFacade.startConversation(accountId, uri)
                        }
                    else
                        Observable.just(conversation)
                }.switchMapSingle { conv ->
                    conversationFacade.loadConversationHistory(conv).map { Pair(account, it) }
                }
            }
            .observeOn(uiScheduler)
            .subscribe({ (account, conversation) ->
                net.jami.utils.SkTrace.log { "SK-OPENDIAG shown conv=$tag +${System.currentTimeMillis() - tOpen} ms" }
                setConversation(account, conversation)
            }) { error: Throwable ->
                view?.goToHome()
                Log.e(TAG, "Error loading conversation", error)
            }
        )
    }

    override fun unbindView() {
        super.unbindView()
        mConversation = null
        mConversationUri = null
        mConversationDisposable?.let { conversationDisposable ->
            conversationDisposable.dispose()
            mConversationDisposable = null
        }
    }

    private fun setConversation(account: Account, conversation: Conversation) {
        if (mConversation == conversation) return
        Log.w(TAG, "setConversation ${conversation.uri}")
        mConversation = conversation
        // shiroikuma: local call recordings are not part of the history the daemon rebuilds, so put
        // them back each time the conversation is shown (idempotent, deduped by file path).
        conversationFacade.injectLocalRecordings(conversation)
        mConversationSubject.onNext(conversation)
        view?.let { initView(account, conversation, it) }
    }

    /** The other side of a one-to-one conversation and its dot: (raw id, status). An empty id for a
     *  group, where there is no single contact to dial. */
    private val mPeerStatus = BehaviorSubject.create<Pair<String, Contact.PresenceStatus>>()

    private fun peerStatusOf(c: ConversationItemViewModel): Pair<String, Contact.PresenceStatus> {
        val others = if (c.isGroup()) emptyList() else c.contacts.filter { !it.contact.isUser }
        val peer = if (others.size == 1) others[0].contact.uri.rawRingId else ""
        return Pair(peer, c.presenceStatus)
    }

    /**
     * While the conversation is on screen: a contact whose dot has stayed blue for two seconds —
     * announced, but with no channel to us — is asked for a channel once, silently. Blue then turns
     * yellow when the contact's device answers, instead of saying nothing about whether it would
     * (2026-11-29). Never for a red dot (nothing to dial) or a yellow one (nothing to do), and the
     * two seconds let the dot settle after the accounts wake.
     */
    private fun dialBluePeerOnce() {
        mVisibilityDisposable.add(mPeerStatus
            .distinctUntilChanged()
            .debounce(2, TimeUnit.SECONDS)
            // Blue, or red ONLY because a message to this contact is stuck: the watchdog paints
            // that dot red itself, and a stuck message must not switch off the dial that could
            // deliver it (2026-12-05: 47 minutes without one attempt).
            .filter { p -> p.first.isNotEmpty() && (p.second == Contact.PresenceStatus.AVAILABLE ||
                (p.second == Contact.PresenceStatus.OFFLINE && mConversation?.let {
                    net.jami.utils.PeerReachability.isUnreachable(it.accountId, p.first) } == true)) }
            .firstElement()
            .subscribe({ p ->
                mConversation?.let { accountService.dialPeer(it.accountId, p.first) }
            }) { e -> Log.w(TAG, "dialBluePeerOnce", e) })
    }

    /** True while messages that arrived off screen wait to be shown before they count as read. */
    private var mUnseenPending = false

    private fun readNow(conversation: Conversation, cancelNotification: Boolean) {
        mCompositeDisposable.add(Completable.fromAction {
            accountService.getAccount(conversation.accountId)?.let { account ->
                conversationFacade.readMessages(account, conversation, cancelNotification)}
        }
            .subscribeOn(Schedulers.computation())
            .subscribe())
    }

    /** The view reports that the newest message has been on screen, in front of the user. */
    fun latestSeen() {
        if (!mUnseenPending) return
        mUnseenPending = false
        val conversation = mConversation ?: return
        if (conversation.isVisible) readNow(conversation, !conversation.isBubble)
    }

    fun pause() {
        mUnseenPending = false
        mVisibilityDisposable.clear()
        mConversation?.isVisible = false
        mConversation?.isBubble = false
    }

    fun resume(isBubble: Boolean) {
        Log.w(TAG, "resume $mConversationUri")
        mVisibilityDisposable.clear()
        dialBluePeerOnce()
        mVisibilityDisposable.add(mConversationSubject
            .subscribe({ conversation: Conversation ->
                // What arrived while the conversation was not on screen is not read just because
                // the pane starts — on a two-pane screen the last conversation starts with the app,
                // which took the unread border off its row and told the sender "displayed" before
                // anything was seen (2026-12-01). The view reports when it has been shown.
                val unseen = if (isBubble) null else conversation.firstUnseenIncoming()?.messageId
                conversation.isVisible = true
                conversation.isBubble = isBubble
                val v = view
                if (unseen == null || v == null) {
                    readNow(conversation, !isBubble)
                } else {
                    mUnseenPending = true
                    conversationFacade.cancelTextNotification(conversation)
                    v.showUnseenFrom(unseen)
                }
            }) { e -> Log.e(TAG, "Error loading conversation", e) })
    }

    private fun initContact(account: Account, c: ConversationItemViewModel, view: ConversationView) {
        if (account.isJami) {
            Log.w(TAG, "initContact ${c.uri} mode: ${c.mode}")
            if (c.mode === Conversation.Mode.Syncing) {
                view.switchToSyncingView()
            } else if (c.isEnded) {
                val contactC = c.getContact()?.contact
                val canSwitch = !c.isGroup() && contactC?.conversationUri?.blockingFirst() != c.uri
                Log.w(TAG, "initContact switchToEndedView canSwitch=$canSwitch for ${c.uri}: isGroup=${c.isGroup()} conversationUri=${contactC?.conversationUri?.blockingFirst()}")
                view.switchToEndedView(canSwitch)
            } else if (c.mode == Conversation.Mode.Request) {
                val req = c.request
                if (req == null) {
                    view.switchToUnknownView()
                } else {
                    view.switchToIncomingTrustRequestView(if (c.isFeed()) c.title else c.uriTitle, req.mode)
                }
            } else if (c.isSwarm || account.isContact(c.uri)) {
                if ((c.mode == Conversation.Mode.OneToOne) && c.getContact()?.contact?.isBlocked == true) {
                    view.switchToBlockedView()
                } else
                    view.switchToConversationView()
            } else {
                val req = c.request
                if (req == null) {
                    view.switchToUnknownView()
                } else {
                    val displayName = req.profile?.blockingGet()?.displayName ?: c.uriTitle
                    view.switchToIncomingTrustRequestView(displayName, req.mode)
                }
            }
        } else {
            view.switchToConversationView()
        }
        view.displayContact(c)
    }

    private fun initView(account: Account, c: Conversation, view: ConversationView) {
        Log.w(TAG, "initView ${c.uri}")
        val disposable = mConversationDisposable?.apply { clear() } ?: CompositeDisposable().apply {
            mConversationDisposable = this
            mCompositeDisposable.add(this)
        }

        view.hideNumberSpinner()
        view.setDeliveryHint(DeliveryHint.NONE, 0)
        // This conversation's own copy of the dot: mPeerStatus outlives a change of conversation.
        val hintStatus = BehaviorSubject.create<Pair<String, Contact.PresenceStatus>>()
        disposable.add(c.permissions
            .startWithItem(emptySet())
            .observeOn(uiScheduler)
            .subscribe { this.view?.updateConversationPermissions() })
        disposable.add(c.mode
            .switchMap { mode: Conversation.Mode ->
                val showPresence = true // Reachability dot for every conversation (1:1 and groups).
                conversationFacade.observeConversation(account, c, showPresence)
                    .observeOn(uiScheduler)
                    .doOnNext { convViewModel ->
                        initContact(account, convViewModel, this.view!!)
                        mPeerStatus.onNext(peerStatusOf(convViewModel))
                        hintStatus.onNext(peerStatusOf(convViewModel))
                    }
            }
            .subscribe())
        // The line under the last outgoing message while its circle is still empty: what the dot
        // says, put into words, and for how long. A message normally leaves within a second, so
        // the line waits two before it appears — and goes at once when the message is delivered.
        disposable.add(Observable.combineLatest(
            hintStatus,
            Observable.merge(
                c.lastEventObservable.map { 0L },
                c.updatedElements.map { 0L },
                Observable.interval(20, TimeUnit.SECONDS)   // the minutes move on
            ).startWithItem(0L)
        ) { p, _ ->
            val e = c.lastUndeliveredOutgoing()
            if (e == null || p.first.isEmpty()) Pair(DeliveryHint.NONE, 0)
            else {
                val minutes = ((System.currentTimeMillis() - e.timestamp) / 60_000L).coerceIn(0L, 9_999L).toInt()
                Pair(when (p.second) {
                    Contact.PresenceStatus.CONNECTED -> DeliveryHint.SENDING
                    Contact.PresenceStatus.AVAILABLE -> DeliveryHint.WAITING_DEVICE
                    else -> DeliveryHint.UNREACHABLE
                }, minutes)
            }
        }
            .distinctUntilChanged()
            .switchMap { h ->
                if (h.first == DeliveryHint.NONE || h.second > 0) Observable.just(h)
                else Observable.just(h).delay(2, TimeUnit.SECONDS)
            }
            .distinctUntilChanged()
            .observeOn(uiScheduler)
            .subscribe({ h -> this.view?.setDeliveryHint(h.first, h.second) }) { e -> Log.w(TAG, "delivery hint", e) })
        disposable.add(Observable.combineLatest(hardwareService.connectivityState, accountService.getObservableAccount(account))
            { isConnected: Boolean, a: Account -> isConnected || a.isRegistered }
            .observeOn(uiScheduler)
            .subscribe { isOk: Boolean ->
                this.view?.let { v ->
                    if (!isOk) v.displayNetworkErrorPanel() else if (!account.isEnabled) {
                        v.displayAccountOfflineErrorPanel()
                    } else {
                        v.hideErrorPanel()
                    }
                }
            })

        disposable.add(c.contactUpdates
            .switchMap { contacts -> Observable.merge(contactService.observeLoadedContact(c.accountId, contacts, true)) }
            .observeOn(uiScheduler)
            .subscribe { contact: ContactViewModel -> this.view?.updateContact(contact) })
        // Atomically subscribe to the list and subsequent updates
        synchronized(c) {
            disposable.add(c.sortedHistory
                .observeOn(uiScheduler)
                .subscribe({ conversation -> this.view?.refreshView(conversation) })
                { e -> Log.e(TAG, "Can't update element", e) })

            disposable.add(c.cleared
                .observeOn(uiScheduler)
                .subscribe({ conversation -> this.view?.refreshView(conversation) })
                { e -> Log.e(TAG, "Can't update elements", e) })

            disposable.add(c.updatedElements
                .observeOn(uiScheduler)
                .subscribe({ elementTuple ->
                    val v = this.view ?: return@subscribe
                    when (elementTuple.second) {
                        ElementStatus.ADD -> v.addElement(elementTuple.first)
                        ElementStatus.UPDATE -> v.updateElement(elementTuple.first)
                        ElementStatus.REMOVE -> v.removeElement(elementTuple.first)
                    }
                }, { e: Throwable -> Log.e(TAG, "Can't update element", e) }))
        }

        if (showTypingIndicator()) {
            disposable.add(c.composingStatus
                .observeOn(uiScheduler)
                .subscribe { composingStatus: ComposingStatus -> this.view?.setComposingStatus(composingStatus) })
        }

        disposable.add(c.calls.switchMap { confList ->
            if (confList.isEmpty()) {
                Observable.just(confList to false)
            } else
                Observable.combineLatest(confList.map { it.hasVideo }) { args ->
                    for (item in args) {
                        if (item == true) return@combineLatest (confList to true)
                    }
                    confList to false
                }
        }
        .observeOn(uiScheduler)
        .subscribe( { (confList, hasVideo) ->
            view.displayOngoingCallPane(confList.isNotEmpty(), hasVideo)
        }) { e: Throwable -> Log.e(TAG, "conversation.calls subscription error", e) })

        disposable.add(c.getColor()
            .observeOn(uiScheduler)
            .subscribe({ integer: Int -> this.view?.setConversationColor(integer) }) { e: Throwable ->
                Log.e(TAG, "Can't update conversation color", e)
            })

        disposable.add(c.getSymbol()
            .observeOn(uiScheduler)
            .subscribe({ symbol: CharSequence -> this.view?.setConversationSymbol(symbol) }) { e: Throwable ->
                Log.e(TAG, "Can't update conversation color", e)
            })

        disposable.add(account.getLocationUpdates(c)
            .observeOn(uiScheduler)
            .subscribe {
                Log.e(TAG, "getLocationUpdates: update")
                this.view?.showMap(c.accountId, c.uri.uri, false)
            })
    }

    fun loadMore(onComplete: (() -> Unit)? = null) {
        val conversation = mConversation ?: return
        mConversationDisposable?.add(accountService.loadMore(conversation)
            .observeOn(uiScheduler)
            .subscribe({ onComplete?.invoke() }, { error ->
                Log.e(TAG, "Unable to load conversation history", error)
                view?.displayErrorToast(Error.GENERIC_ERROR)
                onComplete?.invoke()
            }))
    }

    fun scrollToMessage(messageId: String) {
        if(mConversation!!.getMessage(messageId) != null) {
            view?.scrollToMessage(messageId)
        } else {
            mConversationDisposable?.add(accountService.loadUntil(mConversation!!, until = messageId)
                .observeOn(uiScheduler)
                .subscribe({ _ -> this.view?.scrollToMessage(messageId) }, { error ->
                    Log.e(TAG, "Unable to load message $messageId", error)
                    view?.displayErrorToast(Error.GENERIC_ERROR)
                }))
        }
    }

    fun openContact() {
        mConversation?.let { conversation -> view?.goToDetailsActivity(conversation.accountId, conversation.uri) }
    }

    fun sendTextMessage(message: String?, replyTo: Interaction? = null) {
        val conversation = mConversation
        if (message.isNullOrEmpty() || conversation == null) {
            return
        }
        val conference = conversation.currentCall
        if (conversation.isSwarm || conference == null || !conference.isOnGoing) {
            mCompositeDisposable.add(conversationFacade.sendTextMessage(conversation, conversation.uri, message, replyTo?.messageId)
                .observeOn(uiScheduler)
                .subscribe({}, { reportMessagingError(it) }))
        } else {
            conversationFacade.sendTextMessage(conversation, conference, message)
        }
    }

    fun sendFile(file: File, replyTo: String? = null) {
        mCompositeDisposable.add(mConversationSubject.firstElement().subscribe({ conversation ->
            // A picked file must finish sending even if its composer is closed.
            conversationFacade.sendFile(conversation, conversation.uri, file, replyTo)
                .observeOn(uiScheduler)
                .subscribe({}, { error ->
                    reportMessagingError(error, Error.INVALID_FILE)
                })
        }, { error ->
            reportMessagingError(error, Error.INVALID_FILE)
        }))
    }

    private fun reportMessagingError(error: Throwable, fallback: Error = Error.GENERIC_ERROR) {
        Log.e(TAG, "Messaging action failed", error)
        view?.displayErrorToast(if (error is SecurityException) Error.PERMISSION_DENIED else fallback)
    }

    private fun performMessagingAction(action: () -> Unit) {
        mCompositeDisposable.add(Completable.fromAction(action)
            .observeOn(uiScheduler)
            .subscribe({}, { reportMessagingError(it) }))
    }

    fun canSendText(replyTo: String? = null): Boolean = mConversation?.canSendText(replyTo) == true

    fun canSendFile(replyTo: String? = null): Boolean = mConversation?.canSendFile(replyTo) == true

    fun hasPermission(permission: Conversation.Permission): Boolean = mConversation?.hasPermission(permission) == true

    fun canDeleteMessage(interaction: Interaction): Boolean = mConversation?.canDeleteMessage(interaction) == true

    fun canCall(): Boolean = mConversation?.canCall() == true

    fun canCreateDocument(): Boolean = mConversation?.canCreateDocument() == true

    val messagingPermissions: Observable<Set<String>>
        get() = mConversationSubject.switchMap { it.permissions.startWithItem(emptySet()) }

    /**
     * Gets the absolute path of the file dataTransfer and sends both the DataTransfer and the
     * found path to the ConversationView in order to start saving the file
     *
     * @param interaction an interaction representing a datat transfer
     */
    fun saveFile(interaction: Interaction) {
        val transfer = interaction as DataTransfer
        val fileAbsolutePath = deviceRuntimeService.getConversationPath(transfer).absolutePath
        view?.startSaveFile(transfer, fileAbsolutePath)
    }

    fun shareFile(file: DataTransfer) {
        val path = deviceRuntimeService.getConversationPath(file)
        view?.shareFile(path, file.displayName)
    }

    fun openFile(interaction: Interaction) {
        val file = interaction as DataTransfer
        val path = deviceRuntimeService.getConversationPath(file)
        view?.openFile(path, file.displayName)
    }

    fun acceptFile(transfer: DataTransfer) {
        val conversation = mConversation ?: return
        view?.acceptFile(conversation.accountId, mConversationUri ?: conversation.uri, transfer)
    }

    fun goToGroupCall(media: Boolean) {
        val conversation = mConversation ?: return
        if (!canCall()) {
            view?.displayErrorToast(Error.PERMISSION_DENIED)
            return
        }
        view?.goToGroupCall(conversation, conversation.uri, media)
    }

    fun goToSwarmCall(callHistory: CallHistory, withVideo: Boolean) {
        Log.w(TAG, "goToSwarmCall $callHistory")
        val conversation = mConversation ?: return
        if (!canCall()) {
            view?.displayErrorToast(Error.PERMISSION_DENIED)
            return
        }
        if (callHistory.confId == null || callHistory.hostUri == null || callHistory.hostDevice == null)
            goToGroupCall(withVideo)
        else
            view?.goToGroupCall(conversation, Uri.fromString("rdv:${conversation.uri.host}/${callHistory.hostUri}/${callHistory.hostDevice}/${callHistory.confId}"), withVideo)
    }

    fun deleteConversationItem(element: Interaction) {
        val conversation = mConversation ?: return
        performMessagingAction { conversationFacade.deleteConversationItem(conversation, element) }
    }

    fun deleteConversationFile(element: Interaction) {
        val conversation = mConversation ?: return
        if (element is DataTransfer)
            conversationFacade.deleteConversationFile(conversation, element)
    }

    fun startReplyTo(interaction: Interaction) {
        if (canSendText(interaction.messageId) || canSendFile(interaction.messageId))
            view?.startReplyTo(interaction)
        else
            view?.displayErrorToast(Error.PERMISSION_DENIED)
    }

    private fun sendTrustRequest() {
        val conversation = mConversation ?: return
        val contact = conversation.contact ?: return
        contact.status = Contact.Status.REQUEST_SENT
        vCardService.loadSmallVCardWithDefault(conversation.accountId, VCardService.MAX_SIZE_REQUEST)
            .subscribeOn(Schedulers.computation())
            .subscribe({ vCard -> accountService.sendTrustRequest(conversation, contact.uri, Blob.fromString(VCardUtils.vcardToString(vCard)))})
            { accountService.sendTrustRequest(conversation, contact.uri) }
    }

    fun clickOnGoingPane() {
        val conf = mConversation?.currentCall
        if (conf != null) {
            view?.goToCallActivity(conf.id, conf.hasActiveVideo())
        } else {
            view?.displayOngoingCallPane(false)
        }
    }

    /**
     * Navigates to the call activity with the specified camera option.
     *
     * @param withCamera Indicates whether the call should include camera functionality.
     */
    fun goToCall(withCamera: Boolean) {
        if (!canCall()) {
            view?.displayErrorToast(Error.PERMISSION_DENIED)
            return
        }
        // Check if the device has a camera or microphone
        if (!withCamera && !hardwareService.hasMicrophone()) {
            view!!.displayErrorToast(Error.NO_MICROPHONE)
            return
        }

        // Check if it's a group call
        if (isSwarmGroup()) {
            goToGroupCall(withCamera)
            return
        }

        // Get the conversation and navigate to the call activity
        mCompositeDisposable.add(mConversationSubject
            .firstElement()
            .subscribe { conversation: Conversation ->
                val view = view ?: return@subscribe
                val conf = conversation.currentCall
                if (conf != null && conf.participants.isNotEmpty()
                    && conf.participants[0].callStatus !== CallStatus.INACTIVE
                    && conf.participants[0].callStatus !== CallStatus.FAILURE) {
                    // Navigate to the call activity with the existing call
                    view.goToCallActivity(conf.id, conf.hasActiveVideo())
                } else {
                    // Navigate to the call activity with the conversation details
                    view.goToCallActivityWithResult(
                        conversation.accountId, conversation.uri,
                        conversation.contact!!.uri, withCamera
                    )
                }
            })
    }

    fun onBlockIncomingContactRequest() {
        mConversation?.let { conversation ->
            conversationFacade.blockConversation(conversation.accountId, conversation.uri)
            conversationFacade.discardRequest(conversation.accountId, conversation.uri)
        }
        view?.goToHome()
    }

    fun onRefuseIncomingContactRequest() {
        mConversation?.let { conversation ->
            conversationFacade.discardRequest(conversation.accountId, conversation.uri)
        }
        view?.goToHome()
    }

    fun onAcceptIncomingContactRequest() {
        mConversation?.let { conversation ->
            conversationFacade.acceptRequest(conversation)
            if (!conversation.isSwarm)
                view?.switchToConversationView()
        }
    }

    fun onAddContact() {
        sendTrustRequest()
        view?.switchToConversationView()
    }

    fun noSpaceLeft() {
        Log.e(TAG, "configureForFileInfoTextMessage: no space left on device")
        view?.displayErrorToast(Error.NO_SPACE_LEFT)
    }

    fun cameraPermissionChanged(isGranted: Boolean) {
        if (isGranted && hardwareService.isVideoAvailable) {
            hardwareService.initVideo()
                .onErrorComplete()
                .subscribe()
        }
    }

    fun shareLocation() {
        mCompositeDisposable.add(mConversationSubject.firstElement()
            .subscribe { conversation -> view?.startShareLocation(conversation.accountId, conversation.uri.uri) })
    }

    fun showExtensionListHandlers() {
        view?.showExtensionListHandlers(mConversation!!.accountId, mConversationUri!!.uri)
    }

    val path: Pair<String, Uri>
        get() = Pair(mConversation!!.accountId, mConversationUri!!)

    fun onComposingChanged(hasMessage: Boolean) {
        if (showTypingIndicator()) {
            mConversation?.let { conversation ->
                conversationFacade.setIsComposing(conversation.accountId, conversation.uri, hasMessage)
            }
        }
    }

    fun isGroup() = mConversation?.isGroup() ?: false

    private fun isSwarmGroup() = mConversation?.isSwarmGroup() ?: false

    private fun showTypingIndicator(): Boolean {
        return preferencesService.settings.enableTypingIndicator
    }


    fun setSearchQuery(query: String) {
        searchQuerySubject?.onNext(query)
    }

    fun startSearch() {
        if (searchQuerySubject == null) {
            val conversation = mConversation ?: return
            mCompositeDisposable.add(PublishSubject.create<String>()
                .apply { searchQuerySubject = this }
                .switchMap { accountService.searchConversation(conversation.accountId, conversation.uri, it) }
                .observeOn(uiScheduler)
                .subscribe { view?.addSearchResults(it.results) })
        }
    }

    fun stopSearch() {
        searchQuerySubject?.let {
            it.onComplete()
            searchQuerySubject = null
        }
    }

    fun sendReaction(interaction: Interaction, text: CharSequence) {
        val conversation = mConversation ?: return
        val messageId = interaction.messageId ?: return
        performMessagingAction {
            accountService.sendConversationReaction(conversation.accountId, conversation.uri, text.toString(), messageId)
        }
    }

    fun shareText(interaction: TextMessage) {
        view?.shareText(interaction.body ?: return)
    }

    /**
     * Remove the reaction (emoji)
     * @param reactionToRemove
     */
    fun removeReaction(reactionToRemove: Interaction) {
        val conversation = mConversation ?: return
        performMessagingAction {
            accountService.editConversationMessage(
                conversation.accountId, conversation.uri, "", reactionToRemove.messageId!!
            )
        }
    }

    fun editMessage(accountId: String, conversationUri: Uri, messageId: String, newMessage: String) {
        val message = mConversation?.getMessage(messageId)
        if (message?.body != newMessage)
            performMessagingAction { accountService.editConversationMessage(accountId, conversationUri, newMessage, messageId) }
    }

    fun deleteConversation() {
        val conversation = mConversation ?: return
        mCompositeDisposable.add(conversationFacade.removeConversation(conversation.accountId, conversation.uri, true)
            .observeOn(uiScheduler)
            .subscribe({
                view?.goToHome()
            }, { error ->
                Log.e(TAG, "Error removing conversation", error)
                view?.displayErrorToast(Error.INVALID_FILE)
            }))
    }

    fun switchConversation() {
        val conversation = mConversation ?: return
        val contact = conversation.contact ?: return
        val uri = contact.conversationUri.blockingFirst()
        view?.openConversation(conversation.accountId, uri)
    }

    companion object {
        private val TAG = ConversationPresenter::class.simpleName!!
    }
}