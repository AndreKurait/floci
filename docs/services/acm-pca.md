# AWS Private CA

Floci supports root and subordinate certificate authority lifecycles through the
AWS Private CA JSON 1.1 API, and its Smithy RPC v2 CBOR form at
`POST /service/ACMPrivateCA/operation/<Action>`, which the service model lists first.
Certificate authorities have actual RSA keys, signed PKCS#10 certificate signing
requests, and X.509 certificates. Issued certificates verify
against their issuing authority; responses do not expose the authority's private
key.

## Bootstrap and issuance

1. Call `CreateCertificateAuthority` with type `ROOT`, key algorithm `RSA_2048`,
   signing algorithm `SHA256WITHRSA`, and a subject.
2. Retrieve the CSR with `GetCertificateAuthorityCsr`.
3. Submit that CSR to `IssueCertificate` on the same authority, using
   `arn:aws:acm-pca:::template/RootCACertificate/V1` and the requested validity.
   Use the corresponding ARN partition in China or GovCloud.
4. Retrieve the signed root using `GetCertificate` and activate the authority with
   `ImportCertificateAuthorityCertificate`. A root import omits `CertificateChain`.
5. Submit a client-generated RSA CSR to the active authority. The default
   `EndEntityCertificate/V1` template copies the CSR subject and subject alternative
   names and issues a certificate for TLS server and client authentication.
   `GetCertificate` returns the certificate and its root chain.

## Subordinate authorities

1. Call `CreateCertificateAuthority` with type `SUBORDINATE` and retrieve its CSR with
   `GetCertificateAuthorityCsr`.
2. Submit that CSR to `IssueCertificate` on an active issuing authority with
   `arn:aws:acm-pca:::template/SubordinateCACertificate_PathLen0/V1` (or `PathLen1/V1`
   to `PathLen3/V1`). The certificate is a CA certificate with that path length,
   `keyCertSign` and `cRLSign` usage and no extended key usage.
3. Retrieve it with `GetCertificate`, which also returns the issuer's chain, and
   activate the subordinate with `ImportCertificateAuthorityCertificate`, passing
   that chain as `CertificateChain`.

A subordinate import requires `CertificateChain`. The chain lists the issuer first and
ends with a self-signed root, and it must validate the imported certificate (PKIX,
without revocation checks) at import time. The imported certificate is held to the
same CSR, validity and CA profile checks as a root import.
`GetCertificateAuthorityCertificate` returns a subordinate's chain, and every certificate
a subordinate issues is returned with the subordinate's certificate followed by that
chain. `IssueCertificate` refuses a `SubordinateCACertificate_PathLen` template whose
path length is not less than the path length of the issuer's own certificate with
`InvalidArgsException`; a root certificate has no path length and allows any.

CSRs must prove possession of their private key and contain a subject or subject
alternative name. End-entity CSRs may use RSA 2048, 3072 or 4096 bit keys. Issuance
uses SHA-256 with RSA and checks that the requested expiration does not exceed the
authority certificate's expiration. Validity supports `DAYS`, `MONTHS`, `YEARS` and
`ABSOLUTE`; an optional `ValidityNotBefore` supports `ABSOLUTE`. The default start
time is one hour before issuance.

The two supported base templates ignore `ApiPassthrough`, including supplied
subject, subject alternative names, key usage and extended key usage. The subject
and alternative names come from the CSR; key usage and extended key usage come
from the template. Other CSR extension requests are ignored. Template variants
named `APIPassthrough` or `APICSRPassthrough` are not supported.

Root import verifies the CSR key and subject, self-signature, current validity,
critical CA basic constraints and `keyCertSign` usage before changing state.
Imported name or policy constraints, extended key usage and critical extensions
outside basic constraints, key usage and subject alternative names are rejected.
An active authority takes a reissued certificate in the same way: issue a new one for its
CSR, a root's with the root template on the authority itself, and import it. The key pair
stays, and the certificates it signed stay valid, as they name their issuer by its key. A disabled
authority takes none.

## Tags

`CreateCertificateAuthority` accepts `Tags`, and `TagCertificateAuthority`,
`UntagCertificateAuthority` and `ListTags` manage them. An authority has at most 50
tags. Keys are 1 to 128 characters and values at most 256, made of letters, spaces,
digits and `_.:/=+-@`. Keys starting with `aws:` or `floci:` are rejected with
`InvalidTagException`. `UntagCertificateAuthority` removes a tag given with a value
only while the tag has that value. `ListTags` returns tags in key order and pages
with `MaxResults` and `NextToken`.

`CreateCertificateAuthority` also accepts Floci's reserved `floci:override-id` tag,
as KMS `CreateKey` does. Its value, a lowercase UUID, becomes the id in the new
authority's ARN, so a script can create an authority at a known ARN. The tag is not
stored, an id already held in the account and Region is refused with
`InvalidArgsException`, and `TagCertificateAuthority` refuses it like any other
`floci:` key.

## State and ownership

New authorities start in `PENDING_CERTIFICATE`. Successful import makes them
`ACTIVE`; `UpdateCertificateAuthority` can disable or reactivate them. Disabled
authorities cannot issue certificates. An expired authority is reported as
`EXPIRED`.

Disable an active authority before deleting it. `DeleteCertificateAuthority`
retains it in `DELETED` state for 7 to 30 days, defaulting to 30.
`DescribeCertificateAuthority` reports `RestorableUntil`.
`RestoreCertificateAuthority` restores an imported authority as `DISABLED`, or
an authority without an imported certificate as `PENDING_CERTIFICATE`. Keys,
issued certificates and creation metadata survive restoration. Expired deletion
state is removed when it is next accessed. Deletion does not immediately revoke
previously issued certificates.

