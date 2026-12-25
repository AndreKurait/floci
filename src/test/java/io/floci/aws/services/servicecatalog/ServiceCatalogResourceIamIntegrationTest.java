package io.floci.aws.services.servicecatalog;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.ServiceCatalogRequests;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;

/** Service Catalog's calls are checked on the ARN of the portfolio or product they name. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class ServiceCatalogResourceIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "eu-central-1";
    private static final String FACTORY_REGION = "eu-north-1";
    private static final String ARNS = "arn:aws:catalog:" + REGION + ":" + ACCOUNT + ":";
    /** Each call on a portfolio, {@code ID} standing for its own. */
    private static final String ON_A_PORTFOLIO = """
            DescribePortfolio | {'Id':'ID'}
            UpdatePortfolio | {'Id':'ID','Description':'changed'}
            CreatePortfolioShare | {'PortfolioId':'ID','AccountId':'222222222222'}
            UpdatePortfolioShare | {'PortfolioId':'ID','AccountId':'222222222222'}
            DescribePortfolioShares | {'PortfolioId':'ID','Type':'ACCOUNT'}
            ListPortfolioAccess | {'PortfolioId':'ID'}
            DeletePortfolioShare | {'PortfolioId':'ID','AccountId':'222222222222'}
            DeletePortfolioShare | {'PortfolioId':'ID','OrganizationNode':{'Type':'ACCOUNT','Value':'222222222222'}}
            AcceptPortfolioShare | {'PortfolioId':'ID'}
            RejectPortfolioShare | {'PortfolioId':'ID'}
            AssociatePrincipalWithPortfolio | {'PortfolioId':'ID','PrincipalARN':'ROLE','PrincipalType':'IAM'}
            ListPrincipalsForPortfolio | {'PortfolioId':'ID'}
            DisassociatePrincipalFromPortfolio | {'PortfolioId':'ID','PrincipalARN':'ROLE'}
            AssociateTagOptionWithResource | {'ResourceId':'ID','TagOptionId':'tag-none'}
            DisassociateTagOptionFromResource | {'ResourceId':'ID','TagOptionId':'tag-none'}
            DeletePortfolio | {'Id':'ID'}
            """;
    /** Each call on a product, by its {@code ID}, its {@code NAME} or the ID of its {@code VERSION}. */
    private static final String ON_A_PRODUCT = """
            DescribeProduct | {'Id':'ID'}
            DescribeProduct | {'Name':'NAME'}
            DescribeProduct | {'Id':null,'Name':'NAME'}
            DescribeProductAsAdmin | {'Id':'ID'}
            DescribeProductAsAdmin | {'Name':'NAME'}
            UpdateProduct | {'Id':'ID','Description':'changed'}
            UpdateProduct | {'Id':'VERSION','Description':'changed'}
            ListProvisioningArtifacts | {'ProductId':'ID'}
            DescribeProvisioningArtifact | {ONE_VERSION}
            DescribeProvisioningArtifact | {'ProductName':'NAME','ProvisioningArtifactName':'v1'}
            DescribeProvisioningParameters | {'ProductId':'ID'}
            DescribeProvisioningParameters | {'ProductName':'NAME'}
            CreateProvisioningArtifact | {'ProductId':'ID','Parameters':{'Name':'v2'},TOKEN}
            UpdateProvisioningArtifact | {ONE_VERSION,'Name':'v3'}
            DeleteProvisioningArtifact | {ONE_VERSION}
            CreateConstraint | {'ProductId':'ID','PortfolioId':'port-none','Type':'TEMPLATE','Parameters':'{}',TOKEN}
            ListPortfoliosForProduct | {'ProductId':'ID'}
            ListLaunchPaths | {'ProductId':'ID'}
            ProvisionProduct | {'ProductId':'ID','ProvisionedProductName':'NAME','ProvisionToken':'t'}
            ProvisionProduct | {'ProductName':'NAME','ProvisionedProductName':'NAME','ProvisionToken':'t'}
            ImportAsProvisionedProduct | {ONE_VERSION,'ProvisionedProductName':'NAME','PhysicalId':'p',TOKEN}
            ListServiceActionsForProvisioningArtifact | {ONE_VERSION}
            AssociateServiceActionWithProvisioningArtifact | {ONE_VERSION,'ServiceActionId':'act-1'}
            DisassociateServiceActionFromProvisioningArtifact | {ONE_VERSION,'ServiceActionId':'act-1'}
            AssociateTagOptionWithResource | {'ResourceId':'ID','TagOptionId':'tag-none'}
            DisassociateTagOptionFromResource | {'ResourceId':'ID','TagOptionId':'tag-none'}
            DeleteProduct | {'Id':'ID'}
            """;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String user = EnforcementFixtures.uniqueName("shelf");
    private String caller;

    private record Held(String id, String name, String version, String arn) {

        String in(String body) {
            return body.replace("ONE_VERSION", "'ProductId':'ID','ProvisioningArtifactId':'VERSION'")
                    .replace("TOKEN", "'IdempotencyToken':'t'").replace("ROLE", "arn:aws:iam::" + ACCOUNT + ":role/r")
                    .replace("NAME", name).replace("VERSION", version).replace("'ID'", "'" + id + "'");
        }
    }

    @BeforeAll
    static void readAwsJson() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createAUser() {
        caller = EnforcementFixtures.createUser(cleanup, RestAssured.port, iam(), user).accessKeyId();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = ON_A_PORTFOLIO, quoteCharacter = '`')
    void aCallIsCheckedOnThePortfolioItNames(String action, String body) {
        checkedOn(action, body, portfolio("blue"), portfolio("red"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = ON_A_PRODUCT, quoteCharacter = '`')
    void aCallIsCheckedOnTheProductItNames(String action, String body) {
        checkedOn(action, body, product("blue"), product("red"));
    }

    /** An Allow on the ARN of the one is enough for it alone, and a Deny on it holds for it alone. */
    private void checkedOn(String action, String body, Held own, Held other) {
        policy(EnforcementFixtures.statement("Allow", "servicecatalog:" + action, own.arn()));
        refused(action, body, other);
        allowed(action, body, own);
        policy(EnforcementFixtures.statement("Allow", "servicecatalog:*", "*") + ","
                + EnforcementFixtures.statement("Deny", "servicecatalog:" + action, own.arn()));
        refused(action, body, own);
        allowed(action, body, other);
    }

    @Test
    void aCreateIsCheckedOnAnyPortfolioOrProduct() {
        policy(EnforcementFixtures.statement("Allow", "servicecatalog:Create*", ARNS + "portfolio/*"));
        call(caller, "CreatePortfolio", "{'DisplayName':'p','ProviderName':'p','IdempotencyToken':'t'}")
                .statusCode(200);
        call(caller, "CreateProduct", "{'Name':'p','Owner':'o','ProductType':'MARKETPLACE','IdempotencyToken':'t'}")
                .body(containsString("on resource: " + ARNS + "product/*"));
    }

    @Test
    void aTagConditionReadsThePortfoliosAndProductsOwnTags() {
        policy("{\"Effect\":\"Allow\",\"Action\":\"servicecatalog:*\",\"Resource\":\"*\",\"Condition\":"
                + "{\"StringEquals\":{\"aws:ResourceTag/team\":\"blue\"}}}");
        refused("DescribePortfolio", "{'Id':'ID'}", portfolio("red"));
        refused("DescribeProduct", "{'Name':'NAME'}", product("red"));
        Held portfolio = portfolio("blue");
        call(caller, "DescribePortfolio", portfolio.in("{'Id':'ID'}")).statusCode(200);
        call(caller, "DescribeProduct", product("blue").in("{'Name':'NAME'}")).statusCode(200);
        call(caller, "UpdatePortfolio", portfolio.in("{'Id':'ID','AddTags':[{'Key':'team','Value':'red'}]}"))
                .statusCode(200);
        refused("DescribePortfolio", "{'Id':'ID'}", portfolio);
    }

    /** The ID a request gives decides alone, as it is checked, so a name beside it reaches no other product. */
    @ParameterizedTest
    @ValueSource(strings = {"DescribeProduct {'Id':'','Name':'NAME'}", "DescribeProduct {'Id':{},'Name':'NAME'}",
            "DescribeProductAsAdmin {'Id':' ','Name':'NAME'}",
            "ProvisionProduct {'ProductId':'','ProductName':'NAME','ProvisionedProductName':'NAME'}",
            "DescribeProvisioningParameters {'ProductId':'prod-none','ProductName':'NAME'}",
            "DescribeProvisioningArtifact {'ProvisioningArtifactId':'VERSION'}"})
    void aProductIsNotReachedByWhatItIsNotCheckedOn(String request) {
        String[] parts = request.split(" ", 2);
        call(ACCOUNT, parts[0], product("blue").in(parts[1])).statusCode(400);
    }

    @Test
    void theAccountFactoryIsCheckedBeforeTheRegionHasIt() {
        policy(EnforcementFixtures.statement("Allow", "servicecatalog:*", "*") + ","
                + EnforcementFixtures.statement("Deny", "servicecatalog:ProvisionProduct",
                        "arn:aws:catalog:" + FACTORY_REGION + ":" + ACCOUNT + ":product/prod-flocicontrol1"));
        call(caller, FACTORY_REGION, "ProvisionProduct", "{'ProductName':'AWS Control Tower Account Factory',"
                + "'ProvisionedProductName':'n','ProvisionToken':'t'}").body(containsString("not authorized"));
    }

    @Test
    void aTagOptionIsTakenOffADeletedPortfolioOnlyByWhoMayDoItToThatOne() {
        Held gone = portfolio("blue");
        call(ACCOUNT, "DeletePortfolio", gone.in("{'Id':'ID'}")).statusCode(200);
        policy(EnforcementFixtures.statement("Allow", "servicecatalog:*", portfolio("red").arn()));
        refused("DisassociateTagOptionFromResource", "{'ResourceId':'ID','TagOptionId':'tag-none'}", gone);
    }

    private Held portfolio(String team) {
        String name = EnforcementFixtures.uniqueName(team);
        String id = call(ACCOUNT, "CreatePortfolio", "{'DisplayName':'" + name + "','ProviderName':'p',"
                + "'IdempotencyToken':'t','Tags':[{'Key':'team','Value':'" + team + "'}]}").statusCode(200)
                .extract().path("PortfolioDetail.Id");
        cleanup.register(() -> call(ACCOUNT, "DeletePortfolio", "{'Id':'" + id + "'}"));
        return new Held(id, name, "none", ARNS + "portfolio/" + id);
    }

    private Held product(String team) {
        String name = EnforcementFixtures.uniqueName(team);
        ValidatableResponse made = call(ACCOUNT, "CreateProduct", "{'Name':'" + name + "','Owner':'o',"
                + "'ProductType':'MARKETPLACE',"
                + "'IdempotencyToken':'t','Tags':[{'Key':'team','Value':'" + team + "'}]}").statusCode(200);
        String id = made.extract().path("ProductViewDetail.ProductViewSummary.ProductId");
        cleanup.register(() -> call(ACCOUNT, "DeleteProduct", "{'Id':'" + id + "'}"));
        return new Held(id, name, made.extract().path("ProvisioningArtifactDetails[0].Id"), ARNS + "product/" + id);
    }

    private void policy(String statements) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, iam(), user, "shelf",
                EnforcementFixtures.policyOf(statements));
    }

    /** Only that the caller may make the call is asked: some name a tag option or an association there is none of. */
    private void allowed(String action, String body, Held held) {
        call(caller, action, held.in(body)).body(not(containsString("not authorized")));
    }

    private void refused(String action, String body, Held held) {
        call(caller, action, held.in(body)).statusCode(400)
                .body("__type", equalTo("AccessDeniedException"))
                .body(containsString("on resource: " + held.arn()));
    }

    private static ValidatableResponse call(String accessKeyId, String action, String body) {
        return call(accessKeyId, REGION, action, body);
    }

    private static ValidatableResponse call(String accessKeyId, String region, String action, String body) {
        return ServiceCatalogRequests.call(action, accessKeyId, region, body.replace('\'', '"'));
    }

    private static String iam() {
        return EnforcementFixtures.auth(ACCOUNT, "iam");
    }
}
