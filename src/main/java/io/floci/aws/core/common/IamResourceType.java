package io.floci.aws.core.common;

/** IAM ARN resource kinds shared by management APIs and service consumers. */
public enum IamResourceType implements ArnResourcePrefix {
    ACCESS_REPORT("access-report"),
    ROLE("role"),
    SERVICE_LINKED_ROLE("role/aws-service-role"),
    USER("user"),
    GROUP("group"),
    POLICY("policy"),
    INSTANCE_PROFILE("instance-profile"),
    SERVER_CERTIFICATE("server-certificate"),
    MFA("mfa"),
    OIDC_PROVIDER("oidc-provider"),
    SAML_PROVIDER("saml-provider"),
    DELEGATION_REQUEST("delegation-request");

    private final String typeName;

    IamResourceType(String typeName) {
        this.typeName = typeName;
    }

    @Override
    public String prefix() {
        return typeName + "/";
    }

    /** A path is already normalized by IAM's request handling and includes its leading slash. */
    public String resource(String path, String name) {
        return typeName + path + name;
    }
}
