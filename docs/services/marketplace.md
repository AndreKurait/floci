# AWS Marketplace

Floci emulates AWS Marketplace APIs under the shared `aws-marketplace` SigV4 signing scope.

## Supported operations

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `BatchDescribeEntities` | Describes up to 20 catalog entities in one request |
| `CancelChangeSet` | Cancels a change set while it is preparing or applying |
| `DeleteResourcePolicy` | Deletes an entity resource policy |
| `DescribeAssessment` | Returns an assessment and control results |
| `DescribeChangeSet` | Returns change set status and change details |
| `DescribeEntity` | Returns the current entity revision |
| `GetResourcePolicy` | Returns an entity resource policy |
| `ListAssessments` | Lists Marketplace Catalog assessments |
| `ListChangeSets` | Lists change sets with pagination |
| `ListEntities` | Lists catalog entities by entity type |
| `ListTagsForResource` | Lists tags on a Marketplace Catalog resource |
| `PutResourcePolicy` | Creates or replaces an entity resource policy |
| `StartChangeSet` | Starts an idempotent Marketplace Catalog change set |
| `TagResource` | Adds or replaces tags on a Marketplace Catalog resource |
| `UntagResource` | Removes tag keys from a Marketplace Catalog resource |
| `AcceptAgreementCancellationRequest` | Accepts an agreement cancellation request |
| `AcceptAgreementPaymentRequest` | Accepts an agreement payment request |
| `AcceptAgreementRequest` | Accepts an agreement request |
| `BatchCreateBillingAdjustmentRequest` | Creates billing adjustment requests in a batch |
| `CancelAgreement` | Cancels an agreement |
| `CancelAgreementCancellationRequest` | Cancels an agreement cancellation request |
| `CancelAgreementPaymentRequest` | Cancels an agreement payment request |
| `CreateAgreementRequest` | Creates an agreement request |
| `DescribeAgreement` | Describes an agreement |
| `GetAgreementCancellationRequest` | Gets an agreement cancellation request |
| `GetAgreementEntitlements` | Gets entitlements for an agreement |
| `GetAgreementPaymentRequest` | Gets an agreement payment request |
| `GetAgreementTerms` | Gets accepted agreement terms |
| `GetBillingAdjustmentRequest` | Gets a billing adjustment request |
| `ListAgreementCancellationRequests` | Lists agreement cancellation requests |
| `ListAgreementCharges` | Lists agreement charges |
| `ListAgreementInvoiceLineItems` | Lists agreement invoice line items |
| `ListAgreementPaymentRequests` | Lists agreement payment requests |
| `ListBillingAdjustmentRequests` | Lists billing adjustment requests |
| `RejectAgreementCancellationRequest` | Rejects an agreement cancellation request |
| `RejectAgreementPaymentRequest` | Rejects an agreement payment request |
| `SearchAgreements` | Searches agreements |
| `SendAgreementCancellationRequest` | Sends an agreement cancellation request |
| `SendAgreementPaymentRequest` | Sends an agreement payment request |
| `UpdatePurchaseOrders` | Updates purchase orders for an agreement |
| `GetEntitlements` | - |
| `PutDeploymentParameter` | Creates or updates an AWS Marketplace deployment parameter |
| `GetBuyerDashboard` | Returns an embeddable AWS Marketplace buyer dashboard URL |
| `BatchMeterUsage` | Submits a batch of Marketplace usage records |
| `MeterUsage` | Submits metered usage for a Marketplace product |
| `RegisterUsage` | Registers container product usage and returns a signed token |
| `ResolveCustomer` | Resolves a Marketplace registration token to customer identity |
| `GetListing` | Returns full buyer-facing listing details |
| `GetOffer` | Returns an offer and its associated product information |
| `GetOfferSet` | Returns an offer set and its associated offers and products |
| `GetOfferTerms` | Returns the terms attached to an offer with pagination |
| `GetProduct` | Returns Marketplace product details |
| `ListFulfillmentOptions` | Lists fulfillment options available for a product |
| `ListPurchaseOptions` | Lists buyer purchase options with filtering and pagination |
| `SearchFacets` | Returns paginated facet values for matching listings |
| `SearchListings` | Searches listings with filtering, sorting, and pagination |
<!-- floci:actions:end -->

## Marketplace Catalog

Catalog change sets use AWS states (`PREPARING`, `APPLYING`, `SUCCEEDED`, and `CANCELLED`). Floci applies supported entity mutations locally when a change set is observed and persists entities, change sets, tags, resource policies, and assessments through `StorageFactory`, isolated by AWS account.

### Known deviations

- `ListEntities` rejects the `EntityTypeFilters` and `EntityTypeSort` request members with a `ValidationException`. AWS accepts these entity-type-specific filter and sort documents; Floci only supports the generic `FilterList` and `Sort` members.
- Change sets do not progress asynchronously. A change set stays in `PREPARING` until it is next observed through `DescribeChangeSet` or `ListChangeSets`, at which point Floci applies it and moves it straight to `SUCCEEDED` in the same call. The `APPLYING` state is never returned, and a change set only reaches `FAILED` when another one has stored one of its entities under another type since it started; `CancelChangeSet` only succeeds while a change set is still unobserved.
- A change whose `Type` is not the one its entity is stored with answers `ResourceNotFoundException`. AWS documents no answer for it.
- A change can name the entity an earlier change of the request makes in its `Identifier`, as `$CreateProductChange.Entity.Identifier`. Such a name in a change's details, as an offer's `ProductId`, is stored as it is.
- The Marketplace Catalog API is served only in `us-east-1`, matching the single AWS endpoint. Requests signed for any other region are rejected with a `ValidationException` instead of being routed to a regional endpoint.

