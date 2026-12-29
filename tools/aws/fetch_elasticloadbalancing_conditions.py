#!/usr/bin/env python3
"""Vendor what AWS says the Elastic Load Balancing condition keys on a listener hold into
tools/aws/sources/elasticloadbalancing-condition-keys.json, a source of the request condition keys table.

AWS's Service Reference lists the keys on actions, and does not say what any holds. The Service Authorization
Reference's rows and the Elastic Load Balancing user guide's sections on the two keys do:

    elasticloadbalancing:ListenerProtocol   Filters access by the listener protocols that are allowed in the request
    elasticloadbalancing:SecurityPolicy     Filters access by the SSL Security Policies that are allowed in the request

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_awselasticloadbalancing.html
    https://docs.aws.amazon.com/elasticloadbalancing/latest/userguide/security_iam_service-with-iam.html

The guide lists the actions each key is supported by under the version of their API: 2015-12-01, botocore's `elbv2`, and
2012-06-01, its `elb`. `READINGS` gives the member of the request of each that holds the key's value, with the sentence
of botocore that names it:

- `elasticloadbalancing:ListenerProtocol` is the `Protocol` of a CreateListener and a ModifyListener, and that of each of
  the `Listeners` of a Classic CreateLoadBalancer and CreateLoadBalancerListeners: "With a Classic Load Balancer, you can
  specify multiple listeners in a single call". The Classic API reads a protocol in any letter case, so the entry gives
  the names both APIs have for them (`spelledAs`), as which the key holds them.
- `elasticloadbalancing:SecurityPolicy` is the `SslPolicy` of a CreateListener and a ModifyListener. The guide lists the
  key for the Classic CreateLoadBalancerPolicy and SetLoadBalancerPoliciesOfListener too (`UNREAD`). Their requests give
  the attributes of a policy, one of which may name a predefined one, and the names of the load balancer's own policies.
  No page says which of them the key holds, so nothing is read there.

A page saying any of it in other words, or listing other actions for a key, a member botocore does not have, or a
protocol its documentation does not name, fails the run. Nothing in the output is written by hand;
regen_request_condition_keys.py reads it.

Run from anywhere in the repo:
    python3 tools/aws/fetch_elasticloadbalancing_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_elasticloadbalancing_conditions.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from collections.abc import Callable, Mapping
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from pathlib import Path

from fetch_eks_conditions import fetch_url, key_rows, text
from fetch_elasticache_conditions import listed, member_shape
from regen_partitions import resolve_botocore_data
from regen_query_services import latest_model_dir, load_model

KEYS_PAGE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_awselasticloadbalancing.html"
REFERENCE = "https://servicereference.us-east-1.amazonaws.com/v1/elasticloadbalancing/elasticloadbalancing.json"
GUIDE_PAGE = "https://docs.aws.amazon.com/elasticloadbalancing/latest/userguide/security_iam_service-with-iam.html"
PAGES = (KEYS_PAGE, REFERENCE, GUIDE_PAGE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/elasticloadbalancing-condition-keys.json"

KEY_RE = re.compile(r"^elasticloadbalancing:\S+$")
PROTOCOL, POLICY = "elasticloadbalancing:ListenerProtocol", "elasticloadbalancing:SecurityPolicy"
# The clients of the guide's two API versions.
VERSIONS = {"elbv2": "2015-12-01", "elb": "2012-06-01"}
LISTENER, CHANGE = "CreateListener", "ModifyListener"
READINGS: dict[str, dict] = {
    PROTOCOL: {
        "row": "Filters access by the listener protocols that are allowed in the request",
        "elbv2": {LISTENER: "Protocol", CHANGE: "Protocol"},
        "elb": {"CreateLoadBalancer": "Listeners.*.Protocol", "CreateLoadBalancerListeners": "Listeners.*.Protocol"},
        "words": {"elbv2": "The protocol for connections from clients to the load balancer.",
                  "elb": "The load balancer transport protocol to use for routing: HTTP, HTTPS, TCP, or SSL."},
        "sentences": ["The elasticloadbalancing:ListenerProtocol condition key can be used for conditions that define "
                      "the types of listeners that can be created and used.",
                      "With a Classic Load Balancer, you can specify multiple listeners in a single call."]},
    POLICY: {
        "row": "Filters access by the SSL Security Policies that are allowed in the request",
        "elbv2": {LISTENER: "SslPolicy", CHANGE: "SslPolicy"}, "elb": {},
        "words": {"elbv2": "The security policy that defines which protocols and ciphers are supported."},
        "sentences": ["The elasticloadbalancing:SecurityPolicy condition key can be used for conditions that define and "
                      "enforce specific security policies on the load balancers."]},
}
# The Classic actions each key is listed on whose requests give it no value.
UNREAD = {POLICY: ["CreateLoadBalancerPolicy", "SetLoadBalancerPoliciesOfListener"]}


def supporting(key: str, guide: str) -> dict[str, list[str]]:
    """The actions the guide's section on `key` says support it, by the client of the API version it gives them
    under."""
    section = guide.partition(f"The {key} condition key can be used")[2].partition("The following example policy")[0]
    found = {}
    for client, version in VERSIONS.items():
        named = section.partition(f"API version {version} ")[2].partition("API version ")[0]
        found[client] = sorted(named.split())
    return found


def documented(model: Mapping, operation: str, path: str) -> str:
    """What botocore says of the member at `path` of `operation`'s request, without its markup."""
    parent, _, name = path.rpartition(".")
    members = member_shape(model, operation, parent) if parent \
        else model["shapes"][model["operations"][operation]["input"]["shape"]]
    said = re.sub(r"<[^>]+>", "", members["members"][name].get("documentation", ""))
    return re.sub(r"\s+", " ", said)


