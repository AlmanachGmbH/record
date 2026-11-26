package com.llfbandit.record.record.recorder.engine

import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers.ClassParameter
import com.llfbandit.record.record.util.InputDevices
import android.content.Context
import android.media.*
import androidx.test.core.app.ApplicationProvider
import com.llfbandit.record.record.format.Format
import com.llfbandit.record.record.model.RecordConfig
import com.llfbandit.record.record.model.TakeFault
import com.llfbandit.record.testAudioDevice
import io.flutter.plugin.common.MethodCall
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowMediaCodec
import org.robolectric.shadows.ShadowMediaCodecList
import android.os.Handler
import android.os.Looper
import com.llfbandit.record.testRecordConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class PcmCaptureEngineTest {
  private val events = mutableListOf<CaptureEvent>()

  private fun engine(path: String? = "/tmp/record-test.wav") =
    PcmCaptureEngine(
      testRecordConfig(path = path),
      onEvent = { _, event -> events += event },
      removals = { AutoCloseable {} },
      handler = Handler(Looper.getMainLooper()),
      hasInputDevices = { true },
    )

  private fun stop(engine: PcmCaptureEngine, delete: Boolean = false): Throwable? = engine.stop(delete)

  @Test
  fun `amplitude is the default before start`() {
    assertEquals(DEFAULT_AMPLITUDE_DB, engine().amplitude, 0.0)
  }

  @Test
  fun `pause and resume before start are refused`() {
    val engine = engine()
    assertFalse(engine.pause())
    assertThrows(IllegalStateException::class.java) { engine.resume(null) }
    assertTrue(events.isEmpty())
  }

  @Test
  fun `stop before start is a clean no-op`() {
    assertNull(stop(engine()))
    assertTrue(events.isEmpty())
  }

  @Test
  fun `cancel before start deletes the output file`() {
    val file = File.createTempFile("record-engine", ".wav").apply { writeText("stale") }

    assertNull(stop(engine(file.absolutePath), delete = true))

    assertFalse("output file must be removed", file.exists())
  }

  @Test
  fun `a startup failure throws and leaves the engine stoppable`() {
    val engine = engine(path = null)   // wav + stream -> checkStreamSupport throws
    try {
      engine.start()
      fail("start should fail for a non-streamable encoder")
    } catch (_: IllegalArgumentException) {
      // expected
    }

    assertNull(stop(engine))
    assertFalse(engine.pause())
    assertTrue("a failed start reports through the exception only", events.isEmpty())
  }

  @Test
  @Config(sdk = [33], shadows = [ProbeRecord::class, ProbeCaps::class, StereoRoute::class])
  fun `managed negotiation skips only the probe and tries the next exact codec`() {
    val file = File.createTempFile("managed-candidate", ".m4a")
    val committed = File.createTempFile("managed-original", ".m4a").apply { writeText("original") }
    val config = managedConfig(file)
    ProbeRecord.reset()
    installCodecs(false, true)
    val engine = PcmCaptureEngine(config, { _, event -> events += event }, { AutoCloseable {} },
      Handler(Looper.getMainLooper()), { true })
    val actual = engine.start()
    assertEquals(listOf(44100), ProbeRecord.created)
    assertEquals(listOf(44100), ProbeRecord.started)
    assertEquals(listOf(2, 2), ProbeCaps.seen)
    assertNull(actual.device)
    assertEquals(1, actual.numChannels)
    assertEquals(44100, actual.sampleRate)
    assertEquals(128000, actual.bitRate)
    assertNull(engine.stop(true))
    assertTrue(file.exists())
    assertEquals("original", committed.readText())
    assertEquals(listOf("stop", "detach", "release"), ProbeRecord.cleanup)
    ProbeRecord.reset()
    val ordinary = Format.createEncoder(testRecordConfig(path = File.createTempFile("ordinary", ".wav").absolutePath, numChannels = 1)) {}
    assertEquals(listOf(8000), ProbeRecord.created)
    assertEquals(listOf(8000), ProbeRecord.started)
    assertEquals(2, ordinary.config.numChannels)
    ordinary.encoder.stopEncoding()
  }

  @Test
  @Config(sdk = [33], shadows = [ProbeRecord::class, ProbeCaps::class, StereoRoute::class])
  fun `unsupported codec or microphone leaves both managed files owned by the app`() {
    val file = File.createTempFile("managed-unsupported", ".m4a").apply { writeText("B") }
    val a = File.createTempFile("managed-other", ".m4a").apply { writeText("A") }
    val config = managedConfig(file)
    for (exact in listOf(false, true)) {
      ProbeRecord.reset()
      installCodecs(exact)
      ProbeRecord.initialized = false
      val engine = PcmCaptureEngine(config, { _, _ -> }, { AutoCloseable {} }, Handler(Looper.getMainLooper()), { true })
      val fault = assertThrows(TakeFault::class.java) { engine.start() }
      assertFalse(fault.primary.exclusive)
      assertTrue(fault.primary.error.message!!.contains(if (exact) "initialize" else "No codec"))
      assertEquals(if (exact) listOf(44100) else emptyList<Int>(), ProbeRecord.created)
      assertEquals(if (exact) listOf("release") else emptyList<String>(), ProbeRecord.cleanup)
      assertTrue(ProbeRecord.started.isEmpty())
      assertNull(engine.stop(true))
      assertEquals("B", file.readText())
      assertEquals("A", a.readText())
    }
  }


  @Test
  @Config(sdk = [33], shadows = [ProbeRecord::class, ProbeGain::class, ProbeEcho::class, ProbeEffects::class])
  fun `partial replacement and old reader failures each settle their own resources`() {
    val cfg = managedConfig(File.createTempFile("managed-reader", ".m4a"))
    val fmt = Format.selectFormat(cfg.encoder).getMediaFormat(cfg)
    for (partial in listOf(true, false)) {
      ProbeRecord.reset()
      ProbeGain.partial = false
      val r = com.llfbandit.record.record.recorder.PCMReader(cfg, fmt)
      assertTrue(r.start())
      r.watchRoute(Handler(Looper.getMainLooper())) {}
      ProbeRecord.faults = if (partial) setOf("gain.release", "release") else setOf("stop", "detach", "release")
      ProbeGain.partial = partial
      val failure = assertThrows(TakeFault::class.java) { r.recreate(null) }
      assertEquals(if (partial) "automatic gain release" else "reader.stop", failure.primary.phase)
      assertTrue(failure.primary.error.stackTraceToString().contains("Probe"))
      assertEquals(if (partial) listOf("effects.apply", "automatic gain release", "reader.release")
        else listOf("reader.stop", "route.detach", "reader.release"), failure.failures.map { it.phase })
      assertEquals(if (partial) listOf("gain.release", "release") else listOf("stop", "gain.release", "detach", "release"),
        ProbeRecord.cleanup)
      ProbeRecord.faults = emptySet()
      r.release()
      assertEquals(2, ProbeRecord.created.size)
      assertEquals(2, ProbeRecord.cleanup.count { it == "release" })
    }
  }


  @Test
  @Config(sdk = [33], shadows = [ProbeRecord::class, ProbeCaps::class, RegistrationManager::class])
  fun `a partial removal subscription is detached before failed acquisition settles`() {
    val ctx = ApplicationProvider.getApplicationContext<Context>()
    val manager = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    val callbacks = org.robolectric.util.ReflectionHelpers.getField<Map<AudioDeviceCallback, *>>(manager, "mDeviceCallbacks")
    val handler = Handler(Looper.getMainLooper())
    val a = File.createTempFile("committed", ".m4a").apply { writeText("A") }
    val b = File.createTempFile("candidate", ".m4a").apply { writeText("B") }
    val cfg = managedConfig(b)
    for (fails in listOf(false, true)) {
      RegistrationManager.fault = fails
      ProbeRecord.reset()
      installCodecs(true)
      val engine = PcmCaptureEngine(cfg, { _, _ -> }, { cb ->
        com.llfbandit.record.record.util.InputDevices.watchRemovals(ctx, handler, cb)
      }, handler, { true })
      try {
        val error = runCatching { engine.start() }.exceptionOrNull() as TakeFault?
        val registered = callbacks.size
        val stop = engine.stop(true)
        println("registration fault=$fails afterStart=$registered afterStop=${callbacks.size} primary=${error?.primary?.phase} exclusive=${error?.primary?.exclusive} original=${error?.primary?.error} cleanup=${ProbeRecord.cleanup} repeatedStop=$stop A=${a.readText()} B=${b.exists()}")
        assertEquals("A", a.readText())
        assertTrue(b.exists())
        assertEquals(listOf("stop", "detach", "release"), ProbeRecord.cleanup)
        if (fails) assertEquals("device enumeration after registration", error?.primary?.error?.message)
        else { assertNull(error); assertEquals(1, registered) }
        assertTrue("unregister the actual callback on partial registration", callbacks.isEmpty())
      } finally {
        RegistrationManager.fault = false
        callbacks.keys.toList().forEach(manager::unregisterAudioDeviceCallback)
      }
    }
    verifyRegistrationOwnership()
  }

  private fun verifyRegistrationOwnership() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    val handler = Handler(Looper.getMainLooper())
    val callbacks = org.robolectric.util.ReflectionHelpers.getField<Map<AudioDeviceCallback, *>>(manager, "mDeviceCallbacks")
    val unrelated = object : AudioDeviceCallback() {}
    RegistrationManager.reset()
    manager.registerAudioDeviceCallback(unrelated, handler)
    val a = File.createTempFile("committed", ".m4a").apply { writeText("A") }
    val b = File.createTempFile("candidate", ".m4a").apply { writeText("B") }
    val mic = testAudioDevice(71)
    try {
      val received = mutableListOf<List<Int>>()
      val ordinary = InputDevices.watchRemovals(context, handler, received::add)
      val cb = RegistrationManager.registered.single { it !== unrelated }
      cb.onAudioDevicesRemoved(arrayOf(mic, testAudioDevice(83, AudioDeviceInfo.TYPE_TELEPHONY)))
      assertEquals(listOf(listOf(71)), received)
      ordinary.close()
      assertTrue(RegistrationManager.unregistered.single() === cb)
      for (mode in listOf("healthy", "before", "after", "rollback", "start-reader-stop", "close", "reader")) {
        ProbeRecord.reset()
        ProbeRecord.route = mic
        RegistrationManager.reset()
        RegistrationManager.before = mode == "before"
        RegistrationManager.fault = mode in listOf("after", "rollback", "start-reader-stop")
        RegistrationManager.closeFault = mode in listOf("rollback", "close")
        if (mode == "start-reader-stop") ProbeRecord.faults = setOf("stop")
        installCodecs(true)
        val events = mutableListOf<CaptureEvent>()
        val engine = PcmCaptureEngine(managedConfig(b), { _, event -> events += event },
          { InputDevices.watchRemovals(context, handler, it) }, handler, { true })
        try {
          val start = runCatching { engine.start() }.exceptionOrNull() as TakeFault?
          val countAtStart = callbacks.size
          val owned = RegistrationManager.registered.single()
          if (mode == "healthy") {
            owned.onAudioDevicesRemoved(arrayOf(mic))
            assertEquals(listOf(CaptureEvent.RouteLost), events)
          }
          if (mode == "reader") ProbeRecord.faults = setOf("stop")
          val pause = if (mode == "reader") runCatching { engine.pause() }.exceptionOrNull() as TakeFault? else null
          val stop = engine.stop(true) as TakeFault?
          val outcome = start ?: pause ?: stop
          val stages = when (mode) {
            "healthy" -> emptyList()
            "before", "after" -> listOf("removal.register")
            "rollback" -> listOf("removal.register", "removal.rollback")
            "start-reader-stop" -> listOf("removal.register", "reader.stop")
            "close" -> listOf("removal.detach")
            else -> listOf("reader.stop")
          }
          assertEquals(stages, outcome?.failures?.map { it.phase }.orEmpty())
          assertEquals(mode in listOf("rollback", "close", "reader", "start-reader-stop"), outcome?.primary?.exclusive ?: false)
          if (start != null) assertTrue(start.failures.first().error === RegistrationManager.sourceError)
          if (RegistrationManager.closeFault) assertTrue(outcome!!.primary.error === RegistrationManager.releaseError)
          assertTrue(RegistrationManager.unregistered.single() === owned)
          assertTrue(callbacks.containsKey(unrelated))
          assertEquals(1 + if (RegistrationManager.closeFault) 1 else 0, callbacks.size)
          assertEquals(listOf("stop", "detach", "release"), ProbeRecord.cleanup)
          assertEquals("A", a.readText())
          assertTrue(b.exists())
          events.clear()
          owned.onAudioDevicesRemoved(arrayOf(mic))
          assertTrue("a released engine cannot send a new route event", events.isEmpty())
          println("mode=$mode base=1 afterStart=$countAtStart final=${callbacks.size} sameCallback=true attempts=1 cleanup=${ProbeRecord.cleanup} phases=$stages primary=${outcome?.primary?.phase} details=${outcome?.failures?.map { it.details }} A=A B=retained")
        } finally {
          RegistrationManager.closeFault = false
          RegistrationManager.fault = false
          callbacks.keys.filter { it !== unrelated }.forEach(manager::unregisterAudioDeviceCallback)
        }
      }
    } finally {
      RegistrationManager.reset()
      manager.unregisterAudioDeviceCallback(unrelated)
    }
  }

  internal fun installCodecs(vararg supported: Boolean) {
    ShadowMediaCodecList.reset()
    ProbeCaps.answers = supported.toMutableList()
    ProbeCaps.seen.clear()
    for (i in supported.indices) {
      val name = "test.aac.$i"
      val mime = MediaFormat.MIMETYPE_AUDIO_AAC
      val caps = MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
        .setMediaFormat(MediaFormat.createAudioFormat(mime, 44100, 1)).setIsEncoder(true).build()
      ShadowMediaCodecList.addCodec(MediaCodecInfoBuilder.newBuilder().setName(name)
        .setIsEncoder(true).setCapabilities(caps).build())
      ShadowMediaCodec.addEncoder(name, ShadowMediaCodec.CodecConfig(1024, 1024) { input, output -> output.put(input) })
    }
  }
}

