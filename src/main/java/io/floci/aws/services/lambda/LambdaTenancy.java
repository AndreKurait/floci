package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.lambda.model.LambdaFunction;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Tenant isolation: a function created with {@code TenancyConfig} names a tenant with every invocation, and "execution
 * environments are never reused across different tenants"
 * (https://docs.aws.amazon.com/lambda/latest/dg/tenant-isolation.html).
 */
public final class LambdaTenancy {

    /** The header of an Invoke request that names its tenant. */
    public static final String TENANT_HEADER = "X-Amz-Tenant-Id";
    /** The only {@code TenantIsolationMode}. */
    public static final String PER_TENANT = "PER_TENANT";

    private static final Pattern TENANT_ID = Pattern.compile("[a-zA-Z0-9\\._:\\/=+\\-@ ]+");

    private LambdaTenancy() {
    }

    /** The violations of Invoke's TenantId, listed as those of its Qualifier are; none for a request without one. */
    static List<String> violations(String tenantId) {
        List<String> violations = new ArrayList<>();
        if (tenantId == null) {
            return violations;
        }
        if (!TENANT_ID.matcher(tenantId).matches()) {
            violations.add(SmithyValidationErrors.pattern("tenantId", tenantId, TENANT_ID.pattern()));
        }
        String length = SmithyValidationErrors.lengthOutOfRange("tenantId", tenantId, 1, 256);
        if (length != null) {
            violations.add(length);
        }
        return violations;
    }

    /**
     * Refuses an invocation of {@code fn} that names no tenant though the function isolates them, or one though it
     * doesn't.
     */
    static void requireTenant(LambdaFunction fn, String tenantId) {
        List<String> violations = violations(tenantId);
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
        if (fn.getTenantIsolationMode() != null && tenantId == null) {
            throw new AwsException("InvalidParameterValueException", "The invoked function is enabled with tenancy "
                    + "configuration. Add a valid tenant ID in your request and try again.", 400);
        }
        if (fn.getTenantIsolationMode() == null && tenantId != null) {
            throw new AwsException("InvalidParameterValueException", "The invoked function is not enabled with "
                    + "tenancy configuration. Remove the tenant ID from your request and try again.", 400);
        }
    }

    /**
     * Refuses {@code feature} for a function that isolates tenants: "Tenant isolation mode is not supported with"
     * functions "that use function URLs, provisioned concurrency, or SnapStart" (the page above).
     */
    static void requireNoTenants(LambdaFunction fn, String feature) {
        if (fn.getTenantIsolationMode() != null) {
            throw new AwsException("InvalidParameterValueException", feature
                    + " is not supported for functions with tenant isolation.", 400);
        }
    }
}
