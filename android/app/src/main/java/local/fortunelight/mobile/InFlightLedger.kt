package local.fortunelight.mobile

/** Short local lock; a UI action never waits for the network request itself. */
object InFlightLedger {
    private val ids = mutableSetOf<String>()
    @Synchronized fun claim(id: String): Boolean = ids.add(id)
    @Synchronized fun release(id: String) { ids.remove(id) }
    @Synchronized fun edit(id: String, mutation: () -> Boolean): Boolean = if (id in ids) false else mutation()
}
