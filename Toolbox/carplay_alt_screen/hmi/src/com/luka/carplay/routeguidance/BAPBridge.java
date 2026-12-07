/*
 * CarPlay Route Guidance - BAP Bridge
 *
 * Translates route guidance state to BAP protocol calls via AppConnectorNavi,
 * and drives maneuver_render via TCP for LVDS video rendering.
 *
 * BAP path: ManeuverDescriptor, distance, street, lane guidance, ETA -> VC/HUD navigation data.
 * maneuver_render path: CMD_MANEUVER over TCP -> maneuver_render EGL/GLES2 -> video encoder -> MOST -> VC LVDS.
 *
 *
 * Copyright (c) 2026 LuKa (@LuKa_dev)
 */
package com.luka.carplay.routeguidance;

import com.luka.carplay.cluster.ClusterLayerController;
import com.luka.carplay.cluster.ClusterStateController;
import com.luka.carplay.core.ScreenModule;
import com.luka.carplay.core.ScreenNavStatusGate;
import com.luka.carplay.framework.CrashTrace;
import com.luka.carplay.framework.StateFile;
import com.luka.carplay.settings.CarPlayMenuConfig;
import de.audi.tghu.navi.app.cluster.BAPDistanceFormatter.BAPDistance;
import de.audi.tghu.navi.app.routeguidance.IRouteManager;
import de.audi.tghu.navi.app.util.Util;
import java.util.GregorianCalendar;
import org.dsi.ifc.navigation.Route;

import com.luka.carplay.CarPlayHook;
import com.luka.carplay.framework.Log;
import de.audi.atip.base.IFrameworkAccess;
import de.audi.atip.interapp.combi.bap.navi.CombiBAPServiceNavi;
import de.audi.atip.interapp.combi.bap.navi.data.CombiBAPDestinationInfo;
import de.audi.atip.interapp.combi.bap.navi.data.CombiBAPNaviDestination;
import de.audi.atip.interapp.combi.bap.navi.data.CombiBAPNaviLaneGuidanceData;
import de.audi.atip.interapp.combi.bap.navi.data.CombiBAPNaviManeuverDescriptor;
import de.audi.atip.log.LogChannel;
import de.audi.atip.metrics.DateMetric;
import de.audi.atip.metrics.Distance;
import de.audi.tghu.navi.app.Navigation;
import de.audi.tghu.navi.app.cluster.BAPDistanceFormatter;
import de.audi.tghu.navi.app.cluster.ClusterService;
import de.audi.tghu.navi.app.cluster.ClusterViewMode;
import de.audi.tghu.navi.app.cluster.KOMOService;
import de.audi.tghu.navi.app.command.DSIResponseContainer;

public class BAPBridge {

    private static final String TAG = "BAPBridge";
    /* RGType sent to cluster: 0=RGI (BAP ManeuverDescriptor icons for HUD).
     * FPK has rgType=4 hardcoded in CombiBAPListener -- our BAP rgType=0 is for the
     * AppConnectorNavi FSG sync flow, not for view mode selection. */
    private static final int ACTIVE_RGTYPE = 0;  /* RGI -- BAP icons. maneuver_render handles LVDS video. */

    /* ExitView variants (BAP spec FctID 49).  EU/NAR are used by
     * sendExitView() which toggles between them to defeat AppConnectorNavi's
     * sendStatusIfChanged dedup; exitViewNum=0 makes the variant cosmetic.
     * ROW/ASIA kept for protocol parity even though they're not currently
     * selected -- if regional variant logic returns, the codes are here. */
    private static final int EXITVIEW_EU = 0;
    private static final int EXITVIEW_NAR = 1;

    /*
     * Fixed maneuver thresholds (meters).
     * These are intentionally static (no speed/time conversion at runtime).
     */
    private static final int CITY_PREPARE_THRESHOLD_M = ManeuverDistancePolicy.CITY_METERS;
    private static final int HIGHWAY_PREPARE_THRESHOLD_M = ManeuverDistancePolicy.LONG_STEP_METERS;
    private static final int HIGHWAY_STEP_THRESHOLD_M = ManeuverDistancePolicy.LONG_STEP_BOUNDARY_METERS;
    private static final int BARGRAPH_ACTION_PERCENT_OF_PREPARE = 15;
    private static final int BARGRAPH_BLINK_PERCENT = 20;
    private static final int ACTION_BLINK_INTERVAL_MS = 600;

    private CombiBAPServiceNavi appConnectorNavi;
    private final BAPDistanceFormatter distanceFormatter =
        new BAPDistanceFormatter(new SilentLogChannel());

    private boolean initialized = false;
    /* NO RGI install (state/rgi.disabled): fixed for this bridge's lifetime. Only the
     * route-text line (FctID 19/20) is written; no renderer, no RG status/maneuver/lane
     * data, no rgActive overlay, no KOMO fields, and stock keeps FctID 21/22/46. */
    private boolean textOnly;
    /* Set only after the complete synchronous BAP start sequence has returned successfully.
     * RouteGuidance combines this with renderer FRAME_READY before exposing context 80. */
    private volatile boolean bapSessionStarted = false;
    private static final String ROUTE_TEXT_PENDING = "\u2026";
    private static final String ROUTE_SIGN_OPEN = "\u2039";
    private static final String ROUTE_SIGN_CLOSE = "\u203A";
    private static final String ROUTE_TURN_PREFIX = "\u25CF "; // filled circle + space
    /* U+25CC DOTTED CIRCLE, not a combining mark or an emoji sequence.
     * Present in VC's supplementary fonts; on-unit fallback still needs testing. */
    private static final String ROUTE_TIME_PREFIX = "\u25CC ";

    /* CarPlay owns FctID 19/20/21/22/46 for the whole active RGI interval. */
    private String latchedPositionText = "";
    private String positionPrefix = "", positionSuffix = "";
    private final CurrentPositionScroll positionScroll = new CurrentPositionScroll();
    private String lastPositionSent;
    private boolean positionRestart = true;
    private boolean positionSendFailed;
    private boolean positionScrollChanged;
    private int positionManeuverIndex = -1, positionManeuverVersion = -1;
    private long positionRouteGeneration = -1L;
    private boolean routeTextPublished = false;
    /* User-selectable route-info representation. View changes always reset it
     * to 0; only the serialized RouteGuidance presentation worker mutates it. */
    private int infoPhase = 0;
    /* Explicit output caches allow View/OK to repaint immediately without
     * waiting for another iOS RGI delta. */
    private long lastEtaSeconds = -1L;
    private long lastTimeRemainingSeconds = -1L;
    private long lastTimeRemainingSampleSeconds = -1L;
    private int lastDistanceToDestinationM = -1;

    /* Distance policy controls both HUD descriptors and the GPU arrow. */
    private boolean inApproachZone = false;
    private boolean showRealManeuver = false;
    private String lastManeuverMappingDiagnostic;
    private boolean startupFramePending = true;
    public static void retryKomoCleanup() { LowerBarKomo.retryCleanup(); }
    private final LowerBarKomo lowerBarKomo = new LowerBarKomo();
    /* Track the primary maneuver's slot identity so we know when iOS
     * actually swapped the head of the list vs. just reordered/extended it.
     * mVer changes when the C hook reassigns a slot to a new iAP2 index. */
    private int lastFirstManeuverIdx = -1;
    private int lastFirstManeuverVer = -1;
    private long lastFirstRouteGeneration = -1L;
    /* Call-for-action blink phase: true=100%, false=0% */
    private boolean actionBlinkFull = true;
    private final Object distanceToManeuverLock = new Object();
    private boolean hasLastDistM = false;
    private int lastDistM = 0;
    private boolean lastBarOn = false;
    private int lastBar = 0;
    private int lastProgressState = RendererServer.PROGRESS_OFF;
    private Thread actionBlinkThread;
    private boolean actionBlinkThreadRunning = false;
    /* Monotonically increases on every start/stop.  Each spawned blink
     * thread captures the value at start time; on every iteration it
     * re-checks against the current counter and exits if a newer
     * generation has been allocated.  This guarantees a stale thread
     * (e.g., one we couldn't join in time) cannot survive into a new
     * approach-zone cycle and double up the bargraph blink. */
    private int actionBlinkGeneration = 0;
    private int blinkDistM = -1;
    private int blinkBargraphDenominatorM = -1;
    private boolean blinkArmed = false;
    private int exitViewNum = 0;
    /*
     * FSG sync(1) fix: AppConnectorNavi uses sendStatusIfChanged internally.
     * If exitView variant+num is unchanged, FctID 49 is not sent, sync(1) for
     * {23,18,49} never closes, and ManeuverDescriptor updates are silently
     * dropped.  Toggling the variant forces a "change" on every descriptor send.
     * Since exitViewNum=0 (no exit view), the variant is cosmetically irrelevant.
     */
    private int exitViewSendCount = 0;
    /* REPLACE: true from CarPlay connect (engageTakeover) to disconnect (disengageTakeover);
     * keeps onShutdown from reopening the RG gate when CarPlay nav merely ends mid-session. */
    private volatile boolean takeoverEngaged = false;
    private boolean nativeStopAttempted = false;
    /* Our rgActive forge is an overlay on shared HMI state, not our own flag: the whole
     * navigation app reads DSIResponseContainer.isRgActive() (StartRouteGuidanceSequences,
     * RgStopGuidanceGeneralCommand, RGStartGuidanceCalculatedRoute, ClusterViewMode ...).
     * Remember what the DSI last reported so releasing the overlay restores that value
     * instead of guessing -- a stale forged "true" sends the stock "start route guidance"
     * sequence down the add-stopover/replace-destination-on-active-route branch of a route
     * the nav core no longer guides, and it aborts on every attempt until the next reboot. */
    /* A route-absent result is definite for connect-time takeover, but a stock route may
     * still be started later in the same CarPlay session.  Re-check that result once when
     * CarPlay RGI itself activates; a successfully issued stop remains session-final. */
    private boolean nativeStopWasRouteAbsent = false;
    private boolean nativeAbortIssued = false;
    private int nativeStopLogState = -1;

    private ClusterService csRef;
    private KOMOService komoService;
    private long lastClusterAccessWarning;
    private RendererServer rendererClient;
    private volatile PresentationListener presentationListener;

    /** Non-blocking edge used by RouteGuidance's presentation worker. */
    public interface PresentationListener {
        void onPresentationStateChanged(String reason);
    }

    public void setPresentationListener(PresentationListener listener) {
        presentationListener = listener;
    }

    private void notifyPresentationStateChanged(String reason) {
        PresentationListener l = presentationListener;
        if (l == null) return;
        try { l.onPresentationStateChanged(reason); }
        catch (Throwable t) { Log.w(TAG, "presentation listener failed: " + t); }
    }

    private static final class SilentLogChannel extends LogChannel {
        public void log(int level, String pattern,
                        Object a, Object b, Object c, Object d,
                        long l1, long l2, long l3, int flags, Throwable t) {
            /* no-op */
        }
        public void log(int level, int messageId,
                        Object a, Object b, Object c, Object d,
                        long l1, long l2, long l3, int flags, Throwable t) {
            /* no-op */
        }
    }

    private static final class FormattedDistance {
        final int value;
        final int unit;

        FormattedDistance(int value, int unit) {
            this.value = value;
            this.unit = unit;
        }
    }

    private synchronized void resetActionBlinkState() {
        actionBlinkFull = true;
        blinkDistM = -1;
        blinkBargraphDenominatorM = -1;
        blinkArmed = false;
    }

    private synchronized void updateActionBlinkContext(boolean armed, int distM, int bargraphDenominatorM) {
        blinkArmed = armed;
        blinkDistM = distM;
        blinkBargraphDenominatorM = bargraphDenominatorM;
        if (!armed || distM <= 0 || bargraphDenominatorM <= 0 || distM > bargraphDenominatorM) {
            actionBlinkFull = true;
        }
    }


    private void startActionBlinkThread() {
        final int myGen;
        synchronized (this) {
            if (actionBlinkThreadRunning) return;
            actionBlinkThreadRunning = true;
            myGen = ++actionBlinkGeneration;
            actionBlinkThread = new Thread(new Runnable() {
                public void run() {
                    actionBlinkLoop(myGen);
                }
            }, "BAPActionBlink");
            actionBlinkThread.setDaemon(true);
            actionBlinkThread.start();
        }
    }

    private void stopActionBlinkThread() {
        Thread t;
        synchronized (this) {
            if (!actionBlinkThreadRunning) return;
            actionBlinkThreadRunning = false;
            /* Bump generation immediately so any wakeup of the old thread
             * (even after this method returns without successful join)
             * sees a stale generation and exits cleanly. */
            ++actionBlinkGeneration;
            t = actionBlinkThread;
            actionBlinkThread = null;
            resetActionBlinkState();
        }
        if (t != null) {
            t.interrupt();
            try { t.join(500); } catch (InterruptedException e) { /* ignore */ }
            if (t.isAlive()) {
                /* Thread didn't honor interrupt within 500 ms.  Generation
                 * bump above guarantees it can't actually mutate state
                 * after waking up, so this is a soft warning, not a leak
                 * of behavior. */
                Log.w(TAG, "Blink thread still alive after join(500); orphaned by generation bump");
            }
        }
    }

    private void actionBlinkLoop(int myGen) {
        while (true) {
            try {
                Thread.sleep(ACTION_BLINK_INTERVAL_MS);
            } catch (InterruptedException e) {
                /* loop continues; stop is signaled inside sendActionBlinkTick
                 * via generation check */
            }
            /* Authoritative generation + state check happens atomically
             * inside sendActionBlinkTick(myGen) under synchronized(this).
             * No outer unsynchronized check — reading non-volatile fields
             * here could see stale values and prematurely kill a live
             * thread.  When stop is requested, sendActionBlinkTick will
             * observe the new generation and return; we still return
             * here because we want to exit the loop too. */
            if (!sendActionBlinkTick(myGen)) {
                return;
            }
        }
    }

    /**
     * Emit one blink tick for the calling thread's generation.  Returns
     * true if the loop should continue, false if this thread is now an
     * orphan (generation bumped) and should exit.
     *
     * Generation check + state read + send are all inside one
     * synchronized(this) block, mutually exclusive with start/stop and
     * resetActionBlinkState().  No way for an orphan thread to send a
     * tick using a fresh generation's state.
     */
    private boolean sendActionBlinkTick(int myGen) {
        synchronized (this) {
            if (myGen != actionBlinkGeneration) return false;
            if (!blinkArmed || blinkDistM <= 0 || blinkBargraphDenominatorM <= 0
                    || blinkDistM > blinkBargraphDenominatorM) return true;
            int linBargraph = (blinkDistM * 100) / blinkBargraphDenominatorM;
            if (linBargraph < 0) linBargraph = 0;
            if (linBargraph > 100) linBargraph = 100;
            if (linBargraph >= BARGRAPH_BLINK_PERCENT) {
                actionBlinkFull = true;
                return true;
            }
            int bargraph = actionBlinkFull ? 100 : 0;
            actionBlinkFull = !actionBlinkFull;

            try {
                sendDistanceToManeuverRaw(blinkDistM, true, bargraph,
                    bargraph==100 ? RendererServer.PROGRESS_BLINK_HIGH : RendererServer.PROGRESS_BLINK_LOW);
            } catch (Exception e) {
                Log.e(TAG, "Action blink tick failed", e);
            }
        }
        return true;
    }

    /**
     * Send distance to maneuver through AppConnectorNavi using native formatter rules.
     */
    private void sendDistanceToManeuverRaw(int meters, boolean bargraphOn, int bargraph) throws Exception {
        sendDistanceToManeuverRaw(meters,bargraphOn,bargraph,
            bargraphOn ? RendererServer.PROGRESS_FILL : RendererServer.PROGRESS_OFF);
    }

