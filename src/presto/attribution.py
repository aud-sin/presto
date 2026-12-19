import json
import re
from datetime import datetime, timedelta, timezone
from ipaddress import ip_address, ip_network
from pathlib import Path
from tempfile import NamedTemporaryFile
from urllib.parse import urlencode

from presto.measurement import MIB
from presto.model import BudgetExhausted, address_issue

_API = "https://stat.ripe.net/data"
_SOURCE = "RIPEstat RIS"
_CACHE_AGE = timedelta(days=1)
_SAFE_HOLDER = re.compile(r"[\w ,()&.'+-]{1,180}\Z")


def _now():
    return datetime.now(timezone.utc)


class NetworkLookup:
    def __init__(self, http, path: Path, own_addresses):
        self.http = http
        self.path = path
        self.own_addresses = {ip_address(address.split("%", 1)[0]) for address in own_addresses}
        self.writable = True
        self.data = self._load()
        self.dirty = False

    def _load(self):
        try:
            with self.path.open(encoding="utf-8") as stream:
                text = stream.read(MIB + 1)
            data = json.loads(text) if len(text) <= MIB else None
            if type(data["schema_version"]) is not int or data["schema_version"] != 1 or not isinstance(
                    data["entries"], dict):
                raise ValueError
            return data["entries"]
        except FileNotFoundError:
            return {}
        except (OSError, TypeError, KeyError, ValueError):
            self.writable = False
            return {}

    def _get(self, endpoint, resource):
        url = f"{_API}/{endpoint}/data.json?" + urlencode({"resource": resource})
        try:
            transfer, payload, _ = self.http.request(url, "attribution", 32_768, keep_body=True, timeout_s=5)
            if transfer.status != "complete" or not transfer.tls_verified:
                return None, transfer.status
            document = json.loads(payload)
            data = document["data"]
            return (data, "complete") if isinstance(data, dict) else (None, "invalid_response")
        except BudgetExhausted:
            return None, "budget_limited"
        except (ValueError, KeyError, TypeError):
            return None, "invalid_response"

    def edge(self, edge):
        address = ip_address(edge)
        if address_issue(edge) or address in self.own_addresses:
            return {"status": "ineligible_address"}
        cached = self.data.get(edge)
        if isinstance(cached, dict):
            try:
                stamp = datetime.fromisoformat(cached["observed_utc"])
                if timedelta() <= _now() - stamp < _CACHE_AGE:
                    data = _network(cached, address)
                    if data:
                        return data | {"source": _SOURCE, "cached": True, "observed_utc": stamp.isoformat()}
            except (ValueError, KeyError, TypeError):
                pass
        data, status = self._get("network-info", edge)
        if data is None:
            return {"status": status, "source": _SOURCE}
        record = _network(data, address)
        if record is None:
            return {"status": "invalid_response", "source": _SOURCE}
        asn = record["origin_asn"]
        if type(asn) is int:
            info, status = self._get("as-overview", f"AS{asn}")
            if status == "interrupted":
                return {"status": status, "source": _SOURCE}
            holder = info.get("holder") if info else None
            if isinstance(holder, str) and _SAFE_HOLDER.fullmatch(holder):
                record["network_operator"] = holder
        record |= {"source": _SOURCE, "observed_utc": _now().isoformat()}
        self.data[edge] = record
        self.dirty = True
        return record | {"cached": False}

    def save(self):
        if not self.dirty or not self.writable:
            return
        self.path.parent.mkdir(parents=True, exist_ok=True)
        recent = dict(list(self.data.items())[-1024:])
        with NamedTemporaryFile(mode="w", encoding="utf-8", dir=self.path.parent, delete=False) as stream:
            temporary = Path(stream.name)
            json.dump({"schema_version": 1, "entries": recent}, stream, allow_nan=False)
        try:
            temporary.replace(self.path)
        finally:
            temporary.unlink(missing_ok=True)


