# ACM

Automatic private-certificate renewal and expiry notifications are opt-in. Set
`FLOCI_SERVICES_ACM_EXPIRY_SWEEP_ENABLED=true` to enable the background sweep; the
default keeps the existing certificate lifecycle.

**Protocol:** JSON 1.1 (`X-Amz-Target: CertificateManager.*`)
**Endpoint:** `POST http://localhost:4566/`

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `RequestCertificate` | Request a new certificate (issued immediately by default; set `validation-wait-seconds: -1` to keep it `PENDING_VALIDATION`) |
| `DescribeCertificate` | Get certificate details and validation status |
| `GetCertificate` | Retrieve the certificate and chain in PEM format |
| `ListCertificates` | List all certificates with optional status filtering |
| `DeleteCertificate` | Delete a certificate |
| `ImportCertificate` | - |
| `ExportCertificate` | Export certificate with encrypted private key (PRIVATE type only) |
| `AddTagsToCertificate` | Add tags to a certificate |
| `ListTagsForCertificate` | List tags for a certificate |
| `RemoveTagsFromCertificate` | Remove tags from a certificate |
| `GetAccountConfiguration` | Get account-level ACM settings |
| `PutAccountConfiguration` | Update account-level ACM settings |
| `UpdateCertificateOptions` | - |
| `RevokeCertificate` | - |
| `RenewCertificate` | - |
| `ResendValidationEmail` | - |
| `SearchCertificates` | Find certificates by ARN, X.509 attributes or ACM metadata, sorted and in pages |
| `ListCertificateDomainValidations` | List the validation method, challenge and status of each name on a certificate |
| `TagResource` | Refused for a certificate, which `AddTagsToCertificate` tags |
| `UntagResource` | Refused for a certificate, which `RemoveTagsFromCertificate` untags |
| `ListTagsForResource` | Refused for a certificate, whose tags `ListTagsForCertificate` lists |
<!-- floci:actions:end -->

## Emulation Behavior

