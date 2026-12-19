package io.floci.aws.services.ssm;

import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.iam.IamService;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SsmHandlerCallerMetadataMergeTest {
    private static final String ACCOUNT = "123456789012";
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

    @ParameterizedTest
    @CsvSource({
            "us-east-1, aws",
            "us-gov-west-1, aws-us-gov",
            "cn-north-1, aws-cn"
    })
    void originalConstructorRecordsRootInTheRequestPartition(String region, String partition) {
        SsmService service = service(region);
        SsmJsonHandler handler = new SsmJsonHandler(service, null, null, JSON,
                mock(IamEnforcementFilter.class), null, null, null, null, null);

        handler.handle("PutParameter", parameter(), region, "auth");

        assertEquals("arn:" + partition + ":iam::" + ACCOUNT + ":root",
                service.getParameterHistory("/merge/caller", region).getFirst().getLastModifiedUser());
    }

    @ParameterizedTest
    @CsvSource({
            "us-east-1, arn:aws:iam::123456789012:user/team/writer",
            "us-gov-west-1, arn:aws-us-gov:sts::123456789012:assumed-role/team-role/session",
            "cn-north-1, arn:aws-cn:iam::123456789012:user/team/writer"
    })
    void injectedConstructorRecordsTheResolvedUserOrSession(String region, String callerArn) {
        SsmService service = service(region);
        IamService iam = mock(IamService.class);
        RequestContext request = mock(RequestContext.class);
        when(request.getAccessKeyId()).thenReturn("caller-key");
        when(iam.resolveCallerArn("caller-key")).thenReturn(Optional.of(callerArn));
        SsmJsonHandler handler = new SsmJsonHandler(service, null, null, JSON,
                mock(IamEnforcementFilter.class), null, null, null, null, null, null, null,
                iam, new RegionResolver(region, ACCOUNT), request);

        handler.handle("PutParameter", parameter(), region, "auth");

        assertEquals(callerArn,
                service.getParameterHistory("/merge/caller", region).getFirst().getLastModifiedUser());
    }

    private static ObjectNode parameter() {
        return JSON.createObjectNode().put("Name", "/merge/caller").put("Value", "value").put("Type", "String");
    }

    private static SsmService service(String region) {
        return new SsmService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), 5,
                new RegionResolver(region, ACCOUNT));
    }
}
