/*
 * CarPlay Route Guidance Module
 *
 * Subscribes to EVT_RGD_UPDATE on CarplayBus, parses route state,
 * sends to BAP cluster.
 *
 * Payload is text in key:type:value format carried over into the bus
 * for minimal consumer churn:
 *   @routeguidance
 *   route_state:n:<0-6>
 *   dist_maneuver_m:n:<meters>
 *   m0_type:n:<maneuver type>
 *   ...
 *
 * Copyright (c) 2026 LuKa (@LuKa_dev)
 */
package com.luka.carplay.routeguidance;

import com.luka.carplay.cluster.ClusterLayerController;
import com.luka.carplay.core.ScreenModule;
import com.luka.carplay.framework.CrashTrace;
import com.luka.carplay.framework.ElapsedClock;

import com.luka.carplay.bus.CarplayBus;
import com.luka.carplay.framework.Log;

public class RouteGuidance implements CarplayBus.Listener {

    private static final String TAG = "RouteGuidance";
    private static final int MAX_MANEUVERS = 32;
    /*
     * RouteGuidanceState values verified from MHI3 dio_manager:
     * 0=NO_ROUTE_SET, 1=ROUTE_SET, 2=ARRIVED, 3=LOADING, 4=LOCATING, 5=REROUTING, 6=PROCEED_TO_ROUTE
     */
    private static final int ROUTE_STATE_NO_ROUTE_SET = 0;
    private static final int ROUTE_STATE_ROUTE_SET = 1;
    private static final int ROUTE_STATE_REROUTING = 5;
    /* MHI3 accepts every maneuver update while routeGuidanceState == 5; that rule
     * lives in the hook (rgd_hook.c, RGD_STATE_REROUTING), not here. */

    /* State */
    private BAPBridge bap;
    /* NO RGI install: route text in the stock lower bar only. Never exposes the
     * RGI presentation (ctx 80 / displayable 98) and never starts the renderer. */
    private final boolean textOnly;
    private volatile boolean running;
    private boolean rgActive = false;
    /* Separate from rgActive: route intent/BAP ownership may already be active while stock
     * ctx 74 is still held.  FRAME_READY gates the route-text scroll and cached-state replay. */
    private boolean presentationConfirmed = false;
    /* One WARN per pending episode; the retry runs on every RG update. */
    private boolean bapStartPendingLogged = false;
    private boolean hasRouteUpdate = false;
    private boolean routeWantsActive = false;

    /* Renderer readiness is independent of iOS RGI deltas. A tiny dedicated worker advances
     * the cached presentation state on READY/FRAME_READY/death and on a bounded retry tick. */
    private final Object presentationLock = new Object();
    private Thread presentationThread;
    private long lastPresentationStartMs;
    private boolean presentationWake;
    private boolean presentationDrivePending;
    private boolean infoPresentationRefreshPending;
    private boolean rendererViewportRefreshPending;
    /* Guarded by presentationLock. View always writes phase 0; the steering-
     * wheel encoder press toggles it. The worker is the sole BAP publisher. */
    private int desiredInfoPhase;
    private long infoReturnDeadline;
    private int presentationGeneration;
    private static final long PRESENTATION_RETRY_MS = 500L;
    private static final long INFO_TIME_HOLD_MS = 20000L;

    private final com.luka.carplay.core.ScreenModule.ViewAreaModeListener viewAreaModeListener =
        new com.luka.carplay.core.ScreenModule.ViewAreaModeListener() {
            public void onViewAreaModeChanged(int mode) {
                requestViewAreaRefresh(mode);
            }
        };

    private final com.luka.carplay.core.ScreenModule.InfoModeListener infoModeListener =
        new com.luka.carplay.core.ScreenModule.InfoModeListener() {
            public void onInfoModeToggle() {
                requestInfoModeToggle();
            }
        };

    private final com.luka.carplay.cluster.ClusterLayerController.ViewportListener viewportListener =
        new com.luka.carplay.cluster.ClusterLayerController.ViewportListener() {
            public void onManeuverViewportChanged() {
                synchronized (presentationLock) {
                    if (!running) return;
                    rendererViewportRefreshPending = true;
                    presentationWake = true;
                    presentationLock.notifyAll();
                }
            }
        };

    private final BAPBridge.PresentationListener bapPresentationListener =
        new BAPBridge.PresentationListener() {
            public void onPresentationStateChanged(String reason) {
                requestPresentationCheck(reason);
            }
        };

    /* Parsed state (reused to avoid allocations) */
    private State state = new State();

   public static class State {
      public static final int DIRTY_ROUTE_STATE = 1;
      public static final int DIRTY_MANEUVER_STATE = 2;
      public static final int DIRTY_MANEUVER_COUNT = 4;
      public static final int DIRTY_MANEUVER_LIST = 8;
      public static final int DIRTY_DIST_DEST = 16;
      public static final int DIRTY_DIST_MAN = 128;
      public static final int DIRTY_ETA = 1024;
      public static final int DIRTY_TIME_REMAINING = 2048;
      public static final int DIRTY_CURRENT_ROAD = 4096;
      public static final int DIRTY_DESTINATION = 8192;
      public static final int DIRTY_DISCONNECT = 16384;
      public static final int DIRTY_MANEUVER_ICON = 32768;
      public static final int DIRTY_MANEUVER_TEXT = 65536;
      public static final int DIRTY_VISIBLE_IN_APP = 131072;
      public static final int DIRTY_SOURCE_SUPPORTS_RG = 1048576;
      public static final int DIRTY_LANE_GUIDANCE = 2097152;
      public static final int MAN_DIR_ICON = 1;
      public static final int MAN_DIR_TEXT = 2;
      public int dirtyMask = 0;
      public int[] mDirty = new int[32];
      public int routeState = -1;
      public long routeGeneration = -1L;
      public int maneuverState = -1;
      public int maneuverCount = 0;
      public int[] maneuverOrder = null;
      public int visibleInApp = -1;
      public int sourceSupportsRg = -1;
      public int laneGuidanceShowing = -1;
      public int laneGuidanceTotal = -1;
      public int laneGuidanceIndex = -1;
      public int laneGuidanceSlot = -1;
      public int distDestM = -1;
      public int distManeuverM = -1;
      public int etaSeconds = -1;
      public int etaRawSeconds = -1;
      final EtaClock etaClock = new EtaClock();
      public long timeRemainingSeconds = -1L;
      public long timeRemainingSampleSeconds = -1L;
      public String currentRoad = null;
      public String destination = null;
      public String sourceName = null;
      public String disconnectReason = null;
      public int[] mType = new int[32];
      public int[] mTurnAngle = new int[32];
      public boolean[] mTurnAnglePresent = new boolean[32];
      public int[] mZLevel = new int[32];
      public int[] mJunctionType = new int[32];
      public int[] mDrivingSide = new int[32];
      public int[] mDistance = new int[32];
      public String[] mName = new String[32];
      public String[] mAfterRoad = new String[32];
      public String[] mExitInfo = new String[32];
      public int[][] mJunctionAngles = new int[32][];
      public int[] mExitAngle = new int[32];
      public int[] mLinkedLaneGuidanceIndex = new int[32];
      public int[] mLinkedLaneGuidanceSlot = new int[32];
      public int[] mVer = new int[32];
      public int[][] mLanePositions = new int[32][];
      public int[] mLaneCount = new int[32];
      public int[][] mLaneDirections = new int[32][];
      public int[][] mLaneStatus = new int[32][];
      public int[][][] mLaneAngles = new int[32][][];
      public int[] lgIndex = new int[32];
      public int[][] lgLanePositions = new int[32][];
      public int[] lgLaneCount = new int[32];
      public int[] lgLaneComplete = new int[32];
      public int[][] lgLaneDirections = new int[32][];
      public int[][] lgLaneStatus = new int[32][];
      public int[][][] lgLaneAngles = new int[32][][];

