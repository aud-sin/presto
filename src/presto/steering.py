import base64
import binascii
import json
from datetime import datetime, timezone
from time import monotonic, sleep
from urllib.parse import unquote_plus, urlencode, urljoin, urlsplit, urlunsplit

from presto.measurement import SteeringOptions, token
from presto.model import BudgetExhausted, PrestoError, https_url

_CAP = 32_768


def read_tag(tag, base):
    if tag is None:
        return None, None, None
    if tag.uri.startswith("data:"):
        try:
            header, _, encoded = tag.uri.partition(",")
            if not header.endswith(";base64") or len(encoded) > 2 * _CAP:
                raise ValueError
            return tag.pathway_id, None, json.loads(base64.b64decode(encoded, validate=True))
        except (ValueError, TypeError, binascii.Error):
            return tag.pathway_id, None, None
    return tag.pathway_id, urljoin(base, tag.uri), None


def _read_manifest(data, base, default_uri):
    if not isinstance(data, dict):
        return {"status": "invalid_manifest"}, None
    version, ttl, priority = (data.get(key) for key in ("VERSION", "TTL", "PATHWAY-PRIORITY"))
    valid_ttl = type(ttl) in (int, float) and 0 <= ttl < float("inf")
    valid_priority = (isinstance(priority, list) and 0 < len(priority) <= 100 and
                      all(map(token, priority)) and len(set(priority)) == len(priority))
    status = "complete" if type(version) is int and version == 1 and valid_ttl and valid_priority else "invalid_manifest"
    reference = data.get("RELOAD-URI", default_uri)
    reload = None
    if reference is not None:
        try:
            reload = urljoin(base, reference)
            https_url(reload)
        except (PrestoError, ValueError, TypeError, AttributeError):
            status, reload = "invalid_reload_uri", None
    return {"status": status, "version": version if type(version) is int else None,
            "ttl": ttl if valid_ttl else None, "pathway_priority": priority if valid_priority else None,
            "reload_hostname": urlsplit(reload).hostname if reload else None}, reload


def _with_hints(url, options):
    parts = urlsplit(url)
    supplied = {"_HLS_pathway": options.pathway_hint, "_HLS_throughput": options.throughput_bps}
    added = {key: value for key, value in supplied.items() if value is not None}
    if not added:
        return url, {}
    fields = [field for field in parts.query.split("&") if field and unquote_plus(field.partition("=")[0]) not in added]
    fields.append(urlencode(added))
    return urlunsplit(parts._replace(query="&".join(fields))), added


def observe(tag, master_url: str, http, options: SteeringOptions, *, clock=monotonic, wait=sleep) -> dict:
    initial, uri, embedded = read_tag(tag, master_url)
    result = {"initial_pathway_id": initial if token(initial) else None, "observations": [], "stop_reason": None}
    if tag is None:
        return result | {"stop_reason": "no_steering_tag"}
    started = clock()
    wait_left = options.max_wait_s

    def fetch(url, kind):
        try:
            url, hints = _with_hints(url, options)
            target = https_url(url)
            transfer, body, _ = http.request(url, "steering", _CAP, keep_body=True, timeout_s=options.timeout_s)
        except BudgetExhausted:
            return {"status": "budget_limited", "kind": kind}, None
        except (PrestoError, ValueError):
            return {"status": "invalid_steering_uri", "kind": kind}, None
        entry = {"kind": kind, "hostname": target.hostname, "request_utc": transfer.started_utc,
                 "hints": hints, "http": transfer.record(), "status": transfer.status}
        if transfer.status != "complete":
            return entry, None
        try:
            document = json.loads(body)
        except (ValueError, UnicodeError):
            document = None
        fields, following = _read_manifest(document, url, url)
        return entry | fields, following

    if uri is None:
        row, following = _read_manifest(embedded, master_url, None)
        row |= {"kind": "embedded", "observed_utc": datetime.now(timezone.utc).isoformat()}
    else:
        row, following = fetch(uri, "initial")
    result["observations"].append(row)
    last = clock() if uri is not None else started
    for _ in range(options.reloads):
        if row["status"] != "complete" or following is None:
            break
        delay = max(0.0, row["ttl"] - (clock() - last))
        if delay > wait_left:
            return result | {"stop_reason": "wait_limit"}
        if not http.budget.fits(1, 1):
            return result | {"stop_reason": "budget_limited"}
        if delay:
            wait(delay)
            wait_left -= delay
        row, following = fetch(following, "reload")
        last = clock()
        result["observations"].append(row)
    reason = row["status"] if row["status"] != "complete" else (
        "reload_limit" if sum(item["kind"] == "reload" for item in result["observations"]) == options.reloads
        else "no_reload_uri")
    return result | {"stop_reason": reason}