    /* Serialize snapshot + BAP emission + VC enqueue with the action-blink worker.
     * Lock order stays this -> distanceToManeuverLock -> renderer queue. */
    private synchronized void sendDistanceToManeuverRaw(int meters, boolean bargraphOn, int bargraph,
                                           int progressState) throws Exception {
        if(meters<=0 || !bargraphOn) progressState=RendererServer.PROGRESS_OFF;
        synchronized (distanceToManeuverLock) {
            if (meters > 0) {
                hasLastDistM = true;
                lastDistM = meters;
                lastBarOn = bargraphOn;
                lastBar = bargraph;
                lastProgressState = progressState;
            } else {
                hasLastDistM = false;
                lastDistM = 0;
                lastBarOn = false;
                lastBar = 0;
            }
        }

        if (meters <= 0) {
            bargraphOn = false;
            bargraph = 0;
        }

        FormattedDistance fd = formatDistanceToTurn(meters);
        appConnectorNavi.updateDistanceToNextManeuver(fd.value, fd.unit, bargraphOn, bargraph);
        /* BAP confirmed emitted → push same state to renderer so HUD bar
         * flips at the same moment as VC.  Derive renderer level/mode from
         * the BAP parameters directly — no shared mutable, no race. */
        if (rendererClient != null && customRendererStarted && !rendererManeuverPending) {
            try {
                int crLevel = bargraphOn ? (bargraph * 16) / 100 : 0;
                if (crLevel > 16) crLevel = 16;
                int crMode = bargraphOn ? 1 : 0;
                noteRendererSendResult(rendererClient.sendProgress(crLevel, crMode, progressState));
            } catch (Throwable t) {
                noteRendererSendResult(false);
                /* BAP already sent; renderer will resync on next tick */
            }
        }
    }

    /** Replay the same HUD phase atomically; a blink tick cannot overtake the cache read. */
    private synchronized void replayDistanceToManeuver() throws Exception {
        boolean haveCached;
        int cachedDistM;
        boolean cachedBarOn;
        int cachedBar;
        int cachedProgress;
        synchronized (distanceToManeuverLock) {
            haveCached = hasLastDistM;
            cachedDistM = lastDistM;
            cachedBarOn = lastBarOn;
            cachedBar = lastBar;
            cachedProgress = lastProgressState;
        }
        if (haveCached) {
            sendDistanceToManeuverRaw(cachedDistM, cachedBarOn, cachedBar, cachedProgress);
        } else {
            sendDistanceToManeuverRaw(0, false, 0);
        }
    }

    private void sendDistanceToDestinationRaw(int meters, boolean isStopOver) {
        FormattedDistance fd = formatDistanceToDestination(meters);
        appConnectorNavi.updateDistanceToDestination(fd.value, fd.unit, isStopOver);
    }

    private FormattedDistance formatDistanceToTurn(int meters) {
        if (meters <= 0) return new FormattedDistance(-1, 0);
        try {
            boolean metric = isMetricDistanceUnits();
            BAPDistanceFormatter.BAPDistance d = distanceFormatter.formatDistanceToTurn(meters, metric);
            return new FormattedDistance(d.getValue(), d.getUnit());
        } catch (Throwable t) {
            Log.w(TAG, "formatDistanceToTurn failed, using invalid distance: " + t.getMessage());
            return new FormattedDistance(-1, 0);
        }
    }

    private FormattedDistance formatDistanceToDestination(int meters) {
        if (meters <= 0) return new FormattedDistance(-1, 0);
        try {
            boolean metric = isMetricDistanceUnits();
            BAPDistanceFormatter.BAPDistance d = distanceFormatter.formatDistanceToDestination(meters, metric);
            return new FormattedDistance(d.getValue(), d.getUnit());
        } catch (Throwable t) {
            Log.w(TAG, "formatDistanceToDestination failed, using invalid distance: " + t.getMessage());
            return new FormattedDistance(-1, 0);
        }
    }

    private static final boolean[] preferenceFallbackLogged = new boolean[3];
    private static void preferenceFallback(int item, String name) {
        if (preferenceFallbackLogged[item]) return;
        preferenceFallbackLogged[item] = true;
        try { Log.w(TAG, "HU " + name + " unavailable; using fallback"); } catch (Throwable ignored) { }
    }

    private static boolean isMetricDistanceUnits() {
        try {
            int unit = Distance.getSystemUnit();
            return unit == Distance.KM || unit == Distance.METERS || unit == Distance.NONE;
        } catch (Throwable t) {
            preferenceFallback(0, "distance units");
            return true;
        }
    }



    /* ============================================================
     * Initialization
     * ============================================================ */

    public boolean init(Object naviService) { return init(naviService, false); }
    /** V4.1 reconstructed init behavior.
     * Parameters: Object,boolean. Returns: as declared; void methods update module state.
     */
public boolean init(Object var1, boolean var2) {
      if (this.initialized) {
         return true;
      } else {
         try {
            if (!(var1 instanceof CombiBAPServiceNavi)) {
               String var3 = var1 != null ? var1.getClass().getName() : "null";
               Log.e("BAPBridge", "Init failed: service is not CombiBAPServiceNavi (" + var3 + ")");
               return false;
            } else {
               this.appConnectorNavi = new TracedNaviService((CombiBAPServiceNavi)var1);
               this.textOnly = var2;
               CrashTrace.step("BAP_INIT textOnly=" + this.textOnly + " service=" + var1.getClass().getName());
               this.initialized = true;
               Log.i("BAPBridge", "Initialized successfully (AppConnectorNavi only): " + var1.getClass().getName());
               Log.i(
                  "BAPBridge",
                  "ROUTE_OUTPUT="
                     + (this.textOnly ? "LOWER_BAR_TEXT_ONLY" : "LOWER_BAR_AND_RGI")
                     + " lower_bar_eta=ROAD_SUFFIX renderer="
                     + (this.textOnly ? "DISABLED" : "ENABLED")
               );
               return true;
            }
         } catch (Exception var4) {
            Log.e("BAPBridge", "Init failed", var4);
            return false;
         }
      }
   }


    /**
     * Reach into the HMI Navigation singleton and command native nav
     * (running in AppStartATF) to cancel its current route guidance.
     * Necessary before we set blockRouteGuidance=true: once the gate is
     * closed, native nav's own cancel BAP messages are also dropped, so
     * the user can't dismiss it from the cluster.
     *
     * Path verified against decompiled MU1316 lsd.jar:
     *   Navigation.getInstance().getRouteManager() -> IRouteManager
     *   IRouteManager extends IStartGuidanceManager -> stopRouteGuidance()
     *   RouteManager.stopRouteGuidance() builds and executes the
     *   "stop route guidance" CommandList that walks every component down
     *   (BAP RG state off, route data cleared, KOMO disabled, etc).
     */
    private void logNativeStopEdge(int state, String message, boolean warning) {
        if (nativeStopLogState == state) return;
        nativeStopLogState = state;
        if (warning) Log.w(TAG, message);
        else Log.i(TAG, message);
    }

    /** @return true only after RouteManager supplied a definite result.  A null singleton,
     *  null RouteManager or transient exception is PENDING and must be retried by startRetry. */
    private boolean tryStopNativeNavigation() {
        /* Always issue the cluster-side abort signal first — at minimum it
         * resets cluster UI state even if RouteManager is unavailable. */
        if (!nativeAbortIssued && csRef != null) {
            try {
                csRef.setRouteGuidanceAborted();
                nativeAbortIssued = true;
                Log.i(TAG, "Pre-gate: csRef.setRouteGuidanceAborted() ok");
            } catch (Throwable t) {
                Log.w(TAG, "Pre-gate: setRouteGuidanceAborted: " + t.getMessage());
            }
        }

        try {
            de.audi.tghu.navi.app.Navigation navi =
                de.audi.tghu.navi.app.Navigation.getInstance();
            if (navi == null) {
                nativeStopWasRouteAbsent = false;
                logNativeStopEdge(1,
                    "Pre-gate: PENDING — Navigation.getInstance() is null", true);
                return false;
            }
            de.audi.tghu.navi.app.routeguidance.IRouteManager rm = navi.getRouteManager();
            if (rm == null) {
                nativeStopWasRouteAbsent = false;
                logNativeStopEdge(2,
                    "Pre-gate: PENDING — RouteManager is null", true);
                return false;
            }
            /* Skip work if no active route — stopRouteGuidance() is a heavy
             * CommandList walk; harmless on idle but spammy in the log. */
            org.dsi.ifc.navigation.Route route = rm.getRoute();
            if (route == null) {
                nativeStopWasRouteAbsent = true;
                logNativeStopEdge(3,
                    "Pre-gate: DONE — native route already absent", false);
                return true;
            }
            rm.stopRouteGuidance();
            nativeStopWasRouteAbsent = false;
            logNativeStopEdge(4,
                "Pre-gate: DONE — RouteManager.stopRouteGuidance() issued", false);
            return true;
        } catch (Throwable t) {
            nativeStopWasRouteAbsent = false;
            logNativeStopEdge(5, "Pre-gate: PENDING — stopRouteGuidance failed: "
                    + t.getClass().getName() + ": " + t.getMessage(), true);
            return false;
        }
    }

    /**
     * Get ClusterService via Navigation singleton and install native BAP gate.
     * Non-fatal - if this fails, native RG stream won't be blocked.
     */
    private void initClusterAccess() {
        // Text-only never touches ClusterService state (KOMO, rgActive, gfx).
        if (textOnly) return;
        try {
            Navigation navi = Navigation.getInstance();
            if (navi == null) {
                clusterAccessWarning("ClusterAccess: Navigation.getInstance() returned null");
                return;
            }
            ClusterService cs = navi.getClusterService();
            if (cs == null) {
                clusterAccessWarning("ClusterAccess: ClusterService is null");
                return;
            }
            KOMOService nextKomo = cs.getKomoService();
            lowerBarKomo.retry(cs);
            if (cs == this.csRef && nextKomo == this.komoService) return;
            if (this.csRef != null && cs != this.csRef) {
                try { lowerBarKomo.clearForRebind(this.csRef); }
                catch (Throwable t) { clusterAccessWarning("old KOMO clear failed: " + t); }
                try { forceClusterRouteInfoState(false); }
                finally {
                    try { NativeRouteStateOverlay.releaseCurrent(); }
                    catch (Throwable t) { clusterAccessWarning("old native state restore failed: " + t); }
                }
            }
            if (this.csRef != null) forceGfxAvailable(false);
            this.csRef = cs;
            this.komoService = nextKomo;
            if (bapSessionStarted) lowerBarKomo.replay(cs);
            if (this.komoService != null) {
                Log.i(TAG, "KOMO service acquired");
            } else {
                clusterAccessWarning("KOMO service is null; lazy reacquire remains enabled");
            }

            Log.i(TAG, "ClusterAccess init OK");
            if (bapSessionStarted) {
                forceClusterRouteInfoState(true);
                forceGfxAvailable(customRendererStarted);
            }
        } catch (Throwable e) {
            clusterAccessWarning("ClusterAccess setup failed: " + e.getMessage());
        }
    }

    private void clusterAccessWarning(String message) {
        long now = System.currentTimeMillis();
        if (lastClusterAccessWarning == 0 || now < lastClusterAccessWarning
                || now - lastClusterAccessWarning >= 10000L) {
            lastClusterAccessWarning = now;
            Log.w(TAG, message);
        }
    }

    public void refreshClusterAccess() { initClusterAccess(); }

    /**
     * Force cluster acceptance flags so VC accepts RGI BAP messages.
     */
    private void forceClusterRouteInfoState(boolean active) {
        if (csRef == null) return;

        try {
            DSIResponseContainer container = csRef.getDSIResponseContainer();
            NativeRouteStateOverlay.apply(container, active);
        } catch (Throwable e) {
            Log.w(TAG, "native route-state overlay failed: " + e);
        }

        if (active) {
            try { csRef.updateRGIString(new short[]{1}); }
            catch (Exception e) { Log.w(TAG, "force rgiValid=true failed: " + e.getMessage()); }
        } else {
            try { csRef.updateRGIString(null); }
            catch (Exception e) { Log.w(TAG, "force rgiValid=false failed: " + e.getMessage()); }
        }

        try { csRef.triggerRefreshRGIValid(); }
        catch (Exception e) { Log.w(TAG, "refreshRGIValid failed: " + e.getMessage()); }
    }


    /* ============================================================
     * REPLACE-mode takeover (connect-time, session-long)
     * ============================================================ */

    /** REPLACE: on CarPlay CONNECT (not just when CarPlay navigates), cancel any in-flight
     *  stock route guidance and shut the native RG BAP gate for the whole session, so the
     *  cluster never shows the stock navigator's RG.  Our own maneuvers ride appConnectorNavi
     *  (raw OSGi, never gated), so they are unaffected.  Idempotent.
     *  If ClusterService isn't up yet the gate install no-ops here; onStart() re-tries
     *  the lazy init when CarPlay nav begins — the connect-time CANCEL still fires via the
     *  Navigation singleton regardless. */
    /** @return true once the native RG gate is actually installed+shut; false if ClusterService
     *  isn't up yet so the caller (RgdModule) keeps retrying — otherwise a connected session with
     *  no CarPlay navigation would run with stock RG never blocked. */
    public boolean engageTakeover() {
        if (!initialized) return false;
        try {
            takeoverEngaged = true;
            initClusterAccess();
            if (!nativeStopAttempted) {
                nativeStopAttempted = tryStopNativeNavigation();
            }
            if (!nativeStopAttempted) return false;
            if (com.luka.carplay.core.ScreenNavStatusGate.setRouteGuidanceBlocked(true)) {
                Log.i(TAG, "REPLACE: takeover engaged (stock nav cancelled, RG gate shut)");
                return true;
            }
            return false;
        } catch (Throwable t) {
            Log.w(TAG, "engageTakeover failed: " + t);
            return false;
        }
    }

