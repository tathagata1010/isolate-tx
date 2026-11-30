package dev.isolate.api;

/** Base type for every Isolate failure. Unchecked so agent code stays readable. */
public class IsolateException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public IsolateException(String message) {
        super(message);
    }

    public IsolateException(String message, Throwable cause) {
        super(message, cause);
    }
}
