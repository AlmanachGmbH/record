package com.llfbandit.record.record.encoder

import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers.ClassParameter
import android.view.Surface
import android.media.MediaCrypto
import android.media.MediaFormat
import android.media.MediaCodec
import android.media.MediaMuxer
import com.llfbandit.record.record.container.MuxerContainer
import com.llfbandit.record.record.model.TakeFault
import com.llfbandit.record.record.recorder.engine.managedConfig
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaMuxer
import java.io.File
import com.llfbandit.record.record.format.Format
import com.llfbandit.record.record.model.AudioEncoder
import com.llfbandit.record.testRecordConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowMediaCodec

@RunWith(RobolectricTestRunner::class)
class MediaCodecEncoderTest {
  private companion object {
    const val CODEC = MediaFormat.MIMETYPE_AUDIO_AAC
    const val CODEC_BUFFER_SIZE = 1024
    const val ADTS_HEADER_SIZE = 7
  }

  private val chunks = mutableListOf<ByteArray>()

  @Before
  fun setUp() {
    // Echoes its input, so every byte fed in must come out.
    ShadowMediaCodec.addEncoder(
      CODEC,
      ShadowMediaCodec.CodecConfig(CODEC_BUFFER_SIZE, CODEC_BUFFER_SIZE) { input, output -> output.put(input) },
    )
  }

  @After
  fun tearDown() = ShadowMediaCodec.clearCodecs()

  private fun encoder(): MediaCodecEncoder {
    val config = testRecordConfig(path = null, encoder = AudioEncoder.AacLc, numChannels = 1)
    val format = Format.selectFormat(AudioEncoder.AacLc)
    return MediaCodecEncoder(config, format, format.getMediaFormat(config), { chunks += it }, CODEC)
  }

  @Test
  fun `input larger than a codec buffer comes out whole once stopped`() {
    val encoder = encoder()
    encoder.startEncoding()

    encoder.encode(ByteArray(3 * CODEC_BUFFER_SIZE + 100) { 1 })
    assertNull(encoder.stopEncoding())

    assertTrue("the codec output reaches the container", chunks.isNotEmpty())
    assertEquals(3 * CODEC_BUFFER_SIZE + 100, chunks.sumOf { it.size - ADTS_HEADER_SIZE })
  }

  @Test
  fun `input beyond the free codec buffers waits, then comes out whole`() {
    val encoder = encoder()
    encoder.startEncoding()

    repeat(10) { encoder.encode(ByteArray(10 * CODEC_BUFFER_SIZE) { 1 }) }
    encoder.pump()
    assertNull(encoder.stopEncoding())

    assertEquals(100 * CODEC_BUFFER_SIZE, chunks.sumOf { it.size - ADTS_HEADER_SIZE })
  }

  @Test
  fun `a stop with no input still ends the stream cleanly`() {
    val encoder = encoder()
    encoder.startEncoding()

    assertNull(encoder.stopEncoding())
  }

  @Test
  fun `a stop before start does nothing`() {
    assertNull(encoder().stopEncoding())
    assertTrue(chunks.isEmpty())
  }

  @Test
  @Config(sdk = [33], shadows = [FaultCodec::class])
  fun `codec acquisition is unwound on a native start exception`() {
    val cfg = managedConfig(File.createTempFile("failed-codec", ".m4a"))
    val format = Format.selectFormat(cfg.encoder)
    for (releaseFails in listOf(false, true)) {
      FaultCodec.reset(if (releaseFails) listOf("codec.start", "codec.release") else listOf("codec.start"))
      val encoder = MediaCodecEncoder(cfg, format, format.getMediaFormat(cfg), {}, CODEC)
      val thrown = runCatching { encoder.startEncoding() }.exceptionOrNull()
      if (releaseFails) {
        val fault = thrown as TakeFault
        assertEquals(listOf("codec.start", "codec.release"), fault.failures.map { it.phase })
        assertTrue(fault.primary.error === FaultCodec.errors["codec.release"])
      } else assertTrue(thrown === FaultCodec.errors["codec.start"])
      assertEquals(listOf("codec.start", "codec.release"), FaultCodec.observed)
      assertNull(encoder.stopEncoding())
    }
  }

