package com.llfbandit.record.record.container

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import com.llfbandit.record.record.model.atTakeBoundary
import com.llfbandit.record.record.model.TakeFault
import java.nio.ByteBuffer

/**
 * Wrapper around [MediaMuxer].
 *
 * @param path                             Output file path.
 * @param requiresCodecSpecificDataInFormat If true, csd-0 must be present in the [MediaFormat]
 *                                          passed to [addTrack]. If the codec delivers it via a
 *                                          [MediaCodec.BUFFER_FLAG_CODEC_CONFIG] buffer instead of
 *                                          the format, it is injected in [addTrack] automatically.
 * @param containerFormat                  A valid [MediaMuxer.OutputFormat] value.
 */
class MuxerContainer(
  val path: String,
  private val requiresCodecSpecificDataInFormat: Boolean,
  private val containerFormat: Int
) : IContainerWriter {
  private var mMuxer: MediaMuxer? = null
  private var mStarted = false
  private var mStopped = false
  private var mCsdReceived = false
  private var mPendingCsd: ByteArray? = null

  override fun start() {
    if (mStarted || mStopped) return

    mStarted = true
    mMuxer?.start()
  }

  private fun stop() {
    if (!mStarted || mStopped) return

    mStarted = false
    mStopped = true
    mMuxer?.stop()
  }

  override fun addTrack(mediaFormat: MediaFormat): Int = addTrack(mediaFormat, false)

  internal fun addTrack(mediaFormat: MediaFormat, managed: Boolean): Int {
    if (mStarted || mStopped) return -1

    if (mMuxer == null) {
      mMuxer = atTakeBoundary(managed, "muxer.acquire", true) { MediaMuxer(path, containerFormat) }
    }

    if (requiresCodecSpecificDataInFormat && !mediaFormat.containsKey("csd-0")) {
      mPendingCsd?.let { mediaFormat.setByteBuffer("csd-0", ByteBuffer.wrap(it)) }
    }

    val track = mMuxer!!.addTrack(mediaFormat)
    check(!managed || track >= 0) { "Managed muxer rejected its track." }
    return track
  }

  override fun writeSampleData(
    trackIndex: Int,
    byteBuffer: ByteBuffer,
    bufferInfo: MediaCodec.BufferInfo
  ) {
    if (!mStarted || mStopped) return

    mMuxer?.writeSampleData(trackIndex, byteBuffer, bufferInfo)
  }

  override fun release() {
    val faults = TakeFault()
    faults.attempt("muxer.stop") { stop() }
    faults.attempt("muxer.release") { mMuxer?.release() }
    mMuxer = null
    faults.result?.let { throw it }
  }

  override fun onCsdBuffer(csd: ByteArray?) {
    if (!requiresCodecSpecificDataInFormat) return
    mCsdReceived = true
    mPendingCsd = csd
  }

  override fun isReadyForSetup(format: MediaFormat): Boolean {
    if (!requiresCodecSpecificDataInFormat) return true
    return format.containsKey("csd-0") || mCsdReceived
  }
}
