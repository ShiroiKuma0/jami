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
package cx.ring.service

import android.app.Notification
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.net.*
import android.net.ConnectivityManager.NetworkCallback
import android.os.*
import android.provider.ContactsContract
import android.util.Log
import androidx.core.app.RemoteInput
import cx.ring.BuildConfig
import cx.ring.application.JamiApplication
import cx.ring.backup.RuntimeServiceGuard
import cx.ring.client.CallActivity
import cx.ring.client.ConversationActivity
import cx.ring.utils.ConversationPath
import dagger.hilt.android.AndroidEntryPoint
import io.reactivex.rxjava3.disposables.CompositeDisposable
import net.jami.model.Conversation
import net.jami.model.Settings
import net.jami.services.*
import java.net.InetAddress
import javax.inject.Inject
import javax.inject.Singleton


@AndroidEntryPoint
class DRingService : Service() {
    private val contactContentObserver = ContactsContentObserver()

    @Inject
    @Singleton
    lateinit var mDaemonService: DaemonService

    @Inject
    @Singleton
    lateinit var mCallService: CallService

    @Inject
    @Singleton
    lateinit var mAccountService: AccountService

    @Inject
    @Singleton
    lateinit var mHardwareService: HardwareService

    @Inject
    @Singleton
    lateinit var mHistoryService: HistoryService

    @Inject
    @Singleton
    lateinit var mDeviceRuntimeService: DeviceRuntimeService

    @Inject
    @Singleton
    lateinit var mNotificationService: NotificationService

    @Inject
    @Singleton
    lateinit var mContactService: ContactService

    @Inject
    @Singleton
    lateinit var mPreferencesService: PreferencesService

    @Inject
    @Singleton
    lateinit var mConversationFacade: ConversationFacade

    private val mHandler = Handler(Looper.myLooper()!!)
    private val mDisposableBag = CompositeDisposable()
    private val mConnectivityChecker = Runnable { updateConnectivityState() }
    private var networkDeactivationScheduled = false
    private val mDeactivateAfterNetworkLoss = Runnable {
        networkDeactivationScheduled = false
        if (mDaemonService.isStarted && !mPreferencesService.hasNetworkConnected())
            mAccountService.setAccountsActive(false)
    }

    // --- Connectivity resilience: survive network-change signals + reconnect when stale ---
    private var mLastNetworkKey: String? = null
    /** False until the first default-network report of this process. That first report has no
     *  previous path to differ from; it is where the daemon is starting up anyway. */
    private var mNetworkSeen = false
    private var mNetworkPathChanged = false
    private var mLastForceReconnect = 0L
    private val mNetworkSettleRunnable = Runnable { onNetworkSettled() }
    private val mForceReconnectRunnable = Runnable {
        if (mCallService.hasActiveCall()) {
            Log.w(TAG, "skip force-reconnect: active call")
            return@Runnable
        }
        val now = SystemClock.elapsedRealtime()
        if (now - mLastForceReconnect < FORCE_RECONNECT_MIN_INTERVAL_MS) {
            Log.w(TAG, "skip force-reconnect: backoff")
            return@Runnable
        }
        mLastForceReconnect = now
        mAccountService.reconnectStaleAccounts(true)
    }
    private val mWatchdogRunnable = object : Runnable {
        override fun run() {
            runStaleWatchdog()
            mHandler.postDelayed(this, WATCHDOG_INTERVAL_MS)
        }
    }
    // Online-recovery watchdog: detects the DHT-proxy wedge (proxy on → connection-setup signaling
    // dead → external strands) and recovers by dropping to the full DHT. Own cadence (the configurable
    // tick), guarded against running during a call (the recovery toggles proxy).
    private val mOnlineRecoveryRunnable = object : Runnable {
        override fun run() {
            if (!mCallService.hasActiveCall())
                cx.ring.utils.ConnectionWatchdog.tick(this@DRingService, mAccountService)
            mHandler.postDelayed(this, cx.ring.utils.UiPrefs.getRecoveryTickMinutes(this@DRingService) * 60_000L)
        }
    }