def _network(data, address):
    try:
        prefix = ip_network(data.get("prefix") or data["network_prefix"])
        raw = data.get("asns", data.get("origin_asns"))
        if not isinstance(raw, list) or address not in prefix:
            return None
        asns = sorted({int(asn) for asn in raw})
        if any(not 1 <= asn <= 4_294_967_295 for asn in asns):
            return None
        holder = data.get("network_operator")
        return {"status": "complete", "network_prefix": str(prefix), "origin_asns": asns,
                "origin_asn": asns[0] if len(asns) == 1 else None,
                "network_operator": holder if isinstance(holder, str) and _SAFE_HOLDER.fullmatch(holder) else None}
    except (ValueError, KeyError, TypeError):
        return None


def _dns_evidence(rows, host, peer, profiles):
    evidence = []
    for row in rows:
        profile = row["profile"]
        identifier = f"{profile['resolver']}/{profile['transport']}/{ip_address(profile['address']).version}"
        if row["name"] != host or peer not in row["addresses"] or identifier not in profiles:
            continue
        # Follow only aliases reachable from the actual question in the accepted lookup.
        aliases = {rr["name"].lower().rstrip("."): rr for attempt in row["attempts"] if attempt["status"] == "answered"
                   for rr in attempt["records"] if rr["type"] == "CNAME"}
        names, current = [], host.lower().rstrip(".")
        while current in aliases and current not in names and len(names) < 16:
            names.append(current)
            alias = aliases[current]
            current = alias["value"].lower().rstrip(".")
            evidence.append({"source": "dns_cname", "profile": identifier, "value": current, "ttl": alias["ttl"]})
    return evidence


def identify(sample: dict, lookups: list[dict], network: dict | None = None) -> dict:
    host = sample["hostname"]
    route = sample["route"]
    peer = route["peer_ip"] if route["status"] == "physical_socket_verified" else None
    evidence = _dns_evidence(lookups, host, peer, sample["profiles"]) if peer else []
    names = [entry["value"] for entry in evidence]
    headers = sample["headers"] if peer and sample["tls_verified"] else {}
    http = set()
    via = headers.get("via", "").lower()
    cache = headers.get("x-cache", "").lower()
    served = headers.get("x-served-by", "").lower()
    if "akamaighost" in cache or "(akamai" in via:
        http.add("Akamai")
    if re.search(r"\bcache-[a-z0-9-]+", served) and "varnish" in via:
        http.add("Fastly")
    # Apple cache hops can sit behind a Fastly or Akamai delivery edge.
    apple_hop = "acdn/" in via and (".apple.com " in via or ".edge.apple " in via)
    if apple_hop and not http:
        http.add("Apple CDN")
    if apple_hop:
        evidence.append({"source": "http_cache_hop", "provider": "Apple CDN", "header": "via"})
    evidence.extend({"source": "http_delivery", "provider": provider} for provider in sorted(http))
    dns = {provider for provider, suffixes in (
        ("Fastly", (".fastly.net",)), ("Akamai", (".akamai.net", ".edgesuite.net", ".akadns.net")),
    ) if any(name.endswith(suffixes) for name in names)}
    apple_alias = any(name.endswith((".aaplimg.com", ".edge.apple")) for name in names)
    if not dns and apple_alias and apple_hop:
        dns.add("Apple CDN")
    external = network or {}
    networks = {6185: "Apple CDN", 714: "Apple CDN", 54113: "Fastly", 20940: "Akamai"}
    supporting = {networks[asn] for asn in external.get("origin_asns", []) if asn in networks}
    if external:
        evidence.append({"source": "network_origin", **external})
    clues = http | dns
    if len(clues) > 1 or (clues and supporting and clues.isdisjoint(supporting)):
        provider, confidence = None, "conflicting"
    elif clues:
        provider = next(iter(clues))
        confidence = "high" if provider in http and provider in (dns | supporting) else "medium" if http else "low"
    else:
        provider, confidence = None, "unknown"
    return {"pathway_id": None, "cdn_hostname": host, "edge_ip": peer,
            "network_prefix": external.get("network_prefix"), "origin_asn": external.get("origin_asn"),
            "network_operator": external.get("network_operator"), "cdn_provider": provider,
            "attribution_evidence": evidence, "attribution_confidence": confidence,
            "observation_timestamp": sample["started_utc"]}
