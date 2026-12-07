/* Reconstructed from V4.1 Fix2 with REA and Vineflower.
 * Reference JAR SHA256: 9dc0a25c395909abe77a5752fae3c950549151e8613b6bc893145f6e27ad091f
 * Reconstructed behavior, not the original author's source. */
package com.luka.carplay.routeguidance;

import com.luka.carplay.framework.CrashTrace;
import de.audi.atip.interapp.combi.bap.audio.data.CombiBAPTMCInfoMessage;
import de.audi.atip.interapp.combi.bap.navi.CombiBAPServiceNavi;
import de.audi.atip.interapp.combi.bap.navi.data.CombiBAPDestinationInfo;
import de.audi.atip.interapp.combi.bap.navi.data.CombiBAPDestinationListEntry;
import de.audi.atip.interapp.combi.bap.navi.data.CombiBAPNaviDestination;
import de.audi.atip.interapp.combi.bap.navi.data.CombiBAPNaviLaneGuidanceData;
import de.audi.atip.interapp.combi.bap.navi.data.CombiBAPNaviManeuverDescriptor;
import de.audi.atip.interapp.combi.bap.navi.data.CombiBAPSemiDynamicRouteInfo;
import de.audi.atip.interapp.combi.bap.navi.data.EtcStatus;

final class TracedNaviService implements CombiBAPServiceNavi {
   private static final int MAX_TEXT_CHARS = 64;
   final CombiBAPServiceNavi real;
    /** V4.1 reconstructed TracedNaviService behavior.
     * Parameters: CombiBAPServiceNavi. Returns: as declared; void methods update module state.
     */
TracedNaviService(CombiBAPServiceNavi var1) {
      this.real = var1;
   }

    /** V4.1 reconstructed in behavior.
     * Parameters: String,String. Returns: as declared; void methods update module state.
     */
private static void in(String var0, String var1) {
      if (CrashTrace.isEnabled()) {
         CrashTrace.step("BAP> " + var0 + var1);
      }
   }

    /** V4.1 reconstructed out behavior.
     * Parameters: String. Returns: as declared; void methods update module state.
     */
private static void out(String var0) {
      if (CrashTrace.isEnabled()) {
         CrashTrace.step("BAP< " + var0);
      }
   }

    /** V4.1 reconstructed text behavior.
     * Parameters: String. Returns: as declared; void methods update module state.
     */
static String text(String var0) {
      if (var0 == null) {
         return "null";
      } else {
         int var1 = 0;

         for (int var2 = 0; var2 < var0.length(); var2++) {
            char var3 = var0.charAt(var2);
            if (var3 < 128) {
               var1++;
            } else if (var3 < 2048) {
               var1 += 2;
            } else if (var3 >= '\ud800' && var3 <= '\udbff' && var2 + 1 < var0.length()) {
               var1 += 4;
               var2++;
            } else {
               var1 += 3;
            }
         }

         String var6 = var0.length() > 64 ? var0.substring(0, 64) + "..." : var0;
         StringBuffer var7 = new StringBuffer(var6.length() + 24);
         var7.append("chars=").append(var0.length()).append(",bytes=").append(var1).append(",\"");

         for (int var4 = 0; var4 < var6.length(); var4++) {
            char var5 = var6.charAt(var4);
            var7.append(var5 < ' ' ? '?' : var5);
         }

         return var7.append('"').toString();
      }
   }

    /** V4.1 reconstructed n behavior.
     * Parameters: Object[]. Returns: as declared; void methods update module state.
     */
private static String n(Object[] var0) {
      return var0 == null ? "null" : String.valueOf(var0.length);
   }

    /** V4.1 reconstructed obj behavior.
     * Parameters: Object. Returns: as declared; void methods update module state.
     */
private static String obj(Object var0) {
      return var0 == null ? "null" : var0.getClass().getName();
   }

    /** V4.1 reconstructed updateRGStatus behavior.
     * Parameters: int. Returns: as declared; void methods update module state.
     */
public void updateRGStatus(int var1) {
      in("updateRGStatus", " a=" + var1);

      try {
         this.real.updateRGStatus(var1);
      } finally {
         out("updateRGStatus");
      }
   }