    private val monitor = object : NetworkCallback() {
        private var defaultNetwork: Network? = null
        private var defaultAddresses: Set<InetAddress> = emptySet()

        fun enable(context: Context) {
            val connectivityManager = context.getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager?
            try {
                // Track the *default* network — the transport this app actually egresses
                // on (for a VPN-excluded app, the underlying physical network). This is
                // what lets us notice the path moving *under* an active VPN/WireGuard
                // tunnel, which onAvailable alone never reported.
                connectivityManager?.registerDefaultNetworkCallback(this, mHandler)
            } catch (e: Exception) {
                Log.e(TAG, "Can't register network callback", e)
            }
        }

        fun disable(context: Context) {
            val connectivityManager =
                context.getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager?
            try {
                connectivityManager?.unregisterNetworkCallback(this)
            } catch (e: Exception) {
                Log.w(TAG, "Can't unregister network callback", e)
            }
        }

        override fun onAvailable(network: Network) {
            Log.w(TAG, "net onAvailable $network")
            if (defaultNetwork != network) {
                Log.i(TAG, "Default network changed to $network")
                defaultNetwork = network
                defaultAddresses = emptySet()
            }
            // A network is back: keep the accounts active while its link
            // properties are reported.
            cancelNetworkDeactivation()
            onNetworkChanged(network)
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            onNetworkChanged(network, linkProperties.interfaceName)
            if (network != defaultNetwork || !isRunning) return
            val addresses = linkProperties.linkAddresses.map { it.address }.toSet()
            if (addresses.isEmpty() || addresses == defaultAddresses) return
            defaultAddresses = addresses
            // The default network's addresses changed: tell the daemon so ongoing calls move
            // to the new path (upstream's handover). Account reconnects stay on our debounce.
            updateConnectivityState(true)
            if (mDaemonService.isStarted)
                mHardwareService.networkInterfaceChanged()
        }

        override fun onLost(network: Network) {
            Log.w(TAG, "net onLost $network")
            if (network == defaultNetwork) {
                defaultNetwork = null
                defaultAddresses = emptySet()
            }
            // Debounced rather than upstream's immediate updateConnectivityState(false): a
            // Wi-Fi<->cellular switch reports onLost just before onAvailable, and the settle
            // still goes through updateConnectivityState(), so the 20 s in-call grace applies.
            mLastNetworkKey = null
            scheduleNetworkSettle()
        }
    }

