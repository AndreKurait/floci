package io.floci.aws.core.common;

/** IAM ARN resource kinds shared by management APIs and service consumers. */
public enum IamResourceType implements ArnResourcePrefix {
    ACCESS_REPORT("access-report"),
    ROLE("role"),
    SERVICE_LINKED_ROLE("role/aws-service-role"),
    USER("user"),
    GROUP("group"),
    POLICY("policy"),
    SERVICE_LINKED_POLICY("policy/aws-service-role"),
    INSTANCE_PROFILE("instance-profile"),
    SERVER_CERTIFICATE("server-certificate"),
    MFA("mfa"),
    OIDC_PROVIDER("oidc-provider"),
    SAML_PROVIDER("saml-provider"),
    CONTEXT_PROVIDER("contextProvider"),
    DELEGATION_REQUEST("delegation-request"),
    WORKLOAD_IDENTITY_TEMPLATE("workload-identity-template"),
    WORKLOAD_IDENTITY_PROVIDER("workload-identity-provider"),
    ROOT("root", "");

    private final String typeName;
    private final String separator;

    IamResourceType(String typeName) {
        this(typeName, "/");
    }

    IamResourceType(String typeName, String separator) {
        this.typeName = typeName;
        this.separator = separator;
    }

    @Override
    public String prefix() {
        return typeName + separator;
    }

    /** A path is already normalized by IAM's request handling and includes its leading slash. */
    public String resource(String path, String name) {
        return typeName + path + name;
    }
}
