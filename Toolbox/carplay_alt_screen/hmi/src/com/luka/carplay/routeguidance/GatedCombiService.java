/*
 * GatedCombiService - Wrapper around CombiBAPServiceNavi that gates
 * native route-guidance updates during CarPlay route guidance.
 *
 * When blockRouteGuidance=true, native route-guidance related calls from
 * CombiBAPListener are silently dropped so they don't overwrite BAPBridge.
 * This keeps BAPBridge as the single source for FctIDs
 * 17/18/19/20/21/22/23/24/39/46/49/55.
 *
 * Non-route-guidance methods always delegate.
 *
 *
 */
package com.luka.carplay.routeguidance;

import com.luka.carplay.framework.ElapsedClock;
import com.luka.carplay.framework.StockCallMonitor;

import de.audi.atip.interapp.combi.bap.navi.CombiBAPServiceNavi;
import de.audi.atip.interapp.combi.bap.audio.data.CombiBAPTMCInfoMessage;
import de.audi.atip.interapp.combi.bap.navi.data.CombiBAPDestinationInfo;
import de.audi.atip.interapp.combi.bap.navi.data.CombiBAPDestinationListEntry;
import de.audi.atip.interapp.combi.bap.navi.data.CombiBAPNaviDestination;
import de.audi.atip.interapp.combi.bap.navi.data.CombiBAPNaviLaneGuidanceData;
import de.audi.atip.interapp.combi.bap.navi.data.CombiBAPNaviManeuverDescriptor;
import de.audi.atip.interapp.combi.bap.navi.data.CombiBAPSemiDynamicRouteInfo;
import de.audi.atip.interapp.combi.bap.navi.data.EtcStatus;
import com.luka.carplay.cluster.ClusterLayerController;
import com.luka.carplay.framework.Log;

public class GatedCombiService implements CombiBAPServiceNavi {
    final CombiBAPServiceNavi real;
    volatile boolean blockRouteGuidance;
    /* FctIDs 19/20/21/22/46 have different ownership from the rest of route guidance:
     * outside CarPlay RGI the stock navigator may keep driving the current/next-road
     * text, the lower bar,
     * travel information and destination menu; maneuver/lane records remain
     * session-gated. */
    volatile boolean blockCurrentPositionInfo;
    /* NO RGI text-only: the block covers only the route-text line (FctID 19/20);
     * stock keeps distance/arrival/destination (FctID 21/22/46). */
    volatile boolean currentPositionTextOnly;

    public GatedCombiService(CombiBAPServiceNavi r) { this.real = r; }

    /* Index into latest[]: 3 and 8..11 are the position fields, the rest route guidance. */
    private boolean fieldBlocked(int i) {
        if (i != 3 && i < 8) return blockRouteGuidance;
        return blockCurrentPositionInfo && (i == 3 || i == 8 || !currentPositionTextOnly);
    }

    /** Route-data ownership. BAPBridge is the only writer for the maneuver FctIDs while CarPlay RGI
     * is active.  Scale and altitude are NOT gated on this branch: the cluster shows the stock native
     * map, so its native scale/altitude readouts in the lower bar stay visible. */
    public synchronized void setRouteGuidanceBlocked(boolean active) {
        if (blockRouteGuidance && !active) markReplay(false);
        blockRouteGuidance = active;
        if (!active) replay(false);
    }

    public synchronized void setCurrentPositionInfoBlocked(boolean blocked) {
        if (blockCurrentPositionInfo && !blocked) markReplay(true);
        blockCurrentPositionInfo = blocked;
        if (!blocked) replay(true);
    }

    /* Applied before the block itself; narrowing an active block replays the released fields. */
    public synchronized void setCurrentPositionTextOnly(boolean textOnly) {
        boolean narrowing = blockCurrentPositionInfo && !currentPositionTextOnly && textOnly;
        currentPositionTextOnly = textOnly;
        if (narrowing) {
            for (int i=9; i<latest.length; i++) if (latest[i] != null) replayPending[i] = true;
            replay(true);
        }
    }

