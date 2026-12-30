package io.floci.aws.core.common;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the answer each namespace of the refusal table gives a request that creates, tags or untags a reserved key, under
 * {@code aws:} and under {@code AWS:}, and the answers of the services whose own check answers first and of the
 * variant the events entry gives eventsv2. A change to an answer is a change to these rows.
 */
class ReservedTagKeysTableTest {

    private enum Kind {
        CREATE("%s:CreateThing"), TAG("%s:TagResource"), UNTAG("%s:UntagResource");

        private final String operation;

        Kind(String operation) {
            this.operation = operation;
        }
    }

    /** A namespace's answer to a request of one kind; the message keeps {key} and {index} for the key tested. */
    private record Row(String namespace, Kind kind, String code, int status, String message) {

        String operation() {
            return String.format(kind.operation, namespace);
        }
    }

    /** A service whose own check answers first, or a variant, with the operation, service and resource it is asked for. */
    private record Own(String operation, String service, String resourceType, String code, int status, String message) {
    }

    private static Row row(String namespace, Kind kind, String code, int status, String message) {
        return new Row(namespace, kind, code, status, message);
    }

    private static Own own(String operation, String service, String resourceType, String code, int status,
                           String message) {
        return new Own(operation, service, resourceType, code, status, message);
    }

    private static final String EC2_MESSAGE =
            "Value ( {key} ) for parameter key is invalid. Tag keys starting with 'aws:' are reserved for internal use";
    private static final String TAG_SPECIFICATION_MESSAGE =
            "Tag keys starting with 'aws:' are reserved for internal use";
    private static final String SES_SYSTEM_MESSAGE =
            "Caller is an end user and not allowed to mutate system tags";
    private static final String S3_VECTORS_MESSAGE =
            "1 validation error detected: Value '{key}' at '%s' failed to satisfy constraint: "
                    + "Member must not start with aws:";
    private static final String EVENTS_V2_MESSAGE =
            "Not authorized to set or remove tag keys with the reserved 'aws:' prefix";

    /** The message of a namespace that answers a key whose prefix is not in lowercase in words of its own. */
    private static final Map<String, String> OTHER_CASE_MESSAGES = Map.of("sqs",
            "Invalid System Tag: {key} must be prefixed with \"aws:\" in lowercase.");