    /** REPLACE: on disconnect, reopen the native RG gate so stock nav works normally again. */
    public void disengageTakeover() {
        try {
            takeoverEngaged = false;
            /* Last chance to hand the container back its DSI value: onShutdown may never have
             * run (CarPlay yanked without a route ever starting), and a leaked forge outlives
             * the phone -- native route guidance then aborts until the head unit reboots. */
            forceClusterRouteInfoState(false);
            nativeStopAttempted = false;
            nativeStopWasRouteAbsent = false;
            nativeAbortIssued = false;
            nativeStopLogState = -1;
            com.luka.carplay.core.ScreenNavStatusGate.setRouteGuidanceBlocked(false);
            Log.i(TAG, "REPLACE: takeover disengaged (stock RG gate reopened)");
        } catch (Throwable t) { /* ignore */ }
    }
    /** V4.1 reconstructed onStart behavior.
     * Parameters: none. Returns: as declared; void methods update module state.
     */
public boolean onStart() {
      if (!this.initialized) {
         return false;
      } else {
         try {
            this.bapSessionStarted = false;
            this.startupFramePending = true;
            this.showRealManeuver = false;
            this.rendererRealManeuver = false;
            this.lastManeuverRaw = "";
            this.clearPositionScroll();
            this.inApproachZone = false;
            this.latchedPositionText = "";
            this.routeTextPublished = false;
            this.infoPhase = 0;
            this.lastEtaSeconds = -1L;
            this.lastTimeRemainingSeconds = -1L;
            this.lastTimeRemainingSampleSeconds = -1L;
            this.lastDistanceToDestinationM = -1;
            this.lastFirstManeuverIdx = -1;
            this.lastFirstManeuverVer = -1;
            this.lastFirstRouteGeneration = -1L;
            this.resetActionBlinkState();
            synchronized (this.distanceToManeuverLock) {
               this.hasLastDistM = false;
               this.lastDistM = 0;
               this.lastBarOn = false;
               this.lastBar = 0;
            }

            CrashTrace.step("BAP_START textOnly=" + this.textOnly);
            if (this.textOnly) {
               CrashTrace.step("BAP_START gate-policy begin");
               ScreenNavStatusGate.setCurrentPositionInfoBlocked(true, true);
               CrashTrace.step("BAP_START gate-policy end");
               this.bapSessionStarted = true;

               try {
                  this.appConnectorNavi.updateTurnToInfo("", "");
                  this.appConnectorNavi.updateCurrentPositionInfo("…");
               } catch (Throwable var3) {
                  Log.w("BAPBridge", "BAP FctID 19/20 text-only startup failed: " + var3);
               }

               Log.i("BAPBridge", "Started (LOWER_BAR_TEXT_ONLY fct=19 rg_status=UNCHANGED renderer=DISABLED)");
               return true;
            } else {
               this.initClusterAccess();
               if (!this.nativeStopAttempted || this.nativeStopWasRouteAbsent) {
                  this.nativeStopAttempted = this.tryStopNativeNavigation();
                  if (!this.nativeStopAttempted) {
                     return false;
                  }
               }

               ScreenNavStatusGate.setCurrentPositionInfoBlocked(true);
               ScreenNavStatusGate.setRouteGuidanceBlocked(true);
               this.startCustomRenderer();
               this.forceClusterRouteInfoState(true);
               this.computeOemManeuverSuppressed();
               if (this.oemManeuverSuppressed) {
                  Log.w("BAPBridge", "OEM popup suppression: RGStatus/ActiveRGType NOT asserted (VC KDK window kept closed; arrow independent of FctID44)");

                  try {
                     this.appConnectorNavi.updateManeuverState(0);
                  } catch (Throwable var5) {
                  }
               } else {
                  this.appConnectorNavi.updateRGStatus(1);
                  this.appConnectorNavi.updateActiveRGType(0);
                  this.sendFollowStreet();
                  this.sendDistanceToManeuverRaw(0, false, 0);
                  this.sendExitView();
               }

               Log.i("BAPBridge", "Started (rgType=0, cr=" + this.customRendererStarted + ")");
               this.bapSessionStarted = true;

               try {
                  this.appConnectorNavi.updateTurnToInfo("", "");
                  this.appConnectorNavi.updateCurrentPositionInfo("…");
               } catch (Throwable var4) {
                  Log.w("BAPBridge", "BAP FctID 19/20 startup fallback failed: " + var4);
               }

               return true;
            }
         } catch (Throwable var7) {
            this.bapSessionStarted = false;
            this.clearPositionScroll();
            this.rollbackFailedStart();
            Log.e("BAPBridge", "onStart error: " + var7.getClass().getName() + ": " + var7.getMessage());
            return false;
         }
      }
   }


    /** Undo every externally visible stage of a partially completed onStart().  CarPlayApp and
     * RouteGuidance are allowed to retry, so leaving RGStatus=1, gfxAvailable, or a half-owned
     * renderer here would make the retry non-idempotent.  The session-long native-RG gate remains
     * shut; engageTakeover/disengageTakeover own that independently. */
    private void rollbackFailedStart() {
        clearPositionScroll();
        try { appConnectorNavi.updateRGStatus(0); } catch (Throwable t) { }
        try { appConnectorNavi.updateActiveRGType(0); } catch (Throwable t) { }
        try { sendNoSymbol(); } catch (Throwable t) { }
        try { sendDistanceToManeuverRaw(0, false, 0); } catch (Throwable t) { }
        try { sendExitView(); } catch (Throwable t) { }
        try { appConnectorNavi.updateManeuverState(0); } catch (Throwable t) { }
        try { appConnectorNavi.updateTurnToInfo("", ""); } catch (Throwable t) { }
        try { appConnectorNavi.updateCurrentPositionInfo(""); } catch (Throwable t) { }
        try { stopCustomRenderer(false); } catch (Throwable t) { }
        /* Release the rgActive overlay here, not inside stopCustomRenderer: a throw in the
         * renderer teardown must not leave shared HMI state forged. */
        forceClusterRouteInfoState(false);
        forceGfxAvailable(false);
        bapSessionStarted = false;
        rendererPrimed = false;
        crConsecutiveSendFailures = 0;
        /* Release FctIDs 19/20 only after our cleanup transaction has completed,
         * so stock cannot overwrite route text in the middle of rollback. */
        com.luka.carplay.core.ScreenNavStatusGate.setCurrentPositionInfoBlocked(false);
        Log.w(TAG, "onStart rollback complete");
    }

    public void onStop() {
        if (!initialized) return;

        try {
            bapSessionStarted = false;
            clearPositionScroll();
            /* Lightweight stop — reset internal state only.
             * No BAP teardown, no renderer kill. iOS sends transient route_state=0
             * during maneuver transitions; full teardown causes HUD flicker + renderer
             * black screen. BAP teardown happens in onShutdown() on real disconnect. */
            stopActionBlinkThread();
            inApproachZone = false;
            latchedPositionText = "";
            routeTextPublished = false;
            infoPhase = 0;
            lastFirstManeuverIdx = -1;
            lastFirstManeuverVer = -1;
            lastFirstRouteGeneration = -1L;
        } catch (Exception e) {
            Log.e(TAG, "onStop error", e);
        }
    }

    /**
     * Full shutdown — BAP teardown + renderer socket teardown.
     * Called on actual CarPlay disconnect or stop().
     */
    public void onShutdown() { shutdown(false); }

    /** Route end preserves the last surface through VC hide and reuses its connection.
     * Session shutdown always releases them, independently of module stop ordering. */
    public void onRouteEnd() { shutdown(true); }

    private void shutdown(boolean preserveSurface) {
        if (!initialized) return;

        try {
            bapSessionStarted = false;
            clearPositionScroll();
            /* Defensive: stop action blink (it's also stopped on approach
             * zone exit, but onShutdown can be called from non-approach
             * states too — e.g., disconnect mid-route). */
            stopActionBlinkThread();
            latchedPositionText = "";
            routeTextPublished = false;
            infoPhase = 0;
            lastEtaSeconds = -1L;
            lastTimeRemainingSeconds = -1L;
            lastTimeRemainingSampleSeconds = -1L;
            lastDistanceToDestinationM = -1;

            if (textOnly) {
                try {
                    appConnectorNavi.updateTurnToInfo("", "");
                    appConnectorNavi.updateCurrentPositionInfo("");
                } catch (Throwable t) {
                    Log.w(TAG, "onShutdown: text-only clear threw (continuing): " + t);
                }
                // Releasing replays stock's latest FctID 19/20.
                com.luka.carplay.core.ScreenNavStatusGate.setCurrentPositionInfoBlocked(false);
                Log.i(TAG, "Shutdown (LOWER_BAR_TEXT_ONLY released)");
                return;
            }

            /*
             * Guidance stop — full BAP teardown:
             * 1. RGStatus(0) - triggers sync(0) for {17,39,23,18,49}
             * 2. Complete sync(0) window: descriptor(23), distance(18), exitView(49)
             * 3. Non-sync FctIDs last
             * Best-effort: a BAP send throwing here must NOT skip the renderer/gate/context
             * cleanup below (else a mid-teardown exception leaves an orphan renderer or, in TAB,
             * a permanently shut RG gate). */
            try {
                appConnectorNavi.updateRGStatus(0);
                appConnectorNavi.updateActiveRGType(0);
                sendNoSymbol();
                sendDistanceToManeuverRaw(0, false, 0);
                sendExitView();
                appConnectorNavi.updateManeuverState(0);
                appConnectorNavi.updateTurnToInfo("", "");
                appConnectorNavi.updateCurrentPositionInfo("");
                sendDistanceToDestinationRaw(0, false);
                appConnectorNavi.updateTimeToDestination(0, 0, -1);
                appConnectorNavi.updateLaneGuidance(false, new CombiBAPNaviLaneGuidanceData[0]);
            } catch (Throwable t) {
                Log.w(TAG, "onShutdown: BAP teardown threw (continuing to cleanup): " + t);
            }
            /* CarPlay RGI no longer owns FctIDs 19/20. Keep the rest of native RG
             * gated until phone disconnect, but let stock update route text. */
            stopCustomRenderer(preserveSurface);
            forceClusterRouteInfoState(false);
            // Clear owned KOMO fields before replaying the native snapshot.
            com.luka.carplay.core.ScreenNavStatusGate.setCurrentPositionInfoBlocked(false);
            /* CarPlay session ending — release the renderer listen socket
             * (port :19800).  stopCustomRenderer keeps it bound for fast
             * route restarts within a session; full session shutdown
             * actually closes it. */
            if (rendererClient != null && !preserveSurface) {
                rendererClient.setStateListener(null);
                rendererClient.dispose();
                rendererClient = null;
            }
            rendererPrimed = false;
            /* REPLACE: keep the native RG gate SHUT for the whole connected session.
             * This path also runs when navigation ends within a session, so without
             * this guard the gate would reopen mid-session and stock nav RG could reappear on
             * the cluster.  disengageTakeover() (on real disconnect) is the only reopen. */
            if (!takeoverEngaged)
                com.luka.carplay.core.ScreenNavStatusGate.setRouteGuidanceBlocked(false);

            /* The cluster RG-state override is always dropped above: forceClusterRouteInfoState
             * restores the value the DSI last reported, so a native route that really is
             * guiding keeps rgActive=true (its "Cancel Map Guidance" still reaches
             * RgStopGuidanceGeneralCommand) while an idle nav core gets its honest false back. */
            forceGfxAvailable(false);

            Log.i(TAG, "Shutdown (full teardown)");
        } catch (Throwable e) {
            Log.e(TAG, "onShutdown error", e);
        }
    }
    /** V4.1 reconstructed update behavior.
     * Parameters: RouteGuidance.State. Returns: as declared; void methods update module state.
     */
public boolean update(RouteGuidance.State var1) {
      if (!this.initialized || var1 == null) {
         return false;
      } else if (this.textOnly) {
         return this.updateLowerBarOnly(var1);
      } else {
         this.initClusterAccess();
         int var2 = this.rendererSendFailureSerial;
         int var3 = var1.dirtyMask;
         this.lowerBarKomo.update(this.csRef, var1);
         this.cacheTravelInfo(var1, var3);
         if (var3 == 0) {
            return false;
         } else {
            char var4 = '而';
            if ((var3 & var4) != 0) {
               synchronized (this) {
                  this.rendererManeuverPending = true;
               }
            }

            try {
               boolean var5 = (var3 & 4) != 0 && var1.maneuverCount == 0 && var1.routeState <= 0;
               int var6 = var1.distManeuverM;
               int[] var7 = getManeuverIndexList(var1);
               boolean var8 = var7 != null && var7.length > 0;
               boolean var9 = var8 || var1.maneuverCount > 0;
               boolean var10 = var1.maneuverCount == 0 && var1.routeState <= 0;
               int var11 = primaryManeuverIndex(var1);
               int var12 = var11 >= 0 && var1.mType != null && var11 < var1.mType.length ? var1.mType[var11] : -1;
               boolean var13 = ManeuverMapper.isValidType(var12);
               int var14 = var11 >= 0 && var1.mDistance != null && var11 < var1.mDistance.length ? var1.mDistance[var11] : -1;
               boolean var15;
               if (var14 > 0) {
                  var15 = var14 > 2000;
               } else {
                  var15 = var12 >= 0 && ManeuverMapper.isHighwayManeuver(var12);
               }

               int var16 = var15 ? 1000 : 350;
               int var17 = getBargraphDenominatorM(var1, var11, var16);
               this.updateActionBlinkContext(var8 && var13 && var17 > 0 && !var10 && !var5, var6, var17);
               int var18 = var11 >= 0 && var1.mVer != null && var11 < var1.mVer.length ? var1.mVer[var11] : -1;
               boolean var19 = var11 != this.lastFirstManeuverIdx
                  || var18 != this.lastFirstManeuverVer
                  || var1.routeGeneration != this.lastFirstRouteGeneration;
               if (var19) {
                  this.inApproachZone = false;
                  this.lastFirstManeuverIdx = var11;
                  this.lastFirstManeuverVer = var18;
                  this.lastFirstRouteGeneration = var1.routeGeneration;
               }

               boolean var20 = var6 > 0;
               boolean var21 = var12 == 10 || var12 == 12 || var12 == 27 || var12 == 24 || var12 == 25;
               boolean var22 = ManeuverDistancePolicy.showReal(var6, var16, var21, false, this.inApproachZone);
               boolean alwaysShowNext = CarPlayMenuConfig.alwaysShowNextManeuver();
               boolean previewChanged = alwaysShowNext != this.lastAlwaysShowNext;
               if (previewChanged || !this.previewModeLogged) {
                  this.lastAlwaysShowNext = alwaysShowNext;
                  this.previewModeLogged = true;
                  Log.i("BAPBridge", "DISPLAY_PREVIEW mode=" + (alwaysShowNext ? "next" : "follow_road"));
               }
               boolean newPreview = var19 || previewChanged;
               boolean var23 = var13
                  && var8
                  && !var5
                  && !var10
                  && ManeuverDistancePolicy.showPreview(alwaysShowNext, var6, var16, var21,
                     var6 == 0 && this.startupFramePending && var1.routeState > 0, newPreview ? var22 : this.showRealManeuver);
               if (var23 != this.showRealManeuver) {
                  this.showRealManeuver = var23;
                  var3 |= var4;
                  this.rendererManeuverPending = true;
               }

               boolean var24 = var23;
               this.rendererRealThresholdM = var16;
               if (ClusterLayerController.isCustomPackActive()) {
                  this.rendererRealThresholdM = ManeuverDistancePolicy.packThreshold(var14, var12 >= 0 && ManeuverMapper.isHighwayManeuver(var12));
                  var24 = var13
                     && var8
                     && !var5
                     && !var10
                     && ManeuverDistancePolicy.showPreview(
                        alwaysShowNext, var6,
                        this.rendererRealThresholdM,
                        var21,
                        var6 == 0 && this.startupFramePending && var1.routeState > 0,
                        newPreview ? ManeuverDistancePolicy.showReal(var6, this.rendererRealThresholdM, var21, false, false) : this.rendererRealManeuver
                     );
               }

               boolean var25 = var24 != this.rendererRealManeuver;
               if (var25) {
                  this.rendererRealManeuver = var24;
                  this.rendererManeuverPending = true;
               }

               boolean var26 = var20 && var22 != this.inApproachZone && var13 && var8;
               if (var26) {
                  var3 |= 2195584;
                  this.inApproachZone = var22;
                  Log.i(
                     "BAPBridge",
                     "Approach zone "
                        + (var22 ? "ENTER" : "EXIT")
                        + " (dist="
                        + var6
                        + "m, highway="
                        + var15
                        + ", prepThr="
                        + var16
                        + ", barDen="
                        + var17
                        + ")"
                  );
                  if (var22) {
                     this.startActionBlinkThread();
                  } else {
                     this.stopActionBlinkThread();
                  }
               }

               boolean var27 = false;
               if ((var3 & 32780) != 0) {
                  if (!this.oemManeuverSuppressed && !var5) {
                     if (var8) {
                        if (var13) {
                           if (this.showRealManeuver) {
                              this.sendManeuvers(var1);
                           } else {
                              this.sendFollowStreet();
                           }

                           var27 = true;
                        } else if (var10) {
                           this.sendNoSymbol();
                           var27 = true;
                        } else if (var9) {
                        }
                     } else if (var10) {
                        this.sendNoSymbol();
                        var27 = true;
                     } else if (var9) {
                     }
                  } else {
                     if (this.oemManeuverSuppressed && !this.oemSuppressGateLogged) {
                        this.oemSuppressGateLogged = true;
                        Log.w(
                           "BAPBridge",
                           "OEM popup suppression gate ACTIVE: NO_SYMBOL instead of maneuver descriptor (showReal="
                              + this.showRealManeuver
                              + ", distM="
                              + var6
                              + ")"
                        );
                     }

                     this.sendNoSymbol();
                     var27 = true;
                  }
               }

               if (var27) {
                  this.sendExitView();
               }

               if ((var3 & 32908) != 0) {
                  boolean var28 = var6 <= 0 && !var10 && !var5 && !this.oemManeuverSuppressed && var8 && var9;
                  if (var28) {
                     this.replayDistanceToManeuver();
                  } else if (!this.oemManeuverSuppressed && var6 > 0 && !var10) {
                     boolean var29 = var17 > 0 && var6 <= var17;
                     boolean var30 = false;
                     int var31 = 0;
                     if (var29) {
                        var30 = true;
                        var31 = var6 * 100 / var17;
                        if (var31 < 0) {
                           var31 = 0;
                        }

                        if (var31 > 100) {
                           var31 = 100;
                        }

                        if (var31 >= 20) {
                           this.sendDistanceToManeuverRaw(var6, var30, var31);
                        }
                     } else {
                        synchronized (this) {
                           this.actionBlinkFull = true;
                        }

                        this.sendDistanceToManeuverRaw(var6, var30, var31);
                     }
                  } else {
                     this.resetActionBlinkState();
                     this.sendDistanceToManeuverRaw(0, false, 0);
                  }
               }

               this.publishRouteInfoText(var1, var3);
               if ((var3 & 32910) != 0) {
                  if (!this.oemManeuverSuppressed && !var5) {
                     if (var10 || var8 && var13) {
                        byte var37;
                        if (var13) {
                           if (!this.showRealManeuver) {
                              var37 = 1;
                           } else if (var20 && var17 > 0 && var6 <= var17) {
                              var37 = 4;
                           } else {
                              var37 = 2;
                           }
                        } else {
                           var37 = 0;
                        }

                        this.appConnectorNavi.updateManeuverState(var37);
                     } else if (var8 && var9) {
                        this.appConnectorNavi.updateManeuverState(1);
                     } else if (var9 && !var8) {
                     }
                  } else {
                     this.appConnectorNavi.updateManeuverState(0);
                  }
               }

               int var38 = 2097165;
               if ((var3 & var38) != 0) {
                  boolean var39 = laneGuidanceVisible(var1);
                  if (var39) {
                     this.sendLaneGuidance(var1);
                  } else {
                     this.appConnectorNavi.updateLaneGuidance(false, new CombiBAPNaviLaneGuidanceData[0]);
                  }
               }

               if ((var3 & 16) != 0) {
                  this.sendDistanceToDestinationRaw(var1.distDestM, false);
               }

               if ((var3 & 3072) != 0) {
                  this.publishTimeToDestinationForMode();
               }

               if ((var3 & 8192) != 0) {
                  String var40 = var1.destination != null ? var1.destination : "";
                  var40 = limitUtf8(var40, 50);
                  CombiBAPNaviDestination var45 = new CombiBAPNaviDestination("", "", var40, "", "", "", "");
                  CombiBAPDestinationInfo var48 = new CombiBAPDestinationInfo(var45);
                  this.appConnectorNavi.updateDestinationInfo(var48);
               }

               if (!this.customRendererStarted && this.csRef != null) {
                  this.startCustomRenderer();
               }

               if (this.rendererClient != null && this.customRendererStarted) {
                  if (!this.refreshRendererViewport()) {
                     this.noteRendererSendResult(false);
                  }

                  if (this.lastCrLaneGuidance == null || (var3 & var38) != 0) {
                     LaneGuidanceSnapshot var42 = rendererLaneGuidance(var1, laneGuidanceVisible(var1));
                     if (!var42.same(this.lastCrLaneGuidance)) {
                        boolean var46 = this.rendererClient.sendLaneGuidance(var42);
                        this.lastCrLaneGuidance = var46 ? var42 : null;
                        this.noteRendererSendResult(var46);
                     }
                  }

                  boolean var43 = false;
                  if (((var3 & var4) != 0 || var25) && var13 && var8 && !var5 && !var10) {
                     var43 = this.updateRendererIfChanged(var1, var17);
                  }

                  if (!var43 && (var26 || (var3 & (var4 | 128)) != 0)) {
                     this.updateRendererProgress(var1, var17);
                  }

                  this.publishRgiCardFields(var1);
               }

               return this.rendererSendFailureSerial == var2;
            } catch (Exception var36) {
               Log.e("BAPBridge", "update error", var36);
               return false;
            }
         }
      }
   }