def protocols(models: Mapping[str, Mapping]) -> list[str]:
    """The protocols of a listener, by their names in the two APIs: the values of ELBv2's member, and those the sentence
    on the Classic one lists."""
    v2 = member_shape(models["elbv2"], LISTENER, READINGS[PROTOCOL]["elbv2"][LISTENER]).get("enum", [])
    classic = re.findall(r"[A-Z]+(?=,|\.)", READINGS[PROTOCOL]["words"]["elb"].partition(": ")[2])
    if not v2 or not classic:
        raise ValueError(f"botocore lists the protocols {v2} and {classic}")
    return [*v2, *(name for name in classic if name not in v2)]


def build(pages: Mapping[str, str], models: Mapping[str, Mapping]) -> dict:
    described = dict(key_rows(pages[KEYS_PAGE], KEY_RE, KEYS_PAGE))
    reference = json.loads(pages[REFERENCE])
    guide = re.sub(r"\s+", " ", text(pages[GUIDE_PAGE]))
    keys: list[dict] = []
    for key, reading in sorted(READINGS.items()):
        if described.get(key) != reading["row"]:
            raise ValueError(f"{KEYS_PAGE} says {key} \"{described.get(key)}\", not \"{reading['row']}\"")
        for sentence in reading["sentences"]:
            if sentence not in guide:
                raise ValueError(f"{GUIDE_PAGE} no longer says \"{sentence}\": its wording changed")
        named = supporting(key, guide)
        expected = {client: sorted([*reading[client], *(UNREAD.get(key, []) if client == "elb" else [])])
                    for client in VERSIONS}
        if named != expected or sorted({*named["elbv2"], *named["elb"]}) != listed(key, reference):
            raise ValueError(f"{key} is supported by {named} in the guide and {listed(key, reference)} in the Service "
                             f"Reference, not by {expected}")
        for client in VERSIONS:
            if not reading[client]:
                continue
            for operation, path in reading[client].items():
                if member_shape(models[client], operation, path) is None:
                    raise ValueError(f"botocore's {client} {operation} has no {path}, which {key} is read from")
                if reading["words"][client] not in documented(models[client], operation, path):
                    raise ValueError(f"botocore's {client} {operation} no longer says \"{reading['words'][client]}\" of "
                                     f"its {path}")
            entry = {"key": key, "client": client,
                     "request": {operation: {"paths": [path]} for operation, path in sorted(reading[client].items())}}
            if key == PROTOCOL:
                entry["spelledAs"] = protocols(models)
            keys.append({**entry, "row": reading["row"], "words": reading["words"][client],
                         "sentences": reading["sentences"]})
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each Elastic Load Balancing key on a listener, with its row: the member of the request of each "
                    "operation of a client that gives it (`request`), what botocore says of that member (`words`), the "
                    "names its values have (`spelledAs`), and the guide's sentences on the key (`sentences`).",
        },
        "keys": keys,
    }


def balancing_models() -> dict[str, dict]:
    data, _ = resolve_botocore_data(None)
    return {client: load_model(latest_model_dir(data, client)) for client in VERSIONS}


def fetch_all(fetch: Callable[[str], str] = fetch_url) -> tuple[str, ...]:
    """The pages in the order of `PAGES`, as `stale` takes them after the vendored file."""
    with ThreadPoolExecutor(max_workers=len(PAGES)) as pool:
        return tuple(pool.map(fetch, PAGES))


def stale(vendored: Mapping, *pages: str) -> bool:
    """Whether the pages and botocore now give something other than the vendored file, its date aside: what the
    `--verify` of the generator reading it asks."""
    built = build(dict(zip(PAGES, pages, strict=True)), balancing_models())
    return any(vendored.get(key) != value for key, value in built.items() if key != "_source")


def main(argv: list[str] | None = None, fetch: Callable[[str], str] = fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        pages = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read AWS's Elastic Load Balancing pages ({e})", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), *pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what AWS's Elastic Load Balancing pages do: "
                  f"run tools/aws/fetch_elasticloadbalancing_conditions.py and then make request-condition-keys-sync",
                  file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches AWS's Elastic Load Balancing pages")
        return 0
    built = build(dict(zip(PAGES, pages, strict=True)), balancing_models())
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['keys'])} entries)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
