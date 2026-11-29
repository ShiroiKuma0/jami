/*
 * Copyright (C) 2004-2026 Savoir-faire Linux Inc.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package cx.ring.fragments

import android.Manifest
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.LayoutTransition
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.*
import android.graphics.drawable.Icon
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.util.Rational
import android.view.*
import android.view.accessibility.AccessibilityManager
import android.view.TextureView.SurfaceTextureListener
import android.view.animation.AlphaAnimation
import android.view.animation.Animation
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.FrameLayout
import android.widget.RelativeLayout
import android.widget.Toast
import cx.ring.utils.Flash
import cx.ring.utils.DeclineMessagesPrefs
import cx.ring.utils.DialogTheme
import cx.ring.utils.showThemed
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.appcompat.content.res.AppCompatResources
import androidx.annotation.StringRes
import androidx.core.view.*
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import cx.ring.R
import cx.ring.adapters.ConfParticipantAdapter
import cx.ring.adapters.ConfParticipantAdapter.ConfParticipantSelected
import cx.ring.adapters.ExtensionsAdapter
import cx.ring.client.*
import cx.ring.databinding.FragCallBinding
import cx.ring.mvp.BaseSupportFragment
import cx.ring.extensions.ExtensionUtils
import cx.ring.service.DRingService
import cx.ring.settings.extensionssettings.ExtensionDetails
import cx.ring.utils.ActionHelper
import cx.ring.utils.BottomSheetTheme
import cx.ring.utils.ContentUri
import cx.ring.utils.ConversationPath
import cx.ring.utils.DeviceUtils.isTablet
import cx.ring.utils.MediaButtonsHelper.MediaButtonsHelperCallback
import cx.ring.views.AvatarDrawable
import cx.ring.views.CheckableImageButton
import dagger.hilt.android.AndroidEntryPoint
import io.reactivex.rxjava3.disposables.CompositeDisposable
import net.jami.call.CallPresenter
import net.jami.call.CallView
import net.jami.daemon.JamiService
import net.jami.model.Call.CallStatus
import net.jami.model.Conference
import net.jami.model.Conference.ParticipantInfo
import net.jami.model.Contact
import net.jami.model.ContactViewModel
import net.jami.model.Uri
import net.jami.services.DeviceRuntimeService
import net.jami.services.HardwareService
import net.jami.services.HardwareService.AudioOutput
import net.jami.services.HardwareService.AudioState
import net.jami.services.NotificationService
import java.util.*
import javax.inject.Inject
import kotlin.math.max
import kotlin.math.min

@AndroidEntryPoint
class CallFragment : BaseSupportFragment<CallPresenter, CallView>(), CallView,
    MediaButtonsHelperCallback {
    private var binding: FragCallBinding? = null
    private var mOrientationListener: OrientationEventListener? = null
    private var mScreenWakeLock: PowerManager.WakeLock? = null
    private var mCurrentOrientation = 0
    private var mPreviewWidth = 720
    private var mPreviewHeight = 1280
    private var mPreviewSurfaceWidth = 0
    private var mPreviewSurfaceHeight = 0
    private var isInPIP = false
    private var isOnHold = false
    private lateinit var mProjectionManager: MediaProjectionManager
    private var mBackstackLost = false
    private var confAdapter: ConfParticipantAdapter? = null
    private var mConferenceMode = false
    var isChooseExtensionMode = false
        private set
    private var callMediaHandlers: List<ExtensionDetails> ?= null
    private val animation = ValueAnimator().apply { duration = 150 }
    private var previewDrag: PointF? = null
    private val previewSnapAnimation = ValueAnimator().apply {
        duration = 250
        setFloatValues(0f, 1f)
        interpolator = DecelerateInterpolator()
        addUpdateListener { a -> configurePreview(mPreviewSurfaceWidth, a.animatedFraction) }
    }
    private var previewMargin: Float = 0f
    private val previewMargins = IntArray(4)
    private var previewHiddenState = 0f
    private enum class PreviewPosition { LEFT, RIGHT }
    private var previewPosition = PreviewPosition.LEFT
    @Inject
    lateinit var mDeviceRuntimeService: DeviceRuntimeService
    private val mCompositeDisposable = CompositeDisposable()
    private var bottomSheetParams: BottomSheetBehavior<View>? = null
    /** shiroikuma: true while an OUTGOING call is still ringing. The options sheet (which carries the
     *  audio-output/"Earpiece" toggle) is normally gated on the call being ANSWERED, so the ringback
     *  could only ever play in the earpiece. Keeping it available during outgoing ringing lets the
     *  speaker be selected before the other side picks up. */
    private var outgoingRinging = false
    /** shiroikuma: set by a speaker-call launcher shortcut ([KEY_WANT_SPEAKER]) — route the call to
     *  the loudspeaker as soon as the audio state offers it. A one-shot latch: it is cleared the
     *  moment the selection is issued, so the speaker button stays a free toggle afterwards. */
    private var pendingSpeakerRequest = false
    /** shiroikuma: output to restore when un-muting (see [audioMuteClicked]). */
    private var lastNonMuteOutputType: HardwareService.AudioOutputType = HardwareService.AudioOutputType.INTERNAL
    private var extensionsAdapter: ExtensionsAdapter? = null
    private var isVideoMode: Boolean = false
    private var currentAudioState: AudioState? = null
    private var currentAudioHasVideo = false
    private var audioOutputBottomSheetDialog: BottomSheetDialog? = null
    /** shiroikuma: decline-with-message — the open picker, the "open it once the call shows" flag
     *  (notification's Message action), and the finish held back while the save prompt is up. */
    private var declineDialog: androidx.appcompat.app.AlertDialog? = null
    private var openDeclineOnIncoming = false
    private var holdFinish = false
    private var heldFinishReason: CallPresenter.HangupReason? = null

    private val cameraPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { isGranted ->
        if (isGranted) {
            switchCamera()
        }
    }

    override fun initPresenter(presenter: CallPresenter) {
        val args = requireArguments()
        presenter.wantVideo = args.getBoolean(KEY_HAS_VIDEO, false)
        pendingSpeakerRequest = args.getBoolean(KEY_WANT_SPEAKER, false)   // shiroikuma
        openDeclineOnIncoming = args.getBoolean(KEY_OPEN_DECLINE_PICKER, false)   // shiroikuma
        args.getString(KEY_ACTION)?.let { action ->
            if (action == Intent.ACTION_CALL) {
                prepareCall(false)
            } else if (action == Intent.ACTION_VIEW || action == DRingService.ACTION_CALL_ACCEPT) {
                val option = if (action == DRingService.ACTION_CALL_ACCEPT) args.getString(CallPresenter.KEY_ACCEPT_OPTION) else null
                presenter.handleOption(option)
                presenter.initIncomingCall(args.getString(NotificationService.KEY_CALL_ID)!!, action == Intent.ACTION_VIEW)
            }
        }
    }

    fun handleAcceptIntent(option: String?, callId: String?, wantVideo: Boolean) {
        presenter.handleOption(option)
        if (wantVideo)
            acceptClicked()
        else
            acceptAudioClicked()
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        previewMargin = inflater.context.resources.getDimension(R.dimen.call_preview_margin)
        return FragCallBinding.inflate(inflater, container, false)
            .also { b ->
                binding = b
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    //b.participantOverlayContainer.list
                    b.participantOverlayContainer.addOnLayoutChangeListener { v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
                        Log.w(TAG, "OnLayoutChange ${v}, ${left}, ${top}, ${right}, $bottom")
                        updatePipParams()
                    }
                }
                b.callAcceptBtn.setOnClickListener {
                    if(isVideoMode) acceptClicked() else acceptAudioClicked()
                }
                b.callRefuseBtn.setOnClickListener { refuseClicked() }
                b.callSilenceBtn.setOnClickListener { silenceClicked() }   // shiroikuma
                b.callDeclineMsgBtn.setOnClickListener { openDeclinePicker() }   // shiroikuma
                b.callEndBtn.setOnClickListener { refuseClicked() }
                b.callHngUpBtn.setOnClickListener { hangupClicked() }
                b.callHngUpBtn.imageTintList = android.content.res.ColorStateList.valueOf(cx.ring.sk.skColor(cx.ring.sk.SkRole.CALL_DECLINE_GLYPH))
                b.callSpeakerBtn.setOnClickListener { speakerClicked() }
                b.callAudioMuteBtn.setOnClickListener { audioMuteClicked() }   // shiroikuma
                b.callAudioBtBtn.setOnClickListener { audioBluetoothClicked() }   // shiroikuma
                b.callMicBtn.setOnClickListener { micClicked() }
                b.callRecordBtn.setOnClickListener { recordClicked() }   // shiroikuma
                b.callVideocamBtn.setOnClickListener { switchCamera() }
                b.callSharescreenBtn.setOnClickListener { shareScreenClicked() }
                b.addParticipantBtn.setOnClickListener { addParticipantClicked() }
                b.callDialpadBtn.setOnClickListener { displayDialPadKeyboard() }
                b.callRaiseHandBtn.setOnClickListener { raiseHandClicked() }
                b.callExtensionsBtn.setOnClickListener { extensionsButtonClicked() }
                b.callCameraFlipBtn.setOnClickListener { cameraFlip() }
                b.callResumeBtn.setOnClickListener { presenter.resumeCallFromHold() }
                b.callHoldEndBtn.setOnClickListener { refuseClicked() }
                setToggleDescription(
                    b.callMicBtn,
                    R.string.action_call_mic_mute,
                    R.string.action_call_mic_unmute
                )
                setToggleDescription(
                    b.callVideocamBtn,
                    R.string.action_call_camera_off,
                    R.string.action_call_camera_on
                )
                setToggleDescription(
                    b.callSharescreenBtn,
                    R.string.screen_share_btn_description,
                    R.string.action_call_stop_screen_share
                )
                setToggleDescription(
                    b.callRaiseHandBtn,
                    R.string.bottomSheet_raiseHand_btn,
                    R.string.action_call_lower_hand
                )
                setToggleDescription(
                    b.callExtensionsBtn,
                    R.string.action_call_show_extensions,
                    R.string.action_call_show_participants
                )
                bottomSheetParams = binding?.callOptionsBottomSheet?.let { BottomSheetBehavior.from(it) }
            }.root
    }

    private fun setToggleDescription(
        button: CheckableImageButton,
        @StringRes uncheckedLabel: Int,
        @StringRes checkedLabel: Int
    ) {
        val listener = object : CheckableImageButton.OnCheckedChangeListener {
            override fun onCheckedChanged(
                checkable: android.widget.Checkable?,
                isChecked: Boolean
            ) {
                button.contentDescription = button.context.getString(
                    if (isChecked) checkedLabel else uncheckedLabel
                )
            }
        }
        button.setOnCheckedChangeListener(listener)
        listener.onCheckedChanged(button, button.isChecked)
    }

    @RequiresApi(Build.VERSION_CODES.S)
    fun updatePipParams() {
        binding?.let { b ->
            try {
                val bounds = b.participantOverlayContainer.getMainLocationInWindow()
                if (!bounds.isEmpty) {
                    activity?.setPictureInPictureParams(
                        PictureInPictureParams.Builder()
                            .setAutoEnterEnabled(true)
                            .setSeamlessResizeEnabled(true)
                            .setAspectRatio(Rational(bounds.width(), bounds.height()))
                            .setSourceRectHint(bounds)
                            .build())
                } else {
                    activity?.setPictureInPictureParams(
                        PictureInPictureParams.Builder()
                            .setAutoEnterEnabled(false)
                            .build())
                }
            } catch (e: Exception) {
                Log.w(TAG, "Unable to set PIP params", e)
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility", "RtlHardcoded", "WakelockTimeout")
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        setHasOptionsMenu(false)
        super.onViewCreated(view, savedInstanceState)

        val windowManager = view.context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        mCurrentOrientation = windowManager.defaultDisplay.rotation
        val dpRatio = requireActivity().resources.displayMetrics.density
        val previewContainerMargin = resources.getDimensionPixelSize(R.dimen.call_preview_margin)
        animation.addUpdateListener { valueAnimator ->
            binding?.let { binding ->
                val upBy = valueAnimator.animatedValue as Int
                val layoutParams = binding.previewContainer.layoutParams as RelativeLayout.LayoutParams
                layoutParams.setMargins(previewContainerMargin, previewContainerMargin, previewContainerMargin, (upBy * dpRatio).toInt())
                binding.previewContainer.layoutParams = layoutParams
            }
        }

        mProjectionManager =
            requireContext().getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val powerManager = requireContext().getSystemService(Context.POWER_SERVICE) as PowerManager
        mScreenWakeLock = powerManager.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
            "ring:callLock"
        ).apply {
            setReferenceCounted(false)
            if (!isHeld)
                acquire()
        }

        ViewCompat.setOnApplyWindowInsetsListener(view) { _, insets ->
            setBottomSheet(insets)
            insets
        }

        binding?.let { binding ->
            val topPaddingOffset =
                resources.getDimensionPixelSize(R.dimen.contact_bubble_top_padding)
            val bottomMarginOffset =
                resources.getDimensionPixelSize(R.dimen.contact_bubble_bottom_margin)

            ViewCompat.setOnApplyWindowInsetsListener(
                binding.contactBubbleLayout
            ) { _, windowInsets ->
                val insets = windowInsets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
                )

                val topPadding = insets.top + topPaddingOffset
                val bottomMarginValue = insets.bottom + bottomMarginOffset

                with(binding) {
                    callContactInfoContainer.updatePadding(top = topPadding)
                    listOf(callBtnRow, callEndBtn).forEach { button ->
                        button.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                            bottomMargin = bottomMarginValue
                        }
                    }
                }
                windowInsets
            }

            binding.participantOverlayContainer.layoutTransition?.apply {
                disableTransitionType(LayoutTransition.CHANGE_DISAPPEARING)
                disableTransitionType(LayoutTransition.CHANGE_APPEARING)
            }

            binding.extensionPreviewSurface.holder.setFormat(PixelFormat.RGBX_8888)
            binding.extensionPreviewSurface.holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    presenter.extensionSurfaceCreated(holder)
                }

                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    presenter.extensionSurfaceDestroyed()
                }
            })

            val insets = ViewCompat.getRootWindowInsets(view)
            insets?.apply {
                presenter.uiVisibilityChanged(this.isVisible(WindowInsetsCompat.Type.navigationBars()))
            }

            // todo: doublon with CallActivity.onConfigurationChanged ??
            mOrientationListener = object : OrientationEventListener(context) {
                override fun onOrientationChanged(orientation: Int) {
                    val rot = windowManager.defaultDisplay.rotation
                    if (mCurrentOrientation != rot) {
                        mCurrentOrientation = rot
                        presenter.configurationChanged(rot)
                        if (rot == 0 || rot == 2) resetPreviewVideoSize( null, null, 90) else resetPreviewVideoSize( null, null, 180)
                    }
                }
            }.apply { if (canDetectOrientation()) enable() }

            binding.callSpeakerBtn.isChecked = presenter.isSpeakerphoneOn()
            binding.callMicBtn.isChecked = presenter.isMicrophoneMuted

            binding.extensionPreviewSurface.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                configureTransform(binding.previewSurface, mPreviewSurfaceWidth, mPreviewSurfaceHeight)
            }
            binding.extensionPreviewContainer.setOnTouchListener { v: View, event: MotionEvent ->
                val action = event.actionMasked
                val parent = v.parent as RelativeLayout
                val params = v.layoutParams as RelativeLayout.LayoutParams

                return@setOnTouchListener when (action) {
                    MotionEvent.ACTION_DOWN -> {
                        previewSnapAnimation.cancel()
                        previewDrag = PointF(event.x, event.y)
                        v.elevation = v.context.resources.getDimension(R.dimen.call_preview_elevation_dragged)
                        params.removeRule(RelativeLayout.ALIGN_PARENT_RIGHT)
                        params.removeRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
                        params.addRule(RelativeLayout.ALIGN_PARENT_TOP)
                        params.addRule(RelativeLayout.ALIGN_PARENT_LEFT)
                        params.setMargins(
                            v.x.toInt(), v.y.toInt(),
                            parent.width - (v.x.toInt() + v.width),
                            parent.height - (v.y.toInt() + v.height)
                        )
                        v.layoutParams = params
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (previewDrag != null) {
                            val currentXPosition = params.leftMargin + (event.x - previewDrag!!.x).toInt()
                            val currentYPosition = params.topMargin + (event.y - previewDrag!!.y).toInt()
                            params.setMargins(
                                currentXPosition, currentYPosition,
                                -(currentXPosition + v.width - event.x.toInt()),
                                -(currentYPosition + v.height - event.y.toInt())
                            )
                            v.layoutParams = params
                            val outPosition = binding.extensionPreviewContainer.width * 0.85f
                            var drapOut = 0f
                            if (currentXPosition < 0) {
                                drapOut = min(1f, -currentXPosition / outPosition)
                            } else if (currentXPosition + v.width > parent.width) {
                                drapOut = min(1f, (currentXPosition + v.width - parent.width) / outPosition)
                            }
                            setPreviewDragHiddenState(drapOut)
                            true
                        } else false
                    }
                    MotionEvent.ACTION_UP -> {
                        if (previewDrag != null) {
                            val currentXPosition = params.leftMargin + (event.x - previewDrag!!.x).toInt()
                            previewSnapAnimation.cancel()
                            previewDrag = null
                            v.elevation = v.context.resources.getDimension(R.dimen.call_preview_elevation)
                            var ml = 0;
                            var mr = 0;
                            var mt = 0;
                            var mb = 0
                            val hp = binding.extensionPreviewHandle.layoutParams as FrameLayout.LayoutParams
                            if (params.leftMargin + v.width / 2 > parent.width / 2) {
                                params.removeRule(RelativeLayout.ALIGN_PARENT_LEFT)
                                params.addRule(RelativeLayout.ALIGN_PARENT_RIGHT)
                                mr = (parent.width - v.width - v.x).toInt()
                                previewPosition = PreviewPosition.RIGHT
                                hp.gravity = Gravity.CENTER_VERTICAL or Gravity.LEFT
                            } else {
                                params.removeRule(RelativeLayout.ALIGN_PARENT_RIGHT)
                                params.addRule(RelativeLayout.ALIGN_PARENT_LEFT)
                                ml = v.x.toInt()
                                previewPosition = PreviewPosition.LEFT
                                hp.gravity = Gravity.CENTER_VERTICAL or Gravity.RIGHT
                            }
                            binding.extensionPreviewHandle.layoutParams = hp
                            if (params.topMargin + v.height / 2 > parent.height / 2) {
                                params.removeRule(RelativeLayout.ALIGN_PARENT_TOP)
                                params.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
                                mb = (parent.height - v.height - v.y).toInt()
                            } else {
                                params.removeRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
                                params.addRule(RelativeLayout.ALIGN_PARENT_TOP)
                                mt = v.y.toInt()
                            }
                            previewMargins[0] = ml
                            previewMargins[1] = mt
                            previewMargins[2] = mr
                            previewMargins[3] = mb
                            params.setMargins(ml, mt, mr, mb)
                            v.layoutParams = params
                            val outPosition = binding.extensionPreviewContainer.width * 0.85f
                            previewHiddenState = when {
                                currentXPosition < 0 -> min(1f, -currentXPosition / outPosition)
                                currentXPosition + v.width > parent.width -> min(
                                    1f,
                                    (currentXPosition + v.width - parent.width) / outPosition
                                )
                                else -> 0f
                            }
                            setPreviewDragHiddenState(previewHiddenState)
                            previewSnapAnimation.start()
                            true
                        } else false
                    }
                    else -> false
                }
            }

            binding.callModeToggleBtn.setOnClickListener {
                with(binding) {
                    if (!isVideoMode) {
                        callModeToggleBtn.setIconResource(R.drawable.videocam_24px)
                        callModeToggleBtn.contentDescription = getString(R.string.switch_to_audio)
                        callModeToggleBtn.text = getString(R.string.switch_to_audio)
                        callAcceptBtn.contentDescription = getString(R.string.action_call_accept_video)
                        fullscreenCameraPreview.visibility = View.VISIBLE
                    } else {
                        callModeToggleBtn.setIconResource(R.drawable.videocam_off_24px)
                        callModeToggleBtn.contentDescription = getString(R.string.switch_to_video)
                        callModeToggleBtn.text = getString(R.string.switch_to_video)
                        callAcceptBtn.contentDescription = getString(R.string.action_call_accept_audio)
                        fullscreenCameraPreview.visibility = View.GONE
                    }
                }
                isVideoMode = !isVideoMode
            }

            binding.fullscreenCameraPreview.surfaceTextureListener = object : SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                    val shouldStartCamera =
                        (isVideoMode || presenter.wantVideo) &&
                                binding.fullscreenCameraPreview.isVisible

                    if (!shouldStartCamera) return
                    presenter.fullScreenVideoSurfaceCreated(binding.fullscreenCameraPreview)
                    configureTransform(binding.fullscreenCameraPreview, width, height)
                }

                override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                    configureTransform(binding.fullscreenCameraPreview, width, height)
                }

                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                    presenter.fullScreenVideoSurfaceDestroyed()
                    return true
                }

                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
            }

            binding.previewSurface.surfaceTextureListener = listener
            binding.previewContainer.setOnTouchListener(previewTouchListener)

            binding.dialpadEditText.addTextChangedListener(object : TextWatcher {
                  override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) {}
                  override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) {
                      if (before == 0)
                        presenter.sendDtmf(s.subSequence(start, start + count))
                  }
                  override fun afterTextChanged(s: Editable) {
                      if (s.isNotEmpty())
                        s.clear()
                  }
              })

        }
    }

    override fun onUserLeave() {
        presenter.requestPipMode()
    }

    override fun onStop() {
        super.onStop()
        previewSnapAnimation.cancel()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        presenter.onCallViewDestroyed()
        audioOutputBottomSheetDialog?.dismiss()
        audioOutputBottomSheetDialog = null
        mOrientationListener?.disable()
        mOrientationListener = null
        mCompositeDisposable.clear()
        mScreenWakeLock?.let {
            if (it.isHeld)
                it.release()
            mScreenWakeLock = null
        }
        binding = null
    }

    override fun onDestroy() {
        super.onDestroy()
        mCompositeDisposable.dispose()
    }


    //todo: enable pip when only our video is displayed
    override fun enterPipMode(accountId: String, callId: String?) {
        val context = requireContext()
        if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE))
            return
        val binding = binding ?: return
        if (binding.participantOverlayContainer.visibility != View.VISIBLE)
            return
        try {
            requireActivity().enterPictureInPictureMode(PictureInPictureParams.Builder()
                .setAspectRatio(Rational(1, 1))
                .setActions(listOf(RemoteAction(
                    Icon.createWithResource(context, R.drawable.baseline_call_end_24),
                    getString(R.string.action_call_hangup),
                    getString(R.string.action_call_hangup),
                    PendingIntent.getService(
                        context,
                        Random().nextInt(),
                        Intent(DRingService.ACTION_CALL_END)
                            .setClass(context, DRingService::class.java)
                            .putExtra(NotificationService.KEY_CALL_ID, callId)
                            .putExtra(ConversationPath.KEY_ACCOUNT_ID, accountId),
                        ContentUri.immutable(PendingIntent.FLAG_ONE_SHOT)
                    )
                ))).build())
        } catch (e: Exception) {
            Log.w(TAG, "Unable to enter PIP mode", e)
        }
    }

    /**
     * Called when the Picture-in-Picture (PIP) mode state is changed.
     *
     * @param isInPictureInPictureMode  Indicates whether the app is currently in PIP mode.
     */
    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean) {
        isInPIP = isInPictureInPictureMode
        val binding = binding ?: return

        binding.participantOverlayContainer.togglePipMode(isInPictureInPictureMode)

        if (isInPictureInPictureMode) {
            val callActivity = activity as CallActivity?
            callActivity?.hideSystemUI()
            mBackstackLost = true
            // Hide UI elements not related to PIP mode.
            binding.callRelativeLayoutSurfaces.isVisible = false
            binding.callRelativeLayoutButtons.isVisible = false
            binding.callCoordinatorOptionContainer.isVisible = false
            binding.holdActionRow.isVisible = false
            binding.callOnHoldBanner.isVisible = false

        } else {
            mBackstackLost = true
            // Show normal UI elements.
            binding.callRelativeLayoutSurfaces.isVisible = true
            binding.callRelativeLayoutButtons.isVisible = true
            binding.callCoordinatorOptionContainer.isVisible = true
            binding.holdActionRow.isVisible = isOnHold
            binding.callOnHoldBanner.isVisible = isOnHold

        }
    }

    private val listener: SurfaceTextureListener = object : SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
            Log.w(TAG, " onSurfaceTextureAvailable -------->  width: $width, height: $height")
            mPreviewSurfaceWidth = width
            mPreviewSurfaceHeight = height
            presenter.previewVideoSurfaceCreated(binding!!.previewSurface)
            configureTransform(binding!!.previewSurface, width, height)
        }

        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
            Log.w(TAG, " onSurfaceTextureSizeChanged ------>  width: $width, height: $height")
            mPreviewSurfaceWidth = width
            mPreviewSurfaceHeight = height
            configureTransform(binding!!.previewSurface, width, height)
            configurePreview(width, 1f)
        }

        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
            presenter.previewVideoSurfaceDestroyed()
            return true
        }

        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
    }

    /**
     * @param hiddenState 0.f if fully shown, 1.f if fully hidden.
     */
    private fun setPreviewDragHiddenState(hiddenState: Float) {
        binding?.let { binding ->
            binding.previewSurface.alpha = 1f - 3 * hiddenState / 4
            binding.extensionPreviewSurface.alpha = 1f - 3 * hiddenState / 4
            binding.previewHandle.alpha = hiddenState
            binding.extensionPreviewHandle.alpha = hiddenState
        }
    }

    private val previewTouchListener = object : View.OnTouchListener {
        @SuppressLint("ClickableViewAccessibility")
        override fun onTouch(v: View, event: MotionEvent): Boolean {
            val action = event.actionMasked
            val parent = v.parent as RelativeLayout
            val params = v.layoutParams as RelativeLayout.LayoutParams
            when (action) {
                MotionEvent.ACTION_DOWN -> {
                    previewSnapAnimation.cancel()
                    previewDrag = PointF(event.x, event.y)
                    v.elevation = v.context.resources.getDimension(R.dimen.call_preview_elevation_dragged)
                    params.removeRule(RelativeLayout.ALIGN_PARENT_RIGHT)
                    params.removeRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
                    params.addRule(RelativeLayout.ALIGN_PARENT_TOP)
                    params.addRule(RelativeLayout.ALIGN_PARENT_LEFT)
                    params.setMargins(
                        v.x.toInt(),
                        v.y.toInt(),
                        parent.width - (v.x.toInt() + v.width),
                        parent.height - (v.y.toInt() + v.height)
                    )
                    v.layoutParams = params
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (previewDrag != null) {
                        val currentXPosition = params.leftMargin + (event.x - previewDrag!!.x).toInt()
                        val currentYPosition = params.topMargin + (event.y - previewDrag!!.y).toInt()
                        params.setMargins(
                            currentXPosition,
                            currentYPosition,
                            -(currentXPosition + v.width - event.x.toInt()),
                            -(currentYPosition + v.height - event.y.toInt())
                        )
                        v.layoutParams = params
                        val outPosition = binding!!.previewContainer.width * 0.85f
                        var drapOut = 0f
                        if (currentXPosition < 0) {
                            drapOut = min(1f, -currentXPosition / outPosition)
                        } else if (currentXPosition + v.width > parent.width) {
                            drapOut = min(1f, (currentXPosition + v.width - parent.width) / outPosition)
                        }
                        setPreviewDragHiddenState(drapOut)
                        return true
                    }
                    return false
                }
                MotionEvent.ACTION_UP -> {
                    if (previewDrag != null) {
                        val currentXPosition = params.leftMargin + (event.x - previewDrag!!.x).toInt()
                        previewSnapAnimation.cancel()
                        previewDrag = null
                        v.elevation = v.context.resources.getDimension(R.dimen.call_preview_elevation)
                        var ml = 0
                        var mr = 0
                        var mt = 0
                        var mb = 0
                        val hp = binding!!.previewHandle.layoutParams as FrameLayout.LayoutParams
                        if (params.leftMargin + v.width / 2 > parent.width / 2) {
                            params.removeRule(RelativeLayout.ALIGN_PARENT_LEFT)
                            params.addRule(RelativeLayout.ALIGN_PARENT_RIGHT)
                            mr = (parent.width - v.width - v.x).toInt()
                            previewPosition = PreviewPosition.RIGHT
                            hp.gravity = Gravity.CENTER_VERTICAL or Gravity.LEFT
                        } else {
                            params.removeRule(RelativeLayout.ALIGN_PARENT_RIGHT)
                            params.addRule(RelativeLayout.ALIGN_PARENT_LEFT)
                            ml = v.x.toInt()
                            previewPosition = PreviewPosition.LEFT
                            hp.gravity = Gravity.CENTER_VERTICAL or Gravity.RIGHT
                        }
                        binding!!.previewHandle.layoutParams = hp
                        if (params.topMargin + v.height / 2 > parent.height / 2) {
                            params.removeRule(RelativeLayout.ALIGN_PARENT_TOP)
                            params.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
                            mb = (parent.height - v.height - v.y).toInt()
                        } else {
                            params.removeRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
                            params.addRule(RelativeLayout.ALIGN_PARENT_TOP)
                            mt = v.y.toInt()
                        }
                        previewMargins[0] = ml
                        previewMargins[1] = mt
                        previewMargins[2] = mr
                        previewMargins[3] = mb
                        params.setMargins(ml, mt, mr, mb)
                        v.layoutParams = params
                        val outPosition = binding!!.previewContainer.width * 0.85f
                        previewHiddenState = when {
                            currentXPosition < 0 ->
                                min(1f, -currentXPosition / outPosition)
                            currentXPosition + v.width > parent.width ->
                                min(1f, (currentXPosition + v.width - parent.width) / outPosition)
                            else -> 0f
                        }
                        setPreviewDragHiddenState(previewHiddenState)
                        previewSnapAnimation.start()
                        return true
                    }
                    return false
                }
                else -> return false
            }
        }
    }

    private fun configurePreview(width: Int, animatedFraction: Float) {
        val binding = binding ?: return
        val params = binding.previewContainer.layoutParams as RelativeLayout.LayoutParams
        val r = 1f - animatedFraction
        var hideMargin = 0f
        var targetHiddenState = 0f
        if (previewHiddenState > 0f) {
            targetHiddenState = 1f
            val v = width * 0.85f * animatedFraction
            hideMargin = if (previewPosition == PreviewPosition.RIGHT) v else -v
        }
        setPreviewDragHiddenState(previewHiddenState * r + targetHiddenState * animatedFraction)
        val f = previewMargin * animatedFraction
        params.setMargins(
            (previewMargins[0] * r + f + hideMargin).toInt(),
            (previewMargins[1] * r + f).toInt(),
            (previewMargins[2] * r + f - hideMargin).toInt(),
            (previewMargins[3] * r + f).toInt()
        )
        binding.previewContainer.layoutParams = params
        binding.extensionPreviewContainer.layoutParams = params
    }

    /**
     * Releases current wakelock and acquires a new proximity wakelock if current call is audio only.
     *
     * @param isAudioOnly true if it is an audio call
     */
    @SuppressLint("WakelockTimeout")
    override fun handleCallWakelock(isAudioOnly: Boolean) {
        if (isAudioOnly) {
            mScreenWakeLock?.apply {
                if (isHeld) release()
            }
            val powerManager = requireContext().getSystemService(Context.POWER_SERVICE) as PowerManager
            mScreenWakeLock = powerManager.newWakeLock(
                PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
                "jami:callLock"
            ).apply {
                setReferenceCounted(false)
                if (!isHeld)
                    acquire()
            }
        }
    }


    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_PERMISSION_INCOMING && requestCode != REQUEST_PERMISSION_OUTGOING) return
        var i = 0
        val n = permissions.size
        val hasVideo = presenter.wantVideo

        while (i < n) {
            val audioGranted = mDeviceRuntimeService.hasAudioPermission()
            val granted = grantResults[i] == PackageManager.PERMISSION_GRANTED
            when (permissions[i]) {
                Manifest.permission.CAMERA -> {
                    presenter.cameraPermissionChanged(granted)
                    if (audioGranted) {
                        initializeCall(requestCode == REQUEST_PERMISSION_INCOMING, hasVideo)
                    }
                }
                Manifest.permission.RECORD_AUDIO -> {
                    presenter.audioPermissionChanged(granted)
                    initializeCall(requestCode == REQUEST_PERMISSION_INCOMING, hasVideo)
                }
            }
            i++
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        Log.w(TAG, "[screenshare] onActivityResult ---> requestCode: $requestCode, resultCode: $resultCode")
        when (requestCode) {
            REQUEST_CODE_ADD_PARTICIPANT -> {
                if (resultCode == Activity.RESULT_OK && data != null) {
                    val path = ConversationPath.fromUri(data.data)
                    if (path != null) {
                        presenter.addConferenceParticipant(path.accountId, path.conversationUri)
                    }
                }
            }
            REQUEST_CODE_SCREEN_SHARE -> {
                Log.w(TAG, "[screenshare] onActivityResult ---> requestCode: $requestCode, resultCode: $resultCode")
                if (resultCode == Activity.RESULT_OK && data != null) {
                    try {
                        startScreenShare(resultCode, data)
                    } catch (e: Exception) {
                        Log.w(TAG, "Error starting screen sharing", e)
                    }
                } else {
                    binding!!.callSharescreenBtn.isChecked = false
                }
            }
        }
    }

    override fun displayLocalVideo(display: Boolean) {
        Log.w(TAG, "displayLocalVideo -> $display")
        binding?.apply {
            val extensionMode = isChooseExtensionMode
            previewContainer.isVisible = !extensionMode && display
            extensionPreviewContainer.isVisible = extensionMode && display
            extensionPreviewSurface.isVisible = extensionMode && display
            if (extensionMode) extensionPreviewSurface.setZOrderMediaOverlay(true)
        }
    }

    override fun displayHangupButton(display: Boolean) {
        Log.w(TAG, "displayHangupButton $display")
        /* binding?.apply { confControlGroup.visibility = when {
            !mConferenceMode -> View.GONE
            display && !isChooseExtensionMode -> View.VISIBLE
            else -> View.INVISIBLE
        }} */
    }

    override fun displayDialPadKeyboard() {
        val binding = binding ?: return
        binding.dialpadEditText.requestFocus()
        val imm = binding.dialpadEditText.context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.showSoftInput(binding.dialpadEditText, InputMethodManager.SHOW_FORCED)
        //imm.toggleSoftInput(InputMethodManager.SHOW_FORCED, InputMethodManager.HIDE_IMPLICIT_ONLY)
    }

    fun switchCamera() {
        val videoGranted = mDeviceRuntimeService.hasVideoPermission()
        if (!videoGranted) {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            binding!!.callVideocamBtn.isChecked = true
            return
        }
        presenter.switchOnOffCamera()
    }

    /**
     * Update the speaker mode button.
     * 3 states: internal speaker, external speaker, headset.
     * @param state the current audio state (selected/available outputs)
     * @param hasVideo true if the call has camera.
     */
    override fun updateAudioState(state: AudioState, hasVideo: Boolean) {
        currentAudioState = state
        currentAudioHasVideo = hasVideo
        applyPendingSpeakerRequest(state)   // shiroikuma
        renderAudioOutputState(state, hasVideo)
    }

    /**
     * shiroikuma: honour a speaker-call shortcut. Fires on the first audio state that actually
     * offers a loudspeaker output — earlier is not possible, the route list only exists once the
     * system connection is up. The selection is issued even when the state already reads SPEAKERS,
     * because a route the app never asked for is only the implicit one: it is
     * [HardwareServiceImpl.mUserSelectedOutput] that makes the choice survive RINGING -> CURRENT.
     */
    private fun applyPendingSpeakerRequest(state: AudioState) {
        if (!pendingSpeakerRequest) return
        val speaker = state.availableOutputs
            .firstOrNull { it.type == HardwareService.AudioOutputType.SPEAKERS } ?: return
        // Only disarm once the choice was really dispatched — with no conference yet the presenter
        // drops it, and clearing the latch there would lose the speaker for the whole call.
        if (selectAudioOutput(speaker)) {
            pendingSpeakerRequest = false
            Log.w(TAG, "speaker-call shortcut: routed to the loudspeaker")
        }
    }

    override fun updateTime(duration: Long) {
        binding?.let { binding ->
            // shiroikuma: M:SS under an hour, H:MM:SS above it — "0:04:07" for a four-minute call reads
            // as a stopwatch nobody asked for.
            val text = when {
                duration <= 0 -> null
                duration >= 3600 -> String.format("%d:%02d:%02d", duration / 3600, duration % 3600 / 60, duration % 60)
                else -> String.format("%d:%02d", duration / 60, duration % 60)
            }
            binding.callStatusTxt.text = text
            // The status text above sits inside contact_bubble_layout, which initNormalStateDisplay()
            // hides as soon as the call is answered — so it is invisible for the whole call. Drive the
            // standalone yellow duration view as well; it is a root-level child and always on screen.
            binding.callDurationTxt.text = text
            binding.callDurationTxt.isVisible = text != null
        }
    }

    @SuppressLint("RestrictedApi")
    override fun updateConfInfo(conf: Conference, participantInfo: List<ParticipantInfo>) {
        Log.w(TAG, "updateConfInfo -> $participantInfo")

        val binding = binding ?: return
        mConferenceMode = participantInfo.size > 1

        val activity = activity
        if (activity != null) {
            val call = if (participantInfo.isNotEmpty()) participantInfo[0].call else conf.firstCall
            val conversationUri = conf.conversationId?.let { Uri(Uri.SWARM_SCHEME, it) }
                ?: call?.conversationUri ?: call?.contact?.conversationUri?.blockingFirst()
            val confId = conf.id
            if (conversationUri != null) {
                activity.intent = Intent(
                    Intent.ACTION_VIEW,
                    ConversationPath.toUri(conf.accountId, conversationUri), context, CallActivity::class.java
                )
                    .apply { putExtra(NotificationService.KEY_CALL_ID, confId) }
                arguments = Bundle().apply {
                    putString(KEY_ACTION, Intent.ACTION_VIEW)
                    putString(NotificationService.KEY_CALL_ID, confId)
                }
            }
        }

        if (participantInfo.isNotEmpty()) {
            val username = if (participantInfo.size > 1)
                "Conference with ${participantInfo.size} people"
            else participantInfo[0].contact.displayName
            val displayName = if (participantInfo.size > 1) null else participantInfo[0].contact.displayName
            val hasProfileName = displayName != null && !displayName.contentEquals(username)
            if (hasProfileName) {
                binding.contactBubbleNumTxt.visibility = View.VISIBLE
                binding.contactBubbleTxt.text = displayName
                binding.contactBubbleNumTxt.text = username
            } else {
                binding.contactBubbleNumTxt.visibility = View.GONE
                binding.contactBubbleTxt.text = username
            }
            binding.contactBubble.setAvatar(AvatarDrawable.Builder()
                .withContact(participantInfo[0].contact)
                .withCircleCrop(true)
                .withPresence(false)
                .build(requireActivity()))
            generateParticipantOverlay(participantInfo)
            presenter.prepareBottomSheetButtonsStatus()
        }

        binding.confControlGroup.visibility = View.VISIBLE
        confAdapter?.updateFromCalls(participantInfo)
        // Create new adapter
            ?: ConfParticipantAdapter(participantInfo, object : ConfParticipantSelected {
                override fun onParticipantSelected(
                    contact: ParticipantInfo,
                    action: ConfParticipantAdapter.ParticipantAction
                ) {
                    when (action) {
                        ConfParticipantAdapter.ParticipantAction.ShowDetails -> presenter.openParticipantContact(contact)
                        ConfParticipantAdapter.ParticipantAction.Hangup -> presenter.hangupParticipant(contact)
                        ConfParticipantAdapter.ParticipantAction.Mute -> presenter.muteParticipant(
                            contact,
                            !contact.audioModeratorMuted
                        )
                        ConfParticipantAdapter.ParticipantAction.Extend -> presenter.maximizeParticipant(contact)
                    }
                }
            }).apply {
                confAdapter = this
                binding.confControlGroup.adapter = this
            }
        binding.root.post { setBottomSheet() }

        if(callMediaHandlers == null)
            callMediaHandlers = ExtensionUtils.getInstalledExtensions(binding.extensionsListContainer.context)
                    .filter { !it.handlerId.isNullOrEmpty() }
        extensionsAdapter = ExtensionsAdapter(
            mList = callMediaHandlers!!,
            listener = object : ExtensionsAdapter.ExtensionListItemListener {
                override fun onExtensionItemClicked(extensionDetails: ExtensionDetails) {}

                override fun onExtensionEnabled(extensionDetails: ExtensionDetails) {
                    extensionDetails.isRunning = !extensionDetails.isRunning
                    if (!isChooseExtensionMode) {
                        presenter.startExtension(extensionDetails.handlerId!!)
                        isChooseExtensionMode = true
                    } else {
                        if (extensionDetails.isRunning) {
                            presenter.toggleCallMediaHandler(extensionDetails.handlerId!!, true)
                        } else {
                            presenter.toggleCallMediaHandler(extensionDetails.handlerId!!, false)
                            for (handler in callMediaHandlers!!)
                                if (handler.isRunning) break
                                else {
                                    presenter.stopExtension()
                                    isChooseExtensionMode = false
                                }
                        }
                    }
                }
            },
            accountId = if (participantInfo.isNotEmpty()) participantInfo[0].call?.account else null
        )
        binding.extensionsListContainer.adapter = extensionsAdapter
    }

    private fun generateParticipantOverlay(participantsInfo: List<ParticipantInfo>) {
        val overlayViewBinding = binding?.participantOverlayContainer ?: return
        overlayViewBinding.participants = if (participantsInfo.size == 1) participantsInfo else participantsInfo.filterNot {
            it.contact.contact.isUser && it.device == presenter.getDeviceId()
        }
        overlayViewBinding.initialize()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            overlayViewBinding.post { updatePipParams() }
        }
    }

    override fun updateParticipantRecording(contacts: List<ContactViewModel>) {
        binding?.let { binding ->
            if (contacts.isEmpty()) {
                binding.recordLayout.visibility = View.INVISIBLE
                binding.recordIndicator.clearAnimation()
                return
            }
            val names = StringBuilder()
            val contact = contacts.iterator()
            for (i in contacts.indices) {
                names.append(" ").append(contact.next().displayName)
                if (i != contacts.size - 1) {
                    names.append(",")
                }
            }
            binding.recordLayout.visibility = View.VISIBLE
            binding.recordIndicator.animation = blinkingAnimation
            binding.recordName.text = getString(R.string.remote_recording, names)
        }
    }

    override fun updateCallStatus(callState: CallStatus) {
        // Only an outgoing call that still rings gets here (CallPresenter). NONE is the state of a
        // call whose channel to the other device is not open yet: the daemon reports nothing until
        // it is, and with a phone in doze that takes as long as the waking. Stock showed an empty
        // line there, which reads as a dead call (2026-11-29).
        binding!!.callStatusTxt.setText(
            if (callState == CallStatus.NONE) R.string.sk_call_waiting_device
            else callStateToHumanState(callState))
    }

    /** Receive data from the presenter in order to display valid button to the user */
    override fun updateBottomSheetButtonStatus(
        isConference: Boolean,
        isSpeakerOn: Boolean,
        isMicrophoneMuted: Boolean,
        hasMultipleCamera: Boolean,
        canDial: Boolean,
        showExtensionBtn: Boolean,
        onGoingCall: Boolean,
        hasActiveCameraVideo: Boolean,
        hasActiveScreenShare: Boolean
    ) {
        binding?.apply {
            extensionsBtnContainer.isVisible = showExtensionBtn
            raiseHandBtnContainer.isVisible = mConferenceMode
            callDialpadBtn.isClickable = canDial
            dialpadBtnContainer.isVisible = canDial

            callVideocamBtn.apply {
                // shiroikuma: checked = camera ON → filled yellow + black plain-camera icon (the
                // app-wide "active" look, like Speaker); unchecked = camera OFF → outlined + yellow
                // crossed-camera icon (the slash tints yellow with the icon). Was reversed.
                isChecked = hasActiveCameraVideo
                setImageResource(if (isChecked) R.drawable.baseline_videocam_on_24 else R.drawable.baseline_videocam_off_24)
            }
            callCameraFlipBtn.apply {
                isEnabled = hasActiveCameraVideo
                setImageResource(if (hasMultipleCamera && hasActiveCameraVideo) R.drawable.baseline_flip_camera_24 else R.drawable.baseline_flip_camera_24_off)
            }
            callSharescreenBtn.isChecked = hasActiveScreenShare
            callMicBtn.isChecked = isMicrophoneMuted
            // shiroikuma: read the record state back from the daemon, so a sheet rebind mid-call
            // cannot leave the button showing "not recording" while a recording is still running.
            callRecordBtn.isChecked = presenter.isCallRecording
        }
    }

    override fun displayHoldOverlay(show: Boolean) {
        isOnHold = show
        binding?.apply {
            holdActionRow.isVisible = show && !isInPIP
            callOnHoldBanner.isVisible = show && !isInPIP
            if (show) callOptionsBottomSheet.isVisible = false
        }
    }

    /**
     * Set bottom sheet, define height for each state (Expanded/Half-expanded/Collapsed) based on current Display metrics (density & size)
     */
    private fun setBottomSheet(newInset: WindowInsetsCompat? = null) {
        val binding = binding ?: return
        val bsView = binding.callOptionsBottomSheet
        val bsHeight = binding.constraintBsContainer.height
        if (isInPIP || !bsView.isVisible) return

        val dm = resources.displayMetrics
        val density = dm.density
        val screenHeight = binding.callCoordinatorOptionContainer.height
        val gridViewHeight = binding.callParametersGrid.height
        val land = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

        // define bottomsheet width based on screen orientation
        val bsViewParam = bsView.layoutParams
        bsViewParam.width = if (land) getBottomSheetMaxWidth(dm.widthPixels, density) else -1
        bsView.layoutParams = bsViewParam

        val inset = newInset ?: ViewCompat.getRootWindowInsets(requireView()) ?: return
        val bottomInsets = inset.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.navigationBars()).bottom
        val topInsets = inset.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.statusBars()).top

        val desiredPeekHeight = if (land) (10f * density) + (gridViewHeight / 2f) else (10f * density) + (gridViewHeight / 2f) + bottomInsets
        val halfRatio = ((10f * density) + gridViewHeight + bottomInsets) / screenHeight

        val fullyExpandedOffset = if (screenHeight <= bsHeight + bottomInsets)
                (50 * density).toInt()
        else
                (screenHeight - bsHeight - bottomInsets)

        binding.callCoordinatorOptionContainer.updatePadding(bottom = if (land) 0 else bottomInsets)
        binding.callOptionsBottomSheet.updatePadding(bottom = if (land) (topInsets - (5 * density)).toInt() else bottomInsets)

        bottomSheetParams?.apply {
            expandedOffset = fullyExpandedOffset
            halfExpandedRatio = if (halfRatio <= 0 || halfRatio >= 1) 0.4f else halfRatio
            peekHeight = desiredPeekHeight.toInt()
            saveFlags = BottomSheetBehavior.SAVE_PEEK_HEIGHT
            // shiroikuma: always open FULL and stay there. Upstream only expanded for TalkBack and
            // otherwise left it at a peek of half the grid — which hid the second row, and (while an
            // outgoing call was still ringing) computed a peek of ~0 because the grid had never been
            // laid out, so the sheet was effectively invisible. Not hideable, so a drag can't lose it.
            isHideable = false
            state = BottomSheetBehavior.STATE_EXPANDED
        }
    }

    private val isTalkBackActive: Boolean
        get() {
            val am = requireContext().getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
            return am?.isTouchExplorationEnabled == true
        }

    /** shiroikuma: the control toolbar is FIXED — it never auto-hides. The `display` flag (driven by
     *  the screen-tap UI-visibility toggle) is deliberately ignored; the sheet is shown whenever there
     *  is a call to control, and only the on-hold overlay takes it away. */
    private fun displayBottomSheet(display: Boolean) {
        val binding = binding ?: return
        binding.callOptionsBottomSheet.isVisible =
            (presenter.mOnGoingCall == true || outgoingRinging) && !binding.holdActionRow.isVisible
    }

    override fun resetBottomSheetState() {
        bottomSheetParams?.let { bs ->
            bs.isHideable = false
            // shiroikuma: always reset to FULLY EXPANDED — upstream reset to COLLAPSED (a one-row
            // peek), which is what snapped the sheet back down after it was pulled up.
            bs.state = BottomSheetBehavior.STATE_EXPANDED
        }
    }

    enum class BottomSheetAnimation {
        UP, DOWN
    }

    fun moveBottomSheet(movement: BottomSheetAnimation) {
        val binding = binding ?: return
        when (movement) {
            BottomSheetAnimation.UP -> {
                binding.callCoordinatorOptionContainer.let {
                    if (it.isVisible) {
                        it.animate()
                            .translationY(0f)
                            .alpha(1.0f)
                            .setListener(null)
                    }
                }
                displayBottomSheet(true)
                setBottomSheet()
            }
            BottomSheetAnimation.DOWN -> {
                // shiroikuma: the control toolbar is FIXED — never animate it away. This animation
                // (translationY 250 + alpha 0) is what actually hid it, both on a screen tap and from
                // the no-interaction timer; ignoring the visibility flag alone was not enough.
                // Cancel any in-flight slide and re-assert the fully expanded sheet instead.
                binding.callCoordinatorOptionContainer.apply {
                    animate().cancel()
                    translationY = 0f
                    alpha = 1.0f
                    isVisible = true
                }
                displayBottomSheet(true)
                bottomSheetParams?.state = BottomSheetBehavior.STATE_EXPANDED
            }
        }
    }

    /**
     * Init the Call view when the call is ongoing
     * */
    override fun initNormalStateDisplay() {
        Log.w(CallPresenter.TAG, "initNormalStateDisplay")
        outgoingRinging = false   // shiroikuma: answered — normal ongoing-call gating takes over
        binding?.callEndBtn?.isGone = true   // shiroikuma: the ringing pill is drawn above the sheet; the sheet's own End call takes over
        binding?.apply {
            callModeToggleBtn.visibility = View.GONE
            callBtnRow.isVisible = false
            callAcceptBtn.isVisible = false
            callRefuseBtn.isVisible = false
            declineDialog?.dismiss()   // shiroikuma: answered (here or elsewhere) — nothing to decline
            contactBubbleLayout.isVisible = false
            fullscreenCameraPreview.visibility = View.GONE
            participantOverlayContainer.isVisible = true
        }

        val callActivity = activity as CallActivity?
        callActivity?.showSystemUI()
    }

    override fun initIncomingCallDisplay(hasVideo: Boolean) {
        Log.w(TAG, "initIncomingCallDisplay")
        binding?.apply {
            callBtnRow.isVisible = true
            callAcceptBtn.isVisible = true
            callRefuseBtn.isVisible = true
            // shiroikuma: a new call rings again, so the Silence button starts armed.
            callSilenceBtn.isEnabled = true
            callSilenceBtn.alpha = 1f
            callSilenceLabel.alpha = 1f
            callSilenceLabel.setText(R.string.sk_call_silence)
            callEndBtn.isGone = true
            contactBubbleLayout.isVisible = true
            participantOverlayContainer.isVisible = false
            if(!hasVideo){
                callModeToggleBtn.visibility = View.GONE
                binding?.fullscreenCameraPreview?.visibility = View.GONE
                isVideoMode = false
            } else {
                callModeToggleBtn.visibility = View.VISIBLE
                binding?.fullscreenCameraPreview?.visibility = View.VISIBLE
                isVideoMode = true
            }
        }
        // shiroikuma: opened from the notification's Message action — go straight to the picker.
        if (openDeclineOnIncoming) {
            openDeclineOnIncoming = false
            binding?.root?.post { openDeclinePicker() }
        }
    }

    override fun initOutGoingCallDisplay(hasVideo: Boolean) {
        Log.w(TAG, "initOutGoingCallDisplay")
        outgoingRinging = true   // shiroikuma: expose the audio-output toggle while it rings out
        binding?.apply {
            callBtnRow.isGone = true
            callEndBtn.isVisible = true
            callModeToggleBtn.visibility = View.GONE
            contactBubbleLayout.isVisible = true
            if (hasVideo) {
                fullscreenCameraPreview.visibility = View.VISIBLE
                isVideoMode = true
            } else {
                fullscreenCameraPreview.visibility = View.GONE
                isVideoMode = false
            }
        }
        // shiroikuma: make the sheet visible FIRST, then size it once the grid has actually been laid
        // out. setBottomSheet() derives its geometry from callParametersGrid.height, which is still 0
        // while the sheet is GONE — sizing it too early is what made this invisible last time.
        binding?.let { b ->
            displayBottomSheet(true)
            b.callParametersGrid.doOnLayout { setBottomSheet() }
        }
    }

    // change le ratio de la video mais ne change pas la taille du container
    override fun resetPreviewVideoSize(previewWidth: Int?, previewHeight: Int?, rot: Int) {
        if (previewWidth == -1 && previewHeight == -1) return
        if (previewWidth != null ) mPreviewWidth = previewWidth
        if (previewHeight != null ) mPreviewHeight = previewHeight
        val flip = rot % 180 != 0
        if (isChooseExtensionMode) {
            binding?.extensionPreviewSurface?.setAspectRatio(
                if (flip) mPreviewHeight else mPreviewWidth,
                if (flip) mPreviewWidth else mPreviewHeight
            )
        } else {
            binding?.previewSurface?.setAspectRatio(
                if (flip) mPreviewHeight else mPreviewWidth,
                if (flip) mPreviewWidth else mPreviewHeight
            )
        }

        binding?.fullscreenCameraPreview?.setAspectRatio(
            if (flip) mPreviewHeight else mPreviewWidth,
            if (flip) mPreviewWidth else mPreviewHeight
        )
    }

    private fun configureTransform(targetView: TextureView, viewWidth: Int, viewHeight: Int) {
        val activity = activity ?: return
        val binding = binding ?: return
        val rotation = activity.windowManager.defaultDisplay.rotation
        val rot = Surface.ROTATION_90 == rotation || Surface.ROTATION_270 == rotation
        val matrix = Matrix()
        val viewRect = RectF(0f, 0f, viewWidth.toFloat(), viewHeight.toFloat())
        val centerX = viewRect.centerX()
        val centerY = viewRect.centerY()

        val bufferRect = RectF(0f, 0f, mPreviewHeight.toFloat(), mPreviewWidth.toFloat())
        bufferRect.offset(centerX - bufferRect.centerX(), centerY - bufferRect.centerY())
        matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
        val scale = max(viewHeight.toFloat() / mPreviewHeight, viewWidth.toFloat() / mPreviewWidth)
        matrix.postScale(scale, scale, centerX, centerY)
        if (rot) {
            matrix.postRotate((90 * (rotation - 2)).toFloat(), centerX, centerY)
        } else if (Surface.ROTATION_180 == rotation) {
            matrix.postRotate(180f, centerX, centerY)
        }
        if (targetView == binding.previewSurface){
            if (!isChooseExtensionMode) {
                targetView.setTransform(matrix)
            }
        }else{
            targetView.setTransform(matrix)
        }
    }

    override fun goToConversation(accountId: String, conversationId: Uri) {
        val context = requireContext()
        if (isTablet(context)) {
            startActivity(Intent(Intent.ACTION_VIEW,
                ConversationPath.toUri(accountId, conversationId),
                context,
                HomeActivity::class.java))
        } else {
            startActivityForResult(Intent(Intent.ACTION_VIEW,
                ConversationPath.toUri(accountId, conversationId),
                context,
                ConversationActivity::class.java)
                .setFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT),
                HomeActivity.REQUEST_CODE_CONVERSATION)
        }
    }

    override fun goToAddContact(contact: Contact) {
        startActivityForResult(ActionHelper.getAddNumberIntentForContact(contact), ConversationFragment.REQ_ADD_CONTACT)
    }

    override fun goToContact(accountId: String, contact: Contact) {
        startActivity(Intent(Intent.ACTION_VIEW,
            ConversationPath.toUri(accountId, contact.uri),
            requireContext(),
            ConversationDetailsActivity::class.java))
    }

    /**
     * Checks if permissions are accepted for camera and microphone. Takes into account whether call is incoming and outgoing, and requests permissions if not available.
     * Initializes the call if permissions are accepted.
     *
     * @param acceptIncomingCall true if call is incoming, false for outgoing
     * @see .initializeCall
     */
    override fun prepareCall(acceptIncomingCall: Boolean) {
        val hasVideo = presenter.wantVideo

        val permissionType =
            if (acceptIncomingCall) REQUEST_PERMISSION_INCOMING else REQUEST_PERMISSION_OUTGOING
        val audioGranted = mDeviceRuntimeService.hasAudioPermission()
        val videoGranted = !hasVideo || mDeviceRuntimeService.hasVideoPermission()

        if (!audioGranted || !videoGranted) {
            val perms = ArrayList<String>()
            if (!videoGranted) perms.add(Manifest.permission.CAMERA)
            if (!audioGranted) perms.add(Manifest.permission.RECORD_AUDIO)
            requestPermissions(perms.toTypedArray(), permissionType)
        } else initializeCall(acceptIncomingCall, hasVideo)
    }

    /**
     * Starts a call. Takes into account whether call is incoming or outgoing.
     *
     * @param isIncoming true if call is incoming, false for outgoing
     * @param hasVideo true if we already know that conversation has video
     */
    private fun initializeCall(isIncoming: Boolean, hasVideo: Boolean) {
        if (isIncoming) presenter.acceptCall(hasVideo)
        else
            arguments?.let { args ->
                val conversation = ConversationPath.fromBundle(args)!!
                presenter.initOutGoing(
                    conversation.accountId,
                    conversation.conversationUri,
                    args.getString(Intent.EXTRA_PHONE_NUMBER),
                    hasVideo
                )
            }
    }

    override fun finish(hangupReason: CallPresenter.HangupReason) {
        // shiroikuma: the "save this message?" prompt is up — close once it is answered.
        if (holdFinish) {
            heldFinishReason = hangupReason
            return
        }
        declineDialog?.dismiss()
        // Display a toast if the call was not allowed
        if (hangupReason == CallPresenter.HangupReason.ERROR)
            Flash.show(context, R.string.call_error, Toast.LENGTH_SHORT)

        activity?.let { activity ->
            activity.finishAndRemoveTask()
            if (mBackstackLost) {
                startActivity(
                    Intent.makeMainActivity(ComponentName(activity, HomeActivity::class.java))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
    }

    fun addParticipantClicked() {
        presenter.startAddParticipant()
    }

    /** shiroikuma: strict TWO-STATE toggle — earpiece <-> speaker. No chooser dialog (the old
     *  tri-state button cycled earpiece/speaker/mute and popped a sheet you had to tap again), and
     *  mute is its own button now. */
    fun speakerClicked() {
        val state = currentAudioState ?: return
        val outputs = availableAudioOutputs(state)
        val want = if (state.output.type == HardwareService.AudioOutputType.SPEAKERS)
            HardwareService.AudioOutputType.INTERNAL else HardwareService.AudioOutputType.SPEAKERS
        val target = outputs.firstOrNull { it.type == want }
            ?: nextSimpleAudioOutput(state.output, outputs)
            ?: return
        selectAudioOutput(target)
    }

    /** shiroikuma: Bluetooth audio-output toggle. Only meaningful when a BT device is available —
     *  the button disables itself otherwise. Tapping again returns to the previous (non-BT) output. */
    fun audioBluetoothClicked() {
        val state = currentAudioState ?: return
        val outputs = availableAudioOutputs(state)
        if (state.output.type == HardwareService.AudioOutputType.BLUETOOTH) {
            val restore = outputs.firstOrNull { it.type == lastNonMuteOutputType && it.type != HardwareService.AudioOutputType.BLUETOOTH }
                ?: outputs.firstOrNull { it.type == HardwareService.AudioOutputType.INTERNAL }
                ?: outputs.firstOrNull { it.type == HardwareService.AudioOutputType.SPEAKERS }
                ?: return
            selectAudioOutput(restore)
        } else {
            val bt = outputs.firstOrNull { it.type == HardwareService.AudioOutputType.BLUETOOTH } ?: return
            if (state.output.type != HardwareService.AudioOutputType.MUTE)
                lastNonMuteOutputType = state.output.type
            selectAudioOutput(bt)
        }
    }

    /** shiroikuma: dedicated audio-output MUTE toggle. Muting remembers the previous output so a
     *  second tap restores it. */
    fun audioMuteClicked() {
        val state = currentAudioState ?: return
        if (state.output.type == HardwareService.AudioOutputType.MUTE) {
            val outputs = availableAudioOutputs(state)
            val restore = outputs.firstOrNull { it.type == lastNonMuteOutputType }
                ?: outputs.firstOrNull { it.type != HardwareService.AudioOutputType.MUTE }
                ?: return
            selectAudioOutput(restore)
        } else {
            lastNonMuteOutputType = state.output.type
            val mute = state.availableOutputs.firstOrNull { it.type == HardwareService.AudioOutputType.MUTE } ?: return
            selectAudioOutput(mute)
        }
    }

    private fun audioOutputLabel(output: AudioOutput): String =
        output.outputName?.takeIf { it.isNotBlank() } ?: when (output.type) {
            HardwareService.AudioOutputType.INTERNAL -> getString(R.string.audio_output_earpiece)
            HardwareService.AudioOutputType.WIRED -> getString(R.string.audio_output_headset)
            HardwareService.AudioOutputType.SPEAKERS -> getString(R.string.audio_output_speaker)
            HardwareService.AudioOutputType.BLUETOOTH -> getString(R.string.audio_output_bluetooth)
            HardwareService.AudioOutputType.MUTE -> getString(R.string.audio_output_mute)
        }

    private fun availableAudioOutputs(state: AudioState): List<AudioOutput> =
        state.availableOutputs.filter {
            if (currentAudioHasVideo) it.type != HardwareService.AudioOutputType.INTERNAL else true
        }

    private fun renderAudioOutputState(state: AudioState, hasVideo: Boolean) {
        val binding = binding ?: return
        val availableOutput = state.availableOutputs.filter {
            if (hasVideo) it.type != HardwareService.AudioOutputType.INTERNAL else true
        }
        // shiroikuma: two-state toggle (earpiece <-> speaker); it stays usable even when the only
        // other output is the speaker, and mute now lives on its own button.
        binding.callSpeakerBtn.isEnabled = true
        binding.callSpeakerBtn.isChecked = state.output.type == HardwareService.AudioOutputType.SPEAKERS
        binding.callSpeakerBtn.setImageResource(audioOutputIconRes(state.output))
        // Themed tint: yellow normally, black when the circle is filled yellow (checked). The old
        // code forced Color.WHITE here, which overrode the XML tint and kept the icon white.
        binding.callSpeakerBtn.imageTintList =
            AppCompatResources.getColorStateList(requireContext(), R.color.shiroikuma_call_icon)
        // Audio-output MUTE toggle (separate button).
        binding.callAudioMuteBtn.isChecked = state.output.type == HardwareService.AudioOutputType.MUTE
        binding.callAudioMuteBtn.imageTintList =
            AppCompatResources.getColorStateList(requireContext(), R.color.shiroikuma_call_icon)
        // Bluetooth toggle: only usable when a BT output is actually offered.
        val btAvailable = state.availableOutputs.any { it.type == HardwareService.AudioOutputType.BLUETOOTH }
        binding.callAudioBtBtn.isEnabled = btAvailable
        binding.callAudioBtBtn.alpha = if (btAvailable) 1f else 0.4f
        binding.callAudioBtBtn.isChecked = state.output.type == HardwareService.AudioOutputType.BLUETOOTH
        binding.callAudioBtBtn.imageTintList =
            AppCompatResources.getColorStateList(requireContext(), R.color.shiroikuma_call_icon)
        binding.textViewCallSpeaker.text = audioOutputLabel(state.output)
        binding.callSpeakerBtn.contentDescription = getString(
            R.string.audio_output_content_description,
            audioOutputLabel(state.output)
        )
    }

    private fun hasExternalAudioDevice(outputs: List<AudioOutput>): Boolean =
        outputs.any {
            it.type == HardwareService.AudioOutputType.WIRED ||
                    it.type == HardwareService.AudioOutputType.BLUETOOTH ||
                    it.type == HardwareService.AudioOutputType.MUTE
        }

    private fun nextSimpleAudioOutput(currentOutput: AudioOutput, outputs: List<AudioOutput>): AudioOutput? {
        val speakerOutput = outputs.firstOrNull { it.type == HardwareService.AudioOutputType.SPEAKERS }
        val internalOutput = outputs.firstOrNull { it.type == HardwareService.AudioOutputType.INTERNAL }
        return if (isCurrentAudioOutput(currentOutput, speakerOutput)) {
            internalOutput ?: outputs.firstOrNull { !isCurrentAudioOutput(currentOutput, it) }
        } else {
            speakerOutput ?: outputs.firstOrNull { !isCurrentAudioOutput(currentOutput, it) }
        }
    }

    private fun selectAudioOutput(output: AudioOutput): Boolean =
        presenter.selectAudioOutput(output)

    private fun showAudioOutputBottomSheet(outputs: List<AudioOutput>, currentOutput: AudioOutput) {
        val context = requireContext()
        val contentView = layoutInflater.inflate(R.layout.bottom_sheet_audio_output, null)
        val container = contentView.findViewById<LinearLayout>(R.id.audio_output_list)
        audioOutputBottomSheetDialog?.dismiss()
        audioOutputBottomSheetDialog = BottomSheetDialog(context).apply {
            setContentView(contentView)
            // shiroikuma: black sheet with a yellow border, like the fork's dialogs.
            setOnShowListener { BottomSheetTheme.apply(this) }
            setOnDismissListener {
                audioOutputBottomSheetDialog = null
                currentAudioState?.let { renderAudioOutputState(it, currentAudioHasVideo) }
            }
        }

        outputs.forEach { output ->
            val itemView = layoutInflater.inflate(R.layout.item_audio_output_option, container, false)
            itemView.findViewById<ImageView>(R.id.audio_output_icon).apply {
                setImageResource(audioOutputIconRes(output))
                // Coloured by what the row does: an output connects the call, "mute" blocks it.
                imageTintList = android.content.res.ColorStateList.valueOf(cx.ring.sk.skColor(
                    if (output.type == HardwareService.AudioOutputType.MUTE) cx.ring.sk.SkIconRole.BLOCK
                    else cx.ring.sk.SkIconRole.CALL))
            }
            itemView.findViewById<com.google.android.material.textview.MaterialTextView>(R.id.audio_output_title).text = audioOutputLabel(output)
            itemView.findViewById<ImageView>(R.id.audio_output_selected).isVisible = isCurrentAudioOutput(currentOutput, output)
            itemView.setOnClickListener {
                selectAudioOutput(output)
                audioOutputBottomSheetDialog?.dismiss()
            }
            container.addView(itemView)
        }

        audioOutputBottomSheetDialog?.show()
    }

    private fun isCurrentAudioOutput(currentOutput: AudioOutput, candidate: AudioOutput?): Boolean {
        if (candidate == null) return false
        return if (currentOutput.outputId != null && candidate.outputId != null) {
            currentOutput.outputId == candidate.outputId
        } else {
            currentOutput.type == candidate.type
        }
    }

    private fun audioOutputIconRes(output: AudioOutput): Int = when (output.type) {
        HardwareService.AudioOutputType.INTERNAL -> R.drawable.baseline_sound_24
        HardwareService.AudioOutputType.SPEAKERS -> R.drawable.baseline_volume_up_24
        HardwareService.AudioOutputType.WIRED -> R.drawable.baseline_devices_24
        HardwareService.AudioOutputType.BLUETOOTH -> R.drawable.baseline_bluetooth_24
        HardwareService.AudioOutputType.MUTE -> R.drawable.baseline_sound_off_24
    }

    private fun startScreenShare(resultCode: Int, data: Intent) {
        if (presenter.startScreenShare(resultCode, data)) {
            if (isChooseExtensionMode) {
                binding!!.extensionPreviewSurface.visibility = View.GONE
                displayLocalVideo(false)
            } else {
                binding!!.previewContainer.visibility = View.GONE
                displayLocalVideo(false)
            }
        } else {
            Flash.show(
                requireContext(),
                getString(R.string.screen_sharing_error),
                Toast.LENGTH_SHORT
            )
        }
    }

    override fun startScreenCapture() {
        startActivityForResult(mProjectionManager.createScreenCaptureIntent(), REQUEST_CODE_SCREEN_SHARE)
    }

    fun shareScreenClicked() {
        presenter.switchOnOffScreenShare()
    }

    fun micClicked() {
        binding?.callMicBtn?.let { micButton ->
            presenter.isMicrophoneMuted = !presenter.isMicrophoneMuted
            presenter.muteMicrophoneToggled(micButton.isChecked)
            //micButton.setImageResource(if (micButton.isChecked) R.drawable.baseline_mic_off_24 else R.drawable.baseline_mic_24)
        }
    }

    /**
     * shiroikuma: start/stop recording the current call.
     *
     * The record directory has to be set before the first toggle — the daemon otherwise falls back
     * to its own home directory, which on Android is app-private storage the user cannot reach
     * (`Recordable::toggleRecording` → `fileutils::get_home_dir()`). It goes next to the app's other
     * user-visible outputs, and the exact file is named in the confirmation when recording stops so
     * there is never any doubt where it landed.
     */
    fun recordClicked() {
        val button = binding?.callRecordBtn ?: return
        val ctx = context ?: return
        val dir = presenter.prepareRecordPath()
        val recording = presenter.toggleCallRecording()
        if (recording == null) {
            Flash.show(ctx, R.string.sk_call_record_no_call)
            button.isChecked = false
            return
        }
        button.isChecked = recording
        if (recording)
            Flash.show(ctx, R.string.sk_call_record_started)
        else
            Flash.show(ctx, getString(R.string.sk_call_record_stopped, dir.absolutePath), Toast.LENGTH_LONG)
    }

    fun raiseHandClicked() {
        presenter.raiseHand(binding!!.callRaiseHandBtn.isChecked)
    }

    fun hangupClicked() {
        presenter.hangupCall()
    }

    fun refuseClicked() {
        presenter.refuseCall()
    }

    /**
     * shiroikuma: stop ringing here without refusing — the caller keeps hearing it ring. One-way:
     * there is nothing to un-silence, so the button dims and reads "Silenced".
     */
    private fun silenceClicked() {
        presenter.silenceRinging()
        binding?.apply {
            callSilenceBtn.isEnabled = false
            callSilenceBtn.alpha = 0.4f
            callSilenceLabel.alpha = 0.4f
            callSilenceLabel.setText(R.string.sk_call_silenced)
        }
    }

    /**
     * shiroikuma: the Message button (and the notification's Message action). Silences the ringing
     * at once, then offers the caller's own replies, the general ones, and a box for a new one.
     * Cancelling leaves the call ringing — silently — so Decline and Accept still work.
     */
    fun openDeclinePicker() {
        if (declineDialog?.isShowing == true) return
        silenceClicked()
        presenter.resolveDeclineTarget { target -> showDeclinePicker(target) }
    }

    private fun showDeclinePicker(target: CallPresenter.DeclineTarget) {
        val ctx = context ?: return
        if (declineDialog?.isShowing == true) return
        val yellow = androidx.core.content.ContextCompat.getColor(ctx, R.color.shiroikuma_call_yellow)
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val (own, general) = DeclineMessagesPrefs.listFor(ctx, target.contactId)
        target.contactId?.let { if (own.isNotEmpty()) DeclineMessagesPrefs.setContactName(ctx, it, target.contactName) }

        val rows = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        fun header(text: String) = rows.addView(android.widget.TextView(ctx).apply {
            this.text = text
            setTextColor(cx.ring.sk.skColor(cx.ring.sk.SkRole.TEXT_SECONDARY))
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(24), dp(10), dp(24), dp(2))
        })
        fun row(text: String) = rows.addView(android.widget.TextView(ctx).apply {
            this.text = text
            setTextColor(yellow)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 18f)
            setPadding(dp(24), dp(12), dp(24), dp(12))
            val tv = android.util.TypedValue()
            ctx.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
            setBackgroundResource(tv.resourceId)
            setOnClickListener { sendDeclineMessage(target, text, typed = false) }
        })
        if (own.isNotEmpty()) {
            header(getString(R.string.sk_decline_for_contact, target.contactName))
            own.forEach { row(it) }
            if (general.isNotEmpty()) header(getString(R.string.sk_decline_general))
        }
        general.forEach { row(it) }

        val maxListHeight = (resources.displayMetrics.heightPixels * 0.45f).toInt()
        val scroll = object : android.widget.ScrollView(ctx) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(maxListHeight, View.MeasureSpec.AT_MOST))
            }
        }.apply { addView(rows) }

        val input = android.widget.EditText(ctx).apply {
            hint = getString(R.string.sk_decline_hint)
            setTextColor(yellow)
            setHintTextColor(cx.ring.sk.skColor(cx.ring.sk.SkRole.TEXT_HINT))
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 16f)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            maxLines = 4
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val send = ImageView(ctx).apply {
            setImageResource(R.drawable.baseline_send_24)
            imageTintList = android.content.res.ColorStateList.valueOf(yellow)
            contentDescription = getString(R.string.sk_decline_send)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setOnClickListener {
                val text = input.text.toString().trim()
                if (text.isNotEmpty()) sendDeclineMessage(target, text, typed = true)
            }
        }
        val compose = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(8), dp(8), dp(4))
            addView(input)
            addView(send)
        }
        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(scroll)
            addView(compose)
        }
        declineDialog = DialogTheme.builder(ctx)
            .setTitle(getString(R.string.sk_decline_title) + " — " + target.contactName)
            .setView(content)
            .setNegativeButton(android.R.string.cancel, null)
            .showThemed()
            .also { d ->
                d.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                d.setOnDismissListener { if (declineDialog === d) declineDialog = null }
            }
    }

    /** Hands the decline + send to DRingService (it outlives this screen), then closes the screen —
     *  after offering to keep a newly typed message as a preset. */
    private fun sendDeclineMessage(target: CallPresenter.DeclineTarget, text: String, typed: Boolean) {
        val ctx = context ?: return
        declineDialog?.let { declineDialog = null; it.dismiss() }
        try {
            ctx.startService(Intent(DRingService.ACTION_CALL_REFUSE_WITH_MESSAGE)
                .setClass(ctx, DRingService::class.java)
                .putExtra(ConversationPath.KEY_ACCOUNT_ID, target.accountId)
                .putExtra(ConversationPath.KEY_CONVERSATION_URI, target.conversationUri.uri)
                .putExtra(NotificationService.KEY_CALL_ID, target.callId)
                .putExtra(DRingService.KEY_TEXT_REPLY, text))
        } catch (e: Exception) {
            Log.w(TAG, "Can't decline with a message", e)
            presenter.refuseCall()
            return
        }
        Flash.show(ctx, R.string.sk_decline_sent, Toast.LENGTH_SHORT)
        val (own, general) = DeclineMessagesPrefs.listFor(ctx, target.contactId)
        if (!typed || text in own || text in general) {
            presenter.declinedWithMessage()
            return
        }
        // A new message: the call is already declined and the message already on its way; this
        // only decides whether to keep it. The screen stays until the prompt is answered.
        holdFinish = true
        presenter.declinedWithMessage()
        val choices = ArrayList<Pair<String, () -> Unit>>()
        choices.add(getString(R.string.sk_decline_save_everyone) to { DeclineMessagesPrefs.addGlobal(ctx, text) })
        target.contactId?.let { id ->
            choices.add(getString(R.string.sk_decline_save_contact, target.contactName) to {
                DeclineMessagesPrefs.setContactName(ctx, id, target.contactName)
                DeclineMessagesPrefs.addForContact(ctx, id, text)
            })
        }
        choices.add(getString(R.string.sk_decline_save_no) to {})
        DialogTheme.builder(ctx)
            .setTitle(R.string.sk_decline_save_title)
            .setItems(choices.map { it.first }.toTypedArray()) { _, which -> choices[which].second() }
            .showThemed()
            .setOnDismissListener {
                holdFinish = false
                finish(heldFinishReason ?: CallPresenter.HangupReason.LOCAL)
            }
    }

    fun acceptAudioClicked() {
        presenter.wantVideo = false
        prepareCall(true)
    }

    fun acceptClicked() {
        presenter.wantVideo = true
        prepareCall(true)
    }

    fun cameraFlip() {
        presenter.switchVideoInputClick()
    }

    override fun startAddParticipant(conferenceId: String) {
        startActivityForResult(
            Intent(Intent.ACTION_PICK)
                .setClass(requireActivity(), ConversationSelectionActivity::class.java)
                .putExtra(NotificationService.KEY_CALL_ID, conferenceId),
            REQUEST_CODE_ADD_PARTICIPANT
        )
    }

    fun getCallMediaHandlerDetails(id: String): Map<String, String> {
        return JamiService.getCallMediaHandlerDetails(id).toNative()
    }

    override fun positiveMediaButtonClicked() {
        presenter.positiveButtonClicked()
    }

    override fun negativeMediaButtonClicked() {
        presenter.negativeButtonClicked()
    }

    override fun toggleMediaButtonClicked() {
        presenter.toggleButtonClicked()
    }

    override fun displayExtensionsButton(): Boolean {
        return JamiService.getPluginsEnabled() && JamiService.getCallMediaHandlers().size > 0
    }

    override fun getMediaProjection(resultCode: Int, data: Any): MediaProjection? {
        val dataIntent = data as Intent
        return mProjectionManager.getMediaProjection(resultCode, dataIntent)!!
    }

    public fun extensionsButtonClicked() {
        val binding = binding ?: return
        if(binding.callExtensionsBtn.isChecked){
            binding.confControlGroup.adapter = extensionsAdapter
        } else {
            binding.confControlGroup.adapter = confAdapter
        }
    }

    private val blinkingAnimation: Animation
        get() = AlphaAnimation(1f, 0f).apply {
            duration = 400
            interpolator = LinearInterpolator()
            repeatCount = Animation.INFINITE
            repeatMode = Animation.REVERSE
        }

    companion object {
        val TAG = CallFragment::class.simpleName!!
        const val KEY_ACTION = "action"
        const val KEY_HAS_VIDEO = "HAS_VIDEO"
        /** shiroikuma: start this outgoing call on the loudspeaker (speaker-call shortcut). */
        const val KEY_WANT_SPEAKER = "WANT_SPEAKER"
        /** shiroikuma: open the decline-message picker as soon as the incoming call is shown. */
        const val KEY_OPEN_DECLINE_PICKER = "OPEN_DECLINE_PICKER"
        private const val REQUEST_CODE_ADD_PARTICIPANT = 6
        private const val REQUEST_PERMISSION_INCOMING = 1003
        private const val REQUEST_PERMISSION_OUTGOING = 1004
        private const val REQUEST_CODE_SCREEN_SHARE = 7

        fun newInstance(action: String, path: ConversationPath?, contactId: String?, hasVideo: Boolean, option: String? = null, wantSpeaker: Boolean = false): CallFragment =
            CallFragment().apply {
                arguments = Bundle().apply {
                    putString(KEY_ACTION, action)
                    putString(CallPresenter.KEY_ACCEPT_OPTION, option)
                    path?.toBundle(this)
                    putString(Intent.EXTRA_PHONE_NUMBER, contactId)
                    putBoolean(KEY_HAS_VIDEO, hasVideo)
                    putBoolean(KEY_WANT_SPEAKER, wantSpeaker)   // shiroikuma
                }
            }

        fun newInstance(action: String, confId: String?, hasVideo: Boolean, option: String? = null): CallFragment =
            CallFragment().apply {
                arguments = Bundle().apply {
                    putString(KEY_ACTION, action)
                    putString(CallPresenter.KEY_ACCEPT_OPTION, option)
                    putString(NotificationService.KEY_CALL_ID, confId)
                    putBoolean(KEY_HAS_VIDEO, hasVideo)
                }
            }

        fun callStateToHumanState(state: CallStatus): Int = when (state) {
            CallStatus.SEARCHING -> R.string.call_human_state_searching
            CallStatus.CONNECTING -> R.string.call_human_state_connecting
            CallStatus.RINGING -> R.string.call_human_state_ringing
            CallStatus.CURRENT -> R.string.call_human_state_current
            CallStatus.HUNGUP -> R.string.call_human_state_hungup
            CallStatus.BUSY -> R.string.call_human_state_busy
            CallStatus.FAILURE -> R.string.call_human_state_failure
            CallStatus.HOLD -> R.string.call_human_state_hold
            CallStatus.OVER -> R.string.call_human_state_over
            CallStatus.NONE -> R.string.call_human_state_none
            else -> R.string.call_human_state_none
        }

        /**
         * getBottomSheetMaxWidth(): Int
         *
         * return the width value for the bottomSheet based on screen size, density and ratio
         * */
        private fun getBottomSheetMaxWidth(width: Int, density: Float): Int {
            val gridMinWidth = 350 * density //width size in dp
            val wRatio = gridMinWidth / width
            return when {
                wRatio < 0f -> -1
                wRatio < 0.5f -> (gridMinWidth * 1.25).toInt()
                wRatio < 0.6f -> (gridMinWidth * 1.20).toInt()
                wRatio < 0.7f -> (gridMinWidth * 1.15).toInt()
                wRatio < 0.8f -> (gridMinWidth * 1.10).toInt()
                wRatio >= 1f -> -1
                else -> -1
            }
        }
    }
}
