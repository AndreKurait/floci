#!/usr/bin/env python3
"""Keep ARN resource-kind prefixes owned by their category enum.

Every ARN resource kind ("role/", "alias/", "db:") belongs to one category enum that implements
ArnResourcePrefix (or is an ArnResourcePath owner). Code that builds or recognises such a kind
reads it from that enum; a second spelling of the string in a service class is a copy that can
drift. This lexical check (no compile) inventories the owner enums and counts three kinds of
second spelling in src/main/java, gated per file against baseline.tsv:

  builder-literal      a buildArn/buildGlobalArn/Arn.of/Arn.global/new Arn resource argument
                       containing a literal that starts with an owned prefix or is an owned stem
  prefix-constant      a String constant outside the owner enums whose whole value is an owned
                       prefix (with its / or : separator)
  prefix-start-literal a string literal outside the owner enums that starts with an owned prefix
                       and continues as a resource name ("alias/aws/rds"); MIME types, paths and
                       messages are screened out, and a genuine non-ARN use is excused
  derived-transform    X.prefix().replace(...): a kind re-derived by string surgery. stem() gives the
                       kind without its separator; a kind whose prefix has a leading slash
                       ("/endpoints/") has no stem() equivalent, so those sites are baselined, not excused

An owned prefix is read from the owner enums' own sources plus computed-prefixes.tsv, the
reflection dump (DumpArnPrefixes) of the enums whose getters compute the string. The inventory check
fails when an owner enum exists in source but not in that file, so a stale dump cannot hide a
new owner.

Excuse a line with a trailing "// arn-prefix: <reason>" comment, or a regex in allowlist.yaml
(matched against the line with comments removed). Nothing here proves arbitrary dynamic paths:
prefixes carried as data (src/main/resources/aws/*.json), parsed ARNs re-minted by their stored
resource, and reflection are outside a lexical check.

    python3 tools/arn/arn_prefix_ownership.py                   # per-file audit
    python3 tools/arn/arn_prefix_ownership.py --check           # CI gate against baseline.tsv
    python3 tools/arn/arn_prefix_ownership.py --write-baseline  # regenerate baseline.tsv
"""
from __future__ import annotations

import argparse
import re
import sys
from bisect import bisect_right
from collections import Counter, defaultdict
from dataclasses import dataclass
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
SOURCE_ROOT = REPO_ROOT / "src/main/java"
TOOL_DIR = Path(__file__).resolve().parent
ALLOWLIST = TOOL_DIR / "allowlist.yaml"
BASELINE = TOOL_DIR / "baseline.tsv"
COMPUTED = TOOL_DIR / "computed-prefixes.tsv"

CATEGORIES = {
    "builder-literal": "a literal prefix or stem inside an ARN builder's resource argument",
    "prefix-constant": "a String constant outside the owner enums equal to an owned prefix",
    "prefix-start-literal": "a literal outside the owner enums that starts with an owned prefix",
    "derived-transform": "an owner enum's prefix() cut up with .replace(...) instead of read as stem() or kept whole",
}
BUILDERS = {"buildArn", "buildGlobalArn"}
MIN_PREFIX = 4  # "db:" and "es:" are too short to recognise inside a literal
ESCAPE = re.compile(r"//\s*arn-prefix\s*:\s*(\S.*)$")
OWNER_DECL = re.compile(r"\benum\s+(\w+)\s+implements\s+[^{]*\bArnResourcePrefix\b")
PATH_OWNER = re.compile(r"\benum\s+(\w+)\b")
# A name-shaped continuation: what follows a resource kind in a minted ARN.
RESOURCE_TAIL = re.compile(r"^[A-Za-z0-9_.${}*!@=,+:/-]+$")
NOT_A_RESOURCE = re.compile(r"^(?:application|text|image|video|audio|multipart|font|model)/|^[a-z]+://")

LEXER = re.compile(
    r'(?P<space>\s+)|(?P<comment>//[^\n]*|/\*[\s\S]*?\*/)'
    r'|(?P<text>"""(?:\\[\s\S]|(?!""")[\s\S])*""")|(?P<string>"(?:\\.|[^"\\\n])*")'
    r"|(?P<char>'(?:\\.|[^'\\\n])*')|(?P<id>[A-Za-z_$][\w$]*)|(?P<symbol>.)")


@dataclass(frozen=True)
class Token:
    kind: str
    text: str
    start: int
    end: int
    line: int