internal fun managedArguments(file: File): Map<String, Any?> = mapOf(
  "path" to file.absolutePath, "encoder" to "aacLc", "numChannels" to 1, "sampleRate" to 44100,
  "bitRate" to 128000, "audioInterruption" to 0, "audioRouteChange" to 1,
  "autoGain" to false, "echoCancel" to false, "noiseSuppress" to false,
  "androidConfig" to mapOf("managedFileContract" to 1, "audioSource" to "mic", "audioManagerMode" to "modeNormal",
    "muteAudio" to false, "manageBluetooth" to false, "useLegacy" to false, "speakerphone" to false),
)

internal fun managedConfig(file: File) = RecordConfig.fromMap(MethodCall("start", managedArguments(file)),
  ApplicationProvider.getApplicationContext<Context>())

@Implements(MediaCodecInfo.CodecCapabilities::class)
class ProbeCaps {
  companion object {
    var answers = mutableListOf<Boolean>()
    val seen = mutableListOf<Int>()
  }
  @Implementation fun isFormatSupported(format: MediaFormat): Boolean {
    check(format.getInteger(MediaFormat.KEY_SAMPLE_RATE) == 44100)
    check(format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == 1)
    check(format.getInteger(MediaFormat.KEY_BIT_RATE) == 128000)
    seen += format.getInteger(MediaFormat.KEY_AAC_PROFILE)
    return answers.removeAt(0)
  }
}