    private void markReplay(boolean position) {
        for (int i=0; i<latest.length; i++)
            if ((i==3 || i>=8) == position && latest[i] != null) replayPending[i] = true;
    }

    public synchronized void retire() {
        blockRouteGuidance = blockCurrentPositionInfo = false;
        for (int i=0; i<latest.length; i++) { latest[i]=null; replayPending[i]=false; }
    }

    /* Bounded OEM snapshot; mutations and replay run on NavigationJobs. */
    private final Object[][] latest = new Object[12][];
    private final boolean[] replayPending = new boolean[12];
    public synchronized boolean hasPendingReplay() {
        for (int i=0; i<replayPending.length; i++) if (replayPending[i]) return true;
        return false;
    }
    /** V4.1 reconstructed updateRGStatus behavior.
     * Parameters: int. Returns: as declared; void methods update module state.
     */
public synchronized void updateRGStatus(int var1) {
      this.latest[0] = new Object[]{new Integer(var1)};
      if (!this.blockRouteGuidance) {
         StockCallMonitor.enter("updateRGStatus");

         try {
            this.real.updateRGStatus(var1);
         } finally {
            StockCallMonitor.exit("updateRGStatus");
         }

         this.replayPending[0] = false;
      }
   }

    /** V4.1 reconstructed updateActiveRGType behavior.
     * Parameters: int. Returns: as declared; void methods update module state.
     */
public synchronized void updateActiveRGType(int var1) {
      this.latest[1] = new Object[]{new Integer(var1)};
      if (!this.blockRouteGuidance) {
         StockCallMonitor.enter("updateActiveRGType");

         try {
            this.real.updateActiveRGType(var1);
         } finally {
            StockCallMonitor.exit("updateActiveRGType");
         }

         this.replayPending[1] = false;
      }
   }

    /** V4.1 reconstructed updateDistanceToNextManeuver behavior.
     * Parameters: int,int,boolean,int. Returns: as declared; void methods update module state.
     */
public synchronized void updateDistanceToNextManeuver(int var1, int var2, boolean var3, int var4) {
      this.latest[2] = new Object[]{new Integer(var1), new Integer(var2), var3 ? Boolean.TRUE : Boolean.FALSE, new Integer(var4)};
      if (!this.blockRouteGuidance) {
         StockCallMonitor.enter("updateDistanceToNextManeuver");

         try {
            this.real.updateDistanceToNextManeuver(var1, var2, var3, var4);
         } finally {
            StockCallMonitor.exit("updateDistanceToNextManeuver");
         }

         this.replayPending[2] = false;
      }
   }

    /** V4.1 reconstructed updateCurrentPositionInfo behavior.
     * Parameters: String. Returns: as declared; void methods update module state.
     */
public synchronized void updateCurrentPositionInfo(String var1) {
      this.latest[3] = new Object[]{var1};
      if (!this.blockCurrentPositionInfo) {
         StockCallMonitor.enter("updateCurrentPositionInfo");

         try {
            this.real.updateCurrentPositionInfo(var1);
         } finally {
            StockCallMonitor.exit("updateCurrentPositionInfo");
         }

         this.replayPending[3] = false;
      }
   }

    /** V4.1 reconstructed updateManeuverDescriptor behavior.
     * Parameters: CombiBAPNaviManeuverDescriptor[]. Returns: as declared; void methods update module state.
     */
public synchronized void updateManeuverDescriptor(CombiBAPNaviManeuverDescriptor[] var1) {
      this.latest[4] = new Object[]{var1 == null ? null : (CombiBAPNaviManeuverDescriptor[])var1.clone()};
      if (!this.blockRouteGuidance) {
         StockCallMonitor.enter("updateManeuverDescriptor");

         try {
            this.real.updateManeuverDescriptor(var1);
         } finally {
            StockCallMonitor.exit("updateManeuverDescriptor");
         }

         this.replayPending[4] = false;
      }
   }

