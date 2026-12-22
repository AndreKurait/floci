"""Tests for arn_prefix_ownership.

Run with: pytest tools/arn -q  (or: make arn-prefix-test)
"""
from __future__ import annotations

from pathlib import Path

import pytest

import arn_prefix_ownership as a

ENUM = """package x;
public enum FooResourceType implements ArnResourcePrefix {
    ALIAS("alias/"), TOPIC("topic:"), SHORT("db:");
    private final String prefix;
    FooResourceType(String prefix) { this.prefix = prefix; }
    public String prefix() { return prefix; }
}
"""


def tree(tmp_path: Path, **files: str) -> Path:
    root = tmp_path / "src/main/java"
    root.mkdir(parents=True)
    (root / "FooResourceType.java").write_text(ENUM)
    for name, body in files.items():
        (root / f"{name}.java").write_text(body)
    return root


def run(root: Path, allow: list[a.AllowRule] | None = None, computed: Path | None = None):
    return a.collect_findings(root, allow or [], computed or root / "none.tsv", repo_root=root.parents[2])


def counted(findings, category=None):
    return [(f.category, f.line) for f in findings if f.counted and (category is None or f.category == category)]


def test_owner_enum_is_inventoried_and_its_own_literals_are_not_findings(tmp_path):
    root = tree(tmp_path)
    findings, inventory = run(root)
    assert inventory["owners"] == ["FooResourceType"]
    assert findings == []


def test_prefix_literal_in_builder_resource_is_counted(tmp_path):
    root = tree(tmp_path, S='class S { void f() { regions.buildArn("kms", r, "alias/" + name); } }')
    assert counted(run(root)[0]) == [("builder-literal", 1)]


def test_builder_with_enum_prefix_is_clean(tmp_path):
    root = tree(tmp_path, S='class S { void f() { regions.buildArn("kms", r, FooResourceType.ALIAS.prefix() + name); } }')
    assert counted(run(root)[0]) == []


def test_arn_factory_and_constructor_are_builders(tmp_path):
    root = tree(tmp_path, S='class S { void f() { Arn.of("a", r, acct, "topic:" + t); new AwsArnUtils.Arn(p, "a", r, acct, "alias/x"); } }')
    assert [c for c, _ in counted(run(root)[0])] == ["builder-literal", "builder-literal"]


def test_a_stem_in_a_builder_is_counted(tmp_path):
    root = tree(tmp_path, S='class S { void f() { Arn.global(p, "a", acct, "alias"); } }')
    assert counted(run(root)[0], "builder-literal") == [("builder-literal", 1)]


def test_declaration_named_like_a_builder_is_ignored(tmp_path):
    root = tree(tmp_path, S='class S { String buildArn(String service, String region, String resource) { return "alias/"; } }')
    assert counted(run(root)[0], "builder-literal") == []


def test_constant_equal_to_owned_prefix_is_counted(tmp_path):
    root = tree(tmp_path, S='class S { private static final String ALIAS = "alias/"; }')
    assert counted(run(root)[0]) == [("prefix-constant", 1)]


def test_literal_starting_with_a_prefix_is_counted_but_not_a_mime_type_or_path(tmp_path):
    root = tree(tmp_path, S='\n'.join([
        'class S {',
        '  String a = "alias/aws/rds";',
        '  String b = "/alias/x";',
        '  String c = "alias/has space";',
        '  String d = "alias/k::v";',
        '}']))
    assert counted(run(root)[0]) == [("prefix-start-literal", 2)]


def test_short_prefixes_are_not_recognised_inside_literals(tmp_path):
    root = tree(tmp_path, S='class S { String a = "db:instance1"; }')
    assert counted(run(root)[0]) == []


def test_comments_and_text_inside_comments_are_ignored(tmp_path):
    root = tree(tmp_path, S='class S { /* "alias/a" */ // "alias/b"\n  int x; }')
    assert counted(run(root)[0]) == []


def test_escape_comment_excuses_a_line_and_needs_a_reason(tmp_path):
    root = tree(tmp_path, S='class S { String a = "alias/aws/rds"; // arn-prefix: model value\n String b = "alias/q"; // arn-prefix:\n}')
    findings = run(root)[0]
    assert [f.counted for f in findings] == [False, True]
    assert findings[0].excuse == "escape: model value"