    /**
     * Authoritative permission for RouteGuidance to expose context 80:
     *  - the BAP startup transaction completed without throwing;
     *  - maneuver_render is the active custom renderer pipeline;
     *  - the current TCP peer acknowledged at least one eglSwapBuffers frame.
     */
    public boolean isPresentationReady() {
        if (textOnly) return bapSessionStarted;
        RendererServer r = rendererClient;
        return bapSessionStarted && customRendererStarted && r != null && r.isFrameReady();
    }

    public boolean isTextOnly() { return textOnly; }

    /** Text-only update: FctID 19 only; FctID 21/22 would re-enable the destination block. */
    private boolean updateLowerBarOnly(RouteGuidance.State s) {
        int dirty = s.dirtyMask;
        cacheTravelInfo(s, dirty);
        if (dirty == 0) return false;
        try {
            publishRouteInfoText(s, dirty);
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "lower-bar update error", t);
            return false;
        }
    }

    /* The arrival suffix depends on ETA/remaining time in every phase. */
    private void publishRouteInfoText(RouteGuidance.State s, int dirty) {
        int routeTextDirty = RouteGuidance.State.DIRTY_CURRENT_ROAD
            | RouteGuidance.State.DIRTY_MANEUVER_TEXT
            | RouteGuidance.State.DIRTY_MANEUVER_LIST
            | RouteGuidance.State.DIRTY_MANEUVER_ICON
            | RouteGuidance.State.DIRTY_MANEUVER_COUNT
            | RouteGuidance.State.DIRTY_TIME_REMAINING
            | RouteGuidance.State.DIRTY_ETA;
        if (infoPhase != 0) routeTextDirty |= RouteGuidance.State.DIRTY_DIST_DEST;
        if (!routeTextPublished || (dirty & routeTextDirty) != 0) {
            updateLatchedRouteText(s);
            publishRouteTextForMode();
        }
    }

    /**
     * Immediate View/OK refresh, executed by RouteGuidance's serialized worker.
     * State and the explicit output caches survive ordinary delta clearing, so
     * this never waits for the next iOS route-guidance packet.
     */
    public boolean refreshInfoPresentation(RouteGuidance.State s, int phase) {
        infoPhase = (phase == 0) ? 0 : 1;
        positionRestart = true;
        if (!initialized || !bapSessionStarted || s == null) return false;
        try {
            cacheTravelInfo(s, s.dirtyMask);
            updateLatchedRouteText(s);
            publishRouteTextForMode();
            if (!textOnly) publishTimeToDestinationForMode();
            Log.i(TAG, "route-info phase=" + infoPhase + " applied view="
                + (com.luka.carplay.core.ScreenModule.isSmallScreenViewArea() ? "smallscreen" : "fullscreen"));
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "route-info refresh failed: " + t);
            return false;
        }
    }

    /** Refresh only real route-text caches; never store the phase-1 summary here. */
    private void updateLatchedRouteText(RouteGuidance.State s) {
        int idx = getFirstManeuverIndex(s);
        int version = idx >= 0 && s.mVer != null && idx < s.mVer.length ? s.mVer[idx] : -1;
        if (positionManeuverIndex != idx || positionManeuverVersion != version
                || positionRouteGeneration != s.routeGeneration) positionRestart = true;
        positionManeuverIndex = idx;
        positionManeuverVersion = version;
        positionRouteGeneration = s.routeGeneration;
        String turnTo = "";
        String signPost = "";
        if (idx >= 0) {
            if (s.mAfterRoad != null && idx < s.mAfterRoad.length) {
                turnTo = normalizeRouteText(keepLastColonPart(s.mAfterRoad[idx]));
            }
            if (turnTo.length() == 0 && s.mName != null && idx < s.mName.length) {
                turnTo = normalizeRouteText(s.mName[idx]);
            }
            if (s.mExitInfo != null && idx < s.mExitInfo.length) {
                signPost = normalizeRouteText(s.mExitInfo[idx]);
            }
        }

        /* Preserve the full payload. Decorations are budgeted on EVERY fragment. */
        positionPrefix = positionSuffix = "";
        if (signPost.length() > 0) {
            latchedPositionText = signPost;
            positionPrefix = ROUTE_SIGN_OPEN;
            positionSuffix = ROUTE_SIGN_CLOSE;
        } else if (turnTo.length() > 0) {
            latchedPositionText = turnTo;
            positionPrefix = ROUTE_TURN_PREFIX;
        } else {
            latchedPositionText = normalizeRouteText(s.currentRoad);
        }
    }
    /** V4.1 reconstructed publishRouteTextForMode behavior.
     * Parameters: none. Returns: as declared; void methods update module state.
     */