Authorities and their issued certificates are isolated by account and Region,
with partition-correct ARNs. `ListCertificateAuthorities` supports `SELF` ownership
and scoped pagination. Create and issue idempotency tokens last five minutes.
IAM checks support action and CA-ARN resource grants and denies. Issuance supplies
the `acm-pca:TemplateArn` condition key, including the default end-entity template
when the request omits it, and the
[X.509 certificate condition keys](https://docs.aws.amazon.com/privateca/latest/userguide/certguard-condition-keys.html)
(`acm-pca:x509*`), which describe the certificate the request asks for: its subject,
subject alternative names, public key, signature, validity, key usage, extended key
usage and basic constraints. `acm-pca:x509Key/curve` and `acm-pca:x509Key/namedCurve`
never have a value, as only RSA keys are certified. A subject alternative name that
is blank, holds a control character or is not in ASCII, or an IP address of neither 4
nor 16 bytes, is refused with `MalformedCSRException`, as AWS refuses it.
Durable storage preserves signing keys and certificate state across restarts.
Signing keys are stored in the emulator's local storage file; this is not an HSM
or a production certificate authority.

## Supported operations

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateCertificateAuthority` | - |
| `DescribeCertificateAuthority` | - |
| `GetCertificateAuthorityCsr` | - |
| `IssueCertificate` | - |
| `GetCertificate` | - |
| `ImportCertificateAuthorityCertificate` | - |
| `GetCertificateAuthorityCertificate` | - |
| `UpdateCertificateAuthority` | - |
| `DeleteCertificateAuthority` | - |
| `RestoreCertificateAuthority` | - |
| `ListCertificateAuthorities` | - |
| `TagCertificateAuthority` | - |
| `UntagCertificateAuthority` | - |
| `ListTags` | - |
| `CreatePermission` | Grants `acm.amazonaws.com` actions on an authority; one permission per principal and source account |
| `ListPermissions` | - |
| `DeletePermission` | - |
<!-- floci:actions:end -->

## CloudFormation

`AWS::ACMPCA::CertificateAuthority` creates an authority from its properties as
`CreateCertificateAuthority` does, so it starts in `PENDING_CERTIFICATE`. `Ref` and
`Fn::GetAtt` `Arn` return its ARN, and `Fn::GetAtt` `CertificateSigningRequest` its
CSR. `Tags` and `RevocationConfiguration` update in place; a change to any other
property replaces the authority. The reserved `floci:override-id` tag sets the authority's
id here too. The template may keep it: an update that keeps the authority cannot change it,
and one that replaces the authority has to, as the old one still holds its id. Deleting the resource disables an `ACTIVE`
authority, then deletes it. `AWS::ACMPCA::Permission` grants the ACM service principal
actions on an authority through `CreatePermission`; every property is create-only, so a
change replaces the permission, and a change that keeps its authority, principal and source
account is refused as on AWS (the update rolls back and the permission keeps its actions).
A permission is recorded and listed but nothing consults it: Floci's certificate renewal is
not gated by it, and `ListPermissions` accepts `MaxResults` and `NextToken` without paging.
Deleting an authority for good removes its permissions.

`AWS::ACMPCA::Certificate` issues a certificate as `IssueCertificate` does, and returns its
`Arn` and `Certificate`. A change to any property issues another one. Certificates stay when
the resource is deleted. `AWS::ACMPCA::CertificateAuthorityActivation` imports an
authority's certificate and sets its `Status`; `Ref` returns the authority's ARN and
`Fn::GetAtt` `CompleteCertificateChain` the certificate followed by its chain. Both change in
place, but an authority that stays `DISABLED` takes no other certificate. Deleting the
resource disables the authority. With IAM enforcement on, a stack needs
`acm-pca:IssueCertificate` and `acm-pca:GetCertificate` for a certificate, and
`acm-pca:ImportCertificateAuthorityCertificate` and `acm-pca:UpdateCertificateAuthority` for
an activation, on the authority they name.

## Configuration

```yaml
floci:
  services:
    acm-pca:
      enabled: true
  storage:
    services:
      acm-pca:
        mode: memory
        flush-interval-ms: 5000
```

## Scope

Supported subjects contain `Country`, `State`, `Locality`, `Organization`,
`OrganizationalUnit`, `CommonName` or `SerialNumber`. Name limits count Unicode
scalar values. Each supplied name must be nonempty and valid for its X.509 name
type. Usage mode is `GENERAL_PURPOSE`. A `ServiceAffiliation`, and the
`SERVICE_AFFILIATED` mode it goes with, are refused, also in a stack: on AWS only the
affiliated service issues from such an authority, and Floci has no service that does.
Revocation configuration can omit CRL and OCSP settings or explicitly disable them. `KeyStorageSecurityStandard` accepts
`FIPS_140_2_LEVEL_2_OR_HIGHER`, `FIPS_140_2_LEVEL_3_OR_HIGHER` (the default) and
`CCPC_LEVEL_1_OR_HIGHER`; the value is recorded and described, and the key is kept
in local storage whatever it says.

Other signing algorithms, custom CA CSR configuration, other templates, short-lived
usage, sharing and resource policies, revocation, CRL/OCSP delivery and audit
reports are not supported. Unsupported options are rejected before issuing or
activating a certificate. `END_DATE` validity is not supported.

This service does not provision certificate pools, renew certificates or integrate
with an external certificate broker. ACM's `RequestCertificate` with the
`CertificateAuthorityArn` of an authority held here issues the private certificate
from it when it is `ACTIVE`, and fails it with `PCA_INVALID_STATE` otherwise; see
[ACM](acm.md). The AWS Private CA API is exposed through JSON 1.1; Smithy RPC v2
CBOR is not supported.
