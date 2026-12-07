package de.audi.atip.interapp.combi.bap.phone.data;
/* Descriptor-only stub checked against CN-P1002 javap; never package. */
public final class CombiBAPhoneMobileBatteryLevel {
    public static final int BATTERY_LEVEL_UNKNOWN_DEVICE_NOT_CONNECTED = 255;
    public static final int BATTERY_LEVEL_UNKNOWN_LEVEL_NOT_RECEIVED = 254;
    public static final int BATTERY_LEVEL_CHARGE_LEVEL_0 = 0;
    public static final int BATTERY_LEVEL_CHARGE_LEVEL_0_19 = 19;
    public static final int BATTERY_LEVEL_CHARGE_LEVEL_20_39 = 39;
    public static final int BATTERY_LEVEL_CHARGE_LEVEL_40_59 = 59;
    public static final int BATTERY_LEVEL_CHARGE_LEVEL_60_79 = 79;
    public static final int BATTERY_LEVEL_CHARGE_LEVEL_80_100 = 100;
/** Compile-only ABI placeholder. Parameters: as declared. Returns: inert placeholder; never installed. */
public static CombiBAPhoneMobileBatteryLevel createOnlyMobileChargeLevel1(ChargeLevel value) { return null; }
/** Compile-only ABI placeholder. Parameters: as declared. Returns: inert placeholder; never installed. */
public ChargeLevel getMobileChargeLevel1() { return null; }
/** Compile-only ABI placeholder. Parameters: as declared. Returns: inert placeholder; never installed. */
public ChargeLevel getMobileChargeLevel2() { return null; }
/** Compile-only ABI placeholder. Parameters: as declared. Returns: inert placeholder; never installed. */
public ChargeLevel getHandsetChargeLevel1() { return null; }
/** Compile-only ABI placeholder. Parameters: as declared. Returns: inert placeholder; never installed. */
public ChargeLevel getHandsetChargeLevel2() { return null; }
public static final class ChargeLevel {
/** Compile-only ABI placeholder. Parameters: as declared. Returns: inert placeholder; never installed. */
public ChargeLevel(int percent, boolean critical) {}
/** Compile-only ABI placeholder. Parameters: as declared. Returns: inert placeholder; never installed. */
public int getChargeLevelPercent() { return 0; }
/** Compile-only ABI placeholder. Parameters: as declared. Returns: inert placeholder; never installed. */
public boolean isCritical() { return false; }
}
}
