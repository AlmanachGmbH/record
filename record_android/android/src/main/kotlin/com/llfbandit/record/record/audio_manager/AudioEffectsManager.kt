package com.llfbandit.record.record.audio_manager

import android.media.audiofx.AudioEffect
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import com.llfbandit.record.record.model.atTakeBoundary
import com.llfbandit.record.record.model.TakeFault
import com.llfbandit.record.record.model.RecordConfig

class AudioEffectsManager(private val audioSessionId: Int) {
  companion object {
    private val TAG = AudioEffectsManager::class.java.simpleName
  }

  private var agc: AutomaticGainControl? = null
  private var aec: AcousticEchoCanceler? = null
  private var ns: NoiseSuppressor? = null

  fun apply(config: RecordConfig) {
    if (AutomaticGainControl.isAvailable()) {
      agc = atTakeBoundary(config.managedFile, "agc.acquire", true) { AutomaticGainControl.create(audioSessionId) }
      agc?.let {
        val status = it.setEnabled(config.autoGain)
        check(!config.managedFile || status == AudioEffect.SUCCESS) { "AutomaticGainControl.setEnabled returned $status" }
      }
    } else if (config.autoGain) {
      Log.d(TAG, "Auto gain effect is not available.")
    }

    if (AcousticEchoCanceler.isAvailable()) {
      aec = atTakeBoundary(config.managedFile, "aec.acquire", true) { AcousticEchoCanceler.create(audioSessionId) }
      aec?.let {
        val status = it.setEnabled(config.echoCancel)
        check(!config.managedFile || status == AudioEffect.SUCCESS) { "AcousticEchoCanceler.setEnabled returned $status" }
      }
    } else if (config.echoCancel) {
      Log.d(TAG, "Echo canceler effect is not available.")
    }

    if (NoiseSuppressor.isAvailable()) {
      ns = atTakeBoundary(config.managedFile, "ns.acquire", true) { NoiseSuppressor.create(audioSessionId) }
      ns?.let {
        val status = it.setEnabled(config.noiseSuppress)
        check(!config.managedFile || status == AudioEffect.SUCCESS) { "NoiseSuppressor.setEnabled returned $status" }
      }
    } else if (config.noiseSuppress) {
      Log.d(TAG, "Noise suppressor effect is not available.")
    }
  }

  fun release() {
    val faults = TakeFault()
    faults.attempt("automatic gain release") { agc?.release() }
    faults.attempt("echo canceler release") { aec?.release() }
    faults.attempt("noise suppressor release") { ns?.release() }
    agc = null
    aec = null
    ns = null
    faults.result?.let { throw it }
  }
}
