package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.lambda.LambdaService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;

import java.util.Map;
import java.util.function.Supplier;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class CfnLambdaFunctionsTest {

    private static final String REGION = "us-east-1";
    private static final String OWN = "arn:aws:lambda:us-east-1:111111111111:function:shared";
    private static final String THEIRS = "arn:aws:lambda:us-east-1:222222222222:function:shared";

    private final LambdaService lambda = mock(LambdaService.class);
    private final CfnResourceAccess access = mock(CfnResourceAccess.class);
    private final CfnLambdaFunctions functions =
            new CfnLambdaFunctions(lambda, access, new RegionResolver(REGION, "111111111111"));

    @ParameterizedTest
    @ValueSource(strings = {"shared", OWN, "111111111111:function:shared"})
    void anOwnFunctionIsCalledAsItIs(String function) {
        assertFalse(functions.isAnotherAccounts(function));
        assertEquals("answer", functions.call("GetAlias", REGION, function, Map.of("Name", "live"), () -> "answer"));

        verifyNoInteractions(access, lambda);
    }

    @ParameterizedTest
    @ValueSource(strings = {THEIRS, "222222222222:function:shared"})
    void anotherAccountsIsAskedForAndThenCalledInThatAccount(String function) {
        when(lambda.inNamedAccount(eq(REGION), eq(function), any()))
                .thenAnswer(call -> call.<Supplier<String>>getArgument(2).get());

        assertTrue(functions.isAnotherAccounts(function));
        assertEquals("answer", functions.call("GetAlias", REGION, function, Map.of("Name", "live"), () -> "answer"));

        InOrder order = inOrder(access, lambda);
        order.verify(access).require("lambda:GetAlias",
                json("{\"Name\":\"live\",\"FunctionName\":\"" + function + "\"}"), REGION);
        order.verify(lambda).inNamedAccount(eq(REGION), eq(function), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"shared", OWN, THEIRS})
    void aRequestOnAnyFunctionIsAskedForWhoseverFunctionItIs(String function) {
        functions.requireOnAnyFunction("AddPermission", REGION, function, Map.of("StatementId", "Sid"));

        verify(access).require("lambda:AddPermission",
                json("{\"StatementId\":\"Sid\",\"FunctionName\":\"" + function + "\"}"), REGION);
        verifyNoInteractions(lambda);
    }

    @Test
    void aRefusedCallIsNotMade() {
        AwsException refused = new AwsException("AccessDenied", "no", 403);
        doThrow(refused).when(access).require(any(), any(), any());

        assertSame(refused, assertThrows(AwsException.class,
                () -> functions.run("DeleteAlias", REGION, THEIRS, Map.of("Name", "live"), () -> fail("called"))));
        verifyNoInteractions(lambda);
    }

    @ParameterizedTest
    @CsvSource({
            "shared, " + OWN + ", true",
            OWN + ", 111111111111:function:shared, true",
            THEIRS + ", 222222222222:function:shared, true",
            "shared, " + THEIRS + ", false",
            OWN + ", " + THEIRS + ", false",
            "shared, other, false",
            OWN + ", arn:aws:lambda:us-west-2:111111111111:function:shared, false"})
    void aFunctionIsTheSameInItsAccountAndRegionOnly(String one, String other, boolean same) {
        assertEquals(same, functions.areTheSame(one, other));
        assertEquals(same, functions.areTheSame(other, one));
    }

    /** An alias ARN can be longer than the 140 characters a {@code FunctionName} can have. */
    @Test
    void theFunctionOfAnAliasIsNamedInItsAccount() {
        String alias = ":" + "a".repeat(128);

        assertEquals("shared", functions.functionOf(OWN + alias));
        assertEquals(THEIRS, functions.functionOf(THEIRS + alias));
    }
}
