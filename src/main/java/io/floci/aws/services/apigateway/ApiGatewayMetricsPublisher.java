package io.floci.aws.services.apigateway;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.MinuteMetricsPublisher;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.services.cloudwatch.metrics.model.VendedResource;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Supplies the AWS/ApiGateway metrics of every REST, HTTP and WebSocket API stage that served a request or an event in
 * the minute to the minute publisher, shaped as API Gateway sends them: a sample per request for each metric it has. A
 * REST stage's are under the dimensions {@code ApiName}, {@code ApiName} and {@code Stage}, and, where the method has
 * detailed metrics on, {@code ApiName}, {@code Method}, {@code Resource} and {@code Stage}. An HTTP stage's are under
 * {@code ApiId}, {@code ApiId} and {@code Stage}, and, where the route has detailed metrics on, {@code ApiId},
 * {@code Method}, {@code Resource} and {@code Stage}. A WebSocket stage's, a sample each time one of its events
 * happened, are under {@code ApiId} and {@code ApiId} and {@code Stage}. Nothing is sent for a stage with no request or
 * event in the minute.
 */
@ApplicationScoped
public class ApiGatewayMetricsPublisher {

    static final String NAMESPACE = "AWS/ApiGateway";
    /** A REST stage, as the user guide's "Supported resources and metrics" page for OTel enrichment names it. */
    static final String RESOURCE_TYPE = "AWS::ApiGateway::Stage";
    /** An HTTP stage, which that page names with the bare word "stage". */
    static final String HTTP_RESOURCE_TYPE = "stage";
    private static final String COUNT = "Count";
    private static final String MILLISECONDS = "Milliseconds";
    private static final String BYTES = "Bytes";

    private final MinuteMetricsPublisher<ApiGatewayMetricsActivity.Drained> publisher;

    @Inject
    public ApiGatewayMetricsPublisher(ApiGatewayMetricsActivity activity, CloudWatchMetricsService metricsService,
                                      EmulatorConfig config) {
        boolean enabled = config.services().apigateway().enabled()
                && config.services().apigateway().cloudwatchMetricsEnabled()
                && config.services().cloudwatchmetrics().enabled();
        this.publisher = new MinuteMetricsPublisher<>(metricsService, NAMESPACE, enabled,
                config.services().cloudwatchmetrics().maxStoredDatapoints()) {
            @Override
            protected List<ApiGatewayMetricsActivity.Drained> collectTargets(Instant now) {
                return activity.drain();
            }

            @Override
            protected List<MetricDatum> collectDatums(ApiGatewayMetricsActivity.Drained target,
                                                      long timestampSeconds) {
                return datums(target, timestampSeconds);
            }

            @Override
            protected String accountId(ApiGatewayMetricsActivity.Drained target) {
                return target.stage().accountId();
            }

            @Override
            protected String region(ApiGatewayMetricsActivity.Drained target) {
                return target.stage().region();
            }

            @Override
            protected String targetName(ApiGatewayMetricsActivity.Drained target) {
                return target.stage().apiId() + "/" + target.stage().stageName();
            }

            @Override
            protected VendedResource resource(ApiGatewayMetricsActivity.Drained target) {
                return new VendedResource(target.stage().identifiedById() ? HTTP_RESOURCE_TYPE : RESOURCE_TYPE,
                        stageArn(target.stage()), Map.of());
            }
        };
    }

    void onStart(@Observes StartupEvent ignored) {
        publisher.start();
    }

    void onStop(@Observes @Priority(1000) ShutdownEvent ignored) {
        publisher.stop();
    }

    void publish(Instant now) {
        publisher.publish(now);
    }

    private static String stageArn(ApiGatewayMetricsActivity.Stage stage) {
        ApiGatewayResourceType api = stage.identifiedById() ? ApiGatewayResourceType.API
                : ApiGatewayResourceType.REST_API;
        return AwsArnUtils.Arn.of("apigateway", stage.region(), "",
                api.prefix() + stage.apiId() + ApiGatewayResourceType.STAGE.prefix() + stage.stageName()).toString();
    }

    private static List<MetricDatum> datums(ApiGatewayMetricsActivity.Drained drained, long timestamp) {
        ApiGatewayMetricsActivity.Stage stage = drained.stage();
        Dimension api = stage.identifiedById() ? new Dimension("ApiId", stage.apiId())
                : new Dimension("ApiName", apiName(stage));
        List<MetricDatum> datums = new ArrayList<>();
        for (Map.Entry<ApiGatewayMetricsActivity.Series, Map<String, ApiGatewayMetricsActivity.Samples>> series
                : drained.series().entrySet()) {
            List<Dimension> dimensions = dimensions(series.getKey(), api, stage.stageName());
            for (Map.Entry<String, ApiGatewayMetricsActivity.Samples> metric : series.getValue().entrySet()) {
                ApiGatewayMetricsActivity.Samples samples = metric.getValue();
                MetricDatum datum = MetricDatum.of(metric.getKey(), unit(metric.getKey()), samples.sum(), dimensions,
                        timestamp);
                datum.setSampleCount(samples.count());
                datum.setSum(samples.sum());
                datum.setMinimum(samples.minimum());
                datum.setMaximum(samples.maximum());
                datums.add(datum);
            }
        }
        return datums;
    }

    private static List<Dimension> dimensions(ApiGatewayMetricsActivity.Series series, Dimension api,
                                              String stageName) {
        return switch (series.scope()) {
            case API -> List.of(api);
            case STAGE -> List.of(api, new Dimension("Stage", stageName));
            case METHOD -> List.of(api, new Dimension("Method", series.httpMethod()),
                    new Dimension("Resource", series.resource()), new Dimension("Stage", stageName));
        };
    }

    /** The API's name as the dimension carries it: without the characters outside ASCII, or the id when none remain. */
    static String apiName(ApiGatewayMetricsActivity.Stage stage) {
        String name = stage.apiName();
        if (name != null) {
            StringBuilder ascii = new StringBuilder(name.length());
            name.chars().filter(character -> character < 128).forEach(character -> ascii.append((char) character));
            if (!ascii.toString().isBlank()) {
                return ascii.toString();
            }
        }
        return stage.apiId();
    }

    private static String unit(String metric) {
        return switch (metric) {
            case ApiGatewayMetricsActivity.LATENCY, ApiGatewayMetricsActivity.INTEGRATION_LATENCY -> MILLISECONDS;
            case ApiGatewayMetricsActivity.DATA_PROCESSED -> BYTES;
            default -> COUNT;
        };
    }
}
