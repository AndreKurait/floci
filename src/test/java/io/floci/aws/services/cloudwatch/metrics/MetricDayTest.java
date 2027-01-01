package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A packed day gives back every sample, bit by bit and in the order in which a read had found them. */
class MetricDayTest {

    private static final long START = 1_767_225_600L;
    private static final List<Dimension> DIMENSIONS = List.of(new Dimension("Service", "orders"));

    private enum Samples { EQUAL, CHANGING, WEIGHTED, EXTREME, STATISTIC_SETS, MIXED }

    @ParameterizedTest
    @EnumSource(Samples.class)
    void everySampleComesBackAsItWas(Samples kind) throws Exception {
        Random random = new Random(kind.ordinal());
        List<MetricDatum> datums = new ArrayList<>();
        for (int i = 0; i < 3_000; i++) {
            datums.add(datum(kind, random, START + random.nextInt(MetricDay.SECONDS)));
        }

        MetricDatum day = MetricDay.of(START, datums);

        assertTrue(MetricDay.isPacked(day));
        assertEquals(START, day.getTimestamp());
        assertEquals("Count", day.getUnit());
        assertEquals("Orders", day.getMetricName());
        assertEquals(DIMENSIONS, day.getDimensions());
        assertEquals(samples(datums), samples(List.of(MetricDay.opened(day))));
        assertEquals(datums.stream().mapToInt(MetricDay::samples).sum(), MetricDay.samples(day));
        MetricDatum read = JacksonConfig.jsonMapper().readValue(
                JacksonConfig.jsonMapper().writeValueAsString(day), MetricDatum.class);
        assertEquals(samples(datums), samples(List.of(MetricDay.opened(read))));
    }

    @Test
    void laterSamplesComeAfterThoseOfTheSameSecond() {
        List<MetricDatum> first = List.of(at(50, 1), at(50, 2), at(70, 3));
        List<MetricDatum> later = List.of(at(70, 4), at(50, 5), at(20, 6));
        List<MetricDatum> all = new ArrayList<>(first);
        all.addAll(later);

        List<MetricDatum> again = new ArrayList<>(later);
        again.addFirst(MetricDay.of(START, first));
        MetricDatum day = MetricDay.of(START, again);

        assertEquals(samples(all), samples(List.of(MetricDay.opened(day))));
        assertEquals(List.of(6.0, 1.0, 2.0, 5.0, 3.0, 4.0),
                MetricValues.expand(MetricDay.opened(day)).map(MetricDatum::getValue).toList());
    }

    @Test
    void aDayOfEqualValuesTakesLittle() {
        List<MetricDatum> minutes = new ArrayList<>();
        for (int minute = 0; minute < 1_440; minute++) {
            minutes.add(at(minute * 60, 12.5));
        }

        assertTrue(MetricDay.of(START, minutes).getSampleOffsets().length < 50);
    }

    @Test
    void theHoursSayWhichTimesItCanHold() {
        MetricDatum day = MetricDay.of(START, List.of(at(3_600, 1), at(7_199, 1), at(86_399, 1)));

        assertEquals(1 << 1 | 1 << 23, MetricDay.hours(day));
        assertFalse(MetricDay.reaches(day, START - 10, START + 3_600));
        assertTrue(MetricDay.reaches(day, START - 10, START + 3_601));
        assertTrue(MetricDay.reaches(day, START + 7_199, START + 7_200));
        assertFalse(MetricDay.reaches(day, START + 7_200, START + 82_800));
        assertTrue(MetricDay.reaches(day, START + 7_200, START + 82_801));
        assertTrue(MetricDay.reaches(day, 0, Long.MAX_VALUE));
        assertFalse(MetricDay.reaches(day, START + 86_400, Long.MAX_VALUE));
    }

    @Test
    void whatIsNotPackedIsItselfAndHasNoHours() {
        MetricDatum one = at(5, 1);
        MetricDatum joined = MetricValues.joined(List.of(at(5, 1), at(6, 2)));

        for (MetricDatum datum : List.of(one, joined)) {
            assertFalse(MetricDay.isPacked(datum));
            assertSame(datum, MetricDay.opened(datum));
            assertEquals(0, MetricDay.hours(datum));
            assertEquals(datum == one ? 1 : 2, MetricDay.samples(datum));
            assertTrue(MetricDay.reaches(datum, START, START + 1));
        }
    }

