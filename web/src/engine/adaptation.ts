export interface AdaptationSample {
  decodedOk: boolean;
  dropped: boolean;
  latencyMs: number;
  queueDepth: number;
  thermalThrottle?: boolean;
}

export interface AdaptationConfig {
  fps: number;
  minFps: number;
  maxFps: number;
  payloadBytes: number;
  minPayloadBytes: number;
  maxPayloadBytes: number;
  gridCount: 1 | 2 | 4;
}

/**
 * Rolling-window AIMD (Additive Increase, Multiplicative Decrease) controller
 * for Optical transfer speed & grid count adaptation.
 */
export class AimdController {
  private readonly samples: AdaptationSample[] = [];
  private readonly windowSize: number;
  private config: AdaptationConfig;

  constructor(initial: AdaptationConfig, windowSize = 20) {
    this.config = { ...initial };
    this.windowSize = windowSize;
  }

  get current(): AdaptationConfig {
    return { ...this.config };
  }

  setConfig(partial: Partial<AdaptationConfig>): void {
    this.config = { ...this.config, ...partial };
  }

  record(sample: AdaptationSample): AdaptationConfig | null {
    this.samples.push(sample);
    if (this.samples.length > this.windowSize) {
      this.samples.shift();
    }
    if (this.samples.length < this.windowSize) {
      return null;
    }

    let okCount = 0;
    let droppedCount = 0;
    let maxQueue = 0;
    let thermal = false;
    for (const s of this.samples) {
      if (s.decodedOk) okCount++;
      if (s.dropped) droppedCount++;
      if (s.queueDepth > maxQueue) maxQueue = s.queueDepth;
      if (s.thermalThrottle) thermal = true;
    }

    const successRate = okCount / this.samples.length;
    const dropRatio = droppedCount / this.samples.length;
    const prev = { ...this.config };

    if (thermal || successRate < 0.75 || dropRatio > 0.2) {
      // Multiplicative decrease
      this.config.fps = Math.max(this.config.minFps, Math.floor(this.config.fps * 0.75));
      if (this.config.gridCount === 4) this.config.gridCount = 2;
      else if (this.config.gridCount === 2 && dropRatio > 0.3) this.config.gridCount = 1;
      this.config.payloadBytes = Math.max(this.config.minPayloadBytes, this.config.payloadBytes - 128);
    } else if (successRate >= 0.95 && maxQueue <= 1 && dropRatio < 0.05) {
      // Additive increase
      if (this.config.fps < this.config.maxFps) {
        this.config.fps = Math.min(this.config.maxFps, this.config.fps + 1);
      } else if (this.config.payloadBytes < this.config.maxPayloadBytes) {
        this.config.payloadBytes = Math.min(this.config.maxPayloadBytes, this.config.payloadBytes + 64);
      }
    }

    this.samples.length = 0;
    if (
      prev.fps !== this.config.fps ||
      prev.payloadBytes !== this.config.payloadBytes ||
      prev.gridCount !== this.config.gridCount
    ) {
      return { ...this.config };
    }
    return null;
  }
}

export class RateLimiter {
  private windowStart = Date.now();
  private count = 0;

  constructor(private readonly maxPerSecond: number) {}

  allow(): boolean {
    const now = Date.now();
    if (now - this.windowStart >= 1000) {
      this.windowStart = now;
      this.count = 0;
    }
    this.count++;
    return this.count <= this.maxPerSecond;
  }
}
