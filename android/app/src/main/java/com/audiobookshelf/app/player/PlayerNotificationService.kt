package com.audiobookshelf.app.player

import android.annotation.SuppressLint
import android.app.*
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.hardware.Sensor
import android.hardware.SensorManager
import android.net.*
import android.os.*
import android.provider.Settings
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.MediaDescriptionCompat
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaControllerCompat
import android.support.v4.media.session.MediaSessionCompat
import androidx.media.VolumeProviderCompat
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.audiofx.LoudnessEnhancer
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.media.MediaBrowserServiceCompat
import androidx.media.utils.MediaConstants
import androidx.mediarouter.media.MediaRouter
import com.audiobookshelf.app.BuildConfig
import com.audiobookshelf.app.R
import com.audiobookshelf.app.data.*
import com.audiobookshelf.app.data.DeviceInfo
import com.audiobookshelf.app.device.DeviceManager
import com.audiobookshelf.app.managers.DbManager
import com.audiobookshelf.app.managers.SleepTimerManager
import com.audiobookshelf.app.media.MediaManager
import com.audiobookshelf.app.media.MediaProgressSyncer
import com.audiobookshelf.app.media.getUriToAbsIconDrawable
import com.audiobookshelf.app.media.getUriToDrawable
import com.audiobookshelf.app.plugins.AbsLogger
import com.audiobookshelf.app.server.ApiHandler
import com.google.android.exoplayer2.*
import com.google.android.exoplayer2.audio.AudioAttributes
import com.google.android.exoplayer2.ext.cast.SessionAvailabilityListener
import com.google.android.exoplayer2.ext.mediasession.MediaSessionConnector
import com.google.android.exoplayer2.ext.mediasession.MediaSessionConnector.CustomActionProvider
import com.google.android.exoplayer2.ext.mediasession.TimelineQueueNavigator
import com.google.android.exoplayer2.extractor.DefaultExtractorsFactory
import com.google.android.exoplayer2.extractor.mp3.Mp3Extractor
import com.google.android.exoplayer2.source.MediaSource
import com.google.android.exoplayer2.source.ProgressiveMediaSource
import com.google.android.exoplayer2.source.hls.HlsMediaSource
import com.google.android.exoplayer2.ui.PlayerNotificationManager
import com.google.android.exoplayer2.upstream.*
import com.google.android.gms.cast.CastDevice
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import java.util.*
import kotlin.concurrent.schedule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

const val SLEEP_TIMER_WAKE_UP_EXPIRATION = 120000L // 2m
const val PLAYER_CAST = "cast-player"
const val PLAYER_EXO = "exo-player"

class PlayerNotificationService : MediaBrowserServiceCompat() {

  companion object {
    var isStarted = false
    var isClosed = false
    var isUnmeteredNetwork = false
    var hasNetworkConnectivity = false // Not 100% reliable has internet
    var isSwitchingPlayer = false // Used when switching between cast player and exoplayer
  }

  private val tag = "PlayerNotificationServ"

  interface ClientEventEmitter {
    fun onPlaybackSession(playbackSession: PlaybackSession)
    fun onPlaybackClosed()
    fun onPlayingUpdate(isPlaying: Boolean)
    fun onMetadata(metadata: PlaybackMetadata)
    fun onSleepTimerEnded(currentPosition: Long)
    fun onSleepTimerSet(sleepTimeRemaining: Int, isAutoSleepTimer: Boolean)
    fun onLocalMediaProgressUpdate(localMediaProgress: LocalMediaProgress)
    fun onPlaybackFailed(errorMessage: String)
    fun onMediaPlayerChanged(mediaPlayer: String)
    fun onCastReconnecting(reconnecting: Boolean)
    fun onProgressSyncFailing()
    fun onProgressSyncSuccess()
    fun onNetworkMeteredChanged(isUnmetered: Boolean)
    fun onMediaItemHistoryUpdated(mediaItemHistory: MediaItemHistory)
    fun onPlaybackSpeedChanged(playbackSpeed: Float)
  }
  private val binder = LocalBinder()

  var clientEventEmitter: ClientEventEmitter? = null

  private lateinit var ctx: Context
  private lateinit var mediaSessionConnector: MediaSessionConnector
  private lateinit var playerNotificationManager: PlayerNotificationManager
  lateinit var mediaSession: MediaSessionCompat
  private var remoteVolumeProvider: VolumeProviderCompat? = null
  private lateinit var transportControls: MediaControllerCompat.TransportControls

  lateinit var mediaManager: MediaManager
  lateinit var apiHandler: ApiHandler

  lateinit var mPlayer: ExoPlayer
  lateinit var currentPlayer: Player
  var castPlayer: CastPlayer? = null

  private var loudnessEnhancer: LoudnessEnhancer? = null
  private var loudnessEnhancerSessionId: Int = C.AUDIO_SESSION_ID_UNSET
  private var volumeBoostDb: Float = 0f

  lateinit var sleepTimerManager: SleepTimerManager
  lateinit var mediaProgressSyncer: MediaProgressSyncer

  private var notificationId = 10
  private var channelId = "audiobookshelf_channel"
  private var channelName = "Audiobookshelf Channel"

  var currentPlaybackSession: PlaybackSession? = null
  private var initialPlaybackRate: Float? = null

  private val metadataScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
  private var metadataArtJob: Job? = null
  // Bumped by each cast decision request and each load; a deferred decision runs only if still latest
  private var castDecisionGeneration = 0
  private val castRejoin = CastRejoin { SystemClock.elapsedRealtime() }
  private val castRejoinHandler = Handler(Looper.getMainLooper())
  private var castRejoinCallback: MediaRouter.Callback? = null
  private val castRejoinExpiry = Runnable { cancelCastRejoin("window expired") }

  private var isAndroidAuto = false

  // The following are used for the shake detection
  private var isShakeSensorRegistered: Boolean = false
  private var mSensorManager: SensorManager? = null
  private var mAccelerometer: Sensor? = null
  private var mShakeDetector: ShakeDetector? = null
  private var shakeSensorUnregisterTask: TimerTask? = null

  // BT auto-resume: set when KEYCODE_MEDIA_STOP fires (car power-off), cleared after 3s or on resume
  @Volatile var stoppedByCarPowerOff = false
  private var carDisconnectTimer: TimerTask? = null
  @Volatile private var previousBtDevice: CharSequence? = null
  private var btResumeCallback: AudioDeviceCallback? = null

  // These are used to trigger reloading if
  private var forceReloadingAndroidAuto: Boolean = false
  private var firstLoadDone: Boolean = false

  fun isBrowseTreeInitialized(): Boolean {
    return this::browseTree.isInitialized
  }

  // Cache latest search so it wont trigger again when returning from series for example
  private var cachedSearch: String = ""
  private var cachedSearchResults: MutableList<MediaBrowserCompat.MediaItem> = mutableListOf()

  /*
     Service related stuff
  */
  override fun onBind(intent: Intent): IBinder? {
    Log.d(tag, "onBind")

    // Android Auto Media Browser Service
    if (SERVICE_INTERFACE == intent.action) {
      Log.d(tag, "Is Media Browser Service")
      return super.onBind(intent)
    }
    return binder
  }

  inner class LocalBinder : Binder() {
    // Return this instance of LocalService so clients can call public methods
    fun getService(): PlayerNotificationService = this@PlayerNotificationService
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    isStarted = true
    Log.d(tag, "onStartCommand $startId")

    return START_STICKY
  }

  @Deprecated("Deprecated in Java")
  override fun onStart(intent: Intent?, startId: Int) {
    Log.d(tag, "onStart $startId")
  }

  @RequiresApi(Build.VERSION_CODES.O)
  private fun createNotificationChannel(channelId: String, channelName: String): String {
    val chan = NotificationChannel(channelId, channelName, NotificationManager.IMPORTANCE_LOW)
    chan.lightColor = Color.DKGRAY
    chan.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
    val service = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    service.createNotificationChannel(chan)
    return channelId
  }

  // detach player
  override fun onDestroy() {
    try {
      val connectivityManager =
              getSystemService(ConnectivityManager::class.java) as ConnectivityManager
      connectivityManager.unregisterNetworkCallback(networkCallback)
    } catch (error: Exception) {
      Log.e(tag, "Error unregistering network listening callback $error")
    }

    Log.d(tag, "onDestroy")
    isStarted = false
    isClosed = true

    carDisconnectTimer?.cancel()
    btResumeCallback?.let {
      (getSystemService(Context.AUDIO_SERVICE) as AudioManager).unregisterAudioDeviceCallback(it)
    }
    boostRouteCallback?.let {
      (getSystemService(Context.AUDIO_SERVICE) as AudioManager).unregisterAudioDeviceCallback(it)
    }

    DeviceManager.widgetUpdater?.onPlayerChanged(this)

    chapterWatchHandler.removeCallbacksAndMessages(null)
    playerNotificationManager.setPlayer(null)
    releaseLoudnessEnhancer()
    // The player is released without a pause event and lazyIsPlaying outlives the service. Left
    // true, the next session's play event would be ignored and its progress would not be saved.
    PlayerListener.lazyIsPlaying = false
    mPlayer.release()
    cancelCastRejoin("service destroyed")
    castPlayer?.release()
    mediaSession.release()
    mediaProgressSyncer.reset()
    metadataScope.cancel()

    super.onDestroy()
  }

  // removing service when user swipe out our app
  override fun onTaskRemoved(rootIntent: Intent?) {
    super.onTaskRemoved(rootIntent)
    Log.d(tag, "onTaskRemoved")

    stopSelf()
  }

  override fun onCreate() {
    Log.d(tag, "onCreate")
    super.onCreate()
    ctx = this

    // Initialize Paper
    DbManager.initialize(ctx)

    // Initialize widget
    DeviceManager.initializeWidgetUpdater(ctx)

    // To listen for network changes, including metered <-> unmetered transitions.
    // NET_CAPABILITY_NOT_METERED must NOT be requested here: adding it restricts the
    // callback to unmetered networks only, so no event is ever delivered while on
    // cellular. That left isUnmeteredNetwork/hasNetworkConnectivity stale and prevented
    // the Android Auto reload below from running when connectivity returned on cellular.
    val networkRequest =
            NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    .build()
    val connectivityManager =
            getSystemService(ConnectivityManager::class.java) as ConnectivityManager
    connectivityManager.registerNetworkCallback(networkRequest, networkCallback)

    DbManager.initialize(ctx)

    // Initialize API
    apiHandler = ApiHandler(ctx)

    // Initialize sleep timer
    sleepTimerManager = SleepTimerManager(this)

    // Initialize Media Progress Syncer
    mediaProgressSyncer = MediaProgressSyncer(this, apiHandler)

    // Initialize shake sensor
    Log.d(tag, "onCreate Register sensor listener ${mAccelerometer?.isWakeUpSensor}")
    initSensor()

    // Initialize media manager
    mediaManager = MediaManager(apiHandler, ctx)

    channelId =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
              createNotificationChannel(channelId, channelName)
            } else ""

    val sessionActivityPendingIntent =
            packageManager?.getLaunchIntentForPackage(packageName)?.let { sessionIntent ->
              PendingIntent.getActivity(this, 0, sessionIntent, PendingIntent.FLAG_IMMUTABLE)
            }

    mediaSession =
            MediaSessionCompat(this, tag).apply {
              setSessionActivity(sessionActivityPendingIntent)
              isActive = true
            }

    val mediaController = MediaControllerCompat(ctx, mediaSession.sessionToken)

    // This is for Media Browser
    sessionToken = mediaSession.sessionToken

    val builder = PlayerNotificationManager.Builder(ctx, notificationId, channelId)

    builder.setMediaDescriptionAdapter(AbMediaDescriptionAdapter(mediaController, this))
    builder.setNotificationListener(PlayerNotificationListener(this))

    playerNotificationManager = builder.build()
    playerNotificationManager.setMediaSessionToken(mediaSession.sessionToken)
    playerNotificationManager.setUsePlayPauseActions(true)
    playerNotificationManager.setUseNextAction(false)
    playerNotificationManager.setUsePreviousAction(false)
    playerNotificationManager.setUseChronometer(false)
    playerNotificationManager.setUseStopAction(false)
    playerNotificationManager.setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
    playerNotificationManager.setPriority(NotificationCompat.PRIORITY_MAX)
    playerNotificationManager.setUseFastForwardActionInCompactView(true)
    playerNotificationManager.setUseRewindActionInCompactView(true)
    playerNotificationManager.setSmallIcon(R.drawable.icon_monochrome)

    // Unknown action
    playerNotificationManager.setBadgeIconType(NotificationCompat.BADGE_ICON_LARGE)

    transportControls = mediaController.transportControls

