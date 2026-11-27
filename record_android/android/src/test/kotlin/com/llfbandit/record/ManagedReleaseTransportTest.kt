package com.llfbandit.record

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.AudioManager
import android.os.Handler
import android.os.HandlerThread
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.llfbandit.record.permission.PermissionManager
import com.llfbandit.record.record.audio_manager.AudioEnvironment
import com.llfbandit.record.record.recorder.engine.*
import io.flutter.plugin.common.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Implements
import org.robolectric.annotation.Implementation
import org.robolectric.shadows.ShadowMediaCodec
import org.robolectric.annotation.Config
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], shadows = [ProbeRecord::class, ProbeCaps::class, StereoRoute::class, RegistrationManager::class, WireCodec::class, DispatcherPlatformProbe::class])
class ManagedReleaseTransportTest {
  private val context = ApplicationProvider.getApplicationContext<Context>()
  private val codec = StandardMethodCodec.INSTANCE
  private val main = RecordPlugin.MESSAGES_CHANNEL
  private val handlers = mutableMapOf<String, BinaryMessenger.BinaryMessageHandler>()
  private val events = mutableListOf<Pair<String, Any?>>()
  private val delayed = mutableListOf<Pair<String, Any?>>()
  private val sequence = AtomicInteger()
  private lateinit var mode: String
  private val id get() = "take-$mode"
  private val channel get() = RecorderWrapper.EVENTS_STATE_CHANNEL + id
  private val root = System.getenv("WO006G_WIRE")?.let(::File)
  private var b = File.createTempFile("managed-B", ".m4a")
  private val a = File.createTempFile("committed-A", ".m4a").apply { writeText("A") }

  private var channelFault: ((String, Boolean) -> Unit)? = null
  private val messenger = object : BinaryMessenger {
    override fun setMessageHandler(name: String, handler: BinaryMessenger.BinaryMessageHandler?) {
      if (handler == null) handlers.remove(name) else handlers[name] = handler
      channelFault?.invoke(name, handler != null)
    }
    override fun send(name: String, message: ByteBuffer?) = send(name, message, null)
    override fun send(name: String, message: ByteBuffer?, callback: BinaryMessenger.BinaryReply?) {
      if (message != null && name.startsWith(RecorderWrapper.EVENTS_STATE_CHANNEL)) {
        val raw = bytes(message)
        val value = decode(raw)
        if (mode == "delayed-close") delayed += name to value else events += name to value
        record("event", name, raw, value)
      }
    }
  }
  private val transport = MethodCallHandlerImpl(PermissionManager(context), messenger, context)

  private fun bytes(message: ByteBuffer): ByteArray {
    val view = message.duplicate()
    view.flip()
    return ByteArray(view.remaining()).also(view::get)
  }
  private fun buffer(raw: ByteArray) = ByteBuffer.wrap(raw).order(ByteOrder.nativeOrder())
  private fun decode(raw: ByteArray): Any? = try { codec.decodeEnvelope(buffer(raw)) } catch (e: FlutterException) { e }

  private fun record(kind: String, name: String, payload: ByteArray, value: Any?) {
    val folder = root?.let { File(it, mode).apply { mkdirs() } } ?: return
    val index = sequence.incrementAndGet()
    val file = "%03d-%s-%s".format(index, kind, name.substringAfterLast('/'))
    File(folder, "$file.bin").writeBytes(payload)
    val decoded = if (value is FlutterException) mapOf("code" to value.code, "message" to value.message, "details" to value.details) else value
    val meta = JSONObject().put("kind", kind).put("channelOrMethod", name).put("sequence", index)
      .put("value", JSONObject.wrap(decoded) ?: JSONObject.NULL)
    File(folder, "$file.json").writeText(meta.toString() + "\n")
  }

  private inner class Reply {
    var calls = 0
    var value: Any? = null
    fun await(): Any? {
      until { calls > 0 }
      assertEquals(1, calls)
      return value
    }
  }

  private fun until(condition: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
    while (!condition() && System.nanoTime() < deadline) {
      shadowOf(Looper.getMainLooper()).idle()
      Thread.yield()
    }
    assertTrue("completion within host bound in $mode", condition())
  }