@Implements(AudioDeviceInfo::class)
class StereoRoute {
  companion object { var channels = intArrayOf(2) }
  @Implementation fun getChannelCounts() = channels
}

@Implements(AudioRecord::class)
class ProbeRecord {
  @RealObject lateinit var actual: AudioRecord
  companion object {
    private val observed = java.util.Collections.synchronizedSet(
      java.util.Collections.newSetFromMap(java.util.IdentityHashMap<AudioRecord, Boolean>())
    )
    val created = mutableListOf<Int>()
    val started = mutableListOf<Int>()
    val cleanup = mutableListOf<String>()
    var faults = emptySet<String>()
    fun stage(name: String) { cleanup += name; check(name !in faults) { name } }
    var route: AudioDeviceInfo? = null
    var autonomousReadError = false
    var supplyChunk = false
    var initialized = true
    fun reset() { observed.clear(); created.clear(); started.clear(); cleanup.clear(); initialized = true; faults = emptySet(); route = null; autonomousReadError = false; supplyChunk = false; StereoRoute.channels = intArrayOf(2) }
    @JvmStatic @Implementation fun getMinBufferSize(rate: Int, channels: Int, encoding: Int) = 1024
  }
  private var rate = 0
  private var running = false
  @Implementation fun __constructor__(source: Int, rate: Int, channels: Int, encoding: Int, size: Int) {
    this.rate = rate
    observed.add(actual)
    created += rate
    check(channels == AudioFormat.CHANNEL_IN_MONO)
    check(source == if (rate == 8000) MediaRecorder.AudioSource.DEFAULT else MediaRecorder.AudioSource.MIC)
  }
  @Implementation fun getState() = if (initialized) AudioRecord.STATE_INITIALIZED else AudioRecord.STATE_UNINITIALIZED
  @Implementation fun getRecordingState() = if (running) AudioRecord.RECORDSTATE_RECORDING else AudioRecord.RECORDSTATE_STOPPED
  @Implementation fun startRecording() { running = true; started += rate }
  @Implementation fun stop() { running = false; stage("stop") }
  @Implementation fun release() {
    if (observed.contains(actual)) stage("release")
    else println("Late release of a different AudioRecord: ${Thread.currentThread().stackTrace.take(12)}")
  }
  @Implementation fun getAudioSessionId() = 1
  @Implementation fun getRoutedDevice(): AudioDeviceInfo? = if (rate == 8000) testAudioDevice(19) else route
  @Implementation fun read(buffer: ShortArray, offset: Int, count: Int, mode: Int): Int {
    check(!autonomousReadError) { "autonomous read" }
    if (!supplyChunk) return 0
    supplyChunk = false
    java.util.Arrays.fill(buffer, offset, offset + count, 127.toShort())
    return count
  }
  @Implementation fun addOnRoutingChangedListener(listener: AudioRouting.OnRoutingChangedListener, handler: Handler?) {}
  @Implementation fun removeOnRoutingChangedListener(listener: AudioRouting.OnRoutingChangedListener) { stage("detach") }
}

