import csv
import json
import math
from datetime import datetime, timezone
from pathlib import Path

from presto.measurement import DEFAULT_CONTROLS, MIB, hostname, profile_id, token
from presto.model import PrestoError

_COLUMNS = (
    "kind", "round", "profile", "hostname", "family", "address", "status", "record_type", "elapsed_ms",
    "tcp_s", "tls_s", "ttfb_s", "total_s", "bytes_received", "end_to_end_mbps", "payload_mbps",
    "real_time_delivery_success_rate", "details_json",
)
_CURRENT_NETWORK_DNS = "current-network-dns"


def _csv_rows(report: dict):
    yield {"kind": "run", "details_json": {
        key: value for key, value in report.items() if key not in {"rounds", "rankings", "discovery_http", "discovery_dns"}
    }}
    for request in report["discovery_http"]:
        yield request | {"details_json": request}
    for round_ in report["rounds"]:
        number = round_["number"]
        yield {"kind": "round", "round": number, "details_json": {
            key: value for key, value in round_.items() if key not in {"dns", "samples"}
        }}
        for lookup in round_["dns"]:
            yield _dns_row(lookup, "dns", number)
        for sample in round_["samples"]:
            yield sample | {"kind": "segment", "round": number, "profile": " ".join(sample["profiles"]),
                            "details_json": sample}
    for lookup in report["discovery_dns"]:
        yield _dns_row(lookup, "discovery_dns", None)
    for family, rows in report["rankings"].items():
        for ranking in rows:
            yield {"kind": "ranking", "profile": ranking["profile"], "family": family,
                   "end_to_end_mbps": ranking["end_to_end_mbps"]["median"],
                   "payload_mbps": ranking["payload_mbps"]["median"],
                   "real_time_delivery_success_rate": ranking["real_time_delivery_success_rate"],
                   "details_json": ranking}


def _dns_row(lookup: dict, kind: str, number: int | None) -> dict:
    profile = lookup["profile"]
    return {"kind": kind, "round": number, "profile": f"{profile['resolver']}/{profile['transport']}",
            "address": profile["address"], "hostname": lookup["name"], "record_type": lookup["record_type"],
            "status": lookup["status"], "elapsed_ms": lookup["elapsed_ms"], "details_json": lookup}


def write_json(report: dict, path: Path) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("x", encoding="utf-8") as output:
        json.dump(report, output, indent=2, allow_nan=False, ensure_ascii=False)
        output.write("\n")


def write_csv(report: dict, path: Path) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("x", encoding="utf-8-sig", newline="") as output:
        writer = csv.DictWriter(output, _COLUMNS, extrasaction="ignore")
        writer.writeheader()
        for record in _csv_rows(report):
            writer.writerow(record | {"details_json": json.dumps(record["details_json"], allow_nan=False)})


def _read_report(path):
    try:
        with path.open(encoding="utf-8-sig") as stream:
            text = stream.read(32 * MIB + 1)
        if len(text) > 32 * MIB:
            raise ValueError
        report = json.loads(text)
        if type(report["schema_version"]) is not int or report["schema_version"] not in (1, 2, 3):
            raise ValueError
        return report
    except (OSError, TypeError, ValueError, KeyError):
        raise PrestoError("Choose a supported Presto JSON report under 32 MiB.") from None


def _timestamp(value):
    try:
        stamp = datetime.fromisoformat(value.replace("Z", "+00:00"))
        return stamp.astimezone(timezone.utc).isoformat() if stamp.tzinfo else None
    except (ValueError, AttributeError, TypeError, OverflowError):
        return None


def _metric(value, minimum=0, maximum=None):
    return value if (type(value) in (float, int) and math.isfinite(value) and value >= minimum and
                     (maximum is None or value <= maximum)) else None


def _byte_range(value):
    if value is None:
        return None
    start, length = value["start"], value["length"]
    if type(start) is not int or type(length) is not int or start < 0 or length <= 0:
        raise ValueError
    return (start, length)


def _asset_key(round_):
    asset = round_["asset"]
    programme, preview = asset["catalogue_id"], asset["preview_id"]
    variants = asset.get("paired_variants") or [asset["variant"]]
    if not all(map(token, (programme, preview))):
        return None
    # Comparing different video ladders or pathway hosts would change the experiment.
    identities = []
    for variant in variants:
        pathway, stable, host = variant["pathway_id"], variant["stable_variant_id"], variant["hostname"]
        resolution = variant["resolution"]
        codecs = variant["codecs"]
        if (not hostname(host) or not token(stable) or (pathway is not None and not token(pathway)) or
                not isinstance(resolution, list) or len(resolution) != 2 or
                not all(type(n) is int and n > 0 for n in resolution) or not isinstance(codecs, str) or
                not all(token(part.strip()) for part in codecs.split(","))):
            return None
        supplemental = variant.get("supplemental_codecs")
        if supplemental is not None and not all(token(part) for part in supplemental.replace("/", ",").split(",")):
            return None
        video_range = variant.get("video_range")
        if video_range is not None and video_range not in ("SDR", "PQ", "HLG"):
            return None
        identities.append((pathway or "", stable, host, tuple(resolution), codecs, supplemental, video_range,
                           _metric(variant.get("average_bandwidth_bps")), _metric(variant.get("peak_bandwidth_bps")),
                           _metric(variant.get("frame_rate"))))
    parts = []
    for part in round_["selected_segments"]:
        host, sequence, duration = part["hostname"], part["sequence"], part["duration_s"]
        pathway = part.get("pathway_id", identities[0][0] if len(identities) == 1 else None)
        if (not hostname(host) or type(sequence) is not int or sequence < 0 or _metric(duration, 0.000001) is None
                or (pathway and not token(pathway))):
            return None
        initial = part.get("initialisation")
        if initial and not hostname(initial["hostname"]):
            return None
        date = part.get("program_date_time")
        if date and not _timestamp(date):
            return None
        parts.append((pathway or "", host, sequence, duration, _byte_range(part.get("byterange")),
                      _metric(part.get("start_s")), _metric(part.get("discontinuity_sequence")),
                      bool(part.get("discontinuity")), _timestamp(date) if date else None,
                      (initial["hostname"], _byte_range(initial["byterange"])) if initial else None))
    if not parts:
        return None
    return programme, preview, tuple(sorted(identities)), tuple(sorted(parts))


