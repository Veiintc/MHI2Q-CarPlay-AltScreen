/* Reconstructed from V4.1 Fix2 with REA and Vineflower.
 * Reference JAR SHA256: 9dc0a25c395909abe77a5752fae3c950549151e8613b6bc893145f6e27ad091f
 * Reconstructed behavior, not the original author's source. */
package com.luka.carplay.routeguidance;

/** Infers whether the phone's ETA timestamp already includes the local offset. */
final class EtaClock {
    static final int UNKNOWN = 0, UTC = 1, LOCAL = 2, UNCLEAR = 3;
    static final long TOLERANCE_S = 300L;
    private int verdict = UNKNOWN;
    private long localOffsetS;
    private boolean verdictChanged;

    /** Forget inference for a new route/session. Parameters: none. Returns: no value. */
    void reset() { verdict = UNKNOWN; localOffsetS = 0L; verdictChanged = false; }

    /** Read the inference. Parameters: none. @return UNKNOWN, UTC, LOCAL or UNCLEAR */
    int verdict() { return verdict; }

    /** Describe an inference for diagnostics. @param value inference code
     * @return stable lowercase diagnostic name
     */
    static String name(int value) {
        switch (value) {
            case UTC: return "utc";
            case LOCAL: return "local";
            case UNCLEAR: return "unclear";
            default: return "unknown";
        }
    }

    /** Consume the inference-change latch. Parameters: none. @return prior latch state */
    boolean takeVerdictChanged() {
        boolean changed = verdictChanged; verdictChanged = false; return changed;
    }

    /** Normalize phone ETA to UTC when arrival and remaining duration identify
     * a local timestamp within the five-minute tolerance.
     * @param arrival phone ETA in epoch seconds, negative for unknown
     * @param remaining remaining route duration in seconds, negative for unknown
     * @param now current UTC epoch seconds
     * @param offset current local UTC offset in seconds, including DST
     * @return normalized UTC ETA, or the unchanged value when inference is uncertain
     */
    int resolve(int arrival, long remaining, long now, long offset) {
        if (arrival < 0) return arrival;
        if (remaining >= 0L && offset != 0L) {
            long difference = (long)arrival - (now + remaining);
            if (Math.abs(difference - offset) <= TOLERANCE_S) {
                localOffsetS = offset; setVerdict(LOCAL);
            } else if (Math.abs(difference) <= TOLERANCE_S) setVerdict(UTC);
            else if (verdict == UNKNOWN) setVerdict(UNCLEAR);
        }
        return verdict == LOCAL ? (int)(arrival - localOffsetS) : arrival;
    }

    /** Record a changed inference. @param value new inference code
     * Returns: no value; sets the one-shot diagnostic latch on a change.
     */
    private void setVerdict(int value) {
        if (value != verdict) { verdict = value; verdictChanged = true; }
    }
}