    /** The namespaces answered by the table, one row per kind. */
    private static final List<Row> ROWS = List.of(
        row("access-analyzer", Kind.CREATE, "ValidationException", 400, "tags contain an invalid key or value."),
        row("access-analyzer", Kind.TAG, "ValidationException", 400, "tags contain an invalid key or value."),
        row("access-analyzer", Kind.UNTAG, "ValidationException", 400, "tags contain an invalid key or value."),
        row("acm", Kind.CREATE, "InvalidTagException", 400, "Invalid Tag Key: \"{key}\". AWS internal tags cannot be changed with this API."),
        row("acm", Kind.TAG, "InvalidTagException", 400, "Invalid Tag Key: \"{key}\". AWS internal tags cannot be changed with this API."),
        row("acm", Kind.UNTAG, "InvalidTagException", 400, "Invalid Tag Key: \"{key}\". AWS internal tags cannot be changed with this API."),
        row("acm-pca", Kind.CREATE, "InvalidTagException", 400, "Tags starting with 'aws' are categorized as AWS internal tags and cannot be used for tagging in ACM Private CA service."),
        row("acm-pca", Kind.TAG, "InvalidTagException", 400, "Tags starting with 'aws' are categorized as AWS internal tags and cannot be used for tagging in ACM Private CA service."),
        row("acm-pca", Kind.UNTAG, "InvalidTagException", 400, "Tags starting with 'aws' are categorized as AWS internal tags and cannot be used for tagging in ACM Private CA service."),
        row("apigateway", Kind.CREATE, "BadRequestException", 400, "Invalid tag key. Tag keys cannot start with 'aws:' (case insensitive)"),
        row("apigateway", Kind.TAG, "BadRequestException", 400, "Invalid tag key. Tag keys cannot start with 'aws:' (case insensitive)"),
        row("apigateway", Kind.UNTAG, "BadRequestException", 400, "Invalid tag key. Tag keys cannot start with 'aws:' (case insensitive)"),
        row("appconfig", Kind.CREATE, "BadRequestException", 400, "Internal error"),
        row("appconfig", Kind.TAG, "BadRequestException", 400, "Internal error"),
        row("appconfig", Kind.UNTAG, "BadRequestException", 400, "Internal error"),
        row("application-autoscaling", Kind.CREATE, "ValidationException", 400, "Caller is an end user and not allowed to mutate system tags"),
        row("application-autoscaling", Kind.TAG, "ValidationException", 400, "Caller is an end user and not allowed to mutate system tags"),
        row("application-autoscaling", Kind.UNTAG, "ValidationException", 400, "Caller is an end user and not allowed to mutate system tags"),
        row("appsync", Kind.CREATE, "BadRequestException", 400, "Invalid tag key. Customers cannot set tag keys starting with aws: (case insensitive)"),
        row("appsync", Kind.TAG, "BadRequestException", 400, "Invalid tag key. Customers cannot set tag keys starting with aws: (case insensitive)"),
        row("appsync", Kind.UNTAG, "BadRequestException", 400, "Invalid tag key. Customers cannot set tag keys starting with aws: (case insensitive)"),
        row("aps", Kind.CREATE, "ValidationException", 400, "Tag keys must not begin with aws:. Offending key: {key}"),
        row("aps", Kind.TAG, "ValidationException", 400, "Tag keys must not begin with aws:. Offending key: {key}"),
        row("aps", Kind.UNTAG, "ValidationException", 400, "Tag keys must not begin with aws:. Offending key: {key}"),
        row("athena", Kind.CREATE, "InvalidRequestException", 400, "System Tags (such as those with the prefix 'aws:') are not allowed to be modified."),
        row("athena", Kind.TAG, "InvalidRequestException", 400, "System Tags (such as those with the prefix 'aws:') are not allowed to be modified."),
        row("athena", Kind.UNTAG, "InvalidRequestException", 400, "System Tags (such as those with the prefix 'aws:') are not allowed to be modified."),
        row("autoscaling", Kind.CREATE, "ValidationError", 400, "Your account is not allowed to create tag {key}"),
        row("autoscaling", Kind.TAG, "ValidationError", 400, "Your account is not allowed to create tag {key}"),
        row("autoscaling", Kind.UNTAG, "ValidationError", 400, "Your account is not allowed to delete tag {key}"),
        row("backup", Kind.CREATE, "InvalidParameterValueException", 400,
                "Invalid tag key, tag keys must not contain reserved prefix \"aws:\""),
        row("backup", Kind.TAG, "InvalidParameterValueException", 400,
                "Invalid tag key, tag keys must not contain reserved prefix \"aws:\""),
        row("backup", Kind.UNTAG, "InvalidParameterValueException", 400,
                "Invalid tag key, tag keys must not contain reserved prefix \"aws:\""),
        row("batch", Kind.CREATE, "ClientException", 400, "tag keys must not start with aws:"),
        row("batch", Kind.TAG, "ClientException", 400, "tag keys must not start with aws:"),
        row("batch", Kind.UNTAG, "ClientException", 400, "tag keys must not start with aws:"),
        row("bcm-pricing-calculator", Kind.CREATE, "ValidationException", 400, "System tags cannot be added/updated by requester"),
        row("bcm-pricing-calculator", Kind.TAG, "ValidationException", 400, "System tags cannot be added/updated by requester"),
        row("bcm-pricing-calculator", Kind.UNTAG, "ValidationException", 400, "System tags cannot be added/updated by requester"),
        row("bedrock-agentcore", Kind.CREATE, "BadRequestException", 400, "Invalid tag key. Customers cannot set tag keys starting with aws: (case insensitive)"),
        row("bedrock-agentcore", Kind.TAG, "BadRequestException", 400, "Invalid tag key. Customers cannot set tag keys starting with aws: (case insensitive)"),
        row("bedrock-agentcore", Kind.UNTAG, "BadRequestException", 400, "Invalid tag key. Customers cannot set tag keys starting with aws: (case insensitive)"),
        row("budgets", Kind.CREATE, "InvalidParameterException", 400, "ResourceTags contains an invalid tag."),
        row("budgets", Kind.TAG, "InvalidParameterException", 400, "ResourceTags contains an invalid tag."),
        row("budgets", Kind.UNTAG, "InvalidParameterException", 400, "ResourceTags contains an invalid tag."),
        row("ce", Kind.CREATE, "ValidationException", 400, "System tags cannot be added/updated by requester"),
        row("ce", Kind.TAG, "ValidationException", 400, "System tags cannot be added/updated by requester"),
        row("ce", Kind.UNTAG, "ValidationException", 400, "System tags cannot be added/updated by requester"),
        row("cloudfront", Kind.CREATE, "InvalidTagging", 400, "Tag key cannot start with 'aws:'."),
        row("cloudfront", Kind.TAG, "InvalidTagging", 400, "Tag key cannot start with 'aws:'."),
        row("cloudfront", Kind.UNTAG, "InvalidTagging", 400, "Tag key cannot start with 'aws:'."),
        row("cloudwatch", Kind.CREATE, "AccessDenied", 403, "The provided tag keys must not start with any case of \"aws:\""),
        row("cloudwatch", Kind.TAG, "AccessDenied", 403, "The provided tag keys must not start with any case of \"aws:\""),
        row("cloudwatch", Kind.UNTAG, "AccessDenied", 403, "The provided tag keys must not start with any case of \"aws:\""),
        row("codeartifact", Kind.CREATE, "ValidationException", 400, "Tag key '{key}' is invalid."),
        row("codeartifact", Kind.TAG, "ValidationException", 400, "Tag key '{key}' is invalid."),
        row("codeartifact", Kind.UNTAG, "ValidationException", 400, "Tag key '{key}' is invalid."),
        row("cognito-identity", Kind.CREATE, "InvalidParameterException", 400, "Caller is an end user and not allowed to mutate system tags"),
        row("cognito-identity", Kind.TAG, "InvalidParameterException", 400, "Caller is an end user and not allowed to mutate system tags"),
        row("cognito-identity", Kind.UNTAG, "InvalidParameterException", 400, "Caller is an end user and not allowed to mutate system tags"),
        row("cognito-idp", Kind.CREATE, "InvalidParameterException", 400, "Caller is an end user and not allowed to mutate system tags"),
        row("cognito-idp", Kind.TAG, "InvalidParameterException", 400, "Caller is an end user and not allowed to mutate system tags"),
        row("cognito-idp", Kind.UNTAG, "InvalidParameterException", 400, "Caller is an end user and not allowed to mutate system tags"),
        row("config", Kind.CREATE, "ValidationException", 400, "One or more parameter value is invalid"),
        row("config", Kind.TAG, "ValidationException", 400, "One or more parameter value is invalid"),
        row("config", Kind.UNTAG, "ValidationException", 400, "One or more parameter value is invalid"),
        row("connect", Kind.CREATE, "BadRequestException", 400, "Invalid tag key. Customers cannot set tag keys starting with aws: (case insensitive)"),
        row("connect", Kind.TAG, "BadRequestException", 400, "Invalid tag key. Customers cannot set tag keys starting with aws: (case insensitive)"),
        row("connect", Kind.UNTAG, "BadRequestException", 400, "Invalid tag key. Customers cannot set tag keys starting with aws: (case insensitive)"),
        row("detective", Kind.CREATE, "BadRequestException", 400, "Invalid tag key. Customers cannot set tag keys starting with aws: (case insensitive)"),
        row("detective", Kind.TAG, "BadRequestException", 400, "Invalid tag key. Customers cannot set tag keys starting with aws: (case insensitive)"),
        row("detective", Kind.UNTAG, "BadRequestException", 400, "Invalid tag key. Customers cannot set tag keys starting with aws: (case insensitive)"),
        row("dlm", Kind.CREATE, "BadRequestException", 400, "Invalid tag key. Customers cannot set tag keys starting with aws: (case insensitive)"),
        row("dlm", Kind.TAG, "BadRequestException", 400, "Invalid tag key. Customers cannot set tag keys starting with aws: (case insensitive)"),
        row("dlm", Kind.UNTAG, "BadRequestException", 400, "Invalid tag key. Customers cannot set tag keys starting with aws: (case insensitive)"),
        row("dms", Kind.CREATE, "InvalidParameterValueException", 400, "Tag keys must be 1-128 characters and must not start with \"aws:\" or \"dms:\"."),
        row("dms", Kind.TAG, "InvalidParameterValueException", 400, "Tag keys must be 1-128 characters and must not start with \"aws:\" or \"dms:\"."),
        row("dms", Kind.UNTAG, "InvalidParameterValueException", 400, "Tag keys must be 1-128 characters and must not start with \"aws:\" or \"dms:\"."),
        row("dynamodb", Kind.CREATE, "ValidationException", 400, "Tag Key cannot be prefixed with aws:, Key: {key}"),
        row("dynamodb", Kind.TAG, "ValidationException", 400, "Tag Key cannot be prefixed with aws:, Key: {key}"),
        row("dynamodb", Kind.UNTAG, "ValidationException", 400, "Tag Key cannot be prefixed with aws:, Key: {key}"),
        row("eks", Kind.CREATE, "BadRequestException", 400, "Invalid tag key. Customers cannot set tag keys starting with aws: (case insensitive)"),
        row("eks", Kind.TAG, "BadRequestException", 400, "Invalid tag key. Customers cannot set tag keys starting with aws: (case insensitive)"),
        row("eks", Kind.UNTAG, "BadRequestException", 400, "Invalid tag key. Customers cannot set tag keys starting with aws: (case insensitive)"),
        row("ecr", Kind.CREATE, "InvalidTagParameterException", 400, "Caller is an end user and not allowed to mutate system tags"),
        row("ecr", Kind.TAG, "InvalidTagParameterException", 400, "Caller is an end user and not allowed to mutate system tags"),
        row("ecr", Kind.UNTAG, "InvalidTagParameterException", 400, "Caller is an end user and not allowed to mutate system tags"),
        row("ecs", Kind.CREATE, "InvalidParameterException", 400, "Tag key must not start with aws:"),
        row("ecs", Kind.TAG, "InvalidParameterException", 400, "Tag key must not start with aws:"),
        row("ecs", Kind.UNTAG, "InvalidParameterException", 400, "Tag key must not start with aws:"),
        row("elasticache", Kind.CREATE, "InvalidParameterValue", 400, "Tag keys cannot start with the reserved prefix \"aws:\"."),
        row("elasticache", Kind.TAG, "InvalidParameterValue", 400, "Tag keys cannot start with the reserved prefix \"aws:\"."),
        row("elasticache", Kind.UNTAG, "InvalidParameterValue", 400, "Tag keys cannot start with the reserved prefix \"aws:\"."),
        row("elasticbeanstalk", Kind.CREATE, "InvalidParameterValue", 400, "The tag key '{key}' is invalid: keys cannot begin with 'aws:' or 'elasticbeanstalk:'."),
        row("elasticbeanstalk", Kind.TAG, "InvalidParameterValue", 400, "The tag key '{key}' is invalid: keys cannot begin with 'aws:' or 'elasticbeanstalk:'."),
        row("elasticbeanstalk", Kind.UNTAG, "InvalidParameterValue", 400, "The tag key '{key}' is invalid: keys cannot begin with 'aws:' or 'elasticbeanstalk:'."),
        row("emr-serverless", Kind.CREATE, "ValidationException", 400, "Tag keys may not begin with the reserved prefix aws: ({key})"),
        row("emr-serverless", Kind.TAG, "ValidationException", 400, "Tag keys may not begin with the reserved prefix aws: ({key})"),
        row("emr-serverless", Kind.UNTAG, "ValidationException", 400, "Tag keys may not begin with the reserved prefix aws: ({key})"),
        row("events", Kind.CREATE, "ValidationException", 400, "Add/Remove system tags is not allowed."),
        row("events", Kind.TAG, "ValidationException", 400, "Add/Remove system tags is not allowed."),
        row("events", Kind.UNTAG, "ValidationException", 400, "Add/Remove system tags is not allowed."),
        row("firehose", Kind.CREATE, "InvalidArgumentException", 400, "Some tag keys in the request started with 'aws:'. System tags cannot be modified."),
        row("firehose", Kind.TAG, "ValidationException", 400, "1 validation error detected: Value at 'tags.{index}.member.key' failed to satisfy constraint: Member must satisfy regular expression pattern: ^(?!aws:)[\\p{L}\\p{Z}\\p{N}_.:\\/=+\\-@%]*$"),
        row("firehose", Kind.UNTAG, "ValidationException", 400, "1 validation error detected: Value at 'tags.{index}.member.key' failed to satisfy constraint: Member must satisfy regular expression pattern: ^(?!aws:)[\\p{L}\\p{Z}\\p{N}_.:\\/=+\\-@%]*$"),
        row("fis", Kind.CREATE, "ValidationException", 400, "Tag keys must not use the reserved aws: prefix."),
        row("fis", Kind.TAG, "ValidationException", 400, "Tag keys must not use the reserved aws: prefix."),
        row("fis", Kind.UNTAG, "ValidationException", 400, "Tag keys must not use the reserved aws: prefix."),
        row("iam", Kind.CREATE, "InvalidInput", 400, "Tag keys beginning with aws: are reserved for system use."),
        row("iam", Kind.TAG, "InvalidInput", 400, "Tag keys beginning with aws: are reserved for system use."),
        row("iam", Kind.UNTAG, "InvalidInput", 400, "The provided tag keys must not start with any case of \"aws:\", e.g. \"AWS:\", \"Aws:\", etc. since they are reserved AWS system tag keys."),
        row("kafka", Kind.CREATE, "BadRequestException", 400, "Invalid tag key. Customers cannot set tag keys starting with aws: (case insensitive)"),
        row("kafka", Kind.TAG, "BadRequestException", 400, "Invalid tag key. Customers cannot set tag keys starting with aws: (case insensitive)"),
        row("kafka", Kind.UNTAG, "BadRequestException", 400, "Invalid tag key. Customers cannot set tag keys starting with aws: (case insensitive)"),
        row("kinesis", Kind.CREATE, "InvalidArgumentException", 400, "Some tag keys in the request started with 'aws:'. System tags cannot be modified."),
        row("kinesis", Kind.TAG, "InvalidArgumentException", 400, "Some tag keys in the request started with 'aws:'. System tags cannot be modified."),
        row("kinesis", Kind.UNTAG, "InvalidArgumentException", 400, "Some tag keys in the request started with 'aws:'. System tags cannot be modified."),
        row("kms", Kind.CREATE, "TagException", 400, "Tags beginning with aws: are reserved"),
        row("kms", Kind.TAG, "TagException", 400, "Tags beginning with aws: are reserved"),
        row("kms", Kind.UNTAG, "TagException", 400, "Tags beginning with aws: are reserved"),
        row("lambda", Kind.CREATE, "InvalidParameterValueException", 400, "One or more of your tags had a problem, please ensure none of your tag names start with \"aws:\", none are empty, and there are no duplicate tags"),
        row("lambda", Kind.TAG, "InvalidParameterValueException", 400, "One or more of your tags had a problem, please ensure none of your tag names start with \"aws:\", none are empty, and there are no duplicate tags"),
        row("lambda", Kind.UNTAG, "InvalidParameterValueException", 400, "One or more of your tags had a problem, please ensure none of your tag names start with \"aws:\", none are empty, and there are no duplicate tags"),
        row("logs", Kind.CREATE, "InvalidParameterException", 400, "Tags starting with 'AWS:' are reserved for AWS use."),
        row("logs", Kind.TAG, "InvalidParameterException", 400, "Tags starting with 'AWS:' are reserved for AWS use."),
        row("logs", Kind.UNTAG, "InvalidParameterException", 400, "Tags starting with 'AWS:' are reserved for AWS use."),
        row("memorydb", Kind.CREATE, "InvalidParameterValueException", 400, "Tag keys cannot start with the reserved prefix \"aws:\"."),
        row("memorydb", Kind.TAG, "InvalidParameterValueException", 400, "Tag keys cannot start with the reserved prefix \"aws:\"."),
        row("memorydb", Kind.UNTAG, "InvalidParameterValueException", 400, "Tag keys cannot start with the reserved prefix \"aws:\"."),
        row("oam", Kind.CREATE, "BadRequestException", 400, "Invalid tag key. Customers cannot set tag keys starting with aws: (case insensitive)"),
        row("oam", Kind.TAG, "BadRequestException", 400, "Invalid tag key. Customers cannot set tag keys starting with aws: (case insensitive)"),
        row("oam", Kind.UNTAG, "BadRequestException", 400, "Invalid tag key. Customers cannot remove tag keys starting with aws: (case insensitive)"),
        row("pipes", Kind.CREATE, "BadRequestException", 400, "Invalid tag key. Customers cannot set tag keys starting with aws: (case insensitive)"),
        row("pipes", Kind.TAG, "BadRequestException", 400, "Invalid tag key. Customers cannot set tag keys starting with aws: (case insensitive)"),
        row("pipes", Kind.UNTAG, "BadRequestException", 400, "Invalid tag key. Customers cannot set tag keys starting with aws: (case insensitive)"),
        row("rds", Kind.CREATE, "InvalidParameterValue", 400, "Tag keys cannot start with the reserved prefix \"aws:\"."),
        row("rds", Kind.TAG, "InvalidParameterValue", 400, "Tag keys cannot start with the reserved prefix \"aws:\"."),
        row("rds", Kind.UNTAG, "InvalidParameterValue", 400, "Tag keys cannot start with the reserved prefix \"aws:\"."),
        row("rekognition", Kind.CREATE, "ValidationException", 400, "1 validation error detected: Value '{key}' at 'tags.key' failed to satisfy constraint: Member must satisfy regular expression pattern: ^(?!aws:)[\\p{L}\\p{Z}\\p{N}_.:/=+\\-@]*$"),
        row("rekognition", Kind.TAG, "ValidationException", 400, "1 validation error detected: Value '{key}' at 'tags.key' failed to satisfy constraint: Member must satisfy regular expression pattern: ^(?!aws:)[\\p{L}\\p{Z}\\p{N}_.:/=+\\-@]*$"),
        row("rekognition", Kind.UNTAG, "ValidationException", 400, "1 validation error detected: Value '{key}' at 'tagKeys' failed to satisfy constraint: Member must satisfy regular expression pattern: ^(?!aws:)[\\p{L}\\p{Z}\\p{N}_.:/=+\\-@]*$"),
        row("resource-groups", Kind.CREATE, "BadRequestException", 400, "Tag keys must not start with 'aws:'"),
        row("resource-groups", Kind.TAG, "BadRequestException", 400, "Tag keys must not start with 'aws:'"),
        row("resource-groups", Kind.UNTAG, "BadRequestException", 400, "Tag keys must not start with 'aws:'"),
        row("rum", Kind.CREATE, "BadRequestException", 400, "Invalid tag key. Customers cannot set tag keys starting with aws: (case insensitive)"),
        row("rum", Kind.TAG, "BadRequestException", 400, "Invalid tag key. Customers cannot set tag keys starting with aws: (case insensitive)"),
        row("rum", Kind.UNTAG, "BadRequestException", 400, "Invalid tag key. Customers cannot set tag keys starting with aws: (case insensitive)"),
        row("s3tables", Kind.CREATE, "BadRequestException", 400, "Tags beginning with 'aws:' are reserved for system use."),
        row("s3tables", Kind.TAG, "BadRequestException", 400, "Tags beginning with 'aws:' are reserved for system use."),
        row("s3tables", Kind.UNTAG, "BadRequestException", 400, "Tags beginning with 'aws:' are reserved for system use."),
        row("sagemaker", Kind.CREATE, "ValidationException", 400, "System prefix 'aws:' reserved for AWS usage in tag key: {key}"),
        row("sagemaker", Kind.TAG, "ValidationException", 400, "System prefix 'aws:' reserved for AWS usage in tag key: {key}"),
        row("sagemaker", Kind.UNTAG, "ValidationException", 400, "System prefix 'aws:' reserved for AWS usage in tag key: {key}"),
        row("scheduler", Kind.CREATE, "ValidationException", 400, "Caller is an end user and not allowed to modify system tags."),
        row("scheduler", Kind.TAG, "ValidationException", 400, "Caller is an end user and not allowed to modify system tags."),
        row("scheduler", Kind.UNTAG, "ValidationException", 400, "Caller is an end user and not allowed to modify system tags."),
        row("secretsmanager", Kind.CREATE, "InvalidParameterException", 400, "You can't modify system tags. Tag key: '{key}'."),
        row("secretsmanager", Kind.TAG, "InvalidParameterException", 400, "You can't modify system tags. Tag key: '{key}'."),
        row("secretsmanager", Kind.UNTAG, "InvalidParameterException", 400, "You can't modify system tags. Tag key: '{key}'."),
        row("securityhub", Kind.CREATE, "InvalidInputException", 400, "Tags contain an invalid key or value."),
        row("securityhub", Kind.TAG, "InvalidInputException", 400, "Tags contain an invalid key or value."),
        row("securityhub", Kind.UNTAG, "InvalidInputException", 400, "Tags contain an invalid key or value."),
        row("signer", Kind.CREATE, "ValidationException", 400, "Tag key {key} must be 1 to 128 characters and must not use the aws: prefix."),
        row("signer", Kind.TAG, "ValidationException", 400, "Tag key {key} must be 1 to 128 characters and must not use the aws: prefix."),
        row("signer", Kind.UNTAG, "ValidationException", 400, "Tag key {key} must be 1 to 128 characters and must not use the aws: prefix."),
        row("sns", Kind.CREATE, "InvalidParameter", 400, "Invalid parameter: Tags Reason: Caller is an end user and not allowed to mutate system tags"),
        row("sns", Kind.TAG, "InvalidParameter", 400, "Invalid parameter: Tags Reason: Caller is an end user and not allowed to mutate system tags"),
        row("sns", Kind.UNTAG, "InvalidParameter", 400, "Invalid parameter: Tags Reason: Caller is an end user and not allowed to mutate system tags"),
        row("sqs", Kind.CREATE, "InvalidParameterValue", 400, "Caller is an end user and not allowed to mutate system tags"),
        row("sqs", Kind.TAG, "InvalidParameterValue", 400, "Caller is an end user and not allowed to mutate system tags"),
        row("sqs", Kind.UNTAG, "InvalidParameterValue", 400, "Caller is an end user and not allowed to mutate system tags"),
        row("sso", Kind.CREATE, "ValidationException", 400, "Tag key or value is invalid."),
        row("sso", Kind.TAG, "ValidationException", 400, "Tag key or value is invalid."),
        row("sso", Kind.UNTAG, "ValidationException", 400, "Tag key or value is invalid."),
        row("transcribe", Kind.CREATE, "BadRequestException", 400, "Tag keys can't begin with the reserved prefix 'aws:'."),
        row("transcribe", Kind.TAG, "BadRequestException", 400, "Tag keys can't begin with the reserved prefix 'aws:'."),
        row("transcribe", Kind.UNTAG, "BadRequestException", 400, "Tag keys can't begin with the reserved prefix 'aws:'."),
        row("translate", Kind.CREATE, "InvalidParameterValueException", 400, "A tag key cannot start with aws:, which is reserved for system tags."),
        row("translate", Kind.TAG, "InvalidParameterValueException", 400, "A tag key cannot start with aws:, which is reserved for system tags."),
        row("translate", Kind.UNTAG, "InvalidParameterValueException", 400, "A tag key cannot start with aws:, which is reserved for system tags."),
        row("wafv2", Kind.CREATE, "WAFTagOperationException", 400, "You tried to tag your resources with system tag keys. These tags have an aws: prefix and are reserved by AWS. Change your tag keys, and try again."),
        row("wafv2", Kind.TAG, "WAFTagOperationException", 400, "You tried to tag your resources with system tag keys. These tags have an aws: prefix and are reserved by AWS. Change your tag keys, and try again."),
        row("wafv2", Kind.UNTAG, "WAFTagOperationException", 400, "You tried to tag your resources with system tag keys. These tags have an aws: prefix and are reserved by AWS. Change your tag keys, and try again."),
        row("xray", Kind.CREATE, "InvalidRequestException", 400, "Caller is an end user and not allowed to mutate system tags"),
        row("xray", Kind.TAG, "InvalidRequestException", 400, "Caller is an end user and not allowed to mutate system tags"),
        row("xray", Kind.UNTAG, "InvalidRequestException", 400, "Caller is an end user and not allowed to mutate system tags"),
        row("cloudformation", Kind.CREATE, "ValidationError", 400, "aws: prefixed tag key names are not allowed for external use."),
        row("cloudformation", Kind.TAG, "ValidationError", 400, "aws: prefixed tag key names are not allowed for external use."),
        row("cloudformation", Kind.UNTAG, "ValidationError", 400, "aws: prefixed tag key names are not allowed for external use."),
        row("tag", Kind.CREATE, "InvalidParameterException", 400, "The caller isn't allowed to modify system tags."),
        row("tag", Kind.TAG, "InvalidParameterException", 400, "The caller isn't allowed to modify system tags."),
        row("tag", Kind.UNTAG, "InvalidParameterException", 400, "The caller isn't allowed to modify system tags.")
    );