def test_allowlist_pattern_matches_the_code_line_without_comments(tmp_path):
    root = tree(tmp_path, S='class S { String a = "alias/aws/rds"; // note\n}')
    rule = a.AllowRule(a.re.compile("alias/aws/rds"), "because")
    findings = run(root, [rule])[0]
    assert findings[0].excuse == "allowlist: because"


def test_allowlist_entry_without_reason_is_rejected(tmp_path):
    path = tmp_path / "allow.yaml"
    path.write_text("patterns:\n  - regex: x\n    reason: ''\n")
    with pytest.raises(ValueError):
        a.load_allowlist(path)


def test_computed_prefixes_extend_the_inventory_and_flag_a_missing_owner(tmp_path):
    root = tree(tmp_path, S='class S { String a = "role/admin"; }')
    computed = tmp_path / "c.tsv"
    computed.write_text("x.OtherResourceType\tROLE\tprefix\trole/\nx.OtherResourceType\tROLE\tstem\trole\n")
    findings, inventory = run(root, computed=computed)
    assert counted(findings) == [("prefix-start-literal", 1)]
    assert inventory["missingFromComputed"] == ["FooResourceType"]
    assert any("FooResourceType" in p for p in a.check(findings, inventory, a.Counter()))


def test_check_fails_on_growth_and_on_unrecorded_drop(tmp_path):
    root = tree(tmp_path, S='class S { String a = "alias/aws/rds"; }')
    findings, inventory = run(root)
    inventory["missingFromComputed"] = []
    key = ("prefix-start-literal", "src/main/java/S.java")
    assert any("counted, baseline 0" in p for p in a.check(findings, inventory, a.Counter()))
    assert a.check(findings, inventory, a.Counter({key: 1})) == []
    assert any("regenerate" in p for p in a.check(findings, inventory, a.Counter({key: 2})))


def test_baseline_round_trip_and_unknown_category(tmp_path):
    path = tmp_path / "b.tsv"
    counter = a.Counter({("builder-literal", "p/A.java"): 2})
    path.write_text(a.format_baseline(counter))
    assert a.read_baseline(path) == counter
    path.write_text("bogus\tp/A.java\t1\n")
    with pytest.raises(ValueError):
        a.read_baseline(path)


def test_prefix_cut_up_with_replace_is_a_derived_transform(tmp_path):
    root = tree(tmp_path, S="\n".join([
        "class S {",
        '  String a = FooResourceType.ALIAS.prefix().replace("/", "");',
        "  String b = FooResourceType.ALIAS.prefix()",
        '      .replace("/", "-");',
        "  String c = FooResourceType.ALIAS.stem();",
        "  String d = FooResourceType.ALIAS.prefix() + name;",
        "}"]))
    assert counted(run(root)[0]) == [("derived-transform", 2), ("derived-transform", 3)]


def test_a_literal_holding_double_slash_is_not_cut_short_before_the_allowlist_is_matched(tmp_path):
    # "s3://" is a string, not a comment: the allowlist pattern after it must still see the rest of the line.
    root = tree(tmp_path, S='class S {\n String a = "alias/x://y";\n String b = "s3://bucket" + "alias/other";\n}')
    rule = a.AllowRule(a.re.compile(r"alias/x://y"), "a url-shaped fixture")
    findings = run(root, [rule])[0]
    assert [(f.literal, f.counted) for f in findings] == [("alias/x://y", False), ("alias/other", True)]
    # And a pattern that only appears inside a trailing comment never excuses the code beside it.
    root = tree(tmp_path / "b", S='class S { String a = "alias/aws/rds"; // note: excuse-me\n}')
    assert counted(run(root, [a.AllowRule(a.re.compile("excuse-me"), "x")])[0]) == [("prefix-start-literal", 1)]


def test_the_repository_matches_its_baseline():
    findings, inventory = a.collect_findings(a.SOURCE_ROOT, a.load_allowlist(a.ALLOWLIST), a.COMPUTED)
    assert a.check(findings, inventory, a.read_baseline(a.BASELINE)) == []
