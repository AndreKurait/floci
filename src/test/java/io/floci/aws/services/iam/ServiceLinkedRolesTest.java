package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ServicePrincipals;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Holds the tree to {@code iam/service-linked-roles.tsv}.
 *
 * <p>The table replaced a three-entry override map in {@link IamService} and a hard-coded name in
 * each of four other services, which disagreed with it: creating the Connect role through
 * {@code CreateServiceLinkedRole} gave {@code AWSServiceRoleForConnect} while
 * {@code ConnectService} worked with {@code AWSServiceRoleForAmazonConnect}, two roles for one
 * purpose. These cases exist so a row going missing shows up here rather than as a silent fallback
 * to the derived name.
 */
class ServiceLinkedRolesTest {

    /**
     * The principals another service builds an ARN for. Each must be in the table: without a row,
     * {@link ServiceLinkedRoles#roleName} quietly derives a name instead, which is the drift the
     * table exists to end.
     */
    private static final Map<String, String> CONSUMED_BY_OTHER_SERVICES = Map.of(
            ServicePrincipals.of("connect"), "AWSServiceRoleForAmazonConnect",
            ServicePrincipals.of("guardduty"), "AWSServiceRoleForAmazonGuardDuty",
            ServicePrincipals.of("macie"), "AWSServiceRoleForAmazonMacie",
            ServicePrincipals.of("ram"), "AWSServiceRoleForResourceAccessManager");

    /**
     * IAM attaches the linked service's managed policy to the role it creates. Every partition form of
     * a principal reaches the same policy; a service with no known policy gets none rather than a guess.
     */
    @Test
    void openSearchPrincipalsNameTheManagedPolicyIamAttaches() {
        assertEquals(Optional.of("AmazonOpenSearchServiceRolePolicy"),
                ServiceLinkedRoles.managedPolicyName(ServicePrincipals.of("opensearchservice")));
        assertEquals(Optional.of("AmazonOpenSearchServiceRolePolicy"),
                ServiceLinkedRoles.managedPolicyName("opensearchservice.amazonaws.com.cn"));
        assertTrue(ServiceLinkedRoles.managedPolicyName(ServicePrincipals.of("autoscaling")).isEmpty());
        assertTrue(ServiceLinkedRoles.managedPolicyName(null).isEmpty());
    }

    /** A mapped name the bundled catalog lacks would leave the role with no permissions at all. */
    /**
     * The policies a role starts with as its AWS page names them: Network Firewall's role keeps its own policy when
     * the page also names the policy of a separate role (AWSNetworkFirewallIGWServiceRolePolicy, the automated
     * internet firewall's), and Well-Architected's role starts with both policies its page gives it, in that order.
     */
    @Test
    void rolesStartWithEveryPolicyTheirPageGivesThemAndNoOtherRolesPolicy() {
        assertEquals(List.of("/aws-service-role/AWSNetworkFirewallServiceRolePolicy"),
                ServiceLinkedRoles.policies("network-firewall.amazonaws.com"));
        assertEquals(List.of("/aws-service-role/AWSWellArchitectedOrganizationsServiceRolePolicy",
                        "/aws-service-role/AWSWellArchitectedDiscoveryServiceRolePolicy"),
                ServiceLinkedRoles.policies("wellarchitected.amazonaws.com"));
    }

    @Test
    void everyMappedManagedPolicyIsInTheBundledCatalog() {
        List<String> missing = new ArrayList<>();
        for (String policyName : ServiceLinkedRoles.managedPolicies().values()) {
            boolean bundled = AwsManagedPolicies.POLICIES.stream()
                    .anyMatch(policy -> policy.name().equals(policyName)
                            && "/aws-service-role/".equals(policy.path()));
            if (!bundled) {
                missing.add(policyName);
            }
        }
        assertTrue(missing.isEmpty(), "service-linked role policies missing from the catalog: " + missing);
    }

