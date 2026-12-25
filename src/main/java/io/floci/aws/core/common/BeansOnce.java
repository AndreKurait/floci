package io.floci.aws.core.common;

import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.util.TypeLiteral;

import java.lang.annotation.Annotation;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.stream.Stream;

/**
 * An {@link Instance} whose beans are looked up at the first walk through them and kept. ArC looks up every bean of an
 * {@code Instance} anew at each walk, which costs more than the question a request asks each of them when nearly every
 * service has such a bean.
 *
 * <p>For beans of a normal scope only, such as {@code @ApplicationScoped}: what is kept is then each bean's client
 * proxy, the same while Floci runs, and the bean itself is still made at its first call. Nothing is looked up before
 * the first walk, so services that need each other can still be made in any order.
 */
public final class BeansOnce<T> implements Instance<T> {

    private final Instance<T> beans;
    private volatile List<T> found;

    private BeansOnce(Instance<T> beans) {
        this.beans = beans;
    }

    /** {@code beans}, each looked up once; null for null. */
    public static <T> Instance<T> of(Instance<T> beans) {
        return beans == null || beans instanceof BeansOnce<T> ? beans : new BeansOnce<>(beans);
    }

    @Override
    public Iterator<T> iterator() {
        return found().iterator();
    }

    @Override
    public Stream<T> stream() {
        return found().stream();
    }

    private List<T> found() {
        List<T> known = found;
        if (known == null) {
            List<T> walked = new ArrayList<>();
            for (T bean : beans) {
                walked.add(bean);
            }
            known = List.copyOf(walked);
            found = known;
        }
        return known;
    }

    @Override
    public Instance<T> select(Annotation... qualifiers) {
        return beans.select(qualifiers);
    }

    @Override
    public <U extends T> Instance<U> select(Class<U> subtype, Annotation... qualifiers) {
        return beans.select(subtype, qualifiers);
    }

    @Override
    public <U extends T> Instance<U> select(TypeLiteral<U> subtype, Annotation... qualifiers) {
        return beans.select(subtype, qualifiers);
    }

    @Override
    public boolean isUnsatisfied() {
        return beans.isUnsatisfied();
    }

    @Override
    public boolean isAmbiguous() {
        return beans.isAmbiguous();
    }

    @Override
    public void destroy(T instance) {
        beans.destroy(instance);
    }

    @Override
    public Handle<T> getHandle() {
        return beans.getHandle();
    }

    @Override
    public Iterable<? extends Handle<T>> handles() {
        return beans.handles();
    }

    @Override
    public T get() {
        return beans.get();
    }
}