    /** The services whose own check answers first, the events entry's eventsv2 variant, and redshift's modeled overrides. */
    private static final List<Own> OWN = List.of(
            own("ec2:CreateTags", null, null, "InvalidParameterValue", 400, EC2_MESSAGE),
            own("ec2:DeleteTags", null, null, "InvalidParameterValue", 400, EC2_MESSAGE),
            own("ec2:CreatePlacementGroup", null, null, "InvalidParameterValue", 400, EC2_MESSAGE),
            own("ec2:CreateLaunchTemplate", null, null, "InvalidTagKey.Malformed", 400,
                    "The tag key ‘{key}’ is not valid. Tag keys starting with 'aws:' are reserved for internal use."),
            own("ec2:RunInstances", null, "instance", "InvalidParameterValue", 400, TAG_SPECIFICATION_MESSAGE),
            own("ec2:CreateVpc", null, "vpc", "InvalidParameter", 400, TAG_SPECIFICATION_MESSAGE),
            own("ec2:CreateSubnet", null, "subnet", "InvalidParameter", 400, TAG_SPECIFICATION_MESSAGE),
            own("ses:CreateCustomVerificationEmailTemplate", null, null, "BadRequestException", 400,
                    SES_SYSTEM_MESSAGE),
            own("s3vectors:CreateIndex", null, null, "ValidationException", 400, S3_VECTORS_MESSAGE.formatted("tags.key")),
            own("s3vectors:TagResource", null, null, "ValidationException", 400, S3_VECTORS_MESSAGE.formatted("tags.key")),
            own("s3vectors:UntagResource", null, null, "ValidationException", 400,
                    S3_VECTORS_MESSAGE.formatted("tagKeys")),
            own("events:CreateEventBus", "eventsv2", null, "AccessDeniedException", 403, EVENTS_V2_MESSAGE),
            own("events:TagResource", "eventsv2", null, "AccessDeniedException", 403, EVENTS_V2_MESSAGE),
            own("events:UntagResource", "eventsv2", null, "AccessDeniedException", 403, EVENTS_V2_MESSAGE),
            own("redshift:CreateCluster", null, null, "InvalidTagFault", 400, "The tag is invalid."),
            own("redshift:CreateEventSubscription", null, null, "InvalidTagFault", 400, "The tag is invalid."));

