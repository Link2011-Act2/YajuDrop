package jp.linkserver.yajudrop.transfer.quickshare

/**
 * Private post-approval hints, not credentials. Each candidate must be present
 * locally as well. Only Android can authorize creation of a group on a channel.
 */
internal object DirectChannels {
    private const val PREFIX = "channels "
    const val MAX_COUNT = 40 // fits a single bounded DirectOffer message

    // DFS may require a long radar check. Keep it out of predictions and
    // automatic offers. Nearby can try a specific shared channel after approval.
    fun fast5GHz(mhz: Int) = mhz in 5000..5895 && mhz !in 5260..5720

    fun isSixGHz(mhz: Int) = mhz == 5935 || mhz in 5955..7115 && (mhz - 5955) % 20 == 0

    private fun dfsChannel(mhz: Int) = mhz in 5500..5720 && mhz % 20 == 0

    fun candidates(station: Int, client: Collection<Int>): Set<Int> {
        // A single-radio peer may need its P2P group on the associated AP channel.
        // Both ends must plan from exactly the sets exchanged on the wire.
        if (fast5GHz(station) && station in client) return setOf(station)
        return client.filter(::fast5GHz).toSortedSet().take(MAX_COUNT).toSet()
    }

    // After reassociation, usable channels can lag behind the station.
    // Before approval only the current, allowed client channel is evidence.
    fun clientHints(station: Int, allowed: Collection<Int>, negotiating: Boolean,
        usable: Collection<Int> = emptyList()): Set<Int> {
        if (!negotiating) return if (fast5GHz(station) && station in allowed) setOf(station) else emptySet()
        // Seeing the station channel in the usable list does not mean the
        // device can host there. Keep DFS alternatives during negotiation.
        val hints = candidates(station, usable).ifEmpty { candidates(station, allowed) }
        val dfs = usable.filter(::dfsChannel).toSortedSet()
        // With an active 5 GHz AP, the usable list can omit channels the
        // station can still join. Probe just the lowest allowed DFS channel
        // if the other device also reports it usable. Android decides admission.
        if (station in hints) {
            allowed.filter(::dfsChannel).minOrNull()?.let { dfs.add(it) }
        }
        return (hints + dfs).take(MAX_COUNT).toSet()
    }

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

    fun plan(originalHost: Boolean, local: Set<Int>, peer: Set<Int>, preferredOwner: Boolean? = null): List<Plan> {
        val shared = local.intersect(peer)
        val dfs = shared.filter(::dfsChannel).sorted()
        val fast = shared.filter(::fast5GHz).sorted()
        // An associated station narrows its non-DFS hints to the AP channel.
        // If it cannot host there, the other radio can host a shared DFS group
        // without moving the station off its AP.
        if (preferredOwner == null && dfs.isNotEmpty() && fast.size == 1) {
            val localPinned = local.count(::fast5GHz) == 1
            val peerPinned = peer.count(::fast5GHz) == 1
            if (localPinned != peerPinned) {
                // Keep a second shared DFS channel if the probe is rejected.
                return listOf(Plan(localPinned, fast.single())) + dfs.take(2).map { Plan(peerPinned, it) }
            }
            // Both stations may need to stay on the same AP channel.
            if (localPinned) return listOf(Plan(originalHost, fast.single()), Plan(!originalHost, fast.single()))
        }
        // A negotiated owner means neither peer is associated with an AP.
        // Try both radios on the same non-DFS primary before accepting a
        // narrower DFS group. Android chooses the actual channel width.
        if (preferredOwner != null && fast.isNotEmpty()) {
            val primary = fast.first()
            val wide = buildList {
                add(Plan(preferredOwner, primary))
                add(Plan(!preferredOwner, primary))
                // A transient join failure need not force a narrow DFS link.
                // Retry the preferred owner once on a different shared primary.
                if (fast.size > 1) add(Plan(preferredOwner, fast.last()))
            }
            return wide + dfs.take(2).mapIndexed { index, mhz ->
                Plan(if (index == 0) preferredOwner else !preferredOwner, mhz)
            }
        }
        val common = dfs.ifEmpty { fast }
        if (common.isEmpty()) return listOf(Plan(preferredOwner ?: originalHost, 0))
        // The more flexible scanner can follow the more constrained owner.
        // Ties use the already negotiated roles, independent of message order.
        val host = preferredOwner ?: if (local.size == peer.size) originalHost else local.size < peer.size
        return listOf(Plan(host, common.first()), Plan(!host, common.getOrElse(1) { common.first() }))
    }
}