    @Test
    void everyPrincipalAnotherServiceBuildsAnArnForIsInTheTable() {
        List<String> missing = new ArrayList<>();
        for (Map.Entry<String, String> expected : CONSUMED_BY_OTHER_SERVICES.entrySet()) {
            if (ServiceLinkedRoles.find(expected.getKey()).isEmpty()) {
                missing.add(expected.getKey());
            }
        }
        assertTrue(missing.isEmpty(),
                "These principals are used to build a role ARN elsewhere in the tree, so a missing "
                        + "row means that service and CreateServiceLinkedRole disagree about the "
                        + "role name again: " + missing);
    }

    @Test
    void theNamesThoseServicesNeedAreTheOnesAwsMints() {
        for (Map.Entry<String, String> expected : CONSUMED_BY_OTHER_SERVICES.entrySet()) {
            assertEquals(expected.getValue(), ServiceLinkedRoles.roleName(expected.getKey()).orElseThrow(),
                    expected.getKey() + " must resolve to the name AWS mints");
        }
    }

    /** A sample of names that no capitalisation of the principal would produce. */
    @Test
    void aNameTheTableCarriesIsNotTheDerivedOne() {
        assertEquals("AWSServiceRoleForCertificateManager",
                ServiceLinkedRoles.roleName(ServicePrincipals.of("acm")).orElseThrow());
        assertEquals("AWSServiceRoleForECS",
                ServiceLinkedRoles.roleName(ServicePrincipals.of("ecs")).orElseThrow());
        assertEquals("AWSServiceRoleForLakeFormationDataAccess",
                ServiceLinkedRoles.roleName(ServicePrincipals.of("lakeformation")).orElseThrow());
        assertEquals("AWSServiceRoleForAmazonGuardDutyMalwareProtection",
                ServiceLinkedRoles.roleName(
                        ServicePrincipals.of("malware-protection.guardduty")).orElseThrow());
    }

    /** A principal the table does not cover keeps the name this emulator always derived. */
    @Test
    void anUncoveredPrincipalFallsBackToTheDerivedName() {
        assertEquals("AWSServiceRoleForUnrecordedprobe",
                ServiceLinkedRoles.roleName("unrecordedprobe.amazonaws.com").orElseThrow());
        assertTrue(ServiceLinkedRoles.roleName("").isEmpty(),
                "a principal with nothing to derive from must not become a bare prefix");
    }

    /** A legacy partition spelling reaches the same row. */
    @Test
    void aPartitionFormOfAPrincipalResolvesToTheSameRow() {
        assertEquals(ServiceLinkedRoles.roleName(ServicePrincipals.of("acm")).orElseThrow(),
                ServiceLinkedRoles.roleName("acm.amazonaws.com.cn").orElseThrow());
    }

    @Test
    void suffixSupportIsWhatWasRecordedAndPermissiveWhenNothingWas() {
        assertEquals(ServiceLinkedRoles.CustomSuffixSupport.ALLOWED,
                ServiceLinkedRoles.customSuffixSupport(ServicePrincipals.of("autoscaling")));
        assertEquals(ServiceLinkedRoles.CustomSuffixSupport.REFUSED,
                ServiceLinkedRoles.customSuffixSupport(ServicePrincipals.of("ecs")));
        assertEquals(ServiceLinkedRoles.CustomSuffixSupport.UNKNOWN,
                ServiceLinkedRoles.customSuffixSupport("unrecordedprobe.amazonaws.com"));
    }

    /**
     * Only a recorded create can establish suffix support, so a row from any other source must say
     * {@code UNKNOWN}. The generator checks this too; it is here because this is the copy that runs.
     */
    @Test
    void onlyARecordingEverClaimsSuffixSupport() {
        List<String> wrong = new ArrayList<>();
        for (ServiceLinkedRoles.Entry entry : ServiceLinkedRoles.all().values()) {
            if (!"recording".equals(entry.source())
                    && entry.customSuffix() != ServiceLinkedRoles.CustomSuffixSupport.UNKNOWN) {
                wrong.add(entry.principal() + " is " + entry.source() + " but claims "
                        + entry.customSuffix());
            }
        }
        assertTrue(wrong.isEmpty(), "suffix support can only come from a recorded create: " + wrong);
    }

