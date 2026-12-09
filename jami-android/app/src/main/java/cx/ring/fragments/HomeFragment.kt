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
package cx.ring.fragments

import android.app.SearchManager
import android.content.ComponentName
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import cx.ring.service.LocationSharingService
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.util.Log
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import cx.ring.utils.Flash
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.content.res.AppCompatResources
import androidx.appcompat.widget.SearchView
import androidx.appcompat.app.AlertDialog
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnLayout
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.core.widget.addTextChangedListener
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.recyclerview.widget.RecyclerView
import androidx.transition.AutoTransition
import androidx.transition.ChangeBounds
import androidx.transition.Fade
import androidx.transition.Slide
import androidx.transition.TransitionManager
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.appbar.AppBarLayout.Behavior.DragCallback
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import cx.ring.R
import cx.ring.account.AccountWizardActivity
import cx.ring.adapters.SmartListAdapter
import cx.ring.client.AccountAdapter
import cx.ring.client.HomeActivity
import cx.ring.client.showCreateContactListDialog
import cx.ring.mvp.BaseSupportFragment
import cx.ring.utils.BitmapUtils
import cx.ring.utils.DeviceUtils
import cx.ring.viewholders.SmartListViewHolder
import cx.ring.views.AvatarDrawable
import cx.ring.views.ConversationFilterChips
import dagger.hilt.android.AndroidEntryPoint
import io.reactivex.rxjava3.android.schedulers.AndroidSchedulers
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.disposables.CompositeDisposable
import io.reactivex.rxjava3.subjects.BehaviorSubject
import net.jami.home.HomePresenter
import net.jami.home.HomeView
import net.jami.model.Account
import net.jami.model.AccountConfig
import net.jami.model.Conversation
import net.jami.services.AccountService
import net.jami.services.ConversationFacade
import net.jami.smartlist.ConversationFilter
import net.jami.smartlist.ConversationItemViewModel
import java.util.concurrent.TimeUnit
import java.text.NumberFormat
import javax.inject.Inject
import com.google.android.material.search.SearchView.TransitionState
import com.google.android.material.shape.MaterialShapeDrawable
import cx.ring.databinding.FragHomeBinding
import cx.ring.utils.ActionHelper.openJamiDonateWebPage
import io.reactivex.rxjava3.disposables.Disposable
import net.jami.model.Uri
import net.jami.services.NotificationService
import cx.ring.utils.showThemed