    /** V4.1 reconstructed updateActiveRGType behavior.
     * Parameters: int. Returns: as declared; void methods update module state.
     */
public void updateActiveRGType(int var1) {
      in("updateActiveRGType", " a=" + var1);

      try {
         this.real.updateActiveRGType(var1);
      } finally {
         out("updateActiveRGType");
      }
   }

    /** V4.1 reconstructed updateDistanceToNextManeuver behavior.
     * Parameters: int,int,boolean,int. Returns: as declared; void methods update module state.
     */
public void updateDistanceToNextManeuver(int var1, int var2, boolean var3, int var4) {
      in("updateDistanceToNextManeuver", " a=" + var1 + " b=" + var2 + " c=" + var3 + " d=" + var4);

      try {
         this.real.updateDistanceToNextManeuver(var1, var2, var3, var4);
      } finally {
         out("updateDistanceToNextManeuver");
      }
   }

    /** V4.1 reconstructed updateCurrentPositionInfo behavior.
     * Parameters: String. Returns: as declared; void methods update module state.
     */
public void updateCurrentPositionInfo(String var1) {
      in("updateCurrentPositionInfo", " a=" + text(var1));

      try {
         this.real.updateCurrentPositionInfo(var1);
      } finally {
         out("updateCurrentPositionInfo");
      }
   }

    /** V4.1 reconstructed updateManeuverDescriptor behavior.
     * Parameters: CombiBAPNaviManeuverDescriptor[]. Returns: as declared; void methods update module state.
     */
public void updateManeuverDescriptor(CombiBAPNaviManeuverDescriptor[] var1) {
      in("updateManeuverDescriptor", " n=" + n(var1));

      try {
         this.real.updateManeuverDescriptor(var1);
      } finally {
         out("updateManeuverDescriptor");
      }
   }

    /** V4.1 reconstructed updateLaneGuidance behavior.
     * Parameters: boolean,CombiBAPNaviLaneGuidanceData[]. Returns: as declared; void methods update module state.
     */
public void updateLaneGuidance(boolean var1, CombiBAPNaviLaneGuidanceData[] var2) {
      in("updateLaneGuidance", " a=" + var1 + " n=" + n(var2));

      try {
         this.real.updateLaneGuidance(var1, var2);
      } finally {
         out("updateLaneGuidance");
      }
   }

    /** V4.1 reconstructed updateExitView behavior.
     * Parameters: int,int. Returns: as declared; void methods update module state.
     */
public void updateExitView(int var1, int var2) {
      in("updateExitView", " a=" + var1 + " b=" + var2);

      try {
         this.real.updateExitView(var1, var2);
      } finally {
         out("updateExitView");
      }
   }

    /** V4.1 reconstructed updateManeuverState behavior.
     * Parameters: int. Returns: as declared; void methods update module state.
     */
public void updateManeuverState(int var1) {
      in("updateManeuverState", " a=" + var1);

      try {
         this.real.updateManeuverState(var1);
      } finally {
         out("updateManeuverState");
      }
   }

    /** V4.1 reconstructed showInitializingScreen behavior.
     * Parameters: none. Returns: as declared; void methods update module state.
     */
public void showInitializingScreen() {
      in("showInitializingScreen", "");

      try {
         this.real.showInitializingScreen();
      } finally {
         out("showInitializingScreen");
      }
   }

    /** V4.1 reconstructed hideInitializingScreen behavior.
     * Parameters: none. Returns: as declared; void methods update module state.
     */
public void hideInitializingScreen() {
      in("hideInitializingScreen", "");

      try {
         this.real.hideInitializingScreen();
      } finally {
         out("hideInitializingScreen");
      }
   }

    /** V4.1 reconstructed updateCompassInfo behavior.
     * Parameters: int,int. Returns: as declared; void methods update module state.
     */
public void updateCompassInfo(int var1, int var2) {
      in("updateCompassInfo", " a=" + var1 + " b=" + var2);

      try {
         this.real.updateCompassInfo(var1, var2);
      } finally {
         out("updateCompassInfo");
      }
   }

