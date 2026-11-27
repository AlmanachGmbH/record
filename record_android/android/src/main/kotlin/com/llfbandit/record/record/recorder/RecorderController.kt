package com.llfbandit.record.record.recorder

import android.media.AudioDeviceInfo
import com.llfbandit.record.record.audio_manager.AudioEnvironment
import com.llfbandit.record.record.audio_manager.AudioInterruptionPolicy
import com.llfbandit.record.record.audio_manager.EnvironmentEvent
import com.llfbandit.record.record.audio_manager.PolicyAction
import com.llfbandit.record.record.model.AudioRouteChange
import com.llfbandit.record.record.model.RecordConfig
import com.llfbandit.record.record.model.atTakeBoundary
import com.llfbandit.record.record.model.TakeFault
import com.llfbandit.record.record.model.RecordState
import com.llfbandit.record.record.model.RecordStop
import com.llfbandit.record.record.model.StopReason
import com.llfbandit.record.record.recorder.engine.Bound
import com.llfbandit.record.record.recorder.engine.CaptureEngine
import com.llfbandit.record.record.recorder.engine.DEFAULT_AMPLITUDE_DB
import com.llfbandit.record.record.util.DeviceMapping

/** User-visible output from the recording. */
interface RecorderSink {
  /** Pause and record. A take ends with [onStopped]. */
  fun onState(state: RecordState)
  fun onStopped(stop: RecordStop)
  /** A failure the take survived, or one [onStopped] already reported. */
  fun onError(error: Throwable)
  fun onConfigChanged(config: RecordConfig)
}

class Amplitude(val current: Double, val max: Double)