@AndroidEntryPoint
class HomeFragment: BaseSupportFragment<HomePresenter, HomeView>(),
    SearchView.OnQueryTextListener, HomeView {

    private var mBinding: FragHomeBinding? = null
    private var mSmartListFragment: SmartListFragment? = null

    fun refreshSmartListTheme() {
        mSmartListFragment?.refreshTheme()
        mBinding?.invitationCard?.let { cx.ring.utils.InviteTheme.applyCard(it) }
    }
    private val mDisposable = CompositeDisposable()
    private var mSearchView: SearchView? = null
    private var searchDisposable: Disposable? = null
    private var searchAdapter: SmartListAdapter? = null
    private var pendingAdapter: SmartListAdapter? = null
    private var pendingRequests = emptyList<Conversation>()
    private var pendingFeeds = false
    private val conversationFilter = BehaviorSubject.createDefault<ConversationFilter>(ConversationFilter.All)
    private var filterChips: ConversationFilterChips? = null
    private var newListDialog: AlertDialog? = null
    private val querySubject = BehaviorSubject.createDefault("")
    private val debouncedQuery = querySubject.debounce { item ->
        if (item.isEmpty()) Observable.empty()
        else Observable.timer(350, TimeUnit.MILLISECONDS)
    }.distinctUntilChanged()

    @Inject
    lateinit var mAccountService: AccountService

    @Inject
    lateinit var mConversationFacade: ConversationFacade

    @Inject
    lateinit var mContactService: net.jami.services.ContactService

    /** Loaded per-account data for the foldable Connection-status dialog (mirrors the monitor). */
    private data class DlgAcct(
        val ac: AccountService.AccountConnections,
        val peers: List<Pair<net.jami.model.ContactViewModel, List<AccountService.DeviceConnection>>>)

    private val filterBackPressedCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            // Home stays started behind the conversation pane and settings.
            if (!isVisible || parentFragmentManager.backStackEntryCount > 0 ||
                parentFragmentManager.findFragmentByTag(ConversationFragment.TAG) != null) {
                isEnabled = false
                try {
                    requireActivity().onBackPressedDispatcher.onBackPressed()
                } finally {
                    isEnabled = mBinding != null && conversationFilter.value != ConversationFilter.All
                }
                return
            }
            selectConversationFilter(ConversationFilter.All)
        }
    }

    private val searchBackPressedCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            collapseSearchActionView()
        }
    }

    private val conversationBackPressedCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            collapsePendingView()
        }
    }

    override fun onAttach(context: Context) {
        super.onAttach(context)
        requireActivity().onBackPressedDispatcher.let {
            it.addCallback(this, filterBackPressedCallback)
            it.addCallback(this, conversationBackPressedCallback)
            it.addCallback(this, searchBackPressedCallback)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        savedInstanceState?.getString(STATE_CONVERSATION_FILTER)?.let { name ->
            val filter = if (name == "ContactList") {
                savedInstanceState.getString(STATE_LIST_FILTER)?.let { ConversationFilter.ContactList(it) }
            } else ConversationFilter.entries.find { it.name == name }
            if (filter != null) conversationFilter.onNext(filter)
            else Log.w(TAG, "Unknown saved conversation filter: $name")
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_CONVERSATION_FILTER, checkNotNull(conversationFilter.value).name)
        (conversationFilter.value as? ConversationFilter.ContactList)?.let {
            outState.putString(STATE_LIST_FILTER, it.listName)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = FragHomeBinding.inflate(inflater, container, false).apply {

        qrCode.setOnClickListener { goToQRFragment() }
        newSwarm.setOnClickListener { startNewSwarm() }
        newFeed.setOnClickListener { startNewFeed() }

        filterChips = ConversationFilterChips(
            conversationFilterBar.conversationFilters, ::selectConversationFilter, ::createContactList
        ).apply {
            val selected = checkNotNull(conversationFilter.value)
            render(listOfNotNull((selected as? ConversationFilter.ContactList)?.listName), selected, false)
        }

        // SearchBar is composed of:
        // - Account selection (navigation)
        // - Search bar (search for swarms or for new contacts)
        // - Menu (for settings, about jami)
        searchBar.setNavigationOnClickListener { // Account selection
            mDisposable.add(mAccountService.observableAccountList.firstElement().subscribe { accounts ->
                // Custom content instead of setAdapter(): the ListView the builder makes clipped the
                // last row ("+ Add account") once the rows were enlarged — its measured height capped
                // below the full item count and it did not scroll (白い熊, 2026-07-24). A ScrollView +
                // LinearLayout renders EVERY row (accounts + Add-account) and scrolls if they overflow.
                val adapter = AccountAdapter(
                    requireContext(), accounts, mDisposable, mAccountService, mConversationFacade)
                val list = android.widget.LinearLayout(requireContext()).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                }
                val scroll = android.widget.ScrollView(requireContext()).apply {
                    isFillViewport = true; addView(list)
                }
                val dialog = MaterialAlertDialogBuilder(requireContext(), R.style.ShiroikumaDialog)
                    .setTitle(getString(R.string.account_selection))
                    .setView(scroll)
                    .show()
                for (index in 0 until adapter.count) {
                    val row = adapter.getView(index, null, list)
                    row.setOnClickListener {
                        if (index >= accounts.size) // Add account
                            startActivity(Intent(activity, AccountWizardActivity::class.java))
                        else if (mAccountService.currentAccount != accounts[index]) {
                            searchBar.menu.findItem(R.id.menu_account_settings).isEnabled = false
                            mAccountService.currentAccount = accounts[index]
                        }
                        dialog.dismiss()
                    }
                    list.addView(row, android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT))
                }
                dialog.window?.setBackgroundDrawable(requireContext().getDrawable(R.drawable.dialog_black_yellow))
                // Half-width picker (白い熊, 2026-07-24): the default dialog spanned ~80% of the screen
                // with much dead space. 40% ≈ half of that, floored for narrow (folded) screens. Height
                // wraps but is capped at 90% so a long account list scrolls instead of clipping.
                val dm = resources.displayMetrics
                val w = (dm.widthPixels * 0.40f).toInt()
                    .coerceAtLeast((300 * dm.density).toInt())
                    .coerceAtMost((dm.widthPixels * 0.95f).toInt())
                dialog.window?.setLayout(w, android.view.WindowManager.LayoutParams.WRAP_CONTENT)
            })
        }
        searchView.editText.addTextChangedListener { // Search bar
            querySubject.onNext(it.toString())
        }

        // Inflate Menu and connect it
        searchBar.inflateMenu(R.menu.smartlist_menu)
        searchBar.textView.apply {
            cx.ring.utils.FontUtil.apply(this, cx.ring.utils.FontPrefs.SEARCH_HINT)   // font family/weight + settable size (original)
            includeFontPadding = false
            gravity = android.view.Gravity.CENTER_VERTICAL or android.view.Gravity.START
            layoutParams = layoutParams.apply { height = android.view.ViewGroup.LayoutParams.MATCH_PARENT }
            setHintTextColor(cx.ring.utils.ColorPrefs.getColor(context, cx.ring.utils.ColorPrefs.SEARCH_HINT))
            // Vertical centring is computed in doOnLayout below (exact — the SearchBar places the hint high).
        }
        searchBar.menu.findItem(R.id.menu_split_view)?.isChecked =
            (activity as? HomeActivity)?.isSplitViewEnabled() ?: true
        // Account online/offline dot: a resizable action view (size set in the UI page) tapped to
        // toggle the account. Its filled<->hollow shape + colour are driven by the onStart
        // registration subscription, which re-subscribes each onStart so the dot keeps updating
        // after navigating away (the avatar presence dot already did; this matches it).
        searchBar.menu.findItem(R.id.menu_account_status)?.actionView = ImageView(requireContext()).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = ViewGroup.LayoutParams(statusDotSizePx(), statusDotSizePx())
            setImageResource(R.drawable.ic_status_offline)
            // Tap: the connectivity Dashboard (per-account status + expand + merged log + controls).
            setOnClickListener { showConnectionStatusDialog() }
            descTip(this, context.getString(R.string.tip_dot))
        }
        // Recover lightning: tap = the one manual Recover (full DHT + re-register + presence re-arm).
        // No long-press. Colour by state via updateLightningIcon().
        val lightningPx = (28 * resources.displayMetrics.density).toInt()
        searchBar.menu.findItem(R.id.menu_lightning)?.actionView = ImageView(requireContext()).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = ViewGroup.LayoutParams(lightningPx, lightningPx)
            setImageResource(R.drawable.ic_proxy_flash)
            setOnClickListener {
                cx.ring.utils.ConnectionWatchdog.recoverNow(requireContext(), mAccountService)
                updateLightningIcon(); refreshLightningAtSettle()
                Flash.show(context, context.getString(R.string.tip_flash))
            }
            descTip(this, context.getString(R.string.tip_flash))
        }
        // DHT-mode icon: shows + toggles the connection mode. Tap flips full DHT ↔ proxy and reconciles
        // EVERY account at once (authoritative — the per-account "Use DHT proxy" no longer drifts out of sync).
        val dhtPx = (26 * resources.displayMetrics.density).toInt()
        searchBar.menu.findItem(R.id.menu_dht_mode)?.actionView = ImageView(requireContext()).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = ViewGroup.LayoutParams(dhtPx, dhtPx)
            setOnClickListener { toggleDhtMode() }
            descTip(this, context.getString(R.string.tip_dht_mode))
        }
        updateDhtModeIcon()
        // Long-press the overflow ("hamburger") menu to jump straight to the UI page.
        // doOnLayout: the action-item views only exist once the bar has been laid out.
        searchBar.doOnLayout {
            // Centre the hint on the icon row (icons are bar-centred) → equal whitespace above and below.
            searchBar.textView.let { tvw ->
                val t = IntArray(2); tvw.getLocationInWindow(t)
                val b = IntArray(2); searchBar.getLocationInWindow(b)
                tvw.translationY += searchBar.height / 2f - ((t[1] - b[1]) + tvw.height / 2f)
            }
            searchBar.findViewById<View>(R.id.menu_overflow)?.setOnLongClickListener {
                (activity as? HomeActivity)?.goToAdvancedSettings(openFonts = true)
                true
            }
        }
        // Pack the three connection icons right, snug against the (rightmost) overflow, freeing the left
        // width so the full "Search or add" hint shows. Deferred to a global-layout pass — at doOnLayout the
        // action views aren't positioned yet, so the shift computed as 0. Applied once, then the listener detaches.
        searchBar.viewTreeObserver.addOnGlobalLayoutListener(object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                val overflow = searchBar.findViewById<View>(R.id.menu_overflow) ?: return
                val icons = listOfNotNull(   // bar order: dot ● → mode ⬡ → flash ⚡ (2026-07-23)
                    searchBar.menu.findItem(R.id.menu_account_status)?.actionView,
                    searchBar.menu.findItem(R.id.menu_dht_mode)?.actionView,
                    searchBar.menu.findItem(R.id.menu_lightning)?.actionView)
                val last = icons.lastOrNull() ?: return
                if (last.width == 0 || overflow.width == 0) return
                val lLoc = IntArray(2); last.getLocationInWindow(lLoc)
                val oLoc = IntArray(2); overflow.getLocationInWindow(oLoc)
                if (oLoc[0] <= lLoc[0]) return
                val shift = oLoc[0] - (lLoc[0] + last.width) - (2 * resources.displayMetrics.density)
                if (shift <= 1f) return
                // Let the shifted icons draw across their slot bounds.
                searchBar.clipChildren = false; searchBar.clipToPadding = false
                icons.forEach { (it.parent as? ViewGroup)?.apply { clipChildren = false; clipToPadding = false } }
                icons.forEach { it.translationX += shift }
                if (searchBar.viewTreeObserver.isAlive) searchBar.viewTreeObserver.removeOnGlobalLayoutListener(this)
            }
        })
        searchBar.setOnMenuItemClickListener {
            when (it.itemId) {
                R.id.menu_account_settings -> (activity as? HomeActivity)?.goToAccountSettings()

                R.id.menu_advanced_settings -> (activity as? HomeActivity)?.goToAdvancedSettings()

                R.id.menu_ui_fonts_colors -> (activity as? HomeActivity)?.goToAdvancedSettings(openFonts = true)

                // In-app twin of the launcher's "Add shortcut" entry: same picker, but it asks the
                // launcher to pin the result instead of returning it.
                R.id.menu_create_shortcut -> startActivity(
                    Intent(requireContext(), cx.ring.client.ShortcutPickerActivity::class.java)
                        .setAction(cx.ring.client.ShortcutPickerActivity.ACTION_PICK_SHORTCUT))

                R.id.menu_location_sharing -> showLocationSharingStatus()

                R.id.menu_about -> (activity as? HomeActivity)?.goToAbout()

                R.id.menu_donate -> openJamiDonateWebPage(requireContext())

                R.id.menu_split_view -> {
                    val ha = activity as? HomeActivity
                    val newState = !(ha?.isSplitViewEnabled() ?: true)
                    ha?.setSplitViewEnabled(newState)
                    it.isChecked = newState
                }
            }
            true
        }

        // Update padding of the list depending on the AppBarLayout height
        appBar.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            mSmartListFragment?.getRecyclerView()?.setPadding(
                    0,
                    appBar.height - DeviceUtils.getStatusBarHeight(requireContext()),
                    0, 0
            )
        }

        // Make the appBarLayout not going under the status bar.
        appBar.statusBarForeground = MaterialShapeDrawable.createWithElevationOverlay(requireContext())

        // Setup search result list
        searchResult.setHasFixedSize(true)
        searchResult.adapter = SmartListAdapter(null,
                object : SmartListViewHolder.SmartListListeners {
                    override fun onItemClick(item: Conversation) {
                        collapseSearchActionView()
                        (requireActivity() as HomeActivity).startConversation(item.accountId, item.uri)
                    }

                    override fun onItemLongClick(item: Conversation) {}
                },
                mConversationFacade,
                mDisposable
        ).apply { searchAdapter = this }

        searchView.addTransitionListener { _, previousState, newState ->
            // When using the SearchView, we have to :
            // - Manage back press
            // - Manage search results

            if (newState === TransitionState.SHOWN) { // Shown
                // Hide AppBar and SmartList to avoid weird animation
                fragmentContainer.isVisible = false
                appBar.isVisible = false

                searchBackPressedCallback.isEnabled = true
            } else if (previousState === TransitionState.SHOWN) { // Hiding
                // Make SmartList and appbar visible again
                fragmentContainer.isVisible = true
                appBar.isVisible = true

                searchBackPressedCallback.isEnabled = false
            }

            if (newState === TransitionState.HIDDEN) { // Hidden
                // Hide floating button to avoid weird animation
                newSwarmFab.isVisible = true

                searchDisposable?.dispose()
                querySubject.onNext("")
                searchAdapter?.update(ConversationFacade.ConversationList())
                searchDisposable = null
            } else if (previousState === TransitionState.HIDDEN) { // Showing
                searchView.toolbar.navigationIcon = AppCompatResources.getDrawable(
                    requireContext(), R.drawable.baseline_arrow_back_24
                )
                newSwarmFab.isVisible = false
                startSearch()
            }
        }

        // Setup floating button.
        newSwarmFab.setOnClickListener { expandSearchActionView() }

        // Setup donation card
        donationCard.donationCard.visibility = View.GONE
        donationCard.donationCard.setOnClickListener {
            openJamiDonateWebPage(requireContext())
        }
        donationCard.donationCardDonateButton.setOnClickListener {
            openJamiDonateWebPage(requireContext())
        }
        donationCard.donationCardNotNowButton.setOnClickListener {
            presenter.setDonationReminderDismissed()
        }

        // Setup invitation card adapter.
        invitationCard.pendingList.adapter = SmartListAdapter(null,
                object : SmartListViewHolder.SmartListListeners {
                    override fun onItemClick(item: Conversation) {
                        (requireActivity() as HomeActivity).startConversation(item.accountId, item.uri)
                    }

                    override fun onItemLongClick(item: Conversation) {
                        displayConversationRequestDialog(item)
                    }
                },
                mConversationFacade,
                mDisposable
        ).apply { pendingAdapter = this }

        invitationCard.invitationGroup.setOnClickListener {
            expandPendingView()
        }

        // Return to search
        invitationCard.pendingToolbar.setNavigationOnClickListener { collapsePendingView() }
        cx.ring.utils.InviteTheme.applyCard(invitationCard)

        mBinding = this
    }.root

    private fun selectConversationFilter(filter: ConversationFilter) {
        filterBackPressedCallback.isEnabled = filter != ConversationFilter.All
        conversationFilter.onNext(filter)
        filterChips?.select(filter)
        mSmartListFragment?.setConversationFilter(filter)
        mSmartListFragment?.scrollToTop()
    }

    private fun createContactList() {
        val account = mAccountService.currentAccount
        if (account == null || !account.isJami) {
            Log.w(TAG, "Cannot create a contact list without a Jami account")
            Toast.makeText(requireContext(), R.string.generic_error, Toast.LENGTH_SHORT).show()
            return
        }
        newListDialog = showCreateContactListDialog(requireContext()) { listName ->
            ContactPickerFragment.forContactList(
                account.accountId, listName, account.contacts.values.filterNot { it.isBlocked || it.isUser }
            ).show(childFragmentManager, ContactPickerFragment.TAG)
        }
    }

    private fun pendingTitle(isFeed: Boolean): Int =
        if (isFeed) R.string.joinable_feeds else R.string.invitation_card_title

    private fun displayConversationRequestDialog(conversation: Conversation) {
        val request = conversation.request ?: return
        if (request.mode == Conversation.Mode.OneToOne)
            MaterialAlertDialogBuilder(requireContext())
                .setItems(R.array.swarm_request_one_to_one_actions) { _, which ->
                    when (which) {
                        0 -> mConversationFacade.acceptRequest(conversation)
                        1 -> mConversationFacade
                            .discardRequest(conversation.accountId, conversation.uri)
                        2 -> mConversationFacade
                            .blockConversation(conversation.accountId, conversation.uri)
                    }
                }.showThemed()
        else
            MaterialAlertDialogBuilder(requireContext())
                .apply {
                    if (conversation.effectiveMode == Conversation.Mode.Feed) {
                        setTitle(R.string.joinable_feeds)
                        setIcon(R.drawable.ic_feed)
                    }
                }
                .setItems(
                    if (conversation.effectiveMode == Conversation.Mode.Feed) R.array.feed_request_actions
                    else R.array.swarm_request_group_actions
                ) { _, which ->
                    when (which) {
                        0 -> mConversationFacade.acceptRequest(conversation)
                        1 -> mConversationFacade
                            .discardRequest(conversation.accountId, conversation.uri)
                    }
                }.showThemed()
    }

    private fun startSearch() {
        searchDisposable?.dispose()
        searchDisposable = mConversationFacade.getSearchResults(debouncedQuery)
            .observeOn(DeviceUtils.uiScheduler)
            .subscribe { searchAdapter?.update(it) }
            .apply { mDisposable.add(this) }
    }

    /**
     * Expand the appBarLayoutBottom to give fixed space between it and fragmentList.
     */
    private fun updateAppBarLayoutBottomPadding(hasInvites: Boolean) {
        mBinding?.appBarContainer?.updatePadding(top = 0, bottom = if (hasInvites)
            resources.getDimensionPixelSize(R.dimen.bottom_sheet_radius) else 0)
        if (hasInvites)
            mSmartListFragment?.scrollToTop()
    }

    private fun expandPendingView() {
        val binding = mBinding ?: return
        if (pendingFeeds) {
            binding.conversationFilterBar.conversationFilters.check(R.id.filter_feeds)
        } else if (conversationFilter.value == ConversationFilter.Feeds || conversationFilter.value is ConversationFilter.ContactList) {
            binding.conversationFilterBar.conversationFilters.check(R.id.filter_all)
        }
        pendingAdapter?.update(pendingRequests)
        binding.invitationCard.pendingToolbar.setTitle(pendingTitle(pendingFeeds))

        // Transitions to animate the changes
        // Make the search bar slide down
        TransitionManager.beginDelayedTransition(binding.searchBar, Slide())
        // Make the invitation card expand.
        TransitionManager.beginDelayedTransition(
            binding.invitationCard.invitationGroup,
            ChangeBounds().setInterpolator(DecelerateInterpolator())
        )

        // Make the invitation card take all the height.
        binding.appBar.updateLayoutParams {
            height = ViewGroup.LayoutParams.MATCH_PARENT
        }

        // Adapt the margins of the invitation card.
        requireContext().resources.getDimensionPixelSize(R.dimen.bottom_sheet_radius).let {
            (binding.invitationCard.invitationGroup.layoutParams as ViewGroup.MarginLayoutParams)
                .setMargins(it, it, it, 2*it)
        }

        // Enable invitation pending list scroll (remove side effect with appbar behavior).
        (binding.appBar.layoutParams as CoordinatorLayout.LayoutParams).behavior = null

        // Hide everything unneeded.
        binding.donationCard.donationCard.isVisible = false
        binding.searchBar.isVisible = false
        binding.invitationCard.invitationSummary.isVisible = false
        binding.fragmentContainer.isVisible = false
        binding.newSwarmFab.isVisible = false
        binding.conversationFilterBar.filterAll.isVisible = !pendingFeeds
        binding.conversationFilterBar.filterContacts.isVisible = !pendingFeeds
        binding.conversationFilterBar.filterGroups.isVisible = !pendingFeeds
        binding.conversationFilterBar.filterFeeds.isVisible = pendingFeeds
        filterChips?.showListActions(false)

        // Display pending list.
        binding.invitationCard.pendingListGroup.isVisible = true

        // Enable back press.
        conversationBackPressedCallback.isEnabled = true

        val insetsCompat = ViewCompat.getRootWindowInsets(binding.invitationCard.invitationGroup) ?: return
        val insets = insetsCompat.getInsets(WindowInsetsCompat.Type.systemBars())
        binding.appBar.updatePadding(bottom = insets.bottom)
    }

    fun collapsePendingView() {
        val binding = mBinding ?: return

        // Animate back to search
        // Make the search bar slide up
        TransitionManager.beginDelayedTransition(
            binding.searchBar,
            Slide().setInterpolator(DecelerateInterpolator())
        )
        // Make the invitation card collapse.
        TransitionManager.beginDelayedTransition(
            binding.appBar,
            ChangeBounds().setInterpolator(DecelerateInterpolator())
        )
        // Make the invitation card text fade in.
        TransitionManager.beginDelayedTransition(
            binding.invitationCard.invitationSummary,
            Fade()
        )

        binding.appBar.updatePadding(bottom = 0)

        // Make the invitation card wrap content (not take all space available anymore).
        binding.appBar.updateLayoutParams {
            height = ViewGroup.LayoutParams.WRAP_CONTENT
        }

        // Adapt the margins of the invitation card.
        requireContext().resources.getDimensionPixelSize(R.dimen.bottom_sheet_radius).let {
            (binding.invitationCard.invitationGroup.layoutParams as ViewGroup.MarginLayoutParams)
                .setMargins(it, 0, it, 0)
        }

        disableAppBarScroll()

        // Show everything needed.
        binding.donationCard.donationCard.isVisible = presenter.donationCardIsVisible
        binding.searchBar.isVisible = true
        binding.invitationCard.invitationSummary.isVisible = true
        binding.newSwarmFab.isVisible = true
        binding.fragmentContainer.isVisible = true
        binding.conversationFilterBar.filterAll.isVisible = true
        binding.conversationFilterBar.filterContacts.isVisible = true
        binding.conversationFilterBar.filterGroups.isVisible = true
        binding.conversationFilterBar.filterFeeds.isVisible = true
        filterChips?.showListActions(true)

        // Hide pending list.
        binding.invitationCard.pendingListGroup.isVisible = false

        // Disable back press.
        conversationBackPressedCallback.isEnabled = false
    }

    // Will hide the floating button when scrolling down and show it when scrolling up.
    private val fabScrollListener = object : RecyclerView.OnScrollListener() {
        override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
            val canScrollUp = recyclerView.canScrollVertically(-1)
            val isExtended = mBinding!!.newSwarmFab.isExtended
            if (dy > 0 && isExtended) { // Going down
                mBinding!!.newSwarmFab.shrink()
            } else if ((dy < 0 || !canScrollUp) && !isExtended) { // Going up
                mBinding!!.newSwarmFab.extend()
            }
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        filterBackPressedCallback.isEnabled = conversationFilter.value != ConversationFilter.All

        ViewCompat.setOnApplyWindowInsetsListener(mBinding!!.searchView) { v, insets ->
            if (v.paddingTop > 0) {
                // Ensure searchView ignores top insets for proper fullscreen appearance
                v.setPadding(v.paddingLeft, 0, v.paddingRight, v.paddingBottom)
            }
            insets
        }

        val accessibilityManager =
            requireContext().getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        adjustLayoutForAccessibility(accessibilityManager.isEnabled )

        // SK-A11YLEAK (2026-11-13): AccessibilityManager is a process-wide singleton that holds its
        // listeners strongly, and upstream never removed this one — so every HomeFragment view ever
        // created stayed reachable, and with it the whole HomeActivity (process monitor: 7 Activity
        // objects for 1 live screen after 7 days). Kept in a field and removed in onDestroyView.
        a11yListener?.let { accessibilityManager.removeAccessibilityStateChangeListener(it) }
        a11yListener = AccessibilityManager.AccessibilityStateChangeListener { isEnabled ->
            adjustLayoutForAccessibility(isEnabled)
        }.also { accessibilityManager.addAccessibilityStateChangeListener(it) }

        mSmartListFragment = mBinding!!.fragmentContainer.getFragment()
        mSmartListFragment?.setConversationFilter(checkNotNull(conversationFilter.value))
        childFragmentManager.setFragmentResultListener(ContactPickerFragment.RESULT_LIST_CONTACTS, viewLifecycleOwner) { _, result ->
            val accountId = checkNotNull(result.getString(ContactPickerFragment.RESULT_ACCOUNT))
            val listName = checkNotNull(result.getString(ContactPickerFragment.RESULT_LIST_NAME))
            val contacts = checkNotNull(result.getStringArrayList(ContactPickerFragment.RESULT_CONTACTS)).map(Uri::fromString)
            mDisposable.add(mAccountService.addContactList(accountId, contacts, listName)
                .observeOn(DeviceUtils.uiScheduler)
                .subscribe({
                    if (mAccountService.currentAccount?.accountId == accountId)
                        selectConversationFilter(ConversationFilter.ContactList(listName))
                }, { error ->
                    Log.e(TAG, "Cannot create contact list", error)
                    Toast.makeText(requireContext(), R.string.contact_lists_save_error, Toast.LENGTH_LONG).show()
                }))
        }

        disableAppBarScroll()

        // Subscribe on fragmentContainer to add scroll listener on the recycler view.
        mSmartListFragment?.viewLifecycleOwnerLiveData?.observe(viewLifecycleOwner) {
            it.lifecycle.addObserver(object : DefaultLifecycleObserver {
                override fun onCreate(owner: LifecycleOwner) {
                    mSmartListFragment?.getRecyclerView()?.addOnScrollListener(fabScrollListener)
                }

                override fun onDestroy(owner: LifecycleOwner) {
                    mSmartListFragment?.getRecyclerView()?.removeOnScrollListener(fabScrollListener)
                }
            })
        }
    }

    private var a11yListener: AccessibilityManager.AccessibilityStateChangeListener? = null

    override fun onDestroyView() {
        super.onDestroyView()
        a11yListener?.let {
            (context?.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager)
                ?.removeAccessibilityStateChangeListener(it)
        }
        a11yListener = null
        newListDialog?.dismiss()
        newListDialog = null
        filterChips = null
        mSmartListFragment = null
        pendingAdapter = null
        pendingRequests = emptyList()
        pendingFeeds = false
        filterBackPressedCallback.isEnabled = false
        conversationBackPressedCallback.isEnabled = false
        searchAdapter = null
        mBinding = null
        mDisposable.clear()
    }

    // Foreground online-recovery: while the chat list is open, run the watchdog every minute (faster
    // than the background tick) and once immediately on open, so a wedge is caught + recovered in ~1 min.
    private val mFgWatchdogHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val mFgWatchdogRunnable = object : Runnable {
        override fun run() {
            context?.let { cx.ring.utils.ConnectionWatchdog.tick(it, mAccountService) }
            updateLightningIcon(); updateDhtModeIcon()
            mFgWatchdogHandler.postDelayed(this, 60_000L)
        }
    }

    /** Lightning-icon tint by DHT-proxy state: yellow = on, blue = auto-off (recovery/charging/wedge),
     *  red = forced off. */
    /** Lightning: yellow when idle, blue while a recover/reset is settling. */
    private fun updateLightningIcon() {
        val iv = mBinding?.searchBar?.menu?.findItem(R.id.menu_lightning)?.actionView as? ImageView ?: return
        iv.setColorFilter(if (cx.ring.utils.ConnectionWatchdog.isRecovering()) cx.ring.sk.skPref(cx.ring.utils.ColorPrefs.STATUS_CONNECTING) else cx.ring.sk.skColor(cx.ring.sk.SkRole.ICON))
    }


    /** Flip the lightning back to yellow once the recover settle window passes. */
    private fun refreshLightningAtSettle() {
        mFgWatchdogHandler.postDelayed({ updateLightningIcon() }, 31_000L)
    }

    /** DHT-mode icon. The SHAPE encodes the mode; the COLOUR encodes only state quality, matching
     *  the app-wide ideology: yellow = the chosen mode is verified working, blue = transitional
     *  (recovering, mode-switch verification, or the adaptive streaming fallback riding out a dead
     *  push leg), red = the current mode is verifiably broken. Settable roles reused: yellow from
     *  DHT_FULL, blue from DHT_PROXY, red from MONITOR_PROBLEM.
     *
     *  Shape INVERTED 2026-07-30 (白い熊): filled hub = DHT proxy ON, hollow hub = full DHT. The
     *  2026-07-24 mapping read the shape as "how heavy is the node", which made the resting mode the
     *  hollow one. Proxy is now the normal state, so the filled shape belongs to it and the hollow
     *  outline marks the exceptional escalation — the icon reads as "on" when things are as intended. */
    private fun updateDhtModeIcon() {
        val iv = mBinding?.searchBar?.menu?.findItem(R.id.menu_dht_mode)?.actionView as? ImageView ?: return
        val ctx = context ?: return
        val full = cx.ring.utils.UiPrefs.isFullDhtMode(ctx)
        iv.setImageResource(if (full) R.drawable.connectivity_mode_dht_hollow_24 else R.drawable.connectivity_mode_dht_filled_24)
        val problem = cx.ring.utils.ConnectionWatchdog.networkDown() ||
            cx.ring.utils.ConnectionWatchdog.anyDeaf(mAccountService)
        val transitional = cx.ring.utils.ConnectionWatchdog.hubTransitional()
        iv.setColorFilter(cx.ring.utils.ColorPrefs.getColor(ctx, when {
            problem -> cx.ring.utils.ColorPrefs.MONITOR_PROBLEM
            transitional -> cx.ring.utils.ColorPrefs.DHT_PROXY
            else -> cx.ring.utils.ColorPrefs.DHT_FULL
        }))
    }

    /** Flip full DHT ↔ proxy: authoritative + immediate — persist the mode AND set every account's proxy
     *  config to match, so the search-bar control and the per-account Advanced switch never drift apart. */
    private fun toggleDhtMode() {
        val ctx = context ?: return
        val newFull = !cx.ring.utils.UiPrefs.isFullDhtMode(ctx)
        cx.ring.utils.UiPrefs.setFullDhtMode(ctx, newFull)
        mAccountService.setProxyEnabled(!newFull)
        updateDhtModeIcon()
        Flash.show(ctx, ctx.getString(if (newFull) R.string.dht_switched_full else R.string.dht_switched_proxy))
        // Verify the freshly chosen mode actually receives — a deaf proxy is caught in ~90 s, not 5 min.
        cx.ring.utils.ConnectionWatchdog.onDhtModeSwitched(ctx.applicationContext, mAccountService)
    }

    /** Connectivity help / info page (Account-dot long-press). */
    private fun showConnectionInfoDialog() {
        val ctx = context ?: return
        val dens = resources.displayMetrics.density
        fun dp(v: Int) = (v * dens).toInt()
        val C = cx.ring.utils.ColorPrefs
        val bodyC = C.getColor(ctx, C.INFO_BODY)        // body — yellow
        val headC = C.getColor(ctx, C.INFO_HEADING)     // section titles — white (readable on black)
        val root = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(8))
        }
        fun tv(text: CharSequence, color: Int, sizeSp: Float, bold: Boolean = false, padL: Int = 0, padT: Int = 0) =
            android.widget.TextView(ctx).apply {
                this.text = text; setTextColor(color); setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, sizeSp)
                if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
                setLineSpacing(dp(2).toFloat(), 1f)
                setPadding(dp(padL), dp(padT), 0, 0)
            }
        // A bordered section card. Returns its inner column for content.
        fun card(iconRes: Int, title: String): android.widget.LinearLayout {
            val col = android.widget.LinearLayout(ctx).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                setPadding(dp(14), dp(11), dp(14), dp(12))
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                    cornerRadius = dp(14).toFloat()
                    setColor(cx.ring.sk.skColor(cx.ring.sk.SkRole.SURFACE)); setStroke(dp(1), ((cx.ring.sk.skColor(cx.ring.sk.SkRole.ACCENT) and 0x00FFFFFF) or 0x66000000))
                }
            }
            col.addView(android.widget.LinearLayout(ctx).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, 0, 0, dp(4))
                addView(ImageView(ctx).apply {
                    setImageResource(iconRes); setColorFilter(headC)
                    layoutParams = android.widget.LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(9) }
                })
                addView(tv(title, headC, 16f, bold = true))
            })
            root.addView(col, android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })
            return col
        }
        // A labelled item — the lead (before " — " or ": ") in bold, the rest body-coloured.
        fun item(box: android.widget.LinearLayout, text: String) {
            val cut = text.indexOf(" — ").let { if (it < 0) text.indexOf(": ").let { c -> if (c < 0) -1 else c + 1 } else it }
            val sb = android.text.SpannableStringBuilder(text)
            if (cut > 0) sb.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0, cut, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            box.addView(tv(sb, bodyC, 13.5f, padT = 7))
        }
        // A dot-colour legend row: a filled/hollow coloured disc + "Label — desc" (label bold).
        fun stateRow(box: android.widget.LinearLayout, color: Int, filled: Boolean, text: String) {
            val row = android.widget.LinearLayout(ctx).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, dp(6), 0, 0)
            }
            row.addView(android.view.View(ctx).apply {
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    if (filled) setColor(color) else { setColor(0); setStroke(dp(2), color) }
                }
                layoutParams = android.widget.LinearLayout.LayoutParams(dp(15), dp(15)).apply { marginEnd = dp(11); marginStart = dp(2) }
            })
            val cut = text.indexOf(" — ")
            val sb = android.text.SpannableStringBuilder(text)
            if (cut > 0) sb.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0, cut, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            row.addView(tv(sb, bodyC, 13.5f))
            box.addView(row)
        }

        root.addView(tv(ctx.getString(R.string.info_intro), bodyC, 13.5f))

        // A section sub-header: the ACTUAL top-bar icon + its name (bold).
        fun sub(box: android.widget.LinearLayout, iconRes: Int, iconColor: Int, title: String) {
            val row = android.widget.LinearLayout(ctx).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, dp(11), 0, dp(1))
            }
            row.addView(ImageView(ctx).apply {
                setImageResource(iconRes); setColorFilter(iconColor)
                layoutParams = android.widget.LinearLayout.LayoutParams(dp(19), dp(19)).apply { marginEnd = dp(8) }
            })
            row.addView(tv(title, bodyC, 14f, bold = true).apply {
                paintFlags = paintFlags or android.graphics.Paint.UNDERLINE_TEXT_FLAG
            })
            box.addView(row)
        }
        // A colour-variant row: the ACTUAL icon tinted + "Label — desc" (label bold).
        fun iconRow(box: android.widget.LinearLayout, iconRes: Int, color: Int, text: String) {
            val row = android.widget.LinearLayout(ctx).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, dp(6), 0, 0)
            }
            row.addView(ImageView(ctx).apply {
                setImageResource(iconRes); setColorFilter(color)
                layoutParams = android.widget.LinearLayout.LayoutParams(dp(17), dp(17)).apply { marginEnd = dp(11); marginStart = dp(1) }
            })
            val cut = text.indexOf(" — ")
            val sb = android.text.SpannableStringBuilder(text)
            if (cut > 0) sb.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0, cut, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            row.addView(tv(sb, bodyC, 13.5f))
            box.addView(row)
        }
        // Main screen (top bar). Sections follow the bar left→right — account dot ●, connection-mode ⬡,
        // recover ⚡ — each shown as its ACTUAL icon in colour variants, then the explanation line.
        card(R.drawable.ic_status_online, ctx.getString(R.string.info_h_main)).also { box ->
            sub(box, R.drawable.ic_status_online, C.getColor(ctx, C.STATUS_ONLINE), ctx.getString(R.string.info_dot_header))
            stateRow(box, C.getColor(ctx, C.STATUS_ONLINE), true, ctx.getString(R.string.info_dot_connected))
            stateRow(box, C.getColor(ctx, C.STATUS_CONNECTING), true, ctx.getString(R.string.info_dot_connecting))
            stateRow(box, C.getColor(ctx, C.STATUS_OFFLINE), true, ctx.getString(R.string.info_dot_disconnected))
            stateRow(box, cx.ring.sk.skColor(cx.ring.sk.SkRole.TEXT_SECONDARY), false, ctx.getString(R.string.info_dot_off))
            item(box, ctx.getString(R.string.info_b_main_dot))
            sub(box, R.drawable.connectivity_mode_dht_24, bodyC, ctx.getString(R.string.info_dht_header))
            // Shape = mode (both shown healthy-yellow); colour on the hub is state quality now.
            // Order follows the INVERTED shape mapping of updateDhtModeIcon (2026-07-30): filled =
            // proxy (the resting mode), hollow = full DHT (the escalation). This legend and that
            // function are the only two places the mapping is stated — they must be changed together.
            iconRow(box, R.drawable.connectivity_mode_dht_filled_24, C.getColor(ctx, C.DHT_FULL), ctx.getString(R.string.info_dht_proxy))
            iconRow(box, R.drawable.connectivity_mode_dht_hollow_24, C.getColor(ctx, C.DHT_FULL), ctx.getString(R.string.info_dht_full))
            item(box, ctx.getString(R.string.info_b_main_dht))
            sub(box, R.drawable.ic_proxy_flash, cx.ring.sk.skColor(cx.ring.sk.SkRole.ACCENT), ctx.getString(R.string.info_flash_header))
            iconRow(box, R.drawable.ic_proxy_flash, cx.ring.sk.skColor(cx.ring.sk.SkRole.ACCENT), ctx.getString(R.string.info_flash_ready))
            iconRow(box, R.drawable.ic_proxy_flash, cx.ring.sk.skPref(cx.ring.utils.ColorPrefs.STATUS_CONNECTING), ctx.getString(R.string.info_flash_recovering))
            item(box, ctx.getString(R.string.info_b_main_flash))
        }

        // This dashboard.
        card(R.drawable.ic_proxy_flash, ctx.getString(R.string.info_h_dash)).also { box ->
            item(box, ctx.getString(R.string.info_b_dash_rows))
            item(box, ctx.getString(R.string.info_b_dash_recover))
            item(box, ctx.getString(R.string.info_b_dash_probe))
            item(box, ctx.getString(R.string.info_b_dash_info))
            item(box, ctx.getString(R.string.info_b_dash_data))
            item(box, ctx.getString(R.string.info_b_dash_longpress))
        }

        // How auto-recovery works.
        card(R.drawable.ic_status_online, ctx.getString(R.string.info_h_auto)).also { box ->
            box.addView(tv(ctx.getString(R.string.info_b_auto_intro), bodyC, 13.5f, padT = 6))
            item(box, ctx.getString(R.string.info_b_auto_storm))
            item(box, ctx.getString(R.string.info_b_auto_silence))
            item(box, ctx.getString(R.string.info_b_auto_coldstart))
            item(box, ctx.getString(R.string.info_b_auto_restricted))
            item(box, ctx.getString(R.string.info_b_auto_stuck))
            item(box, ctx.getString(R.string.info_b_auto_proxy))
        }

        // Data cost (2026-07-26). Everything here is measured on this phone and the second one, not
        // asserted: the modes cost the same, a recovery is what was expensive, and the CRL landfill
        // on the oldest account key is permanent and cannot be filtered out.
        card(R.drawable.connectivity_mode_dht_24, ctx.getString(R.string.info_h_data)).also { box ->
            item(box, ctx.getString(R.string.info_b_data_modes))
            item(box, ctx.getString(R.string.info_b_data_recovery))
            item(box, ctx.getString(R.string.info_b_data_landfill))
            item(box, ctx.getString(R.string.info_b_data_where))
        }

        cx.ring.utils.DialogTheme.builder(ctx)
            .setTitle(ctx.getString(R.string.info_title))
            .setView(android.widget.ScrollView(ctx).apply { addView(root) })
            .setPositiveButton(android.R.string.ok, null)
            .show().let { cx.ring.utils.DialogTheme.theme(it, ctx) }
    }

    override fun onStart() {
        super.onStart()
        activity?.intent?.let { handleIntent(it) }
        // Online-recovery: an immediate check on open, then a 1-minute foreground cadence.
        context?.let { cx.ring.utils.ConnectionWatchdog.tick(it, mAccountService) }
        updateLightningIcon(); updateDhtModeIcon()
        mFgWatchdogHandler.removeCallbacks(mFgWatchdogRunnable)
        mFgWatchdogHandler.postDelayed(mFgWatchdogRunnable, 60_000L)

        // Enable account settings menu option when an account is loaded
        mDisposable.add(mAccountService.currentAccountSubject
            .observeOn(DeviceUtils.uiScheduler)
            .subscribe {
                mBinding?.newSwarm?.isVisible = !it.isSip
                mBinding?.newFeed?.isVisible = !it.isSip
                mBinding?.searchBar?.menu?.findItem(R.id.menu_account_settings)?.isEnabled = true
            }
        )

        mDisposable.add(mAccountService.currentAccountSubject
            .switchMap { account -> account.loaded.andThen(account.contactLists).map { account to it } }
            .observeOn(DeviceUtils.uiScheduler)
            .subscribe({ (account, listNames) ->
                filterChips?.render(listNames, checkNotNull(conversationFilter.value), account.isJami)
            }, { error ->
                Log.e(TAG, "Cannot load contact list filters", error)
                Toast.makeText(requireContext(), R.string.generic_error, Toast.LENGTH_SHORT).show()
            }))

        mDisposable.add(mAccountService
            .currentAccountSubject
            .switchMap { account ->
                Observable.combineLatest(
                    account.getPendingSubject(),
                    conversationFilter.distinctUntilChanged(),
                    account.contactLists
                ) { list, filter, _ ->
                    list.filter {
                        filter.matches(it) &&
                            (filter == ConversationFilter.Feeds || it.effectiveMode != Conversation.Mode.Feed)
                    }
                }
                    .switchMap { requests ->
                        val previews = if (requests.isEmpty()) {
                            Observable.just(emptyList<ConversationItemViewModel>())
                        } else {
                            mConversationFacade.observeConversations(account, requests.take(3), false)
                        }
                        previews.map { Pair(requests, it) }.observeOn(DeviceUtils.uiScheduler)
                    }
            }
            .subscribe { (requests, previews) ->
                setPendingRequests(requests, previews)
            }
        )

        // Subscribe on current account to display avatar on navigation (searchbar)
        mDisposable.add(mAccountService
            .currentAccountSubject
            .switchMap { mAccountService.getObservableAccountProfile(it.accountId) }
            .observeOn(DeviceUtils.uiScheduler)
            .subscribe { profile ->
                val binding = mBinding ?: return@subscribe
                navAvatarData = profile
                applyNavAvatar()
                binding.searchView.toolbar.navigationIcon = AppCompatResources.getDrawable(
                    binding.root.context, R.drawable.baseline_arrow_back_24
                )
            }
        )

        // Drive the account online/offline dot (filled<->hollow + colour). Re-subscribed here so it
        // keeps tracking the registration state after the fragment is stopped and restarted.
        mDisposable.add(mAccountService.currentAccountSubject
            .switchMap { acc -> acc.registrationStateObservable.map { acc } }
            .observeOn(AndroidSchedulers.mainThread())
            .subscribe { acc -> applyStatusDot(acc.isRegistered) })

        // Health alarm: while the home screen is shown, poll connectivity across accounts and ring the
        // dot red ONLY for a genuine hidden problem — an account registered but unable to sync for
        // >2.5min (ConnectionHealth.NOT_SYNCING). Transient sync churn never triggers it. Foreground-only.
        mDisposable.add(mAccountService.monitorAllConnections(true)
            // The poll chain touches daemon JNI every tick; one exception (e.g. during a watchdog
            // daemon restart) would TERMINATE the observable and freeze the dot on its last colour
            // forever — seen 2026-07-24 as a stale-yellow dot while the dashboard showed NOT SYNCING.
            // Resubscribe after 5 s instead, and leave a trace in the recovery log.
            .retryWhen { errors ->
                errors.doOnNext { e ->
                    context?.let {
                        cx.ring.utils.UiPrefs.appendRecoveryLog(it,
                            java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date()) +
                                "  status-dot poll error (${e.message ?: e.javaClass.simpleName}) — resubscribing in 5s")
                    }
                }.delay(5, TimeUnit.SECONDS)
            }
            .observeOn(AndroidSchedulers.mainThread())
            .subscribe({ accounts ->
                try {
                val now = System.currentTimeMillis()
                val myUris = accounts.mapNotNull { it.uri.takeIf(String::isNotEmpty) }.toSet()
                // RED ring = a genuine problem (an account with an outgoing message stuck undelivered —
                // the ○ that never fills — in a same-device conversation). BLUE ring = some account is
                // still connecting (in progress, not a problem). No ring = all healthy. Normal churn and
                // offline-contact waits never ring it; plain offline is shown by the hollow dot icon.
                var problems = 0; var connecting = 0
                val problemIds = HashSet<String>()
                accounts.forEach { a ->
                    val cn = a.peers.any { (_, c) -> c.any { it.status == AccountService.ConnectionStatus.Connected } }
                    val at = a.peers.any { (_, c) -> c.any { it.status != AccountService.ConnectionStatus.Connected } }
                    val stuckMsg = mAccountService.getAccount(a.accountId)
                        ?.let { cx.ring.utils.ConnectionHealth.accountStuckConvUris(it, now, myUris).isNotEmpty() } ?: false
                    when (cx.ring.utils.ConnectionHealth.classify(a.registered, cn, stuckMsg, at,
                        cx.ring.utils.ConnectionWatchdog.accountVerifiedDeaf(a.accountId),
                        cx.ring.utils.ConnectionWatchdog.accountProbing(a.accountId))) {
                        cx.ring.utils.ConnectionHealth.Health.NOT_SYNCING -> { problems++; problemIds.add(a.accountId) }
                        cx.ring.utils.ConnectionHealth.Health.DEAF -> { problems++; problemIds.add(a.accountId) }
                        cx.ring.utils.ConnectionHealth.Health.CONNECTING -> connecting++
                        else -> {}
                    }
                }
                // DEAF (probe-verified) accounts are already counted into problems above; the network
                // verified DOWN keeps its own red — real even when registration still says OK.
                val deaf = cx.ring.utils.ConnectionWatchdog.networkDown()
                if (problems != dotAlarmCount || connecting != dotConnectingCount || deaf != dotDeaf ||
                    problemIds != dotProblemAcctIds) {
                    dotAlarmCount = problems
                    dotConnectingCount = connecting
                    dotDeaf = deaf
                    dotProblemAcctIds = problemIds
                    applyStatusDot(mAccountService.currentAccount?.isRegistered == true)
                    applyNavAvatar()   // the top-left avatar dot follows the current account's health
                }
                // The hub's colour is state quality (yellow/blue/red) — repaint it on the same
                // cadence so watchdog transitions (recovery, adaptive streaming) show promptly.
                updateDhtModeIcon()
                } catch (e: Exception) {
                    // A throw here would cancel the subscription (dot frozen); log and keep polling.
                    Log.w(TAG, "status-dot poll tick failed", e)
                }
            }, {}))

        if (mBinding!!.searchView.isShowing)
            startSearch()
    }

    /** Account dot side length in px, from the user-set scale (UI page) over the 24dp base. */
    private fun statusDotSizePx(): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        24f * cx.ring.utils.UiPrefs.getStatusDotScale(requireContext()),
        resources.displayMetrics
    ).toInt()

    /** Latest (account, profile) behind the top-left nav avatar, kept so the avatar can be rebuilt
     *  when the account's HEALTH changes (not only when the profile emits). */
    private var navAvatarData: Pair<net.jami.model.Account, net.jami.model.Profile>? = null

    /** Account ids currently classified as a problem (NOT_SYNCING / DEAF) by the dot poll. */
    private var dotProblemAcctIds: Set<String> = emptySet()

    /** Build the top-left own-account avatar; its dot shows the account's HEALTH — red when the
     *  account is NOT_SYNCING/DEAF even though presence says online (a red account row with a
     *  yellow avatar dot is a contradiction — 白い熊, 2026-07-24). */
    private fun applyNavAvatar() {
        val data = navAvatarData ?: return
        val binding = mBinding ?: return
        val presence = if (data.first.accountId in dotProblemAcctIds)
            net.jami.model.Contact.PresenceStatus.OFFLINE else data.first.presenceStatus
        binding.searchBar.navigationIcon = BitmapUtils.withPadding(
            AvatarDrawable.build(binding.root.context, data.first, data.second, true, presence)
                .setInSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 54f, resources.displayMetrics).toInt()),
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 2f, resources.displayMetrics).toInt()
        )
    }

    /** >0 when an account has a stuck (undelivered) message — rings the account dot RED as an alarm. */
    private var dotAlarmCount = 0
    /** >0 when an account is still connecting (in progress) — rings the dot BLUE (only if no red). */
    private var dotConnectingCount = 0
    /** True when the watchdog considers an account deaf or the network down — turns the dot RED. */
    private var dotDeaf = false

    /** The account dot as a single 3-colour indicator (no ring): a FILLED dot coloured CONNECTED
     *  (yellow), CONNECTING/recovering (blue) or DISCONNECTED / problem (red) — a deaf account or a
     *  down network shows red even while registration still claims OK. A HOLLOW dot means the account
     *  is switched off (not attempting to connect), which is distinct from the red "should be up but
     *  isn't". All three colours are settable in "UI fonts & colours" → "Status & indicators". */
    /** The status dot's look as a pure decision, shared by the search bar and the dashboard's
     *  per-account on/off dot so the two can never drift apart (白い熊 asked for "the same account
     *  connection dot" in both places, 2026-09-15). Hollow grey when the account is switched off,
     *  else red for a problem, yellow when up, blue while connecting or recovering. */
    private fun dotLook(ctx: android.content.Context, enabled: Boolean, problem: Boolean,
                        online: Boolean, connecting: Boolean): Pair<Boolean, Int> = when {
        !enabled   -> false to cx.ring.sk.skColor(cx.ring.sk.SkRole.TEXT_SECONDARY)   // off / disabled → hollow grey
        problem    -> true  to cx.ring.utils.ColorPrefs.getColor(ctx, cx.ring.utils.ColorPrefs.STATUS_OFFLINE)    // red
        online     -> true  to cx.ring.utils.ColorPrefs.getColor(ctx, cx.ring.utils.ColorPrefs.STATUS_ONLINE)     // yellow
        connecting -> true  to cx.ring.utils.ColorPrefs.getColor(ctx, cx.ring.utils.ColorPrefs.STATUS_CONNECTING) // blue
        else       -> true  to cx.ring.utils.ColorPrefs.getColor(ctx, cx.ring.utils.ColorPrefs.STATUS_OFFLINE)    // red — enabled but not up
    }

    /** Per-account overload for the dashboard row, driven by that row's own health verdict rather
     *  than the global alarm counters the search bar uses. */
    private fun dotLook(ctx: android.content.Context, enabled: Boolean,
                        health: cx.ring.utils.ConnectionHealth.Health): Pair<Boolean, Int> =
        dotLook(ctx, enabled,
            problem = cx.ring.utils.ConnectionHealth.isProblem(health),
            online = health == cx.ring.utils.ConnectionHealth.Health.HEALTHY,
            connecting = health == cx.ring.utils.ConnectionHealth.Health.CONNECTING)

    private fun applyStatusDot(online: Boolean) {
        val dot = mBinding?.searchBar?.menu?.findItem(R.id.menu_account_status)?.actionView as? ImageView ?: return
        val acc = mAccountService.currentAccount
        val enabled = acc?.isEnabled ?: false
        val trying = acc?.isTrying ?: false
        val recovering = cx.ring.utils.ConnectionWatchdog.isRecovering()
        val problem = dotAlarmCount > 0 || dotDeaf   // stuck message, or any account deaf / network down
        val (filled, color) = dotLook(dot.context, enabled, problem, online, trying || recovering)
        dot.setImageResource(if (filled) R.drawable.ic_status_online else R.drawable.ic_status_offline)
        dot.imageTintList = android.content.res.ColorStateList.valueOf(color)
        dot.background = null; dot.setPadding(0, 0, 0, 0)   // ring removed — the colour carries the state
    }

    /** Re-apply the dot size + colour after they are changed in the UI page (live refresh). */
    fun refreshStatusDot() {
        val dot = mBinding?.searchBar?.menu?.findItem(R.id.menu_account_status)?.actionView as? ImageView ?: return
        dot.updateLayoutParams { width = statusDotSizePx(); height = statusDotSizePx() }
        applyStatusDot(mAccountService.currentAccount?.isRegistered == true)
    }

    /** The open connection-status dialog, tracked so it can be dismissed when we navigate away (e.g.
     *  the monitor's Recovery pill → UI settings) instead of lingering overlaid on the next screen. */
    private var mConnStatusDialog: androidx.appcompat.app.AlertDialog? = null

    /** Dismiss the connection-status dialog if showing (called by HomeActivity before navigating). */
    fun dismissConnStatusDialog() { mConnStatusDialog?.dismiss(); mConnStatusDialog = null }

    /** Tap the account dot → live connection-status diagnostic + a Reconnect action.
     *  Surfaces the one signal that distinguishes a healthy account from the
     *  "registered but swarms dead" state: the daemon's live peer-connection count. */
    private fun showConnectionStatusDialog() {
        val ctx = context ?: return
        mAccountService.currentAccount ?: run {
            Flash.show(ctx, ctx.getString(R.string.conn_dash_no_account), Toast.LENGTH_SHORT); return
        }
        val pad = (20 * ctx.resources.displayMetrics.density).toInt()
        val container = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(TextView(ctx).apply { setTextColor(cx.ring.sk.skColor(cx.ring.sk.SkRole.TEXT)); text = ctx.getString(R.string.conn_dash_checking) })
        }
        val scroll = android.widget.ScrollView(ctx).apply { addView(container) }
        val d = ctx.resources.displayMetrics.density
        fun pill(label: String, tip: String) = TextView(ctx).apply {
            text = label
            setTextColor(cx.ring.sk.skColor(cx.ring.sk.SkRole.TEXT))
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding((12 * d).toInt(), (5 * d).toInt(), (12 * d).toInt(), (5 * d).toInt())
            background = AppCompatResources.getDrawable(ctx, R.drawable.dialog_black_yellow)
            descTip(this, tip)
        }
        // Title: "Connection dashboard" + Inbound-test pill + ⓘ Info pill (→ the help page). The old
        // Monitor pill was dropped — it showed the same monitorAllConnections data the account rows
        // already expand to; the inbound test took its place (2026-07-23, 白い熊).
        val probePill = pill(ctx.getString(R.string.conn_dash_probe), ctx.getString(R.string.tip_probe))
        val infoPill = pill(ctx.getString(R.string.conn_dash_info), ctx.getString(R.string.tip_info))
        // Data pill (2026-07-26): the live measurement session + the usage logs, on the surface that
        // is actually used day to day. The same dialog as the Connection monitor page's "Data"
        // button — one meter, three doors. A NEW pill: Inbound test and ⓘ Info are untouched.
        val dataPill = pill(ctx.getString(R.string.data_meter_title), ctx.getString(R.string.data_meter_tip))
        val titleRow = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(pad, pad, pad, 0)
            addView(TextView(ctx).apply {
                text = ctx.getString(R.string.conn_dash_title)
                setTextColor(cx.ring.sk.skColor(cx.ring.sk.SkRole.TEXT))
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 20f)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                layoutParams = android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(dataPill, android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = (8 * d).toInt() })
            addView(probePill, android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = (8 * d).toInt() })
            addView(infoPill)
        }
        val dialog = MaterialAlertDialogBuilder(ctx, R.style.ShiroikumaDialog)
            .setCustomTitle(titleRow)
            .setView(scroll)
            .setNeutralButton(ctx.getString(R.string.conn_dash_recover_now), null) // wired below: does NOT dismiss
            .setNegativeButton(ctx.getString(R.string.conn_dash_close), null)
            .create()
        dialog.setCanceledOnTouchOutside(false)   // only the Close button dismisses (2026-07-23, 白い熊)
        mConnStatusDialog = dialog
        probePill.setOnClickListener { showInboundTestDialog() }
        infoPill.setOnClickListener { showConnectionInfoDialog() }
        dataPill.setOnClickListener { cx.ring.utils.DataMeterUi.showDataDialog(ctx, mAccountService) }
        val dis = CompositeDisposable()
        dialog.setOnDismissListener { dis.clear(); mConnStatusDialog = null }
        // Account avatars (by accountId) for the dialog rows, loaded async; rebuild on either source.
        val avatars = HashMap<String, android.graphics.drawable.Drawable>()
        val contactAvatars = HashMap<String, android.graphics.drawable.Drawable>()
        // Foldable at both levels: a key is an accountId (account fold) or "accountId|peerUri" (contact
        // fold). Empty = everything folded by default.
        val expanded = HashSet<String>()
        var loaded: List<DlgAcct> = emptyList()
        fun rebuild() {
            populateConnectionStatusView(container, loaded, System.currentTimeMillis(), avatars, contactAvatars, expanded) { key ->
                if (!expanded.remove(key)) expanded.add(key); rebuild()
            }
        }
        dis.add(mAccountService.observableAccountList
            .switchMap { accs -> io.reactivex.rxjava3.core.Observable.merge(
                accs.filter { it.isJami }.map { mAccountService.getObservableAccountProfile(it.accountId) }) }
            .observeOn(AndroidSchedulers.mainThread())
            .subscribe({ (account, profile) ->
                avatars[account.accountId] = AvatarDrawable.build(ctx, account, profile, true, account.presenceStatus)
                rebuild()
            }, { /* ignore */ }))
        // Load each account's full contact roster + connections (same pipeline as the monitor), so the
        // dialog can show the same per-account detail when an account is unfolded.
        dis.add(mAccountService.monitorAllConnections(true)
            .switchMapSingle { accounts ->
                val singles = accounts.map { ac ->
                    val account = mAccountService.getAccount(ac.accountId)
                    val connByUri = HashMap<String, List<AccountService.DeviceConnection>>()
                    ac.peers.forEach { (peer, conns) -> connByUri[peer] = conns }
                    val contactObjs = LinkedHashMap<String, net.jami.model.Contact>()
                    account?.contacts?.values?.forEach { c -> if (!c.isUser) c.uri.rawRingId?.let { contactObjs[it] = c } }
                    connByUri.keys.forEach { uri -> if (uri !in contactObjs) account?.getContactFromCache(uri)?.let { contactObjs[uri] = it } }
                    if (contactObjs.isEmpty()) io.reactivex.rxjava3.core.Single.just(DlgAcct(ac, emptyList()))
                    else mContactService.getLoadedContact(ac.accountId, contactObjs.values, true).map { cvms ->
                        DlgAcct(ac, cvms.map { cvm ->
                            val uri = cvm.contact.uri.rawRingId ?: cvm.contact.uri.toString()
                            cvm to (connByUri[uri] ?: emptyList())
                        })
                    }   // resilience: a slow/stalled contact load (an account in a poor state) must not
                        // blank the whole dialog. monitorAllConnections re-emits every 2 s and switchMap
                        // cancels any zip that has not finished — so a >2 s contact load leaves `loaded`
                        // empty: zero rows AND a false "all healthy". Cap each account's load so the zip
                        // always completes inside the poll window; the header + health come from ac.peers.
                        .timeout(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
                        .onErrorReturn { DlgAcct(ac, emptyList()) }
                }
                if (singles.isEmpty()) io.reactivex.rxjava3.core.Single.just(emptyList<DlgAcct>())
                else io.reactivex.rxjava3.core.Single.zip(singles) { arr -> arr.map { it as DlgAcct } }
            }
            .observeOn(AndroidSchedulers.mainThread())
            .subscribe({ data ->
                loaded = data
                rebuild()
            }, { e ->
                container.removeAllViews()
                container.addView(TextView(ctx).apply { setTextColor(cx.ring.sk.skColor(cx.ring.sk.SkRole.DANGER)); text = ctx.getString(R.string.sk_conn_dash_error, e.message) })
            }))
        dialog.show()
        dialog.window?.setBackgroundDrawable(
            AppCompatResources.getDrawable(ctx, R.drawable.dialog_black_yellow))
        styleDialogButton(dialog.getButton(android.content.DialogInterface.BUTTON_NEUTRAL))
        styleDialogButton(dialog.getButton(android.content.DialogInterface.BUTTON_NEGATIVE))
        // Neutral = Recover now (the one strong manual fix — same as the ⚡ flash). Does NOT dismiss.
        dialog.getButton(android.content.DialogInterface.BUTTON_NEUTRAL)?.apply {
            descTip(this, ctx.getString(R.string.tip_recover_now))
            setOnClickListener {
                cx.ring.utils.ConnectionWatchdog.recoverNow(ctx, mAccountService)
                updateLightningIcon(); refreshLightningAtSettle()
                Flash.show(ctx, ctx.getString(R.string.tip_flash))
            }
        }
        dialog.getButton(android.content.DialogInterface.BUTTON_NEGATIVE)?.let {
            descTip(it, ctx.getString(R.string.tip_close))
        }
    }

    /** Long-press → a styled black/yellow-bordered Flash describing the item, held LENGTH_LONG.
     *  (Replaces the plain system tooltip so the descriptions match the app's chrome and stay
     *  on screen long enough to read.) */
    private fun descTip(v: View, text: CharSequence) {
        v.setOnLongClickListener { Flash.show(v.context, text, Toast.LENGTH_LONG); true }
    }

    /** Manual inbound test with a LIVE log echo (2026-07-23, 白い熊): open a dialog the moment the test
     *  starts and stream every watchdog-log line written from test-start to finish into it — so the
     *  60 s wait is watchable, not a blank pause ending in a flash. The verdict lands as a bold final
     *  line; on failure the dialog offers the strong Recover. Only Close (or the verdict's Recover)
     *  dismisses it — a tap outside does nothing. */
    private fun showInboundTestDialog() {
        val ctx = context ?: return
        val d = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val yellow = cx.ring.sk.skColor(cx.ring.sk.SkRole.ACCENT)

        // Header + a scrolling monospace echo pane.
        val header = TextView(ctx).apply {
            text = ctx.getString(R.string.probe_running, 60)
            setTextColor(yellow); setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val logView = TextView(ctx).apply {
            setTextColor(yellow); setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = android.graphics.Typeface.MONOSPACE
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        val logScroll = android.widget.ScrollView(ctx).apply {
            addView(logView)
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT, dp(300))
        }
        val body = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(8))
            addView(header)
            addView(android.view.View(ctx).apply { layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT, dp(10)) })
            addView(logScroll)
        }

        // Snapshot the log so only lines from test-start onward are echoed. The cursor is the
        // monotonic APPEND COUNTER, not the log's size: the log is a 200-line ring, so once it has
        // filled its size never changes and a size-based drop() yields nothing for ever (the reason
        // this window was permanently blank until 2026-07-29).
        val baseline = cx.ring.utils.UiPrefs.getRecoveryLogSeq(ctx)
        val dialog = MaterialAlertDialogBuilder(ctx, R.style.ShiroikumaDialog)
            .setView(body)
            .setNeutralButton(ctx.getString(R.string.conn_dash_recover_now), null)  // shown only after a failed verdict
            .setNegativeButton(ctx.getString(R.string.conn_dash_close), null)
            .create()
        dialog.setCanceledOnTouchOutside(false)

        val poller = object : Runnable {
            override fun run() {
                val lines = cx.ring.utils.UiPrefs.getRecoveryLogSince(ctx, baseline)
                logView.text = if (lines.isEmpty()) "…" else lines.joinToString("\n")
                logScroll.post { logScroll.fullScroll(android.view.View.FOCUS_DOWN) }
                mFgWatchdogHandler.postDelayed(this, 1_000L)
            }
        }

        val started = cx.ring.utils.ConnectionWatchdog.startManualProbe(ctx.applicationContext, mAccountService) { answered, kind ->
            // Verdict (main looper). Stop polling, one last render, show the bold result.
            mFgWatchdogHandler.removeCallbacks(poller)
            if (!isAdded) return@startManualProbe
            val lines = cx.ring.utils.UiPrefs.getRecoveryLogSince(ctx, baseline)
            logView.text = if (lines.isEmpty()) "…" else lines.joinToString("\n")
            logScroll.post { logScroll.fullScroll(android.view.View.FOCUS_DOWN) }
            if (answered) {
                header.text = ctx.getString(R.string.probe_ok, cx.ring.utils.ConnectionHealth.inboundKindLabel(ctx, kind))
                header.setTextColor(yellow)
            } else {
                header.text = ctx.getString(R.string.probe_fail, 60)
                header.setTextColor(cx.ring.sk.skColor(cx.ring.sk.SkRole.DANGER))
                dialog.getButton(android.content.DialogInterface.BUTTON_NEUTRAL)?.apply {
                    visibility = View.VISIBLE
                    styleDialogButton(this)
                }
            }
        }
        if (!started) { Flash.show(ctx, ctx.getString(R.string.probe_already_running)); return }

        dialog.setOnDismissListener { mFgWatchdogHandler.removeCallbacks(poller) }
        dialog.show()
        dialog.window?.setBackgroundDrawable(AppCompatResources.getDrawable(ctx, R.drawable.dialog_black_yellow))
        // Recover is hidden until a failed verdict reveals it.
        dialog.getButton(android.content.DialogInterface.BUTTON_NEUTRAL)?.apply {
            visibility = View.GONE
            setOnClickListener {
                cx.ring.utils.ConnectionWatchdog.recoverNow(ctx.applicationContext, mAccountService)
                updateLightningIcon(); refreshLightningAtSettle()
                dialog.dismiss()
                Flash.show(ctx, ctx.getString(R.string.tip_flash))
            }
        }
        styleDialogButton(dialog.getButton(android.content.DialogInterface.BUTTON_NEGATIVE))
        poller.run()
    }

    private fun styleDialogButton(button: android.widget.Button?) {
        val b = button ?: return
        val yellow = cx.ring.sk.skColor(cx.ring.sk.SkRole.ACCENT)
        b.setTextColor(yellow)
        if (b is com.google.android.material.button.MaterialButton) {
            b.backgroundTintList = android.content.res.ColorStateList.valueOf(cx.ring.sk.skColor(cx.ring.sk.SkRole.BACKGROUND))
            b.strokeColor = android.content.res.ColorStateList.valueOf(yellow)
            b.strokeWidth = (2 * resources.displayMetrics.density).toInt()
        } else {
            b.setBackgroundResource(R.drawable.dialog_black_yellow)
        }
    }

    /** Render the all-accounts connection status into [container] with avatars: a verdict line, then
     *  one row per account (avatar + name + TRUE health). Transient sync connections are not failures,
     *  so health = registered + actually-syncing (ConnectionHealth.classify); only OFFLINE / NOT_SYNCING
     *  read as a problem. */
    private fun populateConnectionStatusView(
        container: android.widget.LinearLayout,
        loaded: List<DlgAcct>,
        now: Long,
        avatars: Map<String, android.graphics.drawable.Drawable>,
        contactAvatars: MutableMap<String, android.graphics.drawable.Drawable>,
        expanded: Set<String>,
        onToggle: (String) -> Unit,
    ) {
        val ctx = container.context
        val d = ctx.resources.displayMetrics.density
        val H = cx.ring.utils.ConnectionHealth
        val red = cx.ring.utils.ColorPrefs.getColor(ctx, cx.ring.utils.ColorPrefs.MONITOR_PROBLEM)
        val amber = cx.ring.utils.ColorPrefs.getColor(ctx, cx.ring.utils.ColorPrefs.MONITOR_CONNECTING)
        val healthyCol = cx.ring.utils.ColorPrefs.getColor(ctx, cx.ring.utils.ColorPrefs.MONITOR_HEALTHY)
        val connectedCol = cx.ring.utils.ColorPrefs.getColor(ctx, cx.ring.utils.ColorPrefs.MONITOR_CONNECTED)
        val idleCol = cx.ring.utils.ColorPrefs.getColor(ctx, cx.ring.utils.ColorPrefs.MONITOR_IDLE)
        val offlineCol = cx.ring.utils.ColorPrefs.getColor(ctx, cx.ring.utils.ColorPrefs.MONITOR_OFFLINE)
        val grey = cx.ring.sk.skColor(cx.ring.sk.SkRole.TEXT_SECONDARY)
        container.removeAllViews()
        fun text(s: CharSequence, color: Int, bold: Boolean = false, sizeSp: Float = 14f, padL: Int = 0, padT: Int = 0) =
            TextView(ctx).apply {
                text = s; setTextColor(color); setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, sizeSp)
                if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding((padL * d).toInt(), (padT * d).toInt(), 0, 0)
            }
        val myUris = loaded.mapNotNull { it.ac.uri.takeIf(String::isNotEmpty) }.toSet()
        val myOnlineUris = loaded.filter { it.ac.registered && it.ac.uri.isNotEmpty() }.map { it.ac.uri }.toSet()
        // uri -> display name (account names + loaded contact names), for naming the stuck chat.
        val nameOf = HashMap<String, String>()
        loaded.forEach { da ->
            if (da.ac.uri.isNotEmpty()) nameOf[da.ac.uri] = da.ac.name
            da.peers.forEach { (cvm, _) -> cvm.contact.uri.rawRingId?.let { nameOf[it] = cvm.displayName } }
        }
        // Disambiguate the stuck recipient. 白い熊 gave the SAME profile name ("白い熎") to more than one
        // account, so a bare "→ 白い熎" is ambiguous (even self-referential) — 2026-07-24. Show the
        // profile name plus, when it differs, the account's username, and always the id tail.
        val sibByUri = loaded.filter { it.ac.uri.isNotEmpty() }.associateBy { it.ac.uri }
        fun recipientLabel(uri: String): String {
            val disp = nameOf[uri] ?: uri.take(8)
            val user = sibByUri[uri]?.ac?.name?.takeIf { it.isNotBlank() && it != disp }
            val tail = uri.take(8)
            return if (user != null) "$disp ($user · $tail)" else "$disp · $tail"
        }
        fun healthOf(da: DlgAcct): cx.ring.utils.ConnectionHealth.Health {
            // Use the raw connection list (ac.peers), not the contact-keyed da.peers — so health stays
            // accurate even when the contact roster timed out (da.peers empty but connections known).
            val cn = da.ac.peers.any { (_, c) -> c.any { it.status == AccountService.ConnectionStatus.Connected } }
            val at = da.ac.peers.any { (_, c) -> c.any { it.status != AccountService.ConnectionStatus.Connected } }
            val stuck = mAccountService.getAccount(da.ac.accountId)
                ?.let { H.accountStuckConvUris(it, now, myUris).isNotEmpty() } ?: false
            return H.classify(da.ac.registered, cn, stuck, at,
                cx.ring.utils.ConnectionWatchdog.accountVerifiedDeaf(da.ac.accountId),
                cx.ring.utils.ConnectionWatchdog.accountProbing(da.ac.accountId))
        }
        val ranked = loaded.sortedBy { if (H.isProblem(healthOf(it))) 0 else 1 }   // problems on top
        val problems = loaded.count { H.isProblem(healthOf(it)) }
        container.addView(text(
            if (problems > 0) ctx.getString(R.string.conn_dash_need_attention, problems) else ctx.getString(R.string.conn_dash_all_healthy),
            if (problems > 0) red else healthyCol, bold = true, sizeSp = 15f))
        container.addView(text(ctx.getString(R.string.conn_dash_network, networkLabel() ?: ctx.getString(R.string.conn_dash_network_none)), grey, sizeSp = 12f))
        // Push-leg surface: which backend/endpoint the accounts are registered against and when a
        // real push last arrived — the verification line for endpoint switches (e.g. self-hosted
        // ntfy) and for judging the leg at a glance.
        // "no endpoint" alone never said WHY, and the why is the whole difference between "quiet"
        // and "this phone can never receive a push" (2026-09-11). Same text, plus the reason and
        // in red when the leg is impossible rather than merely idle.
        val pushReason = cx.ring.utils.PushProvider.shortReason(ctx)
        container.addView(text(ctx.getString(R.string.conn_dash_push, run {
            val app = cx.ring.application.JamiApplication.instance
            val endpoint = app?.pushToken?.first?.takeIf { it.isNotEmpty() }?.let {
                if (it.length > 44) it.take(44) + "…" else it
            } ?: ctx.getString(R.string.conn_dash_push_none)
            val last = cx.ring.utils.PushEvidence.lastRealPushMs
            val age = if (last == 0L) "—" else "${(System.currentTimeMillis() - last) / 1000}s"
            "${app?.pushPlatform ?: "?"} · $endpoint · rx $age" +
                (pushReason?.let { "\n⚠ $it" } ?: "")
        }), if (pushReason != null) red else grey, sizeSp = 12f))
        for (da in ranked) {
            val ac = da.ac
            val health = healthOf(da)
            val word = when (health) {
                cx.ring.utils.ConnectionHealth.Health.HEALTHY -> ctx.getString(R.string.conn_state_healthy)
                cx.ring.utils.ConnectionHealth.Health.CONNECTING -> ctx.getString(R.string.conn_state_connecting)
                cx.ring.utils.ConnectionHealth.Health.NOT_SYNCING -> ctx.getString(R.string.conn_state_not_syncing)
                cx.ring.utils.ConnectionHealth.Health.DEAF -> ctx.getString(R.string.conn_state_deaf)
                cx.ring.utils.ConnectionHealth.Health.OFFLINE -> ctx.getString(R.string.conn_state_offline)
            }
            val col = when (health) {
                cx.ring.utils.ConnectionHealth.Health.HEALTHY -> healthyCol
                cx.ring.utils.ConnectionHealth.Health.CONNECTING -> amber
                else -> red
            }
            val acctExpanded = ac.accountId in expanded
            val stuckConvs = mAccountService.getAccount(ac.accountId)
                ?.let { H.accountStuckConvs(it, now, myUris) } ?: emptyList()
            // Only FAULT-class (red) messages count as the account's "N msg stuck" — a benign
            // PENDING message to an away contact never makes the account look broken (白い熎).
            val faultCount = stuckConvs.count { it.severity == cx.ring.utils.ConnectionHealth.StuckSeverity.FAULT }
            // Account header: triangle + avatar + name/health, tap to fold/unfold; a per-account
            // ⚡ recover-flash on the right recovers just this account.
            val header = android.widget.LinearLayout(ctx).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, (12 * d).toInt(), 0, 0)
                setOnClickListener { onToggle(ac.accountId) }
                descTip(this, ctx.getString(R.string.tip_account_row))
            }
            header.addView(text(if (acctExpanded) "▼" else "▶", col, bold = true, sizeSp = 13f).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = (8 * d).toInt() }
            })
            val s = (40 * d).toInt()
            header.addView(ImageView(ctx).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(s, s).apply { marginEnd = (10 * d).toInt() }
                avatars[ac.accountId]?.let { av ->
                    // The avatar's dot must match the HEALTH verdict, not bare registration — a red
                    // NOT SYNCING row with a yellow dot is a contradiction (白い熊, 2026-07-24).
                    (av as? cx.ring.views.AvatarDrawable)?.setPresenceStatus(when {
                        cx.ring.utils.ConnectionHealth.isProblem(health) -> net.jami.model.Contact.PresenceStatus.OFFLINE
                        health == cx.ring.utils.ConnectionHealth.Health.CONNECTING -> net.jami.model.Contact.PresenceStatus.AVAILABLE
                        else -> net.jami.model.Contact.PresenceStatus.CONNECTED
                    })
                    setImageDrawable(av)
                }
            })
            val cnt = da.ac.peers.count { (_, c) -> c.any { it.status == AccountService.ConnectionStatus.Connected } }
            val stuckWord = if (faultCount > 0) " (${ctx.getString(R.string.conn_msg_stuck_count, faultCount)})" else ""
            header.addView(text("${ac.name} — $word$stuckWord · ${ctx.getString(R.string.conn_connected_count, cnt)}", col).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            header.addView(ImageView(ctx).apply {
                setImageResource(R.drawable.ic_proxy_flash)
                setColorFilter(cx.ring.sk.skColor(cx.ring.sk.SkRole.ICON))
                layoutParams = android.widget.LinearLayout.LayoutParams((30 * d).toInt(), (30 * d).toInt())
                setPadding((3 * d).toInt(), (3 * d).toInt(), (3 * d).toInt(), (3 * d).toInt())
                descTip(this, ctx.getString(R.string.tip_recover_account))
                setOnClickListener {
                    cx.ring.utils.ConnectionWatchdog.recoverAccount(ctx, mAccountService, ac.accountId)
                    Flash.show(ctx, "${ac.name}: ${ctx.getString(R.string.conn_dash_recovering)}")
                    setColorFilter(cx.ring.sk.skColor(cx.ring.sk.SkRole.MENU_ICON_MESSAGE))
                }
            })
            // Per-account on/off dot, beside the ⚡ and sized to match it (白い熊, 2026-09-15). It is
            // the SAME dot as the search bar's — same drawables, same colour rules (dotLook below is
            // shared with applyStatusDot) — but here a tap switches the account off and on, the
            // manual remedy that on 2026-09-15 cleared a fault no automatic recovery could. An
            // ADDITION: the ⚡ keeps its own tap (recover this account) untouched.
            header.addView(ImageView(ctx).apply {
                // 白い熊, 2026-09-15: 2x the first attempt, which drew an 18dp dot inside the ⚡'s
                // 30dp frame — 2.5x was tried and read as too big. The DOT is what grows, so the
                // inset shrinks as the box does not: 40dp box, 2dp inset, 36dp of actual dot,
                // exactly twice the original and the same 40dp as the account avatar beside it.
                val size = (40 * d).toInt()
                layoutParams = android.widget.LinearLayout.LayoutParams(size, size).apply { marginStart = (4 * d).toInt() }
                setPadding((2 * d).toInt(), (2 * d).toInt(), (2 * d).toInt(), (2 * d).toInt())
                descTip(this, ctx.getString(R.string.tip_account_toggle))
                // `ac` here is an AccountConnections view-model; the on/off flag lives on the
                // real Account, so resolve it each time rather than caching a stale copy.
                fun enabledNow() = mAccountService.getAccount(ac.accountId)?.isEnabled ?: ac.registered
                fun render() {
                    val (filled, colour) = dotLook(ctx, enabledNow(), health)
                    setImageResource(if (filled) R.drawable.ic_status_online else R.drawable.ic_status_offline)
                    imageTintList = android.content.res.ColorStateList.valueOf(colour)
                }
                render()
                setOnClickListener {
                    val turnOn = !enabledNow()
                    mAccountService.setAccountEnabled(ac.accountId, turnOn)
                    // Reflect it immediately: isEnabled is updated asynchronously from the daemon,
                    // so paint from the intent rather than waiting for the account to catch up.
                    mAccountService.getAccount(ac.accountId)?.isEnabled = turnOn
                    render()
                    Flash.show(ctx, "${ac.name}: ${ctx.getString(
                        if (turnOn) R.string.conn_dash_acct_on else R.string.conn_dash_acct_off)}")
                }
            })
            container.addView(header)
            // Disambiguate same-named accounts (e.g. two 白い熊): the id tail — which matches the tokens
            // in the history below (e.g. "41c041…") — plus the Jami address. (2026-07-23, 白い熊.)
            container.addView(text("id ${ac.accountId.take(8)} · ${ac.uri.removePrefix("jami:").take(18)}", grey, sizeSp = 11f, padL = 48))
            // The DHT proxy this account sits on, what it last answered, and the last move to another
            // one (2026-12-05: two accounts were offline on one proxy and nothing on screen named it).
            cx.ring.utils.ProxyGuard.view(ac.accountId)?.let { pv ->
                val k = pv.result.kind
                val res = when (k) {
                    cx.ring.utils.ProxyGuard.Kind.REGISTERED -> ctx.getString(R.string.conn_proxy_r_registered)
                    cx.ring.utils.ProxyGuard.Kind.OK -> ctx.getString(R.string.conn_proxy_r_ok, pv.result.code)
                    cx.ring.utils.ProxyGuard.Kind.REFUSED -> ctx.getString(R.string.conn_proxy_r_refused)
                    cx.ring.utils.ProxyGuard.Kind.RESET -> ctx.getString(R.string.conn_proxy_r_reset)
                    cx.ring.utils.ProxyGuard.Kind.TIMEOUT -> ctx.getString(R.string.conn_proxy_r_timeout)
                    cx.ring.utils.ProxyGuard.Kind.DNS -> ctx.getString(R.string.conn_proxy_r_dns)
                    cx.ring.utils.ProxyGuard.Kind.HTTP_ERROR -> ctx.getString(R.string.conn_proxy_r_http_error, pv.result.code)
                    cx.ring.utils.ProxyGuard.Kind.OTHER -> ctx.getString(R.string.conn_proxy_r_other)
                    cx.ring.utils.ProxyGuard.Kind.NONE -> ctx.getString(R.string.conn_proxy_r_none)
                }
                val failing = k != cx.ring.utils.ProxyGuard.Kind.REGISTERED && k != cx.ring.utils.ProxyGuard.Kind.OK &&
                    k != cx.ring.utils.ProxyGuard.Kind.NONE
                val age = cx.ring.utils.ConnectionHealth.ageLabel(ctx, (now - pv.resultAtMs).coerceAtLeast(0L))
                container.addView(text(ctx.getString(R.string.conn_proxy_line, pv.proxy.ifEmpty { "—" }, res, age),
                    if (failing) red else grey, sizeSp = 11f, padL = 48))
                if (pv.lastSwitchAtMs != 0L && now - pv.lastSwitchAtMs < 24 * 3_600_000L)
                    container.addView(text(ctx.getString(R.string.conn_proxy_switched,
                        cx.ring.utils.ConnectionHealth.ageLabel(ctx, (now - pv.lastSwitchAtMs).coerceAtLeast(0L)), pv.lastSwitch),
                        grey, sizeSp = 11f, padL = 48))
            }
            // Stuck-message sub-rows — always shown (the problem the user must see). Each names the
            // recipient unambiguously, shows how long it's been stuck + what kind of message, and is
            // TAPPABLE → opens that conversation. COLOUR is the cause (白い熊, 2026-07-24): FAULT = red
            // ("not delivered" — a same-device stall or a live peer that never ACKed, ours to fix);
            // PENDING = blue ("delivering…" — the recipient is simply away, benign, we're attempting).
            val faultCol = red
            val pendingCol = amber   // MONITOR_CONNECTING (blue) — "in progress / attempting"
            for (sc in stuckConvs.distinctBy { it.convId }) {
                val fault = sc.severity == cx.ring.utils.ConnectionHealth.StuckSeverity.FAULT
                val age = cx.ring.utils.ConnectionHealth.ageLabel(ctx, now - sc.timestamp)
                val kind = if (sc.isFile) "📎 " + sc.preview
                    else if (sc.preview.isNotEmpty()) "💬 " + sc.preview
                    else ctx.getString(R.string.conn_msg_text)
                val head = if (fault)
                    ctx.getString(R.string.conn_msg_not_delivered, recipientLabel(sc.memberUri))
                else ctx.getString(R.string.conn_msg_pending, recipientLabel(sc.memberUri))
                // What is TRUE about this message (2026-12-05: the line said "opening a channel" for 47
                // minutes in which not one dial was made). A dial in the last 40 s is a channel being
                // asked for; otherwise the message waits for the recipient's device, and the line says
                // when its devices were last asked and when they will be asked again.
                val rd = cx.ring.utils.ConnectionWatchdog.stuckRedial(ac.accountId, sc.memberUri)
                val awayNote = if (!fault) " · " + (when {
                    rd != null && rd.first != 0L && now - rd.first < 40_000L -> ctx.getString(R.string.conn_peer_dialling)
                    sc.presence == net.jami.model.Contact.PresenceStatus.AVAILABLE -> ctx.getString(R.string.conn_peer_announced)
                    else -> ctx.getString(R.string.conn_peer_away)
                }) + (when {
                    rd == null -> ""
                    rd.first != 0L -> " · " + ctx.getString(R.string.conn_peer_redial,
                        cx.ring.utils.ConnectionHealth.ageLabel(ctx, (now - rd.first).coerceAtLeast(0L)),
                        cx.ring.utils.ConnectionHealth.ageLabel(ctx, (rd.second - now).coerceAtLeast(0L)))
                    else -> " · " + ctx.getString(R.string.conn_peer_redial_first,
                        cx.ring.utils.ConnectionHealth.ageLabel(ctx, (rd.second - now).coerceAtLeast(0L)))
                }) else ""
                container.addView(text("$head$awayNote\n   $age · $kind ▸", if (fault) faultCol else pendingCol, sizeSp = 13f, padL = 48, padT = 4).apply {
                    setOnClickListener {
                        mConnStatusDialog?.dismiss(); mConnStatusDialog = null
                        startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,
                            cx.ring.utils.ConversationPath.toUri(ac.accountId, net.jami.model.Uri.fromString(sc.convId)),
                            ctx, cx.ring.client.HomeActivity::class.java))
                    }
                })
            }
            if (acctExpanded) {
                val sorted = da.peers.sortedWith(compareBy({ (_, conns) ->
                    when { conns.any { it.status == AccountService.ConnectionStatus.Connected } -> 0
                           conns.isNotEmpty() -> 1; else -> 2 }
                }, { (cvm, _) -> cvm.displayName.lowercase() }))
                for ((cvm, conns) in sorted) {
                    val connected = conns.any { it.status == AccountService.ConnectionStatus.Connected }
                    val attempting = conns.isNotEmpty() && !connected
                    val peerKey = cvm.contact.uri.rawRingId ?: cvm.contact.uri.uri
                    val (st, sc) = when {
                        connected -> ctx.getString(R.string.conn_state_connected) to connectedCol
                        attempting -> ctx.getString(R.string.conn_state_connecting) to idleCol
                        // Verified unreachable (stuck msg, no channel) — red word, matching the red dot.
                        net.jami.utils.PeerReachability.isUnreachable(ac.accountId, peerKey) ->
                            ctx.getString(R.string.conn_state_unreachable) to red
                        peerKey in myOnlineUris || cvm.presence != net.jami.model.Contact.PresenceStatus.OFFLINE ->
                            ctx.getString(R.string.conn_state_reachable) to connectedCol
                        else -> ctx.getString(R.string.conn_state_peer_offline) to offlineCol
                    }
                    val ckey = "${ac.accountId}|$peerKey"
                    val cExpanded = ckey in expanded
                    // Contact row: small fold arrow + small avatar + name + status, tap to fold/unfold.
                    val crow = android.widget.LinearLayout(ctx).apply {
                        orientation = android.widget.LinearLayout.HORIZONTAL
                        gravity = android.view.Gravity.CENTER_VERTICAL
                        setPadding((40 * d).toInt(), (6 * d).toInt(), 0, 0)
                        setOnClickListener { onToggle(ckey) }
                    }
                    crow.addView(text(if (cExpanded) "▾" else "▸", sc, bold = true, sizeSp = 11f).apply {
                        layoutParams = android.widget.LinearLayout.LayoutParams(
                            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = (6 * d).toInt() }
                    })
                    val cs = (28 * d).toInt()
                    crow.addView(ImageView(ctx).apply {
                        layoutParams = android.widget.LinearLayout.LayoutParams(cs, cs).apply { marginEnd = (8 * d).toInt() }
                        setImageDrawable(contactAvatars.getOrPut(peerKey) {
                            cx.ring.views.AvatarDrawable.Builder().withContact(cvm).withPresence(true)
                                .withOnlineState(cvm.presence).withCircleCrop(true).build(ctx)
                        })
                    })
                    crow.addView(text("${cvm.displayName} — $st", sc, sizeSp = 13f))
                    container.addView(crow)
                    // 3rd level: this contact's device connections (the monitor's deepest detail).
                    if (cExpanded) {
                        if (conns.isEmpty())
                            container.addView(text(ctx.getString(R.string.conn_no_active), grey, sizeSp = 12f, padL = 84, padT = 2))
                        for (conn in conns.sortedByDescending { it.status == AccountService.ConnectionStatus.Connected }) {
                            val stage = when (conn.status) {
                                AccountService.ConnectionStatus.Waiting -> ctx.getString(R.string.conn_state_waiting)
                                AccountService.ConnectionStatus.Connecting -> ctx.getString(R.string.conn_state_connecting)
                                AccountService.ConnectionStatus.ICE -> ctx.getString(R.string.conn_state_ice)
                                AccountService.ConnectionStatus.TLS -> ctx.getString(R.string.conn_state_tls)
                                AccountService.ConnectionStatus.Connected -> conn.remoteAddress ?: ctx.getString(R.string.conn_state_connected)
                            }
                            val isC = conn.status == AccountService.ConnectionStatus.Connected
                            val ch = if (isC && conn.channels.isNotEmpty()) "  · ${ctx.getString(R.string.conn_channels, conn.channels.size)}" else ""
                            container.addView(text("↳ ${conn.device.take(8)}…  $stage$ch",
                                if (isC) connectedCol else idleCol, sizeSp = 12f, padL = 84, padT = 2))
                        }
                    }
                }
                // Per-account filtered history: recovery-log lines that name this account (6-char id).
                val idTag = ac.accountId.take(6)
                val acctLog = cx.ring.utils.UiPrefs.getRecoveryLog(ctx).filter { it.contains(idTag) }
                if (acctLog.isNotEmpty()) {
                    container.addView(text(ctx.getString(R.string.conn_acct_history), amber, bold = true, sizeSp = 12f, padL = 40, padT = 6))
                    container.addView(text(acctLog.reversed().joinToString("\n"), grey, sizeSp = 11f, padL = 40, padT = 2))
                }
            }
        }
        // Merged recovery log at the bottom of the dashboard.
        container.addView(android.view.View(ctx).apply {
            setBackgroundColor(cx.ring.sk.skColor(cx.ring.sk.SkRole.PRESSED))
            layoutParams = android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.MATCH_PARENT, (1 * d).toInt()).apply { topMargin = (12 * d).toInt(); bottomMargin = (8 * d).toInt() }
        })
        container.addView(text(ctx.getString(R.string.conn_dash_history), healthyCol, bold = true, sizeSp = 15f))
        val log = cx.ring.utils.UiPrefs.getRecoveryLog(ctx)
        container.addView(text(if (log.isEmpty()) ctx.getString(R.string.conn_dash_history_none) else log.reversed().joinToString("\n"),
            grey, sizeSp = 11f, padT = 2).apply { setTextIsSelectable(true) })
    }

    private fun networkLabel(): String? {
        val ctx = context ?: return null
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
        val n = cm.activeNetwork ?: return null
        val caps = cm.getNetworkCapabilities(n) ?: return null
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> ctx.getString(R.string.sk_conn_net_cellular)
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> ctx.getString(R.string.sk_conn_net_ethernet)
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
            else -> ctx.getString(R.string.sk_conn_net_other)
        }
    }

    /** Long-press the dot / "Reconnect now": bring every account fully online, re-enabling any
     *  that are Offline/disabled — not just nudging connectivity on already-enabled ones.
     *  The dot blinks hollow→filled as the account re-registers (built-in feedback). */
    private fun reconnectAllWithFeedback() {
        mAccountService.forceReconnectAllAccounts()
        showReconnectFlash(getString(R.string.sk_conn_home_reconnecting))
    }

    /**
     * "Sync now" — the visible top-bar sync icon (left of the connection dot). Re-registers every
     * account, which re-bootstraps each swarm and re-fetches pending commits — this is what clears
     * inter-account (same-device) messages that strand under DHT-proxy mode (the proxy-on tradeoff:
     * a deactivated receiver misses the swarm-sync notification). Same machinery as the dot's
     * long-press reconnect, surfaced on the Sync long-press with sync-worded feedback.
     */
    private fun syncAllWithFeedback() {
        cx.ring.utils.ConnectionWatchdog.manualRecover(requireContext(), mAccountService)
        showReconnectFlash(getString(R.string.sk_conn_home_recovering))
    }

    /** Tap Sync: show the online-recovery event log (stale detected, recovered, backoff, …). */
    private fun showRecoveryLogDialog() {
        val ctx = context ?: return
        val d = ctx.resources.displayMetrics.density
        val log = cx.ring.utils.UiPrefs.getRecoveryLog(ctx)
        val logText = if (log.isEmpty()) ctx.getString(R.string.sk_conn_log_empty) else log.reversed().joinToString("\n")
        val tv = TextView(ctx).apply {
            this.text = logText
            setTextColor(cx.ring.sk.skColor(cx.ring.sk.SkRole.TEXT))
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding((16 * d).toInt(), (12 * d).toInt(), (16 * d).toInt(), (12 * d).toInt())
            setTextIsSelectable(true)
        }
        val scroll = android.widget.ScrollView(ctx).apply { addView(tv) }
        // Custom title: "Recovery log" left, an "ⓘ Recovery" pill top-right → Online-recovery settings.
        val recoveryPill = TextView(ctx).apply {
            text = ctx.getString(R.string.sk_conn_log_recovery_pill)
            setTextColor(cx.ring.sk.skColor(cx.ring.sk.SkRole.TEXT))
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding((12 * d).toInt(), (5 * d).toInt(), (12 * d).toInt(), (5 * d).toInt())
            background = AppCompatResources.getDrawable(ctx, R.drawable.dialog_black_yellow)
        }
        val titleRow = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding((16 * d).toInt(), (12 * d).toInt(), (12 * d).toInt(), 0)
            addView(TextView(ctx).apply {
                text = ctx.getString(R.string.sk_conn_log_title)
                setTextColor(cx.ring.sk.skColor(cx.ring.sk.SkRole.TEXT))
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 20f)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                layoutParams = android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(recoveryPill)
        }
        val dialog = MaterialAlertDialogBuilder(ctx, R.style.ShiroikumaDialog)
            .setCustomTitle(titleRow)
            .setView(scroll)
            .setPositiveButton(R.string.conn_dash_close, null)
            // Clear is the NEUTRAL button so it sits bottom-LEFT, away from Close. Guarded below:
            // a tap only warns; it clears the log only on a long-tap (prevents accidental loss).
            .setNeutralButton(R.string.data_meter_clear, null)
            .create()
        dialog.show()
        dialog.window?.setBackgroundDrawable(AppCompatResources.getDrawable(ctx, R.drawable.dialog_black_yellow))
        recoveryPill.setOnClickListener { (activity as? HomeActivity)?.goToAdvancedSettings(openFonts = true); dialog.dismiss() }
        styleDialogButton(dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE))
        dialog.getButton(android.content.DialogInterface.BUTTON_NEUTRAL)?.let { clearBtn ->
            styleDialogButton(clearBtn)
            clearBtn.setOnClickListener {
                Flash.show(ctx, ctx.getString(R.string.sk_conn_log_clear_hint),
                    android.widget.Toast.LENGTH_LONG)
            }
            clearBtn.setOnLongClickListener {
                cx.ring.utils.UiPrefs.clearRecoveryLog(ctx)
                Flash.show(ctx, ctx.getString(R.string.sk_conn_log_cleared))
                dialog.dismiss()
                true
            }
        }
    }

    /** Brief flash — the shared [Flash] style (black / yellow text + border, settable). */
    private fun showReconnectFlash(msg: String) {
        Flash.show(context, msg)
    }

    /**
     * Diagnostic: report whether any conversation is genuinely sharing your live location, and let
     * you stop it. Binds the service read-only (flags = 0, so it never creates/starts it): if no
     * real share is running the bind simply never connects → we say "none". A real share is a
     * running foreground service; a service that merely shows as "running" in a battery/service
     * inspector with no notification is an idle binding, not a share.
     */
    private fun showLocationSharingStatus() {
        val ctx = requireContext()
        val disposables = CompositeDisposable()
        var bound = false
        var connected = false
        val dialog = MaterialAlertDialogBuilder(ctx, R.style.ShiroikumaDialog)
            .setTitle(R.string.location_status_title)
            .setMessage(R.string.location_status_checking)
            .setPositiveButton(android.R.string.ok, null)
            .setNeutralButton(R.string.location_status_stop_all, null)
            .create()

        fun showStopButton(show: Boolean) {
            dialog.getButton(DialogInterface.BUTTON_NEUTRAL)?.visibility = if (show) View.VISIBLE else View.GONE
        }

        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                connected = true
                val service = (binder as? LocationSharingService.LocalBinder)?.service ?: return
                disposables.add(service.contactSharing
                    .firstElement()
                    .observeOn(DeviceUtils.uiScheduler)
                    .subscribe { paths ->
                        if (paths.isEmpty()) {
                            dialog.setMessage(getString(R.string.location_status_none))
                            showStopButton(false)
                        } else {
                            showStopButton(true)
                            dialog.getButton(DialogInterface.BUTTON_NEUTRAL)?.setOnClickListener {
                                try {
                                    ctx.startService(Intent(LocationSharingService.ACTION_STOP)
                                        .setClass(ctx, LocationSharingService::class.java))
                                } catch (_: Exception) {}
                                dialog.dismiss()
                            }
                            disposables.add(Observable.fromIterable(paths)
                                .flatMapSingle { p ->
                                    mConversationFacade.observeConversation(p.accountId, p.conversationUri, false)
                                        .firstOrError().map { it.title } }
                                .toList()
                                .observeOn(DeviceUtils.uiScheduler)
                                .subscribe({ titles ->
                                    dialog.setMessage(getString(R.string.location_status_active,
                                        titles.joinToString("\n• ", prefix = "• ")))
                                }, {
                                    dialog.setMessage(getString(R.string.location_status_active, "(${paths.size})"))
                                }))
                        }
                    })
            }
            override fun onServiceDisconnected(name: ComponentName?) {}
        }

        dialog.setOnShowListener { showStopButton(false) }
        dialog.setOnDismissListener {
            if (bound) try { ctx.unbindService(connection) } catch (_: Exception) {}
            disposables.dispose()
        }
        dialog.show()
        // M3 overrides windowBackground with its own surface, so re-apply the canonical black fill +
        // 2dp yellow border + yellow buttons after show() (the helper the fork's other dialogs use).
        cx.ring.utils.DialogTheme.theme(dialog, ctx)

        bound = try {
            ctx.bindService(Intent(ctx, LocationSharingService::class.java), connection, 0)
        } catch (_: Exception) { false }

        // flags=0 to a not-running service never connects → after a short grace, report "none".
        view?.postDelayed({
            if (!connected && dialog.isShowing) {
                dialog.setMessage(getString(R.string.location_status_none))
                showStopButton(false)
            }
        }, 800)
    }

    override fun onStop() {
        super.onStop()
        mFgWatchdogHandler.removeCallbacks(mFgWatchdogRunnable)
        mDisposable.clear()
    }

    private fun adjustLayoutForAccessibility(enabled: Boolean) {
        val params = mBinding?.appBarContainer?.layoutParams as? AppBarLayout.LayoutParams ?: return
        val recyclerView = mSmartListFragment?.getRecyclerView() ?: return

        params.scrollFlags = if (enabled) 0 else (
                AppBarLayout.LayoutParams.SCROLL_FLAG_SCROLL or
                        AppBarLayout.LayoutParams.SCROLL_FLAG_ENTER_ALWAYS or
                        AppBarLayout.LayoutParams.SCROLL_FLAG_SNAP or
                        AppBarLayout.LayoutParams.SCROLL_FLAG_EXIT_UNTIL_COLLAPSED
                )
        mBinding?.appBarContainer?.layoutParams = params
        recyclerView.clipToPadding = enabled
    }

    private fun setPendingRequests(requests: List<Conversation>, previews: List<ConversationItemViewModel>) {
        val binding = mBinding ?: return
        val isFeed = requests.firstOrNull()?.effectiveMode == Conversation.Mode.Feed
        if (conversationBackPressedCallback.isEnabled && (requests.isEmpty() || pendingFeeds != isFeed)) {
            collapsePendingView()
        }
        pendingRequests = requests
        pendingFeeds = isFeed
        pendingAdapter?.update(requests)
        val hasRequests = requests.isNotEmpty()
        binding.invitationCard.apply {
            invitationGroup.isVisible = hasRequests
            invitationReceivedLabel.setText(pendingTitle(isFeed))
            invitationIcon.setImageResource(if (isFeed) R.drawable.ic_feed else R.drawable.new_invitation)
            // The two-tone envelope vector has no theme hook — tint it here (its only runtime
            // reference) from the same settable role as the badge border, so it follows the theme.
            // The Feed icon takes the same tint.
            invitationIcon.imageTintList = android.content.res.ColorStateList.valueOf(
                cx.ring.utils.ColorPrefs.getColor(requireContext(), cx.ring.utils.ColorPrefs.BADGE_BORDER))
            invitationBadge.text = NumberFormat.getIntegerInstance().format(requests.size)
            invitationReceivedTxt.text = previews.joinToString(", ") { it.title }
        }
        updateAppBarLayoutBottomPadding(hasRequests)
    }

    fun handleIntent(intent: Intent) {
        when (intent.action) {
            Intent.ACTION_CALL -> {
                expandSearchActionView()
                mSearchView?.setQuery(intent.dataString, true)
            }

            Intent.ACTION_DIAL -> {
                expandSearchActionView()
                mSearchView?.setQuery(intent.dataString, false)
            }

            Intent.ACTION_SEARCH -> {
                expandSearchActionView()
                mSearchView?.setQuery(intent.getStringExtra(SearchManager.QUERY), true)
            }

            NotificationService.NOTIF_TRUST_REQUEST_MULTIPLE -> {
                mDisposable.add(mAccountService.currentAccountSubject
                    .switchMap { it.getPendingSubject() }
                    .firstOrError()
                    .observeOn(DeviceUtils.uiScheduler)
                    .subscribe({ list ->
                        val (feeds, invitations) = list.partition { it.effectiveMode == Conversation.Mode.Feed }
                        val isFeed = invitations.isEmpty()
                        mBinding?.conversationFilterBar?.conversationFilters?.check(
                            if (isFeed) R.id.filter_feeds else R.id.filter_all
                        )
                        pendingRequests = if (isFeed) feeds else invitations
                        pendingFeeds = isFeed
                        if (pendingRequests.isNotEmpty()) expandPendingView()
                    }, { error ->
                        Log.e(TAG, "Unable to open pending requests", error)
                    })
                )
            }

            else -> {}
        }
    }

    override fun showDonationReminder(show: Boolean) {
        mBinding?.appBar?.let {
            TransitionManager.beginDelayedTransition(it, AutoTransition())
        }
        mBinding?.donationCard?.donationCard?.isVisible = show
        mBinding?.fragmentContainer?.getFragment<SmartListFragment>()?.scrollToTop()
    }

    override fun onQueryTextSubmit(query: String?) = true

    override fun onQueryTextChange(newText: String): Boolean {
        querySubject.onNext(newText)
        return true
    }

    private fun goToQRFragment() {
        // Hide keyboard to prevent any glitch.
        val accountUri = mAccountService.currentAccount?.uri ?: return
        (requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(requireView().windowToken, 0)

        QRCodeFragment.newInstance(
            QRCodeFragment.MODE_SHARE or QRCodeFragment.MODE_SCAN,
            QRCodeFragment.MODE_SCAN,
            Uri.fromString(accountUri)
        ).show(parentFragmentManager, QRCodeFragment.TAG)

        collapseSearchActionView()
    }

    private fun startNewSwarm() {
        ContactPickerFragment().show(parentFragmentManager, ContactPickerFragment.TAG)
        collapseSearchActionView()
    }

    private fun startNewFeed() {
        val account = mAccountService.currentAccount ?: return
        if (account.isSip || parentFragmentManager.findFragmentByTag(CreateFeedFragment.TAG) != null)
            return
        CreateFeedFragment.newInstance(account.accountId)
            .show(parentFragmentManager, CreateFeedFragment.TAG)
        collapseSearchActionView()
    }

    private fun expandSearchActionView() {
        mBinding?.searchView?.show()
    }

    fun collapseSearchActionView() {
        mBinding?.searchView?.hide()
    }

    /** Prevent appbar to be collapsed by direct scroll. */
    private fun disableAppBarScroll() {
        (mBinding!!.appBar.layoutParams as CoordinatorLayout.LayoutParams).behavior =
            AppBarLayout.Behavior().apply {
                setDragCallback(object : DragCallback() {
                    override fun canDrag(appBarLayout: AppBarLayout): Boolean = false
                })
            }
    }

    companion object {
        private val TAG = HomeFragment::class.simpleName!!
        private const val STATE_CONVERSATION_FILTER = "conversation_filter"
        private const val STATE_LIST_FILTER = "list_filter"
    }

}