@dataclass(frozen=True)
class Finding:
    category: str
    path: str
    line: int
    literal: str
    source: str
    excuse: str | None = None

    @property
    def counted(self) -> bool:
        return self.excuse is None


def unquote(value: str) -> str:
    inner = value[3:-3] if value.startswith('"""') else value[1:-1]
    return re.sub(r"\\(u[0-9a-fA-F]{4}|[btnfr\"'\\]|[0-7]{1,3})", _unescape, inner)


def _unescape(match: re.Match) -> str:
    code = match[1]
    if code[0] == "u":
        return chr(int(code[1:], 16))
    if code[0].isdigit():
        return chr(int(code, 8))
    return {"b": "\b", "t": "\t", "n": "\n", "f": "\f", "r": "\r", '"': '"', "'": "'", "\\": "\\"}[code]


def lex(text: str) -> tuple[list[Token], dict[int, str], str]:
    """Tokens without comments, the arn-prefix escapes by line, and the source with each comment blanked (newlines
    kept, so lines still align): the code a line holds, for matching an allowlist pattern."""
    starts = [0]
    for line in text.split("\n"):
        starts.append(starts[-1] + len(line) + 1)
    tokens: list[Token] = []
    escapes: dict[int, str] = {}
    blanked: list[str] = []
    last = 0
    for m in LEXER.finditer(text):
        kind = m.lastgroup
        if kind == "space":
            continue
        line = bisect_right(starts, m.start())
        if kind == "comment":
            found = ESCAPE.search(m[0])
            if found:
                escapes[line] = found[1].strip()
            blanked.append(text[last:m.start()])
            blanked.append(re.sub(r"[^\n]", " ", m[0]))
            last = m.end()
            continue
        value = unquote(m[0]) if kind in ("string", "text") else m[0]
        tokens.append(Token(kind, value, m.start(), m.end(), line))
    blanked.append(text[last:])
    return tokens, escapes, "".join(blanked)


def call_arguments(tokens: list[Token], open_index: int) -> list[list[Token]]:
    stack: list[str] = []
    args: list[list[Token]] = []
    start = open_index + 1
    for j in range(open_index + 1, len(tokens)):
        t = tokens[j]
        if t.kind in ("string", "text", "char"):
            continue
        if t.text in "([{" and len(t.text) == 1:
            stack.append(t.text)
        elif t.text == ")" and not stack:
            if j > start:
                args.append(tokens[start:j])
            return args
        elif t.text in ")]}" and len(t.text) == 1:
            if stack:
                stack.pop()
        elif t.text == "," and not stack:
            args.append(tokens[start:j])
            start = j + 1
    return []


def owner_enums(source_root: Path) -> dict[str, tuple[Path, list[Token]]]:
    """Owner enums by simple name: implementing ArnResourcePrefix, or an ArnResourcePath owner."""
    owners: dict[str, tuple[Path, list[Token]]] = {}
    for java in sorted(source_root.rglob("*.java")):
        text = java.read_text(encoding="utf-8")
        if "enum " not in text:
            continue
        found = OWNER_DECL.search(text)
        name = found[1] if found else None
        if name is None and "ArnResourcePath" in text and re.search(r"\benum\s+\w+(?:ResourceType|ArnSegment)\b", text):
            name = PATH_OWNER.search(text)[1]
        if name is not None:
            owners[name] = (java, lex(text)[0])
    return owners


def enum_body_strings(tokens: list[Token]) -> list[str]:
    """String literals in the constant list of the enum (before the first ';' outside parentheses)."""
    i = next((i for i, t in enumerate(tokens) if t.kind == "id" and t.text == "enum"), None)
    if i is None:
        return []
    start = next((j for j in range(i, len(tokens)) if tokens[j].text == "{"), None)
    if start is None:
        return []
    depth = 0
    out: list[str] = []
    for t in tokens[start + 1:]:
        if t.kind in ("string", "text"):
            out.append(t.text)
        elif t.text == "(":
            depth += 1
        elif t.text == ")":
            depth -= 1
        elif t.text == ";" and depth == 0:
            break
    return out


def read_computed(path: Path) -> tuple[set[str], set[str]]:
    """(enum simple names, prefix strings) of the reflection dump; both empty when absent."""
    names: set[str] = set()
    prefixes: set[str] = set()
    if not path.exists():
        return names, prefixes
    for line in path.read_text(encoding="utf-8").splitlines():
        parts = line.split("\t")
        if len(parts) != 4:
            continue
        names.add(parts[0].rsplit(".", 1)[-1])
        if parts[2] == "prefix" and parts[3]:
            prefixes.add(parts[3])
    return names, prefixes


