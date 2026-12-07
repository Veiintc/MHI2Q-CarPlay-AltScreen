package de.audi.tghu.settings.hmi;

import com.luka.carplay.settings.CarPlaySettingsUi;
import de.audi.atip.activator.AbstractHMIActivator;
import de.audi.atip.hmi.HMIConditionBank;
import de.audi.atip.hmi.view.AbstractScreenFactory;
import de.audi.atip.model.SettingsModelBank;
import de.audi.tghu.settings.hmi.evohigh.SettingsConditionBank;
import de.audi.tghu.settings.hmi.evohigh.SettingsScreenFactory;

/** Registers additional native Settings controls without replacing OEM settings. */
public class Activator extends AbstractHMIActivator {
    private SettingsScreenFactory instance;
    private SettingsConditionBank conditions;

    /** Register module 11 and its models. Params: none. Returns: new activator. */
    public Activator() {
        super(11, "Settings", System.getProperty("variant.skin", "EvoHigh"), newBank());
    }

    /** Create extended models with OEM fallback. Params: none. Returns: Settings model bank. */
    private static SettingsModelBank newBank() {
        try { return new CarPlaySettingsUi.Bank(); }
        catch (Throwable error) { return new SettingsModelBank(); }
    }

    /** Lazily create the native page factory. Params: none. Returns: cached screen factory. */
    protected synchronized AbstractScreenFactory getScreenFactory() {
        if (instance == null) {
            try { instance = new CarPlaySettingsUi.Factory(getFramework()); }
            catch (Throwable error) { instance = new SettingsScreenFactory(getFramework()); }
        }
        return instance;
    }

    /** Preserve OEM condition handling. Params: none. Returns: cached condition bank. */
    public HMIConditionBank getConditionBank() {
        if (conditions == null) conditions = new SettingsConditionBank((SettingsScreenFactory)getScreenFactory());
        return conditions;
    }
}
