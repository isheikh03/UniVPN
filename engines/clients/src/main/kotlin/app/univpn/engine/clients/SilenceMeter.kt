package app.univpn.engine.clients

/** Notices when data goes out but nothing comes back. */
class SilenceMeter(private val nanos: () -> Long = System::nanoTime) {
    private var heard = nanos()
    private var received = -1L
    private var sentThen = 0L

    fun responding(received: Long, sent: Long): Boolean {
        if (received != this.received) {
            this.received = received
            heard = nanos()
            sentThen = sent
        }
        return nanos() - heard <= 15_000_000_000 || sent - sentThen < 1_000
    }
}
