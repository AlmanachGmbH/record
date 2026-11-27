package com.llfbandit.record

import android.content.Context
import com.llfbandit.record.permission.PermissionManager
import com.llfbandit.record.record.format.AudioFormats
import com.llfbandit.record.record.model.RecordConfig
import com.llfbandit.record.record.util.DeviceMapping
import com.llfbandit.record.record.util.InputDevices
import com.llfbandit.record.record.util.MainThread
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel

class MethodCallHandlerImpl(
  private val permissionManager: PermissionManager,
  private val messenger: BinaryMessenger,
  private val appContext: Context,
) : MethodChannel.MethodCallHandler {
  private val recorders = HashMap<String, RecorderWrapper>()

  override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
    val recorderId = call.argument<String>("recorderId")

    if (recorderId.isNullOrEmpty()) {
      result.error("record", "Call missing mandatory parameter recorderId.", null)
      return
    }

    // Stateless, or UI-bound (permission dialogs must run on the platform thread).
    when (call.method) {
      "hasPermission" -> { hasPermission(call, result); return }
      "listInputDevices" -> { result.success(InputDevices.list(appContext).map(DeviceMapping::toMap)); return }
      "isEncoderSupported" -> { isEncoderSupported(call, result); return }
    }

    if (recorders[recorderId]?.closing == true) {
      result.error("record", "Recorder is closing.", null)
      return
    }
    if (call.method == "create") {
      createRecorder(recorderId, result)
      return
    }

    val recorder = recorders[recorderId]
    if (recorder == null) {
      result.error(
        "record",
        "Recorder has not yet been created or has already been disposed.", null
      )
      return
    }

    val mainResult = MainThreadResult(result)
    when (call.method) {
      "start", "startStream" -> {
        val config = try {
          RecordConfig.fromMap(call, appContext)
        } catch (error: RuntimeException) {
          result.error("record", error.message ?: "Invalid recorder configuration.", null)
          return
        }
        if (call.method == "start") recorder.startRecordingToFile(config, mainResult)
        else recorder.startRecordingToStream(config, mainResult)
      }
      "stop" -> recorder.stop(mainResult)
      "pause" -> recorder.pause(mainResult)
      "resume" -> recorder.resume(mainResult)
      "isPaused" -> recorder.isPaused(mainResult)
      "isRecording" -> recorder.isRecording(mainResult)
      "cancel" -> recorder.cancel(mainResult)
      "getAmplitude" -> recorder.getAmplitude(mainResult)
      "dispose" -> disposeRecorder(recorder, recorderId, result)
      else -> result.notImplemented()
    }
  }

  fun dispose() {
    // Iterate a snapshot: disposeRecorder() mutates the backing map.
    for ((recorderId, recorder) in HashMap(recorders)) {
      disposeRecorder(recorder, recorderId, null)
    }
  }

  // Marshals Result callbacks back to the platform thread Flutter requires.
  private class MainThreadResult(
    private val delegate: MethodChannel.Result?,
    private val onSettled: (() -> Unit)? = null,
  ) : MethodChannel.Result {
    override fun success(result: Any?) {
      MainThread.post {
        onSettled?.invoke()
        delegate?.success(result)
      }
    }
    override fun error(code: String, message: String?, details: Any?) {
      MainThread.post {
        onSettled?.invoke()
        delegate?.error(code, message, details)
      }
    }
    override fun notImplemented() {
      MainThread.post {
        onSettled?.invoke()
        delegate?.notImplemented()
      }
    }
  }

  private fun createRecorder(recorderId: String, result: MethodChannel.Result) {
    if (recorders.containsKey(recorderId)) {
      result.success(null)
      return
    }

    try {
      recorders[recorderId] = RecorderWrapper(appContext, recorderId, messenger)
    } catch (error: Throwable) {
      result.error("record", "Cannot create recorder.", error.stackTraceToString())
      return
    }
    result.success(null)
  }

  private fun disposeRecorder(recorder: RecorderWrapper, recorderId: String, result: MethodChannel.Result?) {
    if (recorder.closing) return
    recorder.dispose(MainThreadResult(result) {
      if (recorders[recorderId] === recorder) recorders.remove(recorderId)
    })
  }

  private fun hasPermission(call: MethodCall, result: MethodChannel.Result) {
    val request = call.argument<Boolean>("request") ?: true
    permissionManager.hasPermission(request, result::success)
  }

  private fun isEncoderSupported(call: MethodCall, result: MethodChannel.Result) {
    result.success(AudioFormats.isEncoderSupported(call.argument<String>("encoder")))
  }
}
