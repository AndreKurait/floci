#!/usr/bin/env python3
"""Tests for fetch_logs_http_endpoints.py, on pages in the CloudWatch Logs user guide's markup."""
from __future__ import annotations

import json

import pytest

import fetch_logs_http_endpoints as f
import vendored_sources

OTLP = f.GUIDE + "CWL_HTTP_Endpoints_OTLP.html"
BULK = f.GUIDE + "CWL_HTTP_Endpoints_NDJSON.html"
TABLE = ('<table id="d0e1"><thead><tr><th>Endpoint</th><th>Path</th><th>Content-Type</th><th>Format</th></tr></thead>'
         '<tr><td tabindex="-1"><a href="./CWL_HTTP_Endpoints_OTLP.html">OpenTelemetry Logs</a></td>'
         '<td tabindex="-1"><code class="code">/v1/logs</code></td><td>application/json</td><td>OTLP JSON</td></tr>'
         '<tr><td tabindex="-1"><a href="./CWL_HTTP_Endpoints_NDJSON.html">ND-JSON Logs</a></td>'
         '<td tabindex="-1"><code class="code">/ingest/bulk</code></td><td>application/x-ndjson</td><td>NDJSON</td></tr>'
         '</table>')
COMPARED = ('<table><thead><tr><th>Feature</th><th>ND-JSON Logs</th><th>OpenTelemetry Logs</th></tr></thead>'
            '<tr><td><b>Path</b></td><td>/ingest/bulk</td><td>/v1/logs</td></tr>'
            '<tr><td>Query parameter support</td><td>Yes</td><td>No (headers only)</td></tr></table>')
HEADERS = 'Provided via headers: <code class="code">x-aws-log-group</code> and <code class="code">x-aws-log-stream</code>'
QUERY = ('Query parameters <code class="code">?logGroup=&lt;name&gt;&amp;logStream=&lt;name&gt;</code> are also supported '
         'on all endpoints\n except OTLP.')
NEEDS = ('Token must be a valid ACWL bearer token. Requires the <code class="code">logs:PutLogEvents</code> and '
         '<code class="code">logs:CallWithBearerToken</code> IAM permissions.')
SETUP = ('<ul><li><p><code class="code">logs:PutLogEvents</code> – Send log events to CloudWatch Logs</p></li>'
         '<li><p><code class="code">logs:CallWithBearerToken</code> – Authenticate using bearer token</p></li></ul>')


def page(table: str = TABLE, compared: str = COMPARED, headers: str = HEADERS, query: str = QUERY, needs: str = NEEDS,
         both: str = f.BOTH, either: str = f.EITHER) -> str:
    items = "".join(f"<li><p>{said}</p></li>" for said in (headers, query, either, f.REQUIRED, needs))
    return f"<html><p>{both}</p>{table}<ul>{items}</ul>{compared}</html>"


def example(path: str, query: str = "", method: str = "POST", prefix: str = "logs") -> str:
    return (f'<pre><code>curl -X {method} "https://{prefix}.<span>&lt;</span>region&gt;.amazonaws.com{path}{query}" \\\n'
            f'-H "Authorization: Bearer ACWL&lt;token&gt;"</code></pre>')


def pages(setup: str = SETUP, otlp: str = example("/v1/logs"),
          bulk: str = example("/ingest/bulk", "?logGroup=MyLogGroup&amp;logStream=MyStream"), **changed) -> dict[str, str]:
    return {f.PAGE: page(**changed), f.SETUP: setup, OTLP: otlp, BULK: bulk}