    /** V4.1 reconstructed updateTurnToInfo behavior.
     * Parameters: String,String. Returns: as declared; void methods update module state.
     */
public void updateTurnToInfo(String var1, String var2) {
      in("updateTurnToInfo", " a=" + text(var1) + " b=" + text(var2));

      try {
         this.real.updateTurnToInfo(var1, var2);
      } finally {
         out("updateTurnToInfo");
      }
   }

    /** V4.1 reconstructed updateDistanceToDestination behavior.
     * Parameters: int,int,boolean. Returns: as declared; void methods update module state.
     */
public void updateDistanceToDestination(int var1, int var2, boolean var3) {
      in("updateDistanceToDestination", " a=" + var1 + " b=" + var2 + " c=" + var3);

      try {
         this.real.updateDistanceToDestination(var1, var2, var3);
      } finally {
         out("updateDistanceToDestination");
      }
   }

    /** V4.1 reconstructed updateTimeToDestination behavior.
     * Parameters: int,int,long. Returns: as declared; void methods update module state.
     */
public void updateTimeToDestination(int var1, int var2, long var3) {
      in("updateTimeToDestination", " a=" + var1 + " b=" + var2 + " c=" + var3);

      try {
         this.real.updateTimeToDestination(var1, var2, var3);
      } finally {
         out("updateTimeToDestination");
      }
   }

    /** V4.1 reconstructed updateTMCInfoMessages behavior.
     * Parameters: CombiBAPTMCInfoMessage[]. Returns: as declared; void methods update module state.
     */
public void updateTMCInfoMessages(CombiBAPTMCInfoMessage[] var1) {
      in("updateTMCInfoMessages", " n=" + n(var1));

      try {
         this.real.updateTMCInfoMessages(var1);
      } finally {
         out("updateTMCInfoMessages");
      }
   }

    /** V4.1 reconstructed updateLastDestinationsList behavior.
     * Parameters: CombiBAPDestinationListEntry[]. Returns: as declared; void methods update module state.
     */
public void updateLastDestinationsList(CombiBAPDestinationListEntry[] var1) {
      in("updateLastDestinationsList", " n=" + n(var1));

      try {
         this.real.updateLastDestinationsList(var1);
      } finally {
         out("updateLastDestinationsList");
      }
   }

    /** V4.1 reconstructed updateFavoriteDestinationsList behavior.
     * Parameters: CombiBAPDestinationListEntry[]. Returns: as declared; void methods update module state.
     */
public void updateFavoriteDestinationsList(CombiBAPDestinationListEntry[] var1) {
      in("updateFavoriteDestinationsList", " n=" + n(var1));

      try {
         this.real.updateFavoriteDestinationsList(var1);
      } finally {
         out("updateFavoriteDestinationsList");
      }
   }

    /** V4.1 reconstructed updateHomeAddress behavior.
     * Parameters: CombiBAPNaviDestination. Returns: as declared; void methods update module state.
     */
public void updateHomeAddress(CombiBAPNaviDestination var1) {
      in("updateHomeAddress", " a=" + obj(var1));

      try {
         this.real.updateHomeAddress(var1);
      } finally {
         out("updateHomeAddress");
      }
   }

    /** V4.1 reconstructed routeGuidanceActDeactResult behavior.
     * Parameters: int. Returns: as declared; void methods update module state.
     */
public void routeGuidanceActDeactResult(int var1) {
      in("routeGuidanceActDeactResult", " a=" + var1);

      try {
         this.real.routeGuidanceActDeactResult(var1);
      } finally {
         out("routeGuidanceActDeactResult");
      }
   }

    /** V4.1 reconstructed repeatLastNavAnnouncementResult behavior.
     * Parameters: int. Returns: as declared; void methods update module state.
     */
public void repeatLastNavAnnouncementResult(int var1) {
      in("repeatLastNavAnnouncementResult", " a=" + var1);

      try {
         this.real.repeatLastNavAnnouncementResult(var1);
      } finally {
         out("repeatLastNavAnnouncementResult");
      }
   }

