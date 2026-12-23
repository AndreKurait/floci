import json

import pytest

import fetch_lambda_sqs_mapping_permissions as f

SENTENCE = ("The AWSLambdaSQSQueueExecutionRole AWS managed policy includes the permissions that Lambda needs to read "
            "from your Amazon SQS queue.")

SQS_PAGE = """<div id="main-col-body">
<h2 id="events-sqs-queueconfig">Configuring a queue to use with Lambda</h2>
<p>The AWSLambdaBasicExecutionRole AWS managed policy includes the permissions that Lambda needs to read from your
   Amazon CloudWatch log.</p>
<h2 id="events-sqs-permissions">Setting up Lambda execution role permissions</h2>
<p>The <a href="https://docs.aws.amazon.com/aws-managed-policy/latest/reference/AWSLambdaSQSQueueExecutionRole.html">
   AWSLambdaSQSQueueExecutionRole</a> AWS managed policy includes the permissions that Lambda needs to read
   from your Amazon SQS queue. You can add this managed policy to your function's
   <a href="./lambda-intro-execution-role.html">execution role</a>.</p>
<p>Optionally, if you're using an encrypted queue, you also need to add the following permission to your execution
   role:</p>
<h2 id="events-sqs-eventsource">Creating an SQS event source mapping</h2>
</div>"""
KINESIS_PAGE = """<p>Before you create an event source mapping, you need to give your Lambda function permission to read
   from a Kinesis data stream. Lambda needs the following permissions to manage resources related to your Kinesis data
   stream:</p>
<div class="itemizedlist"><ul class="itemizedlist">
<li><p><a href="https://docs.aws.amazon.com/API_GetRecords.html">kinesis:GetRecords</a></p></li>
<li><p><a href="https://docs.aws.amazon.com/API_ListShards.html">kinesis:ListShards</a></p></li></ul></div>
<p>The AWS managed policy <a href="https://docs.aws.amazon.com/AWSLambdaKinesisExecutionRole.html">
   AWSLambdaKinesisExecutionRole</a> includes these permissions. Add this managed policy to your function.</p>
<p>You don't need the <code>kinesis:ListStreams</code> permission.</p>"""
DYNAMODB_PAGE = """<p>To configure your function to read from DynamoDB Streams, attach the
   <a href="https://docs.aws.amazon.com/AWSLambdaDynamoDBExecutionRole.html">AWSLambdaDynamoDBExecutionRole</a> AWS
   managed policy to your execution role.</p>
<li><p>In the search field, enter <code>AWSLambdaDynamoDBExecutionRole</code>. Add this policy to your execution role.
   This is an AWS managed policy that contains the permissions your function needs to read from the DynamoDB stream.
   For more information about this policy, see AWSLambdaDynamoDBExecutionRole.</p></li>"""
ROLE_PAGES = {f.SQS_PAGE: SQS_PAGE, f.KINESIS_PAGE: KINESIS_PAGE, f.DYNAMODB_PAGE: DYNAMODB_PAGE}

INTRODUCTION = "<p>Your execution role must have permissions for the destination:</p>"
QUEUE_ITEM = """<li class="listitem">
<p><b>For an SQS destination:</b> <a href="https://docs.aws.amazon.com/API_SendMessage.html">sqs:SendMessage</a></p>
</li>"""
BUCKET_ITEM = """<li class="listitem">
<p><b>For an S3 destination:</b> <a href="https://docs.aws.amazon.com/API_PutObject.html"> s3:PutObject</a> and
   <a href="https://docs.aws.amazon.com/ListObjectsV2.html">s3:ListBucket</a></p>
</li>"""
DESTINATION_PAGE = f"""<h2 id="on-failure-destination-console">Configuring destinations for failed invocations</h2>
<ul><li><p>For an SNS destination: sns:Subscribe</p></li></ul>
{INTRODUCTION}
<div class="itemizedlist">
<ul class="itemizedlist">{QUEUE_ITEM}{BUCKET_ITEM}</ul></div>
<p>If you've enabled encryption with your own KMS key for an S3 destination, your function's execution role must also
   have permission to call kms:GenerateDataKey.</p>
<ul><li><p>For an SNS destination: sns:Publish</p></li></ul>"""


def pages(kinesis: str = DESTINATION_PAGE, dynamodb: str = DESTINATION_PAGE, **changed: str) -> dict[str, str]:
    """The pages, by URL, with those of the execution roles `changed` gives by the name of its constant."""
    return {**ROLE_PAGES, **{getattr(f, name): page for name, page in changed.items()},
            **dict(zip(f.DESTINATION_PAGES, (kinesis, dynamodb), strict=True))}