  @Test
  @Config(sdk = [33], shadows = [TransferCodec::class, TransferMuxer::class])
  fun codecAndWriterOwnershipSurvivesErrorsAtEachTransfer() {
    for (stage in listOf("codec.acquire", "codec.configure", "codec.start", "codec.pump",
        "muxer.acquire", "muxer.track", "muxer.start")) {
      for (link in listOf(false, true)) for (cleanupFails in listOf(false, true)) {
        val cfg = managedConfig(File.createTempFile("codec-boundary", ".m4a"))
        val format = Format.selectFormat(cfg.encoder)
        val e = MediaCodecEncoder(cfg, format, format.getMediaFormat(cfg), {}, CODEC)
        val cause = if (link) UnsatisfiedLinkError(stage) else IllegalStateException(stage)
        val release = LinkageError("codec release")
        TransferCodec.reset(emptyList())
        TransferCodec.errors = if (cleanupFails) mapOf(stage to cause, "codec.release" to release) else mapOf(stage to cause)
        val error = runCatching {
          e.startEncoding()
          e.encode(ByteArray(32))
        }.exceptionOrNull()
        val outcome = TakeFault()
        if (error != null) outcome.add("capture", false, error)
        outcome.attempt("encoder.release") { e.stopEncoding()?.let { throw it } }
        assertTrue("$stage evidence: ${outcome.failures}", outcome.failures.any { it.error === cause })
        val opaque = stage in listOf("codec.acquire", "muxer.acquire")
        assertEquals(opaque || cleanupFails, outcome.primary.exclusive)
        if (cleanupFails && stage != "codec.acquire") assertTrue(outcome.failures.any { it.error === release })
        assertEquals(if (stage == "codec.acquire") emptyList() else TransferCodec.acquired, TransferCodec.released)
        assertEquals(if (stage in listOf("muxer.track", "muxer.start")) TransferMuxer.acquired else emptyList(), TransferMuxer.released)
        assertTrue(cfg.path!!.let(::File).exists())
        val attempts = TransferCodec.observed.toList()
        assertNull(e.stopEncoding())
        assertEquals(attempts, TransferCodec.observed)
      }
    }
  }