    /** V4.1 reconstructed updateVoiceGuidanceState behavior.
     * Parameters: int. Returns: as declared; void methods update module state.
     */
public void updateVoiceGuidanceState(int var1) {
      in("updateVoiceGuidanceState", " a=" + var1);

      try {
         this.real.updateVoiceGuidanceState(var1);
      } finally {
         out("updateVoiceGuidanceState");
      }
   }

    /** V4.1 reconstructed updateInfoStates behavior.
     * Parameters: int. Returns: as declared; void methods update module state.
     */
public void updateInfoStates(int var1) {
      in("updateInfoStates", " a=" + var1);

      try {
         this.real.updateInfoStates(var1);
      } finally {
         out("updateInfoStates");
      }
   }

    /** V4.1 reconstructed updateTrafficBlockIndication behavior.
     * Parameters: int. Returns: as declared; void methods update module state.
     */
public void updateTrafficBlockIndication(int var1) {
      in("updateTrafficBlockIndication", " a=" + var1);

      try {
         this.real.updateTrafficBlockIndication(var1);
      } finally {
         out("updateTrafficBlockIndication");
      }
   }

    /** V4.1 reconstructed updateMapColor behavior.
     * Parameters: int. Returns: as declared; void methods update module state.
     */
public void updateMapColor(int var1) {
      in("updateMapColor", " a=" + var1);

      try {
         this.real.updateMapColor(var1);
      } finally {
         out("updateMapColor");
      }
   }

    /** V4.1 reconstructed updateMapType behavior.
     * Parameters: int,int. Returns: as declared; void methods update module state.
     */
public void updateMapType(int var1, int var2) {
      in("updateMapType", " a=" + var1 + " b=" + var2);

      try {
         this.real.updateMapType(var1, var2);
      } finally {
         out("updateMapType");
      }
   }

    /** V4.1 reconstructed updateSupportedMapTypes behavior.
     * Parameters: boolean,int. Returns: as declared; void methods update module state.
     */
public void updateSupportedMapTypes(boolean var1, int var2) {
      in("updateSupportedMapTypes", " a=" + var1 + " b=" + var2);

      try {
         this.real.updateSupportedMapTypes(var1, var2);
      } finally {
         out("updateSupportedMapTypes");
      }
   }

    /** V4.1 reconstructed updateMapView behavior.
     * Parameters: int,int. Returns: as declared; void methods update module state.
     */
public void updateMapView(int var1, int var2) {
      in("updateMapView", " a=" + var1 + " b=" + var2);

      try {
         this.real.updateMapView(var1, var2);
      } finally {
         out("updateMapView");
      }
   }

    /** V4.1 reconstructed updateSupportedMapViews behavior.
     * Parameters: int,int. Returns: as declared; void methods update module state.
     */
public void updateSupportedMapViews(int var1, int var2) {
      in("updateSupportedMapViews", " a=" + var1 + " b=" + var2);

      try {
         this.real.updateSupportedMapViews(var1, var2);
      } finally {
         out("updateSupportedMapViews");
      }
   }

    /** V4.1 reconstructed updateMapVisibility behavior.
     * Parameters: boolean,boolean. Returns: as declared; void methods update module state.
     */
public void updateMapVisibility(boolean var1, boolean var2) {
      in("updateMapVisibility", " a=" + var1 + " b=" + var2);

      try {
         this.real.updateMapVisibility(var1, var2);
      } finally {
         out("updateMapVisibility");
      }
   }

    /** V4.1 reconstructed updateMapOrientation behavior.
     * Parameters: int. Returns: as declared; void methods update module state.
     */
public void updateMapOrientation(int var1) {
      in("updateMapOrientation", " a=" + var1);

      try {
         this.real.updateMapOrientation(var1);
      } finally {
         out("updateMapOrientation");
      }
   }