def test_copies_the_sentences_naming_each_policy_with_the_policy_service_and_resource_it_reads():
    document = f.build(pages().__getitem__)
    assert document["executionRoles"] == [
        {"page": f.SQS_PAGE, "sentence": SENTENCE, "policy": "AWSLambdaSQSQueueExecutionRole",
         "service": "Amazon SQS", "resource": "queue"},
        {"page": f.KINESIS_PAGE, "sentence": "Lambda needs the following permissions to manage resources related to "
                                             "your Kinesis data stream: kinesis:GetRecords kinesis:ListShards The AWS "
                                             "managed policy AWSLambdaKinesisExecutionRole includes these permissions.",
         "policy": "AWSLambdaKinesisExecutionRole", "service": "Kinesis", "resource": "stream"},
        {"page": f.DYNAMODB_PAGE, "sentence": "In the search field, enter AWSLambdaDynamoDBExecutionRole. Add this "
                                              "policy to your execution role. This is an AWS managed policy that "
                                              "contains the permissions your function needs to read from the DynamoDB "
                                              "stream.",
         "policy": "AWSLambdaDynamoDBExecutionRole", "service": "DynamoDB", "resource": "stream"}]
    assert not f.stale(document, pages())
    assert f.stale(document, pages(SQS_PAGE=SQS_PAGE.replace("AWSLambdaSQSQueueExecutionRole</a>",
                                                             "AWSLambdaSQSRole</a>")))
    assert f.stale(document, pages(KINESIS_PAGE=KINESIS_PAGE.replace("kinesis:ListShards", "kinesis:DescribeStream")))


@pytest.mark.parametrize(("url", "page"), [
    # The sentence is worded otherwise, or names no resource.
    (f.SQS_PAGE, SQS_PAGE.replace("includes the permissions that Lambda needs", "has what Lambda needs")),
    (f.SQS_PAGE, SQS_PAGE.replace("Amazon SQS queue.", "Amazon SQS.")),
    (f.KINESIS_PAGE, KINESIS_PAGE.replace("includes these permissions", "includes most of these permissions")),
    (f.KINESIS_PAGE, KINESIS_PAGE.replace("kinesis:ListShards", "to list shards")),
    (f.DYNAMODB_PAGE, DYNAMODB_PAGE.replace("the permissions your function needs", "permissions")),
    # The page names a policy twice.
    (f.SQS_PAGE, SQS_PAGE.replace("<p>Optionally", f"<p>{SENTENCE}</p><p>Optionally")),
    (f.DYNAMODB_PAGE, DYNAMODB_PAGE + DYNAMODB_PAGE),
])
def test_refuses_a_page_that_does_not_name_one_policy(url, page):
    with pytest.raises(ValueError, match="names the managed policy of the execution role"):
        f.read_role(url, page)


def test_the_vendored_file_names_the_policy_of_each_source():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert {role["policy"]: role["resource"] for role in vendored["executionRoles"]} == {
        "AWSLambdaSQSQueueExecutionRole": "queue", "AWSLambdaKinesisExecutionRole": "stream",
        "AWSLambdaDynamoDBExecutionRole": "stream"}


def test_copies_each_item_of_the_list_under_its_sentence_with_its_destination_and_actions():
    document = f.build(pages().__getitem__)
    assert document["destinations"] == [
        {"text": "For an SQS destination: sqs:SendMessage", "destination": "SQS", "actions": ["sqs:SendMessage"]},
        {"text": "For an S3 destination: s3:PutObject and s3:ListBucket", "destination": "S3",
         "actions": ["s3:PutObject", "s3:ListBucket"]}]
    assert not f.stale(document, pages())
    changed = DESTINATION_PAGE.replace("s3:ListBucket", "s3:GetBucketLocation")
    assert f.stale(document, pages(kinesis=changed, dynamodb=changed))


@pytest.mark.parametrize("page", [
    DESTINATION_PAGE.replace("must have permissions for the destination:", "needs permissions for the destination:"),
    DESTINATION_PAGE + DESTINATION_PAGE,
])
def test_refuses_a_page_that_does_not_give_one_destination_list(page):
    with pytest.raises(ValueError, match="times, not once: its layout changed"):
        f.build(pages(kinesis=page, dynamodb=page).__getitem__)


def test_refuses_an_empty_list():
    with pytest.raises(ValueError, match="lists no destination"):
        f.read_destinations(f.DESTINATION_PAGES[0], DESTINATION_PAGE.replace(QUEUE_ITEM + BUCKET_ITEM, ""))


@pytest.mark.parametrize("item", [
    "For an SQS destination: SendMessage",
    "For an SQS destination: sqs:SendMessage on the queue",
    "For an SQS destination:",
    "SQS: sqs:SendMessage",
])
def test_refuses_an_item_worded_otherwise(item):
    with pytest.raises(ValueError, match="its wording changed"):
        f.read_destinations(f.DESTINATION_PAGES[0], DESTINATION_PAGE.replace(QUEUE_ITEM, f"<li><p>{item}</p></li>"))


def test_refuses_pages_that_give_different_lists():
    with pytest.raises(ValueError, match="services-dynamodb-errors.html gives other permissions"):
        f.build(pages(dynamodb=DESTINATION_PAGE.replace(QUEUE_ITEM, "")).__getitem__)


def test_the_vendored_file_gives_the_actions_on_a_bucket():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert {each["destination"]: each["actions"] for each in vendored["destinations"]}["S3"] == [
        "s3:PutObject", "s3:ListBucket"]