    static Stream<Arguments> rows() {
        return ROWS.stream().flatMap(row -> Stream.of("aws:x", "AWS:x").map(key -> Arguments.of(row, key)));
    }

    static Stream<Arguments> ownAnswers() {
        return OWN.stream().flatMap(own -> Stream.of("aws:x", "AWS:x").map(key -> Arguments.of(own, key)));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("rows")
    void aNamespaceAnswersAReservedKeyWithItsCodeStatusAndMessage(Row row, String key) {
        ReservedTagKeys.Refusal refusal = ReservedTagKeys.ofKey(row.operation(), key, null, false, null).orElseThrow();
        assertEquals(row.code(), refusal.code(), row.operation());
        assertEquals(row.status(), refusal.status(), row.operation());
        String message = key.startsWith("aws:") ? row.message()
                : OTHER_CASE_MESSAGES.getOrDefault(row.namespace(), row.message());
        assertEquals(expected(message, key), refusal.message(), row.operation());
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("ownAnswers")
    void aServiceWhoseOwnCheckAnswersFirstGivesItsAnswer(Own own, String key) {
        ReservedTagKeys.Refusal refusal = ReservedTagKeys.ofKey(own.operation(), key, own.resourceType(), false,
                own.service()).orElseThrow();
        assertEquals(own.code(), refusal.code(), own.operation());
        assertEquals(own.status(), refusal.status(), own.operation());
        assertEquals(expected(own.message(), key), refusal.message(), own.operation());
    }

    /**
     * The operations SES defers to its handler, which refuses the key at its own place among its checks, so the filter
     * does not refuse them: the handler's own answer is pinned by its integration tests.
     */
    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("deferred")
    void aServiceThatDefersAKeyToItsHandlerDoesNotRefuseItHere(String operation, String key) {
        assertTrue(ReservedTagKeys.ofKey(operation, key, null, false, null).isEmpty(), operation);
    }

    static Stream<Arguments> deferred() {
        return Stream.of("ses:CreateEmailTemplate", "ses:TagResource", "ses:UntagResource")
                .flatMap(operation -> Stream.of("aws:x", "AWS:x").map(key -> Arguments.of(operation, key)));
    }

    private static String expected(String message, String key) {
        return message.replace("{key}", key).replace("{index}", "1");
    }
}