## Marketplace Agreement

Agreement request acceptance persists the resulting agreement and exposes it through subsequent read and search operations. State is isolated by AWS account through `StorageFactory`.

The API is served in the regions AWS publishes an endpoint for: `us-east-1`, `us-iso-east-1`, `us-isob-east-1`, `us-isof-south-1` and `eusc-de-east-1`. Requests signed for any other region are rejected with a `ValidationException`.

### Known deviations

- Accepted agreements use a local 365-day duration instead of deriving the end time from requested terms.
- `PartyType` is validated for AWS-compatible values but does not otherwise change which locally stored agreements match.

## Marketplace Entitlement

AWS exposes this service as read-only: `GetEntitlements` is the only public operation. Floci therefore does not add a non-AWS mutation endpoint. Entitlement records are loaded from the shared `StorageFactory` backend (`marketplace-entitlements.json` in persistent mode), so tests and local environments can pre-seed AWS-shaped entitlement state while preserving account isolation.

`GetEntitlements` is served in the regions AWS publishes an endpoint for: `us-east-1`, `cn-northwest-1` and `eusc-de-east-1`. Requests signed for any other region are rejected with an `InvalidParameterException`.


## Marketplace Deployment

Deployment parameters and idempotency records are persisted through `StorageFactory` and isolated by AWS account.

## Marketplace Reporting

Marketplace Reporting validates buyer dashboard requests and returns account-scoped local embed URLs for supported dashboard identifiers.

### Known deviations

- AWS limits `GetBuyerDashboard` to an AWS Organizations management account or a delegated administrator registered for procurement insights. Floci does not currently enforce that Organizations-role prerequisite.

## Marketplace Metering

Metering records and idempotency state are persisted through `StorageFactory`, isolated by AWS account and region. `RegisterUsage` produces locally signed PS256 JWTs with an emulator-generated RSA key.

## Marketplace Discovery

Marketplace Discovery reads the shared Marketplace Catalog entity backend and exposes listing, offer, purchase-option, facet, filtering, sorting, and pagination behavior across the supported Discovery regions.

## IAM

With IAM enforcement on (`FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED`), each Catalog, Deployment, Discovery and Reporting
request is checked as the action AWS checks for its operation, on the resources it names, from the generated tables: a
change set by its catalog and id, a `StartChangeSet` on the entity each of its changes names and on the change set it
makes (`AWSMarketplace/ChangeSet/*`), an entity by its catalog and id (under the ARN the catalog minted it with, its entity
type included), a deployment configuration by its catalog, product and delivery option, a deployment parameter under the product its path gives, a listing, an offer, an offer set or a
product by its id in the `AWSMarketplace` catalog (`catalog/AWSMarketplace/listing/<id>`), and a dashboard or a resource policy's entity by the ARN the request gives. An `aws:ResourceTag`
condition reads the tags Floci holds on a catalog entity, a change set or a deployment parameter. A `StartChangeSet`
change of type `AddDeliveryOptions` passes the role each AMI source in its details names (`AmiSource.AccessRoleArn`,
"used by AWS Marketplace to access the provided AMI") to AWS Marketplace, so it also needs `iam:PassRole` on that role,
whether the change gives its details as `DetailsDocument` or as the `Details` string. A `StartChangeSet` is checked
once for each of its changes with `catalog:ChangeType` holding that change's `ChangeType`, as the Catalog API's
access control page limits the action "to one or multiple change types", so every change's type must be allowed.

A `BatchDescribeEntities` is checked as `aws-marketplace:DescribeEntity` on each entity it lists. Floci
refuses the whole request when the caller may not describe one of them; the API reference does not say whether AWS
answers the others. `SearchListings` and `SearchFacets` are checked on
`catalog/AWSMarketplace/listing/*` and `ListPurchaseOptions` on `catalog/AWSMarketplace/purchaseOption/*`, the ARNs the
Discovery API's access control page gives them, as they "do not support scoping to a single resource".

A `StartChangeSet` needs its action on both, as the Catalog API's [access control
page](https://docs.aws.amazon.com/marketplace/latest/developerguide/catalog-api-access-control.html) says: "To specify
granular, resource-level permissions with actions that create new change sets, you need to also include a ChangeSet ARN
to the list of resources."

- An entity's ARN has the change's `Type` without its version and its `Identifier` without its revision:
  `AmiProduct@1.0` with `prod-1@3` is `AWSMarketplace/AmiProduct/prod-1`.
- A change that names no entity yet, with no `Identifier` or with `@1`, is checked on every entity of its type
  (`AWSMarketplace/AmiProduct/*`). A later change of the request that names it by the change
  (`$CreateProductChange.Entity.Identifier`) needs the same.
- Each change's type must be allowed on the entity that change names, and every change's type on
  `AWSMarketplace/ChangeSet/*`.
- The `ChangeSetTags` need `aws-marketplace:TagResource` on `AWSMarketplace/ChangeSet/*`, and a change's `EntityTags`
  need it on that change's entity. An entity gets the `EntityTags` of the change that makes it. A change of an entity
  that is there already does not tag it: the guide gives those tags to entities made by the request alone.
- `aws:ResourceTag` gives the tags of an entity Floci holds. For the new change set and a new entity it gives the tags
  the request gives each, as the guide says of such a condition: it "must match both the tag on the newly created entity
  and the tag on the newly created change set". A change that names the entity an earlier change of its request makes
  has none there, so an allow that requires one refuses the request, as no AWS page says what it holds.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_MARKETPLACE_ENABLED` | `true` | Enable or disable AWS Marketplace emulation |

See the [AWS Marketplace API Reference](https://docs.aws.amazon.com/marketplace/latest/APIReference/).
