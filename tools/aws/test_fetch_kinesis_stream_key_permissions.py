"""Tests for fetch_kinesis_stream_key_permissions.py: what AWS's Amazon Kinesis Data Streams pages say a producer to and a consumer
of an encrypted stream need of AWS KMS."""
import pytest

import fetch_kinesis_stream_key_permissions as f

PRODUCER_POLICY = """<pre class="programlisting"><code class="JSON ">{
  "Version":"2012-10-17",
  "Statement": [
    {"Effect": "Allow", "Action": ["kms:GenerateDataKey"],
     "Resource": "arn:aws:kms:us-west-2:123456789012:key/1234abcd-12ab-34cd-56ef-1234567890ab"},
    {"Effect": "Allow", "Action": ["kinesis:PutRecord", "kinesis:PutRecords"],
     "Resource": "arn:aws:kinesis:*:123456789012:MyStream"}
  ]
}</code></pre>"""
CONSUMER_POLICY = """<pre class="programlisting"><code class="JSON ">{
  "Version":"2012-10-17",
  "Statement": [
    {"Effect": "Allow", "Action": ["kms:Decrypt"],
     "Resource": "arn:aws:kms:us-west-2:123456789012:key/1234abcd-12ab-34cd-56ef-1234567890ab"},
    {"Effect": "Allow", "Action": ["kinesis:GetRecords", "kinesis:DescribeStream"],
     "Resource": "arn:aws:kinesis:*:123456789012:MyStream"}
  ]
}</code></pre>"""
GUIDE = f"""<div id="main-col-body">
<div class="awsdocs-note"><div class="awsdocs-note-text"><p>The use of the default service key for encryption does not require application of
custom IAM permissions.</p></div></div>
<p>Kinesis Data Streams uses the stream ARN as the encryption context in all AWS KMS calls.</p>
<pre class="programlisting"><code class="JSON ">"encryptionContext": <span>{{</span>
    "aws:kinesis:arn": "arn:aws:kinesis:<code class="replaceable">region</code>:<code class="replaceable">account-id</code>:stream/<code class="replaceable">stream-name</code>"
}}</code></pre>
<p>To limit the use of your KMS key to requests from Kinesis Data Streams for a specific stream, use the
<code class="code">kms:EncryptionContext:aws:kinesis:arn</code> condition key in the KMS key policy or IAM policy.</p>
<p>Your Kinesis stream producers must have the <code class="code">kms:GenerateDataKey</code> permission.</p>
{PRODUCER_POLICY}
<p>Your Kinesis stream consumers must have the <code class="code">kms:Decrypt</code> permission.</p>
{CONSUMER_POLICY}
<p>Amazon Managed Service for Apache Flink and AWS Lambda use roles to consume Kinesis streams. Make sure to add the
<code class="code">kms:Decrypt</code> permission to the roles that these consumers use.</p>
</div>"""
ALIAS = """<p>You can also use a master key owned by Kinesis Data Streams by specifying the alias aws/kinesis .</p>"""


def error(name: str, status: int = 400) -> str:
    """One error as the API pages give it: a term, its description and the `message` member before its status."""
    return (f'<dt><span class="term"><b>{name}</b></span></dt><dd><p>{name} text.</p><div class="variablelist"><dl>'
            f'<dt><span class="term"><b>message</b></span></dt><dd><p>A message.</p></dd></dl></div>'
            f'<p>HTTP Status Code: {status}</p></dd>')


def api_page(statuses: dict[str, int] | None = None, extra: str = "") -> str:
    """An API page listing an error that is not about AWS KMS and the six that are, each name with `Exception` but one,
    each with its status in `statuses` (400 unless given); `extra` is a paragraph of the page's own."""
    names = ("KMSAccessDenied", "KMSDisabled", "KMSInvalidState", "KMSNotFound", "KMSThrottling")
    statuses = statuses or {}
    return ('<div id="main-col-body">' + extra + "<dl>" + error("InvalidArgumentException")
            + "".join(error(name + "Exception", statuses.get(name, 400)) for name in names)
            + error("KMSOptInRequired", statuses.get("KMSOptInRequired", 400)) + "</dl></div>")


def stream_page() -> str:
    """SubscribeToShard's page: the errors its event stream names in its response syntax."""
    names = ("KMSAccessDeniedException", "KMSDisabledException", "KMSInvalidStateException", "KMSNotFoundException",
             "KMSOptInRequired", "KMSThrottlingException")
    return ('<div id="main-col-body"><pre>"EventStream": {' + ",".join(
        f'"<a href="./API_Event.html#{name}">{name}</a>": {{}}' for name in names) + "}</pre></div>")


PAGES = {f.GUIDE: GUIDE, f.START_ENCRYPTION: api_page(extra=ALIAS), f.SUBSCRIBE: stream_page(),
         **{f.API.format(operation=operation): api_page() for operation in ("PutRecord", "PutRecords", "GetRecords")}}


def test_what_a_producer_needs_is_read() -> None:
    producer = f.producer(GUIDE)
    assert producer["needed"] == ["kms:GenerateDataKey"]
    assert producer["example"] == {"actions": ["kms:GenerateDataKey"],
                                   "alsoAllows": ["kinesis:PutRecord", "kinesis:PutRecords"]}


