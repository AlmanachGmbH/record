package com.llfbandit.record.record.recorder

import android.annotation.SuppressLint
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioRouting
import android.media.MediaFormat
import android.os.Handler
import android.util.Log
import com.llfbandit.record.record.audio_manager.AudioEffectsManager
import com.llfbandit.record.record.model.atTakeBoundary
import com.llfbandit.record.record.model.TakeFault
import com.llfbandit.record.record.model.RecordConfig
import com.llfbandit.record.record.recorder.engine.DEFAULT_AMPLITUDE_DB

/** PCMReader throws this when its device is gone, so the engine reroutes instead of ending the recording. */
class AudioDeadObjectException : Exception(
  "Error when reading audio data: ERROR_DEAD_OBJECT: Object no longer valid, needs recreation"
)

/** [PcmSource] backed by AudioRecord and its audio effects. */
class PCMReader(
  private val config: RecordConfig,
  private val mediaFormat: MediaFormat,
) : PcmSource {
  companion object {
    private val TAG = PCMReader::class.java.simpleName

    // The hardware needs a moment to switch to the device that replaces the lost one.
    private const val MAX_REBUILD_ATTEMPTS = 3
    private const val REBUILD_RETRY_DELAY_MS = 150L
  }

  private val minBufferSize: Int = atTakeBoundary(config.managedFile, "reader.buffer", false) { minBufferSize() }
  // One chunk is what each read hands over.
  private val buffer = atTakeBoundary(config.managedFile, "reader.buffer", false) { PcmBuffer(chunkSize()) }
  // Samples of the current chunk read so far.
  private var filled = 0
  private val bufferSize = minBufferSize * 4
  private var reader: AudioRecord = createReader()
  private var effects = effectsFor(reader)
  private var failedStop: AudioRecord? = null
  private var routingListener: AudioRouting.OnRoutingChangedListener? = null
  private var routingHandler: Handler? = null

  private var amplitudeDb: Double = DEFAULT_AMPLITUDE_DB

  override fun start(): Boolean {
    if (reader.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
      reader.startRecording()
    }
    return reader.recordingState == AudioRecord.RECORDSTATE_RECORDING
  }

  override fun stop() {
    try {
      if (reader.recordingState == AudioRecord.RECORDSTATE_RECORDING) reader.stop()
    } catch (error: Throwable) {
      if (!config.managedFile) throw error
      failedStop = reader
      throw TakeFault().apply { attempt("reader.stop") { throw error } }
    }
  }

  @Throws(Exception::class)
  override fun read(): ByteArray {
    val size = buffer.samples.size
    val readResult = reader.read(buffer.samples, filled, size - filled, AudioRecord.READ_NON_BLOCKING)
    if (readResult < 0) {
      if (readResult == AudioRecord.ERROR_DEAD_OBJECT) throw AudioDeadObjectException()
      throw Exception(getReadFailureReason(readResult))
    }

    filled += readResult
    if (filled < size) return ByteArray(0)

    filled = 0
    amplitudeDb = buffer.amplitudeDb()
    return buffer.toByteArray()
  }

  override fun flush(): ByteArray {
    if (filled == 0) return ByteArray(0)
    val bytes = buffer.toByteArray(filled)
    filled = 0
    return bytes
  }

  override fun getAmplitude(): Double = amplitudeDb

  override val routedDevice: AudioDeviceInfo? get() = reader.routedDevice

  override fun watchRoute(handler: Handler, onChanged: () -> Unit) {
    val listener = AudioRouting.OnRoutingChangedListener { source -> if (source === reader) onChanged() }
    routingListener = listener
    routingHandler = handler
    reader.addOnRoutingChangedListener(listener, handler)
  }

  override fun preferDevice(device: AudioDeviceInfo?) {
    reader.setPreferredDevice(device)
  }

  /** Builds the new AudioRecord first, so a failure leaves the current one in place. */
  @Throws(Exception::class)
  override fun recreate(device: AudioDeviceInfo?) {
    val newReader = createReaderRetrying(device)
    val newEffects = effectsFor(newReader)
    val oldReader = reader
    val oldEffects = effects
    val listener = routingListener
    reader = newReader
    effects = newEffects
    routingListener = null
    releaseReader(oldReader, oldEffects, listener)
    routingListener = listener
    listener?.let { newReader.addOnRoutingChangedListener(it, routingHandler) }
  }

  override fun release() {
    releaseReader(reader, effects, routingListener)
    routingListener = null
    routingHandler = null
  }

  private fun createReaderRetrying(device: AudioDeviceInfo?): AudioRecord {
    var attempt = 1
    while (true) {
      try {
        return createReader(device)
      } catch (e: Exception) {
        // The replacement device may not be there yet.
        if (e is TakeFault || attempt++ == MAX_REBUILD_ATTEMPTS) throw e
        Thread.sleep(REBUILD_RETRY_DELAY_MS)
      }
    }
  }

  private fun effectsFor(record: AudioRecord): AudioEffectsManager {
    var manager: AudioEffectsManager? = null
    try {
      manager = AudioEffectsManager(record.audioSessionId)
      manager.apply(config)
      return manager
    } catch (e: Throwable) {
      val faults = TakeFault()
      faults.add("effects.apply", false, e)
      faults.attempt("effects.release") { manager?.release() }
      faults.attempt("reader.release") { record.release() }
      throw if (config.managedFile || faults.failures.size > 1) faults else e
    }
  }

  private fun releaseReader(record: AudioRecord, effects: AudioEffectsManager, listener: AudioRouting.OnRoutingChangedListener?) {
    val faults = TakeFault()
    faults.attempt("reader.stop") { if (record !== failedStop && record.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop() }
    faults.attempt("effects.release") { effects.release() }
    faults.attempt("route.detach") { listener?.let(record::removeOnRoutingChangedListener) }
    faults.attempt("reader.release") { record.release() }
    faults.result?.let { throw it }
  }

  @SuppressLint("MissingPermission")
  @Throws(Exception::class)
  private fun createReader(device: AudioDeviceInfo? = config.device): AudioRecord {
    val sampleRate = mediaFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
    val channels = getChannelsConfig()
    val audioFormat = getAudioFormat()

    val reader = try {
      AudioRecord(
        config.audioSource,
        sampleRate,
        channels,
        audioFormat,
        bufferSize
      )
    } catch (e: Throwable) {
      if (config.managedFile) throw TakeFault().apply { add("reader.acquire", true, e) }
      if (e is IllegalArgumentException) throw Exception("Unable to instantiate PCM reader.", e)
      throw e
    }

    try {
      check(reader.state == AudioRecord.STATE_INITIALIZED) { "PCM reader failed to initialize." }
      if (device != null && !reader.setPreferredDevice(device)) {
        Log.w(TAG, "Unable to set device: ${device.productName}")
      }
      return reader
    } catch (e: Throwable) {
      val faults = TakeFault()
      faults.add("reader.initialize", false, e)
      faults.attempt("reader.release") { reader.release() }
      throw if (config.managedFile || faults.failures.size > 1) faults else e
    }
  }

  @Throws(Exception::class)
  private fun minBufferSize(): Int {
    val sampleRate = mediaFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
    val size = AudioRecord.getMinBufferSize(sampleRate, getChannelsConfig(), getAudioFormat())
    if (size <= 0) {
      throw Exception("Recording config is not supported by the hardware, or an invalid config was provided.")
    }
    return size
  }

  // Whole frames only: AudioRecord never reads part of one, so a partial frame would stall the chunk.
  private fun chunkSize(): Int {
    val size = config.streamBufferSize ?: return minBufferSize * 2
    val frameSize = if (getChannelsConfig() == AudioFormat.CHANNEL_IN_MONO) 2 else 4
    require(size >= frameSize) { "streamBufferSize must be at least $frameSize bytes." }
    return size - size % frameSize
  }

  private fun getAudioFormat(): Int = AudioFormat.ENCODING_PCM_16BIT

  private fun getChannelsConfig(): Int {
    val numChannels = mediaFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)

    return if (numChannels == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
  }

  private fun getReadFailureReason(errorCode: Int): String {
    val message = when (errorCode) {
      AudioRecord.ERROR_INVALID_OPERATION -> "ERROR_INVALID_OPERATION: Failure due to improper method use"
      AudioRecord.ERROR_BAD_VALUE -> "ERROR_BAD_VALUE: Invalid value used"
      AudioRecord.ERROR -> "ERROR: Generic operation failure"
      else -> "Unknown error code: $errorCode"
    }
    return "Error when reading audio data: $message"
  }
}