def owned_prefixes(owners: dict[str, tuple[Path, list[Token]]], computed: set[str]) -> set[str]:
    """Prefixes with a separator, from the enum sources plus the reflection dump."""
    found = set(computed)
    for _, tokens in owners.values():
        for literal in enum_body_strings(tokens):
            if literal.endswith(("/", ":")):
                found.add(literal)
    return {p for p in found if p.endswith(("/", ":"))}


@dataclass(frozen=True)
class AllowRule:
    regex: re.Pattern
    reason: str


def load_allowlist(path: Path) -> list[AllowRule]:
    if not path.exists():
        return []
    data = yaml.safe_load(path.read_text(encoding="utf-8")) or {}
    rules = []
    for entry in data.get("patterns") or []:
        reason = str(entry.get("reason", "")).strip()
        if not reason:
            raise ValueError(f"allowlist entry {entry.get('regex')!r} has no reason")
        rules.append(AllowRule(re.compile(str(entry["regex"])), reason))
    return rules


def excuse_for(code_line: str, rules: list[AllowRule]) -> str | None:
    for rule in rules:
        if rule.regex.search(code_line):
            return f"allowlist: {rule.reason}"
    return None


def collect_findings(source_root: Path, rules: list[AllowRule], computed: Path | None = None,
                     repo_root: Path | None = None) -> tuple[list[Finding], dict[str, object]]:
    repo_root = repo_root or REPO_ROOT
    owners = owner_enums(source_root)
    computed_names, computed_prefixes = read_computed(computed if computed is not None else COMPUTED)
    prefixes = owned_prefixes(owners, computed_prefixes)
    stems = {p[:-1] for p in prefixes if len(p) - 1 >= MIN_PREFIX}
    long_prefixes = {p for p in prefixes if len(p) >= MIN_PREFIX}
    owner_files = {path.resolve() for path, _ in owners.values()}
    findings: list[Finding] = []
    for java in sorted(source_root.rglob("*.java")):
        if java.resolve() in owner_files:
            continue
        text = java.read_text(encoding="utf-8")
        tokens, escapes, code_text = lex(text)
        lines = text.split("\n")
        code_lines = code_text.split("\n")
        try:
            rel = java.relative_to(repo_root).as_posix()
        except ValueError:
            rel = java.relative_to(source_root).as_posix()
        in_builder: set[int] = set()

        def add(category: str, token: Token) -> None:
            source = lines[token.line - 1]
            excuse = excuse_for(code_lines[token.line - 1], rules)
            if excuse is None and token.line in escapes:
                excuse = f"escape: {escapes[token.line]}"
            findings.append(Finding(category, rel, token.line, token.text, source.strip(), excuse))

        for i, t in enumerate(tokens):
            if t.kind != "id" or i + 1 >= len(tokens) or tokens[i + 1].text != "(":
                continue
            before = tokens[i - 2].text if i >= 2 else ""
            is_factory = t.text in ("of", "global") and before == "Arn"
            is_ctor = t.text == "Arn" and any(x.text == "new" for x in tokens[max(0, i - 4):i])
            if t.text not in BUILDERS and not is_factory and not is_ctor:
                continue
            args = call_arguments(tokens, i + 1)
            if not args or (args[0] and args[0][0].text == "String"):
                continue  # a declaration, not a call
            for x in args[-1]:
                if x.kind == "string":
                    in_builder.add(x.start)
                    if any(x.text.startswith(p) for p in long_prefixes) or x.text in stems:
                        add("builder-literal", x)
        for i, t in enumerate(tokens):
            if (t.kind == "id" and t.text == "prefix" and i + 5 < len(tokens)
                    and [x.text for x in tokens[i + 1:i + 6]] == ["(", ")", ".", "replace", "("]):
                add("derived-transform", t)
        for i, t in enumerate(tokens):
            if t.kind != "string" or t.start in in_builder:
                continue
            value = t.text
            if value in long_prefixes and _is_constant_initializer(tokens, i):
                add("prefix-constant", t)
            elif (any(value.startswith(p) and len(value) > len(p) for p in long_prefixes)
                  and RESOURCE_TAIL.match(value) and not NOT_A_RESOURCE.match(value)
                  and "::" not in value and not value.startswith("/")):
                add("prefix-start-literal", t)
    inventory = {"owners": sorted(owners), "computedNames": sorted(computed_names),
                 "missingFromComputed": sorted(set(owners) - computed_names) if computed_names else [],
                 "prefixes": len(prefixes)}
    return findings, inventory


