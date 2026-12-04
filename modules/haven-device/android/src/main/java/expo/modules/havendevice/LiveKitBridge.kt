package expo.modules.havendevice

import android.content.Context
import android.os.PowerManager
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition

/**
 * P2 LiveKit room provider (docs/PINARDIN_GRADE_PLAN.md §5: "P2: LiveKit module").
 *
 * Division of labour, deliberately thin:
 * - the WebRTC media travels on the JS SDK (`@livekit/react-native` + livekit-client), which is
 *   what `src/app/(child)/live.tsx` and `src/app/(parent)/live-watch.tsx` render;
 * - this module is the *native session owner* — the part that must keep working when the JS
 *   context is backgrounded or reloaded:
 *     `connect(room, token)`  opens a session: validates the Firestore handoff, holds a partial
 *                             wake lock (a live view or a publish must not be put to sleep
 *                             mid-session), and announces `onLiveState`;
 *     `setConnected(Boolean)` mirrors the Room's own connected/disconnected events back, so
 *                             `isConnected()` stays true only while a session really exists;
 *     `disconnect()`          closes the session and drops the wake lock;
 *     `isConnected()`         the answer for the UI and for later native callers.
 *
 * Tokens are never logged and never cached here: the JS Room owns the socket, and only the dirty
 * handoff passes through on `connect`.
 *
 * TODO(runtime, device): hand `room`/`token` to the native LiveKit Android SDK
 * (`io.livekit:livekit-android-sdk`) inside a `microphone`/`mediaProjection` foreground service, so
 * screen + mic publishing survives backgrounding and the connection can recover on a network
 * change. Needs our LiveKit server URL, an on-device build (this VPS has no emulator) and the
 * Android 14+ FGS types already declared in the manifest.
 */
class LiveKitBridge : Module() {
  private val context get() = requireNotNull(appContext.reactContext)

  /** Held for at most [SESSION_MAX_MS] unattended: a stuck session must not drain the battery. */
  private var wakeLock: PowerManager.WakeLock? = null

  @Volatile private var room: String? = null
  @Volatile private var state: String = STATE_DISCONNECTED

  /** True from `connect` until the session reports disconnected (or the module is destroyed). */
  private fun active() = state == STATE_CONNECTING || state == STATE_CONNECTED

  private fun publish(next: String) {
    state = next
    sendEvent("onLiveState", mapOf("state" to next, "room" to (room ?: "")))
  }

  private fun holdAwake() {
    if (wakeLock?.isHeld == true) return
    val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "haven:livekit").apply {
      setReferenceCounted(false)
      acquire(SESSION_MAX_MS)
    }
  }

  private fun releaseAwake() {
    val held = wakeLock
    wakeLock = null
    if (held?.isHeld == true) held.release()
  }

  override fun definition() = ModuleDefinition {
    Name("LiveKitBridge")
    Events("onLiveState")

    /** Open a session. The RTC socket itself is opened by the JS Room with the same URL/token. */
    AsyncFunction("connect") { roomUrl: String, token: String ->
      require(roomUrl.startsWith("wss://") || roomUrl.startsWith("https://")) {
        "LiveKit room URL must be a wss:// (or https://) address."
      }
      require(token.isNotBlank()) { "LiveKit access token is empty." }
      room = roomUrl
      holdAwake()
      publish(STATE_CONNECTING)
      Unit
    }

    /** Mirror of `RoomEvent.Connected` / `Connected` + `Disconnected` from the JS side. */
    AsyncFunction("setConnected") { connected: Boolean ->
      if (connected) {
        publish(STATE_CONNECTED)
      } else {
        releaseAwake()
        room = null
        publish(STATE_DISCONNECTED)
      }
      Unit
    }

    AsyncFunction("disconnect") {
      releaseAwake()
      room = null
      publish(STATE_DISCONNECTED)
      Unit
    }

    AsyncFunction("isConnected") { active() }

    OnDestroy {
      releaseAwake()
      room = null
      state = STATE_DISCONNECTED
    }
  }

  companion object {
    const val STATE_CONNECTING = "connecting"
    const val STATE_CONNECTED = "connected"
    const val STATE_DISCONNECTED = "disconnected"

    /** Safety cap for the wake lock: 4 hours, far beyond any real session. */
    private const val SESSION_MAX_MS = 4L * 60 * 60 * 1000
  }
}