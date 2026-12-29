package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudwatch.metrics.InsightRuleReportService.Report;
import io.floci.aws.services.cloudwatch.metrics.InsightRuleReportService.ReportRequest;
import io.floci.aws.services.cloudwatch.metrics.model.InsightRule;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.core.storage.StorageBackend;

import java.math.BigInteger;
import java.time.Instant;
import java.util.List;
import java.util.function.LongSupplier;

/** Rules on a store of the test's, and their reports. */
final class InsightRuleReports {

    private InsightRuleReports() {
    }

    static InsightRuleService service(StorageBackend<String, InsightRule> store, String account, LongSupplier clock,
                                      List<String> storedSchemas, int maxRules) {
        return new InsightRuleService(new InMemoryStorageFactory(account).withStore("cwinsightrules.json", store),
                new RegionResolver("us-east-1", account), clock, storedSchemas, maxRules);
    }

    static InsightRuleService service(StorageBackend<String, InsightRule> store, String account, Instant now) {
        return service(store, account, now::toEpochMilli, List.of(), 100);
    }

    static Report report(InsightRuleService rules, String name, Instant start, Instant end, int period, int maximum,
                         String orderBy, List<String> metrics, String region) {
        return new InsightRuleReportService(List.of(new LogInsightRules(rules, null))).report(new ReportRequest(name,
                start, end, BigInteger.valueOf(period), BigInteger.valueOf(maximum), metrics, orderBy), region);
    }
}
