/* Reconstructed from V4.1 Fix2 with REA and Vineflower.
 * Reference JAR SHA256: 9dc0a25c395909abe77a5752fae3c950549151e8613b6bc893145f6e27ad091f
 * Reconstructed behavior, not the original author's source. */
package com.luka.carplay.routeguidance;

public final class RgiCardFields {
    public static final int CTX_UNKNOWN = 0;
    public static final int CTX_BIGMAP = 1;
    public static final int CTX_SMALLMAP = 2;
    public static final int CTX_CLASSIC_BIG = 3;
    public static final int CTX_CLASSIC_SMALL = 4;
    public static final int CTX_SPORT_BIG = 5;
    public static final int CTX_SPORT_SMALL = 6;
    public static final int CTX_PHONECALL = 7;
    public static final int CTX_STARTUP = 8;
    private static final int F_DIST_MAN = 1;
    private static final int F_DIST_DST = 2;
    private static final int F_ETA = 4;
    private static final int F_TIME_REM = 8;
    private static final int F_STRIP = 16;
    private static final long U32_UNKNOWN = 4294967295L;
    private static final int U16_UNKNOWN = 65535;

    /** Prevent instantiation of the field encoder. Parameters: none. Returns: instance. */
    private RgiCardFields() {}

    /** Choose card context with startup and call priority over layout.
     * Parameters: sport layout, big map, active call, startup state.
     * Returns: one of the CTX_* protocol values.
     */
    public static int context(boolean sport, boolean bigMap, boolean phoneCall, boolean startup) {
        if (startup) return CTX_STARTUP;
        if (phoneCall) return CTX_PHONECALL;
        if (sport) return bigMap ? CTX_SPORT_BIG : CTX_SPORT_SMALL;
        return bigMap ? CTX_CLASSIC_BIG : CTX_CLASSIC_SMALL;
    }

    /** Encode generic map size. Parameter: bigMap. Returns: big/small map context. */
    public static int mapContext(boolean bigMap) {
        return bigMap ? CTX_BIGMAP : CTX_SMALLMAP;
    }

    /** Convert already-localized ETA seconds to minute of day.
     * Parameter: localSeconds, negative when unavailable.
     * Returns: 0..1439, or the unknown u16 sentinel. Does not add a timezone.
     */
    public static int etaMinutesLocal(long localSeconds) {
        if (localSeconds < 0L) return U16_UNKNOWN;
        return (int)(localSeconds / 60L % 1440L);
    }

    /** Publish route fields without a strip icon.
     * Parameters: server, maneuver/destination meters, local ETA seconds,
     * remaining seconds and context. Negative values mean unavailable.
     * Returns: whether the server accepted the fields.
     */
    public static boolean publish(RendererServer server, int maneuverMeters, int destinationMeters,
                                  long localEtaSeconds, long remainingSeconds, int context) {
        return publish(server, maneuverMeters, destinationMeters, localEtaSeconds,
                       remainingSeconds, context, false, 0, 0, 0);
    }

    /** Encode unsigned fields plus an optional strip maneuver.
     * Parameters: server, maneuver/destination meters, local ETA and remaining
     * seconds, context, strip presence, icon, direction and angle.
     * Returns: false if server is absent; otherwise its send result.
     */
    public static boolean publish(RendererServer server, int maneuverMeters, int destinationMeters,
                                  long localEtaSeconds, long remainingSeconds, int context,
                                  boolean strip, int icon, int direction, int angle) {
        if (server == null) return false;
        long maneuver = maneuverMeters >= 0 ? maneuverMeters & U32_UNKNOWN : U32_UNKNOWN;
        long destination = destinationMeters >= 0 ? destinationMeters & U32_UNKNOWN : U32_UNKNOWN;
        int eta = etaMinutesLocal(localEtaSeconds);
        long remaining = remainingSeconds >= 0L ? remainingSeconds & U32_UNKNOWN : U32_UNKNOWN;
        int flags = 0;
        if (maneuverMeters >= 0) flags |= F_DIST_MAN;
        if (destinationMeters >= 0) flags |= F_DIST_DST;
        if (localEtaSeconds >= 0L) flags |= F_ETA;
        if (remainingSeconds >= 0L) flags |= F_TIME_REM;
        if (strip) flags |= F_STRIP;
        return server.sendRgiFields(maneuver, destination, eta, remaining, context, flags,
                                    strip ? icon : 0, strip ? direction : 0, strip ? angle : 0);
    }
}
