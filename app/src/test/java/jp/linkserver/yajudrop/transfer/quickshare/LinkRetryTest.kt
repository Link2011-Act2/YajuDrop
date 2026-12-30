package jp.linkserver.yajudrop.transfer.quickshare

import com.google.android.gms.nearby.connection.ConnectionsStatusCodes
import java.io.EOFException
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CancellationException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLProtocolException
import org.junit.Assert.*
import org.junit.Test

class LinkRetryTest {
    @Test fun refreshOnlyExpiredOrUnavailableRadioRequests() {
        assertFalse(canRetryRequest(ConnectionsStatusCodes.STATUS_RADIO_ERROR))
        assertTrue(canRetryRequest(ConnectionsStatusCodes.STATUS_ENDPOINT_UNKNOWN))
        assertFalse(canRetryRequest(ConnectionsStatusCodes.STATUS_CONNECTION_REJECTED))
        assertFalse(canRetryRequest(ConnectionsStatusCodes.STATUS_ERROR))
        assertFalse(canRetryRequest(null))
    }

    @Test fun onlyInterruptedSocketsCanRetryTheHandshake() {
        assertTrue(canRetryHandshake(SocketException()))
        assertTrue(canRetryHandshake(SocketTimeoutException()))
        assertTrue(canRetryHandshake(EOFException()))
        for (error in listOf(SSLHandshakeException("certificate"), SSLProtocolException("protocol"),
            SecurityException(), CancellationException(), IOException())) {
            assertFalse(canRetryHandshake(error))
        }
    }
}