private void publishRouteTextForMode() {
      boolean var1 = ScreenModule.isSmallScreenViewArea();
      String var2 = this.infoPhase == 0 ? "" : (var1 ? this.buildShortSummary() : this.buildTripSummary());
      long var3 = this.currentArrivalSeconds();
      String var5 = "";
      String var6 = "";
      if (var2.length() == 0) {
         var2 = this.latchedPositionText;
         var5 = this.positionPrefix;
         var6 = this.positionSuffix;
      } else if (var2.startsWith("◌ ")) {
         var5 = "◌ ";
         var2 = var2.substring(var5.length());
      }

      if (var2.length() == 0) {
         var2 = "…";
      }

      boolean var7 = containsArrivalClock(var2);
      var2 = normalizeEtaLabel(var2);
      if (!var7 && var3 >= 0L) {
         String var8 = formatArrivalForText(var3);
         var6 = var6 + " | " + var8.substring("◌ ".length());
      }

      CrashTrace.step(
         "ROUTE_TEXT plan begin phase="
            + this.infoPhase
            + " small="
            + var1
            + " text="
            + TracedNaviService.text(var2)
            + " before="
            + TracedNaviService.text(var5)
            + " after="
            + TracedNaviService.text(var6)
      );
      boolean var16 = this.positionScroll.configure(var2, var5, var6, this.positionRestart);
      CrashTrace.step("ROUTE_TEXT plan end changed=" + var16);
      this.positionScrollChanged |= var16;
      this.positionRestart = false;
      if (var16 && (this.positionScroll.missingGlyphs || this.positionScroll.isFallback())) {
         Log.w("BAPBridge", "CurrentPosition font coverage=" + !this.positionScroll.missingGlyphs + " oversized-cluster=" + this.positionScroll.isFallback());
      }

      String var9 = this.positionScroll.current();
      boolean var10 = false;

      try {
         this.appConnectorNavi.updateTurnToInfo("", "");
         this.appConnectorNavi.updateCurrentPositionInfo(var9);
         var10 = true;
      } finally {
         if (!var10) {
            this.positionScroll.failed(System.currentTimeMillis());
         }
      }

      this.lastPositionSent = var9;
      this.positionScroll.sent(System.currentTimeMillis());
      this.positionSendFailed = false;
      this.routeTextPublished = true;
   }


    /** Recognise a supplied arrival clock, not a road name containing 'ETA'. */
    private static boolean containsArrivalClock(String text) {
        String[] labels = {"ETA", "到达时间", "预计到达", "预计抵达", "|"};
        String upper = text.toUpperCase();
        for (int label = 0; label < labels.length; label++) {
            int start = 0, at;
            while ((at = upper.indexOf(labels[label], start)) >= 0) {
                start = at + labels[label].length();
                if (label == 0 && at > 0) {
                    char prev = upper.charAt(at - 1);
                    if (prev >= 'A' && prev <= 'Z') continue;
                }
                if (arrivalClockStart(upper, start) >= 0) return true;
            }
        }
        return false;
    }

    private static int arrivalClockStart(String text, int pos) {
        while (pos < text.length() && (text.charAt(pos) == ' '
                || text.charAt(pos) == ':' || text.charAt(pos) == '：')) pos++;
        int clock = pos, hour = 0, count = 0;
        while (pos < text.length() && count < 2 && text.charAt(pos) >= '0'
                && text.charAt(pos) <= '9') {
            hour = hour * 10 + text.charAt(pos++) - '0';
            count++;
        }
        if (count == 0 || hour > 23 || pos + 2 >= text.length()) return -1;
        char colon = text.charAt(pos++), m1 = text.charAt(pos++), m2 = text.charAt(pos++);
        return (colon == ':' || colon == '：') && m1 >= '0' && m1 <= '5'
            && m2 >= '0' && m2 <= '9'
            && (pos == text.length() || text.charAt(pos) < '0' || text.charAt(pos) > '9')
            ? clock : -1;
    }

    /** Compact supplied arrival labels, preserving the phone's actual clock. */
    private static String normalizeEtaLabel(String text) {
        String[] labels = {"预计到达时间", "预计抵达时间",
            "到达时间", "预计到达", "预计抵达", "ETA"};
        StringBuffer result = null;
        int from = 0;
        for (int i = 0; i < text.length(); i++) {
            int label = -1;
            for (int k = 0; k < labels.length; k++) {
                if (text.regionMatches(true, i, labels[k], 0, labels[k].length())) { label = k; break; }
            }
            if (label < 0) continue;
            if (label == labels.length - 1 && i > 0) {
                char prev = text.charAt(i - 1);
                if ((prev >= 'A' && prev <= 'Z') || (prev >= 'a' && prev <= 'z')) continue;
            }
            int clock = arrivalClockStart(text, i + labels[label].length());
            if (clock < 0) continue;
            if (result == null) result = new StringBuffer();
            int end = i;
            while (end > from && text.charAt(end - 1) == ' ') end--;
            if (end > from && text.charAt(end - 1) == '|') {
                end--;
                while (end > from && text.charAt(end - 1) == ' ') end--;
            }
            result.append(text.substring(from, end)).append(end > from ? " | " : "| ");
            from = clock;
            i = clock - 1;
        }
        return result == null ? text : result.append(text.substring(from)).toString();
    }

    private void clearPositionScroll() {
        positionScroll.clear();
        lastPositionSent = null;
        positionRestart = true;
        positionSendFailed = false;
        positionScrollChanged = true;
        positionManeuverIndex = positionManeuverVersion = -1;
        positionRouteGeneration = -1L;
        positionPrefix = positionSuffix = "";
    }

    /** Called under RouteGuidance's monitor, outside presentationLock. */
    void suspendPositionScroll() {
        positionRestart = true;
        routeTextPublished = false;
        lastPositionSent = null;
    }

    long positionScrollWait(long now) {
        return positionRestart || !bapSessionStarted || !routeTextPublished ? -1L : positionScroll.waitMillis(now);
    }

    boolean takePositionScrollChange() {
        boolean changed = positionScrollChanged;
        positionScrollChanged = false;
        return changed;
    }

    /** No FctID 20/22, renderer frame, icon, or BAP sync transaction here. */
    void tickPositionScroll(long now) {
        if (positionRestart || !bapSessionStarted || !routeTextPublished) return;
        String frame = positionScroll.next(now);
        if (frame == null) return;
        try {
            if (!frame.equals(lastPositionSent)) appConnectorNavi.updateCurrentPositionInfo(frame);
            lastPositionSent = frame;
            positionScroll.sent(now);
            positionSendFailed = false;
        } catch (Throwable t) {
            positionScroll.failed(now);
            if (!positionSendFailed) Log.w(TAG, "CurrentPosition scroll retry: " + t);
            positionSendFailed = true;
        }
    }

    /* The arrival clock is already the suffix of every route-text frame. */
    private String buildTripSummary() {
        return buildShortSummary();
    }

    private String buildShortSummary() {
        String remaining = formatRemainingForText(currentRemainingSeconds());
        if (remaining.length() > 0) return ROUTE_TIME_PREFIX + remaining;
        return "";
    }

    private void cacheTravelInfo(RouteGuidance.State s, int dirty) {
        if (s == null) return;
        if ((dirty & RouteGuidance.State.DIRTY_ETA) != 0) {
            lastEtaSeconds = s.etaSeconds;
        }
        if ((dirty & RouteGuidance.State.DIRTY_TIME_REMAINING) != 0) {
            // Preserve source-sample age across retries, reconnect and info-mode
            // refresh. Directly constructed/legacy states acquire a timestamp once.
            if (s.timeRemainingSeconds >= 0L && s.timeRemainingSampleSeconds < 0L)
                s.timeRemainingSampleSeconds = getUtcMillis() / 1000L;
            lastTimeRemainingSeconds = s.timeRemainingSeconds;
            lastTimeRemainingSampleSeconds = s.timeRemainingSampleSeconds;
        }
        if ((dirty & RouteGuidance.State.DIRTY_DIST_DEST) != 0) {
            lastDistanceToDestinationM = s.distDestM;
        }
    }

    private long currentRemainingSeconds() {
        long now = getUtcMillis() / 1000L;
        if (lastEtaSeconds >= 0L) {
            long remaining = lastEtaSeconds - now;
            return remaining > 0L ? remaining : 0L;
        }
        if (lastTimeRemainingSeconds < 0L) return -1L;
        long elapsed = lastTimeRemainingSampleSeconds >= 0L
            ? now - lastTimeRemainingSampleSeconds : 0L;
        if (elapsed < 0L) elapsed = 0L;
        long remaining = lastTimeRemainingSeconds - elapsed;
        return remaining > 0L ? remaining : 0L;
    }

    private long currentArrivalSeconds() {
        if (lastEtaSeconds >= 0L) return lastEtaSeconds;
        long remaining = currentRemainingSeconds();
        return remaining >= 0L ? (getUtcMillis() / 1000L) + remaining : -1L;
    }

    private void publishTimeToDestinationForMode() {
        int timeFormat = getHuNavigationTimeFormat();
        /* ALWAYS type 1, the absolute arrival clock.  The cluster has no widget for
         * timeInfoType 0: its whole distance-to-destination block in the VC is
         * NavFPK_DTD_{ArrivalTime,ArrivalTime_visible,Distance,Distance_Unit,Distance_visible}
         * - there is no remaining/duration field anywhere in gtf2.  Sending type 0 therefore
         * does not switch the display, it blanks it (ArrivalTime_visible goes false), which is
         * exactly what the smallscreen OK toggle used to do.  See
         * docs/cluster/kdk-geometry.md. */
        long timeVal = currentArrivalSeconds();
        /* JVM default TZ is UTC on MHI2Q. AppConnectorNavi converts a type-1
         * epoch with GregorianCalendar, so shift it to HU local time first. */
        if (timeVal >= 0L) {
            timeVal = convertUtcToLocalMs(timeVal * 1000L) / 1000L;
        }
        appConnectorNavi.updateTimeToDestination(1, timeFormat, timeVal);
    }

    private static String formatArrivalForText(long utcSeconds) {
        if (utcSeconds < 0L) return "";
        long localMs = convertUtcToLocalMs(utcSeconds * 1000L);
        java.util.GregorianCalendar cal = new java.util.GregorianCalendar();
        cal.setTimeInMillis(localMs);
        int hour = cal.get(java.util.Calendar.HOUR_OF_DAY);
        int minute = cal.get(java.util.Calendar.MINUTE);
        StringBuffer out = new StringBuffer(ROUTE_TIME_PREFIX);
        if (getHuNavigationTimeFormat() == 1) {
            boolean pm = hour >= 12;
            int hour12 = hour % 12;
            if (hour12 == 0) hour12 = 12;
            out.append(hour12).append(':');
            if (minute < 10) out.append('0');
            out.append(minute).append(pm ? " PM" : " AM");
        } else {
            if (hour < 10) out.append('0');
            out.append(hour).append(':');
            if (minute < 10) out.append('0');
            out.append(minute);
        }
        return out.toString();
    }

    /** Past an hour, plain minutes stop being readable at a glance -- a long trip showed
     *  "905 min". Split into hours and minutes, keeping the bare "45 min" form below the hour
     *  so short trips read exactly as before. StringBuffer, not String.format: this runs on
     *  Foundation Profile 1.1. */
    private static String formatRemainingForText(long seconds) {
        if (seconds < 0L) return "";
        long minutes = (seconds + 59L) / 60L;
        if (minutes < 60L) return String.valueOf(minutes) + " min";
        long rest = minutes % 60L;
        StringBuffer out = new StringBuffer();
        out.append(minutes / 60L).append(" h ");
        if (rest < 10L) out.append('0');
        out.append(rest).append(" min");
        return out.toString();
    }

    /** Advance the renderer handshake without waiting. Called by the presentation worker. */
    public boolean preparePresentation() {
        if (!textOnly) startCustomRenderer();
        return isPresentationReady();
    }

    /* ============================================================
     * Maneuver Sending (current maneuver only for VC/HUD)
     * ============================================================ */

    /**
     * Send FOLLOW_STREET descriptor.
     */
    private void sendFollowStreet() throws Exception {
        CombiBAPNaviManeuverDescriptor[] arr = new CombiBAPNaviManeuverDescriptor[1];
        arr[0] = createDescriptor(ManeuverMapper.FOLLOW_STREET, ManeuverMapper.DIR_STRAIGHT, 0, new byte[0]);
        appConnectorNavi.updateManeuverDescriptor(arr);
    }

    /**
     * Send NO_SYMBOL descriptor.
     */
    private void sendNoSymbol() throws Exception {
        CombiBAPNaviManeuverDescriptor[] arr = new CombiBAPNaviManeuverDescriptor[1];
        arr[0] = createDescriptor(0, 0, 0, new byte[0]);
        appConnectorNavi.updateManeuverDescriptor(arr);
    }

    /**
     * Send only maneuverOrder[0]. Wait if that slot is not yet valid; never skip ahead.
     * BAP supports three slots, but look-ahead would combine two instructions.
     * AppConnectorNavi resets absent Maneuver_2/Maneuver_3 slots to NO_SYMBOL.
     */
    private void sendManeuvers(RouteGuidance.State s) throws Exception {
        int[] idxs = getManeuverIndexList(s);
        if (idxs == null || idxs.length == 0) {
            if (s.maneuverCount == 0) sendNoSymbol();
            return;
        }

        int idx = primaryManeuverIndex(s);
        if (idx < 0) return; // wait for the current slot; never borrow the next turn's distance
        int[] mapped = mapManeuver(s, idx);
        int z = s.mZLevel != null && idx < s.mZLevel.length ? s.mZLevel[idx] : 0;
        CombiBAPNaviManeuverDescriptor[] arr = new CombiBAPNaviManeuverDescriptor[] {
            createDescriptor(mapped[0], mapped[1], z, maneuverSideStreets(s, idx, mapped[0]))
        };

        appConnectorNavi.updateManeuverDescriptor(arr);
    }

    /* ============================================================
     * Lane Guidance (FctID 24)
     * ============================================================ */

    private static boolean laneGuidanceVisible(RouteGuidance.State s) {
        return s.laneGuidanceShowing == 1 && !(s.maneuverCount == 0 && s.routeState <= 0);
    }

    private static LaneGuidanceSnapshot rendererLaneGuidance(RouteGuidance.State s, boolean showing) {
        if (!showing) return LaneGuidanceSnapshot.HIDDEN;
        int slot = resolveLaneGuidanceManeuverIndex(s); // Same selection as HUD.
        boolean complete = slot >= 0 && slot < s.lgLaneComplete.length
            && lgSlotMatches(s, slot, s.laneGuidanceIndex) && s.lgLaneComplete[slot] == 1;
        return LaneGuidanceSnapshot.copy(s.laneGuidanceIndex, true, complete,
            laneCountForManeuver(s, slot), lanePositionsFor(s, slot), laneDirectionsFor(s, slot),
            laneStatusFor(s, slot), laneAnglesFor(s, slot));
    }

    private void sendLaneGuidance(RouteGuidance.State s) throws Exception {
        int idx = resolveLaneGuidanceManeuverIndex(s);
        int count = laneCountForManeuver(s, idx);
        boolean hasRealData = hasLaneGuidanceForManeuver(s, idx);

        if (hasRealData) {
            sendRealLaneGuidance(s, idx, count);
        } else {
            appConnectorNavi.updateLaneGuidance(false, new CombiBAPNaviLaneGuidanceData[0]);
        }
    }

    private void sendRealLaneGuidance(RouteGuidance.State s, int idx, int count) throws Exception {
        int n = Math.min(count, 8);
        CombiBAPNaviLaneGuidanceData[] tmp = new CombiBAPNaviLaneGuidanceData[n];
        int out = 0;

        for (int i = 0; i < n; i++) {
            short lanePos = mapLanePosition(s, idx, i);
            short laneDir = mapLaneDirection(s, idx, i);
            if (!shouldEmitLane(s, idx, i, laneDir)) {
                continue;
            }
            byte[] laneSideStreets = mapLaneSideStreets(s, idx, i, laneDir);
            byte gi = mapGuidanceInfo(s, idx, i);
            tmp[out++] = new CombiBAPNaviLaneGuidanceData(
                lanePos, laneDir, laneSideStreets, (short) 0,
                (byte) 0, (byte) 0, (byte) 0, gi);
        }

        if (out <= 0) {
            appConnectorNavi.updateLaneGuidance(false, new CombiBAPNaviLaneGuidanceData[0]);
            return;
        }

        CombiBAPNaviLaneGuidanceData[] arr = tmp;
        if (out != n) {
            arr = new CombiBAPNaviLaneGuidanceData[out];
            for (int i = 0; i < out; i++) arr[i] = tmp[i];
        }

        appConnectorNavi.updateLaneGuidance(true, arr);
    }

    private static boolean hasLaneGuidanceForManeuver(RouteGuidance.State s, int manIdx) {
        if (manIdx < 0) return false;
        if (hasLaneCacheForSlot(s, manIdx)) return true;
        if (s.mLaneDirections == null || manIdx >= s.mLaneDirections.length) return false;
        if (s.mLaneDirections[manIdx] == null) return false;
        return laneCountForManeuver(s, manIdx) > 0;
    }

    private static boolean hasLaneCacheForSlot(RouteGuidance.State s, int slot) {
        if (slot < 0) return false;
        return laneCacheCountForSlot(s, slot) > 0;
    }

    /* Verify lg-cache slot's stored event id still matches the active idx.
     * Needed because lg cache slots are LRU-allocated independently of
     * maneuver slot numbers, so a slot can be remapped to a different
     * event after eviction. */
    private static boolean lgSlotMatches(RouteGuidance.State s, int slot, int idx) {
        if (slot < 0 || s.lgIndex == null || slot >= s.lgIndex.length) return false;
        return s.lgIndex[slot] == idx;
    }

    /* m-cache-only check (skips lg-cache).  Used in legacy fallback paths
     * where we need m-cache data without aliasing into lg-cache that
     * happens to occupy the same numeric slot. */
    private static boolean hasMCacheLaneForSlot(RouteGuidance.State s, int slot) {
        if (slot < 0) return false;
        if (s.mLaneDirections == null || slot >= s.mLaneDirections.length) return false;
        if (s.mLaneDirections[slot] == null) return false;
        int count = -1;
        if (s.mLaneCount != null && slot < s.mLaneCount.length) count = s.mLaneCount[slot];
        if (count < 0) count = s.mLaneDirections[slot].length;
        return count > 0;
    }

    private static int laneCacheCountForSlot(RouteGuidance.State s, int slot) {
        if (slot < 0) return 0;
        int count = 0;
        if (s.lgLaneCount != null && slot < s.lgLaneCount.length) {
            count = s.lgLaneCount[slot];
            if (count >= 0) return count; // Explicit zero clears; old arrays are not a fallback.
        }
        if (count <= 0 && s.lgLaneDirections != null && slot < s.lgLaneDirections.length
            && s.lgLaneDirections[slot] != null) {
            count = s.lgLaneDirections[slot].length;
        }
        if (count <= 0 && s.lgLaneStatus != null && slot < s.lgLaneStatus.length
            && s.lgLaneStatus[slot] != null) {
            count = s.lgLaneStatus[slot].length;
        }
        return Math.max(count, 0);
    }

    private static int laneSlotForGuidanceIndex(RouteGuidance.State s, int guidanceIndex) {
        if (guidanceIndex < 0 || s.lgIndex == null) return -1;
        for (int i = 0; i < s.lgIndex.length; i++) {
            if (s.lgIndex[i] == guidanceIndex && hasLaneCacheForSlot(s, i)) {
                return i;
            }
        }
        return -1;
    }

    /* Slot ids are shared by the legacy m-cache fallback and the lg-cache
     * arrays.  Keep both caches in the same bounded numeric slot range. */
    private static int[] lanePositionsFor(RouteGuidance.State s, int slot) {
        if (hasLaneCacheForSlot(s, slot) && s.lgLanePositions != null && slot < s.lgLanePositions.length)
            return s.lgLanePositions[slot];
        if (s.mLanePositions != null && slot >= 0 && slot < s.mLanePositions.length)
            return s.mLanePositions[slot];
        return null;
    }

    private static int[] laneDirectionsFor(RouteGuidance.State s, int slot) {
        if (hasLaneCacheForSlot(s, slot) && s.lgLaneDirections != null && slot < s.lgLaneDirections.length)
            return s.lgLaneDirections[slot];
        if (s.mLaneDirections != null && slot >= 0 && slot < s.mLaneDirections.length)
            return s.mLaneDirections[slot];
        return null;
    }

    private static int[] laneStatusFor(RouteGuidance.State s, int slot) {
        if (hasLaneCacheForSlot(s, slot) && s.lgLaneStatus != null && slot < s.lgLaneStatus.length)
            return s.lgLaneStatus[slot];
        if (s.mLaneStatus != null && slot >= 0 && slot < s.mLaneStatus.length)
            return s.mLaneStatus[slot];
        return null;
    }

    private static int[][] laneAnglesFor(RouteGuidance.State s, int slot) {
        if (hasLaneCacheForSlot(s, slot) && s.lgLaneAngles != null && slot < s.lgLaneAngles.length)
            return s.lgLaneAngles[slot];
        if (s.mLaneAngles != null && slot >= 0 && slot < s.mLaneAngles.length)
            return s.mLaneAngles[slot];
        return null;
    }

    private static int laneCountForManeuver(RouteGuidance.State s, int manIdx) {
        if (manIdx < 0) return 0;
        if (hasLaneCacheForSlot(s, manIdx)) {
            return laneCacheCountForSlot(s, manIdx);
        }
        int count = 0;
        if (s.mLaneCount != null && manIdx < s.mLaneCount.length) {
            count = s.mLaneCount[manIdx];
            if (count >= 0) return count;
        }
        if (count <= 0 && s.mLaneDirections != null && manIdx < s.mLaneDirections.length
            && s.mLaneDirections[manIdx] != null) {
            count = s.mLaneDirections[manIdx].length;
        }
        if (count <= 0 && s.mLaneStatus != null && manIdx < s.mLaneStatus.length
            && s.mLaneStatus[manIdx] != null) {
            count = s.mLaneStatus[manIdx].length;
        }
        if (count < 0) count = 0;
        return count;
    }

    private static int resolveLaneGuidanceManeuverIndex(RouteGuidance.State s) {
        /*
         * iOS exposes the currently displayed lane guidance as a top-level
         * currentLaneGuidanceIndex (0x5201 InfoType 16 — written by Maps.app
         * in setCurrentLaneGuidanceIndex: from CarMetadataNavigationListener
         * each location update).  0x5204's TLV1 is iOS's
         * composedGuidanceEventIndex — an EVENT IDENTIFIER, sent for every
         * cached event including future precache.  So the active is purely
         * 0x5201, and we must look up the lg-cache slot whose stored event
         * id matches the active.
         *
         * lg cache slot indices are NOT the same numeric space as maneuver
         * slot indices: in C, rgd_lane_slot_for_iap_index() maintains an
         * independent LRU.  After eviction, lg slot N may hold any cached
         * event id, not necessarily event N — which means resolving by
         * "primary maneuver slot" via lg-cache silently sends data for
         * the wrong event.  Validate s.lgIndex[slot] == active before
         * trusting any lg-cache slot.
         */

        int activeIdx = s.laneGuidanceIndex;
        if (activeIdx < 0) return -1;

        if (s.laneGuidanceSlot >= 0 && hasLaneCacheForSlot(s, s.laneGuidanceSlot)
            && lgSlotMatches(s, s.laneGuidanceSlot, activeIdx)) {
            return s.laneGuidanceSlot;
        }

        int byIndex = laneSlotForGuidanceIndex(s, activeIdx);
        if (byIndex >= 0) return byIndex;

        /*
         * Linked-lane fallback: C publishes mN_linked_lane_guidance_slot
         * pointing at a real lg-cache slot (not a maneuver slot), so it's
         * safe to consult directly.  Only use it when its stored event id
         * still matches the active (the linked field can outlive a cache
         * remap of its target).
         */
        int primary = getFirstManeuverIndex(s);
        int linked = linkedLaneSlotForManeuver(s, primary);
        if (linked >= 0 && hasLaneCacheForSlot(s, linked)
            && lgSlotMatches(s, linked, activeIdx)) {
            return linked;
        }

        /*
         * Legacy m-cache fallback for compatibility with pre-lg-split
         * hooks (which wrote lane data into mN_lane_*).  Skip if the
         * primary slot has any lg-cache data — that lg entry could be
         * unrelated event data (post-eviction) and m-cache lookup with
         * the same numeric slot would alias into it.
         */
        // Once the independent lg cache is present, a missing/empty active
        // event must stay empty. Never substitute a maneuver's old lane data.
        if (s.laneGuidanceSlot >= 0) return -1;
        if (s.lgIndex != null) for (int i = 0; i < s.lgIndex.length; i++) {
            if (s.lgIndex[i] >= 0) return -1;
        }
        int max = (s.mLaneCount != null) ? s.mLaneCount.length : 0;
        if (activeIdx < max && hasMCacheLaneForSlot(s, activeIdx)
            && !hasLaneCacheForSlot(s, activeIdx)) {
            return activeIdx;
        }
        if (primary >= 0 && s.mLinkedLaneGuidanceIndex != null
            && primary < s.mLinkedLaneGuidanceIndex.length
            && s.mLinkedLaneGuidanceIndex[primary] == activeIdx
            && hasMCacheLaneForSlot(s, primary)
            && !hasLaneCacheForSlot(s, primary)) {
            return primary;
        }

        return -1;
    }



    private static int linkedLaneSlotForManeuver(RouteGuidance.State s, int manIdx) {
        if (manIdx < 0) return -1;
        int max = (s.mLaneCount != null) ? s.mLaneCount.length : 0;

        if (s.mLinkedLaneGuidanceSlot != null && manIdx < s.mLinkedLaneGuidanceSlot.length) {
            int slot = s.mLinkedLaneGuidanceSlot[manIdx];
            if (slot >= 0 && slot < max) return slot;
        }

        if (s.mLinkedLaneGuidanceIndex != null && manIdx < s.mLinkedLaneGuidanceIndex.length) {
            int linkedIdx = s.mLinkedLaneGuidanceIndex[manIdx];
            if (linkedIdx >= 0 && linkedIdx < max) return linkedIdx;
        }
        return -1;
    }

    private static short mapLanePosition(RouteGuidance.State s, int manIdx, int laneIdx) {
        int[] pos = lanePositionsFor(s, manIdx);
        if (pos == null || laneIdx < 0 || laneIdx >= pos.length) {
            return (short) laneIdx;
        }
        int v = pos[laneIdx];
        if (v < 0 || v > 0x7FFF) return (short) laneIdx;
        return (short) v;
    }

    private static boolean hasLaneAnglesForLane(RouteGuidance.State s, int manIdx, int laneIdx) {
        int[][] lanes = laneAnglesFor(s, manIdx);
        if (lanes == null || laneIdx < 0 || laneIdx >= lanes.length) return false;
        int[] angles = lanes[laneIdx];
        return (angles != null && angles.length > 0);
    }

    private static boolean shouldEmitLane(RouteGuidance.State s, int manIdx, int laneIdx, short laneDir) {
        int[] dirs = laneDirectionsFor(s, manIdx);
        if (dirs == null || laneIdx < 0 || laneIdx >= dirs.length) return laneDir != (short)0xFF;
        int raw = dirs[laneIdx];

        if (raw == 1000 && !hasLaneAnglesForLane(s, manIdx, laneIdx)) return false;
        return laneDir != (short)0xFF;
    }

    private static final int[] LANE_DIR_NATIVE_ANGLES = {
        -180, -135, -90, -45, 0, 45, 90, 135, 180
    };
    private static final int[] LANE_DIR_NATIVE_CODES = {
        0x72, 0x60, 0x40, 0x20, 0x00, 0xE0, 0xC0, 0xA0, 0x92
    };

    private static int mapRawLaneValueToDirectionCode(int raw) {
        return mapRawLaneValueToDirectionCode(raw, false, 0);
    }

    private static int mapRawLaneValueToDirectionCode(int raw, boolean excludeOneNativeKey, int keyToExclude) {
        if (raw == 1000 || raw == -1000) return 0xFF; // Safety sentinels, never turn angles.
        if (raw < -180 || raw > 180) return 0xFF;

        int bestCode = 0;
        int bestDiff = 100000;
        for (int i = 0; i < LANE_DIR_NATIVE_ANGLES.length; i++) {
            int key = LANE_DIR_NATIVE_ANGLES[i];
            if (excludeOneNativeKey && key == keyToExclude) continue;
            int d = raw - key;
            if (d < 0) d = -d;
            if (d < bestDiff) {
                bestDiff = d;
                bestCode = LANE_DIR_NATIVE_CODES[i];
            }
        }
        return bestCode;
    }

    private static short mapLaneDirectionFromSentinel(RouteGuidance.State s, int manIdx, int laneIdx) {
        if (manIdx < 0) return (short) 0xFF;

        int[][] laneAngles = laneAnglesFor(s, manIdx);
        if (laneAngles != null && laneIdx >= 0 && laneIdx < laneAngles.length) {
            int[] angles = laneAngles[laneIdx];
            if (angles != null) for (int i = 0; i < angles.length; i++) {
                int direction = mapRawLaneValueToDirectionCode(angles[i]);
                if (direction != 0xFF) return (short)direction;
            }
        }
        return (short) 0xFF;
    }

    private static short mapLaneDirection(RouteGuidance.State s, int manIdx, int laneIdx) {
        int[] dirs = laneDirectionsFor(s, manIdx);
        if (dirs == null || laneIdx < 0 || laneIdx >= dirs.length)
            return mapLaneDirectionFromSentinel(s, manIdx, laneIdx);
        int raw = dirs[laneIdx];

        if (raw < -180 || raw > 180) {
            return mapLaneDirectionFromSentinel(s, manIdx, laneIdx);
        }

        return (short)(mapRawLaneValueToDirectionCode(raw) & 0xFF);
    }

    private static byte[] mapLaneSideStreets(RouteGuidance.State s, int manIdx, int laneIdx, short laneDirection) {
        if (manIdx < 0) return new byte[0];
        int[][] lanes = laneAnglesFor(s, manIdx);
        if (lanes == null || laneIdx < 0 || laneIdx >= lanes.length) return new byte[0];
        int[] angles = lanes[laneIdx];
        if (angles == null || angles.length == 0) return new byte[0];

        int primaryDir = laneDirection & 0xFF;
        int[] codes = new int[angles.length];
        int n = 0;
        for (int i = 0; i < angles.length; i++) {
            int code = mapRawLaneValueToDirectionCode(angles[i]) & 0xFF;
            if (code == 0xFF) continue;
            /* Skip angles that map to the same BAP direction as the primary --
             * they're not additional directions, just the same lane. */
            if (code == primaryDir) continue;

            boolean dup = false;
            for (int j = 0; j < n; j++) {
                if (codes[j] == code) {
                    dup = true;
                    break;
                }
            }
            if (!dup) codes[n++] = code;
        }
        if (n == 0) return new byte[0];

        for (int i = 1; i < n; i++) {
            int key = codes[i];
            int j = i - 1;
            while (j >= 0 && codes[j] > key) {
                codes[j + 1] = codes[j];
                j--;
            }
            codes[j + 1] = key;
        }

        byte[] out = new byte[n];
        for (int i = 0; i < n; i++) out[i] = (byte)(codes[i] & 0xFF);
        return out;
    }

    private static byte mapGuidanceInfo(RouteGuidance.State s, int manIdx, int laneIdx) {
        int[] primary = laneDirectionsFor(s, manIdx);
        // A fallback branch can describe the lane, but cannot become a
        // highlighted recommendation when its authoritative angle is unknown.
        if (primary == null || laneIdx < 0 || laneIdx >= primary.length
                || primary[laneIdx] < -180 || primary[laneIdx] > 180) return 0;
        int[] status = laneStatusFor(s, manIdx);
        if (status == null || laneIdx < 0 || laneIdx >= status.length) return 0;
        int v = status[laneIdx];
        if (v < 0 || v > 2) return 0;
        return (byte)v;
    }

    /**
     * Create a single CombiBAPNaviManeuverDescriptor.
     */
    private CombiBAPNaviManeuverDescriptor createDescriptor(int main, int dir, int zLevel, byte[] sideStreets) {
        int mappedMain = main;
        if (main == ManeuverMapper.PREPARE_TURN &&
            (dir == ManeuverMapper.DIR_STRAIGHT || dir == ManeuverMapper.DIR_LEFT)) {
            mappedMain = ManeuverMapper.CHANGE_LANE;
        }

        /* Direction is used as-is - ManeuverMapper.applyDsiNavBapDirectionOverride()
         * already handles per-type coarsening.  No second coarsening layer needed. */
        int mappedDir = dir;

        if (sideStreets == null) sideStreets = new byte[0];
        int mappedZ = (zLevel == 1 || zLevel == 2) ? zLevel : 0;
        return new CombiBAPNaviManeuverDescriptor(mappedMain, mappedDir, mappedZ, sideStreets);
    }

    /* ==============================================================
     * Custom Renderer Pipeline (maneuver_render)
     *
     * maneuver_render is owned by the CarPlay supervisor; Java does not spawn or kill it.
     * The renderer registers cluster displayable 98 via screen_manage_window and connects back
     * to our TCP server. Java only activates the cluster context + gfxAvailable and sends
     * CMD_MANEUVER packets. See docs/build-and-deploy/DEPLOY_AND_RELEASE.md.
     * ============================================================== */

    private volatile boolean customRendererStarted = false;
    private boolean rendererPrimed = false;

    /* Last maneuver state sent to renderer — only send CMD_MANEUVER when these change.
     * lastCrVer tracks the slot version so a new maneuver with identical type/angle
     * still triggers a push animation (e.g., consecutive left turns). */
    private LaneGuidanceSnapshot lastCrLaneGuidance;
    private int lastCrIcon = -1;
    private int lastCrDirection = -99;
    private int lastCrExitAngle = -9999;
    private int lastCrDrivingSide = -1;
    private int lastCrVer = -1;
    private long lastCrRouteGeneration = -1L;
    private boolean rendererManeuverPending; // guarded by this, also read by blink worker
    private int lastCrIdx = -1;
    private int[] lastCrJunctionAngles;
    private boolean lastCrSnapToRoad;

    /* Link recovery: count consecutive renderer-side TCP send failures.  When the link to the
     * always-on renderer drops (it was re-exec'd by the framework, or lsd's link reset), drop
     * our view + re-activate on the next update.  We do NOT kill or spawn the process. */
    private int crConsecutiveSendFailures = 0;
    private volatile int rendererSendFailureSerial;
    private static final int CR_SEND_FAIL_THRESHOLD = 3;
    /** V4.1 reconstructed startCustomRenderer behavior.
     * Parameters: none. Returns: as declared; void methods update module state.
     */