    mediaSessionConnector = MediaSessionConnector(mediaSession)
    // Without this, the connector's default metadata provider rebuilds metadata from the
    // player's own state on media item transitions/timeline changes, dropping the cover art
    // bitmap that PlaybackSession.resolveCoverBitmapAsync resolves separately.
    mediaSessionConnector.setMediaMetadataProvider { _ ->
      val meta = currentPlaybackSession?.getMediaMetadataCompat(ctx)
        ?: return@setMediaMetadataProvider MediaMetadataCompat.Builder().build()
      val ch = getCurrentBookChapter() ?: return@setMediaMetadataProvider meta
      // Report the chapter (not the whole book) to Android Auto and show its title
      val author = currentPlaybackSession?.displayAuthor ?: ""
      val chapterLine = if (ch.title.isNullOrBlank()) author else "${ch.title} \u2022 $author"
      MediaMetadataCompat.Builder(meta)
        .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, ch.endMs - ch.startMs)
        .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, chapterLine)
        .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE, chapterLine)
        .build()
    }
    val queueNavigator: TimelineQueueNavigator =
            object : TimelineQueueNavigator(mediaSession) {
              override fun getSupportedQueueNavigatorActions(player: Player): Long {
                var actions = PlaybackStateCompat.ACTION_PLAY_PAUSE or
                        PlaybackStateCompat.ACTION_PLAY or
                        PlaybackStateCompat.ACTION_PAUSE
                // Android Auto always puts ACTION_SKIP_TO_PREVIOUS/NEXT beside play. Offer them only when the
                // user chose chapter buttons there; otherwise the jump back/forward custom actions take those
                // places and previous/next chapter are extra custom actions (setMediaSessionConnectorCustomActions).
                if (deviceSettings.carButtonsSkipChapters && currentPlaybackSession?.chapters?.isNotEmpty() == true) {
                  actions = actions or
                          PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
                          PlaybackStateCompat.ACTION_SKIP_TO_NEXT
                }
                return actions
              }

              override fun onSkipToPrevious(player: Player) {
                skipToPrevious()
              }

              override fun onSkipToNext(player: Player) {
                skipToNext()
              }

              override fun getMediaDescription(
                      player: Player,
                      windowIndex: Int
              ): MediaDescriptionCompat {
                if (currentPlaybackSession == null) {
                  Log.e(tag, "Playback session is not set - returning blank MediaDescriptionCompat")
                  return MediaDescriptionCompat.Builder().build()
                }

                val coverUri = currentPlaybackSession!!.getCoverUri(ctx)

                // Local covers used to be decoded here for every queue entry. With more than 10
                // tracks the queue is republished on every track change, decoding the same
                // full-resolution cover up to 10 times on the main thread. Use the shared,
                // downscaled cache instead and only attach the bitmap to the active window:
                // every window shows the same book artwork, and attaching it to all entries
                // would parcel multiple bitmaps into a single MediaSession.setQueue call.
                val bitmap = if (currentPlaybackSession!!.localLibraryItem?.coverContentUrl != null &&
                                windowIndex == player.currentMediaItemIndex) {
                  CoverBitmapCache.get(coverUri)
                } else {
                  null
                }

                // Fix for local images crashing on Android 11 for specific devices
                // https://stackoverflow.com/questions/64186578/android-11-mediastyle-notification-crash/64232958#64232958
                try {
                  ctx.grantUriPermission(
                          "com.android.systemui",
                          coverUri,
                          Intent.FLAG_GRANT_READ_URI_PERMISSION
                  )
                } catch (error: Exception) {
                  Log.e(tag, "Grant uri permission error $error")
                }

                val extra = Bundle()
                extra.putString(
                        MediaMetadataCompat.METADATA_KEY_ARTIST,
                        currentPlaybackSession!!.displayAuthor
                )

                val mediaDescriptionBuilder =
                        MediaDescriptionCompat.Builder()
                                .setExtras(extra)
                                .setTitle(currentPlaybackSession!!.displayTitle)

                bitmap?.let { mediaDescriptionBuilder.setIconBitmap(it) }
                  ?: mediaDescriptionBuilder.setIconUri(coverUri)

                return mediaDescriptionBuilder.build()
              }
            }

    setMediaSessionConnectorPlaybackActions()
    mediaSessionConnector.setQueueNavigator(queueNavigator)
    mediaSessionConnector.setPlaybackPreparer(MediaSessionPlaybackPreparer(this))

    mediaSession.setCallback(MediaSessionCallback(this))

    initializeMPlayer()
    currentPlayer = mPlayer

    val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
    btResumeCallback = object : AudioDeviceCallback() {
      override fun onAudioDevicesRemoved(removedDevices: Array<AudioDeviceInfo>) {
        val bumped = removedDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
        if (bumped != null && mPlayer.isPlaying && previousBtDevice == null) {
          previousBtDevice = bumped.productName
          Log.i(tag, "BT device '${bumped.productName}' bumped while playing, remembering it")
        }
      }
      override fun onAudioDevicesAdded(addedDevices: Array<AudioDeviceInfo>) {
        if (!stoppedByCarPowerOff || deviceSettings.autoResumeAfterCarDisconnect != true) return
        val returning = addedDevices.firstOrNull {
          it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP && it.productName == previousBtDevice
        }
        if (returning != null) {
          Log.i(tag, "Previous BT device '${previousBtDevice}' returned, resuming playback")
          stoppedByCarPowerOff = false
          previousBtDevice = null
          carDisconnectTimer?.cancel()
          carDisconnectTimer = null
          Handler(Looper.getMainLooper()).post { play() }
        }
      }
    }
    audioManager.registerAudioDeviceCallback(btResumeCallback, null)
    registerBoostRouteCallback()

    initCastPlayer()
  }

  fun handleCarDisconnectStop() {
    stoppedByCarPowerOff = true
    carDisconnectTimer?.cancel()
    carDisconnectTimer = Timer().schedule(15000L) {
      stoppedByCarPowerOff = false
      previousBtDevice = null
      carDisconnectTimer = null
    }
    pause()
  }

  private fun initCastPlayer() {
    val statusCode = GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(this)
    if (statusCode != ConnectionResult.SUCCESS) {
      Log.w(tag, "initCastPlayer: Google Play Services not available")
      return
    }

    val castContext =
            try {
              CastContext.getSharedInstance(applicationContext)
            } catch (e: Exception) {
              Log.e(tag, "initCastPlayer: CastContext not available", e)
              return
            }
    castPlayer =
            CastPlayer(castContext).apply {
              addListener(PlayerListener(this@PlayerNotificationService))
              setSessionAvailabilityListener(
                      object : SessionAvailabilityListener {
                        override fun onCastSessionAvailable() {
                          Log.d(tag, "SessionAvailabilityListener: onCastSessionAvailable")
                          Handler(Looper.getMainLooper()).post {
                            castRejoin.onSessionStarted()
                            if (!castRejoin.isRejoining) cancelCastRejoin("another cast session started")
                            switchToPlayer(true)
                          }
                        }

                        override fun onCastSessionUnavailable() {
                          Log.d(tag, "SessionAvailabilityListener: onCastSessionUnavailable")
                          Handler(Looper.getMainLooper()).post { switchToPlayer(false) }
                        }
                      }
              )
              onSuspendChanged = {
                if (it) castRejoin.onConnectionLost()
                clientEventEmitter?.onCastReconnecting(it)
              }
              onCastSessionEnded = { error, deviceId -> onCastSessionEnded(error, deviceId) }
            }
    mPlayer.addListener(
            object : Player.Listener {
              override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (playWhenReady) cancelCastRejoin("local playback started")
              }
            }
    )
  }

  /** Called where the user or the app ends the cast session, so that end is not rejoined. */
  fun onCastStopRequested(reason: String) {
    cancelCastRejoin(reason)
    castRejoin.onStopRequested()
  }

  private fun onCastSessionEnded(error: Int, deviceId: String?) {
    castRejoin.onSessionEnded(deviceId)
    if (castRejoin.attemptsUsedUp()) {
      return cancelCastRejoin("select failed ${CastRejoin.MAX_SELECT_ATTEMPTS} times, error $error")
    }
    val pending = castRejoin.pendingDeviceId() ?: return
    Log.d(tag, "castRejoin: session ended with error $error, device $deviceId, wait for $pending")
    val selector = castPlayer?.castContext?.mergedSelector
    if (castRejoinCallback == null && selector != null) {
      val callback =
              object : MediaRouter.Callback() {
                override fun onRouteAdded(router: MediaRouter, route: MediaRouter.RouteInfo) =
                        onCastRejoinRoute(router, route)

                override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) =
                        onCastRejoinRoute(router, route)
              }
      MediaRouter.getInstance(this)
              .addCallback(selector, callback, MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY)
      castRejoinCallback = callback
    }
    // A failed start (null device) keeps the window of the end that set it
    if (deviceId != null) {
      castRejoinHandler.removeCallbacks(castRejoinExpiry)
      castRejoinHandler.postDelayed(castRejoinExpiry, CastRejoin.REJOIN_WINDOW_MS)
    }
  }

  private fun onCastRejoinNetworkBack() {
    val pending = castRejoin.pendingDeviceId() ?: return
    if (castRejoin.isRejoining) return
    val router = MediaRouter.getInstance(this)
    val route = router.routes.find { CastDevice.getFromBundle(it.extras)?.deviceId == pending }
    Log.d(tag, "castRejoin: network back, route ${route?.name}")
    route?.let { onCastRejoinRoute(router, it) }
  }

  private fun onCastRejoinRoute(router: MediaRouter, route: MediaRouter.RouteInfo) {
    val pending = castRejoin.pendingDeviceId() ?: return cancelCastRejoin("window expired")
    val deviceId = CastDevice.getFromBundle(route.extras)?.deviceId
    if (deviceId != pending) return
    Log.d(
            tag,
            "castRejoin: route ${route.name} enabled=${route.isEnabled} state=${route.connectionState} description=${route.description}"
    )
    val title = (currentPlaybackSession ?: DeviceManager.deviceData.lastPlaybackSession)?.displayTitle
    if (!castRejoin.shouldSelect(deviceId, route.isEnabled, route.description?.toString(), title)) return
    Log.d(tag, "castRejoin: select ${route.name}")
    castRejoin.onRejoinStarted()
    CastTiming.start()
    stopCastRejoinScan()
    router.selectRoute(route)
  }

  /** Safe from any thread: MediaRouter needs the main thread. */
  fun cancelCastRejoin(reason: String) {
    if (Looper.myLooper() != Looper.getMainLooper()) {
      castRejoinHandler.post { cancelCastRejoin(reason) }
      return
    }
    if (castRejoin.pendingDeviceId() == null && castRejoinCallback == null && !castRejoin.isRejoining) return
    Log.d(tag, "castRejoin: cancel, $reason")
    castRejoin.cancel()
    castRejoinHandler.removeCallbacks(castRejoinExpiry)
    stopCastRejoinScan()
  }

  private fun stopCastRejoinScan() {
    castRejoinCallback?.let { MediaRouter.getInstance(this).removeCallback(it) }
    castRejoinCallback = null
  }

  private fun initializeMPlayer() {
    val customLoadControl: LoadControl =
            DefaultLoadControl.Builder()
                    .setBufferDurationsMs(
                            1000 * 20, // 20s min buffer
                            1000 * 45, // 45s max buffer
                            1000 * 5, // 5s playback start
                            1000 * 20 // 20s playback rebuffer
                    )
                    // Keep already played audio so rewinding within this window does not re-stream it
                    .setBackBuffer(deviceSettings.streamingBackBufferTimeMs, true)
                    // Back buffer bytes count against the byte target, so let time thresholds decide
                    .setPrioritizeTimeOverSizeThresholds(true)
                    .build()

    mPlayer =
            ExoPlayer.Builder(this)
                    .setLoadControl(customLoadControl)
                    .setSeekBackIncrementMs(deviceSettings.jumpBackwardsTimeMs)
                    .setSeekForwardIncrementMs(deviceSettings.jumpForwardTimeMs)
                    .build()
    mPlayer.setHandleAudioBecomingNoisy(true)
    mPlayer.addListener(PlayerListener(this))
    val contentType =
            if (deviceSettings.enableAudioDucking) {
              C.AUDIO_CONTENT_TYPE_MUSIC
            } else {
              C.AUDIO_CONTENT_TYPE_SPEECH
            }
    val audioAttributes: AudioAttributes =
            AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(contentType)
                    .build()
    mPlayer.setAudioAttributes(audioAttributes, true)

    // attach player to playerNotificationManager
    playerNotificationManager.setPlayer(mPlayer)

    mediaSessionConnector.setPlayer(chapterAware(mPlayer))
  }

  /*
    User callable methods
  */
  fun preparePlayer(
          playbackSession: PlaybackSession,
          playWhenReady: Boolean,
          playbackRate: Float?
  ) {
    // A different session is replacing one that is still being synced, e.g. choosing another book in Android
    // Auto while playing. The player reports no pause for the old session, so the syncer would keep saving the new
    // book's position under the old session. Sync the old session first and let the next play event start the new one.
    val syncingSessionId = mediaProgressSyncer.currentPlaybackSession?.id
    if (syncingSessionId != null && syncingSessionId != playbackSession.id) {
      if (mediaProgressSyncer.listeningTimerRunning) {
        mediaProgressSyncer.stop {
          PlayerListener.lazyIsPlaying = false
          Handler(Looper.getMainLooper()).post { preparePlayer(playbackSession, playWhenReady, playbackRate) }
        }
        return
      }
      mediaProgressSyncer.reset()
    }

    castDecisionGeneration++
    startServiceIfNotStarted()

    // TODO: When an item isFinished the currentTime should be reset to 0
    //        will reset the time if currentTime is within 5s of duration (for android auto)
    Log.d(
            tag,
            "Prepare Player Session Current Time=${playbackSession.currentTime}, Duration=${playbackSession.duration}"
    )
    if (playbackSession.duration - playbackSession.currentTime < 5) {
      Log.d(tag, "Prepare Player Session is finished, so restart it")
      playbackSession.currentTime = 0.0
    }

    isClosed = false

    val mediaItems = playbackSession.getMediaItems(ctx)
    val playbackRateToUse = playbackRate ?: initialPlaybackRate ?: 1f
    initialPlaybackRate = playbackRate

    // Set actions on Android Auto like jump forward/backward
    setMediaSessionConnectorCustomActions(playbackSession)

    playbackSession.mediaPlayer = getMediaPlayer()

    if (playbackSession.mediaPlayer == PLAYER_CAST && playbackSession.isLocal) {
      Log.w(tag, "Cannot cast local media item - switching player")
      currentPlaybackSession = null
      switchToPlayer(false)
      playbackSession.mediaPlayer = getMediaPlayer()
    }

    if (playbackSession.mediaPlayer == PLAYER_CAST) {
      // If cast-player is the first player to be used
      mediaSessionConnector.setPlayer(chapterAware(castPlayer))
      playerNotificationManager.setPlayer(castPlayer)
    }

    publishPlaybackSession(playbackSession)
    AbsLogger.info("PlayerNotificationService", "preparePlayer: Started playback session for item ${currentPlaybackSession?.mediaItemId}. MediaPlayer ${currentPlaybackSession?.mediaPlayer}")

    if (mediaItems.isEmpty()) {
      Log.e(tag, "Invalid playback session no media items to play")
      currentPlaybackSession = null
      return
    }

    if (mPlayer == currentPlayer) {
      val mediaSource: MediaSource

      if (playbackSession.isLocal) {
        AbsLogger.info("PlayerNotificationService", "preparePlayer: Playing local item ${currentPlaybackSession?.mediaItemId}.")
        val dataSourceFactory = DefaultDataSource.Factory(ctx)

        val extractorsFactory = DefaultExtractorsFactory()
        extractorsFactory.setConstantBitrateSeekingEnabled(true)

        if (DeviceManager.deviceData.deviceSettings?.enableMp3IndexSeeking == true) {
          // @see
          // https://exoplayer.dev/troubleshooting.html#why-is-seeking-inaccurate-in-some-mp3-files
          extractorsFactory.setMp3ExtractorFlags(Mp3Extractor.FLAG_ENABLE_INDEX_SEEKING)
        }

        mediaSource =
                ProgressiveMediaSource.Factory(dataSourceFactory, extractorsFactory)
                        .createMediaSource(mediaItems[0])
      } else if (!playbackSession.isHLS) {
        AbsLogger.info("PlayerNotificationService", "preparePlayer: Direct playing item ${currentPlaybackSession?.mediaItemId}.")
        val dataSourceFactory = DefaultHttpDataSource.Factory()

        val extractorsFactory = DefaultExtractorsFactory()
        extractorsFactory.setConstantBitrateSeekingEnabled(true)

        if (DeviceManager.deviceData.deviceSettings?.enableMp3IndexSeeking == true) {
          // @see
          // https://exoplayer.dev/troubleshooting.html#why-is-seeking-inaccurate-in-some-mp3-files
          extractorsFactory.setMp3ExtractorFlags(Mp3Extractor.FLAG_ENABLE_INDEX_SEEKING)
        }

        dataSourceFactory.setUserAgent(channelId)
        mediaSource =
                ProgressiveMediaSource.Factory(dataSourceFactory, extractorsFactory)
                        .createMediaSource(mediaItems[0])
      } else {
        AbsLogger.info("PlayerNotificationService", "preparePlayer: Playing HLS stream of item ${currentPlaybackSession?.mediaItemId}.")
        val dataSourceFactory = DefaultHttpDataSource.Factory()
        dataSourceFactory.setUserAgent(channelId)
        dataSourceFactory.setDefaultRequestProperties(
                hashMapOf("Authorization" to "Bearer ${DeviceManager.token}")
        )
        mediaSource = HlsMediaSource.Factory(dataSourceFactory).createMediaSource(mediaItems[0])
      }
      mPlayer.setMediaSource(mediaSource)

      // Add remaining media items if multi-track
      if (mediaItems.size > 1) {
        currentPlayer.addMediaItems(mediaItems.subList(1, mediaItems.size))
        Log.d(tag, "currentPlayer total media items ${currentPlayer.mediaItemCount}")

        val currentTrackIndex = playbackSession.getCurrentTrackIndex()
        val currentTrackTime = playbackSession.getCurrentTrackTimeMs()
        Log.d(
                tag,
                "currentPlayer current track index $currentTrackIndex & current track time $currentTrackTime"
        )
        currentPlayer.seekTo(currentTrackIndex, currentTrackTime)
      } else {
        currentPlayer.seekTo(playbackSession.currentTimeMs)
      }

      Log.d(
              tag,
              "Prepare complete for session ${currentPlaybackSession?.displayTitle} | ${currentPlayer.mediaItemCount}"
      )
      currentPlayer.playWhenReady = playWhenReady
      currentPlayer.setPlaybackSpeed(playbackRateToUse)

      currentPlayer.prepare()
    } else if (castPlayer != null) {
      val currentTrackIndex = playbackSession.getCurrentTrackIndex()
      val currentTrackTime = playbackSession.getCurrentTrackTimeMs()
      val mediaType = playbackSession.mediaType
      Log.d(tag, "Loading cast player $currentTrackIndex $currentTrackTime $mediaType")

      castPlayer?.load(
              mediaItems,
              currentTrackIndex,
              currentTrackTime,
              playWhenReady,
              playbackRateToUse,
              mediaType
      )
    }
  }

  private fun startServiceIfNotStarted() {
    if (!isStarted) {
      Log.i(tag, "preparePlayer: foreground service not started - Starting service --")
      Intent(ctx, PlayerNotificationService::class.java).also { intent ->
        ContextCompat.startForegroundService(ctx, intent)
      }
    }
  }

  private fun publishPlaybackSession(playbackSession: PlaybackSession) {
    currentPlaybackSession = playbackSession
    DeviceManager.setLastPlaybackSession(
            playbackSession
    ) // Save playback session to use when app is closed

    metadataArtJob?.cancel()
    metadataArtJob =
            playbackSession.resolveCoverBitmapAsync(ctx, metadataScope) {
              if (currentPlaybackSession === playbackSession) {
                playbackSession.mediaSessionCoverUri?.let { grantMediaSessionCoverUri(it) }
                Log.i(tag, "MediaSession cover ready: uriScheme=${playbackSession.mediaSessionCoverUri?.scheme ?: "fallback"}")
                mediaSessionConnector.invalidateMediaSessionMetadata()
                mediaSessionConnector.invalidateMediaSessionQueue()
              }
            }
    mediaSessionConnector.invalidateMediaSessionMetadata()

    // Notify client
    clientEventEmitter?.onPlaybackSession(playbackSession)

    // Update widget
    DeviceManager.widgetUpdater?.onPlayerChanged(this)
  }

  /** Takes over the media the receiver already plays, without a load. */
  private fun attachToReceiver(playbackSession: PlaybackSession, castPlayer: CastPlayer) {
    startServiceIfNotStarted()
    isClosed = false
    val isPlaying = castPlayer.receiverIsPlaying()
    val sessionTimeMs = playbackSession.currentTimeMs
    // getCurrentTime() reads the track offsets of the current session
    currentPlaybackSession = playbackSession
    val receiverTimeMs = getCurrentTime()
    val seekReceiver = !isPlaying && receiverTimeMs < sessionTimeMs
    if (seekReceiver) {
      Log.d(tag, "attachToReceiver: receiver paused behind at $receiverTimeMs, seek it to $sessionTimeMs")
    } else {
      Log.d(tag, "attachToReceiver: take receiver time $receiverTimeMs, playing=$isPlaying")
      playbackSession.currentTime = receiverTimeMs / 1000.0
    }
    playbackSession.mediaPlayer = PLAYER_CAST
    setMediaSessionConnectorCustomActions(playbackSession)
    publishPlaybackSession(playbackSession)

    // Keep PlayerListener in step, so it does not drop the receiver's next pause
    PlayerListener.lazyIsPlaying = isPlaying
    clientEventEmitter?.onPlayingUpdate(isPlaying)
    if (isPlaying) mediaProgressSyncer.play(playbackSession)
    sendClientMetadata(PlayerState.READY)

    if (seekReceiver) {
      seekPlayer(sessionTimeMs)
      mediaProgressSyncer.seek(sessionTimeMs / 1000.0)
    }
  }

  private fun joinCastReceiver(wasPlaying: Boolean, generation: Int) {
    // A superseded decision must not touch the rejoin state of the newer one
    if (generation != castDecisionGeneration) {
      Log.d(tag, "switchToPlayer: cast attach decision $generation superseded by $castDecisionGeneration")
      return
    }
    val isRejoining = castRejoin.isRejoining
    // Cancelled between the route select and now
    val rejoinCancelled = castRejoin.pendingDeviceId() == null
    if (isRejoining) cancelCastRejoin("rejoin session started")
    castRejoin.isRejoining = false
    val castPlayer = castPlayer ?: return
    // The session can end while the receiver answers the status request
    if (currentPlayer != castPlayer) return

    fun ref(session: PlaybackSession?) =
            session?.let { CastMediaRef(it.id, it.libraryItemId, it.episodeId) }
    val current = currentPlaybackSession
    val saved = DeviceManager.deviceData.lastPlaybackSession?.takeIf { !it.isLocal }
    val receiver = castPlayer.receiverMediaRef()
    val decision = decideCastAttach(receiver, ref(current), ref(saved))
    Log.d(
            tag,
            "switchToPlayer: cast attach $decision receiver=$receiver current=${current?.id} saved=${saved?.id}"
    )
    CastTiming.stage("DECIDED $decision")

    if (isRejoining &&
                    (rejoinCancelled || decision != CastAttach.ATTACH_CURRENT && decision != CastAttach.ATTACH_SAVED)
    ) {
      Log.d(tag, "castRejoin: end the new session, decision $decision, cancelled $rejoinCancelled")
      onCastStopRequested("rejoin only attaches")
      castPlayer.castContext.sessionManager.endCurrentSession(false)
      return
    }

    // The queue ids did not come in time: without the timeline the receiver time is unknown
    if (decision != CastAttach.LOAD && decision != CastAttach.NONE && castPlayer.mediaItemCount == 0) {
      Log.d(tag, "switchToPlayer: cast attach $decision without receiver queue ids, load at session time")
      reloadSession(if (decision == CastAttach.ATTACH_SAVED) saved else current, wasPlaying, wasPlaying)
      return
    }

    when (decision) {
      CastAttach.ATTACH_CURRENT -> current?.let { attachToReceiver(it, castPlayer) }
      CastAttach.ATTACH_SAVED -> saved?.let { attachToReceiver(it, castPlayer) }
      CastAttach.LOAD_AT_RECEIVER_POSITION ->
              current?.let {
                val isPlaying = castPlayer.receiverIsPlaying()
                val receiverTimeMs = getCurrentTime()
                if (isPlaying || receiverTimeMs > it.currentTimeMs) it.currentTime = receiverTimeMs / 1000.0
                preparePlayer(it, isPlaying, null)
              }
      CastAttach.LOAD -> reloadSession(current ?: saved, wasPlaying, wasPlaying)
      CastAttach.NONE -> {}
    }
  }

  private fun setMediaSessionConnectorCustomActions(playbackSession: PlaybackSession) {
    val mediaItems = playbackSession.getMediaItems(ctx)
    val customActionProviders =
            mutableListOf(
                    JumpBackwardCustomActionProvider(),
                    JumpForwardCustomActionProvider(),
                    ChangePlaybackSpeedCustomActionProvider() // Will be pushed to far left
            )
    // Extra previous/next buttons: by chapter when the book has chapters (unless chapter buttons are
    // already beside play), else by track
    val chapterButtonsAsCustom = playbackSession.chapters.isNotEmpty() && !deviceSettings.carButtonsSkipChapters
    val trackButtons = playbackSession.chapters.isEmpty() && playbackSession.mediaPlayer != PLAYER_CAST && mediaItems.size > 1
    if (chapterButtonsAsCustom || trackButtons) {
      customActionProviders.addAll(
              listOf(
                      SkipBackwardCustomActionProvider(),
                      SkipForwardCustomActionProvider(),
              )
      )
    }
    mediaSessionConnector.setCustomActionProviders(*customActionProviders.toTypedArray())
  }

  /** Rebuild the Android Auto / media buttons after the button settings changed. */
  fun refreshMediaSessionActions() {
    mediaProgressSyncer.currentPlaybackSession?.let { setMediaSessionConnectorCustomActions(it) }
    mediaSessionConnector.invalidateMediaSessionPlaybackState()
  }

  /** A next/previous press (steering wheel, headset, Bluetooth): jump or change chapter, per the setting. */
  fun nextPreviousPress(next: Boolean) {
    if (deviceSettings.nextPreviousSkipsChapters) {
      if (next) skipToNext() else skipToPrevious()
    } else {
      if (next) jumpForward() else jumpBackward()
    }
  }

  fun setMediaSessionConnectorPlaybackActions() {
    var playbackActions =
            PlaybackStateCompat.ACTION_PLAY_PAUSE or
                    PlaybackStateCompat.ACTION_PLAY or
                    PlaybackStateCompat.ACTION_PAUSE or
                    PlaybackStateCompat.ACTION_FAST_FORWARD or
                    PlaybackStateCompat.ACTION_REWIND or
                    PlaybackStateCompat.ACTION_STOP

    if (deviceSettings.allowSeekingOnMediaControls) {
      playbackActions = playbackActions or PlaybackStateCompat.ACTION_SEEK_TO
    }
    mediaSessionConnector.setEnabledPlaybackActions(playbackActions)
  }

  fun handlePlayerPlaybackError(errorMessage: String) {
    // On error and was attempting to direct play - fallback to transcode
    currentPlaybackSession?.let { playbackSession ->
      if (playbackSession.isDirectPlay) {
        val playItemRequestPayload = getPlayItemRequestPayload(true)
        Log.d(tag, "Fallback to transcode $playItemRequestPayload.mediaPlayer")

        val libraryItemId = playbackSession.libraryItemId ?: "" // Must be true since direct play
        val episodeId = playbackSession.episodeId
        mediaProgressSyncer.stop(false) {
          apiHandler.playLibraryItem(libraryItemId, episodeId, playItemRequestPayload) {
            if (it == null) { // Play request failed
              clientEventEmitter?.onPlaybackFailed(errorMessage)
              closePlayback(true)
            } else {
              Handler(Looper.getMainLooper()).post { preparePlayer(it, true, null) }
            }
          }
        }
      } else {
        clientEventEmitter?.onPlaybackFailed(errorMessage)
        closePlayback(true)
      }
    }
  }

  fun handlePlaybackEnded() {
    Log.d(tag, "handlePlaybackEnded")
    if (isAndroidAuto && currentPlaybackSession?.isPodcastEpisode == true) {
      Log.d(tag, "Podcast playback ended on android auto")
      val libraryItem = currentPlaybackSession?.libraryItem ?: return

      // Need to sync with server to set as finished
      mediaProgressSyncer.finished {
        // Need to reload media progress
        mediaManager.loadServerUserMediaProgress {
          val podcast = libraryItem.media as Podcast
          val nextEpisode = podcast.getNextUnfinishedEpisode(libraryItem.id, mediaManager)
          Log.d(tag, "handlePlaybackEnded nextEpisode=$nextEpisode")
          nextEpisode?.let { podcastEpisode ->
            mediaManager.play(libraryItem, podcastEpisode, getPlayItemRequestPayload(false)) {
              if (it == null) {
                Log.e(tag, "Failed to play library item")
              } else {
                val playbackRate = mediaManager.getSavedPlaybackRate()
                Handler(Looper.getMainLooper()).post { preparePlayer(it, true, playbackRate) }
              }
            }
          }
        }
      }
    }
  }

  fun startNewPlaybackSession() {
    currentPlaybackSession?.let { playbackSession ->
      Log.i(tag, "Starting new playback session for ${playbackSession.displayTitle}")

      val forceTranscode = playbackSession.isHLS // If already HLS then force
      val playItemRequestPayload = getPlayItemRequestPayload(forceTranscode)

      val libraryItemId = playbackSession.libraryItemId ?: "" // Must be true since direct play
      val episodeId = playbackSession.episodeId
      mediaProgressSyncer.stop(false) {
        apiHandler.playLibraryItem(libraryItemId, episodeId, playItemRequestPayload) {
          if (it == null) {
            Log.e(tag, "Failed to start new playback session")
          } else {
            Log.d(
                    tag,
                    "New playback session response from server with session id ${it.id} for \"${it.displayTitle}\""
            )
            Handler(Looper.getMainLooper()).post { preparePlayer(it, true, null) }
          }
        }
      }
    }
  }

  fun switchToPlayer(useCastPlayer: Boolean) {
    val wasPlaying = currentPlayer.isPlaying
    if (useCastPlayer) {
      if (currentPlayer == castPlayer) {
        Log.d(tag, "switchToPlayer: Already using Cast Player " + castPlayer?.deviceInfo)
        return
      } else {
        Log.d(tag, "switchToPlayer: Switching to cast player from exo player stop exo player")
        mPlayer.stop()
      }
    } else {
      if (currentPlayer == mPlayer) {
        Log.d(tag, "switchToPlayer: Already using Exo Player " + mPlayer.deviceInfo)
        return
      } else if (castPlayer != null) {
        Log.d(tag, "switchToPlayer: Switching to exo player from cast player stop cast player")
        castPlayer?.stop()
      }
    }

    if (currentPlaybackSession == null) {
      Log.e(tag, "switchToPlayer: No Current playback session")
    } else {
      isSwitchingPlayer = true
    }

    // Playback session in progress syncer is a copy that is up-to-date so replace current here with
    // that
    //  TODO: bad design here implemented to prevent the session in MediaProgressSyncer from
    // changing while syncing
    if (mediaProgressSyncer.currentPlaybackSession != null) {
      currentPlaybackSession = mediaProgressSyncer.currentPlaybackSession?.clone()
    }

    currentPlayer =
            if (useCastPlayer) {
              Log.d(tag, "switchToPlayer: Using Cast Player " + castPlayer?.deviceInfo)
              mediaSessionConnector.setPlayer(chapterAware(castPlayer))
              playerNotificationManager.setPlayer(castPlayer)
              setMediaSessionToCastVolume()
              castPlayer as CastPlayer
            } else {
              Log.d(tag, "switchToPlayer: Using ExoPlayer")
              mediaSessionConnector.setPlayer(chapterAware(mPlayer))
              playerNotificationManager.setPlayer(mPlayer)
              setMediaSessionToLocalVolume()
              mPlayer
            }

    clientEventEmitter?.onMediaPlayerChanged(getMediaPlayer())

    if (useCastPlayer) {
      val generation = ++castDecisionGeneration
      castPlayer?.whenReceiverStatusKnown { joinCastReceiver(wasPlaying, generation) }
    } else {
      reloadSession(currentPlaybackSession, wasPlaying, false)
    }
  }

  /** [playWhenReady] false: a switch to the phone pauses, so a lost cast does not start the phone speaker. */
  private fun reloadSession(session: PlaybackSession?, wasPlaying: Boolean, playWhenReady: Boolean) {
    session?.let {
      Log.d(tag, "switchToPlayer: Starting new playback session ${it.displayTitle} playWhenReady=$playWhenReady")
      if (wasPlaying && !playWhenReady) {
        clientEventEmitter?.onPlayingUpdate(false)
      }

      // TODO: Start a new playback session here instead of using the existing
      preparePlayer(it, playWhenReady, null)
    }
  }

  private fun setMediaSessionToCastVolume() {
    val currentVol = try { castPlayer?.getDeviceVolume() ?: 0 } catch (_: Exception) { 0 }
    val provider = object : VolumeProviderCompat(VolumeProviderCompat.VOLUME_CONTROL_ABSOLUTE, 100, currentVol) {
      override fun onSetVolumeTo(volume: Int) {
        // Clamp, update UI immediately, then send to device
        val clamped = volume.coerceIn(0, 100)
        setCurrentVolume(clamped)
        try { castPlayer?.setDeviceVolume(clamped) } catch (_: Exception) {}
      }

      override fun onAdjustVolume(direction: Int) {
        // Use Android-provided step (−1, 0, +1). Clamp, update UI immediately, then send.
        val current = currentVolume
        val target = (current + direction).coerceIn(0, 100)
        setCurrentVolume(target)
        try { castPlayer?.setDeviceVolume(target) } catch (_: Exception) {}
      }
    }
    remoteVolumeProvider = provider
    mediaSession.setPlaybackToRemote(provider)
  }

  private fun setMediaSessionToLocalVolume() {
    mediaSession.setPlaybackToLocal(AudioManager.STREAM_MUSIC)
    remoteVolumeProvider = null
  }

  fun getCurrentTrackStartOffsetMs(): Long {
    return if (currentPlayer.mediaItemCount > 1) {
      val windowIndex = currentPlayer.currentMediaItemIndex
      val currentTrackStartOffset = currentPlaybackSession?.getTrackStartOffsetMs(windowIndex) ?: 0L
      currentTrackStartOffset
    } else {
      0
    }
  }

  fun getCurrentTime(): Long {
    return currentPlayer.currentPosition + getCurrentTrackStartOffsetMs()
  }

  fun getCurrentTimeSeconds(): Double {
    return getCurrentTime() / 1000.0
  }

  private fun getBufferedTime(): Long {
    return currentPlayer.bufferedPosition + getCurrentTrackStartOffsetMs()
  }

  fun getBufferedTimeSeconds(): Double {
    return getBufferedTime() / 1000.0
  }

  fun getDuration(): Long {
    return currentPlaybackSession?.totalDurationMs ?: 0L
  }

  fun getCurrentPlaybackSessionCopy(): PlaybackSession? {
    return currentPlaybackSession?.clone()
  }

  fun getCurrentBookChapter(): BookChapter? {
    return currentPlaybackSession?.getChapterForTime(this.getCurrentTime())
  }

  fun getEndTimeOfChapterOrTrack(): Long? {
    return getCurrentBookChapter()?.endMs ?: currentPlaybackSession?.getCurrentTrackEndTime()
  }

  private fun getNextBookChapter(): BookChapter? {
    return currentPlaybackSession?.getNextChapterForTime(this.getCurrentTime())
  }

  fun getEndTimeOfNextChapterOrTrack(): Long? {
    return getNextBookChapter()?.endMs ?: currentPlaybackSession?.getNextTrackEndTime()
  }

  // Called from PlayerListener play event
  // check with server if progress has updated since last play and sync progress update
  fun checkCurrentSessionProgress(seekBackTime: Long): Boolean {
    if (currentPlaybackSession == null) return true

    mediaProgressSyncer.currentPlaybackSession?.let { playbackSession ->
      if (!DeviceManager.checkConnectivity(ctx)) {
        return true // carry on
      }

      if (playbackSession.isLocal) {

        // Make sure this connection config exists
        val serverConnectionConfig =
                DeviceManager.getServerConnectionConfig(playbackSession.serverConnectionConfigId)
        if (serverConnectionConfig == null) {
          Log.d(
                  tag,
                  "checkCurrentSessionProgress: Local library item server connection config is not saved ${playbackSession.serverConnectionConfigId}"
          )
          return true // carry on
        }

        // Local playback session check if server has updated media progress
        Log.d(
                tag,
                "checkCurrentSessionProgress: Checking if local media progress was updated on server"
        )
        apiHandler.getMediaProgress(
                playbackSession.libraryItemId!!,
                playbackSession.episodeId,
                serverConnectionConfig
        ) { mediaProgress ->
          if (mediaProgress != null &&
                          mediaProgress.lastUpdate > playbackSession.updatedAt &&
                          mediaProgress.currentTime != playbackSession.currentTime
          ) {
            Log.d(
                    tag,
                    "checkCurrentSessionProgress: Media progress was updated since last play time updating from ${playbackSession.currentTime} to ${mediaProgress.currentTime}"
            )
            mediaProgressSyncer.syncFromServerProgress(mediaProgress)

            // Update current playback session stored in PNS since MediaProgressSyncer version is a
            // copy
            mediaProgressSyncer.currentPlaybackSession?.let { updatedPlaybackSession ->
              currentPlaybackSession = updatedPlaybackSession
            }

            Handler(Looper.getMainLooper()).post {
              seekPlayer(playbackSession.currentTimeMs)
              // Should already be playing
              currentPlayer.volume = 1F // Volume on sleep timer might have decreased this
              currentPlaybackSession?.let { mediaProgressSyncer.play(it) }
              clientEventEmitter?.onPlayingUpdate(true)
            }
          } else {
            Handler(Looper.getMainLooper()).post {
              if (seekBackTime > 0L) {
                seekBackward(seekBackTime)
              }

              // Should already be playing
              currentPlayer.volume = 1F // Volume on sleep timer might have decreased this
              mediaProgressSyncer.currentPlaybackSession?.let { playbackSession ->
                mediaProgressSyncer.play(playbackSession)
              }
              clientEventEmitter?.onPlayingUpdate(true)
            }
          }
        }
      } else {
        // Streaming from server so check if playback session still exists on server
        Log.d(
                tag,
                "checkCurrentSessionProgress: Checking if playback session ${playbackSession.id} for server stream is still available"
        )
        apiHandler.getPlaybackSession(playbackSession.id) {
          if (it == null) {
            Log.d(
                    tag,
                    "checkCurrentSessionProgress: Playback session does not exist on server - start new playback session"
            )

            Handler(Looper.getMainLooper()).post {
              currentPlayer.pause()
              startNewPlaybackSession()
            }
          } else {
            Log.d(tag, "checkCurrentSessionProgress: Playback session still available on server")
            Handler(Looper.getMainLooper()).post {
              if (seekBackTime > 0L) {
                seekBackward(seekBackTime)
              }

              currentPlayer.volume = 1F // Volume on sleep timer might have decreased this
              mediaProgressSyncer.currentPlaybackSession?.let { playbackSession ->
                mediaProgressSyncer.play(playbackSession)
              }

              clientEventEmitter?.onPlayingUpdate(true)
            }
          }
        }
      }
    }
    return false
  }

  fun play() {
    if (currentPlayer.isPlaying) {
      Log.d(tag, "Already playing")
      return
    }
    currentPlayer.volume = 1F
    currentPlayer.play()
  }

  /**
   * Play, or if the player was torn down while paused (e.g. service killed after the car was
   * turned off) reload the last playback session first so Android Auto / media buttons can resume.
   */
  fun playOrResumeLastSession() {
    if (!prepareLastPlaybackSession(true)) {
      play()
    } else {
      // A media button sent while the app is closed binds, delivers the key and unbinds right
      // away, destroying the service before the prepare runs. Starting it keeps it alive.
      // (isStarted can't be relied on here, onGetRoot sets it for bound clients)
      try {
        startService(Intent(ctx, PlayerNotificationService::class.java))
      } catch (error: Exception) {
        Log.e(tag, "playOrResumeLastSession: Failed to start service $error")
      }
    }
  }

  /**
   * Prepares the last saved playback session when nothing is loaded in the player.
   * Downloaded items are preferred so this works without a server connection.
   * @return true if a session is being prepared
   */
  fun prepareLastPlaybackSession(playWhenReady: Boolean): Boolean {
    if (currentPlaybackSession != null) return false
    val lastSession = DeviceManager.deviceData.lastPlaybackSession ?: return false
    val playbackRate = mediaManager.getSavedPlaybackRate()

    val localLibraryItem =
            lastSession.localLibraryItem?.id?.let { DeviceManager.dbManager.getLocalLibraryItem(it) }
                    ?: lastSession.libraryItemId?.let { DeviceManager.dbManager.getLocalLibraryItemByLId(it) }
    if (localLibraryItem != null) {
      var episode: PodcastEpisode? = null
      if (lastSession.isPodcastEpisode) {
        episode = (localLibraryItem.media as? Podcast)?.episodes?.find {
          it.id == lastSession.localEpisodeId || (lastSession.episodeId != null && it.serverEpisodeId == lastSession.episodeId)
        }
        if (episode == null) {
          AbsLogger.info(tag, "prepareLastPlaybackSession: Local podcast episode not found for last session")
          return false
        }
      }
      if (!localLibraryItem.hasTracks(ctx, episode)) {
        AbsLogger.info(tag, "prepareLastPlaybackSession: Local item ${localLibraryItem.id} has no tracks on device")
        return false
      }

      AbsLogger.info(tag, "prepareLastPlaybackSession: Resuming local item \"${localLibraryItem.media.metadata.title}\"")
      val playbackSession = localLibraryItem.getPlaybackSession(episode, getDeviceInfo())
      Handler(Looper.getMainLooper()).post {
        mediaProgressSyncer.reset()
        preparePlayer(playbackSession, playWhenReady, playbackRate)
      }
      return true
    }

    val libraryItemId = lastSession.libraryItemId ?: return false
    if (DeviceManager.serverConnectionConfig == null) {
      DeviceManager.serverConnectionConfig = DeviceManager.getServerConnectionConfig(lastSession.serverConnectionConfigId)
    }
    if (DeviceManager.serverConnectionConfig == null) {
      AbsLogger.info(tag, "prepareLastPlaybackSession: No server connection for last session")
      return false
    }

    AbsLogger.info(tag, "prepareLastPlaybackSession: Resuming server item \"${lastSession.displayTitle}\"")
    apiHandler.playLibraryItem(libraryItemId, lastSession.episodeId, getPlayItemRequestPayload(false)) {
      if (it == null) {
        AbsLogger.info(tag, "prepareLastPlaybackSession: Server play request failed")
      } else {
        Handler(Looper.getMainLooper()).post { preparePlayer(it, playWhenReady, playbackRate) }
      }
    }
    return true
  }

  fun pause() {
    currentPlayer.pause()
  }

  fun playPause(): Boolean {
    return if (currentPlayer.isPlaying) {
      pause()
      false
    } else {
      play()
      true
    }
  }

  fun seekPlayer(time: Long) {
    var timeToSeek = time
    Log.d(tag, "seekPlayer mediaCount = ${currentPlayer.mediaItemCount} | $timeToSeek")
    if (timeToSeek < 0) {
      Log.w(tag, "seekPlayer invalid time $timeToSeek - setting to 0")
      timeToSeek = 0L
    } else if (timeToSeek > getDuration()) {
      Log.w(tag, "seekPlayer invalid time $timeToSeek - setting to MAX - 2000")
      timeToSeek = getDuration() - 2000L
    }

    if (currentPlayer.mediaItemCount > 1) {
      currentPlaybackSession?.currentTime = timeToSeek / 1000.0
      val newWindowIndex = currentPlaybackSession?.getCurrentTrackIndex() ?: 0
      val newTimeOffset = currentPlaybackSession?.getCurrentTrackTimeMs() ?: 0
      Log.d(tag, "seekPlayer seekTo $newWindowIndex | $newTimeOffset")
      currentPlayer.seekTo(newWindowIndex, newTimeOffset)
    } else {
      currentPlayer.seekTo(timeToSeek)
    }
  }

  fun skipToPrevious() {
    val session = currentPlaybackSession
    val now = getCurrentTime()
    val ch = session?.getChapterForTime(now)
    if (session == null || ch == null) {
      currentPlayer.seekToPrevious()
      return
    }
    // More than 3s into the chapter: restart it. Otherwise go to the previous chapter.
    if (now - ch.startMs > 3000L) {
      seekPlayer(ch.startMs)
    } else {
      val prev = session.chapters.filter { it.startMs < ch.startMs }.maxByOrNull { it.startMs }
      seekPlayer(prev?.startMs ?: ch.startMs)
    }
  }

  fun skipToNext() {
    val next = currentPlaybackSession?.getNextChapterForTime(getCurrentTime())
    if (next != null) {
      seekPlayer(next.startMs)
    } else if (currentPlaybackSession?.chapters.isNullOrEmpty()) {
      currentPlayer.seekToNext()
    }
  }

  private fun chapterAware(player: Player?): Player? {
    return player?.let { ChapterAwarePlayer(it, this) }
  }

  // Android Auto extrapolates the progress bar from the last playback state, so when the
  // chapter changes (or the user seeks into another chapter) the session state and metadata
  // (duration, chapter title) must be refreshed.
  private var lastChapterId: Int? = null
  private val chapterWatchHandler = Handler(Looper.getMainLooper())
  private val chapterWatchRunnable = object : Runnable {
    override fun run() {
      refreshChapterState()
      if (!isClosed && currentPlayer.isPlaying) chapterWatchHandler.postDelayed(this, 1000)
    }
  }

  fun refreshChapterState(force: Boolean = false) {
    val id = getCurrentBookChapter()?.id
    if (force || id != lastChapterId) {
      lastChapterId = id
      mediaSessionConnector.invalidateMediaSessionMetadata()
      mediaSessionConnector.invalidateMediaSessionPlaybackState()
    }
  }

  fun startChapterWatch() {
    chapterWatchHandler.removeCallbacks(chapterWatchRunnable)
    chapterWatchHandler.post(chapterWatchRunnable)
  }

  fun jumpForward() {
    seekForward(deviceSettings.jumpForwardTimeMs)
  }

  fun jumpBackward() {
    seekBackward(deviceSettings.jumpBackwardsTimeMs)
  }

  fun seekForward(amount: Long) {
    seekPlayer(getCurrentTime() + amount)
  }

  fun seekBackward(amount: Long) {
    seekPlayer(getCurrentTime() - amount)
  }

  fun setPlaybackSpeed(speed: Float) {
    mediaManager.userSettingsPlaybackRate = speed
    currentPlayer.setPlaybackSpeed(speed)

    // Refresh Android Auto actions
    mediaProgressSyncer.currentPlaybackSession?.let { setMediaSessionConnectorCustomActions(it) }
  }

  /** The audio output in use, for the volume boost: "bt:<device name>", "wired" or "speaker". */
  var audioConnection: String = "speaker"
    private set
  private var boostRouteCallback: AudioDeviceCallback? = null

  /**
   * Bluetooth first (media, then LE audio, then the call profile: a car running Android Auto keeps its Bluetooth
   * call connection even when the audio itself goes over USB or Wi-Fi), then wired or USB headphones, else the speaker.
   */
  private fun detectAudioConnection(): String {
    val outputs = (getSystemService(Context.AUDIO_SERVICE) as AudioManager).getDevices(AudioManager.GET_DEVICES_OUTPUTS)
    val bluetooth = listOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
    for (type in bluetooth) {
      outputs.firstOrNull { it.type == type && !it.productName.isNullOrBlank() }?.let { return "bt:${it.productName}" }
    }
    val wired = listOf(AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET)
    if (outputs.any { it.type in wired }) return "wired"
    return "speaker"
  }

  /** Re-detect the audio connection and apply its boost (its own, or the default). Main thread. */
  fun refreshVolumeBoost() {
    val connection = detectAudioConnection()
    val settings = deviceSettings
    if (!settings.audioConnections.contains(connection)) {
      settings.audioConnections.add(connection)
      DeviceManager.deviceData.deviceSettings = settings
      DeviceManager.dbManager.saveDeviceData(DeviceManager.deviceData)
    }
    if (connection != audioConnection) Log.i(tag, "Audio connection: $connection")
    audioConnection = connection
    setVolumeBoost(settings.boostByConnection[connection] ?: settings.boostDefaultDb)
  }

  /** Set the boost for the connection in use (null: use the default again). */
  fun setVolumeBoostForCurrentConnection(gainDb: Float?) {
    val settings = deviceSettings
    if (gainDb == null) settings.boostByConnection.remove(audioConnection)
    else settings.boostByConnection[audioConnection] = gainDb.coerceIn(0f, 15f)
    DeviceManager.deviceData.deviceSettings = settings
    DeviceManager.dbManager.saveDeviceData(DeviceManager.deviceData)
    refreshVolumeBoost()
  }

  private fun registerBoostRouteCallback() {
    val callback = object : AudioDeviceCallback() {
      override fun onAudioDevicesAdded(addedDevices: Array<AudioDeviceInfo>) = refreshVolumeBoost()
      override fun onAudioDevicesRemoved(removedDevices: Array<AudioDeviceInfo>) = refreshVolumeBoost()
    }
    boostRouteCallback = callback
    // Called at once with the devices already connected, so the boost is set from the start.
    (getSystemService(Context.AUDIO_SERVICE) as AudioManager).registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
  }

  fun setVolumeBoost(gainDb: Float) {
    volumeBoostDb = gainDb.coerceIn(0f, 15f)
    Log.d(tag, "setVolumeBoost: ${volumeBoostDb}dB")
    if (::mPlayer.isInitialized) {
      applyVolumeBoost(mPlayer.audioSessionId)
    }
  }

  fun onAudioSessionIdChanged(audioSessionId: Int) {
    Log.d(tag, "onAudioSessionIdChanged: $audioSessionId")
    applyVolumeBoost(audioSessionId)
  }

  private fun applyVolumeBoost(audioSessionId: Int) {
    if (audioSessionId == C.AUDIO_SESSION_ID_UNSET || audioSessionId <= 0) return

    // Avoid creating a LoudnessEnhancer until boost is actually enabled, or update existing one
    if (loudnessEnhancer == null && volumeBoostDb <= 0f) return

    try {
      if (loudnessEnhancer == null || loudnessEnhancerSessionId != audioSessionId) {
        releaseLoudnessEnhancer()
        loudnessEnhancer = LoudnessEnhancer(audioSessionId)
        loudnessEnhancerSessionId = audioSessionId
      }
      val gainMb = (volumeBoostDb * 100f).toInt()
      loudnessEnhancer?.setTargetGain(gainMb)
      loudnessEnhancer?.enabled = volumeBoostDb > 0f
      Log.d(tag, "applyVolumeBoost: sessionId=$audioSessionId gainMb=$gainMb enabled=${volumeBoostDb > 0f}")
    } catch (e: Exception) {
      Log.e(tag, "Failed to apply volume boost: ${e.message}", e)
      releaseLoudnessEnhancer()
    }
  }

  private fun releaseLoudnessEnhancer() {
    try {
      loudnessEnhancer?.release()
    } catch (e: Exception) {
      Log.e(tag, "Failed to release LoudnessEnhancer: ${e.message}", e)
    } finally {
      loudnessEnhancer = null
      loudnessEnhancerSessionId = C.AUDIO_SESSION_ID_UNSET
    }
  }

  fun closePlayback(calledOnError: Boolean? = false) {
    Log.d(tag, "closePlayback")
    castDecisionGeneration++
    val config = DeviceManager.serverConnectionConfig

    val isLocal = mediaProgressSyncer.currentIsLocal
    val currentSessionId = mediaProgressSyncer.currentSessionId
    if (mediaProgressSyncer.listeningTimerRunning) {
      Log.i(tag, "About to close playback so stopping media progress syncer first")

      mediaProgressSyncer.stop(
              calledOnError == false
      ) { // If closing on error then do not sync progress (causes exception)
        Log.d(tag, "Media Progress syncer stopped")
        // If not local session then close on server
        if (!isLocal && currentSessionId != "") {
          apiHandler.closePlaybackSession(currentSessionId, config) {
            Log.d(tag, "Closed playback session $currentSessionId")
          }
        }
      }
    } else {
      // If not local session then close on server
      if (!isLocal && currentSessionId != "") {
        apiHandler.closePlaybackSession(currentSessionId, config) {
          Log.d(tag, "Closed playback session $currentSessionId")
        }
      }
    }

    try {
      currentPlayer.stop()
      currentPlayer.clearMediaItems()
    } catch (e: Exception) {
      Log.e(tag, "Exception clearing exoplayer $e")
    }

    currentPlaybackSession = null
    mediaProgressSyncer.reset()
    clientEventEmitter?.onPlaybackClosed()

    PlayerListener.lastPauseTime = 0
    // An error while buffering leaves this set (the pause event is ignored), and the next session's
    // play event would then be ignored too, so its progress would not be saved
    PlayerListener.lazyIsPlaying = false
    isClosed = true
    DeviceManager.widgetUpdater?.onPlayerClosed()
    stopForeground(Service.STOP_FOREGROUND_REMOVE)
    stopSelf()
    PlayerNotificationListener.isForegroundService = false
    isStarted = false
  }

  fun sendClientMetadata(playerState: PlayerState) {
    val duration = currentPlaybackSession?.getTotalDuration() ?: 0.0
    clientEventEmitter?.onMetadata(PlaybackMetadata(duration, getCurrentTimeSeconds(), playerState))
  }

  fun getMediaPlayer(): String {
    return if (currentPlayer == castPlayer) PLAYER_CAST else PLAYER_EXO
  }

  @SuppressLint("HardwareIds")
  fun getDeviceInfo(): DeviceInfo {
    /* EXAMPLE
     manufacturer: Google
     model: Pixel 6
     brand: google
     sdkVersion: 32
     appVersion: 0.9.46-beta
    */
    val deviceId = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID)
    return DeviceInfo(
            deviceId,
            Build.MANUFACTURER,
            Build.MODEL,
            Build.VERSION.SDK_INT,
            BuildConfig.VERSION_NAME
    )
  }

  private val deviceSettings
    get() = DeviceManager.deviceData.deviceSettings ?: DeviceSettings.default()

  fun getPlayItemRequestPayload(forceTranscode: Boolean): PlayItemRequestPayload {
    return PlayItemRequestPayload(
            getMediaPlayer(),
            !forceTranscode,
            forceTranscode,
            getDeviceInfo()
    )
  }

  fun getContext(): Context {
    return ctx
  }

  fun alertSyncFailing() {
    clientEventEmitter?.onProgressSyncFailing()
  }

  fun alertSyncSuccess() {
    clientEventEmitter?.onProgressSyncSuccess()
  }

  // Called on every progress sync so android auto shows the current progress in continue
  fun onPlaybackProgressSynced(playbackSession: PlaybackSession) {
    if (!firstLoadDone) return // Android Auto not browsing
    mediaManager.updateServerUserMediaProgress(playbackSession)
    notifyChildrenChanged(CONTINUE_ROOT)
  }

  //
  // MEDIA BROWSER STUFF (ANDROID AUTO)
  //
  private val VALID_MEDIA_BROWSERS =
          mutableListOf(
                  "com.audiobookshelf.app",
                  "com.audiobookshelf.app.debug",
                  ANDROID_AUTO_PKG_NAME,
                  ANDROID_AUTO_SIMULATOR_PKG_NAME,
                  ANDROID_WEARABLE_PKG_NAME,
                  ANDROID_GSEARCH_PKG_NAME,
                  ANDROID_AUTOMOTIVE_PKG_NAME
          )

  private fun grantMediaSessionCoverUri(uri: Uri) {
    listOf(
      "com.android.systemui",
      ANDROID_AUTO_PKG_NAME,
      ANDROID_AUTO_SIMULATOR_PKG_NAME,
      ANDROID_AUTOMOTIVE_PKG_NAME
    ).forEach { packageName ->
      try {
        grantUriPermission(packageName, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
      } catch (error: Exception) {
        Log.d(tag, "Could not grant cover URI to $packageName: ${error.message}")
      }
    }
  }

  private val AUTO_MEDIA_ROOT = "/"
  private val LIBRARIES_ROOT = "__LIBRARIES__"
  private val RECENTLY_ROOT = "__RECENTLY__"
  private val DOWNLOADS_ROOT = "__DOWNLOADS__"
  private val CONTINUE_ROOT = "__CONTINUE__"
  private lateinit var browseTree: BrowseTree
  private val browseTreeInitListeners = mutableListOf<() -> Unit>()

  private fun waitForBrowseTree(cb: () -> Unit)
  {
    if (this::browseTree.isInitialized)
    {
      cb()
    }
    else
    {
      browseTreeInitListeners += cb
    }
  }

  private fun onBrowseTreeInitialized()
  {
    // Called after browseTree is assigned for the first time
    browseTreeInitListeners.forEach { it.invoke() }
    browseTreeInitListeners.clear()
  }

  // Call on the main thread after the active server connection is set, switched or cleared
  fun onServerConnectionChanged() {
    if (!isBrowseTreeInitialized() || !firstLoadDone || !mediaManager.hasServerConnectionChanged()) return
    AbsLogger.info(tag, "onServerConnectionChanged: Reloading Android Auto (${DeviceManager.serverConnectionConfigString})")
    mediaManager.checkResetServerItems()
    forceReloadingAndroidAuto = true
    notifyChildrenChanged(AUTO_MEDIA_ROOT)
  }

  // Only allowing android auto or similar to access media browser service
  //  normal loading of audiobooks is handled in webview (not natively)
  private fun isValid(packageName: String, uid: Int): Boolean {
    Log.d(tag, "onGetRoot: Checking package $packageName with uid $uid")
    if (!VALID_MEDIA_BROWSERS.contains(packageName)) {
      Log.d(tag, "onGetRoot: package $packageName not valid for the media browser service")
      return false
    }
    return true
  }

  override fun onGetRoot(
          clientPackageName: String,
          clientUid: Int,
          rootHints: Bundle?
  ): BrowserRoot? {
    // Verify that the specified package is allowed to access your content
    return if (!isValid(clientPackageName, clientUid)) {
      // No further calls will be made to other media browsing methods.
      null
    } else {
      AbsLogger.info(tag, "onGetRoot: clientPackageName: $clientPackageName, clientUid: $clientUid")
      isStarted = true

      // Reset cache if no longer connected to server or server changed
      if (mediaManager.checkResetServerItems()) {
        AbsLogger.info(tag, "onGetRoot: Reset Android Auto server items cache (${DeviceManager.serverConnectionConfigString})")
        forceReloadingAndroidAuto = true
      }

      isAndroidAuto = true

      // Service may have been recreated since last use (e.g. killed while paused), so load the
      // last item paused. Android Auto then shows it as now playing and can auto-resume it.
      if (clientPackageName == ANDROID_AUTO_PKG_NAME || clientPackageName == ANDROID_AUTOMOTIVE_PKG_NAME) {
        prepareLastPlaybackSession(false)
      }

      val extras = Bundle()
      extras.putBoolean(MediaConstants.BROWSER_SERVICE_EXTRAS_KEY_SEARCH_SUPPORTED, true)
      extras.putInt(
              MediaConstants.DESCRIPTION_EXTRAS_KEY_CONTENT_STYLE_BROWSABLE,
              MediaConstants.DESCRIPTION_EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
      )
      extras.putInt(
              MediaConstants.DESCRIPTION_EXTRAS_KEY_CONTENT_STYLE_PLAYABLE,
              MediaConstants.DESCRIPTION_EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
      )

      BrowserRoot(AUTO_MEDIA_ROOT, extras)
    }
  }

  override fun onLoadChildren(
          parentMediaId: String,
          result: Result<MutableList<MediaBrowserCompat.MediaItem>>
  ) {
    AbsLogger.info(tag, "onLoadChildren: parentMediaId: $parentMediaId (${DeviceManager.serverConnectionConfigString})")

    result.detach()

    // Prevent crashing if app is restarted while browsing
    if ((parentMediaId != DOWNLOADS_ROOT && parentMediaId != AUTO_MEDIA_ROOT) && !firstLoadDone) {
      result.sendResult(null)
      return
    }

    if (parentMediaId == DOWNLOADS_ROOT) { // Load downloads
      val localBooks = DeviceManager.dbManager.getLocalLibraryItems("book")
      val localPodcasts = DeviceManager.dbManager.getLocalLibraryItems("podcast")
      val localBrowseItems: MutableList<MediaBrowserCompat.MediaItem> = mutableListOf()

      localBooks.forEach { localLibraryItem ->
        if (localLibraryItem.media.getAudioTracks().isNotEmpty()) {
          val progress = DeviceManager.dbManager.getLocalMediaProgress(localLibraryItem.id)
          val description = localLibraryItem.getMediaDescription(progress, ctx)

          localBrowseItems +=
                  MediaBrowserCompat.MediaItem(
                          description,
                          MediaBrowserCompat.MediaItem.FLAG_PLAYABLE
                  )
        }
      }

      localPodcasts.forEach { localLibraryItem ->
        val mediaDescription = localLibraryItem.getMediaDescription(null, ctx)
        localBrowseItems +=
                MediaBrowserCompat.MediaItem(
                        mediaDescription,
                        MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                )
      }

      result.sendResult(localBrowseItems)
    } else if (parentMediaId == CONTINUE_ROOT) {
      val localBrowseItems: MutableList<MediaBrowserCompat.MediaItem> = mutableListOf()
      mediaManager.serverItemsInProgress.forEach { itemInProgress ->
        val progress: MediaProgressWrapper?
        val mediaDescription: MediaDescriptionCompat
        val subtitleSource: CharSequence?
        if (itemInProgress.episode != null) {
          if (itemInProgress.isLocal) {
            progress =
                    DeviceManager.dbManager.getLocalMediaProgress(
                            "${itemInProgress.libraryItemWrapper.id}-${itemInProgress.episode.id}"
                    )
          } else {
            progress =
                    mediaManager.serverUserMediaProgress.find {
                      it.libraryItemId == itemInProgress.libraryItemWrapper.id &&
                              it.episodeId == itemInProgress.episode.id
                    }

            // to show download icon
            val localLibraryItem =
                    DeviceManager.dbManager.getLocalLibraryItemByLId(
                            itemInProgress.libraryItemWrapper.id
                    )
            localLibraryItem?.let { lli ->
              val localEpisode =
                      (lli.media as Podcast).episodes?.find {
                        it.serverEpisodeId == itemInProgress.episode.id
                      }
              itemInProgress.episode.localEpisodeId = localEpisode?.id
            }
          }
          mediaDescription =
                  itemInProgress.episode.getMediaDescription(
                          itemInProgress.libraryItemWrapper,
                          progress,
                          ctx
                  )
          // Podcast title without the publish date
          subtitleSource = when (val libraryItemWrapper = itemInProgress.libraryItemWrapper) {
            is LibraryItem -> libraryItemWrapper.title
            is LocalLibraryItem -> libraryItemWrapper.title
            else -> null
          }
        } else {
          if (itemInProgress.isLocal) {
            progress =
                    DeviceManager.dbManager.getLocalMediaProgress(
                            itemInProgress.libraryItemWrapper.id
                    )
          } else {
            progress =
                    mediaManager.serverUserMediaProgress.find {
                      it.libraryItemId == itemInProgress.libraryItemWrapper.id
                    }

            val localLibraryItem =
                    DeviceManager.dbManager.getLocalLibraryItemByLId(
                            itemInProgress.libraryItemWrapper.id
                    )
            (itemInProgress.libraryItemWrapper as LibraryItem).localLibraryItemId =
                    localLibraryItem?.id // To show downloaded icon
          }
          mediaDescription = itemInProgress.libraryItemWrapper.getMediaDescription(progress, ctx)
          subtitleSource = mediaDescription.subtitle
        }
        localBrowseItems +=
                MediaBrowserCompat.MediaItem(
                        withProgressSubtitle(mediaDescription, progress, subtitleSource),
                        MediaBrowserCompat.MediaItem.FLAG_PLAYABLE
                )
      }
      result.sendResult(localBrowseItems)
    } else if (parentMediaId == AUTO_MEDIA_ROOT) {
      Log.d(tag, "Trying to initialize browseTree.")
      if (this::browseTree.isInitialized && mediaManager.hasServerConnectionChanged()) {
        AbsLogger.info(tag, "onLoadChildren: Server connection changed since browse tree was built (${DeviceManager.serverConnectionConfigString})")
        mediaManager.checkResetServerItems()
        forceReloadingAndroidAuto = true
      }
      if (!this::browseTree.isInitialized || forceReloadingAndroidAuto) {
        forceReloadingAndroidAuto = false
        AbsLogger.info(tag, "onLoadChildren: Loading Android Auto items")
        mediaManager.loadAndroidAutoItems {
          AbsLogger.info(tag, "onLoadChildren: Loaded Android Auto data, initializing browseTree")

          browseTree =
                  BrowseTree(
                          this,
                          mediaManager.serverItemsInProgress,
                          mediaManager.serverLibraries,
                          mediaManager.allLibraryPersonalizationsDone
                  )
          onBrowseTreeInitialized()
          val children =
                  browseTree[parentMediaId]?.map { item ->
                    Log.d(tag, "Found top menu item: ${item.description.title}")
                    MediaBrowserCompat.MediaItem(
                            item.description,
                            MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                    )
                  }

          result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
          firstLoadDone = true
          if (mediaManager.serverLibraries.isNotEmpty()) {
            AbsLogger.info(tag, "onLoadChildren: Android Auto fetching personalized data for all libraries")
            mediaManager.populatePersonalizedDataForAllLibraries {
              AbsLogger.info(tag, "onLoadChildren: Android Auto loaded personalized data for all libraries")
              notifyChildrenChanged("/")
            }

            AbsLogger.info(tag, "onLoadChildren: Android Auto fetching in progress items")
            mediaManager.initializeInProgressItems {
              AbsLogger.info(tag, "onLoadChildren: Android Auto loaded in progress items")
              notifyChildrenChanged("/")
            }
          }
        }
      } else {
        Log.d(tag, "Starting browseTree refresh")
        browseTree =
                BrowseTree(
                        this,
                        mediaManager.serverItemsInProgress,
                        mediaManager.serverLibraries,
                        mediaManager.allLibraryPersonalizationsDone
                )
        onBrowseTreeInitialized()
        val children =
                browseTree[parentMediaId]?.map { item ->
                  Log.d(tag, "Found top menu item: ${item.description.title}")
                  MediaBrowserCompat.MediaItem(
                          item.description,
                          MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                  )
                }

        AbsLogger.info(tag, "onLoadChildren: Android auto data loaded")
        result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
      }
    } else if (parentMediaId == LIBRARIES_ROOT || parentMediaId == RECENTLY_ROOT)
    {
      Log.d(tag, "First load done: $firstLoadDone")
      if (!firstLoadDone)
      {
        result.sendResult(null)
        return
      }

      if (!this::browseTree.isInitialized)
      {
        // ✅ good: detach and wait for init
        result.detach()
        waitForBrowseTree {
          val children = browseTree[parentMediaId]?.map { item ->
            Log.d(tag, "[MENU: $parentMediaId] Showing list item ${item.description.title}")
            MediaBrowserCompat.MediaItem(
              item.description,
              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
            )
          }
          result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
        }
        return
      }

      // Already initialized: just return
      val children = browseTree[parentMediaId]?.map { item ->
        Log.d(tag, "[MENU: $parentMediaId] Showing list item ${item.description.title}")
        MediaBrowserCompat.MediaItem(
          item.description,
          MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
        )
      }
      result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
    } else if (mediaManager.getIsLibrary(parentMediaId)) { // Load library items for library
      Log.d(tag, "Loading items for library $parentMediaId")
      val selectedLibrary = mediaManager.getLibrary(parentMediaId)
      if (selectedLibrary?.mediaType == "podcast") { // Podcasts are browseable
        mediaManager.loadLibraryPodcasts(parentMediaId) { libraryItems ->
          val children =
                  libraryItems?.map { libraryItem ->
                    val mediaDescription = libraryItem.getMediaDescription(null, ctx)
                    MediaBrowserCompat.MediaItem(
                            mediaDescription,
                            MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                    )
                  }
          result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
        }
      } else {
        val children =
                mutableListOf(
                        MediaBrowserCompat.MediaItem(
                                MediaDescriptionCompat.Builder()
                                        .setTitle("Authors")
                                        .setMediaId("__LIBRARY__${parentMediaId}__AUTHORS")
                                        .setIconUri(getUriToAbsIconDrawable(ctx, "authors"))
                                        .build(),
                                MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                        ),
                        MediaBrowserCompat.MediaItem(
                                MediaDescriptionCompat.Builder()
                                        .setTitle("Series")
                                        .setMediaId("__LIBRARY__${parentMediaId}__SERIES_LIST")
                                        .setIconUri(getUriToAbsIconDrawable(ctx, "columns"))
                                        .build(),
                                MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                        ),
                        MediaBrowserCompat.MediaItem(
                                MediaDescriptionCompat.Builder()
                                        .setTitle("Collections")
                                        .setMediaId("__LIBRARY__${parentMediaId}__COLLECTIONS")
                                        .setIconUri(
                                                getUriToDrawable(
                                                        ctx,
                                                        R.drawable.md_book_multiple_outline
                                                )
                                        )
                                        .build(),
                                MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                        )
                )
        if (mediaManager.getHasDiscovery(parentMediaId)) {
          children.add(
                  MediaBrowserCompat.MediaItem(
                          MediaDescriptionCompat.Builder()
                                  .setTitle("Discovery")
                                  .setMediaId("__LIBRARY__${parentMediaId}__DISCOVERY")
                                  .setIconUri(getUriToDrawable(ctx, R.drawable.md_telescope))
                                  .build(),
                          MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                  )
          )
        }
        result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
      }
    } else if (parentMediaId.startsWith(RECENTLY_ROOT)) {
      Log.d(tag, "Browsing recently $parentMediaId")
      val mediaIdParts = parentMediaId.split("__")
      if (!mediaManager.getIsLibrary(mediaIdParts[2])) {
        Log.d(tag, "${mediaIdParts[2]} is not library")
        result.sendResult(null)
        return
      }
      Log.d(tag, "Mediaparts: ${mediaIdParts.size} | $mediaIdParts")
      if (mediaIdParts.size == 3) {
        mediaManager.getLibraryRecentShelfs(mediaIdParts[2]) { availableShelfs ->
          Log.d(tag, "Found ${availableShelfs.size} shelfs")
          val children: MutableList<MediaBrowserCompat.MediaItem> = mutableListOf()
          for (shelf in availableShelfs) {
            if (shelf.type == "book") {
              children.add(
                      MediaBrowserCompat.MediaItem(
                              MediaDescriptionCompat.Builder()
                                      .setTitle("Books")
                                      .setMediaId("${parentMediaId}__BOOK")
                                      .setIconUri(
                                              getUriToDrawable(
                                                      ctx,
                                                      R.drawable.md_book_open_blank_variant_outline
                                              )
                                      )
                                      .build(),
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
              )
            } else if (shelf.type == "series") {
              children.add(
                      MediaBrowserCompat.MediaItem(
                              MediaDescriptionCompat.Builder()
                                      .setTitle("Series")
                                      .setMediaId("${parentMediaId}__SERIES")
                                      .setIconUri(getUriToAbsIconDrawable(ctx, "columns"))
                                      .build(),
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
              )
            } else if (shelf.type == "episode") {
              children.add(
                      MediaBrowserCompat.MediaItem(
                              MediaDescriptionCompat.Builder()
                                      .setTitle("Episodes")
                                      .setMediaId("${parentMediaId}__EPISODE")
                                      .setIconUri(getUriToAbsIconDrawable(ctx, "microphone_2"))
                                      .build(),
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
              )
            } else if (shelf.type == "podcast") {
              children.add(
                      MediaBrowserCompat.MediaItem(
                              MediaDescriptionCompat.Builder()
                                      .setTitle("Podcast")
                                      .setMediaId("${parentMediaId}__PODCAST")
                                      .setIconUri(getUriToAbsIconDrawable(ctx, "podcast"))
                                      .build(),
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
              )
            } else if (shelf.type == "authors") {
              children.add(
                      MediaBrowserCompat.MediaItem(
                              MediaDescriptionCompat.Builder()
                                      .setTitle("Authors")
                                      .setMediaId("${parentMediaId}__AUTHORS")
                                      .setIconUri(getUriToAbsIconDrawable(ctx, "authors"))
                                      .build(),
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
              )
            }
          }
          result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
        }
      } else if (mediaIdParts.size == 4) {
        mediaManager.getLibraryRecentShelfByType(mediaIdParts[2], mediaIdParts[3]) { shelf ->
          if (shelf === null) {
            result.sendResult(mutableListOf())
          } else {
            if (shelf.type == "book") {
              val children =
                      (shelf as LibraryShelfBookEntity).entities?.map { libraryItem ->
                        val progress =
                                mediaManager.serverUserMediaProgress.find {
                                  it.libraryItemId == libraryItem.id
                                }
                        val localLibraryItem =
                                DeviceManager.dbManager.getLocalLibraryItemByLId(libraryItem.id)
                        libraryItem.localLibraryItemId = localLibraryItem?.id
                        val description =
                                libraryItem.getMediaDescription(progress, ctx, null, false)
                        MediaBrowserCompat.MediaItem(
                                description,
                                MediaBrowserCompat.MediaItem.FLAG_PLAYABLE
                        )
                      }
              result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
            } else if (shelf.type == "episode") {
              val episodesWithRecentEpisode =
                      (shelf as LibraryShelfEpisodeEntity).entities?.filter { libraryItem ->
                        libraryItem.recentEpisode !== null
                      }
              val children =
                      episodesWithRecentEpisode?.map { libraryItem ->
                        val podcast = libraryItem.media as Podcast
                        val progress =
                                mediaManager.serverUserMediaProgress.find {
                                  it.libraryItemId == libraryItem.libraryId &&
                                          it.episodeId == libraryItem.recentEpisode?.id
                                }

                        // to show download icon
                        val localLibraryItem =
                                DeviceManager.dbManager.getLocalLibraryItemByLId(
                                        libraryItem.recentEpisode!!.id
                                )
                        localLibraryItem?.let { lli ->
                          val localEpisode =
                                  (lli.media as Podcast).episodes?.find {
                                    it.serverEpisodeId == libraryItem.recentEpisode.id
                                  }
                          libraryItem.recentEpisode.localEpisodeId = localEpisode?.id
                        }

                        val description =
                                libraryItem.recentEpisode.getMediaDescription(
                                        libraryItem,
                                        progress,
                                        ctx
                                )
                        MediaBrowserCompat.MediaItem(
                                description,
                                MediaBrowserCompat.MediaItem.FLAG_PLAYABLE
                        )
                      }
              result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
            } else if (shelf.type == "podcast") {
              val children =
                      (shelf as LibraryShelfPodcastEntity).entities?.map { libraryItem ->
                        val mediaDescription = libraryItem.getMediaDescription(null, ctx)
                        MediaBrowserCompat.MediaItem(
                                mediaDescription,
                                MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                        )
                      }
              result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
            } else if (shelf.type == "series") {
              val children =
                      (shelf as LibraryShelfSeriesEntity).entities?.map { librarySeriesItem ->
                        val description = librarySeriesItem.getMediaDescription(null, ctx)
                        MediaBrowserCompat.MediaItem(
                                description,
                                MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                        )
                      }
              result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
            } else if (shelf.type == "authors") {
              val children =
                      (shelf as LibraryShelfAuthorEntity).entities?.map { authorItem ->
                        val description = authorItem.getMediaDescription(null, ctx)
                        MediaBrowserCompat.MediaItem(
                                description,
                                MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                        )
                      }
              result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
            } else {
              result.sendResult(mutableListOf())
            }
          }
        }
      }
    } else if (parentMediaId.startsWith("__LIBRARY__")) {
      Log.d(tag, "Browsing library $parentMediaId")
      val mediaIdParts = parentMediaId.split("__")
      /*
       MediaIdParts for Library
       1: LIBRARY
       2: mediaId for library
       3: Browsing style (AUTHORS, AUTHOR, AUTHOR_SERIES, SERIES_LIST, SERIES, COLLECTION, COLLECTIONS, DISCOVERY)
       4:
         - Paging: SERIES_LIST, AUTHORS
         - SeriesId: SERIES
         - AuthorId: AUTHOR, AUTHOR_SERIES
         - CollectionId: COLLECTIONS
       5: SeriesId: AUTHOR_SERIES
      */
      if (!mediaManager.getIsLibrary(mediaIdParts[2])) {
        Log.d(tag, "${mediaIdParts[2]} is not library")
        result.sendResult(null)
        return
      }
      Log.d(tag, "$mediaIdParts")
      if (mediaIdParts[3] == "SERIES_LIST" && mediaIdParts.size == 5) {
        Log.d(tag, "Loading series from library ${mediaIdParts[2]} with paging ${mediaIdParts[4]}")
        mediaManager.loadLibrarySeriesWithAudio(mediaIdParts[2], mediaIdParts[4]) { seriesItems ->
          Log.d(tag, "Received ${seriesItems.size} series")

          val seriesLetters =
                  seriesItems
                          .groupingBy { iwb ->
                            iwb.title.substring(0, mediaIdParts[4].length + 1).uppercase()
                          }
                          .eachCount()
          if (seriesItems.size >
                          DeviceManager.deviceData.deviceSettings!!
                                  .androidAutoBrowseLimitForGrouping &&
                          seriesItems.size > 1 &&
                          seriesLetters.size > 1
          ) {
            val children =
                    seriesLetters.map { (seriesLetter, seriesCount) ->
                      MediaBrowserCompat.MediaItem(
                              MediaDescriptionCompat.Builder()
                                      .setTitle(seriesLetter)
                                      .setMediaId("${parentMediaId}${seriesLetter.last()}")
                                      .setSubtitle("$seriesCount series")
                                      .build(),
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
                    }
            result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
          } else {
            val children =
                    seriesItems.map { seriesItem ->
                      val description = seriesItem.getMediaDescription(null, ctx)
                      MediaBrowserCompat.MediaItem(
                              description,
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
                    }
            result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
          }
        }
      } else if (mediaIdParts[3] == "SERIES_LIST") {
        Log.d(tag, "Loading series from library ${mediaIdParts[2]}")
        mediaManager.loadLibrarySeriesWithAudio(mediaIdParts[2]) { seriesItems ->
          Log.d(tag, "Received ${seriesItems.size} series")
          if (seriesItems.size >
                          DeviceManager.deviceData.deviceSettings!!
                                  .androidAutoBrowseLimitForGrouping && seriesItems.size > 1
          ) {
            val seriesLetters =
                    seriesItems.groupingBy { iwb -> iwb.title.first().uppercaseChar() }.eachCount()
            val children =
                    seriesLetters.map { (seriesLetter, seriesCount) ->
                      MediaBrowserCompat.MediaItem(
                              MediaDescriptionCompat.Builder()
                                      .setTitle(seriesLetter.toString())
                                      .setSubtitle("$seriesCount series")
                                      .setMediaId("${parentMediaId}__${seriesLetter}")
                                      .build(),
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
                    }
            result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
          } else {
            val children =
                    seriesItems.map { seriesItem ->
                      val description = seriesItem.getMediaDescription(null, ctx)
                      MediaBrowserCompat.MediaItem(
                              description,
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
                    }
            result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
          }
        }
      } else if (mediaIdParts[3] == "SERIES") {
        Log.d(tag, "Loading items for serie ${mediaIdParts[4]} from library ${mediaIdParts[2]}")
        mediaManager.loadLibrarySeriesItemsWithAudio(mediaIdParts[2], mediaIdParts[4]) {
                libraryItems ->
          Log.d(tag, "Received ${libraryItems.size} library items")
          var items = libraryItems
          if (DeviceManager.deviceData.deviceSettings!!.androidAutoBrowseSeriesSequenceOrder ===
                          AndroidAutoBrowseSeriesSequenceOrderSetting.DESC
          ) {
            items = libraryItems.reversed()
          }
          val children =
                  items.map { libraryItem ->
                    val progress =
                            mediaManager.serverUserMediaProgress.find {
                              it.libraryItemId == libraryItem.id
                            }
                    val localLibraryItem =
                            DeviceManager.dbManager.getLocalLibraryItemByLId(libraryItem.id)
                    libraryItem.localLibraryItemId = localLibraryItem?.id
                    val description = libraryItem.getMediaDescription(progress, ctx, null, true)
                    MediaBrowserCompat.MediaItem(
                            description,
                            MediaBrowserCompat.MediaItem.FLAG_PLAYABLE
                    )
                  }
          result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
        }
      } else if (mediaIdParts[3] == "AUTHORS" && mediaIdParts.size == 5) {
        Log.d(tag, "Loading authors from library ${mediaIdParts[2]} with paging ${mediaIdParts[4]}")
        mediaManager.loadAuthorsWithBooks(mediaIdParts[2], mediaIdParts[4]) { authorItems ->
          Log.d(tag, "Received ${authorItems.size} authors")

          val authorLetters =
                  authorItems
                          .groupingBy { iwb ->
                            iwb.name.substring(0, mediaIdParts[4].length + 1).uppercase()
                          }
                          .eachCount()
          if (authorItems.size >
                          DeviceManager.deviceData.deviceSettings!!
                                  .androidAutoBrowseLimitForGrouping &&
                          authorItems.size > 1 &&
                          authorLetters.size > 1
          ) {
            val children =
                    authorLetters.map { (authorLetter, authorCount) ->
                      MediaBrowserCompat.MediaItem(
                              MediaDescriptionCompat.Builder()
                                      .setTitle(authorLetter)
                                      .setMediaId("${parentMediaId}${authorLetter.last()}")
                                      .setSubtitle("$authorCount authors")
                                      .build(),
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
                    }
            result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
          } else {
            val children =
                    authorItems.map { authorItem ->
                      val description = authorItem.getMediaDescription(null, ctx)
                      MediaBrowserCompat.MediaItem(
                              description,
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
                    }
            result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
          }
        }
      } else if (mediaIdParts[3] == "AUTHORS") {
        Log.d(tag, "Loading authors from library ${mediaIdParts[2]}")
        mediaManager.loadAuthorsWithBooks(mediaIdParts[2]) { authorItems ->
          Log.d(tag, "Received ${authorItems.size} authors")
          if (authorItems.size >
                          DeviceManager.deviceData.deviceSettings!!
                                  .androidAutoBrowseLimitForGrouping && authorItems.size > 1
          ) {
            val authorLetters =
                    authorItems.groupingBy { iwb -> iwb.name.first().uppercaseChar() }.eachCount()
            val children =
                    authorLetters.map { (authorLetter, authorCount) ->
                      MediaBrowserCompat.MediaItem(
                              MediaDescriptionCompat.Builder()
                                      .setTitle(authorLetter.toString())
                                      .setSubtitle("$authorCount authors")
                                      .setMediaId("${parentMediaId}__${authorLetter}")
                                      .build(),
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
                    }
            result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
          } else {
            val children =
                    authorItems.map { authorItem ->
                      val description = authorItem.getMediaDescription(null, ctx)
                      MediaBrowserCompat.MediaItem(
                              description,
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
                    }
            result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
          }
        }
      } else if (mediaIdParts[3] == "AUTHOR") {
        mediaManager.loadAuthorBooksWithAudio(mediaIdParts[2], mediaIdParts[4]) { libraryItems ->
          val children =
                  libraryItems.map { libraryItem ->
                    val progress =
                            mediaManager.serverUserMediaProgress.find {
                              it.libraryItemId == libraryItem.id
                            }
                    val localLibraryItem =
                            DeviceManager.dbManager.getLocalLibraryItemByLId(libraryItem.id)
                    libraryItem.localLibraryItemId = localLibraryItem?.id
                    if (libraryItem.collapsedSeries != null) {
                      val description =
                              libraryItem.getMediaDescription(progress, ctx, mediaIdParts[4])
                      MediaBrowserCompat.MediaItem(
                              description,
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
                    } else {
                      val description = libraryItem.getMediaDescription(progress, ctx)
                      MediaBrowserCompat.MediaItem(
                              description,
                              MediaBrowserCompat.MediaItem.FLAG_PLAYABLE
                      )
                    }
                  }
          result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
        }
      } else if (mediaIdParts[3] == "AUTHOR_SERIES") {
        mediaManager.loadAuthorSeriesBooksWithAudio(
                mediaIdParts[2],
                mediaIdParts[4],
                mediaIdParts[5]
        ) { libraryItems ->
          var items = libraryItems
          if (DeviceManager.deviceData.deviceSettings!!.androidAutoBrowseSeriesSequenceOrder ===
                          AndroidAutoBrowseSeriesSequenceOrderSetting.DESC
          ) {
            items = libraryItems.reversed()
          }
          val children =
                  items.map { libraryItem ->
                    val progress =
                            mediaManager.serverUserMediaProgress.find {
                              it.libraryItemId == libraryItem.id
                            }
                    val localLibraryItem =
                            DeviceManager.dbManager.getLocalLibraryItemByLId(libraryItem.id)
                    libraryItem.localLibraryItemId = localLibraryItem?.id
                    val description = libraryItem.getMediaDescription(progress, ctx, null, true)
                    if (libraryItem.collapsedSeries != null) {
                      MediaBrowserCompat.MediaItem(
                              description,
                              MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                      )
                    } else {
                      MediaBrowserCompat.MediaItem(
                              description,
                              MediaBrowserCompat.MediaItem.FLAG_PLAYABLE
                      )
                    }
                  }
          result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
        }
      } else if (mediaIdParts[3] == "COLLECTIONS") {
        Log.d(tag, "Loading collections from library ${mediaIdParts[2]}")
        mediaManager.loadLibraryCollectionsWithAudio(mediaIdParts[2]) { collectionItems ->
          Log.d(tag, "Received ${collectionItems.size} collections")
          val children =
                  collectionItems.map { collectionItem ->
                    val description = collectionItem.getMediaDescription(null, ctx)
                    MediaBrowserCompat.MediaItem(
                            description,
                            MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
                    )
                  }
          result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
        }
      } else if (mediaIdParts[3] == "COLLECTION") {
        Log.d(tag, "Loading collection ${mediaIdParts[4]} books from library ${mediaIdParts[2]}")
        mediaManager.loadLibraryCollectionBooksWithAudio(mediaIdParts[2], mediaIdParts[4]) {
                libraryItems ->
          Log.d(tag, "Received ${libraryItems.size} collections")
          val children =
                  libraryItems.map { libraryItem ->
                    val progress =
                            mediaManager.serverUserMediaProgress.find {
                              it.libraryItemId == libraryItem.id
                            }
                    val localLibraryItem =
                            DeviceManager.dbManager.getLocalLibraryItemByLId(libraryItem.id)
                    libraryItem.localLibraryItemId = localLibraryItem?.id
                    val description = libraryItem.getMediaDescription(progress, ctx)
                    MediaBrowserCompat.MediaItem(
                            description,
                            MediaBrowserCompat.MediaItem.FLAG_PLAYABLE
                    )
                  }
          result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
        }
      } else if (mediaIdParts[3] == "DISCOVERY") {
        Log.d(tag, "Loading discovery from library ${mediaIdParts[2]}")
        mediaManager.loadLibraryDiscoveryBooksWithAudio(mediaIdParts[2]) { libraryItems ->
          Log.d(tag, "Received ${libraryItems.size} libraryItems for discovery")
          val children =
                  libraryItems.map { libraryItem ->
                    val progress =
                            mediaManager.serverUserMediaProgress.find {
                              it.libraryItemId == libraryItem.id
                            }
                    val localLibraryItem =
                            DeviceManager.dbManager.getLocalLibraryItemByLId(libraryItem.id)
                    libraryItem.localLibraryItemId = localLibraryItem?.id
                    val description = libraryItem.getMediaDescription(progress, ctx)
                    MediaBrowserCompat.MediaItem(
                            description,
                            MediaBrowserCompat.MediaItem.FLAG_PLAYABLE
                    )
                  }
          result.sendResult(children as MutableList<MediaBrowserCompat.MediaItem>?)
        }
      } else {
        result.sendResult(null)
      }
    } else {
      Log.d(tag, "Loading podcast episodes for podcast $parentMediaId")
      mediaManager.loadPodcastEpisodeMediaBrowserItems(parentMediaId, ctx) { result.sendResult(it) }
    }
  }

  // Replaces subtitle with time left and source (e.g. "1h 5m left · Podcast title")
  private fun withProgressSubtitle(
    description: MediaDescriptionCompat,
    progress: MediaProgressWrapper?,
    source: CharSequence?
  ): MediaDescriptionCompat {
    if (progress == null || progress.isFinished) return description

    val duration = when (progress) {
      is MediaProgress -> progress.duration
      is LocalMediaProgress -> progress.duration
      else -> 0.0
    }
    if (duration <= 0) return description

    val minutesLeft = ((duration - progress.currentTime).coerceAtLeast(0.0) / 60).toInt()
    val hoursLeft = minutesLeft / 60
    val timeLeft = if (hoursLeft > 0) {
      "${hoursLeft}h ${minutesLeft % 60}m left"
    } else {
      "${minutesLeft}m left"
    }
    val subtitle = if (source.isNullOrEmpty()) timeLeft else "$timeLeft · $source"

    return MediaDescriptionCompat.Builder()
      .setMediaId(description.mediaId)
      .setTitle(description.title)
      .setSubtitle(subtitle)
      .setDescription(description.description)
      .setIconUri(description.iconUri)
      .setIconBitmap(description.iconBitmap)
      .setMediaUri(description.mediaUri)
      .setExtras(description.extras)
      .build()
  }

  override fun onSearch(
          query: String,
          extras: Bundle?,
          result: Result<MutableList<MediaBrowserCompat.MediaItem>>
  ) {
    result.detach()
    if (cachedSearch != query) {
      Log.d(tag, "Search bundle: $extras")
      var foundBooks: MutableList<MediaBrowserCompat.MediaItem> = mutableListOf()
      var foundPodcasts: MutableList<MediaBrowserCompat.MediaItem> = mutableListOf()
      var foundSeries: MutableList<MediaBrowserCompat.MediaItem> = mutableListOf()
      var foundAuthors: MutableList<MediaBrowserCompat.MediaItem> = mutableListOf()

      mediaManager.serverLibraries.forEach { serverLibrary ->
        runBlocking {
          // Skip searching library if it doesn't have any audio files
          if (serverLibrary.stats?.numAudioFiles == 0) return@runBlocking
          val searchResult = mediaManager.doSearch(serverLibrary.id, query)
          for (resultData in searchResult.entries.iterator()) {
            when (resultData.key) {
              "book" -> foundBooks.addAll(resultData.value)
              "series" -> foundSeries.addAll(resultData.value)
              "authors" -> foundAuthors.addAll(resultData.value)
              "podcast" -> foundPodcasts.addAll(resultData.value)
            }
          }
        }
      }
      foundBooks.addAll(foundSeries)
      foundBooks.addAll(foundAuthors)
      cachedSearchResults = foundBooks
    }
    result.sendResult(cachedSearchResults)
    cachedSearch = query
    Log.d(tag, "onSearch: Done")
  }

  //
  // SHAKE SENSOR
  //
  private fun initSensor() {
    // ShakeDetector initialization
    mSensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
    mAccelerometer = mSensorManager!!.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    mShakeDetector = ShakeDetector()
    mShakeDetector!!.setOnShakeListener(
            object : ShakeDetector.OnShakeListener {
              override fun onShake(count: Int) {
                Log.d(tag, "PHONE SHAKE! $count")
                sleepTimerManager.handleShake()
              }
            }
    )
  }

  // Shake sensor used for sleep timer
  fun registerSensor() {
    if (isShakeSensorRegistered) {
      Log.i(tag, "Shake sensor already registered")
      return
    }
    shakeSensorUnregisterTask?.cancel()

    Log.d(tag, "Registering shake SENSOR ${mAccelerometer?.isWakeUpSensor}")
    val success =
            mSensorManager!!.registerListener(
                    mShakeDetector,
                    mAccelerometer,
                    SensorManager.SENSOR_DELAY_UI
            )
    if (success) isShakeSensorRegistered = true
  }

  fun unregisterSensor() {
    if (!isShakeSensorRegistered) return

    // Unregister shake sensor after wake up expiration
    shakeSensorUnregisterTask?.cancel()
    shakeSensorUnregisterTask =
            Timer("ShakeUnregisterTimer", false).schedule(SLEEP_TIMER_WAKE_UP_EXPIRATION) {
              Handler(Looper.getMainLooper()).post {
                Log.d(tag, "wake time expired: Unregistering shake sensor")
                mSensorManager!!.unregisterListener(mShakeDetector)
                isShakeSensorRegistered = false
              }
            }
  }

  private val networkCallback =
          object : ConnectivityManager.NetworkCallback() {
            // Only these can carry a cast; all callbacks run on one connectivity thread
            private val castCapableNetworks = mutableSetOf<Network>()

            override fun onLost(network: Network) {
              if (castCapableNetworks.remove(network)) castRejoinHandler.post { castRejoin.onConnectionLost() }
            }

            // Network capabilities have changed for the network
            override fun onCapabilitiesChanged(
                    network: Network,
                    networkCapabilities: NetworkCapabilities
            ) {
              super.onCapabilitiesChanged(network, networkCapabilities)
              if (networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                              networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
              ) {
                castCapableNetworks.add(network)
              } else {
                castCapableNetworks.remove(network)
              }

              isUnmeteredNetwork =
                      networkCapabilities.hasCapability(
                              NetworkCapabilities.NET_CAPABILITY_NOT_METERED
                      )
              hasNetworkConnectivity =
                      networkCapabilities.hasCapability(
                              NetworkCapabilities.NET_CAPABILITY_VALIDATED
                      ) &&
                              networkCapabilities.hasCapability(
                                      NetworkCapabilities.NET_CAPABILITY_INTERNET
                              )
              Log.i(
                      tag,
                      "Network capabilities changed. hasNetworkConnectivity=$hasNetworkConnectivity | isUnmeteredNetwork=$isUnmeteredNetwork"
              )
              clientEventEmitter?.onNetworkMeteredChanged(isUnmeteredNetwork)
              if (hasNetworkConnectivity) {
                castRejoinHandler.post { onCastRejoinNetworkBack() }
                // Force android auto loading if libraries are empty.
                // Lack of network connectivity is most likely reason for libraries being empty
                if (isBrowseTreeInitialized() &&
                                firstLoadDone &&
                                mediaManager.serverLibraries.isEmpty()
                ) {
                  forceReloadingAndroidAuto = true
                  notifyChildrenChanged("/")
                }
              }
            }
          }

  inner class JumpBackwardCustomActionProvider : CustomActionProvider {
    override fun onCustomAction(player: Player, action: String, extras: Bundle?) {
      /*
      This does not appear to ever get called. Instead, MediaSessionCallback.onCustomAction() is
      responsible to reacting to a custom action.
       */
    }

    override fun getCustomAction(player: Player): PlaybackStateCompat.CustomAction? {
      return PlaybackStateCompat.CustomAction.Builder(
                      CUSTOM_ACTION_JUMP_BACKWARD,
                      getContext().getString(R.string.action_jump_backward),
                      R.drawable.exo_icon_rewind
              )
              .build()
    }
  }

  inner class JumpForwardCustomActionProvider : CustomActionProvider {
    override fun onCustomAction(player: Player, action: String, extras: Bundle?) {
      /*
      This does not appear to ever get called. Instead, MediaSessionCallback.onCustomAction() is
      responsible to reacting to a custom action.
       */
    }

    override fun getCustomAction(player: Player): PlaybackStateCompat.CustomAction? {
      return PlaybackStateCompat.CustomAction.Builder(
                      CUSTOM_ACTION_JUMP_FORWARD,
                      getContext().getString(R.string.action_jump_forward),
                      R.drawable.exo_icon_fastforward
              )
              .build()
    }
  }

  inner class SkipForwardCustomActionProvider : CustomActionProvider {
    override fun onCustomAction(player: Player, action: String, extras: Bundle?) {
      /*
      This does not appear to ever get called. Instead, MediaSessionCallback.onCustomAction() is
      responsible to reacting to a custom action.
       */
    }

    override fun getCustomAction(player: Player): PlaybackStateCompat.CustomAction? {
      return PlaybackStateCompat.CustomAction.Builder(
                      CUSTOM_ACTION_SKIP_FORWARD,
                      getContext().getString(R.string.action_skip_forward),
                      R.drawable.skip_next_24
              )
              .build()
    }
  }

  inner class SkipBackwardCustomActionProvider : CustomActionProvider {
    override fun onCustomAction(player: Player, action: String, extras: Bundle?) {
      /*
      This does not appear to ever get called. Instead, MediaSessionCallback.onCustomAction() is
      responsible to reacting to a custom action.
       */
    }

    override fun getCustomAction(player: Player): PlaybackStateCompat.CustomAction? {
      return PlaybackStateCompat.CustomAction.Builder(
                      CUSTOM_ACTION_SKIP_BACKWARD,
                      getContext().getString(R.string.action_skip_backward),
                      R.drawable.skip_previous_24
              )
              .build()
    }
  }

  inner class ChangePlaybackSpeedCustomActionProvider : CustomActionProvider {
    override fun onCustomAction(player: Player, action: String, extras: Bundle?) {
      /*
      This does not appear to ever get called. Instead, MediaSessionCallback.onCustomAction() is
      responsible to reacting to a custom action.
       */
    }

    override fun getCustomAction(player: Player): PlaybackStateCompat.CustomAction? {
      val playbackRate = mediaManager.getSavedPlaybackRate()

      // Rounding values in the event a non preset value (.5, 1, 1.2, 1.5, 2, 3) is selected in the
      // phone app
      val drawable: Int =
              when (playbackRate) {
                in 0.5f..0.7f -> R.drawable.ic_play_speed_0_5x
                in 0.8f..1.0f -> R.drawable.ic_play_speed_1_0x
                in 1.1f..1.3f -> R.drawable.ic_play_speed_1_2x
                in 1.4f..1.7f -> R.drawable.ic_play_speed_1_5x
                in 1.8f..2.4f -> R.drawable.ic_play_speed_2_0x
                in 2.5f..3.0f -> R.drawable.ic_play_speed_3_0x
                // anything set above 3 will be show the 3x to save from creating 100 icons
                else -> R.drawable.ic_play_speed_3_0x
              }
      val customActionExtras = Bundle()
      customActionExtras.putFloat("speed", playbackRate)
      return PlaybackStateCompat.CustomAction.Builder(
                      CUSTOM_ACTION_CHANGE_SPEED,
                      getContext().getString(R.string.action_change_speed),
                      drawable
              )
              .setExtras(customActionExtras)
              .build()
    }
  }
}