      public State() {
         this.reset();
      }

      public void reset() {
         this.routeState = -1;
         this.routeGeneration = -1L;
         this.maneuverState = -1;
         this.maneuverCount = 0;
         this.maneuverOrder = null;
         this.distDestM = -1;
         this.distManeuverM = -1;
         this.etaSeconds = -1;
         this.etaRawSeconds = -1;
         this.etaClock.reset();
         this.timeRemainingSeconds = -1L;
         this.timeRemainingSampleSeconds = -1L;
         this.currentRoad = null;
         this.destination = null;
         this.disconnectReason = null;
         this.visibleInApp = -1;
         this.sourceSupportsRg = -1;
         this.laneGuidanceShowing = -1;
         this.laneGuidanceTotal = -1;
         this.laneGuidanceIndex = -1;
         this.laneGuidanceSlot = -1;
         this.clearAllManeuverSlots();
         this.clearDirty();
      }

      public void clearAllManeuverSlots() {
         for (int var1 = 0; var1 < 32; var1++) {
            this.clearManeuverSlot(var1);
            this.lgIndex[var1] = -1;
            this.lgLanePositions[var1] = null;
            this.lgLaneCount[var1] = -1;
            this.lgLaneComplete[var1] = -1;
            this.lgLaneDirections[var1] = null;
            this.lgLaneStatus[var1] = null;
            this.lgLaneAngles[var1] = (int[][])null;
         }
      }

      public void clearManeuverSlot(int var1) {
         this.mType[var1] = -1;
         this.mTurnAngle[var1] = -1;
         this.mTurnAnglePresent[var1] = false;
         this.mZLevel[var1] = -1;
         this.mJunctionType[var1] = -1;
         this.mDrivingSide[var1] = -1;
         this.mDistance[var1] = -1;
         this.mName[var1] = null;
         this.mAfterRoad[var1] = null;
         this.mExitInfo[var1] = null;
         this.mJunctionAngles[var1] = null;
         this.mExitAngle[var1] = 1000;
         this.mVer[var1] = -1;
         this.mLinkedLaneGuidanceIndex[var1] = -1;
         this.mLinkedLaneGuidanceSlot[var1] = -1;
         this.mLanePositions[var1] = null;
         this.mLaneCount[var1] = -1;
         this.mLaneDirections[var1] = null;
         this.mLaneStatus[var1] = null;
         this.mLaneAngles[var1] = (int[][])null;
      }

      public void clearDirty() {
         this.dirtyMask = 0;

         for (int var1 = 0; var1 < 32; var1++) {
            this.mDirty[var1] = 0;
         }
      }

      public void markDirty(int var1) {
         this.dirtyMask |= var1;
      }

      public void markManeuverDirty(int var1, int var2) {
         if (var1 >= 0 && var1 < 32) {
            this.mDirty[var1] = this.mDirty[var1] | var2;
            if ((var2 & 1) != 0) {
               this.dirtyMask |= 32768;
            }

            if ((var2 & 2) != 0) {
               this.dirtyMask |= 65536;
            }
         }
      }

      public void markAllDirtyForReplay() {
         this.dirtyMask |= 3390623;

         for (int var1 = 0; var1 < 32; var1++) {
            this.mDirty[var1] = this.mDirty[var1] | 3;
         }
      }
   }

    /* ============================================================
     * Lifecycle
     * ============================================================ */

    /**
     * Initialize with BAP service.
     */
    public RouteGuidance() { this(false); }

    public RouteGuidance(boolean lowerBarTextOnly) { textOnly = lowerBarTextOnly; }

    public boolean isTextOnly() { return textOnly; }

    public boolean init(Object naviService) {
        bap = new BAPBridge();
        if (!bap.init(naviService, textOnly)) {
            Log.e(TAG, "BAPBridge init failed");
            bap = null;
            return false;
        }
        bap.setPresentationListener(bapPresentationListener);
        com.luka.carplay.core.ScreenModule.setViewAreaModeListener(viewAreaModeListener);
        com.luka.carplay.core.ScreenModule.setInfoModeListener(infoModeListener);
        com.luka.carplay.cluster.ClusterLayerController.setViewportListener(viewportListener);

        Log.i(TAG, "Initialized");
        return true;
    }

    /**
     * Start route guidance.
     */
    public void start() {
        if (running) return;
        synchronized (this) {
            running = true;
            rgActive = false;
            presentationConfirmed = false;
            hasRouteUpdate = false;
            routeWantsActive = false;
            state.reset();
        }
        /* stop() clears static listeners so a restarted module never retains a
         * stale RouteGuidance instance. Re-register both session inputs here. */
        com.luka.carplay.core.ScreenModule.setViewAreaModeListener(viewAreaModeListener);
        com.luka.carplay.core.ScreenModule.setInfoModeListener(infoModeListener);
        com.luka.carplay.cluster.ClusterLayerController.setViewportListener(viewportListener);
        if (bap != null) bap.setPresentationListener(bapPresentationListener);
        final int generation;
        synchronized (presentationLock) {
            generation = ++presentationGeneration;
            presentationWake = false;
            presentationDrivePending = false;
            infoPresentationRefreshPending = false;
            rendererViewportRefreshPending = false;
            desiredInfoPhase = 0;
            infoReturnDeadline = 0L;
            startPresentationWorkerLocked(generation);
        }
        com.luka.carplay.core.ScreenModule.setNavActive(false);

        CarplayBus bus = CarplayBus.getInstance();
        bus.on(CarplayBus.EVT_RGD_UPDATE, this);
        bus.start();   /* idempotent */

        /* Cold-boot catch-up: when the phone is already connected, the hook
         * may have sent its automatic sticky snapshot before this listener
         * existed and CarplayBus correctly dropped it.  Request the same
         * snapshot again now that EVT_RGD_UPDATE has a consumer.  If the hook
         * is not connected yet this send simply fails; its normal connect-time
         * replay will arrive later, after the listener is already installed. */
        boolean syncRequested = bus.send(CarplayBus.CMD_SYNC_REQ, 0, null, 0);

        Log.i(TAG, "Started (subscribed to EVT_RGD_UPDATE, sync=" + syncRequested + ")");
    }

