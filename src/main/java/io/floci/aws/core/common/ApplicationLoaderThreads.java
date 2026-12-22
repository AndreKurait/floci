package io.floci.aws.core.common;

import java.util.concurrent.Executor;

/**
 * Virtual threads that run with the class loader of the application that made them, instead of the one they would
 * inherit. A thread inherits the class loader of the thread that starts it, and some starters outlive the application
 * they first served: the JDK's shared delay thread keeps the loader of the first application that used it. Once
 * Quarkus has restarted the application in the same JVM, that loader is a stale one.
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

    private static Runnable withLoader(ClassLoader application, Runnable task) {
        return () -> {
            Thread.currentThread().setContextClassLoader(application);
            task.run();
        };
    }
}
