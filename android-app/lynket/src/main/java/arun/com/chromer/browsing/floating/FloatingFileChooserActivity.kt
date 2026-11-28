package arun.com.chromer.browsing.floating

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import timber.log.Timber

/**
 * Activity-result bridge for file inputs hosted in the service-owned overlay WebView.
 * The overlay is temporarily made non-touchable while the system document UI is visible.
 */
class FloatingFileChooserActivity : Activity() {

  companion object {
    const val EXTRA_REQUEST_ID = "floating_file_chooser_request_id"
    const val EXTRA_ACCEPT_TYPES = "floating_file_chooser_accept_types"
    const val EXTRA_ALLOW_MULTIPLE = "floating_file_chooser_allow_multiple"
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
      try {
        FloatingBrowserService.setSystemPickerVisible(true)
        launched = true
        startActivityForResult(buildPickerIntent(), REQUEST_PICK_FILE)
      } catch (error: Exception) {
        Timber.e(error, "Unable to launch floating browser document picker")
        FloatingBrowserService.setSystemPickerVisible(false)
        FloatingBrowserService.cancelFileChooser(requestId)
        resultDelivered = true
        finish()
      }
    }
  }

  private fun buildPickerIntent(): Intent {
    val acceptTypes = intent.getStringArrayExtra(EXTRA_ACCEPT_TYPES)
      ?.filter { it.isNotBlank() && it != "*/*" }
      ?.distinct()
      ?.toTypedArray()
      ?: emptyArray()
    val allowMultiple = intent.getBooleanExtra(EXTRA_ALLOW_MULTIPLE, false)

    return Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
      addCategory(Intent.CATEGORY_OPENABLE)
      type = when {
        acceptTypes.size == 1 -> acceptTypes[0]
        else -> "*/*"
      }
      if (acceptTypes.size > 1) putExtra(Intent.EXTRA_MIME_TYPES, acceptTypes)
      putExtra(Intent.EXTRA_ALLOW_MULTIPLE, allowMultiple)
      addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
      addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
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

    val uris = if (resultCode == RESULT_OK) collectUris(data) else null
    FloatingBrowserService.setSystemPickerVisible(false)
    FloatingBrowserService.deliverFileChooserResult(requestId, uris)
    resultDelivered = true
    finish()
  }

  private fun collectUris(data: Intent?): Array<Uri>? {
    if (data == null) return null
    val result = LinkedHashSet<Uri>()
    val clip = data.clipData
    if (clip != null) {
      for (index in 0 until clip.itemCount) {
        clip.getItemAt(index).uri?.let(result::add)
      }
    }
    data.data?.let(result::add)

    result.forEach { uri ->
      try {
        contentResolver.takePersistableUriPermission(
          uri,
          Intent.FLAG_GRANT_READ_URI_PERMISSION
        )
      } catch (_: SecurityException) {
        // Some providers only grant a transient read permission; same app UID still receives it.
      }
    }
    return result.takeIf { it.isNotEmpty() }?.toTypedArray()
  }

  override fun onDestroy() {
    if (isFinishing && !resultDelivered && requestId >= 0L) {
      FloatingBrowserService.setSystemPickerVisible(false)
      FloatingBrowserService.cancelFileChooser(requestId)
    }
    super.onDestroy()
  }
}
