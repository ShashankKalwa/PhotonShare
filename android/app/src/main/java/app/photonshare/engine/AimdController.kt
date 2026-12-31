package app.photonshare.engine

data class AdaptationSample(
    val decodedOk: Boolean,
    val dropped: Boolean,
    val latencyMs: Long,
    val queueDepth: Int,
    val thermalThrottle: Boolean = false
)

data class AdaptationConfig(
    val fps: Int,
    val minFps: Int = 4,
    val maxFps: Int = 15,
    val payloadBytes: Int = 1024,
    val minPayloadBytes: Int = 128,
    val maxPayloadBytes: Int = 1800,
    val gridCount: Int = 1
)

class AimdController(
    initial: AdaptationConfig,
    private val windowSize: Int = 20
) {
    private val samples = ArrayDeque<AdaptationSample>()
    var config: AdaptationConfig = initial
        private set

    fun record(sample: AdaptationSample): AdaptationConfig? {
        samples.addLast(sample)
        if (samples.size > windowSize) samples.removeFirst()
        if (samples.size < windowSize) return null

        val okCount = samples.count { it.decodedOk }
        val dropCount = samples.count { it.dropped }
        val maxQueue = samples.maxOf { it.queueDepth }
        val thermal = samples.any { it.thermalThrottle }

        val successRate = okCount.toDouble() / samples.size
        val dropRatio = dropCount.toDouble() / samples.size
        val prev = config

        config = if (thermal || successRate < 0.75 || dropRatio > 0.20) {
            val nextGrid = when {
                config.gridCount == 4 -> 2
                config.gridCount == 2 && dropRatio > 0.30 -> 1
                else -> config.gridCount
            }
            config.copy(
                fps = maxOf(config.minFps, (config.fps * 0.75).toInt()),
                gridCount = nextGrid,
                payloadBytes = maxOf(config.minPayloadBytes, config.payloadBytes - 128)
            )
        } else if (successRate >= 0.95 && maxQueue <= 1 && dropRatio < 0.05) {
            if (config.fps < config.maxFps) {
                config.copy(fps = minOf(config.maxFps, config.fps + 1))
            } else {
                config.copy(payloadBytes = minOf(config.maxPayloadBytes, config.payloadBytes + 64))
            }
        } else {
            config
        }

        samples.clear()
        return if (config != prev) config else null
    }
}

class RateLimiter(private val maxPerSecond: Int) {
    private var windowStartMs = System.currentTimeMillis()
    private var count = 0

    @Synchronized
    fun allow(): Boolean {
        val now = System.currentTimeMillis()
        if (now - windowStartMs >= 1000L) {
            windowStartMs = now
            count = 0
        }
        count++
        return count <= maxPerSecond
    }
}
