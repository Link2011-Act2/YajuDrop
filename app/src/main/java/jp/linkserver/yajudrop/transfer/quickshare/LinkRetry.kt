package jp.linkserver.yajudrop.transfer.quickshare

import com.google.android.gms.nearby.connection.ConnectionsStatusCodes
import java.io.EOFException
import java.net.SocketException
import java.net.SocketTimeoutException

internal fun canRetryRequest(status: Int?) =
    // A radio error can arrive after the peer already received the request.
    status == ConnectionsStatusCodes.STATUS_ENDPOINT_UNKNOWN

// Only the TLS handshake can ask for another socket. Never replay an
// authentication ticket or any of the payload, even when the peer disconnects.
internal fun canRetryHandshake(error: Exception) =
    error is SocketException || error is SocketTimeoutException || error is EOFException