    /** V4.1 reconstructed updateMapScale behavior.
     * Parameters: int,boolean,int,int,boolean. Returns: as declared; void methods update module state.
     */
public void updateMapScale(int var1, boolean var2, int var3, int var4, boolean var5) {
      in("updateMapScale", " a=" + var1 + " b=" + var2 + " c=" + var3 + " d=" + var4 + " e=" + var5);

      try {
         this.real.updateMapScale(var1, var2, var3, var4, var5);
      } finally {
         out("updateMapScale");
      }
   }

    /** V4.1 reconstructed updateDestinationInfo behavior.
     * Parameters: CombiBAPDestinationInfo. Returns: as declared; void methods update module state.
     */
public void updateDestinationInfo(CombiBAPDestinationInfo var1) {
      in("updateDestinationInfo", " a=" + obj(var1));

      try {
         this.real.updateDestinationInfo(var1);
      } finally {
         out("updateDestinationInfo");
      }
   }

    /** V4.1 reconstructed updateAltitude behavior.
     * Parameters: int,int. Returns: as declared; void methods update module state.
     */
public void updateAltitude(int var1, int var2) {
      in("updateAltitude", " a=" + var1 + " b=" + var2);

      try {
         this.real.updateAltitude(var1, var2);
      } finally {
         out("updateAltitude");
      }
   }

    /** V4.1 reconstructed updateOnlineNavigationState behavior.
     * Parameters: int,int,int. Returns: as declared; void methods update module state.
     */
public void updateOnlineNavigationState(int var1, int var2, int var3) {
      in("updateOnlineNavigationState", " a=" + var1 + " b=" + var2 + " c=" + var3);

      try {
         this.real.updateOnlineNavigationState(var1, var2, var3);
      } finally {
         out("updateOnlineNavigationState");
      }
   }

    /** V4.1 reconstructed updateSemidynamicRouteGuidance behavior.
     * Parameters: CombiBAPSemiDynamicRouteInfo. Returns: as declared; void methods update module state.
     */
public void updateSemidynamicRouteGuidance(CombiBAPSemiDynamicRouteInfo var1) {
      in("updateSemidynamicRouteGuidance", " a=" + obj(var1));

      try {
         this.real.updateSemidynamicRouteGuidance(var1);
      } finally {
         out("updateSemidynamicRouteGuidance");
      }
   }

    /** V4.1 reconstructed poiSearchResult behavior.
     * Parameters: int,int. Returns: as declared; void methods update module state.
     */
public void poiSearchResult(int var1, int var2) {
      in("poiSearchResult", " a=" + var1 + " b=" + var2);

      try {
         this.real.poiSearchResult(var1, var2);
      } finally {
         out("poiSearchResult");
      }
   }

    /** V4.1 reconstructed updatePOIListSize behavior.
     * Parameters: int. Returns: as declared; void methods update module state.
     */
public void updatePOIListSize(int var1) {
      in("updatePOIListSize", " a=" + var1);

      try {
         this.real.updatePOIListSize(var1);
      } finally {
         out("updatePOIListSize");
      }
   }

    /** V4.1 reconstructed updateFSGSetup behavior.
     * Parameters: int,boolean. Returns: as declared; void methods update module state.
     */
public void updateFSGSetup(int var1, boolean var2) {
      in("updateFSGSetup", " a=" + var1 + " b=" + var2);

      try {
         this.real.updateFSGSetup(var1, var2);
      } finally {
         out("updateFSGSetup");
      }
   }

    /** V4.1 reconstructed updateMapPresentation behavior.
     * Parameters: boolean,boolean,boolean. Returns: as declared; void methods update module state.
     */
public void updateMapPresentation(boolean var1, boolean var2, boolean var3) {
      in("updateMapPresentation", " a=" + var1 + " b=" + var2 + " c=" + var3);

      try {
         this.real.updateMapPresentation(var1, var2, var3);
      } finally {
         out("updateMapPresentation");
      }
   }

    /** V4.1 reconstructed updateEtcStatus behavior.
     * Parameters: EtcStatus. Returns: as declared; void methods update module state.
     */
public void updateEtcStatus(EtcStatus var1) {
      in("updateEtcStatus", " a=" + obj(var1));

      try {
         this.real.updateEtcStatus(var1);
      } finally {
         out("updateEtcStatus");
      }
   }

}
