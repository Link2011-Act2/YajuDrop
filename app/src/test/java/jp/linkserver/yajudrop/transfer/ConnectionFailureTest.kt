package jp.linkserver.yajudrop.transfer

import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.nearby.connection.ConnectionsStatusCodes
import org.junit.Assert.*
import org.junit.Test
import java.net.SocketTimeoutException

class ConnectionFailureTest {
    @Test fun radioFailuresDoNotImplyTheRecipientDeclined() {
        assertTrue(connectionFailure(ConnectionsStatusCodes.STATUS_CONNECTION_REJECTED) is Rejected)
        assertTrue(connectionFailure(ConnectionsStatusCodes.STATUS_ENDPOINT_UNKNOWN) is TransferStopped)
        assertTrue(connectionFailure(ConnectionsStatusCodes.STATUS_ERROR) is TransferStopped)
        assertTrue(connectionFailure(CommonStatusCodes.TIMEOUT) is SocketTimeoutException)
    }
}