def test_what_a_consumer_needs_and_the_consumers_that_use_a_role_are_read() -> None:
    consumer = f.consumer(GUIDE)
    assert consumer["needed"] == ["kms:Decrypt"]
    assert consumer["example"] == {"actions": ["kms:Decrypt"],
                                   "alsoAllows": ["kinesis:GetRecords", "kinesis:DescribeStream"]}
    assert consumer["roles"]["consumers"] == ["Amazon Managed Service for Apache Flink", "AWS Lambda"]


def test_a_guide_in_another_wording_or_without_its_examples_is_refused() -> None:
    with pytest.raises(ValueError, match="what a producer needs of AWS KMS"):
        f.producer(GUIDE.replace("producers must have", "producers should have"))
    with pytest.raises(ValueError, match="one example policy allowing a producer"):
        f.producer(GUIDE.replace('"kms:GenerateDataKey"]', '"kms:Encrypt"]'))
    with pytest.raises(ValueError, match="one example policy allowing a producer"):
        f.producer(GUIDE.replace('"kinesis:PutRecord", "kinesis:PutRecords"', '"s3:PutObject"'))
    with pytest.raises(ValueError, match="what a consumer needs of AWS KMS"):
        f.consumer(GUIDE.replace("consumers must have", "consumers should have"))
    with pytest.raises(ValueError, match="which consumers use a role"):
        f.consumer(GUIDE.replace("use roles to consume", "use users to consume"))
    with pytest.raises(ValueError, match="one example policy allowing a consumer"):
        f.consumer(GUIDE.replace('"kms:Decrypt"]', '"kms:Encrypt"]'))


def test_a_role_that_needs_other_than_the_consumer_is_refused() -> None:
    with pytest.raises(ValueError, match="other actions than the consumer's own"):
        f.consumer(GUIDE.replace('<code class="code">kms:Decrypt</code> permission to the roles',
                                 '<code class="code">kms:Encrypt</code> permission to the roles'))


def test_the_encryption_context_and_its_condition_key_are_read() -> None:
    context = f.encryption_context(GUIDE)
    assert context["key"] == "aws:kinesis:arn"
    assert context["conditionKey"] == "kms:EncryptionContext:aws:kinesis:arn"
    with pytest.raises(ValueError, match="the stream ARN is the encryption context"):
        f.encryption_context(GUIDE.replace("uses the stream ARN as", "uses the stream name as"))
    with pytest.raises(ValueError, match="one encryption context key"):
        f.encryption_context(GUIDE.replace('"aws:kinesis:arn": "arn:aws:kinesis:', '"aws:kinesis:name": "arn:aws:kinesis:'))
    with pytest.raises(ValueError, match="condition key that matches"):
        f.encryption_context(GUIDE.replace("kms:EncryptionContext:aws:kinesis:arn", "kms:EncryptionContext:aws:other"))


def test_the_default_key_and_its_alias_are_read() -> None:
    assert f.default_key(GUIDE).startswith("The use of the default service key")
    assert f.managed_alias(PAGES[f.START_ENCRYPTION]) == "alias/aws/kinesis"
    with pytest.raises(ValueError, match="default service key needs no custom IAM"):
        f.default_key(GUIDE.replace("does not require application", "requires application"))
    with pytest.raises(ValueError, match="no longer names the alias"):
        f.managed_alias(PAGES[f.START_ENCRYPTION].replace("aws/kinesis", "aws/other"))


def test_the_errors_of_each_operation_are_read() -> None:
    said = f.errors(PAGES)
    assert sorted(said["PutRecord"]) == sorted(f.KMS_ERROR_NAMES)
    assert said["GetRecords"]["KMSAccessDenied"]["httpStatus"] == 400
    assert said["StartStreamEncryption"]["KMSOptInRequired"]["httpStatus"] == 400
    assert said["SubscribeToShard"] == {"eventStream": sorted(f.KMS_ERROR_NAMES)}


def test_errors_that_disagree_or_are_missing_are_refused() -> None:
    put = f.API.format(operation="PutRecord")
    with pytest.raises(ValueError, match="lists the AWS KMS errors"):
        f.errors({**PAGES, put: api_page().replace("KMSThrottlingException", "ThrottlingException")})
    with pytest.raises(ValueError, match="different HTTP statuses"):
        f.errors({**PAGES, put: api_page({"KMSOptInRequired": 403})})
    with pytest.raises(ValueError, match="a description and an HTTP status"):
        f.errors({**PAGES, put: api_page().replace("HTTP Status Code: 400", "Status 400")})
    with pytest.raises(ValueError, match="names the AWS KMS errors"):
        f.errors({**PAGES, f.SUBSCRIBE: stream_page().replace("KMSNotFoundException", "NotFoundException")})


def test_a_page_that_no_longer_says_something_is_stale() -> None:
    built = f.build(PAGES)
    assert f.stale(built, PAGES) is False
    changed = {**PAGES, f.GUIDE: GUIDE.replace("kinesis:DescribeStream", "kinesis:ListShards")}
    assert f.stale(built, changed) is True
