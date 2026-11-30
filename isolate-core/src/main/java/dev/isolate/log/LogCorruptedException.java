package dev.isolate.log;

import dev.isolate.api.IsolateException;

/**
 * The log contains damage that is not a torn tail: a bad record followed by more data. Isolate refuses
 * to open such a log rather than silently drop acknowledged commits; an operator must decide.
 */
public class LogCorruptedException extends IsolateException {
    private static final long serialVersionUID = 1L;

    private final long offset;

    public LogCorruptedException(String message, long offset) {
        super(message + " at byte offset " + offset);
        this.offset = offset;
    }

    public long offset() {
        return offset;
    }
}