@Implements(android.media.audiofx.AutomaticGainControl::class)
class ProbeGain : ProbeEffects() {
  companion object {
    var partial = false
    @JvmStatic @Implementation fun isAvailable() = true
    @JvmStatic @Implementation fun create(id: Int) =
      org.robolectric.shadow.api.Shadow.newInstanceOf(android.media.audiofx.AutomaticGainControl::class.java)
  }
}

@Implements(android.media.audiofx.AcousticEchoCanceler::class)
class ProbeEcho {
  companion object {
    @JvmStatic @Implementation fun isAvailable(): Boolean {
      if (ProbeGain.partial) throw IllegalStateException("effect acquisition")
      return false
    }
  }
}

@Implements(android.media.audiofx.AudioEffect::class)
open class ProbeEffects {
  @Implementation fun setEnabled(enabled: Boolean) = 0
  @Implementation fun release() { ProbeRecord.stage("gain.release") }
}

@Implements(AudioManager::class)
class RegistrationManager {
  @RealObject lateinit var manager: AudioManager
  @Implementation fun registerAudioDeviceCallback(callback: AudioDeviceCallback, handler: Handler?) {
    registered += callback
    if (before) throw IllegalStateException("before callback insertion").also { sourceError = it }
    registering.set(true)
    try {
      Shadow.directlyOn<Any?, AudioManager>(manager, AudioManager::class.java, "registerAudioDeviceCallback",
        ClassParameter.from(AudioDeviceCallback::class.java, callback), ClassParameter.from(Handler::class.java, handler))
    } finally {
      registering.remove()
    }
  }

  @Implementation fun unregisterAudioDeviceCallback(callback: AudioDeviceCallback) {
    unregistered += callback
    if (closeFault) throw IllegalStateException("callback unregister").also { releaseError = it }
    Shadow.directlyOn<Any?, AudioManager>(manager, AudioManager::class.java, "unregisterAudioDeviceCallback",
      ClassParameter.from(AudioDeviceCallback::class.java, callback))
  }

  companion object {
    val registering = ThreadLocal<Boolean>()
    val registered = mutableListOf<AudioDeviceCallback>()
    val unregistered = mutableListOf<AudioDeviceCallback>()
    var before = false
    var fault = false
    var closeFault = false
    var sourceError = IllegalStateException("device enumeration after registration")
    var releaseError = IllegalStateException("callback unregister")
    fun reset() {
      registered.clear()
      unregistered.clear()
      before = false
      fault = false
      closeFault = false
      sourceError = IllegalStateException("device enumeration after registration")
      releaseError = IllegalStateException("callback unregister")
    }
    @JvmStatic @Implementation fun listAudioDevicePorts(ports: ArrayList<*>): Int {
      if (fault && registering.get() == true) throw IllegalStateException("device enumeration after registration").also { sourceError = it }
      return 0
    }
  }
}
