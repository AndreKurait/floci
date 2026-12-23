package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.lambda.LambdaEnvironmentKeyAuthorizer.EnvironmentKeyAccess;
import jakarta.ws.rs.core.HttpHeaders;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class LambdaAliasRoutingShapeMergeTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void malformedWeightsRetainTheErrorContractAndCannotMutateAnAlias(boolean updating) {
        LambdaService service = mock(LambdaService.class);
        RegionResolver regions = mock(RegionResolver.class);
        HttpHeaders headers = mock(HttpHeaders.class);
        when(regions.resolveRegion(headers)).thenReturn("us-east-1");
        LambdaController controller = new LambdaController(service, regions, JacksonConfig.jsonMapper(), null,
                mock(IamEnforcementFilter.class), uncheckedKeys());
        String body = """
                {"Name":"live","FunctionVersion":"1","RoutingConfig":{"AdditionalVersionWeights":"invalid"}}
                """;

        AwsException error = assertThrows(AwsException.class, () -> {
            if (updating) {
                controller.updateAlias(headers, "function", "live", body);
            } else {
                controller.createAlias(headers, "function", body);
            }
        });

        assertEquals("InvalidParameterValueException", error.getErrorCode());
        assertEquals("AdditionalVersionWeights must be an object.", error.getMessage());
        assertEquals(400, error.getHttpStatus());
        verifyNoInteractions(service);
    }

    private static LambdaEnvironmentKeyAuthorizer uncheckedKeys() {
        LambdaEnvironmentKeyAuthorizer keys = mock(LambdaEnvironmentKeyAuthorizer.class);
        when(keys.access(any())).thenReturn(EnvironmentKeyAccess.UNCHECKED);
        return keys;
    }
}
