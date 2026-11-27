package com.llfbandit.record

import android.content.Context
import android.util.Log
import com.llfbandit.record.record.audio_manager.AndroidAudioEnvironment
import com.llfbandit.record.record.audio_manager.AudioEnvironment
import com.llfbandit.record.record.model.RecordConfig
import com.llfbandit.record.record.model.TakeFault
import com.llfbandit.record.record.model.RecordState
import com.llfbandit.record.record.model.RecordStop
import com.llfbandit.record.record.recorder.NoInputDeviceException
import com.llfbandit.record.record.recorder.RecorderController
import com.llfbandit.record.record.recorder.RecorderSink
import com.llfbandit.record.record.recorder.engine.CaptureEngine
import com.llfbandit.record.record.recorder.engine.CaptureEvent
import com.llfbandit.record.record.recorder.engine.DeviceRemovals
import com.llfbandit.record.record.recorder.engine.MediaCaptureEngine
import com.llfbandit.record.record.recorder.engine.PcmCaptureEngine
import com.llfbandit.record.record.stream.RecorderRecordStreamHandler
import com.llfbandit.record.record.stream.RecorderStateStreamHandler
import com.llfbandit.record.record.util.InputDevices
import com.llfbandit.record.record.util.MainThread
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodChannel

/** Method-channel adapter for one recorder; delegates the work to [RecorderController]. */
class RecorderWrapper(
  context: Context,
  private val recorderId: String,
  messenger: BinaryMessenger,
) {
  companion object {
    private val TAG = RecorderWrapper::class.java.simpleName
    const val EVENTS_STATE_CHANNEL = "com.llfbandit.record/events/"
    const val EVENTS_RECORD_CHANNEL = "com.llfbandit.record/eventsRecord/"
    const val CONFIG_CHANGED_CHANNEL = "com.llfbandit.record/configChanged/"
  }

  internal var closing = false
    private set

  private val stateStreamHandler = RecorderStateStreamHandler()
  private val recordStreamHandler = RecorderRecordStreamHandler()
  private var eventChannel: EventChannel? =
    EventChannel(messenger, EVENTS_STATE_CHANNEL + recorderId)
  private var eventRecordChannel: EventChannel? =
    EventChannel(messenger, EVENTS_RECORD_CHANNEL + recorderId)
  private val configChangedChannel =
    MethodChannel(messenger, CONFIG_CHANGED_CHANNEL + recorderId)

  private val dispatcher = RecorderDispatcher()
  private val handler = dispatcher.handler
  private val environment: AudioEnvironment
  private val controller: RecorderController

  init {
    var stateRegistration = false
    var recordRegistration = false
    try {
      environment = AndroidAudioEnvironment(context, handler)
      controller = createController(context)
      environment.onEvent = controller::onEnvironmentEvent
      stateRegistration = true
      eventChannel?.setStreamHandler(stateStreamHandler)
      recordRegistration = true
      eventRecordChannel?.setStreamHandler(recordStreamHandler)
    } catch (error: Throwable) {
      val faults = TakeFault()
      if (stateRegistration) faults.attempt("state-channel.detach") { eventChannel?.setStreamHandler(null) }
      if (recordRegistration) faults.attempt("record-channel.detach") { eventRecordChannel?.setStreamHandler(null) }
      faults.attempt("dispatcher.quit") { dispatcher.quit() }
      for (failure in faults.failures) if (failure.error !== error) error.addSuppressed(failure.error)
      throw error
    }
  }

  private fun createController(context: Context): RecorderController = RecorderController(
    environment = environment,
    engineFactory = { config ->
      lateinit var pcm: PcmCaptureEngine
      val removals = DeviceRemovals { removed ->
        if (config.managedFile) InputDevices.watchRemovals(context, handler, removed, pcm::onRemovalFailure)
        else InputDevices.watchRemovals(context, handler, removed)
      }
      val hasInputDevices = { InputDevices.hasAny(context) }
      if (config.useLegacy) MediaCaptureEngine(context, config, ::onCaptureEvent, removals, handler, hasInputDevices)
      else PcmCaptureEngine(config, ::onCaptureEvent, removals, handler, hasInputDevices).also { pcm = it }
    },
    sink = object : RecorderSink {
      override fun onState(state: RecordState) = stateStreamHandler.sendStateEvent(state)
      override fun onStopped(stop: RecordStop) {
        stateStreamHandler.sendStopEvent(stop)
        // The take may end on its own (a failure, a route change): stream readers must not hang.
        recordStreamHandler.sendEndOfStream()
      }
      override fun onError(error: Throwable) {
        if (error is TakeFault && error.path != null) fail(error, stateStreamHandler::sendManagedError)
        Log.e(TAG, error.message ?: error.toString(), error)
      }
      override fun onConfigChanged(config: RecordConfig) = notifyConfigChanged(config)
    },
  )

  private fun onCaptureEvent(source: CaptureEngine, event: CaptureEvent) {
    when (event) {
      is CaptureEvent.Chunk -> recordStreamHandler.sendRecordChunkEvent(event.bytes)
      is CaptureEvent.Failed -> controller.onCaptureFailure(source, event.cause)
      is CaptureEvent.RouteLost -> controller.onRouteLost(source)
    }
  }

  fun startRecordingToFile(config: RecordConfig, result: MethodChannel.Result) =
    startRecording(config, result)

  fun startRecordingToStream(config: RecordConfig, result: MethodChannel.Result) {
    if (config.useLegacy) {
      result.error("record", "Cannot stream audio while using the legacy recorder", null)
      return
    }
    startRecording(config, result)
  }

  // Answered once capture runs or fails.
  private fun startRecording(config: RecordConfig, result: MethodChannel.Result) {
    submit(result) {
      controller.start(config) { error -> if (error == null) result.success(null) else fail(error, result::error) }
    }
  }

  fun pause(result: MethodChannel.Result) = run(result) { controller.pause() }

  // Answer once capture runs again, since resume may first replace a lost device.
  fun resume(result: MethodChannel.Result) = run(result) { controller.resume()?.let { throw it } }

  // Answered once the file is finalized.
  fun stop(result: MethodChannel.Result) = run(result) { controller.stop() }

  fun cancel(result: MethodChannel.Result) = run(result) { controller.cancel() }

  fun isPaused(result: MethodChannel.Result) = run(result) { controller.isPaused }

  fun isRecording(result: MethodChannel.Result) = run(result) { controller.isRecording }

  fun getAmplitude(result: MethodChannel.Result) = run(result) {
    val amplitude = controller.amplitude()
    hashMapOf("current" to amplitude.current, "max" to amplitude.max)
  }

  /** Answers once the recorder is fully torn down. */
  fun dispose(result: MethodChannel.Result?) {
    if (closing) {
      result?.error("record", "Recorder is closing.", null)
      return
    }
    closing = true
    val detached = TakeFault()
    detached.attempt("state-channel.detach") { eventChannel?.setStreamHandler(null) }
    detached.attempt("record-channel.detach") { eventRecordChannel?.setStreamHandler(null) }
    eventChannel = null
    eventRecordChannel = null
    try {
      dispatcher.post {
        val terminal = try {
          controller.dispose()
          null
        } catch (error: Throwable) {
          error
        }
        detached.attempt("dispatcher.quit") { dispatcher.quit() }
        val error = if (detached.result == null) terminal else {
          if (terminal != null && terminal !is TakeFault) detached.add("dispose", true, terminal)
          controller.disposalError(detached)
        }
        if (error == null) result?.success(null) else result?.let { fail(error, it::error) }
      }
    } catch (error: Throwable) {
      detached.add("dispatcher.post", true, error)
      detached.attempt("dispatcher.quit") { dispatcher.quit() }
      result?.let { fail(detached, it::error) }
    }
  }

  private fun submit(result: MethodChannel.Result, block: () -> Unit) {
    try {
      dispatcher.post {
        try {
          block()
        } catch (error: Throwable) {
          fail(error, result::error)
        }
      }
    } catch (error: Throwable) {
      fail(error, result::error)
    }
  }

  private fun run(result: MethodChannel.Result, block: () -> Any?) = submit(result) {
    val value = block()
    result.success(if (value == Unit) null else value)
  }

  // `details` must be codec-encodable; a Throwable is not.
  private fun fail(error: Throwable, send: (String, String?, Any?) -> Unit) {
    if (error is TakeFault && error.path != null && error.failures.isNotEmpty()) {
      val primary = error.primary
      val code = if (primary.exclusive) "managed_release_unconfirmed_v1" else "managed_take_failed_released_v1"
      val details = primary.details + mapOf("version" to 1, "recorderId" to recorderId, "path" to error.path,
        "secondary" to error.failures.filter { it !== primary }.map { it.details })
      send(code, primary.error.message, details)
      return
    }
    // The Dart side turns this code back into a RecordResumeNoDeviceException.
    val original = (error as? TakeFault)?.failures?.firstOrNull()?.error ?: error
    val code = if (original is NoInputDeviceException) "no_input_device" else "record"
    send(code, original.message ?: original.toString(), original.cause?.toString())
  }

  private fun notifyConfigChanged(config: RecordConfig) {
    MainThread.post {
      configChangedChannel.invokeMethod("onConfigChanged", config.toMap())
    }
  }
}
