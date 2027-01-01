package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.stream.LongStream;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

/**
 * The datapoints of a metric and unit in one UTC day as one packed record. Each sample keeps its second and its
 * statistics, in the order in which a read finds them, so {@link #opened} gives back the same samples.
 *
 * <p>The record is a {@link MetricDatum} with the day's first second as its timestamp and {@code sampleOffsets} alone:
 * {@link #FORMAT}, a bit for each hour that holds a sample, the number of samples and that of packed bytes, and those
 * bytes, four to an int. They are the deflated columns of the samples: seconds and whole counts as differences and
 * varints, the other numbers each as its difference to the one before, its high bytes first, since most metrics change
 * little.</p>
 */
final class MetricDay {

    static final int SECONDS = 86_400;
    /** A day is opened as a whole. This is more than a datum of 150 values in each minute makes, and some 25 MB. */
    static final int MAX_SAMPLES = 250_000;

    private static final int FORMAT = 1;
    private static final int HEADER_INTS = 4;
    private static final int ALL_HOURS = (1 << 24) - 1;
    private static final int RAW_WEIGHTS = 1;
    private static final int STATISTIC_SETS = 2;

    private MetricDay() {
    }

    static long startOf(long epochSecond) {
        return Math.floorDiv(epochSecond, SECONDS) * SECONDS;
    }

    static boolean isPacked(MetricDatum stored) {
        return !stored.hasPackedSamples() && stored.hasSampleOffsets();
    }

    /** Packs the samples of {@code datums}, all of one metric and unit and of the day that begins at {@code start}. */
    static MetricDatum of(long start, Collection<MetricDatum> datums) {
        MetricDatum day = MetricValues.joined(datums.stream().map(MetricDay::opened).toList());
        int toFirst = Math.toIntExact(day.getTimestamp() - start);
        int[] offsets = day.getSampleOffsets();
        // By second, and as they came within a second: the index makes the lower half.
        int[] order = LongStream.range(0, offsets.length)
                .map(index -> (long) offsets[(int) index] << Integer.SIZE | index)
                .sorted().mapToInt(sorted -> (int) sorted).toArray();
        int[] seconds = Arrays.stream(order).map(index -> offsets[index] + toFirst).toArray();
        if (seconds[0] < 0 || seconds[seconds.length - 1] >= SECONDS) {
            throw new IllegalStateException("The datapoints are not all of the day that begins at " + start);
        }
        byte[] packed = deflated(seconds, ordered(day.getSampleValues(), order), ordered(day.getSampleWeights(), order),
                ordered(day.getSampleSums(), order), ordered(day.getSampleMaxima(), order));
        ByteBuffer data = ByteBuffer.allocate(
                Math.multiplyExact(HEADER_INTS + Math.ceilDiv(packed.length, Integer.BYTES), Integer.BYTES));
        data.putInt(FORMAT).putInt(hoursOf(seconds)).putInt(seconds.length).putInt(packed.length);
        data.put(packed).rewind();
        int[] ints = new int[data.capacity() / Integer.BYTES];
        data.asIntBuffer().get(ints);
        day.setTimestamp(start);
        day.setSampleOffsets(ints);
        day.setSampleValues(null);
        day.setSampleWeights(null);
        day.setSampleSums(null);
        day.setSampleMaxima(null);
        return day;
    }

    private static int hoursOf(int[] seconds) {
        int hours = 0;
        for (int second : seconds) {
            hours |= 1 << second / MetricKeyIndex.HOUR_SECONDS;
        }
        return hours;
    }

    private static double[] ordered(double[] column, int[] order) {
        return column == null ? null : Arrays.stream(order).mapToDouble(index -> column[index]).toArray();
    }

    /** A bit for each hour of the day that holds a sample; none for a record that this version cannot read. */
    static int hours(MetricDatum stored) {
        int[] header = stored.firstSampleOffsets(HEADER_INTS);
        return isPacked(stored) && isKnown(header) ? header[1] & ALL_HOURS : 0;
    }

    private static boolean isKnown(int[] ints) {
        return ints.length >= HEADER_INTS && ints[0] == FORMAT;
    }

    /**
     * How many samples {@code stored} holds, packed or not, without opening it.
     *
     * @throws IllegalStateException when it is a day of a later version
     */
    static int samples(MetricDatum stored) {
        if (!isPacked(stored)) {
            return Math.max(1, stored.sampleValueCount());
        }
        int[] header = stored.firstSampleOffsets(HEADER_INTS);
        if (!isKnown(header)) {
            throw new IllegalStateException("Not a packed day that this version knows");
        }
        return header[2];
    }