  private fun request(name: String, args: Map<String, Any?> = mapOf("recorderId" to id), target: String = main): Reply {
    val raw = bytes(codec.encodeMethodCall(MethodCall(name, args)))
    record("request", name, raw, args)
    val reply = Reply()
    handlers.getValue(target).onMessage(buffer(raw)) { msg ->
      val data = bytes(checkNotNull(msg))
      reply.value = decode(data)
      record("reply", name, data, reply.value)
      reply.calls++
    }
    return reply
  }

  private fun call(name: String, args: Map<String, Any?> = mapOf("recorderId" to id)) = request(name, args).await()
  private fun args() = managedArguments(b) + ("recorderId" to id)
  private fun field(owner: Any, name: String) = owner.javaClass.getDeclaredField(name).apply { isAccessible = true }
  private fun wrapper() = (field(transport, "recorders").get(transport) as Map<*, *>)[id]!!
  private fun owner() = wrapper().let { field(it, "controller").get(it) }
  private fun state() = events.filter { it.first == channel }.map { it.second }

  private fun setup(label: String, listen: Boolean = true) {
    mode = label
    sequence.set(0)
    ProbeRecord.reset()
    StereoRoute.channels = intArrayOf(1)
    WireCodec.withCsd = label == "healthy-stop"
    ProbeRecord.supplyChunk = label in listOf("healthy-stop", "content-sample")
    RegistrationManager.reset()
    PcmCaptureEngineTest().installCodecs(true)
    b = File.createTempFile("managed-B", ".m4a").apply { writeText("B") }
    MethodChannel(messenger, main).setMethodCallHandler(transport)
    assertNull(call("create"))
    if (listen) assertNull(request("listen", emptyMap(), channel).await())
  }

  private fun error(value: Any?, code: String, phase: String): Map<*, *> {
    val e = value as FlutterException
    assertEquals(code, e.code)
    val detail = e.details as Map<*, *>
    assertEquals(1, detail["version"])
    assertEquals(id, detail["recorderId"])
    assertEquals(b.absolutePath, detail["path"])
    assertEquals(phase, detail["phase"])
    assertEquals(e.message, detail["message"])
    assertTrue((detail["stack"] as String).contains(e.message!!))
    return detail
  }

  private fun scenarios(vararg names: String) = names.toList().let {
    if (System.getenv("WO006G_ORDER") == "reverse") it.reversed() else it
  }

  @Test fun healthyAndOrdinaryOutcomes() {
    for (m in scenarios("healthy-stop", "healthy-cancel", "ordinary")) {
      setup(m)
      val cfg = args()
      val ordinary = cfg + ("androidConfig" to (cfg["androidConfig"] as Map<*, *>).filterKeys { it != "managedFileContract" })
      assertNull(call("start", if (m == "ordinary") ordinary else cfg))
      assertEquals(true, call("isRecording"))
      if (m == "healthy-stop" || m == "ordinary") assertEquals(b.absolutePath, call("stop"))
      else assertNull(call("cancel"))
      if (m == "ordinary") {
        PcmCaptureEngineTest().installCodecs(true)
        assertNull(call("start", ordinary))
        // The ordinary native method returns its discarded path. The Dart void API ignores it.
        assertEquals(b.absolutePath, call("cancel"))
        assertFalse(b.exists())
      } else assertTrue(b.exists())
      if (m == "healthy-stop") assertTrue("PCM reached the actual managed writer", b.length() > 1)
      assertNull(call("dispose"))
      assertEquals("A", a.readText())
      assertEquals(if (m == "ordinary") 2 else 1, state().filterIsInstance<Map<*, *>>().size)
      assertTrue(state().none { it is FlutterException })
      assertTrue(call("stop") is FlutterException)
    }
  }

