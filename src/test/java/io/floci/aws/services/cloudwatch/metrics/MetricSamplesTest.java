package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MetricSamplesTest {

    @Test
    void aDatumHasEachValueAndHowOftenItCame() {
        MetricDatum datum = datum(samples(30, 10, 30));

        assertArrayEquals(new double[] {10, 30}, datum.getSampleValues());
        assertArrayEquals(new double[] {1, 2}, datum.getSampleWeights());
        assertEquals(List.of(3.0, 70.0, 10.0, 30.0), List.of(datum.getSampleCount(), datum.getSum(),
                datum.getMinimum(), datum.getMaximum()));
    }

    /** As most metrics that count something: each sample is a one. */
    @Test
    void oneValueNeedsNoArrays() {
        MetricDatum datum = datum(samples(1, 1, 1));

        assertFalse(datum.hasPackedSamples());
        assertEquals(List.of(3.0, 3.0, 1.0, 1.0), List.of(datum.getSampleCount(), datum.getSum(),
                datum.getMinimum(), datum.getMaximum()));
    }

    @Test
    void aHundredAndFiftyValuesAreKeptAsTheyAre() {
        double[] values = IntStream.rangeClosed(1001, 1150).asDoubleStream().toArray();

        assertArrayEquals(values, datum(samples(values)).getSampleValues());
    }

    @Test
    void ofMoreValuesTheCloseOnesAreOneAndTheSumStays() {
        MetricDatum datum = datum(samples(IntStream.rangeClosed(1, 10_000).asDoubleStream().toArray()));

        assertTrue(datum.getSampleValues().length <= 4 * 90, "ninety for each power of ten");
        assertEquals(10_000, datum.getSampleCount());
        assertEquals(50_005_000, datum.getSum(), 0.001);
        assertEquals(9000, MetricPercentiles.calculate(MetricValues.expand(datum).toList(), List.of("p90")).get("p90"),
                450, "p90");
    }

    /** A thousand and one values close to each other are held as one, so the two after them are still told apart. */
    @Test
    void theValuesHeldHaveAnEnd() {
        MetricSamples samples = samples(IntStream.rangeClosed(1, 1001).mapToDouble(i -> 1000 + i / 1000.0).toArray());
        samples.add(1010);
        samples.add(1020);

        MetricDatum datum = datum(samples);

        assertArrayEquals(new double[] {1000.501, 1010, 1020}, datum.getSampleValues(), 1e-6);
        assertArrayEquals(new double[] {1001, 1, 1}, datum.getSampleWeights());
    }

    private static MetricSamples samples(double... values) {
        MetricSamples samples = new MetricSamples();
        for (double value : values) {
            samples.add(value);
        }
        return samples;
    }

    private static MetricDatum datum(MetricSamples samples) {
        return samples.datum("Latency", "Milliseconds", List.of(), 60);
    }
}