    /** V4.1 reconstructed updateLaneGuidance behavior.
     * Parameters: boolean,CombiBAPNaviLaneGuidanceData[]. Returns: as declared; void methods update module state.
     */
public synchronized void updateLaneGuidance(boolean var1, CombiBAPNaviLaneGuidanceData[] var2) {
      this.latest[5] = new Object[]{var1 ? Boolean.TRUE : Boolean.FALSE, var2 == null ? null : (CombiBAPNaviLaneGuidanceData[])var2.clone()};
      if (!this.blockRouteGuidance) {
         StockCallMonitor.enter("updateLaneGuidance");

         try {
            this.real.updateLaneGuidance(var1, var2);
         } finally {
            StockCallMonitor.exit("updateLaneGuidance");
         }

         this.replayPending[5] = false;
      }
   }

    /** V4.1 reconstructed updateExitView behavior.
     * Parameters: int,int. Returns: as declared; void methods update module state.
     */
public synchronized void updateExitView(int var1, int var2) {
      this.latest[6] = new Object[]{new Integer(var1), new Integer(var2)};
      if (!this.blockRouteGuidance) {
         StockCallMonitor.enter("updateExitView");

         try {
            this.real.updateExitView(var1, var2);
         } finally {
            StockCallMonitor.exit("updateExitView");
         }

         this.replayPending[6] = false;
      }
   }

    /** V4.1 reconstructed updateManeuverState behavior.
     * Parameters: int. Returns: as declared; void methods update module state.
     */
public synchronized void updateManeuverState(int var1) {
      this.latest[7] = new Object[]{new Integer(var1)};
      if (!this.blockRouteGuidance) {
         StockCallMonitor.enter("updateManeuverState");

         try {
            this.real.updateManeuverState(var1);
         } finally {
            StockCallMonitor.exit("updateManeuverState");
         }

         this.replayPending[7] = false;
      }
   }

    /** V4.1 reconstructed updateTurnToInfo behavior.
     * Parameters: String,String. Returns: as declared; void methods update module state.
     */
public synchronized void updateTurnToInfo(String var1, String var2) {
      this.latest[8] = new Object[]{var1, var2};
      if (!this.blockCurrentPositionInfo) {
         StockCallMonitor.enter("updateTurnToInfo");

         try {
            this.real.updateTurnToInfo(var1, var2);
         } finally {
            StockCallMonitor.exit("updateTurnToInfo");
         }

         this.replayPending[8] = false;
      }
   }

    /** V4.1 reconstructed updateDistanceToDestination behavior.
     * Parameters: int,int,boolean. Returns: as declared; void methods update module state.
     */
public synchronized void updateDistanceToDestination(int var1, int var2, boolean var3) {
      this.latest[9] = new Object[]{new Integer(var1), new Integer(var2), var3 ? Boolean.TRUE : Boolean.FALSE};
      if (!this.fieldBlocked(9)) {
         StockCallMonitor.enter("updateDistanceToDestination");

         try {
            this.real.updateDistanceToDestination(var1, var2, var3);
         } finally {
            StockCallMonitor.exit("updateDistanceToDestination");
         }

         this.replayPending[9] = false;
      }
   }

    /** V4.1 reconstructed updateTimeToDestination behavior.
     * Parameters: int,int,long. Returns: as declared; void methods update module state.
     */
public synchronized void updateTimeToDestination(int var1, int var2, long var3) {
      this.latest[10] = new Object[]{new Integer(var1), new Integer(var2), new Long(var3)};
      if (!this.fieldBlocked(10)) {
         StockCallMonitor.enter("updateTimeToDestination");

         try {
            this.real.updateTimeToDestination(var1, var2, var3);
         } finally {
            StockCallMonitor.exit("updateTimeToDestination");
         }

         this.replayPending[10] = false;
      }
   }

