"""What the guides have the caller of an AWS Glue request on an S3 Tables catalog need is copied whole or not at all."""
import json

import pytest

import fetch_glue_s3tables_permissions as f

BOTH = ("In this approach, you need IAM permissions on both S3 Tables resources and Data Catalog objects to access "
        "resources.")
REGISTERED = ("When a registered role is configured and credential vending is enabled, S3 Tables IAM permissions are not "
              "required for the principal, as AWS Lake Formation vends credentials on behalf of the principal using the "
              "registered role.")
ROLE = ("To access tables through AWS Glue endpoints, you need to create an IAM role with permissions to AWS Glue and Lake "
        "Formation actions.")
GLUE = {"Effect": "Allow", "Action": ["glue:GetTable"], "Resource": ["arn:aws:glue:us-east-1:111122223333:catalog"]}
ACCESS = {"Effect": "Allow", "Action": ["lakeformation:GetDataAccess"], "Resource": "*"}
TRUST = [{"Effect": "Allow", "Action": "sts:AssumeRole", "Principal": {"AWS": "arn:aws:iam::111122223333:role/Admin"}}]


def example(statements):
    return ('<pre class="programlisting" data-example-id="1"><div class="code-btn-container"><div class="btn-copy-code">'
            f'<i></i></div></div><!--DEBUG: cli (json)--><code>{json.dumps({"Statement": statements})}</code></pre>')


def served(both=BOTH, registered=REGISTERED, role=ROLE, policies=((GLUE, ACCESS), TRUST)):
    return {f.FEDERATION: f'<div id="main-col-body"><p>Uses IAM. {both}</p><p>In this mode. {registered}</p></div>',
            f.ENDPOINT: f'<div id="main-col-body"><p>{role}</p>'
                        f'{"".join(example(list(each)) for each in policies)}<pre class="programlisting">aws sts</pre></div>'
            }.__getitem__


def test_copies_what_each_access_control_needs():
    built = f.build(served())
    assert built["_source"]["pages"] == [f.FEDERATION, f.ENDPOINT]
    assert built["iam"] == BOTH
    assert built["registered"] == {"sentences": [REGISTERED, ROLE], "actions": ["lakeformation:GetDataAccess"],
                                   "resources": "*"}


@pytest.mark.parametrize("changed, refusal", [
    ({"both": "You need IAM permissions on S3 Tables resources."}, "the permissions IAM access control needs"),
    ({"registered": "S3 Tables IAM permissions are always required."}, "the permissions a registered role stands for"),
    ({"role": "You need to create an IAM role."}, "the role of a client"),
    ({"policies": (TRUST,)}, "has 0 policies on AWS Glue"),
    ({"policies": ((GLUE, ACCESS), (GLUE,))}, "has 2 policies on AWS Glue"),
    ({"policies": ((GLUE,),)}, "not one that allows actions"),
    ({"policies": ((GLUE, ACCESS, ACCESS),)}, "not one that allows actions"),
    ({"policies": ((GLUE, {**ACCESS, "Effect": "Deny"}),)}, "not one that allows actions"),
    ({"policies": ((GLUE, {**ACCESS, "Action": ["lakeformation:*"]}),)}, "not one that allows actions"),
    ({"policies": ((GLUE, {**ACCESS, "Condition": {}}),)}, "not one that allows actions"),
])
def test_a_page_in_another_form_is_refused(changed, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(served(**changed))


def test_the_vendored_file_is_stale_once_a_page_says_something_else():
    vendored = f.build(served())
    assert not f.stale(vendored, *f.fetch_all(served()))
    more = {**ACCESS, "Action": ["lakeformation:GetDataAccess", "lakeformation:GetTemporaryCredentials"]}
    assert f.stale(vendored, *f.fetch_all(served(policies=((GLUE, more),))))


def test_the_vendored_file_is_what_the_script_writes():
    vendored = json.loads(f.OUTPUT.read_text())
    assert vendored["registered"]["actions"] == ["lakeformation:GetDataAccess"]
    assert vendored["_source"]["pages"] == list(f.SOURCES)
    assert set(f.FIELDS) == set(vendored) - {"_source"}
