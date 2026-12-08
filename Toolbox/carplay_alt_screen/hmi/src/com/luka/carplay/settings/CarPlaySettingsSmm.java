package com.luka.carplay.settings;

import de.audi.atip.base.IFrameworkAccess;
import de.audi.atip.statemachine.SMEventSystem;
import de.audi.tghu.settings.sm.SettingsSMM;

/** Adds a Settings child state while retaining the firmware's own state machine. */
public final class CarPlaySettingsSmm extends SettingsSMM {
    /** Private screen/event IDs are outside the inspected OEM resource range. */
    public static final int SCREEN = 1199000, OPEN = 1199000;
    static final int FIRST_GROUP = SCREEN + 1, GROUP_COUNT = 5;
    static final int NAVIGATION_GROUP = 1, RGI_POSITION = FIRST_GROUP + GROUP_COUNT;
    public static volatile boolean ready;

    /** Create the front Settings machine. Params: framework, terminal, name. Returns: new machine. */
    public CarPlaySettingsSmm(IFrameworkAccess framework, int terminal, String name) {
        super(framework, terminal, name);
    }

    /** Initialize OEM tables, then append navigation. Params: none. Returns: none. */
    protected void init() {
        super.init();
        installNavigation();
        ready = true;
    }

    /** Append the CarPlay settings screens only on the inspected P1002 graph.
     * Params: none. Returns: none; rejects unexpected graphs before changing them.
     */
    protected void installNavigation() {
        if (stateFlagList.length != 182 || transFlagList.length != 363
                || stateDHSList[142] != 1100040 || stateSuperstateList[142] != 1100128)
            throw new IllegalStateException("unsupported Settings navigation graph");
        int[] events = stateTriggerEventList[128], transitions = stateOutTransList[128];
        for (int i = 0; i < events.length; i++)
            if (events[i] == OPEN) throw new IllegalStateException("Settings event collision");
        final int settingsState = 1100182;
        final int enterSettings = 1100363, backToOem = 1100364;
        int[] returnEvents = {2, SMEventSystem.HK_RETURN, SMEventSystem.JS_FASTBACK};
        int[] settingsEvents = returnEvents;
        int[] settingsTransitions = {backToOem, backToOem, backToOem};
        for (int group = 0; group < GROUP_COUNT; group++) {
            settingsEvents = append(settingsEvents, FIRST_GROUP + group);
            settingsTransitions = append(settingsTransitions, backToOem + 1 + 2 * group);
        }
        addScreen(SCREEN, settingsEvents, settingsTransitions);
        stateTriggerEventList[128] = append(events, OPEN);
        stateOutTransList[128] = append(transitions, enterSettings);
        addTransition(settingsState);
        addTransition(1100142);
        for (int group = 0; group < GROUP_COUNT; group++) {
            int backToSettings = backToOem + 2 + 2 * group;
            int[] groupEvents = returnEvents;
            int[] groupTransitions = {backToSettings, backToSettings, backToSettings};
            if (group == NAVIGATION_GROUP) {
                groupEvents = append(groupEvents, RGI_POSITION);
                groupTransitions = append(groupTransitions, backToOem + 1 + 2 * GROUP_COUNT);
            }
            addScreen(FIRST_GROUP + group, groupEvents, groupTransitions);
            addTransition(settingsState + 1 + group);
            addTransition(settingsState);
        }
        int backToNavigation = backToOem + 2 + 2 * GROUP_COUNT;
        addScreen(RGI_POSITION, returnEvents,
            new int[]{backToNavigation, backToNavigation, backToNavigation});
        addTransition(settingsState + 1 + GROUP_COUNT);
        addTransition(settingsState + 1 + NAVIGATION_GROUP);
    }

    private void addScreen(int screen, int[] events, int[] transitions) {
        stateFlagList = append(stateFlagList, 0);
        stateSuperstateList = append(stateSuperstateList, 1100128);
        stateDHSList = append(stateDHSList, screen);
        stateTriggerEventList = appendRows(stateTriggerEventList, events);
        stateOutTransList = appendRows(stateOutTransList, transitions);
        stateMediatorList = appendRows(stateMediatorList, null);
        stateSyncTriggerList = appendRows(stateSyncTriggerList, null);
        stateSyncExitTriggerList = appendRows(stateSyncExitTriggerList, null);
        stateSyncTargetList = appendRows(stateSyncTargetList, null);
    }

    private void addTransition(int target) {
        transFlagList = append(transFlagList, 0);
        transTrgtStateList = appendRows(transTrgtStateList, new int[]{target});
        transTrgtFlagList = appendRows(transTrgtFlagList, new int[]{64});
    }

    /** Copy and append an integer. Params: old array and value. Returns: independent array. */
    private static int[] append(int[] old, int value) {
        int[] copy = new int[old.length + 1];
        System.arraycopy(old, 0, copy, 0, old.length);
        copy[old.length] = value;
        return copy;
    }

    /** Copy a row table and append a row. Params: old table and row. Returns: new outer table. */
    private static int[][] appendRows(int[][] old, int[] row) {
        int[][] copy = new int[old.length + 1][];
        System.arraycopy(old, 0, copy, 0, old.length);
        copy[old.length] = row;
        return copy;
    }
}
