package io.floci.aws.core.common;

import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Beans are looked up at the first walk, in their order, and never again. */
@SuppressWarnings("unchecked")
class BeansOnceTest {

    @Test
    void theBeansAreLookedUpAtTheFirstWalkAndKept() {
        Instance<String> beans = mock(Instance.class);
        when(beans.iterator()).thenAnswer(invocation -> List.of("first", "second").iterator());

        Instance<String> once = BeansOnce.of(beans);
        verify(beans, never()).iterator();

        for (int walk = 0; walk < 3; walk++) {
            List<String> walked = new ArrayList<>();
            for (String bean : once) {
                walked.add(bean);
            }
            assertEquals(List.of("first", "second"), walked);
            assertEquals(List.of("first", "second"), once.stream().toList());
        }
        verify(beans, times(1)).iterator();
    }

    @Test
    void whetherThereIsAnyIsAskedOfTheBeansThemselves() {
        Instance<String> beans = mock(Instance.class);
        when(beans.isUnsatisfied()).thenReturn(true);

        assertEquals(true, BeansOnce.of(beans).isUnsatisfied());
        verify(beans, never()).iterator();
    }

    @Test
    void nothingIsWrappedTwiceAndNoBeansStayNone() {
        Instance<String> once = BeansOnce.of(mock(Instance.class));

        assertSame(once, BeansOnce.of(once));
        assertNull(BeansOnce.of(null));
    }
}
