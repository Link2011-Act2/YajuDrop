package jp.linkserver.yajudrop.transfer.quickshare

import android.util.Log
import jp.linkserver.yajudrop.BuildConfig

// One session per radio process. Log only stages, counters and OS status codes.
// No PINs, addresses, endpoint IDs, filenames, credentials or exception messages.
internal inline fun linkTrace(message: () -> String) {
    if (BuildConfig.DEBUG) Log.d("YajuLink", message())
}
