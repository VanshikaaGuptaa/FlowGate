package rateLimiter.retry;

/** Where circuit state lives. Redis in production, a map in unit tests. */
public interface CircuitStore {

    CircuitState load(String limitId);

    void save(String limitId, CircuitState state);

    void delete(String limitId);
}