- **Issuance:** By default (`FLOCI_SERVICES_ACM_VALIDATION_WAIT_SECONDS=0`) a requested certificate is issued at once and every entry in `DomainValidationOptions` reports `ValidationStatus: SUCCESS`, so Terraform's `aws_acm_certificate_validation` completes. Set it to `N > 0` to issue `N` seconds after the request, or to `-1` for the AWS behaviour: a requested public certificate (`AMAZON_ISSUED`) stays `PENDING_VALIDATION`, with every entry `PENDING_VALIDATION`, until validated. Floci does not look for the DNS record in Route 53 or wait for an approval mail, so under `-1` nothing issues it. An `AWS::CertificateManager::Certificate` whose `DomainValidationOptions` name a `HostedZoneId` has its validation CNAME (the `ResourceRecord` DescribeCertificate returns) written into that zone, once for a domain and its wildcard; a zone that does not exist in the account fails the resource, and the record is left in the zone when the stack deletes the certificate. This applies to `DNS` and `EMAIL` validation alike. A `PRIVATE` certificate is always issued immediately. Under `-1` an `AWS::CertificateManager::Certificate` resource is still issued as soon as it is created, so the resources that depend on it in a stack can be created.
- **While pending (`-1`, or within a wait):** the certificate has signed nothing yet, so `DescribeCertificate` omits `Serial`, `NotBefore` and `NotAfter`. `GetCertificate` fails with `RequestInProgressException`, `RenewCertificate` and `ExportCertificate` with `ResourceNotFoundException`, `RevokeCertificate` with `ValidationException`, `UpdateCertificateOptions` with `InvalidStateException` (or `ValidationException` when it names `ValidationMethod` or a different `Export`), and a load balancer listener refuses the certificate.
- **Validation Artefacts:** `DomainValidationOptions` follows the validation method as on AWS. `DNS` validation carries the `ResourceRecord` CNAME to publish, `_<32 hex>.<domain>.` pointing at `_<32 hex>.<label>.acm-validations.aws.`, one per name with a wildcard and its apex sharing one; `EMAIL` validation carries no record but `ValidationEmails`, the five conventional mailboxes (`admin@`, `administrator@`, `hostmaster@`, `postmaster@`, `webmaster@`) of the `ValidationDomain`, which is the domain itself (wildcard stripped) or the one given in the request's `DomainValidationOptions`. An option naming a domain that is not on the certificate, or a `ValidationDomain` that is not the domain or one of its parents, is rejected with `InvalidDomainValidationOptionsException`. Real ACM also mails the WHOIS contacts, which Floci cannot know.
- **CloudFront Managed Certificates:** a certificate CloudFront requests for a distribution tenant's `ManagedCertificateRequest` reports `ManagedBy: CLOUDFRONT` and `HTTP` validation, and each `DomainValidationOptions` entry carries the `HttpRedirect` to serve: `RedirectFrom` is `http://<domain>/.well-known/pki-validation/<token>.txt` and `RedirectTo` the same file under `https://validation.<region>.acm-validations.aws/<id>`, where `<id>` is a 12-character hexadecimal identifier, as in the ACM User Guide's example. `RequestCertificate` itself still takes only `DNS` or `EMAIL`.
- **Real Cryptography:** Certificates are generated with real RSA/EC keys and valid X.509 structure
- **One Local CA:** Every issued certificate (`AMAZON_ISSUED`, and `PRIVATE` unless its CA is held by [AWS Private CA](acm-pca.md)) is signed by Floci's local root CA, and `GetCertificate` returns that CA as `CertificateChain`. Trust it once (`GET /_floci/ca.pem`, see [TLS](../configuration/tls.md)) and both Floci's HTTPS endpoint and every locally signed ACM certificate validate. For certificates issued by AWS Private CA, trust that private CA's root instead. `DescribeCertificate` reports `Issuer` as the CA's name, `CN=Floci Local CA`, where AWS reports `Amazon`. `ImportCertificate` keeps the chain you upload.
- **CA on First Use:** The CA is created under `{persistent-path}/tls/` the first time a certificate is issued, also with TLS off and in `memory` storage mode, so that directory must be writable. A certificate keeps the chain it was issued with; after a CA regeneration, delete and re-request it.
- **Key Algorithms:** `RequestCertificate` accepts `RSA_2048`, `EC_prime256v1`, and `EC_secp384r1`, each by its exact name, and rejects the rest with a `ValidationException`, matching real ACM; the wider list (`RSA_1024`, `RSA_3072`, `RSA_4096`, `EC_secp521r1`) remains valid for `ImportCertificate`
- **Alternative names:** `RequestCertificate` rejects an explicit empty `SubjectAlternativeNames` array with `ValidationException`, since the API requires at least one name in it; omit the field when there are no additional names. An `AWS::CertificateManager::Certificate` resource still accepts an empty array and requests the certificate for `DomainName` alone, but the CloudFormation template reference also lists a one-item minimum, so omit the property in templates that also deploy to AWS.
- **Certificate Types:** `AMAZON_ISSUED` (default) and `PRIVATE` (when `CertificateAuthorityArn` is provided)
- **Amazon N2 certificates:** `RequestCertificate` takes `RootHierarchyType` and `CertificateUsage`, and `DescribeCertificate` and `ListCertificates` return both. Such a certificate is valid for 395 days with `N2_AMAZON_MANAGED` and 98 days with `N2_SFG2_AMAZON_MANAGED`, and `CLIENT_AUTH_ONLY` leaves `serverAuth` out of its Extended Key Usage. Floci's local CA signs it, not an Amazon N2 root. `ValidationException` refuses a usage without a root, `CLIENT_AUTH_ONLY` with the second root, a root beside a `CertificateAuthorityArn`, and a `ValidationMethod` other than `DNS` or none.
- **In a stack:** `AWS::CertificateManager::Certificate` passes `CertificateAuthorityArn`, `RootHierarchyType` and `CertificateUsage`, and a change to one replaces the certificate. A private CA that cannot sign fails the resource with the certificate's `FailureReason`.
- **Private CAs:** When `CertificateAuthorityArn` names a CA that [AWS Private CA](acm-pca.md) holds in the caller's account and Region, that CA signs the certificate: an `ACTIVE` CA issues it with the CA's subject as `Issuer`, a validity of 395 days (never past the CA's own certificate), and the CA's certificate followed by its chain as `CertificateChain` (from `GetCertificate`, `ExportCertificate` and renewal alike). A CA that is not `ACTIVE` fails the certificate: `DescribeCertificate` reports `Status: FAILED` with `FailureReason: PCA_INVALID_STATE`, and `GetCertificate` and `ExportCertificate` answer `RequestInProgressException`. `RenewCertificate` leaves a certificate unchanged once its CA can no longer sign, and returns no error, although the AWS Private CA User Guide lists `InvalidStateException` for that renewal. A `CertificateAuthorityArn` that names no CA AWS Private CA holds keeps the local CA as the signer.
- **Imported keys:** `ImportCertificate` requires a private key that matches the certificate. A rejected import leaves an existing certificate unchanged.
- **Key pair origin:** `DescribeCertificate` and `SearchCertificates` report `CertificateKeyPairOrigin`, `CUSTOMER_PROVIDED` for an imported certificate and `AWS_MANAGED` for every other one. The [condition keys](iam.md) of a certificate request, such as `acm:DomainNames` and `acm:ValidationMethod`, are read from the request, and `acm:CertificateKeyPairOrigin` from the certificate for a call on one. A request without a `ValidationMethod` is checked as `EMAIL`, the default AWS gives that key, though Floci then validates by `DNS`.
- **Reimport:** Importing replacement material under an existing `CertificateArn` preserves the certificate's current tags. Use `AddTagsToCertificate` and `RemoveTagsFromCertificate` to change them.
- **Search:** `SearchCertificates` filters by every member of `FilterStatement`, nested to any depth, and sorts by any `SortBy` field. A certificate without the sorted field comes first in ascending order. AWS documents no default order; Floci uses the certificate ARN. A certificate still pending reports only the names and key algorithm it was requested with. A certificate has a `RenewalStatus` after its first renewal. Floci has no ACME endpoints, so the ACME filters match no certificate.
- **Key usages:** `DescribeCertificate`, `ListCertificates` and `SearchCertificates` read `KeyUsages` and `ExtendedKeyUsages` from the certificate. One without those extensions reports `ANY` and `NONE`, and one that is still pending reports none.
- **Resource tags:** `TagResource`, `UntagResource` and `ListTagsForResource` take every ACM resource except certificates. Floci holds only certificates, so these answer the `ValidationException` that names the certificate operation to use, or `ResourceNotFoundException` for any other ARN.
- **Export:** `PRIVATE` type certificates, and public ones requested with `Options.Export` set to `ENABLED`, can be exported with their private key
- **Export option:** `Export` is fixed when the certificate is requested. `UpdateCertificateOptions` refuses a different value with `ValidationException` ("Export option for certificates cannot be updated"), as the model states, and accepts the value the certificate already carries.
- **In use:** `DescribeCertificate` lists under `InUseBy` the CloudFront distribution of each Cognito custom domain that uses the certificate, each CloudFront distribution whose `ViewerCertificate.ACMCertificateArn` names it, each CloudFront distribution tenant whose managed certificate it is, each ELBv2 or Classic load balancer whose listener serves it, each API Gateway custom domain name (REST or HTTP/WebSocket) whose `certificateArn` or `regionalCertificateArn` names it, and each Amplify domain association with it as its `CUSTOM` certificate, by the ARN of the association. `DeleteCertificate` refuses with `ResourceInUseException` while that list is not empty. On AWS the certificate is bound to a CloudFront distribution or load balancer that API Gateway owns for the domain, and the ARN `InUseBy` reports for it has not been measured; Floci lists the domain name's own ARN (`arn:aws:apigateway:<region>::/domainnames/<name>`), which names what has to be deleted to release the certificate.
- **In use by a service outside Floci:** A service that Floci does not emulate, or a stand-in for one, can hold a certificate as a real one would. Set `FLOCI_SERVICES_ACM_IN_USE_BY_TAG_PREFIX` (`floci.services.acm.in-use-by-tag-prefix`) to a prefix of your choice, for example `example:in-use-by:`. A tag of a certificate whose key begins with it names one user, by its value: `DescribeCertificate` lists that value under `InUseBy` after the users that Floci knows, `DeleteCertificate` refuses with `ResourceInUseException` until the tag is removed, and no operation lists the tag itself. `AddTagsToCertificate` and `RemoveTagsFromCertificate` set and remove it. Policies see it as any other tag: a caller needs `acm:AddTagsToCertificate` and `acm:RemoveTagsFromCertificate` for its key, and a condition on `aws:ResourceTag` reads it. AWS has no such tags. The setting is Floci's own and unset by default.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_ACM_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_SERVICES_ACM_VALIDATION_WAIT_SECONDS` | `0` | Seconds to wait before transitioning a certificate from `PENDING_VALIDATION` to `ISSUED` (0 = immediate, `-1` = never, as on AWS) |
| `FLOCI_SERVICES_ACM_IN_USE_BY_TAG_PREFIX` | _(none)_ | Prefix of certificate tags that each name a user of the certificate, for a service that Floci does not emulate. See the notes above |

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Request a certificate
CERT_ARN=$(aws acm request-certificate \
  --domain-name "example.com" \
  --subject-alternative-names "www.example.com" "*.example.com" \
  --validation-method DNS \
  --query CertificateArn --output text \
  --endpoint-url $AWS_ENDPOINT_URL)

# Describe the certificate
aws acm describe-certificate \
  --certificate-arn $CERT_ARN \
  --endpoint-url $AWS_ENDPOINT_URL

# Get certificate in PEM format
aws acm get-certificate \
  --certificate-arn $CERT_ARN \
  --endpoint-url $AWS_ENDPOINT_URL

# List all certificates
aws acm list-certificates \
  --endpoint-url $AWS_ENDPOINT_URL

# List only issued certificates
aws acm list-certificates \
  --certificate-statuses ISSUED \
  --endpoint-url $AWS_ENDPOINT_URL

# Add tags
aws acm add-tags-to-certificate \
  --certificate-arn $CERT_ARN \
  --tags Key=Environment,Value=Production Key=Project,Value=Demo \
  --endpoint-url $AWS_ENDPOINT_URL

# List tags
aws acm list-tags-for-certificate \
  --certificate-arn $CERT_ARN \
  --endpoint-url $AWS_ENDPOINT_URL

# Request a private certificate (exportable)
PRIVATE_ARN=$(aws acm request-certificate \
  --domain-name "internal.example.com" \
  --certificate-authority-arn "arn:aws:acm-pca:us-east-1:123456789012:certificate-authority/12345678-1234-1234-1234-123456789012" \
  --query CertificateArn --output text \
  --endpoint-url $AWS_ENDPOINT_URL)

# Export private certificate (passphrase must be base64-encoded, min 4 chars)
PASSPHRASE=$(echo -n "mypassphrase123" | base64)
aws acm export-certificate \
  --certificate-arn $PRIVATE_ARN \
  --passphrase $PASSPHRASE \
  --endpoint-url $AWS_ENDPOINT_URL

# Delete a certificate
aws acm delete-certificate \
  --certificate-arn $CERT_ARN \
  --endpoint-url $AWS_ENDPOINT_URL
```

## SDK Example (Java)

```java
AcmClient acm = AcmClient.builder()
    .endpointOverride(URI.create("http://localhost:4566"))
    .region(Region.US_EAST_1)
    .credentialsProvider(StaticCredentialsProvider.create(
        AwsBasicCredentials.create("test", "test")))
    .build();

// Request a certificate
RequestCertificateResponse response = acm.requestCertificate(req -> req
    .domainName("example.com")
    .subjectAlternativeNames("www.example.com", "*.example.com")
    .validationMethod(ValidationMethod.DNS));

String certArn = response.certificateArn();

// Describe the certificate
DescribeCertificateResponse desc = acm.describeCertificate(req -> req
    .certificateArn(certArn));

System.out.println("Status: " + desc.certificate().status());
```