    /**
     * A row no recording covers takes its policies from the role's page of AWS documentation, which
     * the generator reads only for policies the managed policy catalog holds under the service-role
     * path. A row naming anything else did not come from that reading.
     */
    @Test
    void aRowNoRecordingCoversNamesOnlyServiceRolePoliciesTheCatalogHolds() {
        Set<String> catalog = AwsManagedPolicies.POLICIES.stream()
                .filter(def -> ServiceLinkedRoles.PATH.equals(def.path()))
                .map(def -> def.path() + def.name()).collect(Collectors.toSet());
        List<String> wrong = new ArrayList<>();
        for (ServiceLinkedRoles.Entry entry : ServiceLinkedRoles.all().values()) {
            if (!"recording".equals(entry.source())
                    && !catalog.containsAll(entry.policies())) {
                wrong.add(entry.principal() + " is " + entry.source() + " but names " + entry.policies());
            }
        }
        assertTrue(wrong.isEmpty(), "a documented policy is a service-role policy the catalog holds: " + wrong);
    }

    /**
     * A recorded policy the managed policy catalog holds must be one the catalog marks as kept for a
     * service-linked role, which no user, group or role can attach. Both sources are generated, so a
     * policy one reads as a service-linked role's and the other as attachable means one of them
     * misread AWS.
     */
    @Test
    void everyRecordedPolicyTheCatalogHoldsIsKeptForAServiceLinkedRole() {
        Map<String, AwsManagedPolicies.ManagedPolicyDef> catalog = new HashMap<>();
        for (AwsManagedPolicies.ManagedPolicyDef def : AwsManagedPolicies.POLICIES) {
            catalog.put(def.path() + def.name(), def);
        }
        List<String> attachable = new ArrayList<>();
        for (ServiceLinkedRoles.Entry entry : ServiceLinkedRoles.all().values()) {
            for (String policy : entry.policies()) {
                AwsManagedPolicies.ManagedPolicyDef def = catalog.get(policy);
                if (def != null && def.attachable()) {
                    attachable.add(entry.principal() + " -> " + policy);
                }
            }
        }
        assertTrue(attachable.isEmpty(), "a service-linked role's policy cannot be attachable: " + attachable);
    }

    @Test
    void policiesAreFoundForAPrincipalInAnyPartitionForm() {
        assertEquals(List.of("/aws-service-role/AmazonECSServiceRolePolicy"),
                ServiceLinkedRoles.policies(ServicePrincipals.of("ecs")));
        assertEquals(ServiceLinkedRoles.policies(ServicePrincipals.of("ecs")),
                ServiceLinkedRoles.policies("ecs.amazonaws.com.cn"));
        assertTrue(ServiceLinkedRoles.policies("unrecordedprobe.amazonaws.com").isEmpty());
    }

    /**
     * {@link ServiceLinkedRoles#all()} promises the table's own order, which is sorted by
     * principal. Worth a case because the obvious way to make the map immutable, {@code Map.copyOf},
     * silently does not keep it, and a failure message listing rows in hash order is harder to read.
     */
    @Test
    void theTableIteratesInTheOrderTheFileHasIt() {
        List<String> actual = new ArrayList<>(ServiceLinkedRoles.all().keySet());
        List<String> sorted = new ArrayList<>(actual);
        sorted.sort(null);
        assertEquals(sorted, actual, "the table is sorted by principal, so iteration should be too");
    }

