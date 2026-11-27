package com.llfbandit.record

import android.os.Handler
import android.os.HandlerThread

/** The one background thread that all recorder method calls, system callbacks and capture reads run on. */
class RecorderDispatcher {
  private val thread = HandlerThread("com.llfbandit.record")

  // Handed to Android registration APIs so their callbacks land here directly.
  val handler = try {
    thread.start()
    Handler(thread.looper)
  } catch (error: Throwable) {
    if (thread.isAlive) {
      try {
        quit()
      } catch (cleanup: Throwable) {
        if (cleanup !== error) error.addSuppressed(cleanup)
      }
    }
    throw error
  }

  fun post(block: () -> Unit) {
    check(handler.post(block)) { "Recorder dispatcher rejected the command." }
  }

  fun quit() {
    check(thread.quitSafely() || !thread.isAlive) { "Recorder dispatcher rejected retirement." }
  }
}