    /**
     * Stop route guidance.
     */
    public void stop() {
        if (!running) {
            com.luka.carplay.core.ScreenModule.clearViewAreaModeListener(viewAreaModeListener);
            com.luka.carplay.core.ScreenModule.clearInfoModeListener(infoModeListener);
            com.luka.carplay.cluster.ClusterLayerController.clearViewportListener(viewportListener);
            if (bap != null) bap.setPresentationListener(null);
            return;
        }
        CarplayBus.getInstance().off(CarplayBus.EVT_RGD_UPDATE);
        Thread worker;
        synchronized (presentationLock) {
            running = false;
            presentationGeneration++;
            presentationWake = true;
            presentationDrivePending = false;
            infoPresentationRefreshPending = false;
            rendererViewportRefreshPending = false;
            desiredInfoPhase = 0;
            infoReturnDeadline = 0L;
            presentationLock.notifyAll();
            worker = presentationThread;
            presentationThread = null;
        }
        synchronized (this) {
            rgActive = false;
            presentationConfirmed = false;
            hasRouteUpdate = false;
            routeWantsActive = false;
            com.luka.carplay.core.ScreenModule.setNavActive(false);
            if (bap != null) {
                try { bap.onStop(); }
                catch (Throwable t) { Log.e(TAG, "RGI stop reset failed", t); }
                try { bap.onShutdown(); }
                catch (Throwable t) { Log.e(TAG, "RGI shutdown failed", t); }
                bap.setPresentationListener(null);
            }
        }
        com.luka.carplay.core.ScreenModule.clearViewAreaModeListener(viewAreaModeListener);
        com.luka.carplay.core.ScreenModule.clearInfoModeListener(infoModeListener);
        com.luka.carplay.cluster.ClusterLayerController.clearViewportListener(viewportListener);
        if (worker != null && worker != Thread.currentThread()) {
            try { worker.join(1000L); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }

        Log.i(TAG, "Stopped");
    }

    public boolean isRunning() {
        return running;
    }

    public synchronized void refreshServices() {
        if (bap != null) bap.refreshClusterAccess();
        if (!running) return;
        CarplayBus.getInstance().start(); // Restarts a failed transport worker.
        synchronized (presentationLock) {
            long now = com.luka.carplay.framework.ElapsedClock.nowMs();
            if ((presentationThread == null || !presentationThread.isAlive()) &&
                    (now < lastPresentationStartMs || now - lastPresentationStartMs >= 2000L)) {
                presentationDrivePending = true;
                rendererViewportRefreshPending = true;
                infoPresentationRefreshPending = true;
                presentationWake = true;
                startPresentationWorkerLocked(++presentationGeneration);
            }
        }
    }

    private void startPresentationWorkerLocked(final int generation) {
        lastPresentationStartMs = com.luka.carplay.framework.ElapsedClock.nowMs();
        try {
            presentationThread = new Thread(new Runnable() {
                public void run() {
                    try { presentationLoop(generation); }
                    catch (Throwable t) { try { Log.e(TAG, "presentation worker failed; resident monitor will retry", t); } catch (Throwable ignored) { } }
                    finally {
                        synchronized (presentationLock) {
                            if (presentationThread == Thread.currentThread() && generation == presentationGeneration)
                                presentationThread = null;
                        }
                    }
                }
            }, "carplay-rgi-presentation");
            presentationThread.setDaemon(true);
            presentationThread.start();
        } catch (Throwable t) {
            presentationThread = null;
            try { Log.e(TAG, "presentation worker start failed; retry delayed", t); } catch (Throwable ignored) { }
        }
    }

    /** REPLACE mode: cancel stock nav + shut RG gate for the whole CarPlay session
     *  (called on connect, not on CarPlay-nav start).  No-op if not initialized. */
    /** @return true once the RG gate is actually shut (else caller retries). */
    public boolean engageTakeover()    { return bap != null && bap.engageTakeover(); }
    public void    disengageTakeover() { if (bap != null) bap.disengageTakeover(); }
    /** V4.1 reconstructed onFrame behavior.
     * Parameters: int,int,byte[],int. Returns: as declared; void methods update module state.
     */
public synchronized void onFrame(int var1, int var2, byte[] var3, int var4) {
      if (this.running) {
         if (var1 == 32) {
            CarplayBus.Data var5 = CarplayBus.parseText(var3, var4);
            if (var5 != null) {
               this.parse(var5);
               if (this.state.dirtyMask == 0) {
                  if (this.rgActive && !this.presentationConfirmed) {
                     this.requestPresentationCheck("empty-rgi-delta");
                  }
               } else if (this.state.disconnectReason != null) {
                  CrashTrace.step("RG disconnect reason=" + this.state.disconnectReason);
                  this.resetInfoPresentation();
                  if (this.bap != null) {
                     this.bap.onStop();
                     this.bap.onShutdown();
                  }

                  this.rgActive = false;
                  this.presentationConfirmed = false;
                  this.routeWantsActive = false;
                  ScreenModule.setNavActive(false);
                  this.hasRouteUpdate = false;
                  this.state.reset();
               } else {
                  int var6 = 1212431;
                  boolean var7 = (this.state.dirtyMask & var6) != 0;
                  if (var7) {
                     boolean var8 = (this.state.dirtyMask & 4) != 0 && this.state.maneuverCount == 0;
                     boolean var9 = this.state.routeState >= 1
                        || this.state.maneuverCount > 0
                        || this.state.maneuverOrder != null && this.state.maneuverOrder.length > 0;
                     boolean var10 = this.state.visibleInApp >= 0;
                     boolean var11;
                     if (!var10) {
                        var11 = var9;
                        if (var8 && this.state.routeState < 1) {
                           var11 = false;
                        }
                     } else {
                        var11 = this.state.visibleInApp != 0 || var9;
                     }

                     if (this.state.sourceSupportsRg == 0) {
                        var11 = false;
                     }

                     if (this.state.routeState == 0) {
                        var11 = false;
                     }

                     if (!var11 && this.routeWantsActive) {
                        this.resetInfoPresentation();
                     }

                     if (!var11) {
                        this.bapStartPendingLogged = false;
                     }

                     this.routeWantsActive = var11;
                     if (!this.running) {
                        this.state.clearDirty();
                        return;
                     }

                     if (var11 && !this.rgActive) {
                        Log.i(
                           "RouteGuidance",
                           "RG activate: route_state="
                              + this.state.routeState
                              + " maneuver_count="
                              + this.state.maneuverCount
                              + " visible_in_app="
                              + this.state.visibleInApp
                              + " source_supports_rg="
                              + this.state.sourceSupportsRg
                        );
                        this.presentationConfirmed = false;
                        CrashTrace.step(
                           "RG activate begin textOnly="
                              + this.textOnly
                              + " route_state="
                              + this.state.routeState
                              + " maneuver_count="
                              + this.state.maneuverCount
                              + " visible_in_app="
                              + this.state.visibleInApp
                              + " source_supports_rg="
                              + this.state.sourceSupportsRg
                        );
                        this.rgActive = this.bap != null && this.bap.onStart();
                        CrashTrace.step("RG activate end rgActive=" + this.rgActive);
                        if (!this.textOnly) {
                           ScreenModule.setNavActive(this.rgActive);
                        }

                        if (!this.rgActive) {
                           if (!this.bapStartPendingLogged) {
                              Log.w("RouteGuidance", "RG activation pending: BAP start did not complete; keeping ctx 74");
                              this.bapStartPendingLogged = true;
                           }

                           this.requestPresentationCheck("bap-start-pending");
                        } else {
                           this.bapStartPendingLogged = false;
                        }
                     } else if (!var11 && this.rgActive) {
                        Log.i(
                           "RouteGuidance",
                           "RG deactivate: route_state="
                              + this.state.routeState
                              + " maneuver_count="
                              + this.state.maneuverCount
                              + " visible_in_app="
                              + this.state.visibleInApp
                              + " source_supports_rg="
                              + this.state.sourceSupportsRg
                        );
                        CrashTrace.step("RG deactivate route_state=" + this.state.routeState + " maneuver_count=" + this.state.maneuverCount);
                        if (this.bap != null) {
                           this.bap.onStop();
                           this.bap.onRouteEnd();
                        }

                        this.rgActive = false;
                        this.presentationConfirmed = false;
                        ScreenModule.setNavActive(false);
                     }
                  }

                  if (!this.rgActive) {
                     this.state.clearDirty();
                  } else {
                     if (this.bap != null) {
                        if (!this.presentationConfirmed || !this.bap.isPresentationReady()) {
                           this.bap.suspendPositionScroll();
                        }

                        CrashTrace.step("RG update begin dirty=0x" + Integer.toHexString(this.state.dirtyMask) + " route_state=" + this.state.routeState);
                        boolean var12 = this.bap.update(this.state);
                        CrashTrace.step("RG update end published=" + var12);
                        boolean var13 = this.bap.isPresentationReady();
                        boolean var14 = var13 && (this.presentationConfirmed || var12);
                        if (var14 != this.presentationConfirmed) {
                           this.presentationConfirmed = var14;
                           if (var14 && !this.textOnly) {
                              ScreenModule.onRendererFrameReady();
                           }

                           if (var14 && this.textOnly) {
                              Log.i("RouteGuidance", "Lower-bar text CONFIRMED: FctID 19 route text published");
                           } else if (var14) {
                              Log.i("RouteGuidance", "RG presentation CONFIRMED: BAP snapshot published + popup frame ready");
                           } else {
                              Log.w("RouteGuidance", "RG presentation lost: keeping route state and ctx 80");
                           }
                        }

                        if (var12) {
                           this.state.clearDirty();
                        }

                        if (this.bap.takePositionScrollChange() || !var14) {
                           this.wakePositionScroll();
                        }

                        if (!var14 || !var12) {
                           this.requestPresentationCheck("presentation-update-pending");
                        }
                     }
                  }
               }
            }
         }
      }
   }


    private void requestPresentationCheck(String reason) {
        synchronized (presentationLock) {
            if (!running) return;
            presentationDrivePending = true;
            presentationWake = true;
            presentationLock.notifyAll();
        }
    }

    /**
     * View is a hard presentation boundary: reset to phase 0 and immediately
     * replay the cached real position/ETA on the serialized worker.
     */
    private void requestViewAreaRefresh(int mode) {
        synchronized (presentationLock) {
            if (!running) return;
            desiredInfoPhase = 0;
            infoReturnDeadline = 0L;
            infoPresentationRefreshPending = true;
            rendererViewportRefreshPending = true;
            presentationWake = true;
            presentationLock.notifyAll();
        }
        Log.i(TAG, "viewArea info phase reset=0 queued: "
            + (mode == com.luka.carplay.core.ScreenModule.VIEWAREA_SMALLSCREEN ? "smallscreen" : "fullscreen"));
    }

    /** Steering-wheel encoder press: toggle phase without touching the HMI/BAP caller thread. */
    private synchronized void requestInfoModeToggle() {
        /* Same phase toggle in both views, with all text in FctID 19:
         * smallscreen shows U+25CC + duration, fullscreen shows arrival + duration.
         * FctID 20 stays empty. The old smallscreen branch
         * flipped FctID 22's timeInfoType instead, which the cluster cannot render -
         * it has no remaining-duration widget - so it only blanked the clock. */
        if (!running || !rgActive) {
            Log.i(TAG, "route-info toggle ignored without active RGI");
            return;
        }
        int phase;
        synchronized (presentationLock) {
            if (!running) return;
            desiredInfoPhase ^= 1;
            infoReturnDeadline = 0L;
            phase = desiredInfoPhase;
            infoPresentationRefreshPending = true;
            presentationWake = true;
            presentationLock.notifyAll();
        }
        Log.i(TAG, "route-info phase=" + phase + " queued");
    }

    /** Called with the route monitor held, before ending its BAP session. */
    private void resetInfoPresentation() {
        synchronized (presentationLock) {
            desiredInfoPhase = 0;
            infoReturnDeadline = 0L;
            infoPresentationRefreshPending = false;
        }
    }

    /** Called with presentationLock held. No polling while road text is selected. */
    private long infoReturnWait(long now) {
        if (desiredInfoPhase != 1 || infoReturnDeadline == 0L) return -1L;
        long wait = infoReturnDeadline - now;
        // HU wall-clock correction must not leave Time selected for hours.
        if (wait > INFO_TIME_HOLD_MS) {
            infoReturnDeadline = now + INFO_TIME_HOLD_MS;
            wait = INFO_TIME_HOLD_MS;
        }
        return wait > 0L ? wait : 0L;
    }

    private void wakePositionScroll() {
        synchronized (presentationLock) {
            presentationWake = true;
            presentationLock.notifyAll();
        }
    }

    /** No lock inversion: never take RouteGuidance.this inside presentationLock. */
    private synchronized long drivePositionScroll() {
        if (!running || bap == null) return -1L;
        if (!rgActive || !presentationConfirmed || !bap.isPresentationReady()) {
            bap.suspendPositionScroll();
            return -1L;
        }
        long now = System.currentTimeMillis();
        bap.tickPositionScroll(now);
        return bap.positionScrollWait(now);
    }

    private void presentationLoop(int generation) {
        long retryAt = 0L;
        long textWait = 0L;
        boolean retryPresentation = false, retryViewport = false, retryInfo = false;
        while (true) {
            synchronized (presentationLock) {
                if (!running || generation != presentationGeneration) return;
                long now = System.currentTimeMillis();
                long retryWait = retryAt == 0L ? -1L : retryAt - now;
                // Wall-clock changes must not strand recovery for hours.
                if (retryWait > PRESENTATION_RETRY_MS) retryWait = PRESENTATION_RETRY_MS;
                long wait = textWait;
                long infoWait = infoReturnWait(now);
                if (infoWait >= 0L && (wait < 0L || infoWait < wait)) wait = infoWait;
                if (retryWait >= 0L && (wait < 0L || retryWait < wait)) wait = retryWait;
                if (retryAt != 0L && retryWait <= 0L) wait = 0L;
                if (running && generation == presentationGeneration && !presentationWake && wait != 0L) {
                    try {
                        if (wait < 0L) presentationLock.wait();
                        else presentationLock.wait(wait);
                    } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
                }
                if (!running || generation != presentationGeneration) return;
            }

            // Never acquire the route monitor while holding presentationLock.
            // Recheck generation AFTER acquiring it: stop/start may have retired
            // this worker while it waited for an onFrame publication to finish.
            synchronized (this) {
                boolean drivePresentation, refreshViewport;
                int infoPhase = -1;
                synchronized (presentationLock) {
                    if (!running || generation != presentationGeneration) return;
                    presentationWake = false;
                    long now = System.currentTimeMillis();
                    if (infoReturnWait(now) == 0L) {
                        desiredInfoPhase = 0;
                        infoReturnDeadline = 0L;
                        infoPresentationRefreshPending = true;
                    }
                    boolean retryDue = retryAt != 0L && (now >= retryAt || retryAt - now > PRESENTATION_RETRY_MS);
                    drivePresentation = presentationDrivePending || (retryDue && retryPresentation);
                    presentationDrivePending = false;
                    refreshViewport = rendererViewportRefreshPending || (retryDue && retryViewport);
                    rendererViewportRefreshPending = false;
                    if (infoPresentationRefreshPending || (retryDue && retryInfo)) {
                        // Read the latest requested mode, including route-end/View
                        // resets. Never retain a failed old mode in the retry timer.
                        infoPhase = desiredInfoPhase;
                        infoPresentationRefreshPending = false;
                    }
                    if (retryDue) retryAt = 0L;
                }

                if (infoPhase >= 0) retryInfo = !driveInfoPresentation(infoPhase);
                if (refreshViewport) retryViewport = !driveRendererViewport();
                if (drivePresentation) retryPresentation = driveCachedPresentation();
                // Apply View/OK/readiness changes before an already-due text step.
                textWait = drivePositionScroll();
                if (retryPresentation || retryViewport || retryInfo) {
                    if (retryAt == 0L) retryAt = System.currentTimeMillis() + PRESENTATION_RETRY_MS;
                    // A failed replay can notify its own readiness callback. Coalesce
                    // only that replay request; preserve View/OK and viewport events.
                    synchronized (presentationLock) {
                        if (retryPresentation) presentationDrivePending = false;
                        presentationWake = presentationDrivePending || infoPresentationRefreshPending
                            || rendererViewportRefreshPending;
                    }
                } else retryAt = 0L;
            }
        }
    }

    /** Serialized with maneuver updates; retries backpressure without replaying BAP. */
    private synchronized boolean driveRendererViewport() {
        if (!running || bap == null || !rgActive) return true;
        return bap.refreshRendererViewport();
    }

    /** Serialized with onFrame/stop; publishes cached FctID 19/20/22 immediately. */
    private synchronized boolean driveInfoPresentation(int phase) {
        if (!running || bap == null || !rgActive) return true;
        boolean applied = bap.refreshInfoPresentation(state, phase);
        if (applied && phase == 1) {
            synchronized (presentationLock) {
                // Arm once after publication. Deltas/recovery retries do not
                // extend Time; View or a newer OK request supersedes this one.
                if (desiredInfoPhase == 1 && !infoPresentationRefreshPending && infoReturnDeadline == 0L)
                    infoReturnDeadline = System.currentTimeMillis() + INFO_TIME_HOLD_MS;
            }
        }
        return applied;
    }

    /** Serialized with onFrame/stop so cached State and BAP are never mutated concurrently. */
    private synchronized boolean driveCachedPresentation() {
        if (!running || bap == null || !routeWantsActive) return false;

        if (!rgActive) {
            rgActive = bap.onStart();
            if (!rgActive) return true;
            if (!textOnly) com.luka.carplay.core.ScreenModule.setNavActive(true);
        }

        // FRAME_READY can win the race with the worker's first wake. Rebase
        // hidden text even if the worker never observed an unready renderer.
        if (!presentationConfirmed || !bap.isPresentationReady()) bap.suspendPositionScroll();

        if (!bap.preparePresentation()) {
            if (presentationConfirmed) {
                presentationConfirmed = false;
                Log.w(TAG, "RG presentation lost: renderer not ready; keeping ctx 80");
            }
            return true;
        }

        /* The primer proved the current renderer can swap. Now replay the cached RGI snapshot so
         * displayable 98 contains the real current maneuver before context 80 is exposed. */
        state.markAllDirtyForReplay();
        boolean published = bap.update(state);
        if (published) state.clearDirty();
        boolean confirmed = bap.isPresentationReady() && (presentationConfirmed || published);
        if (confirmed != presentationConfirmed) {
            presentationConfirmed = confirmed;
                if (confirmed && !textOnly) com.luka.carplay.core.ScreenModule.onRendererFrameReady();
            if (confirmed) Log.i(TAG, textOnly ? "Lower-bar text CONFIRMED from cached snapshot"
                : "RG presentation CONFIRMED from cached snapshot");
        }
        return !confirmed || !published;
    }
    /** V4.1 reconstructed parse behavior.
     * Parameters: CarplayBus.Data. Returns: as declared; void methods update module state.
     */
private void parse(CarplayBus.Data var1) {
      if (var1.has("route_generation")) {
         long var2 = var1.num64("route_generation", -1L);
         if (var2 >= 0L && var2 != this.state.routeGeneration) {
            this.state.routeGeneration = var2;
            this.state.clearAllManeuverSlots();
            this.state.maneuverState = -1;
            this.state.maneuverOrder = null;
            this.state.maneuverCount = 0;
            this.state.distManeuverM = -1;
            this.state.distDestM = -1;
            this.state.etaSeconds = -1;
            this.state.etaRawSeconds = -1;
            this.state.etaClock.reset();
            this.state.timeRemainingSeconds = -1L;
            this.state.timeRemainingSampleSeconds = -1L;
            this.state.currentRoad = null;
            this.state.destination = null;
            this.state.laneGuidanceShowing = -1;
            this.state.laneGuidanceIndex = -1;
            this.state.laneGuidanceSlot = -1;
            this.state.laneGuidanceTotal = -1;
            this.state.markAllDirtyForReplay();
         }
      }

      boolean var6 = var1.has("route_state")
         || var1.has("maneuver_state")
         || var1.has("maneuver_count")
         || var1.has("maneuver_list")
         || var1.has("dist_dest_m")
         || var1.has("dist_maneuver_m")
         || var1.has("eta_seconds")
         || var1.has("time_remaining_seconds")
         || var1.has("current_road")
         || var1.has("destination")
         || var1.has("visible_in_app")
         || var1.has("component_ids")
         || var1.has("component_count")
         || var1.has("source_supports_rg");
      if (var6) {
         this.hasRouteUpdate = true;
      }

      if (var1.has("disconnect_reason")) {
         String var3 = var1.str("disconnect_reason");
         if (!strEq(this.state.disconnectReason, var3)) {
            this.state.disconnectReason = var3;
            this.state.markDirty(16384);
         }
      } else if (this.state.disconnectReason != null && var1.size() > 0) {
         this.state.disconnectReason = null;
         this.state.markDirty(16384);
      }

      if (var1.has("source_supports_rg")) {
         int var7 = var1.num("source_supports_rg", -1);
         if (var7 != this.state.sourceSupportsRg) {
            this.state.sourceSupportsRg = var7;
            this.state.markDirty(1048576);
            if (var7 == 0) {
               if (this.state.routeState != 0) {
                  this.state.routeState = 0;
                  this.state.markDirty(1);
               }

               if (this.state.maneuverCount != 0) {
                  this.state.maneuverCount = 0;
                  this.state.markDirty(4);
               }

               this.state.maneuverOrder = null;
               this.state.markDirty(8);
               this.state.clearAllManeuverSlots();
               this.state.laneGuidanceShowing = -1;
               this.state.laneGuidanceTotal = -1;
               this.state.laneGuidanceIndex = -1;
               this.state.laneGuidanceSlot = -1;
               this.state.markDirty(2195456);
            }
         }
      }

      if (var1.has("route_state")) {
         int var8 = var1.num("route_state", -1);
         if (var8 == 0) {
            if (this.state.routeState != 0) {
               this.state.routeState = 0;
               this.state.markDirty(1);
            }

            if (this.state.maneuverCount != 0) {
               this.state.maneuverCount = 0;
               this.state.markDirty(4);
            }

            this.state.maneuverOrder = null;
            this.state.markDirty(8);
            this.state.laneGuidanceShowing = -1;
            this.state.laneGuidanceTotal = -1;
            this.state.laneGuidanceIndex = -1;
            this.state.laneGuidanceSlot = -1;
            this.state.markDirty(2195456);
         } else if (var8 > 0 && var8 != this.state.routeState) {
            this.state.routeState = var8;
            this.state.markDirty(1);
         }
      }

      if (var1.has("maneuver_state")) {
         int var9 = var1.num("maneuver_state", -1);
         if (var9 >= 0 && var9 <= 3 && var9 != this.state.maneuverState) {
            this.state.maneuverState = var9;
            this.state.markDirty(2);
         }
      }

      if (var1.has("maneuver_count")) {
         int var10 = var1.num("maneuver_count", 0);
         if (var10 != this.state.maneuverCount) {
            this.state.maneuverCount = var10;
            this.state.markDirty(4);
            if (var10 == 0) {
               this.state.maneuverOrder = null;
               this.state.markDirty(8);
            }
         }
      }

      if (var1.has("maneuver_list")) {
         String var11 = var1.str("maneuver_list", null);
         int[] var4;
         if (var11 == null) {
            var4 = null;
         } else if (var11.length() == 0) {
            var4 = new int[0];
         } else {
            var4 = var1.intList("maneuver_list");
         }

         if (!intArrayEq(this.state.maneuverOrder, var4)) {
            this.state.maneuverOrder = var4;
            this.state.markDirty(8);
         }
      }

      if (var1.has("visible_in_app")) {
         int var12 = var1.num("visible_in_app", -1);
         int var25 = var12 != 0 && var12 != 1 ? -1 : var12;
         if (var25 != this.state.visibleInApp) {
            this.state.visibleInApp = var25;
            this.state.markDirty(131072);
         }
      }

      if (var1.has("lane_guidance_showing")) {
         int var13 = var1.num("lane_guidance_showing", -1);
         if (var13 != this.state.laneGuidanceShowing) {
            this.state.laneGuidanceShowing = var13;
            this.state.markDirty(2097152);
         }
      }

      if (var1.has("lane_guidance_total")) {
         int var14 = var1.num("lane_guidance_total", -1);
         if (var14 != this.state.laneGuidanceTotal) {
            this.state.laneGuidanceTotal = var14;
            this.state.markDirty(2097152);
         }
      }

      if (var1.has("lane_guidance_index")) {
         int var15 = var1.num("lane_guidance_index", -1);
         if (var15 != this.state.laneGuidanceIndex) {
            this.state.laneGuidanceIndex = var15;
            this.state.markDirty(2097152);
         }
      }

      if (var1.has("lane_guidance_slot")) {
         int var16 = var1.num("lane_guidance_slot", -1);
         if (var16 != this.state.laneGuidanceSlot) {
            this.state.laneGuidanceSlot = var16;
            this.state.markDirty(2097152);
         }
      }

      if (var1.has("dist_dest_m")) {
         int var17 = var1.num("dist_dest_m", -1);
         if (var17 != this.state.distDestM) {
            this.state.distDestM = var17;
            this.state.markDirty(16);
         }
      }

      if (var1.has("dist_maneuver_m")) {
         int var18 = var1.num("dist_maneuver_m", -1);
         if (var18 != this.state.distManeuverM) {
            this.state.distManeuverM = var18;
            this.state.markDirty(128);
         }
      }

      if (var1.has("source_name")) {
         String var19 = var1.str("source_name");
         if (!strEq(this.state.sourceName, var19)) {
            this.state.sourceName = var19;
            Log.w("RouteGuidance", "RG source name=" + var19);
         }
      }

      if (var1.has("eta_seconds")) {
         this.state.etaRawSeconds = var1.num("eta_seconds", -1);
      }

      if (var1.has("time_remaining_seconds")) {
         long var20 = var1.num64("time_remaining_seconds", -1L);
         if (var20 != this.state.timeRemainingSeconds) {
            this.state.timeRemainingSeconds = var20;
            this.state.timeRemainingSampleSeconds = var20 >= 0L ? BAPBridge.getUtcMillis() / 1000L : -1L;
            this.state.markDirty(2048);
         }
      }

      if (var1.has("eta_seconds") || var1.has("time_remaining_seconds")) {
         this.resolveEta();
      }

      if (var1.has("current_road")) {
         String var21 = var1.str("current_road");
         if (!strEq(this.state.currentRoad, var21)) {
            this.state.currentRoad = var21;
            this.state.markDirty(4096);
         }
      }

      if (var1.has("destination")) {
         String var22 = var1.str("destination");
         if (!strEq(this.state.destination, var22)) {
            this.state.destination = var22;
            this.state.markDirty(8192);
         }
      }

      for (int var23 = 0; var23 < 32; var23++) {
         String var26 = "lg" + var23 + "_";
         if (var1.has(var26 + "index")) {
            int var5 = var1.num(var26 + "index", -1);
            if (var5 != this.state.lgIndex[var23]) {
               this.state.lgIndex[var23] = var5;
               this.state.lgLaneCount[var23] = -1;
               this.state.lgLaneComplete[var23] = -1;
               this.state.lgLanePositions[var23] = null;
               this.state.lgLaneDirections[var23] = null;
               this.state.lgLaneStatus[var23] = null;
               this.state.lgLaneAngles[var23] = (int[][])null;
               this.state.markDirty(2097152);
            }
         }

         if (var1.has(var26 + "lane_count")) {
            int var28 = var1.num(var26 + "lane_count", -1);
            if (var28 != this.state.lgLaneCount[var23]) {
               this.state.lgLaneCount[var23] = var28;
               this.state.markDirty(2097152);
            }
         }

         if (var1.has(var26 + "lane_complete")) {
            int var29 = var1.num(var26 + "lane_complete", -1);
            if (var29 != this.state.lgLaneComplete[var23]) {
               this.state.lgLaneComplete[var23] = var29;
               this.state.markDirty(2097152);
            }
         }

         if (var1.has(var26 + "lane_positions")) {
            int[] var30 = var1.intList(var26 + "lane_positions");
            if (!intArrayEq(this.state.lgLanePositions[var23], var30)) {
               this.state.lgLanePositions[var23] = var30;
               this.state.markDirty(2097152);
            }
         }

         if (var1.has(var26 + "lane_directions")) {
            int[] var31 = var1.intList(var26 + "lane_directions");
            if (!intArrayEq(this.state.lgLaneDirections[var23], var31)) {
               this.state.lgLaneDirections[var23] = var31;
               this.state.markDirty(2097152);
            }
         }

         if (var1.has(var26 + "lane_status")) {
            int[] var32 = var1.intList(var26 + "lane_status");
            if (!intArrayEq(this.state.lgLaneStatus[var23], var32)) {
               this.state.lgLaneStatus[var23] = var32;
               this.state.markDirty(2097152);
            }
         }

         if (var1.has(var26 + "lane_angles")) {
            int[][] var33 = parseLaneAnglesMatrix(var1.str(var26 + "lane_angles", null));
            if (!intMatrixEq(this.state.lgLaneAngles[var23], var33)) {
               this.state.lgLaneAngles[var23] = var33;
               this.state.markDirty(2097152);
            }
         }
      }

      for (int var24 = 0; var24 < 32; var24++) {
         String var27 = "m" + var24 + "_";
         if (this.canProcessManeuverIndex(var24)) {
            if (var1.has(var27 + "ver")) {
               int var34 = var1.num(var27 + "ver", -1);
               if (var34 >= 0 && var34 != this.state.mVer[var24]) {
                  this.state.clearManeuverSlot(var24);
                  this.state.mVer[var24] = var34;
                  this.state.markManeuverDirty(var24, 3);
                  this.state.markDirty(2097152);
               }
            }

            if (var1.has(var27 + "type")) {
               int var35 = var1.num(var27 + "type", -1);
               if (var35 != this.state.mType[var24]) {
                  this.state.mType[var24] = var35;
                  this.state.markManeuverDirty(var24, 1);
               }
            }

            if (var1.has(var27 + "turn_angle")) {
               int var36 = var1.num(var27 + "turn_angle", 1000);
               if (var36 != this.state.mTurnAngle[var24] || var36 != this.state.mExitAngle[var24] || !this.state.mTurnAnglePresent[var24]) {
                  this.state.mTurnAngle[var24] = var36;
                  this.state.mTurnAnglePresent[var24] = true;
                  this.state.mExitAngle[var24] = var36;
                  this.state.markManeuverDirty(var24, 1);
               }
            }

            if (var1.has(var27 + "z_level")) {
               int var37 = var1.num(var27 + "z_level", -1);
               if (var37 != this.state.mZLevel[var24]) {
                  this.state.mZLevel[var24] = var37;
                  this.state.markManeuverDirty(var24, 1);
               }
            }

            if (var1.has(var27 + "zlevel")) {
               int var38 = var1.num(var27 + "zlevel", -1);
               if (var38 != this.state.mZLevel[var24]) {
                  this.state.mZLevel[var24] = var38;
                  this.state.markManeuverDirty(var24, 1);
               }
            }

            if (var1.has(var27 + "junction_type")) {
               int var39 = var1.num(var27 + "junction_type", -1);
               if (var39 != this.state.mJunctionType[var24]) {
                  this.state.mJunctionType[var24] = var39;
                  this.state.markManeuverDirty(var24, 1);
               }
            }

            if (var1.has(var27 + "driving_side")) {
               int var40 = var1.num(var27 + "driving_side", -1);
               if (var40 != this.state.mDrivingSide[var24]) {
                  this.state.mDrivingSide[var24] = var40;
                  this.state.markManeuverDirty(var24, 1);
               }
            }

            if (var1.has(var27 + "distance")) {
               int var41 = var1.num(var27 + "distance", -1);
               if (var41 != this.state.mDistance[var24]) {
                  this.state.mDistance[var24] = var41;
                  this.state.markDirty(128);
               }
            }

            if (var1.has(var27 + "name")) {
               String var42 = var1.str(var27 + "name");
               if (!strEq(this.state.mName[var24], var42)) {
                  this.state.mName[var24] = var42;
                  this.state.markManeuverDirty(var24, 2);
               }
            }

            if (var1.has(var27 + "after_road")) {
               String var43 = var1.str(var27 + "after_road");
               if (!strEq(this.state.mAfterRoad[var24], var43)) {
                  this.state.mAfterRoad[var24] = var43;
                  this.state.markManeuverDirty(var24, 2);
               }
            }

            if (var1.has(var27 + "exit_info")) {
               String var44 = var1.str(var27 + "exit_info");
               if (!strEq(this.state.mExitInfo[var24], var44)) {
                  this.state.mExitInfo[var24] = var44;
                  this.state.markManeuverDirty(var24, 2);
               }
            }

            if (var1.has(var27 + "junction_angles")) {
               int[] var45 = var1.intList(var27 + "junction_angles");
               if (!intArrayEq(this.state.mJunctionAngles[var24], var45)) {
                  this.state.mJunctionAngles[var24] = var45;
                  this.state.markManeuverDirty(var24, 1);
               }
            }

            if (var1.has(var27 + "exit_angle")) {
               int var46 = var1.num(var27 + "exit_angle", 1000);
               if (var46 != this.state.mExitAngle[var24] || var46 != this.state.mTurnAngle[var24] || !this.state.mTurnAnglePresent[var24]) {
                  this.state.mExitAngle[var24] = var46;
                  this.state.mTurnAngle[var24] = var46;
                  this.state.mTurnAnglePresent[var24] = true;
                  this.state.markManeuverDirty(var24, 1);
               }
            }

            if (var1.has(var27 + "lane_count")) {
               int var47 = var1.num(var27 + "lane_count", -1);
               if (var47 != this.state.mLaneCount[var24]) {
                  this.state.mLaneCount[var24] = var47;
                  this.state.markDirty(2097152);
               }
            }

            if (var1.has(var27 + "linked_lane_guidance_index")) {
               int var48 = var1.num(var27 + "linked_lane_guidance_index", -1);
               if (var48 != this.state.mLinkedLaneGuidanceIndex[var24]) {
                  this.state.mLinkedLaneGuidanceIndex[var24] = var48;
                  this.state.markDirty(2097152);
               }
            }

            if (var1.has(var27 + "linked_lane_guidance_slot")) {
               int var49 = var1.num(var27 + "linked_lane_guidance_slot", -1);
               if (var49 != this.state.mLinkedLaneGuidanceSlot[var24]) {
                  this.state.mLinkedLaneGuidanceSlot[var24] = var49;
                  this.state.markDirty(2097152);
               }
            }

            if (var1.has(var27 + "lane_positions")) {
               int[] var50 = var1.intList(var27 + "lane_positions");
               if (!intArrayEq(this.state.mLanePositions[var24], var50)) {
                  this.state.mLanePositions[var24] = var50;
                  this.state.markDirty(2097152);
               }
            }

            if (var1.has(var27 + "lane_directions")) {
               int[] var51 = var1.intList(var27 + "lane_directions");
               if (!intArrayEq(this.state.mLaneDirections[var24], var51)) {
                  this.state.mLaneDirections[var24] = var51;
                  this.state.markDirty(2097152);
               }
            }

            if (var1.has(var27 + "lane_status")) {
               int[] var52 = var1.intList(var27 + "lane_status");
               if (!intArrayEq(this.state.mLaneStatus[var24], var52)) {
                  this.state.mLaneStatus[var24] = var52;
                  this.state.markDirty(2097152);
               }
            }

            if (var1.has(var27 + "lane_angles")) {
               int[][] var53 = parseLaneAnglesMatrix(var1.str(var27 + "lane_angles", null));
               if (!intMatrixEq(this.state.mLaneAngles[var24], var53)) {
                  this.state.mLaneAngles[var24] = var53;
                  this.state.markDirty(2097152);
               }
            }
         }
      }
   }


    /**
     * Match dio_manager CRouteGuidanceUpdateProcessorImpl::isRouteGuidanceManeuverIndexGreater.
     */
    private boolean canProcessManeuverIndex(int idx) {
        if (!hasRouteUpdate) {
            return false;
        }
        if (state.maneuverOrder == null) {
            /* Null list -> allow processing. */
            return true;
        }
        if (state.maneuverOrder.length == 0) {
            /* Explicit empty list -> reject. */
            return false;
        }
        /*
         * Our C hook remaps iOS maneuver indexes into fixed slots [0..MAX_MANEUVERS-1] and applies the
         * real MHI3 index gating using the original iOS indexes. At this layer, "idx" is a slot index,
         * so comparing it to min(maneuverOrder) would be meaningless and could drop valid updates.
         */
        return true;
    }

    private static boolean strEq(String a, String b) {
        if (a == null) return b == null;
        return a.equals(b);
    }

    private static boolean intArrayEq(int[] a, int[] b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        if (a.length != b.length) return false;
        for (int i = 0; i < a.length; i++) {
            if (a[i] != b[i]) return false;
        }
        return true;
    }

    private static boolean intMatrixEq(int[][] a, int[][] b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        if (a.length != b.length) return false;
        for (int i = 0; i < a.length; i++) {
            if (!intArrayEq(a[i], b[i])) return false;
        }
        return true;
    }

    private static int[][] parseLaneAnglesMatrix(String raw) {
        if (raw == null || raw.length() == 0) return null;

        int lanes = 1;
        for (int i = 0; i < raw.length(); i++) {
            if (raw.charAt(i) == '|') lanes++;
        }

        int[][] out = new int[lanes][];
        int start = 0;
        int lane = 0;
        for (int i = 0; i <= raw.length() && lane < lanes; i++) {
            if (i == raw.length() || raw.charAt(i) == '|') {
                out[lane++] = parseCsvIntList(raw.substring(start, i));
                start = i + 1;
            }
        }
        return out;
    }

    private static int[] parseCsvIntList(String s) {
        if (s == null) return null;
        s = s.trim();
        if (s.length() == 0) return new int[0];

        int commas = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == ',') commas++;
        }