def _window(report, index, group, family, entries):
    settings = report["settings"]
    standard = settings["mode"] == "standard"
    physical = [row for row in report["rounds"] if row.get("group", "default") == group]
    eligible = [row for row in physical if int(family) in row.get("comparable_families", [])]
    identifiers = [_asset_key(row) for row in eligible] if standard else []
    identity = next(iter(identifiers), None)
    if any(value != identity for value in identifiers):
        identity = None
    rows = []
    controls = (report.get("measurement_plan") or {}).get("controls", DEFAULT_CONTROLS)
    if report.get("platform") == "android" and settings.get("execution_policy") == "ordinary":
        controls = ()
    for entry in entries:
        name = entry.get("profile")
        catalogue = profile_id(name)
        platform_dns = (name == _CURRENT_NETWORK_DNS and report["schema_version"] == 3
                        and report.get("platform") == "android")
        if not (catalogue or platform_dns):
            continue
        rank = entry.get("rank")
        provisional = entry.get("provisional")
        rows.append({"profile": name, "rank": rank if type(rank) is int and rank >= 1 else None,
                     "provisional": bool(entry.get("provisional", True)) if catalogue else
                     (provisional if type(provisional) is bool else None),
                     "control": catalogue and name in controls,
                     "comparable_rounds": len(eligible),
                     "on_time_rate": _metric(entry.get("real_time_delivery_success_rate"), 0, 1) if standard else None,
                     "http_success_rate": _metric(entry.get("success_rate"), 0, 1)})
    timing = (report.get("measurement_plan") or {})
    bounds = tuple(_metric(timing.get(key, settings.get(key))) for key in (
        "request_timeout_s", "max_segment_bytes"))
    supported = all(bound is not None for bound in bounds)
    keys = ("programme_id", "preview_id", "renditions", "segments")
    return {"input": index, "schema_version": report["schema_version"], "group": group, "family": int(family),
            "mode": settings["mode"] if standard or settings["mode"] == "quick" else None,
            "started_utc": _timestamp(report.get("started_utc")), "finished_utc": _timestamp(report.get("finished_utc")),
            "identity": dict(zip(keys, identity)) if identity else None, "rankings": rows,
            "transport_limits": dict(zip(("timeout_s", "object_cap_bytes"), bounds)) if supported else None}


def _paired(windows):
    for index, left in enumerate(windows):
        for right in windows[index + 1:]:
            if (left["input"] == right["input"] or left["family"] != right["family"] or not left["identity"] or
                    left["identity"] != right["identity"] or left["transport_limits"] is None or
                    left["transport_limits"] != right["transport_limits"]):
                continue
            # A dynamic platform policy does not identify a resolver across windows.
            sides = [{row["profile"]: row for row in window["rankings"]
                      if profile_id(row["profile"]) and row["on_time_rate"] is not None}
                     for window in (left, right)]
            controls = {name for name in sides[0].keys() & sides[1].keys()
                        if all(side[name]["control"] for side in sides)}
            if not controls:
                continue
            baseline = [sum(side[name]["on_time_rate"] for name in controls) / len(controls) for side in sides]
            yield {"family": left["family"], "left": [left["input"], left["group"]],
                   "right": [right["input"], right["group"]], "common_controls": sorted(controls),
                   "control_on_time_rates": baseline,
                   "deltas": [{"profile": name, "on_time_rate_relative_to_controls": [
                       side[name]["on_time_rate"] - base for side, base in zip(sides, baseline)]}
                       for name in sorted(sides[0].keys() & sides[1].keys())]}


def summarise(paths: list[Path]) -> dict:
    if len(paths) > 64 or len({path.resolve() for path in paths}) != len(paths):
        raise PrestoError("Choose up to 64 distinct reports.")
    windows, inputs = [], []
    for index, path in enumerate(paths, 1):
        report = _read_report(path)
        try:
            inputs.append({"input": index, "schema_version": report["schema_version"],
                           "started_utc": _timestamp(report.get("started_utc")),
                           "screen_hostname": report["screening"]["hostname"]
                           if report.get("screening") and hostname(report["screening"]["hostname"]) else None})
            groups = report.get("group_rankings") or {"default": report["rankings"]}
            for group, families in groups.items():
                if not token(group):
                    raise ValueError
                for family, entries in families.items():
                    if family not in ("4", "6"):
                        raise ValueError
                    windows.append(_window(report, index, group, family, entries))
        except (TypeError, ValueError, AttributeError, KeyError, OverflowError):
            raise PrestoError("A report does not match its declared Presto format.") from None
    if len(windows) > 256:
        raise PrestoError("Choose reports containing at most 256 group and family windows.")
    return {"schema_version": 1, "inputs": inputs, "windows": windows, "paired_comparisons": list(_paired(windows))}