def test_each_endpoint_is_copied_with_where_it_names_its_log_stream_and_what_sending_needs():
    built = f.build(pages().__getitem__)
    assert built["endpoint"] == {"endpointPrefix": "logs", "path": ""}
    assert built["members"] == [{"names": "log group", "header": "x-aws-log-group", "query": "logGroup"},
                                {"names": "log stream", "header": "x-aws-log-stream", "query": "logStream"}]
    assert built["bearerToken"] == {
        "sentence": "Requires the logs:PutLogEvents and logs:CallWithBearerToken IAM permissions.",
        "action": "logs:CallWithBearerToken"}
    assert built["authorized"] == {"apis": [{
        "name": "HTTP ingestion endpoints", "page": f.PAGE, "action": "logs:PutLogEvents", "routes": [
            {"name": "OpenTelemetry Logs", "page": OTLP, "method": "POST", "path": "/v1/logs", "query": False},
            {"name": "ND-JSON Logs", "page": BULK, "method": "POST", "path": "/ingest/bulk", "query": True}]}]}
    assert built["_source"]["also"] == [f.SETUP, OTLP, BULK]


@pytest.mark.parametrize(("changed", "message"), [
    ({"table": TABLE.replace("<th>Path</th>", "<th>URL</th>")}, "gives 0 tables of endpoints"),
    ({"table": TABLE + TABLE}, "gives 2 tables of endpoints"),
    ({"table": TABLE.replace("/v1/logs", "logs")}, "which this script does not read"),
    ({"table": TABLE.replace('<a href="./CWL_HTTP_Endpoints_OTLP.html">OpenTelemetry Logs</a>', "OpenTelemetry Logs")},
     "or no page"),
    ({"compared": COMPARED.replace("Query parameter support", "Parameters")}, "no longer compares"),
    ({"compared": COMPARED.replace("No (headers only)", "Partly")}, "OpenTelemetry Logs the path"),
    # The comparison and the example disagree on the query parameters, or the table and the example on the path.
    ({"compared": COMPARED.replace("No (headers only)", "Yes")}, "OpenTelemetry Logs the path"),
    ({"bulk": example("/ingest/bulk")}, "ND-JSON Logs the path"),
    ({"bulk": example("/ingest/lines", "?logGroup=a&amp;logStream=b")}, "ND-JSON Logs the path"),
    ({"bulk": example("/ingest/bulk", "?logGroup=a&amp;logStream=b", prefix="ingest")}, "endpoint prefixes"),
    ({"bulk": "<p>No example.</p>"}, "gives 0 example requests"),
    ({"headers": HEADERS.replace("Provided via", "Given in")}, "gives 0 lists of headers"),
    ({"query": QUERY.replace("all endpoints", "some endpoints")}, "gives 0 lists of query parameters"),
    ({"either": "Headers win over query parameters."}, "You cannot use both"),
    ({"both": "All endpoints support SigV4 authentication:"}, "All endpoints support both"),
    ({"needs": NEEDS.replace("Requires the", "Needs the")}, "gives 0 lists of permissions"),
    ({"needs": NEEDS.replace("logs:PutLogEvents", "logs:IngestLogEvents")}, "for a request with a bearer token"),
    ({"setup": SETUP.replace("Send log events", "Write")}, "gives 0 permissions to send"),
])
def test_pages_whose_wording_changed_are_refused(changed, message):
    with pytest.raises(ValueError, match=message):
        f.build(pages(**changed).__getitem__)


def test_verify_reads_every_endpoints_own_page_and_fails_on_a_stale_file(tmp_path, monkeypatch):
    now = pages()
    output = tmp_path / "logs-http-endpoints.json"
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(vendored_sources, "REPO_ROOT", tmp_path)
    assert f.main([], fetch=now.__getitem__) == 0
    assert len(json.loads(output.read_text(encoding="utf-8"))["authorized"]["apis"][0]["routes"]) == 2
    assert f.main(["--verify"], fetch=now.__getitem__) == 0
    now[OTLP] = example("/v1/logs", method="PUT")
    assert f.main(["--verify"], fetch=now.__getitem__) == 1

    def unreachable(url: str) -> str:
        raise OSError("unreachable")
    assert f.main(["--verify"], fetch=unreachable) == 2
