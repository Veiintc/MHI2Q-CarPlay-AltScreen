package de.audi.tghu.settings.sm;

import com.luka.carplay.settings.CarPlaySettingsSmm;
import de.audi.atip.activator.AbstractSMMActivator;

/** Stock P1002 Settings lifecycle with an additional CarPlay child page. */
public class Activator extends AbstractSMMActivator {
    /** Initialize front machines and OEM proxy IDs. Params: none. Returns: none. */
    public void init() {
        this.smmList = new SettingsSMM[8];
        if (this.framework.isFrontMU()) {
            this.smmList[0] = front(0, "main");
            if (this.framework.isDualView()) this.smmList[2] = front(2, "frontPassenger");
        }
        this.reqActionProxies = SettingsSMMActions.REQUIRED_ACTION_PROXY_MODULE_IDS;
    }

    /** Create an extended machine, retaining OEM fallback. Params: terminal/name. Returns: machine. */
    private SettingsSMM front(int terminal, String name) {
        try { return new CarPlaySettingsSmm(this.framework, terminal, name); }
        catch (Throwable error) { return new SettingsSMM(this.framework, terminal, name); }
    }
}
