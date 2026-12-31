export const TRANSFER_STATES = [
  'IDLE',
  'PAIRING',
  'AWAITING_APPROVAL',
  'TRANSFERRING',
  'PAUSED',
  'VERIFYING',
  'COMPLETED',
  'CANCELLED',
  'FAILED',
] as const;

export type TransferState = (typeof TRANSFER_STATES)[number];

const LEGAL_TRANSITIONS: Record<TransferState, ReadonlySet<TransferState>> = {
  IDLE: new Set(['PAIRING', 'AWAITING_APPROVAL', 'TRANSFERRING', 'CANCELLED', 'FAILED']),
  PAIRING: new Set(['AWAITING_APPROVAL', 'CANCELLED', 'FAILED']),
  AWAITING_APPROVAL: new Set(['TRANSFERRING', 'CANCELLED', 'FAILED']),
  TRANSFERRING: new Set(['PAUSED', 'VERIFYING', 'CANCELLED', 'FAILED']),
  PAUSED: new Set(['TRANSFERRING', 'PAIRING', 'CANCELLED', 'FAILED']),
  VERIFYING: new Set(['COMPLETED', 'FAILED', 'CANCELLED', 'PAUSED']),
  COMPLETED: new Set(['IDLE']),
  CANCELLED: new Set(['IDLE']),
  FAILED: new Set(['IDLE', 'PAIRING', 'TRANSFERRING']),
};

export function canTransition(from: TransferState, to: TransferState): boolean {
  return LEGAL_TRANSITIONS[from].has(to);
}

export class InvalidStateTransitionError extends Error {
  public readonly from: TransferState;
  public readonly to: TransferState;
  public readonly code = 'ERR_INVALID_STATE' as const;

  constructor(from: TransferState, to: TransferState) {
    super(`Illegal state transition: ${from} -> ${to}`);
    this.name = 'InvalidStateTransitionError';
    this.from = from;
    this.to = to;
  }
}

export class TransferStateMachine {
  private current: TransferState;
  private readonly listeners = new Set<(state: TransferState, prev: TransferState) => void>();

  constructor(initial: TransferState = 'IDLE') {
    this.current = initial;
  }

  get state(): TransferState {
    return this.current;
  }

  canMoveTo(next: TransferState): boolean {
    return canTransition(this.current, next);
  }

  transition(next: TransferState): TransferState {
    if (next === this.current) {
      return this.current;
    }
    if (!canTransition(this.current, next)) {
      throw new InvalidStateTransitionError(this.current, next);
    }
    const prev = this.current;
    this.current = next;
    for (const listener of this.listeners) {
      listener(next, prev);
    }
    return next;
  }

  subscribe(fn: (state: TransferState, prev: TransferState) => void): () => void {
    this.listeners.add(fn);
    return () => this.listeners.delete(fn);
  }
}