  @Test fun contentAndExclusiveErrorsAreRetainedWithOrWithoutEvents() {
    for (m in scenarios("content", "content-sample", "rollback", "triple", "reader", "autonomous-content", "closed-autonomous", "close", "delayed-close", "ordinary-stop-fault", "ordinary-cancel-fault", "ordinary-dispose-fault")) {
      setup(m, listen = m != "close")
      val unsafe = "managed_release_unconfirmed_v1"
      val released = "managed_take_failed_released_v1"
      val code = if (m in listOf("content", "content-sample", "autonomous-content")) released else unsafe
      val phase = when (m) {
        "content", "rollback", "triple" -> if (m == "content") "removal.register" else "removal.rollback"
        "reader" -> "reader.stop"
        "autonomous-content", "content-sample" -> "capture"
        else -> "removal.detach"
      }
      RegistrationManager.fault = m in listOf("content", "rollback", "triple")
      if (m == "triple") ProbeRecord.faults = setOf("stop")
      RegistrationManager.closeFault = m in listOf("rollback", "triple", "close", "delayed-close", "closed-autonomous") || m.startsWith("ordinary-")
      if (m == "rollback") ProbeRecord.route = testAudioDevice(71)
      try {
        val cfg = args()
        if (m.startsWith("ordinary-")) {
          assertNull(call("start", cfg + ("androidConfig" to (cfg["androidConfig"] as Map<*, *>).filterKeys { it != "managedFileContract" })))
          val terminalMethod = m.removePrefix("ordinary-").removeSuffix("-fault")
          val ordinaryError = call(terminalMethod) as FlutterException
          assertEquals("record", ordinaryError.code)
          assertEquals("callback unregister", ordinaryError.message)
          assertTrue(state().none { it is FlutterException || it is Map<*, *> })
          assertTrue(b.exists())
          if (terminalMethod != "dispose") assertNull(call("dispose"))
          continue
        }
        val start = call("start", cfg)
        if (RegistrationManager.fault) {
          error(start, code, phase)
          assertTrue(state().none { it is Map<*, *> || it == 1 })
        } else assertNull(start)
        if (m == "reader") {
          ProbeRecord.faults = setOf("stop")
          error(call("pause"), code, phase)
        }
        if (m in listOf("autonomous-content", "closed-autonomous")) {
          if (m == "closed-autonomous") assertNull(request("cancel", emptyMap(), channel).await())
          val w = wrapper()
          val h = field(w, "handler").get(w) as Handler
          val c = owner()
          val session = field(c, "session").get(c)
          val engine = field(session, "acquired").get(session)
          val tick = field(engine, "readTick").get(engine) as Runnable
          val ran = CountDownLatch(1)
          h.post {
            ProbeRecord.autonomousReadError = true
            tick.run()
            ran.countDown()
          }
          until { ran.count == 0L }
        }
        val detail = error(call("stop"), code, phase)
        assertEquals(code == unsafe, detail["exclusive"])
        if (m in listOf("rollback", "triple", "closed-autonomous")) {
          val causes = detail["secondary"] as List<*>
          assertEquals(if (m == "triple") 2 else 1, causes.size)
          if (m == "triple") {
            val last = causes[1] as Map<*, *>
            assertEquals("reader.stop", last["phase"])
            assertEquals(true, last["exclusive"])
            assertTrue((last["stack"] as String).contains("ProbeRecord"))
          }
          val secondary = causes.first() as Map<*, *>
          assertEquals(if (m == "closed-autonomous") "capture" else "removal.register", secondary["phase"])
          assertEquals(false, secondary["exclusive"])
          assertTrue((secondary["stack"] as String).contains(secondary["message"] as String))
        }
        if (m in listOf("rollback", "triple", "close", "closed-autonomous"))
          assertEquals(RegistrationManager.releaseError.stackTraceToString(), detail["stack"])
        assertEquals(false, call("isRecording"))
        val count = RegistrationManager.unregistered.size
        assertEquals(detail, error(call("stop"), code, phase))
        if (code == released) { assertNull(call("cancel")); assertNull(call("dispose")) }
        else {
          assertEquals(detail, error(call("cancel"), code, phase))
          assertEquals(detail, error(call("dispose"), code, phase))
        }
        assertEquals(count, RegistrationManager.unregistered.size)
        assertEquals(1, count)
        assertEquals(listOf(44100), ProbeRecord.created)
        assertEquals(1, ProbeRecord.cleanup.count { it == "release" })
        if (m == "delayed-close") {
          assertTrue(state().isEmpty())
          assertEquals(1, delayed.count { it.second is FlutterException })
          assertEquals(1, delayed.count { it.second is Map<*, *> })
          events.addAll(delayed)
          delayed.clear()
        }
        val notifications = state().filterIsInstance<FlutterException>()
        assertEquals(if (m in listOf("close", "closed-autonomous")) 0 else 1, notifications.size)
        notifications.forEach { assertEquals(detail, error(it, code, phase)) }
        assertTrue(b.exists())
        assertEquals("A", a.readText())
        if (m == "rollback") {
          val stale = RegistrationManager.registered.single()
          RegistrationManager.fault = false
          RegistrationManager.closeFault = false
          PcmCaptureEngineTest().installCodecs(true)
          val next = mapOf("recorderId" to "fresh-after-rollback")
          val file = File.createTempFile("fresh-identity", ".m4a")
          assertNull(call("create", next))
          assertNull(call("start", managedArguments(file) + next))
          val started = ProbeRecord.started.toList()
          val oldEvents = state().size
          stale.onAudioDevicesRemoved(arrayOf(testAudioDevice(71)))
          assertEquals(true, call("isRecording", next))
          assertEquals(started, ProbeRecord.started)
          assertEquals(oldEvents, state().size)
          assertEquals(file.absolutePath, call("stop", next))
          assertNull(call("dispose", next))
        }
      } finally {
        RegistrationManager.fault = false
        RegistrationManager.closeFault = false
        val mgr = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        RegistrationManager.registered.toList().forEach(mgr::unregisterAudioDeviceCallback)
      }
    }
  }