private synchronized boolean startCustomRenderer() {
      if (this.csRef == null) {
         return false;
      } else {
         try {
            if (this.rendererClient == null) {
               this.rendererClient = new RendererServer();
               this.rendererClient.setStateListener(new RendererServer.StateListener() { public void onRendererStateChanged(String reason) { BAPBridge.this.notifyPresentationStateChanged("renderer-" + reason); } });
            }

            if (!this.rendererClient.connect()) {
               Log.w("BAPBridge", "CR: bind failed; renderer pipeline disabled");
               return false;
            } else {
               if (this.customRendererStarted && !this.rendererClient.isFrameReady()) {
                  this.forceGfxAvailable(false);
                  this.customRendererStarted = false;
                  this.rendererPrimed = false;
                  this.notifyPresentationStateChanged("renderer-presentation-lost");
               }

               if (this.customRendererStarted) {
                  return true;
               } else if (!this.rendererClient.isReady()) {
                  return false;
               } else if (!this.refreshRendererViewport()) {
                  return false;
               } else {
                  if (!this.rendererPrimed) {
                     this.lastCrLaneGuidance = null;
                     this.lastCrIcon = -1;
                     this.lastCrDirection = -99;
                     this.lastCrExitAngle = -9999;
                     this.lastCrDrivingSide = -1;
                     this.lastCrVer = -1;
                     this.rgiLastContext = -1;
                     this.resetRgiGlassCache();
                     boolean var1 = this.rendererClient.sendManeuver(1, 0, 0, 0, null, 0, 0, 1);
                     this.noteRendererSendResult(var1);
                     this.rendererPrimed = var1;
                     if (!var1) {
                        return false;
                     }
                  }

                  if (!this.rendererClient.isFrameReady()) {
                     return false;
                  } else {
                     this.forceClusterRouteInfoState(true);
                     this.forceGfxAvailable(true);
                     this.customRendererStarted = true;
                     Log.i("BAPBridge", "CR: started");
                     this.notifyPresentationStateChanged("renderer-presentation-ready");
                     return true;
                  }
               }
            }
         } catch (Throwable var2) {
            Log.w("BAPBridge", "CR start failed: " + var2.getClass().getName() + ": " + var2.getMessage());
            return false;
         }
      }
   }


    /**
     * Track renderer-send failures.  When the link to the always-on renderer drops (it was
     * re-exec'd by the framework, or lsd's link reset), drop our view so the update-path retry
     * reconnects + re-activates.  We do NOT kill or respawn the process — the framework owns it.
     */
    private synchronized void noteRendererSendResult(boolean ok) {
        if (ok) {
            crConsecutiveSendFailures = 0;
            return;
        }
        rendererSendFailureSerial++;
        notifyPresentationStateChanged("renderer-update-pending");
        crConsecutiveSendFailures++;
        if (!customRendererStarted) return;
        /* Ignore failures before the first successful connect (sock=null naturally fails). */
        if (rendererClient == null || !rendererClient.everConnected()) return;
        // A live socket with a full queue needs retry, not a disconnect that
        // would throw away accepted maneuvers and flicker an otherwise valid view.
        if (rendererClient.isConnected()) return;
        if (crConsecutiveSendFailures < CR_SEND_FAIL_THRESHOLD) return;

        Log.w(TAG, "CR: renderer link lost (" + CR_SEND_FAIL_THRESHOLD
                + " send fails) — dropping view, will reconnect on next update");
        try { if (rendererClient != null) rendererClient.disconnectClient(); } catch (Throwable t) { /* ignore */ }
        customRendererStarted = false;
        rendererPrimed = false;
        crConsecutiveSendFailures = 0;
        notifyPresentationStateChanged("renderer-send-failures");
    }
    /** V4.1 reconstructed stopCustomRenderer behavior.
     * Parameters: boolean. Returns: as declared; void methods update module state.
     */