def _is_constant_initializer(tokens: list[Token], index: int) -> bool:
    """`String NAME = "literal";` : the literal is the whole initializer of a constant."""
    return (index >= 3 and tokens[index - 1].text == "=" and tokens[index - 2].kind == "id"
            and tokens[index - 3].text == "String" and index + 1 < len(tokens) and tokens[index + 1].text == ";")


def count(findings: list[Finding]) -> Counter:
    return Counter((f.category, f.path) for f in findings if f.counted)


def read_baseline(path: Path) -> Counter:
    result: Counter = Counter()
    if not path.exists():
        return result
    for line in path.read_text(encoding="utf-8").splitlines():
        if not line.strip() or line.startswith("#"):
            continue
        category, file, number = line.split("\t")
        if category not in CATEGORIES:
            raise ValueError(f"baseline names unknown category {category!r}")
        result[(category, file)] = int(number)
    return result


def format_baseline(counter: Counter) -> str:
    head = ("# category\tpath\tcount\n"
            "# Generated by tools/arn/arn_prefix_ownership.py --write-baseline; do not hand-edit.\n"
            "# A count may only shrink: give the owner enum the kind, then regenerate with 'make arn-prefix-baseline'.\n")
    return head + "".join(f"{c}\t{p}\t{n}\n" for (c, p), n in sorted(counter.items()))


def check(findings: list[Finding], inventory: dict[str, object], baseline: Counter) -> list[str]:
    problems: list[str] = []
    for name in inventory["missingFromComputed"]:
        problems.append(f"owner enum {name} is missing from computed-prefixes.tsv: regenerate it with "
                        "DumpArnPrefixes (AGENTS.md, 'ARN resource prefixes')")
    current = count(findings)
    for key in sorted(set(current) | set(baseline)):
        had, now = baseline.get(key, 0), current.get(key, 0)
        category, path = key
        if now > had:
            problems.append(f"{category} {path}: {now} counted, baseline {had}")
            for f in findings:
                if f.counted and (f.category, f.path) == key:
                    problems.append(f"    {path}:{f.line}: {f.literal!r}  {f.source[:100]}")
        elif now < had:
            problems.append(f"{category} {path}: {now} counted, baseline {had}: regenerate with 'make arn-prefix-baseline'")
    return problems


def format_audit(findings: list[Finding], inventory: dict[str, object]) -> str:
    out = [f"owner enums: {len(inventory['owners'])}, owned prefixes: {inventory['prefixes']}"]
    by = Counter(f.category for f in findings if f.counted)
    for name, why in CATEGORIES.items():
        out.append(f"{name:22} {by.get(name, 0):4}  {why}")
    excused = [f for f in findings if not f.counted]
    out.append(f"excused: {len(excused)}")
    for f in excused:
        out.append(f"  {f.path}:{f.line} [{f.category}] {f.excuse}")
    for f in findings:
        if f.counted:
            out.append(f"  COUNTED {f.path}:{f.line} [{f.category}] {f.literal!r}")
    return "\n".join(out)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--check", action="store_true", help="exit 1 when a gated count drifted from the baseline")
    mode.add_argument("--write-baseline", action="store_true", help="regenerate the baseline from the current tree")
    mode.add_argument("--audit", action="store_true", help="print the inventory and every finding (the default)")
    parser.add_argument("--source", type=Path, default=SOURCE_ROOT, help=argparse.SUPPRESS)
    parser.add_argument("--allowlist", type=Path, default=ALLOWLIST, help=argparse.SUPPRESS)
    parser.add_argument("--baseline", type=Path, default=BASELINE, help=argparse.SUPPRESS)
    parser.add_argument("--computed", type=Path, default=COMPUTED, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)
    findings, inventory = collect_findings(args.source, load_allowlist(args.allowlist), args.computed)
    if args.write_baseline:
        args.baseline.write_text(format_baseline(count(findings)), encoding="utf-8")
        print(f"wrote {args.baseline} ({sum(count(findings).values())} counted)")
        return 0
    if args.check:
        problems = check(findings, inventory, read_baseline(args.baseline))
        if problems:
            print("\n".join(problems))
            return 1
        print(f"ARN prefix ownership matches the baseline ({sum(count(findings).values())} counted, "
              f"{len(inventory['owners'])} owner enums)")
        return 0
    print(format_audit(findings, inventory))
    return 0


if __name__ == "__main__":
    sys.exit(main())