  @Test fun dispatcherAndPartialChannelConstructionRetireTheAcquiredThread() {
    MethodChannel(messenger, main).setMethodCallHandler(transport)
    for (case in scenarios("looper", "rollback", "partial", "detach", "rejected", "quit", "healthy")) {
      mode = case
      val probe = DispatcherPlatformProbe
      probe.acquired = null
      probe.callsToQuit = 0
      probe.armed = case in listOf("looper", "rollback")
      probe.rejectQuit = case == "rollback"
      val detached = mutableListOf<String>()
      channelFault = { name, installing ->
        if (installing && name == RecorderWrapper.EVENTS_RECORD_CHANNEL + id && case in listOf("partial", "detach"))
          throw LinkageError("partially installed second channel")
        if (!installing) {
          detached += name
          if (case == "detach" && name == channel) throw IllegalStateException("state detach")
        }
      }
      try {
        val created = call("create")
        val thread = checkNotNull(probe.acquired)
        if (case in listOf("looper", "rollback", "partial", "detach")) {
          assertEquals("record", (created as FlutterException).code)
          val stack = created.details as String
          val message = if (case in listOf("looper", "rollback")) "controlled failure after thread start"
            else "partially installed second channel"
          assertTrue(stack.contains(message))
          if (case == "rollback") assertTrue(stack.contains("Suppressed: java.lang.IllegalStateException: Recorder dispatcher rejected retirement"))
          if (case == "detach") assertTrue(stack.contains("Suppressed: java.lang.IllegalStateException: state detach"))
          if (case in listOf("partial", "detach")) assertEquals(listOf(channel, RecorderWrapper.EVENTS_RECORD_CHANNEL + id), detached)
          assertEquals(setOf(main), handlers.keys)
          assertTrue(call("dispose") is FlutterException)
        } else {
          assertNull(created)
          if (case == "rejected") {
            thread.quitSafely()
            thread.join(3000)
            assertFalse(thread.isAlive)
            assertTrue(call("isRecording") is FlutterException)
            assertTrue(call("dispose") is FlutterException)
          } else {
            probe.rejectQuit = case == "quit"
            val reply = call("dispose")
            if (case == "quit") assertTrue(reply is FlutterException) else assertNull(reply)
          }
        }
        if (!probe.rejectQuit) thread.join(3000)
        assertEquals(probe.rejectQuit, thread.isAlive)
        assertEquals(if (case == "rejected") 2 else 1, probe.callsToQuit)
        println("$id thread=${thread.id} quit=${probe.callsToQuit} alive=${thread.isAlive} detached=$detached")
      } finally {
        probe.armed = false
        probe.rejectQuit = false
        probe.acquired?.let { if (it.isAlive) it.quitSafely(); it.join(3000); assertFalse(it.isAlive) }
        channelFault = null
      }
    }
  }

  @Test fun failedRetirementKeepsManagedDisposalUnconfirmedAfterCaptureReleased() {
    setup("managed-retirement")
    WireCodec.withCsd = true
    assertNull(call("start", args()))
    assertEquals(b.absolutePath, call("stop"))
    val thread = checkNotNull(DispatcherPlatformProbe.acquired)
    DispatcherPlatformProbe.rejectQuit = true
    try {
      val result = error(call("dispose"), "managed_release_unconfirmed_v1", "dispatcher.quit")
      assertTrue((result["stack"] as String).contains("RecorderDispatcher.quit"))
      assertTrue(thread.isAlive)
      assertEquals(ProbeRecord.acquiredHandles, ProbeRecord.releasedHandles)
      assertTrue(b.exists())
    } finally {
      DispatcherPlatformProbe.rejectQuit = false
      thread.quitSafely()
      thread.join(3000)
      assertFalse(thread.isAlive)
    }
  }