    /** Whether the day can hold a sample from the second {@code from} until before {@code to}. */
    static boolean reaches(MetricDatum stored, long from, long to) {
        int hours = hours(stored);
        if (hours == 0) {
            return true;
        }
        long first = Math.max(0, from - stored.getTimestamp()) / MetricKeyIndex.HOUR_SECONDS;
        long last = Math.min(SECONDS, to - stored.getTimestamp()) - 1;
        for (long hour = first; hour * MetricKeyIndex.HOUR_SECONDS <= last; hour++) {
            if ((hours >> hour & 1) == 1) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@code stored} with its samples apart, as {@link MetricValues#expand} reads them, or itself if it is not packed.
     *
     * @throws IllegalStateException when the day is damaged or of a later version
     */
    static MetricDatum opened(MetricDatum stored) {
        if (!isPacked(stored)) {
            return stored;
        }
        int[] ints = stored.getSampleOffsets();
        if (!isKnown(ints) || ints[3] < 1 || ints[3] > (ints.length - HEADER_INTS) * Integer.BYTES) {
            throw new IllegalStateException("Not a packed day that this version knows");
        }
        ByteBuffer data = ByteBuffer.allocate(ints.length * Integer.BYTES);
        data.asIntBuffer().put(ints);
        try (InflaterInputStream inflated = new InflaterInputStream(
                new ByteArrayInputStream(data.array(), HEADER_INTS * Integer.BYTES, ints[3]))) {
            return opened(stored, ints[2], ByteBuffer.wrap(inflated.readAllBytes()));
        } catch (IOException | RuntimeException e) {
            throw new IllegalStateException("The packed day is damaged", e);
        }
    }

    private static MetricDatum opened(MetricDatum stored, int samples, ByteBuffer columns) {
        int form = columns.get();
        if (samples < 1 || samples > columns.remaining()) {
            throw new IllegalStateException(samples + " samples in " + columns.remaining() + " bytes");
        }
        int[] seconds = new int[samples];
        int second = 0;
        for (int i = 0; i < samples; i++) {
            second += Math.toIntExact(varint(columns));
            seconds[i] = second;
        }
        double[] weights = new double[samples];
        if ((form & RAW_WEIGHTS) != 0) {
            weights = numbers(columns, samples);
        } else {
            for (int i = 0; i < samples; i++) {
                weights[i] = varint(columns);
            }
        }
        MetricDatum day = MetricDatum.of(stored.getMetricName(), stored.getUnit(), 0,
                List.copyOf(stored.getDimensions()), stored.getTimestamp());
        day.setNamespace(stored.getNamespace());
        day.setSampleOffsets(seconds);
        day.setSampleWeights(weights);
        day.setSampleValues(numbers(columns, samples));
        if ((form & STATISTIC_SETS) != 0) {
            day.setSampleSums(numbers(columns, samples));
            day.setSampleMaxima(numbers(columns, samples));
        }
        if (columns.hasRemaining()) {
            throw new IllegalStateException(columns.remaining() + " bytes more than the samples take");
        }
        return day;
    }

    private static byte[] deflated(int[] seconds, double[] values, double[] weights, double[] sums, double[] maxima) {
        boolean rawWeights = !Arrays.stream(weights).allMatch(MetricDay::isWhole);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DeflaterOutputStream columns = new DeflaterOutputStream(bytes)) {
            columns.write((rawWeights ? RAW_WEIGHTS : 0) | (sums != null ? STATISTIC_SETS : 0));
            int before = 0;
            for (int second : seconds) {
                varint(columns, second - before);
                before = second;
            }
            if (rawWeights) {
                numbers(columns, weights);
            } else {
                for (double weight : weights) {
                    varint(columns, (long) weight);
                }
            }
            numbers(columns, values);
            if (sums != null) {
                numbers(columns, sums);
                numbers(columns, maxima);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return bytes.toByteArray();
    }

    /** Whether a varint gives back every bit of it. */
    private static boolean isWhole(double number) {
        return number >= 0 && Double.doubleToRawLongBits((long) number) == Double.doubleToRawLongBits(number);
    }

    private static void varint(DeflaterOutputStream to, long number) throws IOException {
        long left = number;
        while (left > 0x7F) {
            to.write((int) (left & 0x7F | 0x80));
            left >>>= 7;
        }
        to.write((int) left);
    }

    private static long varint(ByteBuffer from) {
        long number = 0;
        for (int shift = 0; shift < Long.SIZE; shift += 7) {
            byte next = from.get();
            number |= (long) (next & 0x7F) << shift;
            if (next >= 0) {
                return number;
            }
        }
        throw new IllegalStateException("A number has more than 64 bits");
    }

    private static void numbers(DeflaterOutputStream to, double[] numbers) throws IOException {
        byte[] bytes = new byte[numbers.length * Double.BYTES];
        long before = 0;
        for (int i = 0; i < numbers.length; i++) {
            long bits = Double.doubleToRawLongBits(numbers[i]);
            long changed = bits ^ before;
            before = bits;
            for (int at = 0; at < Double.BYTES; at++) {
                bytes[at * numbers.length + i] = (byte) (changed >>> (Double.BYTES - 1 - at) * Byte.SIZE);
            }
        }
        to.write(bytes);
    }

    private static double[] numbers(ByteBuffer from, int count) {
        byte[] bytes = new byte[count * Double.BYTES];
        from.get(bytes);
        double[] numbers = new double[count];
        long bits = 0;
        for (int i = 0; i < count; i++) {
            long changed = 0;
            for (int at = 0; at < Double.BYTES; at++) {
                changed = changed << Byte.SIZE | bytes[at * count + i] & 0xFF;
            }
            bits ^= changed;
            numbers[i] = Double.longBitsToDouble(bits);
        }
        return numbers;
    }
}
