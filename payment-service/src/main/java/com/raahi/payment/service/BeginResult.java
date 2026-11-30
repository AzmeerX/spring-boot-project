package com.raahi.payment.service;

/**
 * Outcome of reserving an idempotency key.
 *
 * <ul>
 *   <li>{@code NEW} — this request owns the key and must perform the operation.</li>
 *   <li>{@code REPLAY} — the operation already completed; return the stored response.</li>
 *   <li>{@code RESUME} — a previous attempt reserved the key but died before it
 *       completed. Only refunds recover here: the refund row is PENDING and its
 *       provider reference is deterministic, so the call can be retried safely.</li>
 * </ul>
 */
public final class BeginResult {

    public enum Kind {
        NEW,
        REPLAY,
        RESUME
    }

    private final Kind kind;
    private final StoredResponse replay;

    private BeginResult(Kind kind, StoredResponse replay) {
        this.kind = kind;
        this.replay = replay;
    }

    public static BeginResult fresh() {
        return new BeginResult(Kind.NEW, null);
    }

    public static BeginResult replay(StoredResponse response) {
        return new BeginResult(Kind.REPLAY, response);
    }

    public static BeginResult resume() {
        return new BeginResult(Kind.RESUME, null);
    }

    public Kind getKind() {
        return kind;
    }

    public boolean isReplay() {
        return kind == Kind.REPLAY;
    }

    public boolean isResume() {
        return kind == Kind.RESUME;
    }

    public StoredResponse getReplay() {
        return replay;
    }
}