  @Test fun activeRemovalConversionFaultSettlesItsOwnTakeAndCannotTouchTheNext() {
    for (case in scenarios("current", "combined")) {
      setup(case)
      WireCodec.withCsd = true
      val mic = testAudioDevice(71)
      ProbeRecord.route = mic
      assertNull(call("start", args()))
      val old = RegistrationManager.registered.single()
      val handler = field(wrapper(), "handler").get(wrapper()) as Handler
      RegistrationManager.closeFault = case == "combined"
      if (case == "combined") ProbeRecord.faults = setOf("release")
      StereoRoute.badId = mic
      try {
        val observed = java.util.concurrent.FutureTask { old.onAudioDevicesRemoved(arrayOf(mic)) }
        assertTrue(handler.post(observed))
        observed.get(5, TimeUnit.SECONDS)
        assertEquals(false, call("isRecording"))
        val code = if (case == "current") "managed_take_failed_released_v1" else "managed_release_unconfirmed_v1"
        val phase = if (case == "current") "capture" else "removal.detach"
        val detail = error(call("stop"), code, phase)
        val secondary = detail["secondary"] as List<*>
        if (case == "combined") {
          assertEquals(listOf("capture", "reader.release"), secondary.map { (it as Map<*, *>)["phase"] })
          assertEquals(RegistrationManager.releaseError.stackTraceToString(), detail["stack"])
        }
        val source = if (case == "current") detail else secondary.first() as Map<*, *>
        assertEquals(StereoRoute.idFailure.stackTraceToString(), source["stack"])
        assertSame(ProbeRecord.acquiredHandles.single(), ProbeRecord.releaseAttempts.single())
        assertEquals(if (case == "current") 1 else 0, ProbeRecord.releasedHandles.size)
        assertSame(old, RegistrationManager.unregistered.single())
        for (command in listOf("cancel", "dispose")) {
          val result = call(command)
          if (case == "combined") assertEquals(detail, error(result, code, phase)) else assertNull(result)
        }
        assertTrue(b.exists())
        assertEquals("A", a.readText())
        RegistrationManager.closeFault = false
        val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (case == "combined") manager.unregisterAudioDeviceCallback(old)
        StereoRoute.badId = null
        setup("fresh-$case")
        WireCodec.withCsd = true
        assertNull(call("start", args()))
        StereoRoute.badId = mic
        old.onAudioDevicesRemoved(arrayOf(mic))
        assertEquals(true, call("isRecording"))
        assertTrue(ProbeRecord.releaseAttempts.isEmpty())
        assertEquals(b.absolutePath, call("stop"))
        assertNull(call("dispose"))
      } finally {
        StereoRoute.badId = null
        RegistrationManager.closeFault = false
      }
    }
  }

  @Test fun parserAndIdentityRejectUnsupportedAcquisition() {
    setup("parser")
    val original = args()
    val android = original["androidConfig"] as Map<*, *>
    val before = ProbeRecord.created.toList()
    val invalid = listOf(original + ("encoder" to "wav"), original + ("numChannels" to 2),
      original + ("bitRate" to 64000), original + ("sampleRate" to 48000), original + ("path" to null),
      original + ("device" to mapOf("id" to "17")), original + ("androidConfig" to (android + ("useLegacy" to true))),
      original + ("androidConfig" to (android + ("managedFileContract" to "1"))),
      original + ("androidConfig" to (android + ("managedFileContract" to 2))),
      original + ("androidConfig" to (android + ("managedFileContract" to null))))
    val otherFlags = listOf("audioSource" to "defaultSource", "muteAudio" to true,
      "speakerphone" to true, "manageBluetooth" to true, "audioManagerMode" to "modeInCall",
      "managedFileContract" to true, "managedFileContract" to 1.0)
    for (cfg in invalid + otherFlags.map { original + ("androidConfig" to (android + it)) } +
      listOf(original + ("autoGain" to true), original + ("audioInterruption" to 1),
        original + ("audioRouteChange" to 0), original + ("path" to "content://other"))) {
      assertEquals("record", (call("start", cfg) as FlutterException).code)
    }
    assertTrue(call("startStream", original) is FlutterException)
    assertTrue(call("stop", mapOf("recorderId" to "unknown")) is FlutterException)
    assertEquals(before, ProbeRecord.created)
    assertTrue(events.isEmpty())
    assertNull(call("dispose"))
  }