  @Test
  @Config(sdk = [33], shadows = [FaultCodec::class, FaultMuxer::class])
  fun `EOS and every acquired codec and muxer stage retain independent outcomes`() {
    val stages = listOf("codec.stop", "codec.release", "muxer.stop", "muxer.release")
    val path = File.createTempFile("native-encoder", ".m4a")
    for (faults in listOf(emptyList(), listOf("codec.eos")) + stages.map { listOf(it) } +
      listOf(listOf("codec.eos") + stages)) {
      val cfg = managedConfig(path)
      val format = Format.selectFormat(cfg.encoder)
      val media = format.getMediaFormat(cfg)
      val e = MediaCodecEncoder(cfg, format, media, {}, CODEC)
      FaultCodec.reset(faults)
      e.startEncoding()
      val c = MuxerContainer(path.absolutePath, false, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
      c.addTrack(media)
      c.start()
      e.javaClass.getDeclaredField("container").apply { isAccessible = true }.set(e, c)
      val result = e.stopEncoding() as TakeFault?
      assertEquals(stages, FaultCodec.observed)
      assertEquals(faults, result?.failures?.map { it.phase }.orEmpty())
      val primary = faults.firstOrNull { it != "codec.eos" } ?: faults.firstOrNull()
      assertEquals(primary, result?.primary?.phase)
      result?.failures?.filter { it.exclusive }?.forEach {
        assertTrue(it.error === FaultCodec.errors[it.phase])
        assertTrue(it.error.stackTraceToString().contains("MediaCodecEncoderTest"))
      }
      assertNull(e.stopEncoding())
      assertEquals(stages, FaultCodec.observed)
    }
  }
}

@Implements(MediaCodec::class)
class FaultCodec : ShadowMediaCodec() {
  companion object {
    var errors = emptyMap<String, Throwable>()
    val observed = mutableListOf<String>()
    fun reset(stages: List<String>) {
      errors = stages.associateWith { IllegalStateException(it) }
      observed.clear()
    }
    fun stage(name: String) { observed += name; errors[name]?.let { throw it } }
  }
  @Implementation override fun native_start() {
    if ("codec.start" in errors) stage("codec.start") else super.native_start()
  }
  @Implementation override fun native_dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int =
    if ("codec.eos" in errors) MediaCodec.INFO_TRY_AGAIN_LATER else super.native_dequeueOutputBuffer(info, timeoutUs)
  @Implementation fun stop() { stage("codec.stop") }
  @Implementation fun release() { stage("codec.release") }
}

@Implements(MediaMuxer::class)
class FaultMuxer : ShadowMediaMuxer() {
  @Implementation fun stop() { FaultCodec.stage("muxer.stop") }
  @Implementation fun release() { FaultCodec.stage("muxer.release") }
}

@Implements(MediaCodec::class)
class TransferCodec : ShadowMediaCodec() {
  @RealObject lateinit var actual: MediaCodec
  companion object {
    val acquired = mutableListOf<MediaCodec>()
    val released = mutableListOf<MediaCodec>()
    var errors = emptyMap<String, Throwable>()
    val observed = mutableListOf<String>()
    fun reset(stages: List<String>) {
      errors = stages.associateWith { IllegalStateException(it) }
      observed.clear()
      acquired.clear()
      released.clear()
      TransferMuxer.acquired.clear()
      TransferMuxer.released.clear()
    }
    fun stage(name: String) { observed += name; errors[name]?.let { throw it } }
  }
  @Implementation override fun __constructor__(name: String, isType: Boolean, encoder: Boolean) {
    acquired += actual
    errors["codec.acquire"]?.let { throw it }
    super.__constructor__(name, isType, encoder)
  }
  @Implementation fun configure(format: MediaFormat, surface: Surface?, crypto: MediaCrypto?, flags: Int) {
    errors["codec.configure"]?.let { throw it }
    Shadow.directlyOn<Any?, MediaCodec>(actual, MediaCodec::class.java, "configure",
      ClassParameter.from(MediaFormat::class.java, format),
      ClassParameter.from(Surface::class.java, surface),
      ClassParameter.from(MediaCrypto::class.java, crypto),
      ClassParameter.from(Int::class.javaPrimitiveType, flags))
  }
  @Implementation override fun getOutputFormat(): MediaFormat = super.getOutputFormat().apply {
    setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(byteArrayOf(0x12, 0x08)))
  }
  @Implementation override fun native_start() {
    if ("codec.start" in errors) stage("codec.start") else super.native_start()
  }
  @Implementation override fun native_dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int =
    errors["codec.pump"]?.let { throw it } ?: super.native_dequeueOutputBuffer(info, timeoutUs)
  @Implementation fun stop() { stage("codec.stop") }
  @Implementation fun release() { released += actual; stage("codec.release") }
}

@Implements(MediaMuxer::class)
class TransferMuxer : ShadowMediaMuxer() {
  @RealObject lateinit var actual: MediaMuxer
  companion object {
    val acquired = mutableListOf<MediaMuxer>()
    val released = mutableListOf<MediaMuxer>()
  }
  @Implementation override fun __constructor__(path: String, format: Int) {
    acquired += actual
    TransferCodec.errors["muxer.acquire"]?.let { throw it }
    super.__constructor__(path, format)
  }
  @Implementation fun addTrack(format: MediaFormat): Int {
    TransferCodec.errors["muxer.track"]?.let { throw it }
    return Shadow.directlyOn<Int, MediaMuxer>(actual, MediaMuxer::class.java, "addTrack",
      ClassParameter.from(MediaFormat::class.java, format))
  }
  @Implementation fun start() {
    TransferCodec.errors["muxer.start"]?.let { throw it }
    Shadow.directlyOn<Any?, MediaMuxer>(actual, MediaMuxer::class.java, "start")
  }
  @Implementation fun stop() { TransferCodec.stage("muxer.stop") }
  @Implementation fun release() { released += actual; TransferCodec.stage("muxer.release") }
}