    @Test
    void theTableLoadedAndEveryNameLooksLikeAServiceLinkedRole() {
        Map<String, ServiceLinkedRoles.Entry> all = ServiceLinkedRoles.all();
        // A floor rather than the exact count, which belongs in the file's own header where the
        // generator keeps it right. The point here is that the resource loaded at all.
        assertTrue(all.size() > 100, "the table should carry the whole generated set, got " + all.size());
        List<String> malformed = new ArrayList<>();
        for (ServiceLinkedRoles.Entry entry : all.values()) {
            if (!entry.roleName().startsWith(ServiceLinkedRoles.ROLE_NAME_PREFIX)) {
                malformed.add(entry.principal() + " -> " + entry.roleName());
            }
        }
        assertTrue(malformed.isEmpty(), "every role name starts with the AWS prefix: " + malformed);
    }

    @TempDir
    Path directory;

    @AfterEach
    void dropOperatorRows() {
        ServiceLinkedRoles.clearOperatorRows();
    }

    private String tableFile(String... lines) throws IOException {
        Path file = directory.resolve("service-linked-roles.tsv");
        Files.write(file, List.of(lines));
        return file.toString();
    }

    @Test
    void anOperatorRowGivesAnUncoveredPrincipalItsName() throws IOException {
        assertEquals("AWSServiceRoleForExampleInternal", ServiceLinkedRoles.roleName("example.internal").orElseThrow(),
                "without a row the name is derived from the principal");
        ServiceLinkedRoles.extendFrom(tableFile("# an operator's own service", "",
                "example.internal\tAWSServiceRoleForExampleInternalService\trefused\tlocal\t"
                        + "/aws-service-role/AmazonSESServiceRolePolicy"));
        assertEquals("AWSServiceRoleForExampleInternalService",
                ServiceLinkedRoles.roleName("example.internal").orElseThrow());
        assertEquals(List.of("/aws-service-role/AmazonSESServiceRolePolicy"),
                ServiceLinkedRoles.policies("example.internal"));
        assertEquals(ServiceLinkedRoles.CustomSuffixSupport.REFUSED,
                ServiceLinkedRoles.customSuffixSupport("example.internal"));
        assertEquals(1, ServiceLinkedRoles.operatorRows().size());
        assertEquals("operator", ServiceLinkedRoles.find("example.internal").orElseThrow().source(),
                "whatever the file's source column says, the row is the operator's");
    }

    @Test
    void anOperatorRowLeavesTheBuiltInTableAsItWas() throws IOException {
        int builtIn = ServiceLinkedRoles.all().size();
        ServiceLinkedRoles.extendFrom(tableFile(
                "example.internal\tAWSServiceRoleForExampleInternalService\tunknown\tlocal\t-"));
        assertEquals(builtIn, ServiceLinkedRoles.all().size());
        assertEquals("AWSServiceRoleForAmazonOpenSearchService",
                ServiceLinkedRoles.roleName(ServicePrincipals.of("opensearchservice")).orElseThrow());
    }

    @Test
    void aLaterFileReplacesTheEarlierOperatorRows() throws IOException {
        ServiceLinkedRoles.extendFrom(tableFile(
                "example.internal\tAWSServiceRoleForExampleInternalService\tunknown\tlocal\t-"));
        ServiceLinkedRoles.extendFrom(tableFile(
                "other.internal\tAWSServiceRoleForOtherInternalService\tunknown\tlocal\t-"));
        assertEquals("AWSServiceRoleForExampleInternal", ServiceLinkedRoles.roleName("example.internal").orElseThrow());
        assertEquals("AWSServiceRoleForOtherInternalService", ServiceLinkedRoles.roleName("other.internal").orElseThrow());
    }

