package rateLimiter.queue;

/** The broker did not confirm a publish (nack, timeout, or the message was unroutable). */
public class PublishFailedException extends RuntimeException {

    public PublishFailedException(String message) {
        super(message);
    }

    public PublishFailedException(String message, Throwable cause) {
        super(message, cause);
    }
}