/** Glue between [CaptureEngine] and [AudioEnvironment]; every entry point runs on the control thread. */
class RecorderController(
  private val environment: AudioEnvironment,
  private val engineFactory: (RecordConfig) -> CaptureEngine,
  private val sink: RecorderSink,
) {
  private class Session(var config: RecordConfig, var acquired: CaptureEngine? = null) {
    val engine get() = checkNotNull(acquired)
    val managedPath = config.path.takeIf { config.managedFile }
    var pending: ((Throwable?) -> Unit)? = null
    var terminal: TakeFault? = null
    var busy = false
    var settled = false
    var keepPath = false
    var releaseEnvironment = true
    // Resume pins this device again after a loss, once it returns.
    val requestedDevice = config.device
    var state = RecordState.STOP  // STOP until the engine has started
    var maxAmplitude = DEFAULT_AMPLITUDE_DB
  }

  private var session: Session? = null

  val isRecording: Boolean get() = session?.state?.let { it != RecordState.STOP } == true
  val isPaused: Boolean get() = session?.state == RecordState.PAUSE

  fun start(config: RecordConfig, done: (error: Throwable?) -> Unit) {
    session?.takeIf { it.managedPath != null }?.let { prior ->
      prior.terminal?.result?.let { throw it }
      throw IllegalStateException("Managed recorder identity already owns a take.")
    }
    check(!config.managedFile || session == null) { "Managed capture requires an idle recorder." }
    // A live session is finalized first: start() doubles as "next take".
    end(delete = false)

    if (config.managedFile) {
      val s = Session(config)
      session = s
      s.pending = done
      s.busy = true
      var ready = false
      try {
        s.acquired = atTakeBoundary(true, "factory", true) { engineFactory(config) }
        if (s.terminal == null) environment.prepare(config) {
          if (s.pending != null && s.terminal == null) {
            ready = true
            if (!s.busy) startManaged(s)
          }
        }
      } catch (error: Throwable) {
        s.busy = false
        endManaged(s, cause = error, phase = "prepare", exclusive = true)
        return
      }
      s.busy = false
      if (s.terminal != null) endManaged(s) else if (ready) startManaged(s)
      return
    }

    val s = Session(config, engineFactory(config))
    session = s
    environment.prepare(config) {
      // Stopped or disposed while SCO was connecting.
      if (session !== s) {
        done(null)
        return@prepare
      }

      try {
        val effective = s.engine.start()
        // A missing device fell back to the default one.
        if (effective.isModified(s.config) || s.config.deviceMissing) sink.onConfigChanged(effective)
        s.config = effective
        environment.activate(effective)
        moveTo(s, RecordState.RECORD)
      } catch (e: Exception) {
        end(delete = false)
        done(e)
        return@prepare
      }
      done(null)
    }
  }

  private fun startManaged(s: Session) {
    if (s.busy || s.pending == null || s.terminal != null) return
    s.busy = true
    try {
      val effective = s.engine.start()
      if (s.terminal == null) environment.activate(effective)
      if (s.terminal == null) moveTo(s, RecordState.RECORD)
    } catch (error: Throwable) {
      s.busy = false
      endManaged(s, cause = error, phase = "start", exclusive = true)
      return
    }
    s.busy = false
    if (s.terminal != null) endManaged(s)
    else {
      val done = s.pending
      s.pending = null
      done?.invoke(null)
    }
  }

  fun pause() {
    val s = session ?: return
    when (s.state) {
      RecordState.STOP -> return
      RecordState.RECORD -> if (!pauseEngine(s)) return
      // Interruption-paused: still hand the session back so a focus regain cannot auto-resume.
      RecordState.PAUSE -> {}
    }
    try {
      if (s.managedPath == null || s.releaseEnvironment) {
        s.releaseEnvironment = false
        environment.release(s.config)
      }
    } catch (error: Throwable) {
      if (s.managedPath == null) throw error
      throw endManaged(s, cause = error, phase = "environment.release", exclusive = true)
    }
    moveTo(s, RecordState.PAUSE)
  }

  /** @return [NoInputDeviceException] when the lost device has no replacement. */
  fun resume(): Throwable? {
    val s = session ?: return null
    if (s.state != RecordState.PAUSE) return null

    val bound = try {
      s.releaseEnvironment = true
      environment.activate(s.config)
      // After a route loss, capture goes back on the selected device if it returned, or on whatever is there now.
      val device = s.requestedDevice?.let { environment.findDevice(it) }
      s.engine.resume(device)
    } catch (e: Throwable) {
      if (s.managedPath != null) return endManaged(s, cause = e, phase = "resume", exclusive = true)
      if (e !is Exception) throw e
      environment.release(s.config)
      return e
    }
    when (bound) {
      Bound.NoInput -> {
        try {
          s.releaseEnvironment = false
          environment.release(s.config)
        } catch (error: Throwable) {
          if (s.managedPath == null) throw error
          return endManaged(s, cause = error, phase = "environment.release", exclusive = true)
        }
        return NoInputDeviceException()
      }
      is Bound.Failed -> {
        fail(s, bound.cause)
        return s.terminal?.result ?: bound.cause
      }
      is Bound.On -> reportDevice(s, bound.device)
      Bound.Resumed -> {}
    }
    moveTo(s, RecordState.RECORD)
    return null
  }

  fun stop(): String? = end(delete = false)

  /** Discards the take and let go of Bluetooth SCO too: nothing is kept for a next take. */
  fun cancel(): String? = endThenDispose(delete = true)

  fun dispose() {
    endThenDispose(delete = false)
  }

  internal fun disposalError(cleanup: TakeFault): Throwable? {
    val prior = session?.terminal
    if (prior == null) return cleanup.result
    prior.add("wrapper.dispose", true, cleanup)
    return prior
  }

  /** Current and peak input level; the floor while nothing is being captured. */
  fun amplitude(): Amplitude {
    val s = session?.takeIf { it.state != RecordState.STOP }
      ?: return Amplitude(DEFAULT_AMPLITUDE_DB, DEFAULT_AMPLITUDE_DB)

    val current = s.engine.amplitude
    s.maxAmplitude = maxOf(s.maxAmplitude, current)
    return Amplitude(current, s.maxAmplitude)
  }

  fun onCaptureFailure(source: CaptureEngine, cause: Throwable) {
    val s = session ?: return
    // Ignore anything from an engine that is no longer the current one.
    if (source !== s.acquired || s.terminal != null) return

    fail(s, cause)
    if (s.managedPath == null) sink.onError(cause)
  }

  /** Applies config.audioRouteChange once the engine loses its input device. */
  fun onRouteLost(source: CaptureEngine) {
    val s = session ?: return
    if (source !== s.acquired || s.terminal != null) return

    when (s.config.audioRouteChange) {
      // Following must not restart a paused capture: the next resume moves it instead.
      AudioRouteChange.FOLLOW -> if (s.state == RecordState.RECORD) {
        when (val bound = s.engine.captureOn(null)) {
          is Bound.On -> reportDevice(s, bound.device)
          Bound.NoInput -> pause()
          is Bound.Failed -> {
            fail(s, bound.cause)
            sink.onError(bound.cause)
          }
        }
      }

      // Pause like a user pause, so a focus regain cannot resume capture on another device.
      AudioRouteChange.PAUSE -> try {
        pause()
      } catch (fault: TakeFault) {
        if (s.terminal !== fault) throw fault
      }

      AudioRouteChange.STOP -> end(delete = false, StopReason.ROUTE_CHANGE)
    }
  }

  fun onEnvironmentEvent(event: EnvironmentEvent) {
    val s = session ?: return
    for (action in AudioInterruptionPolicy.react(s.config, event)) {
      when (action) {
        PolicyAction.Pause ->
          if (s.state == RecordState.RECORD && pauseEngine(s)) moveTo(s, RecordState.PAUSE)
        // Nobody awaits this resume: on failure the take stays paused, or ends through onStopped.
        PolicyAction.Resume -> resume()?.let(sink::onError)
      }
    }
  }

  /** Tells Dart which device capture is on after a reroute; null is the default one. */
  private fun reportDevice(s: Session, device: AudioDeviceInfo?) {
    // A re-plug keeps the Dart id, so Dart hears nothing; the config still takes the new device.
    val changed = device?.let(DeviceMapping::deviceId) != s.config.device?.let(DeviceMapping::deviceId)
    s.config = s.config.copy(device = device)
    if (changed) sink.onConfigChanged(s.config)
  }

  /** @return false when the engine did not pause; a failed pause ends the take. */
  private fun pauseEngine(s: Session): Boolean = try {
    s.engine.pause()
  } catch (e: Throwable) {
    if (s.managedPath == null && e !is Exception) throw e
    fail(s, e)
    if (s.managedPath != null) throw checkNotNull(s.terminal)
    sink.onError(e)
    false
  }

  private fun fail(s: Session, cause: Throwable) {
    if (s.managedPath != null) {
      endManaged(s, cause = cause, exclusive = true)
      return
    }
    session = null
    endSession(s, reason = StopReason.ERROR, reported = cause)
  }

  private fun endThenDispose(delete: Boolean): String? {
    session?.takeIf { it.managedPath != null }?.let { s ->
      val outcome = endManaged(s, discard = true)
      if (outcome.result?.primary?.exclusive == true) throw outcome
      return null
    }
    try {
      return end(delete)
    } finally {
      // Bluetooth must be torn down even if the engine or session failed to stop.
      environment.dispose()
    }
  }

  private fun end(delete: Boolean, reason: StopReason = StopReason.STOP): String? {
    val s = session ?: return null
    if (s.managedPath != null) {
      endManaged(s).result?.let { throw it }
      return s.managedPath.takeIf { s.keepPath }
    }
    // Dropped now, so a next take cannot collide with this one.
    session = null
    // Nothing was written if the engine never started (still connecting SCO).
    val recorded = s.state != RecordState.STOP
    endSession(s, delete, reason)
    return if (recorded) s.config.path else null
  }

  private fun endManaged(
    s: Session, discard: Boolean = false, cause: Throwable? = null,
    phase: String = "capture", exclusive: Boolean = false,
  ): TakeFault {
    val outcome = s.terminal ?: TakeFault(s.managedPath).also {
      s.terminal = it
      s.keepPath = s.state != RecordState.STOP
    }
    if (discard) s.keepPath = false
    if (s.settled) return outcome
    if (cause != null) outcome.attempt(phase, exclusive) { throw cause }
    if (s.busy) {
      if (cause != null) return outcome
      // A reentrant terminal command revokes authority now. The acquiring/ending frame owns cleanup.
      throw IllegalStateException("Managed operation is settling.")
    }
    s.busy = true
    val recorded = s.state != RecordState.STOP
    s.state = RecordState.STOP
    val pending = s.pending
    s.pending = null
    if (pending != null && outcome.result == null) {
      outcome.attempt("start.revoked", false) { throw IllegalStateException("Start revoked.") }
    }
    outcome.attempt("engine.stop") { s.acquired?.stop(false)?.let { throw it } }
    s.acquired = null
    if (s.releaseEnvironment) {
      s.releaseEnvironment = false
      outcome.attempt("environment.release") { environment.release(s.config) }
    }
    outcome.attempt("environment.dispose") { environment.dispose() }
    s.settled = true
    s.busy = false
    outcome.result?.let { fault -> outcome.attempt("error.notify") { sink.onError(fault) } }
    if (recorded) {
      val reason = if (outcome.result == null) StopReason.STOP else StopReason.ERROR
      outcome.attempt("stop.notify") {
        sink.onStopped(RecordStop(reason, s.managedPath.takeIf { s.keepPath && outcome.result == null }, outcome.result?.message))
      }
    }
    pending?.invoke(outcome.result)
    return outcome
  }

  private fun endSession(
    s: Session,
    delete: Boolean = false,
    reason: StopReason = StopReason.STOP,
    reported: Throwable? = null,
  ) {
    val error = s.engine.stop(delete)
    try {
      environment.release(s.config)
    } catch (e: Throwable) {
      sink.onError(e)
    }
    if (s.state != RecordState.STOP) {
      s.state = RecordState.STOP
      val path = if (delete) null else s.config.path
      // A failure the stop ran into still reaches Dart, which onError alone would not.
      val failure = reported ?: error
      sink.onStopped(RecordStop(reason, path, failure?.let { it.message ?: it.toString() }))
    }
    error?.let(sink::onError)
  }

  private fun moveTo(s: Session, state: RecordState) {
    if (s.state == state) return
    s.state = state
    try {
      sink.onState(state)
    } catch (error: Throwable) {
      if (s.managedPath == null || s.busy) throw error
      throw endManaged(s, cause = error, phase = "state.notify", exclusive = true)
    }
  }
}