    @ParameterizedTest
    @ValueSource(longs = {START - 1, START + MetricDay.SECONDS})
    void aSampleOfAnotherDayIsNotPacked(long second) {
        MetricDatum other = at(0, 1);
        other.setTimestamp(second);

        assertThrows(IllegalStateException.class, () -> MetricDay.of(START, List.of(at(5, 1), other)));
    }

    private enum Damage {
        LATER_VERSION(ints -> {
            ints[0]++;
            return ints;
        }),
        CHANGED(ints -> {
            ints[ints.length / 2] ^= 1 << 13;
            return ints;
        }),
        CUT_OFF(ints -> Arrays.copyOf(ints, ints.length / 2)),
        SHORTER(ints -> {
            ints[3] -= 9;
            return ints;
        }),
        OTHER_COUNT(ints -> {
            ints[2]++;
            return ints;
        }),
        HEADER_ALONE(ints -> Arrays.copyOf(ints, 4)),
        EMPTY(ints -> new int[0]);

        private final UnaryOperator<int[]> change;

        Damage(UnaryOperator<int[]> change) {
            this.change = change;
        }
    }

    @ParameterizedTest
    @EnumSource(Damage.class)
    void aDamagedDayOrOneOfALaterVersionIsNotOpened(Damage damage) {
        MetricDatum day = damaged(damage);

        assertTrue(MetricDay.isPacked(day));
        assertThrows(IllegalStateException.class, () -> MetricDay.opened(day));
        assertTrue(MetricDay.reaches(day, START, START + 1));
    }

    /** A later version may have something else where this one has the number of samples. */
    @ParameterizedTest
    @EnumSource(value = Damage.class, names = {"LATER_VERSION", "EMPTY"})
    void howManySamplesADayOfALaterVersionHoldsIsNotKnown(Damage damage) {
        MetricDatum day = damaged(damage);

        assertThrows(IllegalStateException.class, () -> MetricDay.samples(day));
        assertEquals(0, MetricDay.hours(day));
    }

    private static MetricDatum damaged(Damage damage) {
        Random random = new Random(7);
        List<MetricDatum> datums = new ArrayList<>();
        for (int i = 0; i < 500; i++) {
            datums.add(datum(Samples.CHANGING, random, START + i));
        }
        MetricDatum day = MetricDay.of(START, datums);
        day.setSampleOffsets(damage.change.apply(day.getSampleOffsets()));
        return day;
    }

    private static MetricDatum at(int second, double value) {
        MetricDatum datum = MetricDatum.of("Orders", "Count", value, DIMENSIONS, START + second);
        datum.setSampleCount(1);
        datum.setSum(value);
        datum.setMinimum(value);
        datum.setMaximum(value);
        return datum;
    }

    private static MetricDatum datum(Samples kind, Random random, long second) {
        int which = kind == Samples.MIXED ? random.nextInt(4) : kind.ordinal();
        MetricDatum datum = switch (Samples.values()[which]) {
            case EQUAL -> at(0, 12.5);
            case CHANGING -> at(0, random.nextGaussian() * 40);
            case WEIGHTED -> MetricValues.normalize(at(0, 0), "", List.of(random.nextDouble(), 3.0, -0.0),
                    List.of(random.nextDouble() * 5, (double) random.nextInt(1 << 30), 0.0), false).getFirst();
            case EXTREME -> at(0, List.of(-0.0, 0.0, Double.MIN_VALUE, Double.MAX_VALUE, -Double.MAX_VALUE, Double.NaN,
                    Double.NEGATIVE_INFINITY, Math.nextUp(1.0)).get(random.nextInt(8)));
            default -> {
                MetricDatum set = at(0, random.nextDouble());
                set.setSampleCount(1 + random.nextInt(300));
                set.setSum(random.nextGaussian() * 1_000);
                set.setMaximum(1 + random.nextDouble());
                yield set;
            }
        };
        datum.setTimestamp(second);
        return datum;
    }

    /** The bits of each sample, by second and otherwise in the order of {@code datums}. */
    private static List<List<Long>> samples(List<MetricDatum> datums) {
        return datums.stream().flatMap(MetricValues::expand).sorted(Comparator.comparingLong(MetricDatum::getTimestamp))
                .map(sample -> List.of(sample.getTimestamp(), Double.doubleToLongBits(sample.getSampleCount()),
                        Double.doubleToLongBits(sample.getSum()), Double.doubleToLongBits(sample.getMinimum()),
                        Double.doubleToLongBits(sample.getMaximum()))).toList();
    }
}
