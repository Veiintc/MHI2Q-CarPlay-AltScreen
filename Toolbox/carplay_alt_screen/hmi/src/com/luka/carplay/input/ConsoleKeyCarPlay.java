/*
 * Console key destinations and the stock-listener wrapper follow LuKa PR #109
 * (Copyright 2026 Hasseeb Hussain, GPL-3.0), adapted to P1002's key timing.
 */
package com.luka.carplay.input;

import java.io.File;
import java.lang.reflect.Field;

import com.luka.carplay.framework.Log;
import com.luka.carplay.settings.CarPlayMenuConfig;
import com.luka.carplay.telephony.CarPlayDisclaimerSkip;
import com.luka.carplay.telephony.GatedPhoneService;
import de.audi.app.terminalmode.IContext;
import de.audi.app.terminalmode.device.TMDevice;
import de.audi.app.terminalmode.dsi.carplay.CarplayDSILifecycleController;
import de.audi.app.terminalmode.dsi.carplay.DSICarplaySafe;
import de.audi.app.terminalmode.smartphone.carplay.CarPlayDSIManager;
import de.audi.atip.base.IFrameworkAccess;
import de.audi.atip.hmi.HMIService;
import de.audi.atip.hmi.IRootWindow;
import de.audi.atip.hmi.event.EventDispatcher;
import de.audi.atip.hmi.event.KeyEvent;
import de.audi.atip.hmi.event.RunnableEvent;
import de.audi.atip.hmi.model.ButtonListener;
import de.audi.atip.hmi.model.ButtonModel;
import de.audi.atip.hmi.view.Screen;
import de.audi.atip.keyhandling.IKeyEventDistributor;

public final class ConsoleKeyCarPlay {
    private static final String TAG = "ConsoleKey";
    private static final int MAIN = 0, CARPLAY_SCREEN = 3200000;
    private static final int[] MODELS = {116, 114, 118, 119};
    private static final int[] KEYS = {KeyEvent.KEY_NAV, KeyEvent.KEY_MED, KeyEvent.KEY_TEL, KeyEvent.KEY_TUN};
    // DSI UI ids: navigation, now playing, phone, media.
    private static final int[] DESTINATIONS = {3, 5, 2, 4};
    private static final int HOLD_LIMIT_MS = 500;
    private static final ThreadLocal releasedComboPress = new ThreadLocal();
    private static volatile IContext requestedContext;
    // Listener ownership and button state are confined to the HMI dispatch thread.
    private static Session installed;

    private ConsoleKeyCarPlay() { }

    public static void activate(Object context) {
        if (!(context instanceof IContext)) return;
        requestedContext = (IContext)context;
        refresh((IContext)context);
    }

    public static void deactivate() {
        IContext previous = requestedContext;
        requestedContext = null;
        refresh(previous);
    }

    public static void refreshSetting() {
        refresh(requestedContext);
    }

    /** Scope provenance to the stock dispatch that generates keyPressed and keyTyped. */
    public static void dispatchPressed(IKeyEventDistributor distributor, KeyEvent event, boolean fromPhysicalRelease) {
        Object previous = releasedComboPress.get();
        releasedComboPress.set(fromPhysicalRelease ? event : null);
        try { distributor.keyPressed(event); }
        finally { releasedComboPress.set(previous); }
    }

    private static void refresh(IContext context) {
        if (context == null) return;
        try {
            final IFrameworkAccess framework = context.getFramework();
            EventDispatcher dispatcher = framework.getHMIService().getEventDispatcher();
            if (dispatcher.isDispatchThread()) reconcile(framework);
            else dispatcher.postEvent(new RunnableEvent(new Runnable() {
                public void run() { reconcile(framework); }
            }));
        } catch (Throwable error) {
            Log.w(TAG, "could not refresh button listeners: " + error);
        }
    }