private synchronized void stopCustomRenderer(boolean var1) {
      this.lowerBarKomo.clear(this.csRef);

      try {
         this.lastCrLaneGuidance = null;
         if (this.rendererClient != null && !var1) {
            this.rendererClient.sendClear();
            this.resetRgiGlassCache();
         }

         this.forceGfxAvailable(false);
         this.customRendererStarted = false;
         this.rendererPrimed = false;
         Log.i("BAPBridge", "CR: stopped (preserveSurface=" + var1 + ")");
      } catch (Throwable var3) {
         Log.w("BAPBridge", "CR stop failed: " + var3.getClass().getName() + ": " + var3.getMessage());
      }
   }

    /** V4.1 reconstructed refreshRendererViewport behavior.
     * Parameters: none. Returns: as declared; void methods update module state.
     */
public boolean refreshRendererViewport() {
      if (this.rendererClient != null && this.rendererClient.isReady()) {
         this.publishRgiContextIfChanged();
         int[] var1 = ClusterLayerController.maneuverViewport();
         return this.rendererClient.sendVisibleArea(var1[0], var1[1], var1[2], var1[3]);
      } else {
         return true;
      }
   }

    /** V4.1 reconstructed updateRendererIfChanged behavior.
     * Parameters: RouteGuidance.State,int. Returns: as declared; void methods update module state.
     */
private synchronized boolean updateRendererIfChanged(RouteGuidance.State var1, int var2) {
      if (this.rendererClient != null && this.customRendererStarted) {
         try {
            int var3 = primaryManeuverIndex(var1);
            if (var3 < 0) {
               return false;
            } else {
               int[] var4 = mapManeuver(var1, var3);
               RendererMapper.Mapping var5 = ManeuverDistancePolicy.map(
                  this.rendererRealManeuver,
                  var4,
                  var1.mDrivingSide[var3],
                  var1.mType[var3],
                  var1.mTurnAngle[var3],
                  anglePresent(var1, var3),
                  var1.mJunctionAngles[var3]
               );
               String var6 = var1.routeGeneration
                  + "/"
                  + var3
                  + "/"
                  + var1.mVer[var3]
                  + "/"
                  + var1.maneuverCount
                  + "/"
                  + var1.mType[var3]
                  + "/"
                  + var1.mJunctionType[var3]
                  + "/"
                  + this.rendererRealManeuver
                  + "/"
                  + var5.icon;
               if (!var6.equals(this.lastManeuverMappingDiagnostic)) {
                  this.lastManeuverMappingDiagnostic = var6;
                  Log.i(
                     "BAPBridge",
                     "RGI_MAPPING slot="
                        + var3
                        + " version="
                        + var1.mVer[var3]
                        + " count="
                        + var1.maneuverCount
                        + " type="
                        + var1.mType[var3]
                        + " junction="
                        + var1.mJunctionType[var3]
                        + " distance_m="
                        + var1.distManeuverM
                        + " real="
                        + this.rendererRealManeuver
                        + " bap_main="
                        + var4[0]
                        + " renderer_icon="
                        + var5.icon
                  );
               }

               String var7 = "type="
                  + var1.mType[var3]
                  + " junction="
                  + var1.mJunctionType[var3]
                  + " exit_angle="
                  + var1.mExitAngle[var3]
                  + " roads="
                  + angleList(var1.mJunctionAngles[var3])
                  + " side="
                  + var1.mDrivingSide[var3];
               if (!var7.equals(this.lastManeuverRaw)) {
                  this.lastManeuverRaw = var7;
                  Log.w(
                     "BAPBridge",
                     "RGI_MANEUVER_RAW "
                        + var7
                        + " step_m="
                        + var1.mDistance[var3]
                        + " dist_m="
                        + var1.distManeuverM
                        + " real="
                        + this.rendererRealManeuver
                        + " thr_m="
                        + this.rendererRealThresholdM
                        + " icon="
                        + var5.icon
                        + " exit_half="
                        + var5.exitAngle
                        + " snap="
                        + var5.snapToRoad
                  );
               }

               int var8 = var5.icon;
               int var9 = var5.direction;
               int var10 = var5.exitAngle;
               int var11 = var5.drivingSide;
               int[] var12 = var5.junctionAngles;
               int var13 = var1.mVer[var3];
               boolean var14 = var8 == this.lastCrIcon
                  && var9 == this.lastCrDirection
                  && var10 == this.lastCrExitAngle
                  && var11 == this.lastCrDrivingSide
                  && var5.snapToRoad == this.lastCrSnapToRoad
                  && sameIntArray(var12, this.lastCrJunctionAngles);
               if (!var14 || var8 != 7 && (var3 != this.lastCrIdx || var13 != this.lastCrVer || var1.routeGeneration != this.lastCrRouteGeneration)) {
                  int var15 = 0;
                  byte var16 = 0;
                  int var17 = var1.distManeuverM;
                  if (var2 > 0 && var17 > 0 && var17 <= var2) {
                     int var18 = var17 * 100 / var2;
                     if (var18 < 0) {
                        var18 = 0;
                     }

                     if (var18 > 100) {
                        var18 = 100;
                     }

                     var15 = var18 * 16 / 100;
                     var16 = 1;
                  }

                  int var24 = var16 > 0 ? 1 : 0;
                  if (var16 > 0 && var17 * 100 / var2 < 20) {
                     synchronized (this.distanceToManeuverLock) {
                        if (this.hasLastDistM && this.lastDistM == var17 && this.lastBarOn && (this.lastProgressState == 2 || this.lastProgressState == 3)) {
                           var24 = this.lastProgressState;
                           var15 = this.lastBar * 16 / 100;
                        }
                     }
                  }

                  byte var25 = 1;
                  boolean var20 = var8 == this.lastCrIcon
                     && var9 == this.lastCrDirection
                     && var10 == this.lastCrExitAngle
                     && var11 == this.lastCrDrivingSide
                     && var5.snapToRoad == this.lastCrSnapToRoad
                     && var3 == this.lastCrIdx
                     && var13 == this.lastCrVer
                     && var1.routeGeneration == this.lastCrRouteGeneration;
                  boolean var21 = this.rendererClient
                     .sendBapProgressManeuver(var8, var9, var10, var11, var12, var15, var16, var25, var20, var5.snapToRoad, var24);
                  if (var21) {
                     this.startupFramePending = false;
                     this.lastCrIcon = var8;
                     this.lastCrDirection = var9;
                     this.lastCrExitAngle = var10;
                     this.lastCrDrivingSide = var11;
                     this.lastCrVer = var13;
                     this.lastCrRouteGeneration = var1.routeGeneration;
                     this.lastCrIdx = var3;
                     this.lastCrJunctionAngles = var12;
                     this.lastCrSnapToRoad = var5.snapToRoad;
                     this.rendererManeuverPending = false;
                  }

                  this.noteRendererSendResult(var21);
                  return var21;
               } else {
                  this.rendererManeuverPending = false;
                  return false;
               }
            }
         } catch (Throwable var23) {
            Log.w("BAPBridge", "CR update failed: " + var23.getClass().getName() + ": " + var23.getMessage());
            this.noteRendererSendResult(false);
            return false;
         }
      } else {
         return false;
      }
   }


    /**
     * Update arrow progress on distance-only updates, without a maneuver push.
     */
    private synchronized void updateRendererProgress(RouteGuidance.State s, int bargraphDenominatorM) {
        if (rendererClient == null || !customRendererStarted || rendererManeuverPending) return;

        synchronized (distanceToManeuverLock) {
            if (hasLastDistM && lastDistM == s.distManeuverM) {
                noteRendererSendResult(rendererClient.sendProgress(lastBarOn ? (lastBar * 16) / 100 : 0,
                    lastBarOn ? 1 : 0, lastBarOn ? lastProgressState : RendererServer.PROGRESS_OFF));
                return;
            }
        }

        int remainingLevel = 0;
        int progressMode = 0;
        int distM = s.distManeuverM;
        if (bargraphDenominatorM > 0 && distM > 0 && distM <= bargraphDenominatorM) {
            int pct = (distM * 100) / bargraphDenominatorM;
            if (pct < 0) pct = 0;
            if (pct > 100) pct = 100;
            remainingLevel = (pct * 16) / 100;
            if (pct < BARGRAPH_BLINK_PERCENT) {
                /* sendActionBlinkTick() supplies the same explicit phase to HUD
                 * and renderer. A distance-only update must not overwrite it. */
                return;
            }
            progressMode = 1;
        }
        noteRendererSendResult(rendererClient.sendProgress(remainingLevel, progressMode,
            progressMode>0 ? RendererServer.PROGRESS_FILL : RendererServer.PROGRESS_OFF));
    }

    /**
     * Supply graphics-sink notifications only for MOST cluster maps.
     * MU1316 stores dataRate on ClusterViewMode, not KOMOService. The stock
     * updateDataRate callback updates both that cache and the output rate; it
     * must precede updateGfxState, which replays the cached rate when enabled.
     */
    private void forceGfxAvailable(boolean available) {
        /* KOMO gfxAvailable/dataRate gate the stock view modes only on a MOST cluster map
         * (Util.isClusterMapMOST).  On this FPK cluster (sysConst 541 == 2) the whole chain is a
         * no-op EXCEPT one side effect: ClusterViewMode.setDataRate -> refreshMapVisibility ->
         * showKombiMap(viewMode == 3), and viewMode is pinned at COMPASS on FPK, so every rate
         * change parked the stock kombi map in its hidden context (frozen ~10 fps, roller zoom
         * swallowed) until the VC re-sent MapViewAndOrientation on a tab switch - visible right
         * after a disconnect that followed a route (seen 2026-09-21).  Stock itself never calls
         * refreshMapVisibility on FPK (refreshViewMode returns early). */
        IFrameworkAccess fw = CarPlayHook.getFrameworkAccess();
        if (fw == null || !de.audi.tghu.navi.app.util.Util.isClusterMapMOST(fw)) return;
        int desiredRate = available ? 2 : 0;
        try {
            if (komoService != null) {
                komoService.updateDataRate(desiredRate, 1);
                komoService.updateGfxState(available ? 1 : 0, 1);
            } else if (csRef != null) {
                // Preserve recovery when the service reference was not acquired.
                ClusterViewMode viewMode = csRef.getClusterViewMode();
                viewMode.setDataRate(desiredRate);
                viewMode.setGFXAvailable(available);
                csRef.setKOMODataRate(desiredRate);
            } else {
                return;
            }
            Log.i(TAG, "KOMO: gfxAvailable=" + available + " dataRate=" + desiredRate);
        } catch (Throwable t) {
            Log.w(TAG, "KOMO: graphics state update failed: " + t.getMessage());
        }
    }

    /* ============================================================
     * Utilities
     * ============================================================ */

    static long getUtcMillis() {
        try {
            IFrameworkAccess fw = CarPlayHook.getFrameworkAccess();
            if (fw != null) {
                return fw.getUTCTime();
            }
        } catch (Exception e) {
            /* ignore */
        }
        return System.currentTimeMillis();
    }

    private static int getHuNavigationTimeFormat() {
        try {
            int v = DateMetric.timeFormat;
            int bap = (v == 11) ? 1 : 0;
            return bap;
        } catch (Throwable t) {
            preferenceFallback(1, "time format");
        }
        return 0;
    }
    /** V4.1 reconstructed convertUtcToLocalMs behavior.
     * Parameters: long. Returns: as declared; void methods update module state.
     */
