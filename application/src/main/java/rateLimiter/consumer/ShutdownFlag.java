package rateLimiter.consumer;

import java.util.concurrent.atomic.AtomicBoolean;

import org.springframework.stereotype.Component;

/** Set when the gateway is shutting down so that blocked workers give up without acking. */
@Component
public class ShutdownFlag {

    private final AtomicBoolean stopping = new AtomicBoolean(false);

    public boolean isStopping() {
        return stopping.get();
    }

    public void stop() {
        stopping.set(true);
    }

    public void reset() {
        stopping.set(false);
    }
}
