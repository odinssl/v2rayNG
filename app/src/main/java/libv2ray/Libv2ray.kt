package libv2ray

/**
 * Compatibility stubs for 2dust/AndroidLibXrayLite (libv2ray.aar)
 * so the Android app compiles and boots without the external Go binary artifact.
 */
interface CoreCallbackHandler {
    fun startup(): Long
    fun shutdown(): Long
    fun onEmitStatus(l: Long, s: String?): Long
}

interface ProcessFinder {
    fun findProcessByConnection(
        network: String,
        srcIP: String,
        srcPort: Long,
        destIP: String,
        destPort: Long,
    ): Long
}

class CoreController(private val handler: CoreCallbackHandler?) {
    @Volatile
    var isRunning: Boolean = false
        private set

    private var processFinder: ProcessFinder? = null

    fun registerProcessFinder(finder: ProcessFinder?) {
        processFinder = finder
    }

    @Throws(Exception::class)
    fun startLoop(configContent: String, tunFd: Int) {
        if (configContent.isBlank()) {
            throw IllegalArgumentException("Empty core configuration")
        }
        isRunning = true
        handler?.startup()
        handler?.onEmitStatus(0L, "Core running (compatibility stub)")
    }

    @Throws(Exception::class)
    fun stopLoop() {
        if (isRunning) {
            isRunning = false
            handler?.shutdown()
        }
    }

    fun queryAllOutboundTrafficStats(): String = ""

    @Throws(Exception::class)
    fun measureDelay(url: String): Long = -1L
}

object Libv2ray {
    @JvmStatic
    fun initCoreEnv(assetPath: String, deviceId: String) {
        // No-op stub
    }

    @JvmStatic
    fun reconcileBrowserDialer(dialerAddr: String) {
        // No-op stub
    }

    @JvmStatic
    fun checkVersionX(): String = "Xray-core (stub)"

    @JvmStatic
    fun measureOutboundDelay(config: String, testUrl: String): Long = -1L

    @JvmStatic
    fun newCoreController(handler: CoreCallbackHandler): CoreController =
        CoreController(handler)

    @JvmStatic
    fun fetchQuicCertSha256(requestJson: String): String =
        """{"sha256":"","error":"libv2ray native library not bundled"}"""

    @JvmStatic
    fun fetchTlsCertSha256(requestJson: String): String =
        """{"sha256":"","error":"libv2ray native library not bundled"}"""
}