    private static Field accessibleField(Class owner, String name) throws Exception {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static void reconcile(IFrameworkAccess framework) {
        reconcile(framework, new File(CarPlayMenuConfig.ROOT));
    }

    private static void reconcile(IFrameworkAccess framework, File runtimeRoot) {
        try {
            IContext context = requestedContext;
            boolean enabled = context != null && context.getFramework() == framework
                && CarPlayMenuConfig.consoleKeysEnabled(runtimeRoot);
            if (installed != null && installed.framework == framework && (!enabled || installed.context != context)) {
                installed.uninstall();
                installed = null;
            }
            if (!enabled || installed != null) return;
            Class type = Class.forName("de.audi.app.terminalmode.SmartphoneManager$SmartphoneType");
            Object qualifier = accessibleField(type, "CARPLAY").get(null);
            Object manager = context.get(qualifier, CarPlayDSIManager.class);
            Object controller = accessibleField(CarPlayDSIManager.class, "carPlayDSILifecycleController").get(manager);
            // P1002's ICarplayDSIController maps page ids above 1 to 0. Use the same
            // DSICarplaySafe proxy the OEM controller uses for the actual DSI call.
            DSICarplaySafe dsi = (DSICarplaySafe)accessibleField(CarplayDSILifecycleController.class,
                "dsiCarplaySafe").get(controller);
            if (dsi == null) return;
            Session session = new Session(context, framework, dsi, accessibleField(ButtonModel.class, "buttonListener"));
            session.install();
            installed = session;
        } catch (Throwable error) {
            Log.w(TAG, "button listener setup failed: " + error);
        }
    }

    static final class Session {
        final IContext context;
        final IFrameworkAccess framework;
        final DSICarplaySafe dsi;
        final Field listenerField;
        final Wrapper[] wrappers = new Wrapper[MODELS.length];

        Session(IContext context, IFrameworkAccess framework, DSICarplaySafe dsi, Field listenerField) {
            this.context = context;
            this.framework = framework;
            this.dsi = dsi;
            this.listenerField = listenerField;
        }

        void install() throws Exception {
            HMIService hmi = framework.getHMIService();
            try {
                for (int i = 0; i < MODELS.length; i++) {
                    Object model = hmi.getModel(MODELS[i]);
                    if (!(model instanceof ButtonModel)) throw new IllegalStateException("missing model " + MODELS[i]);
                    ButtonModel button = (ButtonModel)model;
                    ButtonListener stock = (ButtonListener)listenerField.get(button);
                    if (stock == null) throw new IllegalStateException("missing listener for " + MODELS[i]);
                    Wrapper wrapper = new Wrapper(this, button, stock, i);
                    wrappers[i] = wrapper;
                    button.setButtonListener(wrapper);
                }
            } catch (Exception error) {
                uninstall();
                throw error;
            }
        }

        void uninstall() {
            for (int i = 0; i < wrappers.length; i++) {
                Wrapper wrapper = wrappers[i];
                if (wrapper == null) continue;
                try {
                    if (listenerField.get(wrapper.model) == wrapper) {
                        wrapper.model.setButtonListener(wrapper.stock);
                        wrapper.flush();
                    } else wrapper.pending = null;
                } catch (Throwable error) {
                    Log.w(TAG, "could not restore model " + MODELS[i] + ": " + error);
                }
            }
        }

        boolean eligible(int key) {
            if (this != installed || context != requestedContext) return false;
            try {
                TMDevice device = context.getDeviceManager().getActiveDevice();
                return device != null && device.isCarplayDevice() && device.isActive() && device.isSelected()
                    && (key != KeyEvent.KEY_TEL || !GatedPhoneService.hasCarPlayCall());
            } catch (Throwable error) {
                Log.w(TAG, "could not check CarPlay session: " + error);
                return false;
            }
        }

        boolean open(int index) {
            try {
                IRootWindow root = framework.getHMIService().getRootWindow(MAIN);
                Screen screen = root == null ? null : root.getCurrentScreen();
                dsi.requestUI(DESTINATIONS[index]);
                return screen != null && screen.getID() == CARPLAY_SCREEN
                    || CarPlayDisclaimerSkip.switchToCarPlay(framework, TAG);
            } catch (Throwable error) {
                Log.w(TAG, "could not open CarPlay page: " + error);
                return false;
            }
        }
    }

    static final class Wrapper implements ButtonListener {
        final Session session;
        final ButtonModel model;
        final ButtonListener stock;
        final int index;
        private boolean down, typed;
        private Pending pending;

        Wrapper(Session session, ButtonModel model, ButtonListener stock, int index) {
            this.session = session;
            this.model = model;
            this.stock = stock;
            this.index = index;
        }

        private boolean matches(int id, int key, int terminal) {
            return terminal == MAIN && id == MODELS[index] && key == KEYS[index];
        }

        public void keyPressed(int id, int key, int terminal) {
            if (matches(id, key, terminal) && !down) {
                down = true;
                typed = false;
            }
            stock.keyPressed(id, key, terminal);
        }

        public void keyTyped(int id, int key, int terminal) {
            if (!matches(id, key, terminal) || !down || !session.eligible(key)) {
                stock.keyTyped(id, key, terminal);
                return;
            }
            if (key == KeyEvent.KEY_NAV || key == KeyEvent.KEY_TEL) {
                KeyEvent event = (KeyEvent)releasedComboPress.get();
                if (event != null && event.getKeyCode() == key && event.getTerminalID() == terminal) {
                    if (typed) return;
                    typed = true;
                    if (session.open(index)) return;
                }
                stock.keyTyped(id, key, terminal);
                return;
            }
            if (typed) {
                if (pending == null) stock.keyTyped(id, key, terminal);
                return;
            }
            typed = true;
            try {
                pending = new Pending(session.framework.getMonotonicTime());
                session.framework.getHMIService().getEventDispatcher().postEvent(new RunnableEvent(pending),
                    HOLD_LIMIT_MS);
            } catch (Throwable error) {
                pending = null;
                stock.keyTyped(id, key, terminal);
            }
        }

        public void keyReleased(int id, int key, int terminal) {
            try {
                if (matches(id, key, terminal)) {
                    down = false;
                    if (pending != null) {
                        long elapsed = session.framework.getMonotonicTime() - pending.since;
                        if (elapsed >= 0 && elapsed < HOLD_LIMIT_MS && session.eligible(key)
                            && session.open(index)) pending = null;
                        else flush();
                    }
                }
            } finally {
                stock.keyReleased(id, key, terminal);
            }
        }

        public void keyLongTyped(int id, int key, int terminal) {
            if (matches(id, key, terminal)) flush();
            stock.keyLongTyped(id, key, terminal);
        }

        void flush() {
            if (pending == null) return;
            pending = null;
            stock.keyTyped(MODELS[index], KEYS[index], MAIN);
        }

        private final class Pending implements Runnable {
            final long since;
            Pending(long since) { this.since = since; }
            public void run() { if (pending == this) flush(); }
        }
    }
}