  @Test fun heldAndRevokedOperationsSettleOnceUnderTheirOriginalIdentity() {
    for (m in scenarios("held-close", "revoked-start")) {
      setup(m)
      val w = wrapper()
      val c = owner()
      val h = field(w, "handler").get(w) as Handler
      val actual = field(c, "environment").get(c) as AudioEnvironment
      val waiting = CountDownLatch(1)
      val proceed = CountDownLatch(1)
      var late: (() -> Unit)? = null
      val boundary = object : AudioEnvironment by actual {
        override fun prepare(config: com.llfbandit.record.record.model.RecordConfig, onReady: () -> Unit) {
          if (m == "held-close") actual.prepare(config, onReady) else {
            late = onReady
            waiting.countDown()
          }
        }
        override fun release(config: com.llfbandit.record.record.model.RecordConfig) {
          if (m == "held-close") {
            waiting.countDown()
            check(proceed.await(8, TimeUnit.SECONDS))
          }
          actual.release(config)
        }
      }
      field(c, "environment").set(c, boundary)
      if (m == "held-close") {
        assertNull(call("start", args()))
        val stop = request("stop")
        try {
          until { waiting.count == 0L }
          val cancel = request("cancel")
          val dispose = request("dispose")
          assertTrue(call("start", args()) is FlutterException)
          assertTrue(call("create") is FlutterException)
          assertTrue(call("dispose") is FlutterException)
          assertSame(w, wrapper())
          assertEquals(0, stop.calls + cancel.calls + dispose.calls)
          assertTrue(state().none { it is Map<*, *> })
          proceed.countDown()
          assertEquals(b.absolutePath, stop.await())
          assertNull(cancel.await())
          assertNull(dispose.await())
          assertEquals(1, state().filterIsInstance<Map<*, *>>().size)
          assertEquals(1, ProbeRecord.cleanup.count { it == "release" })
        } finally { proceed.countDown() }
      } else {
        val start = request("start", args())
        until { waiting.count == 0L }
        assertEquals(0, start.calls)
        assertNull(call("cancel"))
        error(start.await(), "managed_take_failed_released_v1", "start.revoked")
        val replayed = CountDownLatch(1)
        h.post { late!!(); replayed.countDown() }
        until { replayed.count == 0L }
        assertEquals(1, start.calls)
        assertTrue(ProbeRecord.created.isEmpty())
        assertTrue(state().none { it is Map<*, *> || it == 1 })
        error(call("stop"), "managed_take_failed_released_v1", "start.revoked")
        assertNull(call("dispose"))
      }
      assertTrue(call("stop") is FlutterException)
      assertTrue(b.exists())
      val next = mapOf("recorderId" to "fresh-$m")
      assertNull(call("create", next))
      assertNull(call("dispose", next))
    }
  }
}

@Implements(MediaCodec::class)
class WireCodec : ShadowMediaCodec() {
  companion object { var withCsd = false }
  @Implementation override fun getOutputFormat(): MediaFormat = super.getOutputFormat().apply {
    if (withCsd) setByteBuffer("csd-0", ByteBuffer.wrap(byteArrayOf(0x12, 0x08)))
  }
}

@Implements(HandlerThread::class)
class DispatcherPlatformProbe {
  @RealObject lateinit var actual: HandlerThread
  companion object {
    var armed = false
    var acquired: HandlerThread? = null
    var callsToQuit = 0
    var rejectQuit = false
  }

  @Implementation fun getLooper(): Looper? {
    if (actual.name == "com.llfbandit.record" &&
        Thread.currentThread().stackTrace.any { it.className == RecorderDispatcher::class.java.name && it.methodName == "<init>" }) {
      acquired = actual
      if (!armed) return Shadow.directlyOn<Looper?, HandlerThread>(actual, HandlerThread::class.java, "getLooper")
      armed = false
      check(actual.isAlive)
      throw IllegalStateException("controlled failure after thread start")
    }
    return Shadow.directlyOn<Looper?, HandlerThread>(actual, HandlerThread::class.java, "getLooper")
  }

  @Implementation fun quitSafely(): Boolean {
    if (actual === acquired) {
      callsToQuit++
      if (rejectQuit) return false
    }
    return Shadow.directlyOn<Boolean, HandlerThread>(actual, HandlerThread::class.java, "quitSafely")
  }
}
