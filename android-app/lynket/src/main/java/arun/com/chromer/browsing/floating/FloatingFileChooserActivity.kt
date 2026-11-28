package arun.com.chromer.browsing.floating

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.webkit.WebChromeClient

/**
 * Activity-result bridge for file inputs hosted inside the service-owned overlay WebView.
 * It must remain in the back stack while Android's picker is in front; therefore it is
 * deliberately NOT a noHistory activity.
 */
class FloatingFileChooserActivity : Activity() {

  companion object {
    const val EXTRA_REQUEST_ID = "floating_file_chooser_request_id"
    const val EXTRA_CHOOSER_INTENT = "floating_file_chooser_intent"
    private const val STATE_REQUEST_ID = "state_request_id"
    private const val STATE_LAUNCHED = "state_launched"
    private const val REQUEST_PICK_FILE = 5401
  }

  private var requestId: Long = -1L
  private var launched = false
  private var resultDelivered = false

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    requestId = savedInstanceState?.getLong(STATE_REQUEST_ID)
      ?: intent.getLongExtra(EXTRA_REQUEST_ID, -1L)
    launched = savedInstanceState?.getBoolean(STATE_LAUNCHED, false) ?: false

    if (requestId < 0L) {
      finish()
      return
    }

    if (!launched) {
      @Suppress("DEPRECATION")
      val chooserIntent = intent.getParcelableExtra<Intent>(EXTRA_CHOOSER_INTENT)
      if (chooserIntent == null) {
        FloatingBrowserService.cancelFileChooser(requestId)
        resultDelivered = true
        finish()
        return
      }
      try {
        FloatingBrowserService.setSystemPickerVisible(true)
        launched = true
        startActivityForResult(chooserIntent, REQUEST_PICK_FILE)
      } catch (error: Exception) {
        FloatingBrowserService.setSystemPickerVisible(false)
        FloatingBrowserService.cancelFileChooser(requestId)
        resultDelivered = true
        finish()
      }
    }
  }

  override fun onSaveInstanceState(outState: Bundle) {
    outState.putLong(STATE_REQUEST_ID, requestId)
    outState.putBoolean(STATE_LAUNCHED, launched)
    super.onSaveInstanceState(outState)
  }

  @Deprecated("Deprecated Android API retained for compatibility with this project's SDK.")
  override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
    super.onActivityResult(requestCode, resultCode, data)
    if (requestCode != REQUEST_PICK_FILE) return

    val uris: Array<Uri>? = if (resultCode == RESULT_OK) {
      WebChromeClient.FileChooserParams.parseResult(resultCode, data)
    } else null

    FloatingBrowserService.setSystemPickerVisible(false)
    FloatingBrowserService.deliverFileChooserResult(requestId, uris)
    resultDelivered = true
    finish()
  }

  override fun onDestroy() {
    if (isFinishing && !resultDelivered && requestId >= 0L) {
      FloatingBrowserService.setSystemPickerVisible(false)
      FloatingBrowserService.cancelFileChooser(requestId)
    }
    super.onDestroy()
  }
}
