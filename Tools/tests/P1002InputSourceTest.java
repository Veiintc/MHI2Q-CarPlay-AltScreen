import com.veintc.carplay.touchcursor.P1002InputSource;
import de.audi.atip.hmi.event.ATIPEvent;
import de.audi.atip.hmi.event.ATIPEventListener;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

/** Scope isolation checks complement the real OEM queue pipeline replay. */
public final class P1002InputSourceTest {
    private static final class Event extends ATIPEvent {
        /** Create an unqueued OEM event. Parameters: none. Returns: test event. */
        Event() { super((ATIPEventListener)null, 10404); }
    }
    /** Assert an independent scope invariant. Parameters: flag/message. Returns: none. */
    private static void require(boolean flag, String message) {
        if (!flag) throw new IllegalStateException(message);
    }
    /** Tag one test event. Parameters: none. Returns: raw source consumed once. */
    private static int tagged() {
        Event event = new Event(); P1002InputSource.enqueue(event);
        int source = P1002InputSource.take(event);
        require(P1002InputSource.take(event) == -1, "tag must be single-use");
        return source;
    }
    /** Verify nested, disabled, and simultaneous producer contexts.
     * Parameters: args unused. Returns: none; throws on isolation failure. */
    public static void main(String[] args) throws Exception {
        System.setProperty("p1002.touchcursor", "true");
        require(tagged() == -1, "unscoped events are unknown");
        Object outer = P1002InputSource.enter(9);
        try {
            require(tagged() == 9, "outer pad scope");
            Object inner = P1002InputSource.enter(1);
            try { require(tagged() == 1, "nested knob scope"); }
            finally { P1002InputSource.leave(inner); }
            require(tagged() == 9, "restore enclosing pad source");
            System.setProperty("p1002.touchcursor", "false");
            Object disabled = P1002InputSource.enter(1);
            try { require(tagged() == -1, "disabled scope publishes no source"); }
            finally { P1002InputSource.leave(disabled); }
            System.setProperty("p1002.touchcursor", "true");
        } finally { P1002InputSource.leave(outer); }
        require(tagged() == -1, "normal exit clears scope");
        final CountDownLatch entered = new CountDownLatch(2), release = new CountDownLatch(1);
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        Thread[] workers = new Thread[2];
        for (int i = 0; i < workers.length; i++) {
            final int raw = i == 0 ? 9 : 1;
            workers[i] = new Thread(new Runnable() {
                /** Hold overlapping producers to detect shared-state leaks. Parameters: none. Returns: none. */
                public void run() {
                    Object prior = P1002InputSource.enter(raw);
                    entered.countDown();
                    try { release.await(); require(tagged() == raw, "producer threads must not exchange IDs"); }
                    catch (Throwable error) { failure.compareAndSet(null, error); }
                    finally { P1002InputSource.leave(prior); }
                }
            }); workers[i].start();
        }
        require(entered.await(5, java.util.concurrent.TimeUnit.SECONDS), "producer start timeout");
        require(tagged() == -1, "consumer thread does not inherit producer source");
        release.countDown();
        for (Thread worker : workers) { worker.join(5000); require(!worker.isAlive(), "producer stop timeout"); }
        if (failure.get() != null) throw new IllegalStateException(failure.get());
        System.out.println("P1002_INPUT_SOURCE_SCOPE_PASS nested=restored concurrent=isolated tags=single-use");
    }
}
