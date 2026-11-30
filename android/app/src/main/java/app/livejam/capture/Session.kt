package app.livejam.capture

/** State shared between the screen and the background service. */
object Session {
    @Volatile var running = false
    @Volatile var code = ""
    @Volatile var listeners = 0
    @Volatile var status = "Ready"
    @Volatile var level = 0        // how loud the captured sound is, 0 to 100
    @Volatile var sent = 0
    @Volatile var dropped = 0
}
