package org.openstatic;

import java.io.IOException;

/** Keeps Java stack traces out of the output unless {@code --debug} is given. */
final class ErrorReporter {

    private static final String DEBUG_HINT = " (run with --debug for details)";

    private static volatile boolean debug;

    private ErrorReporter() {
    }

    static void setDebug(boolean enabled) {
        debug = enabled;
    }

    /** Replaces the JVM's own trace for exceptions nothing caught with a single line. */
    static void installUncaughtHandler() {
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) ->
                reportFatal("unexpected error in thread \"" + thread.getName() + "\"", throwable));
    }

    static void reportFatal(String context, Throwable throwable) {
        System.err.println(context + ": " + throwable + (debug ? "" : DEBUG_HINT));
        printStackTrace(throwable);
    }

    static void printStackTrace(Throwable throwable) {
        if (debug) {
            throwable.printStackTrace(System.err);
        }
    }

    /**
     * One-line description that still makes sense without a trace: the exception type is included unless
     * it is a plain {@link IOException}, since messages such as a bare host name or URL rely on it.
     */
    static String describe(Throwable throwable) {
        String message = throwable.getMessage();
        String type = throwable.getClass().getSimpleName();
        if (message == null || message.isBlank()) {
            return type;
        }
        return (throwable.getClass() == IOException.class) ? message : type + ": " + message;
    }
}
