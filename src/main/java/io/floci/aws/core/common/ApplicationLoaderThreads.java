package io.floci.aws.core.common;

import java.util.concurrent.Executor;

/**
 * Threads that run with the class loader of the application that made them, instead of the one they would inherit.
 * A thread inherits the class loader of the thread that starts it, and some starters are not the application's: the
 * JDK's shared delay thread keeps the loader of the first application that used it, which is a stale one once Quarkus
 * has restarted the application in the same JVM, and the common pool's workers have the system loader. A Docker
 * stream's thread inherits the loader of whichever thread opened the stream, so it carries the same loader on.
 */
public final class ApplicationLoaderThreads {

    private ApplicationLoaderThreads() {
    }

    /** Starts each task on a new virtual thread named {@code name}, with {@code owner}'s class loader as its context. */
    public static Executor virtual(Class<?> owner, String name) {
        ClassLoader application = owner.getClassLoader();
        return task -> Thread.ofVirtual().name(name).start(withLoader(application, task));
    }

    /** Starts each task on a new unnamed virtual thread, with {@code owner}'s class loader as its context. */
    public static Executor virtual(Class<?> owner) {
        ClassLoader application = owner.getClassLoader();
        return task -> Thread.ofVirtual().start(withLoader(application, task));
    }

    /**
     * Runs {@code task} on the calling thread with {@code owner}'s class loader as its context, for a thread the
     * caller does not own, then gives the thread its own loader back.
     */
    public static void runWith(Class<?> owner, Runnable task) {
        Thread thread = Thread.currentThread();
        ClassLoader previous = thread.getContextClassLoader();
        thread.setContextClassLoader(owner.getClassLoader());
        try {
            task.run();
        } finally {
            thread.setContextClassLoader(previous);
        }
    }

    private static Runnable withLoader(ClassLoader application, Runnable task) {
        return () -> {
            Thread.currentThread().setContextClassLoader(application);
            task.run();
        };
    }
}