    /** V4.1 reconstructed updateDestinationInfo behavior.
     * Parameters: CombiBAPDestinationInfo. Returns: as declared; void methods update module state.
     */
public synchronized void updateDestinationInfo(CombiBAPDestinationInfo var1) {
      this.latest[11] = new Object[]{var1};
      if (!this.fieldBlocked(11)) {
         StockCallMonitor.enter("updateDestinationInfo");

         try {
            this.real.updateDestinationInfo(var1);
         } finally {
            StockCallMonitor.exit("updateDestinationInfo");
         }

         this.replayPending[11] = false;
      }
   }


    private long lastReplayWarning;
    private void replayWarning(Throwable t) {
        long now = com.luka.carplay.framework.ElapsedClock.nowMs();
        if (lastReplayWarning != 0L && now >= lastReplayWarning && now - lastReplayWarning < 10000L) return;
        lastReplayWarning = now;
        try { logDisplayFailure(t); } catch (Throwable ignored) { }
    }
    /** V4.1 reconstructed replay behavior.
     * Parameters: boolean. Returns: as declared; void methods update module state.
     */
private void replay(boolean var1) {
      for (int var2 = 0; var2 < this.latest.length; var2++) {
         if (this.replayPending[var2] && this.latest[var2] != null) {
            boolean var3 = var2 == 3 || var2 >= 8;
            if (var3 == var1 && !this.fieldBlocked(var2)) {
               Object[] var4 = this.latest[var2];
               StockCallMonitor.enter("replay#" + var2);

               try {
                  switch (var2) {
                     case 0:
                        this.real.updateRGStatus(((Integer)var4[0]).intValue());
                        break;
                     case 1:
                        this.real.updateActiveRGType(((Integer)var4[0]).intValue());
                        break;
                     case 2:
                        this.real.updateDistanceToNextManeuver(((Integer)var4[0]).intValue(), ((Integer)var4[1]).intValue(), ((Boolean)var4[2]).booleanValue(), ((Integer)var4[3]).intValue());
                        break;
                     case 3:
                        this.real.updateCurrentPositionInfo((String)var4[0]);
                        break;
                     case 4:
                        this.real.updateManeuverDescriptor((CombiBAPNaviManeuverDescriptor[])var4[0]);
                        break;
                     case 5:
                        this.real.updateLaneGuidance(((Boolean)var4[0]).booleanValue(), (CombiBAPNaviLaneGuidanceData[])var4[1]);
                        break;
                     case 6:
                        this.real.updateExitView(((Integer)var4[0]).intValue(), ((Integer)var4[1]).intValue());
                        break;
                     case 7:
                        this.real.updateManeuverState(((Integer)var4[0]).intValue());
                        break;
                     case 8:
                        this.real.updateTurnToInfo((String)var4[0], (String)var4[1]);
                        break;
                     case 9:
                        this.real.updateDistanceToDestination(((Integer)var4[0]).intValue(), ((Integer)var4[1]).intValue(), ((Boolean)var4[2]).booleanValue());
                        break;
                     case 10:
                        this.real.updateTimeToDestination(((Integer)var4[0]).intValue(), ((Integer)var4[1]).intValue(), ((Long)var4[2]).longValue());
                        break;
                     case 11:
                        this.real.updateDestinationInfo((CombiBAPDestinationInfo)var4[0]);
                  }

                  this.replayPending[var2] = false;
               } catch (Throwable var10) {
                  this.replayWarning(var10);
               } finally {
                  StockCallMonitor.exit("replay#" + var2);
               }
            }
         }
      }
   }

    /** V4.1 reconstructed showInitializingScreen behavior.
     * Parameters: none. Returns: as declared; void methods update module state.
     */
public void showInitializingScreen() {
      StockCallMonitor.enter("showInitializingScreen");

      try {
         this.real.showInitializingScreen();
      } finally {
         StockCallMonitor.exit("showInitializingScreen");
      }
   }

    /** V4.1 reconstructed hideInitializingScreen behavior.
     * Parameters: none. Returns: as declared; void methods update module state.
     */
public void hideInitializingScreen() {
      StockCallMonitor.enter("hideInitializingScreen");

      try {
         this.real.hideInitializingScreen();
      } finally {
         StockCallMonitor.exit("hideInitializingScreen");
      }
   }

