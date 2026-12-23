"""Expanded inventories cannot spend their allowances on syntax the fork already forbids."""
from collections import Counter

import partition_literals as p


def scan(tmp_path, code):
    source = tmp_path / "a/A.java"
    source.parent.mkdir()
    source.write_text(code)
    return p.collect_findings(tmp_path, [])


def test_expanded_regex_budget_retains_the_original_zero_dialect_guard(tmp_path):
    findings = scan(tmp_path, 'class A { Pattern p = Pattern.compile("arn:aws[a-z-]*:s3:"); }')
    problems = p.check(findings, Counter({("arn-regex", "a/A.java"): 1}))
    assert any("arn-regex-dialect" in problem for problem in problems), problems


def test_expanded_split_budget_retains_the_original_zero_named_split_guard(tmp_path):
    findings = scan(tmp_path, 'class A { String[] fields = roleArn.split(":", 6); }')
    problems = p.check(findings, Counter({("arn-split", "a/A.java"): 1}))
    assert any("arn-split-original" in problem for problem in problems), problems
