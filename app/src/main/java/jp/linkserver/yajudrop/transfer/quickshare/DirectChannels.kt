package jp.linkserver.yajudrop.transfer.quickshare

/**
 * Private post-approval hints, not credentials. Each candidate must be present
 * locally as well. Only Android can authorize creation of a group on a channel.
 */
internal object DirectChannels {
    private const val PREFIX = "channels "
    const val MAX_COUNT = 40 // fits a single bounded DirectOffer message

    // A DFS group can have an IP address while radar checks still block joins
    // for a minute, well past both transports' upgrade deadlines.
    fun fast5GHz(mhz: Int) = mhz in 5000..5895 && mhz !in 5260..5720

    fun candidates(station: Int, client: Collection<Int>): Set<Int> {
        // A single-radio peer may need its P2P group on the associated AP channel.
        // Both ends must plan from exactly the sets exchanged on the wire.
        if (fast5GHz(station) && station in client) return setOf(station)
        return client.filter(::fast5GHz).toSortedSet().take(MAX_COUNT).toSet()
    }

    // After reassociation, usable channels can lag behind the station.
    // Before approval only the current, allowed client channel is evidence.
    fun clientHints(station: Int, allowed: Collection<Int>, negotiating: Boolean): Set<Int> =
        if (negotiating) candidates(station, allowed)
        else if (fast5GHz(station) && station in allowed) setOf(station)
        else emptySet()

    fun encode(channels: Set<Int>): String {
        require(channels.size <= MAX_COUNT && channels.all { it in 5000..5895 })
        return PREFIX + channels.sorted().joinToString(",")
    }

    fun decode(message: String): Set<Int> {
        require(message.startsWith(PREFIX) && message.length <= PREFIX.length + MAX_COUNT * 5)
        if (message == PREFIX) return emptySet()
        val values = message.substring(PREFIX.length).split(',', limit = MAX_COUNT + 1)
        require(values.size <= MAX_COUNT)
        return values.map {
            require(it.length == 4)
            it.toInt().also { frequency -> require(frequency in 5000..5895) }
        }.toSet().also { require(it.size == values.size) }
    }

    data class Plan(val host: Boolean, val frequency: Int)

    fun plan(originalHost: Boolean, local: Set<Int>, peer: Set<Int>): List<Plan> {
        val common = local.intersect(peer).filter(::fast5GHz).sorted()
        if (common.isEmpty()) return listOf(Plan(originalHost, 0))
        // The more flexible scanner can follow the more constrained owner.
        // Ties use the already negotiated roles, independent of message order.
        val host = if (local.size == peer.size) originalHost else local.size < peer.size
        return listOf(Plan(host, common.first()), Plan(!host, common.getOrElse(1) { common.first() }))
    }
}
