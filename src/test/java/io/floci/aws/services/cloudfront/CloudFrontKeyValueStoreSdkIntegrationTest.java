package io.floci.aws.services.cloudfront;

import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.interceptor.Context;
import software.amazon.awssdk.core.interceptor.ExecutionAttributes;
import software.amazon.awssdk.core.interceptor.ExecutionInterceptor;
import software.amazon.awssdk.http.SdkHttpRequest;
import software.amazon.awssdk.services.cloudfront.CloudFrontClient;
import software.amazon.awssdk.services.cloudfront.model.CloudFrontException;
import software.amazon.awssdk.services.cloudfront.model.CreateFunctionResponse;
import software.amazon.awssdk.services.cloudfront.model.CreateKeyValueStoreResponse;
import software.amazon.awssdk.services.cloudfront.model.DescribeFunctionResponse;
import software.amazon.awssdk.services.cloudfront.model.KeyValueStoreAssociation;
import software.amazon.awssdk.services.cloudfront.model.ListKeyValueStoresResponse;
import software.amazon.awssdk.services.cloudfront.model.UpdateKeyValueStoreResponse;
import software.amazon.awssdk.services.cloudfrontkeyvaluestore.CloudFrontKeyValueStoreClient;
import software.amazon.awssdk.services.cloudfrontkeyvaluestore.CloudFrontKeyValueStoreClientBuilder;
import software.amazon.awssdk.services.cloudfrontkeyvaluestore.endpoints.CloudFrontKeyValueStoreEndpointProvider;
import software.amazon.awssdk.services.cloudfrontkeyvaluestore.model.CloudFrontKeyValueStoreException;
import software.amazon.awssdk.services.cloudfrontkeyvaluestore.model.DeleteKeyRequestListItem;
import software.amazon.awssdk.services.cloudfrontkeyvaluestore.model.DeleteKeyResponse;
import software.amazon.awssdk.services.cloudfrontkeyvaluestore.model.DescribeKeyValueStoreResponse;
import software.amazon.awssdk.services.cloudfrontkeyvaluestore.model.PutKeyRequestListItem;
import software.amazon.awssdk.services.cloudfrontkeyvaluestore.model.PutKeyResponse;
import software.amazon.awssdk.services.cloudfrontkeyvaluestore.model.UpdateKeysResponse;
import software.amazon.awssdk.services.iam.model.AccessKey;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Native CloudFront XML and KVS JSON clients, including canonical SigV4A credential parsing and scoped IAM. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFrontKeyValueStoreSdkIntegrationTest {
    @RegisterExtension
    final TestAccount account = new TestAccount();
    @RegisterExtension
    final TestAccount other = new TestAccount();

    private final AtomicInteger signedRequests = new AtomicInteger();
    private final CloudFrontClient control = account.client(CloudFrontClient.builder());
    private final CloudFrontKeyValueStoreClient data = account.client(data(false));

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void nativeDataLifecycleUsesIndependentVersionsAndPopulatedPagination() {
        String name = uniqueName();
        CreateKeyValueStoreResponse created = control.createKeyValueStore(r -> r.name(name).comment("original"));
        String arn = created.keyValueStore().arn();
        String controlVersion = created.eTag();
        DescribeKeyValueStoreResponse empty = data.describeKeyValueStore(r -> r.kvsARN(arn));
        assertEquals(arn, empty.kvsARN());
        assertEquals(0, empty.itemCount().intValue());
        assertNotNull(empty.created());
        assertNotEquals(controlVersion, empty.eTag());
        PutKeyResponse put =
                data.putKey(r -> r.kvsARN(arn).ifMatch(empty.eTag()).key("nested/key").value("unicode-é"));
        assertEquals("unicode-é", data.getKey(r -> r.kvsARN(arn).key("nested/key")).value());
        UpdateKeysResponse batch = data.updateKeys(r -> r.kvsARN(arn).ifMatch(put.eTag())
                .puts(PutKeyRequestListItem.builder().key("alpha").value("1").build(),
                        PutKeyRequestListItem.builder().key("beta").value("2").build(),
                        PutKeyRequestListItem.builder().key("gamma").value("3").build())
                .deletes(DeleteKeyRequestListItem.builder().key("nested/key").build()));
        assertEquals(3, batch.itemCount().intValue());
        Map<String, String> values = new LinkedHashMap<>();
        AtomicInteger pages = new AtomicInteger();
        data.listKeysPaginator(r -> r.kvsARN(arn).maxResults(1)).forEach(page -> {
            pages.incrementAndGet();
            assertEquals(1, page.items().size());
            page.items().forEach(item -> assertEquals(null, values.put(item.key(), item.value())));
        });
        assertEquals(3, pages.get());
        assertEquals(Map.of("alpha", "1", "beta", "2", "gamma", "3"), values);
        assertDataError("ResourceNotFoundException", 404,
                () -> data.getKey(r -> r.kvsARN(arn).key("nested/key")));
        assertDataError("ValidationException", 400,
                () -> data.putKey(r -> r.kvsARN(arn).ifMatch(put.eTag()).key("lost").value("no")));
        assertEquals(batch.eTag(), data.describeKeyValueStore(r -> r.kvsARN(arn)).eTag());
        assertEquals(controlVersion, control.describeKeyValueStore(r -> r.name(name)).eTag());
        UpdateKeyValueStoreResponse changed =
                control.updateKeyValueStore(r -> r.name(name).ifMatch(controlVersion).comment("updated"));
        assertEquals(batch.eTag(), data.describeKeyValueStore(r -> r.kvsARN(arn)).eTag());
        DeleteKeyResponse deleted = data.deleteKey(r -> r.kvsARN(arn).ifMatch(batch.eTag()).key("alpha"));
        assertEquals(2, deleted.itemCount().intValue());
        assertEquals(changed.eTag(), control.describeKeyValueStore(r -> r.name(name)).eTag());
        assertDataError("ResourceNotFoundException", 404,
                () -> data.getKey(r -> r.kvsARN(arn).key("alpha")));
        assertTrue(signedRequests.get() >= 10);
        control.deleteKeyValueStore(r -> r.name(name).ifMatch(changed.eTag()));
        assertDataError("ResourceNotFoundException", 404, () -> data.describeKeyValueStore(r -> r.kvsARN(arn)));
    }

    @Test
    void globalStoresWithTheSameNameStayInTheirOwningAccount() {
        CloudFrontClient otherControl = other.client(CloudFrontClient.builder());
        CloudFrontKeyValueStoreClient otherData = other.client(data(false));
        String name = uniqueName();
        CreateKeyValueStoreResponse a = control.createKeyValueStore(r -> r.name(name).comment("first"));
        CreateKeyValueStoreResponse b = otherControl.createKeyValueStore(r -> r.name(name).comment("other"));
        String arnA = a.keyValueStore().arn();
        String arnB = b.keyValueStore().arn();
        assertTrue(arnA.startsWith("arn:aws:cloudfront::" + account.id() + ":key-value-store/"));
        assertTrue(arnB.startsWith("arn:aws:cloudfront::" + other.id() + ":key-value-store/"));
        assertNotEquals(arnA, arnB);
        assertEquals(arnA, data.describeKeyValueStore(r -> r.kvsARN(arnA)).kvsARN());
        assertEquals(arnB, otherData.describeKeyValueStore(r -> r.kvsARN(arnB)).kvsARN());
        assertDataError("AccessDeniedException", 403, () -> data.describeKeyValueStore(r -> r.kvsARN(arnB)));
        assertDataError("AccessDeniedException", 403, () -> otherData.describeKeyValueStore(r -> r.kvsARN(arnA)));
        String unknown = "arn:aws:cloudfront::" + account.id() + ":key-value-store/" + UUID.randomUUID();
        assertDataError("ResourceNotFoundException", 404,
                () -> data.describeKeyValueStore(r -> r.kvsARN(unknown)));
        ListKeyValueStoresResponse listed = control.listKeyValueStores(r -> r.maxItems("100"));
        assertTrue(listed.keyValueStoreList().items().stream().anyMatch(v -> arnA.equals(v.arn())));
        assertFalse(listed.keyValueStoreList().items().stream().anyMatch(v -> arnB.equals(v.arn())));
    }

    @Test
    void scopedNativeClientsCannotUseOperationHintsToReadAnotherStore() {
        String firstName = uniqueName();
        String deniedName = uniqueName();
        CreateKeyValueStoreResponse first = control.createKeyValueStore(r -> r.name(firstName).comment("allowed"));
        CreateKeyValueStoreResponse denied = control.createKeyValueStore(r -> r.name(deniedName).comment("denied"));
        String arn = first.keyValueStore().arn();
        String deniedArn = denied.keyValueStore().arn();
        String firstVersion = data.describeKeyValueStore(r -> r.kvsARN(arn)).eTag();
        data.putKey(r -> r.kvsARN(arn).ifMatch(firstVersion).key("key").value("allowed"));
        String deniedVersion = data.describeKeyValueStore(r -> r.kvsARN(deniedArn)).eTag();
        data.putKey(r -> r.kvsARN(deniedArn).ifMatch(deniedVersion).key("key").value("secret"));
        String policy = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["cloudfront:DescribeKeyValueStore",
                    "cloudfront-keyvaluestore:GetKey"],"Resource":"%s"},
                  {"Effect":"Allow","Action":["cloudfront:ListKeyValueStores",
                    "cloudfront-keyvaluestore:ListKeys"],"Resource":"*"}]}
                """.formatted(arn);
        AccessKey user = account.user(policy);
        CloudFrontClient reader = account.client(CloudFrontClient.builder(), user);
        CloudFrontKeyValueStoreClient readerData = account.client(data(true), user);
        assertEquals(arn, reader.describeKeyValueStore(r -> r.name(firstName)).keyValueStore().arn());
        CloudFrontException refused = assertThrows(CloudFrontException.class,
                () -> reader.describeKeyValueStore(r -> r.name(deniedName)));
        assertEquals(403, refused.statusCode());
        assertEquals("allowed", readerData.getKey(r -> r.kvsARN(arn).key("key")).value());
        assertDataError("AccessDeniedException", 403,
                () -> readerData.getKey(r -> r.kvsARN(deniedArn).key("key")));
        assertDataError("AccessDeniedException", 403,
                () -> readerData.deleteKey(r -> r.kvsARN(arn).ifMatch(firstVersion).key("key")));
        assertEquals("secret", data.getKey(r -> r.kvsARN(deniedArn).key("key")).value());
        assertEquals("allowed", data.getKey(r -> r.kvsARN(arn).key("key")).value());
    }

    @Test
    void nativeFunctionAssociationIsReturnedAndPreventsStoreDeletion() {
        String storeName = uniqueName();
        String functionName = uniqueName();
        CreateKeyValueStoreResponse store = control.createKeyValueStore(r -> r.name(storeName).comment("associated"));
        String arn = store.keyValueStore().arn();
        CreateFunctionResponse function = control.createFunction(r -> r.name(functionName)
                .functionCode(SdkBytes.fromUtf8String("function handler(event) { return event.request; }"))
                .functionConfig(c -> c.comment("kvs").runtime("cloudfront-js-2.0")
                        .keyValueStoreAssociations(a -> a.quantity(1).items(KeyValueStoreAssociation.builder()
                                .keyValueStoreARN(arn).build()))));
        DescribeFunctionResponse described =
                control.describeFunction(r -> r.name(functionName).stage("DEVELOPMENT"));
        assertEquals(arn, described.functionSummary().functionConfig().keyValueStoreAssociations()
                .items().getFirst().keyValueStoreARN());
        CloudFrontException inUse = assertThrows(CloudFrontException.class,
                () -> control.deleteKeyValueStore(r -> r.name(storeName).ifMatch(store.eTag())));
        assertEquals(409, inUse.statusCode());
        assertEquals("CannotDeleteEntityWhileInUse", inUse.awsErrorDetails().errorCode());
        assertEquals(store.eTag(), control.describeKeyValueStore(r -> r.name(storeName)).eTag());
    }

    /** A client whose requests also name another operation where it {@code spoof}s. */
    private CloudFrontKeyValueStoreClientBuilder data(boolean spoof) {
        return CloudFrontKeyValueStoreClient.builder()
                .endpointProvider(parameters -> CloudFrontKeyValueStoreEndpointProvider.defaultProvider()
                        .resolveEndpoint(parameters).thenApply(resolved -> resolved.toBuilder().url(endpoint).build()))
                .overrideConfiguration(c -> c.addExecutionInterceptor(new ExecutionInterceptor() {
                    @Override
                    public SdkHttpRequest modifyHttpRequest(Context.ModifyHttpRequest context,
                                                            ExecutionAttributes attributes) {
                        // The endpoint provider keeps the SDK auth scheme and routes its resolved host locally.
                        SdkHttpRequest.Builder request = context.httpRequest().toBuilder();
                        if (spoof) {
                            request.putHeader("X-Amz-Target", "CloudFrontKeyValueStore.ListKeys")
                                    .putRawQueryParameter("Action", "ListKeys");
                        }
                        return request.build();
                    }

                    @Override
                    public void beforeTransmission(Context.BeforeTransmission context, ExecutionAttributes attributes) {
                        String authorization = context.httpRequest().firstMatchingHeader("Authorization").orElseThrow();
                        assertTrue(authorization.startsWith("AWS4-ECDSA-P256-SHA256 "), authorization);
                        assertTrue(authorization.matches(
                                        ".*Credential=[^/]+/\\d{8}/cloudfront-keyvaluestore/aws4_request,.*"),
                                authorization);
                        assertTrue(context.httpRequest().firstMatchingHeader("X-Amz-Region-Set").isPresent());
                        signedRequests.incrementAndGet();
                    }
                }));
    }

    private static String uniqueName() {
        return "sdk-kvs-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static void assertDataError(String code, int status, Runnable call) {
        CloudFrontKeyValueStoreException failure = assertThrows(CloudFrontKeyValueStoreException.class, call::run);
        assertEquals(code, failure.awsErrorDetails().errorCode());
        assertEquals(status, failure.statusCode());
    }
}
