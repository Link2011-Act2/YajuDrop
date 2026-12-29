package jp.linkserver.yajudrop.transfer.quickshare

/** Limit advertisement refresh to the start of a distinct scan burst. */
internal class InvitationBursts {
    private var last = -1L
    private var refreshed = -1L

    fun detect(now: Long): Boolean {
        val isNew = last < 0 || now - last > 12_000
        last = now
        if (!isNew || refreshed >= 0 && now - refreshed < 20_000) return false
        refreshed = now
        return true
    }
}