static long convertUtcToLocalMs(long var0) {
      try {
         IFrameworkAccess var2 = CarPlayHook.getFrameworkAccess();
         if (var2 != null) {
            return var2.convertUTCTimeToLocalTime(var0);
         }
      } catch (Throwable var3) {
         preferenceFallback(2, "timezone");
      }

      preferenceFallback(2, "timezone");
      return var0;
   }


    /**
     * Send ExitView with toggling variant to force AppConnectorNavi to always
     * consider it "changed" (sendStatusIfChanged).  Without this toggle,
     * FctID 49 is skipped when variant+num match the previous send, causing
     * FSG sync(1) for {23,18,49} to stall and blocking descriptor delivery.
     */
    private void sendExitView() {
        exitViewNum = 0;
        exitViewSendCount++;
        int variant = (exitViewSendCount % 2 == 0) ? EXITVIEW_EU : EXITVIEW_NAR;
        appConnectorNavi.updateExitView(variant, exitViewNum);
    }

    private static String hexBytes(byte[] b) {
        if (b == null || b.length == 0) return "[]";
        StringBuffer sb = new StringBuffer("[");
        for (int i = 0; i < b.length; i++) {
            if (i > 0) sb.append(",");
            sb.append("0x");
            sb.append(Integer.toHexString(b[i] & 0xFF));
        }
        sb.append("]");
        return sb.toString();
    }

    private static String limitUtf8(String s, int maxBytes) {
        if (s == null) return "";
        if (maxBytes <= 0) return "";
        try {
            byte[] b = s.getBytes("UTF-8");
            if (b.length <= maxBytes) return s;
            int lo = 0;
            int hi = s.length();
            while (lo < hi) {
                int mid = (lo + hi + 1) / 2;
                byte[] bm = s.substring(0, mid).getBytes("UTF-8");
                if (bm.length <= maxBytes) {
                    lo = mid;
                } else {
                    hi = mid - 1;
                }
            }
            /* A substring ending between a surrogate pair encodes a replacement
             * character. Keep the actual Unicode scalar intact at the limit. */
            if (lo > 0 && lo < s.length()
                    && s.charAt(lo - 1) >= '\uD800' && s.charAt(lo - 1) <= '\uDBFF'
                    && s.charAt(lo) >= '\uDC00' && s.charAt(lo) <= '\uDFFF') lo--;
            return s.substring(0, lo);
        } catch (Exception e) {
            if (s.length() <= maxBytes) return s;
            return s.substring(0, maxBytes);
        }
    }

    /** Collapse transport whitespace while preserving the user's Unicode text. */
    private static String normalizeRouteText(String value) {
        if (value == null || value.length() == 0) return "";
        StringBuffer out = new StringBuffer(value.length());
        boolean pendingSpace = false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || Character.isWhitespace(c)) {
                pendingSpace = out.length() > 0;
            } else {
                if (pendingSpace) out.append(' ');
                out.append(c);
                pendingSpace = false;
            }
        }
        return out.toString();
    }

    private static String keepLastColonPart(String v) {
        if (v == null) return "";
        int pos = v.lastIndexOf(':');
        if (pos >= 0 && pos + 1 < v.length()) {
            String tail = v.substring(pos + 1).trim();
            if (tail.length() > 0) return tail;
        }
        return v;
    }

    private static int getFirstManeuverIndex(RouteGuidance.State s) {
        int maxIdx = (s.mType != null) ? s.mType.length : 0;
        if (s.maneuverOrder != null && s.maneuverOrder.length == 0) {
            return -1;
        }
        if (s.maneuverOrder != null && s.maneuverOrder.length > 0) {
            for (int i = 0; i < s.maneuverOrder.length; i++) {
                int idx = s.maneuverOrder[i];
                if (idx >= 0 && idx < maxIdx) return idx;
            }
        }
        return -1;
    }

    private static int primaryManeuverIndex(RouteGuidance.State s) {
        int[] list = getManeuverIndexList(s);
        if (list == null || list.length == 0 || s.mType == null) return -1;
        int idx = list[0];
        return idx >= 0 && idx < s.mType.length && ManeuverMapper.isValidType(s.mType[idx]) ? idx : -1;
    }

    private static boolean anglePresent(RouteGuidance.State s, int idx) {
        return (s.mTurnAnglePresent != null && idx < s.mTurnAnglePresent.length && s.mTurnAnglePresent[idx])
            || s.mTurnAngle[idx] != -1; // compatibility for callers constructing State directly
    }

    private static int[] mapManeuver(RouteGuidance.State s, int idx) {
        return ManeuverMapper.map(s.mType[idx], s.mTurnAngle[idx], s.mJunctionType[idx],
            s.mDrivingSide[idx], anglePresent(s, idx));
    }

    private static byte[] maneuverSideStreets(RouteGuidance.State s, int idx, int main) {
        if (main == ManeuverMapper.NO_INFO || main == ManeuverMapper.NO_SYMBOL) return new byte[0];
        int angle = s.mExitAngle[idx];
        if (angle == -1 && !anglePresent(s, idx)) angle = 1000;
        return SideStreets.calcSideStreetsBytes(s.mType[idx], s.mJunctionType[idx], s.mDrivingSide[idx],
            s.mJunctionAngles[idx], angle);
    }

    private static boolean sameIntArray(int[] a, int[] b) {
        if (a == b) return true;
        if (a == null || b == null || a.length != b.length) return false;
        for (int i = 0; i < a.length; i++) if (a[i] != b[i]) return false;
        return true;
    }

    private static int[] getManeuverIndexList(RouteGuidance.State s) {
        if (s.maneuverOrder != null && s.maneuverOrder.length == 0) {
            return null;
        }
        if (s.maneuverOrder != null && s.maneuverOrder.length > 0) {
            return s.maneuverOrder;
        }
        /*
         * Do not synthesize [0..maneuver_count) when iOS has not published
         * an explicit maneuver_list yet.  During reroute, count often arrives
         * before the new slot payloads; falling back to numeric slot order can
         * briefly expose stale pre-reroute slots to BAP and maneuver_render.
         */
        return null;
    }

    private static int getBargraphDenominatorM(RouteGuidance.State s, int manIdx, int prepareThresholdM) {
        if (manIdx < 0 || s == null || s.mDistance == null || manIdx >= s.mDistance.length) {
            return -1;
        }
        int policyCap = (prepareThresholdM * BARGRAPH_ACTION_PERCENT_OF_PREPARE) / 100;
        if (policyCap <= 0) return -1;
        int denominator = s.mDistance[manIdx];
        /*
         * Step length is CPManeuver.initialDistance, derived from
         * initialTravelEstimates.distanceRemaining.  Third-party nav apps that
         * never set initialTravelEstimates (Google Maps) omit iAP2 TLV 0x0005
         * entirely, so mDistance stays -1 and the bargraph used to be dead for
         * the whole route.  Unknown step length -> run the bargraph over the
         * policy cap, same window the capped case uses.
         */
        if (denominator <= 0 || denominator > policyCap) {
            return policyCap;
        }
        return denominator;
    }


   private boolean rendererRealManeuver = false;
   private boolean lastAlwaysShowNext;
   private boolean previewModeLogged;

   private int rendererRealThresholdM = 0;

   private String lastManeuverRaw = "";

   private boolean oemManeuverSuppressed = false;

   private boolean oemSuppressGateLogged = false;

   private int rgiLastDistMan = Integer.MIN_VALUE;

   private int rgiLastDistDest = Integer.MIN_VALUE;

   private int rgiLastEta = Integer.MIN_VALUE;

   private long rgiLastTimeRem = Long.MIN_VALUE;

   private int rgiLastContext = -1;

   private String rgiLastAction = null;

   private String rgiLastStripRoad = null;

   private int rgiLastStripKey = Integer.MIN_VALUE;

   private int rgiStripIcon;

   private int rgiStripDirection;

   private int rgiStripAngle;

   private int rgiStripValid;

   private static final String P_STRAIGHT = "直行";

   private static final String P_LEFT = "左转";

   private static final String P_RIGHT = "右转";

   private static final String P_BEAR_LEFT = "向左前方行驶";

   private static final String P_BEAR_RIGHT = "向右前方行驶";

   private static final String P_SHARP_LEFT = "向左后方行驶";

   private static final String P_SHARP_RIGHT = "向右后方行驶";

   private static final String P_UTURN = "掉头";

   private static final String P_MERGE_LEFT = "向左汇入";

   private static final String P_MERGE_RIGHT = "向右汇入";

   private static final String P_EXIT_LEFT = "靠左驶出";

   private static final String P_EXIT_RIGHT = "靠右驶出";

   private static final String P_ROUNDABOUT = "进入环岛";

   private static final String P_ROUNDABOUT_EXIT = "驶出环岛";

   private static final String P_ARRIVED = "到达目的地";

   private static final String P_LANE_LEFT = "向左变道";

   private static final String P_LANE_RIGHT = "向右变道";

    /** V4.1 reconstructed computeOemManeuverSuppressed behavior.
     * Parameters: none. Returns: as declared; void methods update module state.
     */
private void computeOemManeuverSuppressed() {
      String var1 = StateFile.get("rgi", "mode", "off");
      boolean var2 = "hide".equals(StateFile.get("rgi", "kdk_window", "show"));
      boolean var3 = var1.startsWith("pack_");
      boolean var4 = ClusterLayerController.isGlassLayout();
      this.oemManeuverSuppressed = var4 || var2;
      this.oemSuppressGateLogged = false;
      ClusterLayerController.setKdkIndependent(this.oemManeuverSuppressed);
      ClusterLayerController.setCustomRgiPack(var3);
      Log.w(
         "BAPBridge",
         "OEM maneuver popup "
            + (this.oemManeuverSuppressed ? "SUPPRESSED" : "shown")
            + " (rgi_mode="
            + var1
            + ", kdk_window="
            + (var2 ? "hide" : "show")
            + ", customPack="
            + var3
            + ", glass="
            + var4
            + ")"
      );
   }


    /** V4.1 reconstructed angleList behavior.
     * Parameters: int[]. Returns: as declared; void methods update module state.
     */
private static String angleList(int[] var0) {
      if (var0 != null && var0.length != 0) {
         StringBuffer var1 = new StringBuffer();

         for (int var2 = 0; var2 < var0.length; var2++) {
            if (var2 > 0) {
               var1.append(',');
            }

            var1.append(var0[var2]);
         }

         return var1.toString();
      } else {
         return "-";
      }
   }


    /** V4.1 reconstructed resetRgiGlassCache behavior.
     * Parameters: none. Returns: as declared; void methods update module state.
     */
private void resetRgiGlassCache() {
      this.rgiLastAction = null;
      this.rgiLastStripRoad = null;
      this.rgiLastStripKey = Integer.MIN_VALUE;
   }


    /** V4.1 reconstructed publishRgiCardFields behavior.
     * Parameters: RouteGuidance.State. Returns: as declared; void methods update module state.
     */
private synchronized void publishRgiCardFields(RouteGuidance.State var1) {
      if (this.rendererClient != null && this.rendererClient.isConnected()) {
         int var2 = rgiContext();
         int var3 = -2147483647;
         if (ClusterLayerController.isGlassLayout()) {
            String[] var4 = new String[2];
            int[] var5 = new int[4];
            computeGlassCard(var1, var4, var5);
            this.publishRgiText(3, var4[0], true);
            this.publishRgiText(4, var4[1], false);
            this.rgiStripIcon = var5[0];
            this.rgiStripDirection = var5[1];
            this.rgiStripAngle = var5[2];
            this.rgiStripValid = var5[3];
            var3 = var5[3] << 30 ^ var5[0] << 24 ^ (var5[1] & 0xFF) << 16 ^ var5[2] & 65535;
         }

         if (var1.distManeuverM != this.rgiLastDistMan
            || var1.distDestM != this.rgiLastDistDest
            || var1.etaSeconds != this.rgiLastEta
            || var1.timeRemainingSeconds != this.rgiLastTimeRem
            || var2 != this.rgiLastContext
            || var3 != this.rgiLastStripKey) {
            boolean var6 = RgiCardFields.publish(
               this.rendererClient,
               var1.distManeuverM,
               var1.distDestM,
               cardEtaLocalSeconds(var1.etaSeconds),
               var1.timeRemainingSeconds,
               var2,
               this.rgiStripValid != 0,
               this.rgiStripIcon,
               this.rgiStripDirection,
               this.rgiStripAngle
            );
            if (var6) {
               this.rgiLastDistMan = var1.distManeuverM;
               this.rgiLastDistDest = var1.distDestM;
               this.rgiLastEta = var1.etaSeconds;
               this.rgiLastTimeRem = var1.timeRemainingSeconds;
               this.rgiLastContext = var2;
               this.rgiLastStripKey = var3;
            }
         }
      }
   }


    /** V4.1 reconstructed publishRgiText behavior.
     * Parameters: int,String,boolean. Returns: as declared; void methods update module state.
     */
private void publishRgiText(int var1, String var2, boolean var3) {
      String var4 = var3 ? this.rgiLastAction : this.rgiLastStripRoad;
      if (!var2.equals(var4)) {
         if (this.rendererClient.sendRgiText(var1, var2)) {
            if (var3) {
               this.rgiLastAction = var2;
            } else {
               this.rgiLastStripRoad = var2;
            }
         }
      }
   }


    /** V4.1 reconstructed computeGlassCard behavior.
     * Parameters: RouteGuidance.State,String[],int[]. Returns: as declared; void methods update module state.
     */
private static void computeGlassCard(RouteGuidance.State var0, String[] var1, int[] var2) {
      var1[0] = "";
      var1[1] = "";
      var2[0] = var2[1] = var2[2] = var2[3] = 0;
      int var3 = primaryManeuverIndex(var0);
      if (var3 >= 0) {
         RendererMapper.Mapping var4 = glassMapping(var0, var3);
         String var5 = var0.mName != null && var3 < var0.mName.length ? normalizeRouteText(var0.mName[var3]) : "";
         var1[0] = var5.length() > 0 ? var5 : maneuverPhrase(var4);
         String var6 = glassRoad(var0, var3);
         RendererMapper.Mapping var7 = var4;
         if (var6.length() == 0) {
            int[] var8 = getManeuverIndexList(var0);
            if (var8 != null && var8.length > 1) {
               int var9 = var8[1];
               if (var9 >= 0 && var9 < var0.mType.length && ManeuverMapper.isValidType(var0.mType[var9])) {
                  var6 = glassRoad(var0, var9);
                  var7 = glassMapping(var0, var9);
               }
            }
         }

         var1[1] = var6;
         if (var6.length() > 0 && var7.icon != 0) {
            var2[0] = var7.icon;
            var2[1] = var7.direction;
            var2[2] = var7.exitAngle / 2;
            var2[3] = 1;
         }
      }
   }


    /** V4.1 reconstructed glassRoad behavior.
     * Parameters: RouteGuidance.State,int. Returns: as declared; void methods update module state.
     */
private static String glassRoad(RouteGuidance.State var0, int var1) {
      return var0.mAfterRoad != null && var1 < var0.mAfterRoad.length ? normalizeRouteText(keepLastColonPart(var0.mAfterRoad[var1])) : "";
   }


    /** V4.1 reconstructed glassMapping behavior.
     * Parameters: RouteGuidance.State,int. Returns: as declared; void methods update module state.
     */
private static RendererMapper.Mapping glassMapping(RouteGuidance.State var0, int var1) {
      int[] var2 = mapManeuver(var0, var1);
      return RendererMapper.map(
         var2[0], var2[1], var0.mDrivingSide[var1], var0.mType[var1], var0.mTurnAngle[var1], anglePresent(var0, var1), var0.mJunctionAngles[var1]
      );
   }


    /** V4.1 reconstructed maneuverPhrase behavior.
     * Parameters: RendererMapper.Mapping. Returns: as declared; void methods update module state.
     */
static String maneuverPhrase(RendererMapper.Mapping var0) {
      if (var0 == null) {
         return "";
      } else {
         int var1 = var0.exitAngle / 2;
         int var2 = var1 < 0 ? -var1 : var1;
         switch (var0.icon) {
            case 1:
               return "直行";
            case 2:
               if (var2 <= 22) {
                  return "直行";
               } else if (var2 <= 67) {
                  return var1 < 0 ? "向左前方行驶" : "向右前方行驶";
               } else {
                  if (var2 <= 157) {
                     return var1 < 0 ? "左转" : "右转";
                  }

                  return var1 < 0 ? "向左后方行驶" : "向右后方行驶";
               }
            case 3:
               return "掉头";
            case 4:
               return var0.direction < 0 ? "向左汇入" : "向右汇入";
            case 5:
               return var0.direction < 0 ? "靠左驶出" : "靠右驶出";
            case 6:
               return "进入环岛";
            case 7:
               return "到达目的地";
            case 8:
               return var0.direction < 0 ? "向左变道" : "向右变道";
            case 9:
               return "驶出环岛";
            default:
               return "";
         }
      }
   }


    /** V4.1 reconstructed publishRgiContextIfChanged behavior.
     * Parameters: none. Returns: as declared; void methods update module state.
     */
private synchronized void publishRgiContextIfChanged() {
      if (this.rendererClient != null && this.rendererClient.isConnected()) {
         int var1 = rgiContext();
         if (var1 != this.rgiLastContext) {
            if (RgiCardFields.publish(
               this.rendererClient,
               this.rgiLastDistMan,
               this.rgiLastDistDest,
               cardEtaLocalSeconds(this.rgiLastEta),
               this.rgiLastTimeRem,
               var1,
               this.rgiStripValid != 0,
               this.rgiStripIcon,
               this.rgiStripDirection,
               this.rgiStripAngle
            )) {
               this.rgiLastContext = var1;
            }
         }
      }
   }


    /** V4.1 reconstructed cardEtaLocalSeconds behavior.
     * Parameters: int. Returns: as declared; void methods update module state.
     */
private static long cardEtaLocalSeconds(int var0) {
      return var0 < 0 ? -1L : convertUtcToLocalMs(var0 * 1000L) / 1000L;
   }


    /** V4.1 reconstructed rgiContext behavior.
     * Parameters: none. Returns: as declared; void methods update module state.
     */
private static int rgiContext() {
      boolean var0 = !ScreenModule.isSmallScreenViewArea();
      boolean var1 = ClusterStateController.isSportLayout();
      return RgiCardFields.context(var1, var0, false, false);
   }

}