    public void updateCompassInfo(int a, int b) { real.updateCompassInfo(a, b); }
    public void updateTMCInfoMessages(CombiBAPTMCInfoMessage[] a) {
        real.updateTMCInfoMessages(a); }
    public void updateLastDestinationsList(CombiBAPDestinationListEntry[] a) {
        real.updateLastDestinationsList(a); }
    public void updateFavoriteDestinationsList(CombiBAPDestinationListEntry[] a) {
        real.updateFavoriteDestinationsList(a); }
    public void updateHomeAddress(CombiBAPNaviDestination a) { real.updateHomeAddress(a); }
    public void routeGuidanceActDeactResult(int a) { real.routeGuidanceActDeactResult(a); }
    public void repeatLastNavAnnouncementResult(int a) {
        real.repeatLastNavAnnouncementResult(a); }
    public void updateVoiceGuidanceState(int a) { real.updateVoiceGuidanceState(a); }
    public void updateInfoStates(int a) { real.updateInfoStates(a); }
    public void updateTrafficBlockIndication(int a) { real.updateTrafficBlockIndication(a); }
    public void updateMapColor(int a) { real.updateMapColor(a); }
    public void updateMapType(int a, int b) { real.updateMapType(a, b); }
    public void updateSupportedMapTypes(boolean a, int b) { real.updateSupportedMapTypes(a, b); }
    public void updateMapView(int a, int b) { real.updateMapView(a, b); }
    public void updateSupportedMapViews(int a, int b) { real.updateSupportedMapViews(a, b); }
    public void updateMapVisibility(boolean lvdsVisible, boolean supplementaryVisible) {
        /* The second stock status bit is the cluster KDK visibility accepted by
         * CombiBAPListener. It must reach our layer even while native RGI is gated. */
        publishMapVisibility(supplementaryVisible);
        real.updateMapVisibility(lvdsVisible, supplementaryVisible);
    }

    public static void publishMapVisibility(boolean visible) {
        try { ClusterLayerController.onVcVisibility(visible); }
        catch (Throwable t) { logDisplayFailure(t); }
    }

    public static void publishMapPresentation(boolean largeMapView) {
        try { ClusterLayerController.onVcPresentation(largeMapView); }
        catch (Throwable t) { logDisplayFailure(t); }
    }

    private static void logDisplayFailure(Throwable t) {
        /* A local layer or logger failure must never suppress the OEM Status response. */
        try { Log.w("StatusGate", "cluster display-state forwarding failed: " + t); }
        catch (Throwable ignored) { }
    }
    public void updateMapOrientation(int a) { real.updateMapOrientation(a); }
    public void updateMapScale(int a, boolean b, int c, int d, boolean e) {
        real.updateMapScale(a, b, c, d, e);   /* native map scale — not gated on this branch */
    }
    public void updateAltitude(int a, int b) {
        real.updateAltitude(a, b);            /* native altitude — not gated on this branch */
    }
    public void updateOnlineNavigationState(int a, int b, int c) {
        real.updateOnlineNavigationState(a, b, c); }
    public void updateSemidynamicRouteGuidance(CombiBAPSemiDynamicRouteInfo a) {
        real.updateSemidynamicRouteGuidance(a); }
    public void poiSearchResult(int a, int b) { real.poiSearchResult(a, b); }
    public void updatePOIListSize(int a) { real.updatePOIListSize(a); }
    public void updateFSGSetup(int a, boolean b) { real.updateFSGSetup(a, b); }
    public void updateMapPresentation(boolean largeMapView, boolean leftMenu, boolean rightMenu) {
        publishMapPresentation(largeMapView);
        real.updateMapPresentation(largeMapView, leftMenu, rightMenu);
    }
    public void updateEtcStatus(EtcStatus a) { real.updateEtcStatus(a); }
}
