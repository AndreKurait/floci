package io.floci.aws.services.redshiftdata;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.jdbc.JdbcConnections;
import io.floci.aws.testing.StubbedMocks;
import org.h2.Driver;
import software.amazon.awssdk.services.redshiftdata.RedshiftDataClient;
import software.amazon.awssdk.services.redshiftdata.model.DescribeStatementResponse;
import software.amazon.awssdk.services.redshiftdata.model.StatusString;
import tools.jackson.databind.JsonNode;

import java.util.UUID;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

final class RedshiftDataIntegrationFixture {
    private RedshiftDataIntegrationFixture() {
    }

    /** Puts a mock in the place of the connection factory whose connections all open one new H2 database. */
    static RedshiftDataConnectionFactory installFactory() throws Exception {
        Driver.load();
        String url = "jdbc:h2:mem:" + UUID.randomUUID();
        return StubbedMocks.installThrowing(RedshiftDataConnectionFactory.class,
                mock -> when(mock.open(any())).thenAnswer(invocation -> JdbcConnections.open(url)));
    }

    /** Puts a mock in the place of the resolver that takes every cluster and workgroup for one there is. */
    static RedshiftDataResourceResolver installResolver(RegionResolver regions) {
        return installResolver((request, region) -> {
            boolean serverless = request.has("WorkgroupName");
            return AwsArnUtils.Arn.of(serverless ? "redshift-serverless" : "redshift", region, regions.getAccountId(),
                    serverless ? "workgroup/12345678-1234-1234-1234-123456789012" : "cluster:warehouse").toString();
        });
    }

    /** Puts a mock in the place of the resolver whose target is the ARN {@code targetArn} gives a request and Region. */
    static RedshiftDataResourceResolver installResolver(BiFunction<JsonNode, String, String> targetArn) {
        return StubbedMocks.install(RedshiftDataResourceResolver.class,
                mock -> when(mock.resolve(any(), any(), any(), any())).thenAnswer(invocation -> {
                    String arn = targetArn.apply(invocation.getArgument(0), invocation.getArgument(1));
                    return new RedshiftDataResourceResolver.DatabaseTarget(arn, "localhost", 5439, "dev", "admin",
                            "password");
                }));
    }

    static DescribeStatementResponse finished(RedshiftDataClient data, String id) {
        DescribeStatementResponse statement = data.describeStatement(request -> request.id(id));
        assertEquals(StatusString.FINISHED, statement.status(), statement.error());
        return statement;
    }
}
