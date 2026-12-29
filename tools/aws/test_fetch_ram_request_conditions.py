#!/usr/bin/env python3
"""Tests for fetch_ram_request_conditions.py, on pages in the RAM user guide's and the RAM API reference's markup."""
from __future__ import annotations

import pytest

import fetch_ram_request_conditions as f


def key(name: str, said: str) -> str:
    return f'<li class="listitem">\n   <p><code class="code">ram:{name}</code> – {said}</p>\n</li>'


def on(*operations: str) -> str:
    return " and ".join(f'<code class="code">{operation}</code>' for operation in operations)


PRINCIPALS = key("RequestedPrincipals", "Tests all of the principals\n specified in the request. This key is available "
                 f"on the {on('CreateResourceShare', 'AssociateResourceShare')} actions.")
EXTERNAL = key("RequestedAllowsExternalPrincipals", "Tests whether the service request includes the "
               '<code class="code">allowExternalPrincipals</code> parameter and whether its argument matches.')
TYPES = key("RequestedResourceTypes", f"Tests the resource types, on the {on('CreateResourceShare')} actions.")
KEYS = key("Principal", "Tests the principal.") + EXTERNAL + PRINCIPALS + TYPES
PARAMETERS = {"AssociateResourceShare": ("resourceShareArn", "principals"),
              "CreateResourceShare": ("name", "allowExternalPrincipals", "principals"),
              "DisassociateResourceShare": ("resourceShareArn", "principals"),
              "UpdateResourceShare": ("resourceShareArn", "allowExternalPrincipals")}


def pages(guide: str = KEYS, **parameters: tuple[str, ...]) -> dict[str, str]:
    return {f.GUIDE: guide, **{
        f.API_PAGE.format(operation): "".join(f'<dt id="ram-{operation}-request-{name}"></dt>' for name in names)
        for operation, names in {**PARAMETERS, **parameters}.items()}}


def test_a_key_is_read_from_its_parameter_in_the_operations_the_guide_names_that_take_it():
    keys = f.build(pages().__getitem__)["keys"]
    assert [(entry["key"], entry["member"], entry["operations"]) for entry in keys] == [
        ("ram:RequestedAllowsExternalPrincipals", "allowExternalPrincipals",
         ["CreateResourceShare", "UpdateResourceShare"]),
        ("ram:RequestedPrincipals", "principals", ["AssociateResourceShare", "CreateResourceShare"])]
    assert keys[1]["said"] == ("Tests all of the principals specified in the request. This key is available on the "
                               "CreateResourceShare and AssociateResourceShare actions.")


def test_a_page_whose_layout_changed_is_refused():
    with pytest.raises(ValueError, match="gives no request parameters"):
        f.build(pages(UpdateResourceShare=()).__getitem__)
    with pytest.raises(ValueError, match="gives no key"):
        f.build(pages(TYPES).__getitem__)
    with pytest.raises(ValueError, match="parameter allowExternalPrincipals, which no operation"):
        f.build(pages(CreateResourceShare=("principals",), UpdateResourceShare=("name",)).__getitem__)
    with pytest.raises(ValueError, match="parameter principals, which no operation"):
        f.build(pages(CreateResourceShare=("name",), AssociateResourceShare=("name",), guide=PRINCIPALS).__getitem__)


def test_the_file_is_stale_when_the_pages_say_something_else():
    vendored = f.build(pages().__getitem__)
    assert not f.stale(vendored, *(pages()[page] for page in f.PAGES))
    changed = pages(UpdateResourceShare=("name",))
    assert f.stale(vendored, *(changed[page] for page in f.PAGES))
