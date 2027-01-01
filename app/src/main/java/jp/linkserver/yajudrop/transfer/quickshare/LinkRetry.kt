package jp.linkserver.yajudrop.transfer.quickshare

import java.io.EOFException
import java.net.SocketException
import java.net.SocketTimeoutException

// Only the TLS handshake can ask for another socket. Never replay an
// authentication ticket or any of the payload, even when the peer disconnects.
internal fun canRetryHandshake(error: Exception) =
    error is SocketException || error is SocketTimeoutException || error is EOFException
