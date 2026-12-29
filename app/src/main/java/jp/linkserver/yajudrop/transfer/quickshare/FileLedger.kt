package jp.linkserver.yajudrop.transfer.quickshare

import jp.linkserver.yajudrop.transfer.TransferStopped

/**
 * A single transfer on the radio callback thread. FILE arrival and SUCCESS can be observed
 * separately. Only the byte counters of declared files belong in the progress indicator.
 */
internal class FileLedger(intro: ShareFrame.Introduction) {
    private class Ticket(val size: Long) {
        var arrived = false
        var done = 0L
        var success = false
    }

    private val tickets = intro.files.associate { it.payloadId to Ticket(it.size) }
    val total = intro.size
    var transferred = 0L
        private set
    val complete get() = tickets.values.all { it.arrived && it.success }

    operator fun contains(id: Long) = id in tickets

    fun file(id: Long) {
        val ticket = tickets[id] ?: throw TransferStopped()
        if (ticket.arrived) throw TransferStopped()
        ticket.arrived = true
    }

    fun update(id: Long, bytes: Long, total: Long, success: Boolean) {
        val ticket = tickets[id] ?: throw TransferStopped()
        if (total != ticket.size || bytes !in 0..total || success && bytes != total) throw TransferStopped()
        if (bytes > ticket.done) {
            transferred += bytes - ticket.done
            ticket.done = bytes
        }
        if (success) ticket.success = true
    }
}