    private val receiver: BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val action = intent.action
            if (action == null) {
                Log.w(TAG, "onReceive: received a null action on broadcast receiver")
                return
            }
            Log.d(TAG, "receiver.onReceive: $action")
            when (action) {
                ConnectivityManager.CONNECTIVITY_ACTION -> {
                    updateConnectivityState()
                }
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
                    mConnectivityChecker.run()
                    mHandler.postDelayed(mConnectivityChecker, 100)
                }
                Intent.ACTION_SCREEN_ON -> {
                    runStaleWatchdog()
                }
            }
        }
    }

    override fun onCreate() {
        if (!RuntimeServiceGuard.canInitialize(this)) return
        super.onCreate()
        Log.i(TAG, "onCreate")
        isRunning = true
        if (mDeviceRuntimeService.hasContactPermission()) {
            contentResolver.registerContentObserver(ContactsContract.Contacts.CONTENT_URI, true, contactContentObserver)
        }
        val intentFilter = IntentFilter().apply {
            addAction(ConnectivityManager.CONNECTIVITY_ACTION)
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        registerReceiver(receiver, intentFilter)
        updateConnectivityState()
        mDisposableBag.add(mPreferencesService.settingsSubject.subscribe { settings: Settings ->
            showSystemNotification(settings)
        })
        monitor.enable(this)
        mHandler.postDelayed(mWatchdogRunnable, WATCHDOG_INTERVAL_MS)
        mHandler.postDelayed(mOnlineRecoveryRunnable,
            cx.ring.utils.UiPrefs.getRecoveryTickMinutes(this) * 60_000L)
        // Error-storm monitor: reacts to daemon link-death bursts within seconds,
        // instead of waiting for the next recovery tick.
        cx.ring.utils.LogStormMonitor.onStorm = { lines ->
            cx.ring.utils.ConnectionWatchdog.onErrorStorm(this, mAccountService, lines)
        }
        cx.ring.utils.LogStormMonitor.start()
        JamiApplication.instance!!.apply {
            bindDaemon()
            bootstrapDaemon()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (!::mDaemonService.isInitialized) return
        Log.i(TAG, "onDestroy()")
        unregisterReceiver(receiver)
        contentResolver.unregisterContentObserver(contactContentObserver)
        monitor.disable(this)
        mHandler.removeCallbacks(mWatchdogRunnable)
        mHandler.removeCallbacks(mOnlineRecoveryRunnable)
        mHandler.removeCallbacks(mNetworkSettleRunnable)
        mHandler.removeCallbacks(mForceReconnectRunnable)
        cancelNetworkDeactivation()
        mHandler.removeCallbacks(mConnectivityChecker)
        mHardwareService.unregisterCameraDetectionCallback()
        mDisposableBag.clear()
        isRunning = false
    }

    private fun showSystemNotification(settings: Settings) {
        try {
            if (settings.enablePermanentService) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    startForeground(NOTIFICATION_ID, mNotificationService.serviceNotification as Notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING)
                } else {
                    startForeground(NOTIFICATION_ID, mNotificationService.serviceNotification as Notification)
                }
            } else {
                stopForeground(STOP_FOREGROUND_REMOVE)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Can't start or stop foreground service: ${e.message}")
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (e: Exception) {
            Log.e(TAG, "Can't start or stop foreground service: ${e.message}")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!::mDaemonService.isInitialized || !RuntimeServiceGuard.canInitialize(this)) {
            return RuntimeServiceGuard.rejectStart(this, startId)
        }
        // Log.i(TAG, "onStartCommand ${intent?.action} $flags $startId");
        if (intent != null) {
            parseIntent(intent)
        }
        return START_STICKY /* started and stopped explicitly */
    }

    private val binder: IBinder = Binder()
    override fun onBind(intent: Intent): IBinder? {
        if (!::mDaemonService.isInitialized || !RuntimeServiceGuard.canInitialize(this)) return null
        return binder
    }

    /* ************************************
     *
     * Implement public interface for the service
     *
     * *********************************
     */
    private fun updateConnectivityState() {
        updateConnectivityState(mPreferencesService.hasNetworkConnected())
    }

    private fun cancelNetworkDeactivation() {
        mHandler.removeCallbacks(mDeactivateAfterNetworkLoss)
        networkDeactivationScheduled = false
    }

    private fun updateConnectivityState(isConnected: Boolean) {
        if (mDaemonService.isStarted) {
            if (isConnected) {
                cancelNetworkDeactivation()
                mAccountService.setAccountsActive(true)
            } else if (mCallService.hasActiveCalls()) {
                if (!networkDeactivationScheduled) {
                    networkDeactivationScheduled = true
                    mHandler.postDelayed(mDeactivateAfterNetworkLoss, CALL_RECOVERY_TIMEOUT_MS)
                }
            } else {
                cancelNetworkDeactivation()
                mAccountService.setAccountsActive(false)
            }
            mHardwareService.connectivityChanged(isConnected)
            // Upstream 6ae921cb9's hook: re-arm the background deactivation after a change.
            JamiApplication.instance?.notifyNetworkConnectivityChanged()
        }
    }

    /**
     * Called from the default-network callback. Builds a stable identity for the
     * current network path (network handle + interface name); a change means the
     * transport actually moved (Wi-Fi↔cell, roaming, or the path under a VPN/
     * WireGuard tunnel changing) and existing peer/swarm connections are now dead.
     * Coalesces bursts of callbacks via [scheduleNetworkSettle].
     */
    private fun onNetworkChanged(network: Network, iface: String? = null) {
        val name = iface ?: try {
            (getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager?)
                ?.getLinkProperties(network)?.interfaceName
        } catch (e: Exception) { null }
        val key = "$network/${name ?: "?"}"
        if (key == mLastNetworkKey) return  // no real path change (capability/keepalive churn)
        if (!mNetworkSeen) {
            // The FIRST report after a process start is not a path change (2026-11-23). It used to
            // count as one, because mLastNetworkKey starts out null — so about six seconds into every
            // start, each full-DHT account was unregistered and registered again, on connections the
            // daemon had only just begun to build. Measured on a relay phone: a bridge answer began
            // dialling its peer 60 ms before that teardown destroyed the dial. An onLost resets the
            // key to null as well, but by then mNetworkSeen is true and the next report counts.
            mNetworkSeen = true
            mLastNetworkKey = key
            Log.w(TAG, "first network report: $key (not a path change)")
            scheduleNetworkSettle()
            return
        }
        Log.w(TAG, "network path changed: $mLastNetworkKey -> $key")
        mLastNetworkKey = key
        mNetworkPathChanged = true
        scheduleNetworkSettle()
    }

    private fun scheduleNetworkSettle() {
        mHandler.removeCallbacks(mNetworkSettleRunnable)
        mHandler.postDelayed(mNetworkSettleRunnable, NETWORK_DEBOUNCE_MS)
    }

    /**
     * Runs once the network has stopped flapping. Pushes current connectivity to
     * the daemon, and — if the transport path actually moved — force-reconnects
     * stale accounts so swarms rebuild instead of sitting dead until a manual toggle.
     */
    private fun onNetworkSettled() {
        val connected = mPreferencesService.hasNetworkConnected()
        val pathChanged = mNetworkPathChanged
        mNetworkPathChanged = false
        Log.w(TAG, "onNetworkSettled connected=$connected pathChanged=$pathChanged")
        updateConnectivityState(connected)
        if (connected && pathChanged) {
            // Let the daemon settle on the new path, then replay the manual toggle.
            mHandler.removeCallbacks(mForceReconnectRunnable)
            mHandler.postDelayed(mForceReconnectRunnable, TRANSITION_RECONNECT_DELAY_MS)
            // A new path is the only moment UDP-blocking can actually change, so re-test transport
            // egress here rather than on a timer. Advisory only — it feeds the monitor's Transport
            // row and notifies on a transition into hostility; it never switches DHT mode.
            cx.ring.utils.ConnectionWatchdog.onNetworkChanged(this)
            cx.ring.utils.ConnectionWatchdog.dialAfterNetworkChange(this, mAccountService)
        }
    }

    /**
     * Periodic + screen-on safety net: re-register any account that has drifted out
     * of REGISTERED while the network is up (catches silent stalls with no further
     * network-change signal).
     */
    private fun runStaleWatchdog() {
        if (!mDaemonService.isStarted) return
        if (!mPreferencesService.hasNetworkConnected()) return
        if (mCallService.hasActiveCall()) return
        // Don't pile onto a transport-change reconnect that just ran — let it settle.
        if (SystemClock.elapsedRealtime() - mLastForceReconnect < FORCE_RECONNECT_MIN_INTERVAL_MS) return
        mAccountService.reconnectStaleAccounts(false)
    }

    private fun parseIntent(intent: Intent) {
        val action = intent.action ?: return
        val extras = intent.extras
        when (action) {
            ACTION_TRUST_REQUEST_ACCEPT, ACTION_TRUST_REQUEST_REFUSE, ACTION_TRUST_REQUEST_BLOCK ->
                handleTrustRequestAction(intent.data, action)
            ACTION_CALL_ACCEPT, ACTION_CALL_REFUSE, ACTION_CALL_END -> extras?.let {
                handleCallAction(action, it)
            }
            ACTION_CONV_READ, ACTION_CONV_ACCEPT, ACTION_CONV_DISMISS, ACTION_CONV_REPLY_INLINE ->
                handleConvAction(intent, action, extras)
            ACTION_AUTOMATION_SEND -> handleAutomationSend(intent)
            ACTION_CALL_REFUSE_WITH_MESSAGE -> handleRefuseWithMessage(intent)
            ACTION_FILE_ACCEPT, ACTION_FILE_CANCEL -> extras?.let {
                handleFileAction(intent.data, action, it)
            }
        }
    }

    private fun handleFileAction(uri: Uri?, action: String, extras: Bundle) {
        Log.w(TAG, "handleFileAction $extras")
        val messageId = extras.getString(KEY_MESSAGE_ID)
        val id = extras.getString(KEY_TRANSFER_ID)!!
        val path = ConversationPath.fromUri(uri)!!
        if (action == ACTION_FILE_ACCEPT) {
            mNotificationService.removeTransferNotification(path.accountId, path.conversationUri, id)
            mAccountService.acceptFileTransfer(path.accountId, path.conversationUri, messageId, id)
        } else if (action == ACTION_FILE_CANCEL) {
            mConversationFacade.cancelFileTransfer(path.accountId, path.conversationUri, messageId, id)
        }
    }

    /**
     * Headless send for the external-automation surface ([cx.ring.automation.AutomationActivity]).
     * Same proven path as [ACTION_CONV_REPLY_INLINE], but the message text rides in a plain
     * [KEY_TEXT_REPLY] extra instead of a RemoteInput. Authorization is enforced upstream in the
     * exported activity; by the time we get here the request is already vetted. The Rx chain waits
     * on account load (via startConversation), so a cold-process start works.
     */
    private fun handleAutomationSend(intent: Intent) {
        val path = ConversationPath.fromIntent(intent) ?: return
        if (path.conversationId.isEmpty()) return
        val message = intent.getStringExtra(KEY_TEXT_REPLY)?.takeIf { it.isNotEmpty() } ?: return
        val uri = path.conversationUri
        mDisposableBag.add(mConversationFacade.startConversation(path.accountId, uri)
            .flatMapCompletable { c: Conversation ->
                mConversationFacade.sendTextMessage(c, uri, message)
                    .doOnComplete { mNotificationService.showTextNotification(c) }
            }
            .subscribe({ Log.i(TAG, "automation send ok -> ${path.accountId}") },
                { e -> Log.w(TAG, "automation send failed", e) }))
    }

    /**
     * shiroikuma: decline a ringing call and send the caller a message into their own chat — the
     * one path for both the call screen and the notification's Message action. The conversation
     * rides in the intent (resolved by CallPresenter.resolveDeclineTarget while the call still
     * existed); the call object is only a fallback. The send chain is the proven automation/inline-
     * reply one, and it lives here so it survives the call screen closing. A call declined this way
     * raises no missed-call notification — the sent message in the chat is the record.
     */
    private fun handleRefuseWithMessage(intent: Intent) {
        val extras = intent.extras ?: return
        val callId = extras.getString(NotificationService.KEY_CALL_ID)?.takeIf { it.isNotEmpty() } ?: return
        val accountId = extras.getString(ConversationPath.KEY_ACCOUNT_ID)?.takeIf { it.isNotEmpty() } ?: return
        val message = extras.getString(KEY_TEXT_REPLY)?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val target = extras.getString(ConversationPath.KEY_CONVERSATION_URI)?.takeIf { it.isNotEmpty() }
            ?.let { net.jami.model.Uri.fromString(it) }
            ?: mCallService.getCallById(callId)?.let { call ->
                call.conversationUri ?: call.contact?.conversationUri?.blockingFirst()
            }
        cx.ring.services.NotificationServiceImpl.declinedWithMessage.add(callId)
        mCallService.refuse(accountId, callId)
        mHardwareService.closeAudioState()
        if (target == null) {
            Log.w(TAG, "decline with message: no conversation for the call, message not sent")
            return
        }
        mDisposableBag.add(mConversationFacade.startConversation(accountId, target)
            .flatMapCompletable { c: Conversation -> mConversationFacade.sendTextMessage(c, target, message) }
            .subscribe({ Log.i(TAG, "decline with message: sent") },
                { e -> Log.w(TAG, "decline with message: send failed", e) }))
    }

    private fun handleTrustRequestAction(uri: Uri?, action: String) {
        ConversationPath.fromUri(uri)?.let { path ->
            mNotificationService.cancelTrustRequestNotification(path.accountId)
            when (action) {
                ACTION_TRUST_REQUEST_ACCEPT -> mConversationFacade.startConversation(path.accountId, path.conversationUri).subscribe({ request ->
                    mConversationFacade.acceptRequest(request)
                }) {
                    mAccountService.acceptTrustRequest(path.accountId, path.conversationUri)
                }
                ACTION_TRUST_REQUEST_REFUSE -> mConversationFacade.discardRequest(path.accountId, path.conversationUri)
                ACTION_TRUST_REQUEST_BLOCK -> {
                    mConversationFacade.blockConversation(path.accountId, path.conversationUri)
                    mConversationFacade.discardRequest(path.accountId, path.conversationUri)
                }
                else -> {}
            }
        }
    }

    private fun handleCallAction(action: String, extras: Bundle) {
        val callId = extras.getString(NotificationService.KEY_CALL_ID) ?: return
        val accountId = extras.getString(ConversationPath.KEY_ACCOUNT_ID) ?: return
        if (callId.isEmpty() || accountId.isEmpty()) {
            return
        }
        when (action) {
            ACTION_CALL_ACCEPT -> {
                startActivity(Intent(ACTION_CALL_ACCEPT)
                        .putExtras(extras)
                        .setClass(applicationContext, CallActivity::class.java)
                        .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            ACTION_CALL_REFUSE -> {
                mCallService.refuse(accountId, callId)
                mHardwareService.closeAudioState()
            }
            ACTION_CALL_END -> {
                mCallService.hangUpAny(accountId, callId)
                mHardwareService.closeAudioState()
            }
        }
    }

    private fun handleConvAction(intent: Intent, action: String, extras: Bundle?) {
        val path = ConversationPath.fromIntent(intent)
        if (path == null || path.conversationId.isEmpty()) {
            return
        }
        when (action) {
            ACTION_CONV_READ -> mConversationFacade.readMessages(path.accountId, path.conversationUri)
            ACTION_CONV_DISMISS -> {
                extras?.getString(KEY_MESSAGE_ID)?.let { messageId ->
                    mConversationFacade.messageNotified(path.accountId, path.conversationUri, messageId)
                }
            }
            ACTION_CONV_REPLY_INLINE -> {
                val remoteInput = RemoteInput.getResultsFromIntent(intent)
                if (remoteInput != null) {
                    val reply = remoteInput.getCharSequence(KEY_TEXT_REPLY)
                    if (!reply.isNullOrEmpty()) {
                        val uri = path.conversationUri
                        val message = reply.toString()
                        mConversationFacade.startConversation(path.accountId, uri)
                            .flatMapCompletable { c: Conversation ->
                                mConversationFacade.sendTextMessage(c, uri, message)
                                    .doOnComplete { mNotificationService.showTextNotification(c)}
                            }
                            .subscribe()
                    }
                }
            }
            ACTION_CONV_ACCEPT -> startActivity(Intent(Intent.ACTION_VIEW, path.toUri(), applicationContext, ConversationActivity::class.java)
                .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            else -> {
            }
        }
    }

    fun refreshContacts() {
        if (mAccountService.currentAccount == null) {
            return
        }
        mContactService.loadContacts(
            mAccountService.hasJamiAccount(),
            mAccountService.hasSipAccount(),
            mAccountService.currentAccount
        )
    }

    private class ContactsContentObserver internal constructor() : ContentObserver(null) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            super.onChange(selfChange, uri)
            //mContactService.loadContacts(mAccountService.hasRingAccount(), mAccountService.hasSipAccount(), mAccountService.getCurrentAccount());
        }
    }

    companion object {
        private val TAG = DRingService::class.java.simpleName

        // Connectivity resilience tuning.
        private const val NETWORK_DEBOUNCE_MS = 1500L            // coalesce callback bursts
        private const val TRANSITION_RECONNECT_DELAY_MS = 4000L  // settle on new path before re-register
        private const val FORCE_RECONNECT_MIN_INTERVAL_MS = 20_000L // backoff against flapping
        private const val WATCHDOG_INTERVAL_MS = 90_000L         // periodic stale-account safety net
        const val ACTION_TRUST_REQUEST_ACCEPT = BuildConfig.APPLICATION_ID + ".action.TRUST_REQUEST_ACCEPT"
        const val ACTION_TRUST_REQUEST_REFUSE = BuildConfig.APPLICATION_ID + ".action.TRUST_REQUEST_REFUSE"
        const val ACTION_TRUST_REQUEST_BLOCK = BuildConfig.APPLICATION_ID + ".action.TRUST_REQUEST_BLOCK"
        const val ACTION_CALL_ACCEPT = BuildConfig.APPLICATION_ID + ".action.CALL_ACCEPT"
        const val ACTION_CALL_REFUSE = BuildConfig.APPLICATION_ID + ".action.CALL_REFUSE"
        const val ACTION_CALL_END = BuildConfig.APPLICATION_ID + ".action.CALL_END"
        /** shiroikuma: refuse + send [KEY_TEXT_REPLY] to the caller's conversation. */
        const val ACTION_CALL_REFUSE_WITH_MESSAGE = BuildConfig.APPLICATION_ID + ".action.CALL_REFUSE_WITH_MESSAGE"
        /** shiroikuma: open the call screen straight onto the decline-message picker. */
        const val ACTION_CALL_DECLINE_MESSAGE = BuildConfig.APPLICATION_ID + ".action.CALL_DECLINE_MESSAGE"
        const val ACTION_CONV_READ = BuildConfig.APPLICATION_ID + ".action.CONV_READ"
        const val ACTION_CONV_DISMISS = BuildConfig.APPLICATION_ID + ".action.CONV_DISMISS"
        const val ACTION_CONV_ACCEPT = BuildConfig.APPLICATION_ID + ".action.CONV_ACCEPT"
        const val ACTION_CONV_REPLY_INLINE = BuildConfig.APPLICATION_ID + ".action.CONV_REPLY"
        const val ACTION_AUTOMATION_SEND = BuildConfig.APPLICATION_ID + ".action.AUTOMATION_SEND"
        const val ACTION_FILE_ACCEPT = BuildConfig.APPLICATION_ID + ".action.FILE_ACCEPT"
        const val ACTION_FILE_CANCEL = BuildConfig.APPLICATION_ID + ".action.FILE_CANCEL"
        const val KEY_MESSAGE_ID = "messageId"
        const val KEY_TRANSFER_ID = "transferId"
        const val KEY_TEXT_REPLY = "textReply"
        private const val NOTIFICATION_ID = 1
        private const val CALL_RECOVERY_TIMEOUT_MS = 20_000L
        var isRunning = false
    }
}