    @Test
    void anOperatorRowCannotOverrideABuiltInOne() throws IOException {
        String file = tableFile(ServicePrincipals.of("opensearchservice")
                + "\tAWSServiceRoleForSomethingElse\tunknown\tlocal\t-");
        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> ServiceLinkedRoles.extendFrom(file));
        assertTrue(refused.getMessage().contains("already covers"), refused.getMessage());
        assertTrue(ServiceLinkedRoles.operatorRows().isEmpty(), "a refused file adds nothing");
    }

    @Test
    void aPartitionFormOfABuiltInPrincipalCannotOverrideItEither() throws IOException {
        String file = tableFile("opensearchservice.amazonaws.com.cn"
                + "\tAWSServiceRoleForSomethingElse\tunknown\tlocal\t-");
        assertThrows(IllegalStateException.class, () -> ServiceLinkedRoles.extendFrom(file));
    }

    @Test
    void aMalformedOperatorFileFailsAndAddsNothing() throws IOException {
        String repeated = tableFile(
                "example.internal\tAWSServiceRoleForExampleInternalService\tunknown\tlocal\t-",
                "example.internal\tAWSServiceRoleForExampleInternalTwo\tunknown\tlocal\t-");
        assertTrue(assertThrows(IllegalStateException.class, () -> ServiceLinkedRoles.extendFrom(repeated))
                .getMessage().contains("twice"));
        String fourColumns = tableFile("example.internal\tAWSServiceRoleForExampleInternalService\tunknown\tlocal");
        assertTrue(assertThrows(IllegalStateException.class, () -> ServiceLinkedRoles.extendFrom(fourColumns))
                .getMessage().contains("five tab-separated columns"));
        String badSuffix = tableFile("example.internal\tAWSServiceRoleForExampleInternalService\tmaybe\tlocal\t-");
        assertTrue(assertThrows(IllegalStateException.class, () -> ServiceLinkedRoles.extendFrom(badSuffix))
                .getMessage().contains("unknown suffix support"));
        String badName = tableFile("example.internal\tExampleInternalService\tunknown\tlocal\t-");
        assertTrue(assertThrows(IllegalStateException.class, () -> ServiceLinkedRoles.extendFrom(badName))
                .getMessage().contains("AWSServiceRoleFor"));
        assertThrows(IllegalStateException.class,
                () -> ServiceLinkedRoles.extendFrom(directory.resolve("missing.tsv").toString()));
        assertTrue(ServiceLinkedRoles.operatorRows().isEmpty(), "no refused file adds a row");
    }

    /**
     * The checks an operator's row is held to are no stricter than what AWS mints: every built-in principal is a
     * lowercase DNS name and every built-in role name an IAM one, so a rule an operator meets is one AWS's own rows
     * meet too, and no two built-in rows share a role name, which the collision check relies on.
     */
    @Test
    void everyBuiltInRowMeetsTheRulesAnOperatorRowIsHeldTo() {
        List<String> wrong = new ArrayList<>();
        Set<String> roleNames = new HashSet<>();
        for (ServiceLinkedRoles.Entry entry : ServiceLinkedRoles.all().values()) {
            if (!ServiceLinkedRoles.OPERATOR_PRINCIPAL.matcher(entry.principal()).matches()) {
                wrong.add("principal " + entry.principal());
            }
            if (!ServiceLinkedRoles.OPERATOR_ROLE_NAME.matcher(entry.roleName()).matches()) {
                wrong.add("role name " + entry.roleName());
            }
            if (!roleNames.add(entry.roleName().toLowerCase(Locale.ROOT))) {
                wrong.add("repeated role name " + entry.roleName());
            }
        }
        assertTrue(wrong.isEmpty(), "built-in rows outside the operator rules: " + wrong);
    }

    /**
     * An operator's role under a built-in role name would take it from the service: the built-in service's own
     * create, or its ensureServiceLinkedRole on first use, would then be refused as taken. IAM compares role names
     * ignoring case, so another capitalisation is the same name.
     */
    @Test
    void anOperatorRowCannotTakeABuiltInRoleName() throws IOException {
        for (String taken : List.of("AWSServiceRoleForAmazonGuardDuty", "AWSServiceRoleForAMAZONGUARDDUTY")) {
            String file = tableFile("example.internal\t" + taken + "\tunknown\tlocal\t-");
            IllegalStateException refused = assertThrows(IllegalStateException.class,
                    () -> ServiceLinkedRoles.extendFrom(file));
            assertTrue(refused.getMessage().contains("built-in service-linked role AWSServiceRoleForAmazonGuardDuty")
                    && refused.getMessage().contains(ServicePrincipals.of("guardduty")), refused.getMessage());
        }
        assertTrue(ServiceLinkedRoles.operatorRows().isEmpty(), "a refused file adds nothing");
        assertEquals("AWSServiceRoleForAmazonGuardDuty",
                ServiceLinkedRoles.roleName(ServicePrincipals.of("guardduty")).orElseThrow());
    }

    /**
     * EC2 Auto Scaling takes a CustomSuffix, so {@code AWSServiceRoleForAutoScaling_custom} is the role its create
     * makes for the suffix {@code custom}; an operator's row cannot hold that name either. ECS refuses a suffix, so
     * the same form of its name shadows nothing.
     */
    @Test
    void anOperatorRowCannotTakeTheSuffixedNameOfABuiltInThatTakesASuffix() throws IOException {
        assertEquals(ServiceLinkedRoles.CustomSuffixSupport.ALLOWED,
                ServiceLinkedRoles.customSuffixSupport(ServicePrincipals.of("autoscaling")));
        String file = tableFile("example.internal\tAWSServiceRoleForAutoScaling_Custom\tunknown\tlocal\t-");
        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> ServiceLinkedRoles.extendFrom(file));
        assertTrue(refused.getMessage().contains("CustomSuffix form of the built-in service-linked role "
                + "AWSServiceRoleForAutoScaling"), refused.getMessage());

        ServiceLinkedRoles.extendFrom(tableFile("example.internal\tAWSServiceRoleForECS_Internal\tunknown\tlocal\t-"));
        assertEquals("AWSServiceRoleForECS_Internal", ServiceLinkedRoles.roleName("example.internal").orElseThrow());
    }

    /** Two of the operator's own rows naming one role, in any capitalisation, would leave one service without it. */
    @Test
    void twoOperatorRowsCannotShareARoleName() throws IOException {
        String file = tableFile(
                "example.internal\tAWSServiceRoleForExampleInternalService\tunknown\tlocal\t-",
                "other.example.internal\tAWSServiceRoleForEXAMPLEINTERNALSERVICE\tunknown\tlocal\t-");
        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> ServiceLinkedRoles.extendFrom(file));
        assertTrue(refused.getMessage().contains("gives both example.internal and other.example.internal"),
                refused.getMessage());
        assertTrue(ServiceLinkedRoles.operatorRows().isEmpty(), "a refused file adds nothing");
    }

    /**
     * A name another row holds, ignoring case, is reserved for that row's service: the derived name of a principal no
     * row covers, with or without a suffix, and a covered principal's name with a suffix that reaches another row's.
     * The {@code _}-joined CustomSuffix form of a service that takes one is reserved from a derived name too.
     */
    @Test
    void aNameAnotherRowHoldsIsReservedForItsService() {
        Map<List<String>, String> reserved = Map.of(
                List.of("amazonssm.amazonaws.com", "AWSServiceRoleForAmazonssm_AccountDiscovery"),
                "accountdiscovery.ssm.amazonaws.com",
                List.of("amazonguardduty.amazonaws.com", "AWSServiceRoleForAmazonguardduty"), "guardduty.amazonaws.com",
                List.of("observabilityadmin.amazonaws.com", "AWSServiceRoleForObservabilityAdmin_TelemetryEnablement"),
                "telemetry-enablement.observabilityadmin.amazonaws.com",
                List.of("autoscaling_custom.amazonaws.com", "AWSServiceRoleForAutoscaling_custom"),
                "autoscaling.amazonaws.com");
        reserved.forEach((create, holder) -> assertEquals(Optional.of(holder),
                ServiceLinkedRoles.reservedFor(create.get(0), create.get(1)).map(ServiceLinkedRoles.Entry::principal),
                create.toString()));
    }

    /**
     * A principal's own name and its own suffixed names are its own, in any partition form, and so is a derived name
     * no row holds, or one in the suffixed form of a service that refuses a suffix (ECS).
     */
    @Test
    void aNameNoOtherRowHoldsIsNotReserved() {
        for (List<String> create : List.of(
                List.of("guardduty.amazonaws.com", "AWSServiceRoleForAmazonGuardDuty"),
                List.of("autoscaling.amazonaws.com.cn", "AWSServiceRoleForAutoScaling"),
                List.of("autoscaling.amazonaws.com", "AWSServiceRoleForAutoScaling_custom"),
                List.of("ssm.amazonaws.com", "AWSServiceRoleForAmazonSSM_Custom"),
                List.of("suffixprobe.amazonaws.com", "AWSServiceRoleForSuffixprobe_AccountDiscovery"),
                List.of("ecs_internal.amazonaws.com", "AWSServiceRoleForEcs_internal"),
                List.of("example.internal", "AWSServiceRoleForExampleInternal"))) {
            assertEquals(Optional.empty(), ServiceLinkedRoles.reservedFor(create.get(0), create.get(1)),
                    create.toString());
        }
    }

    /** An operator's row holds its name, and the suffixed forms of it when it takes a suffix, as a built-in one does. */
    @Test
    void anOperatorRowsNameIsReservedForItsService() throws IOException {
        ServiceLinkedRoles.extendFrom(tableFile(
                "example.internal\tAWSServiceRoleForExampleInternalService\tunknown\tlocal\t-"));
        assertEquals(Optional.of("example.internal"), ServiceLinkedRoles.reservedFor(
                "exampleinternalservice.amazonaws.com", "AWSServiceRoleForExampleinternalservice")
                .map(ServiceLinkedRoles.Entry::principal));
        assertEquals(Optional.of("example.internal"), ServiceLinkedRoles.reservedFor(
                "exampleinternalservice_x.amazonaws.com", "AWSServiceRoleForExampleinternalservice_x")
                .map(ServiceLinkedRoles.Entry::principal));
        assertEquals(Optional.empty(), ServiceLinkedRoles.reservedFor(
                "example.internal", "AWSServiceRoleForExampleInternalService_x"));
    }

    /**
     * The principal is written into the role's path and its trust policy. A quote could close the {@code Service}
     * value and open {@code "AWS":"*"}, a slash would move the role's path, and neither is in a DNS name.
     */
    @ParameterizedTest
    @ValueSource(strings = {
        "example.internal\"},\"AWS\":\"*",
        "exa\"mple.internal",
        "example.internal/evil",
        "example/../internal",
        "Example.Internal",
        "example",
        "-example.internal",
        "example..internal",
        "example.internal*"
    })
    void anOperatorPrincipalThatIsNotADnsNameIsRefused(String principal) throws IOException {
        String file = tableFile(principal + "\tAWSServiceRoleForExampleInternalService\tunknown\tlocal\t-");
        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> ServiceLinkedRoles.extendFrom(file));
        assertTrue(refused.getMessage().contains("is not a service principal"), refused.getMessage());
        assertTrue(ServiceLinkedRoles.operatorRows().isEmpty(), "a refused file adds nothing");
    }

    @Test
    void anOperatorPrincipalUnderAnyDnsSuffixIsTaken() throws IOException {
        ServiceLinkedRoles.extendFrom(tableFile(
                "example.internal\tAWSServiceRoleForExampleInternalService\tunknown\tlocal\t-",
                "example-two.amazonaws.com\tAWSServiceRoleForExampleTwo\tunknown\tlocal\t-"));
        assertEquals(2, ServiceLinkedRoles.operatorRows().size());
    }

    /** A role name outside IAM's {@code [\w+=,.@-]{1,64}}, or the prefix with nothing after it, names no role. */
    @ParameterizedTest
    @ValueSource(strings = {
        "AWSServiceRoleFor",
        "AWSServiceRoleForExample\"Internal",
        "AWSServiceRoleForExample/Internal",
        "AWSServiceRoleForExample:Internal",
        "AWSServiceRoleForExampleInternalServiceWithANameLongerThanIamTakes"
    })
    void anOperatorRoleNameThatIsNotAnIamRoleNameIsRefused(String roleName) throws IOException {
        String file = tableFile("example.internal\t" + roleName + "\tunknown\tlocal\t-");
        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> ServiceLinkedRoles.extendFrom(file));
        assertTrue(refused.getMessage().contains("is not an IAM role name"), refused.getMessage());
        assertTrue(ServiceLinkedRoles.operatorRows().isEmpty(), "a refused file adds nothing");
    }

    @Test
    void theLongestRoleNameIamTakesIsTaken() throws IOException {
        String longest = ServiceLinkedRoles.ROLE_NAME_PREFIX
                + "E".repeat(64 - ServiceLinkedRoles.ROLE_NAME_PREFIX.length());
        ServiceLinkedRoles.extendFrom(tableFile("example.internal\t" + longest + "\tunknown\tlocal\t-"));
        assertEquals(longest, ServiceLinkedRoles.roleName("example.internal").orElseThrow());
    }

    /** A policy the catalog does not hold would be left off the role at create; the start is where to say so. */
    @Test
    void anOperatorPolicyTheCatalogDoesNotHoldIsRefused() throws IOException {
        for (String policy : List.of("/aws-service-role/AmazonSESServiceRolePolicyTypo",
                "/AmazonSESServiceRolePolicy", "/aws-service-role/amazonsesservicerolepolicy")) {
            String file = tableFile("example.internal\tAWSServiceRoleForExampleInternalService\tunknown\tlocal\t"
                    + "/aws-service-role/AmazonECSServiceRolePolicy " + policy);
            IllegalStateException refused = assertThrows(IllegalStateException.class,
                    () -> ServiceLinkedRoles.extendFrom(file));
            assertTrue(refused.getMessage().contains("the policy " + policy + ", which is not the path and name"),
                    refused.getMessage());
        }
        assertTrue(ServiceLinkedRoles.operatorRows().isEmpty(), "a refused file adds nothing");
    }

    /**
     * The trust policy is one Allow statement whose only principal is the service. Written by the JSON mapper, a
     * principal holding a quote stays one string value rather than closing it and adding {@code "AWS":"*"}.
     */
    @ParameterizedTest
    @ValueSource(strings = {"example.internal", "example.internal\"},\"AWS\":\"*", "a\\\"b/c"})
    void theTrustPolicyIsOneStatementTrustingTheServiceAlone(String principal) {
        JsonNode policy = JacksonConfig.jsonMapper().readTree(ServiceLinkedRoles.trustPolicy(principal));
        assertEquals(List.of("Version", "Statement"), List.copyOf(policy.propertyNames()));
        assertEquals(1, policy.path("Statement").size());
        JsonNode statement = policy.path("Statement").get(0);
        assertEquals("Allow", statement.path("Effect").asString());
        assertEquals("sts:AssumeRole", statement.path("Action").asString());
        assertEquals(List.of("Service"), List.copyOf(statement.path("Principal").propertyNames()));
        assertEquals(principal, statement.path("Principal").path("Service").asString());
        assertFalse(statement.path("Principal").has("AWS"));
    }

    /** For a principal with nothing to escape, the document is byte for byte the one this emulator always wrote. */
    @Test
    void theTrustPolicyOfAPlainPrincipalIsTheCompactDocument() {
        assertEquals("{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                        + "\"Principal\":{\"Service\":\"guardduty.amazonaws.com\"},\"Action\":\"sts:AssumeRole\"}]}",
                ServiceLinkedRoles.trustPolicy(ServicePrincipals.of("guardduty")));
    }
}