        int[] out = new int[commas + 1];
        int start = 0;
        int idx = 0;
        for (int i = 0; i <= s.length() && idx < out.length; i++) {
            if (i == s.length() || s.charAt(i) == ',') {
                String part = s.substring(start, i).trim();
                if (part.length() == 0) return null;
                try {
                    out[idx++] = Integer.parseInt(part);
                } catch (Exception e) {
                    return null;
                }
                start = i + 1;
            }
        }
        return out;
    }


    /** V4.1 reconstructed resolveEta behavior.
     * Parameters: none. Returns: as declared; void methods update module state.
     */
private void resolveEta() {
      long var1 = BAPBridge.getUtcMillis();
      long var3 = var1 / 1000L;
      long var5 = (BAPBridge.convertUtcToLocalMs(var1) - var1) / 1000L;
      int var7 = this.state.etaClock.resolve(this.state.etaRawSeconds, this.state.timeRemainingSeconds, var3, var5);
      if (this.state.etaClock.takeVerdictChanged()) {
         Log.w(
            "RouteGuidance",
            "ETA_CLOCK verdict="
               + EtaClock.name(this.state.etaClock.verdict())
               + " source="
               + this.state.sourceName
               + " raw="
               + this.state.etaRawSeconds
               + " remaining="
               + this.state.timeRemainingSeconds
               + " now="
               + var3
               + " offset="
               + var5
               + " eta_utc="
               + var7
         );
      }

      if (var7 != this.state.etaSeconds) {
         this.state.etaSeconds = var7;
         this.state.markDirty(1024);
      }
   }

}
