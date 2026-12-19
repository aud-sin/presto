import json
import socket
import ssl
import time
from dataclasses import dataclass, field
from datetime import datetime, timezone
from importlib.resources import files
from ipaddress import ip_address

import dns.exception
import dns.flags
import dns.message
import dns.query
import dns.rcode
import dns.rdatatype

from presto.http import Https
from presto.model import BudgetExhausted, PrestoError, address_issue, https_url
from presto.windows import Interface, RouteEvidence, connect


@dataclass(frozen=True)
class Resolver:
    id: str
    name: str
    region: str
    addresses: list[str]
    sources: list[str]
    dot: str | None = None
    doh: str | None = None


def resolvers() -> dict[str, Resolver]:
    values = json.loads(files("presto").joinpath("data", "resolvers.json").read_text(encoding="utf-8"))
    return {item["id"]: Resolver(**item) for item in values}


@dataclass(frozen=True)
class Profile:
    resolver: str
    transport: str
    address: str
    endpoint: str | None = None

    @property
    def id(self) -> str:
        return f"{self.resolver}/{self.transport}/{ip_address(self.address).version}"


def profiles(selected: list[Resolver], transports: list[str], endpoint_families: list[int]) -> list[Profile]:
    result = []
    for provider in selected:
        for transport in transports:
            endpoint = {"doh": provider.doh, "dot": provider.dot}.get(transport)
            if transport in {"doh", "dot"} and not endpoint:
                continue
            for family in endpoint_families:
                address = next((ip for ip in provider.addresses if ip_address(ip).version == family), None)
                if address:
                    result.append(Profile(provider.id, transport, address, endpoint))
    return result


@dataclass
class Attempt:
    transport: str
    name: str
    record_type: str
    route: RouteEvidence = field(default_factory=RouteEvidence)
    status: str = "network_error"
    detail: str | None = None
    elapsed_ms: float = 0.0
    rcode: str | None = None
    records: list[dict] = field(default_factory=list)
    issues: list[str] = field(default_factory=list)
    tls_verified: bool = False
    started_utc: str | None = None
    fallback_reason: str | None = None


@dataclass
class Lookup:
    profile: Profile
    name: str
    record_type: str
    status: str = "no_data"
    addresses: list[str] = field(default_factory=list)
    attempts: list[Attempt] = field(default_factory=list)
    elapsed_ms: float = 0.0


class Dns:
    def __init__(self, https: Https, timeout: float, probe_delay: float):
        self.https = https
        self.timeout = timeout
        self.probe_delay = probe_delay

    def _attempt(self, name: str, record_type: str, profile: Profile, transport: str,
                 interface: Interface | None) -> tuple[Attempt, dns.message.Message | None]:
        attempt = Attempt(transport, name, record_type, started_utc=datetime.now(timezone.utc).isoformat())
        message = dns.message.make_query(name, record_type)
        response = None
        started = time.monotonic()
        try:
            if transport == "doh":
                result, data, _ = self.https.request(
                    profile.endpoint, "dns_doh", 65_535, interface=interface, peer=profile.address,
                    keep_body=True, timeout_s=self.timeout, post=message.to_wire(), headers={
                        "Content-Type": "application/dns-message", "Accept": "application/dns-message",
                    },
                )
                attempt.route, attempt.tls_verified = result.route, result.tls_verified
                if result.status != "complete":
                    attempt.status, attempt.detail = result.status, result.detail
                    return attempt, None
                if result.headers.get("content-type", "").split(";", 1)[0].strip().lower() != "application/dns-message":
                    raise dns.exception.FormError
                response = dns.message.from_wire(data)
            else:
                port = 853 if transport == "dot" else 53
                kind = socket.SOCK_DGRAM if transport == "udp" else socket.SOCK_STREAM
                self.https.budget.begin(f"dns_{transport}")
                with connect(profile.address, port, kind, self.timeout, interface, attempt.route) as sock:
                    remaining = self.timeout - (time.monotonic() - started)
                    if remaining <= 0:
                        raise TimeoutError
                    if transport == "dot":
                        sock.settimeout(remaining)
                        with self.https.context.wrap_socket(sock, server_hostname=profile.endpoint) as secure:
                            attempt.tls_verified = True
                            secure.setblocking(False)
                            response = dns.query.tcp(message, profile.address, self._remaining(started),
                                                     port=port, sock=secure)
                    else:
                        sock.setblocking(False)
                        if transport == "udp":
                            response = dns.query.udp(message, profile.address, remaining, sock=sock,
                                                     raise_on_truncation=True)
                        else:
                            response = dns.query.tcp(message, profile.address, remaining, sock=sock)
            if not message.is_response(response):
                raise dns.exception.FormError
            attempt.rcode = dns.rcode.to_text(response.rcode())
            attempt.status = "answered" if attempt.rcode == "NOERROR" else attempt.rcode.lower()
            for rrset in response.answer:
                if rrset.rdtype not in (dns.rdatatype.A, dns.rdatatype.AAAA, dns.rdatatype.CNAME):
                    continue
                for record in rrset:
                    issue = address_issue(record.address) if hasattr(record, "address") else None
                    attempt.records.append({"name": rrset.name.to_text(),
                                            "type": dns.rdatatype.to_text(rrset.rdtype),
                                            "ttl": rrset.ttl, "value": record.to_text(), "issue": issue})
                    if issue and issue not in attempt.issues:
                        attempt.issues.append(issue)
            return attempt, response
        except BudgetExhausted as error:
            attempt.status, attempt.detail = "budget_limited", str(error)
        except dns.message.Truncated:
            attempt.status = "truncated"
        except (dns.exception.Timeout, TimeoutError):
            attempt.status = "timeout"
        except (dns.exception.DNSException, EOFError):
            attempt.status = "invalid_response"
        except PrestoError as error:
            attempt.detail = str(error)
        except ssl.SSLError:
            attempt.status = "tls_error"
        except OSError:
            attempt.status = "network_error"
        finally:
            attempt.elapsed_ms = (time.monotonic() - started) * 1000
            if self.probe_delay and attempt.status != "budget_limited":
                time.sleep(self.probe_delay)
        return attempt, None

    def _remaining(self, started: float) -> float:
        remaining = self.timeout - (time.monotonic() - started)
        if remaining <= 0:
            raise TimeoutError
        return remaining

    def lookup(self, name: str, record_type: str, profile: Profile, interface: Interface | None,
               *, fallback: bool = True) -> Lookup:
        if profile.transport == "doh":
            https_url(profile.endpoint)
        lookup = Lookup(profile, name, record_type)
        seen = set()
        current = name
        for _ in range(8):
            if current.casefold().rstrip(".") in seen:
                lookup.status = "cname_loop"
                break
            seen.add(current.casefold().rstrip("."))
            attempt, response = self._attempt(current, record_type, profile, profile.transport, interface)
            lookup.attempts.append(attempt)
            if fallback and profile.transport == "udp" and attempt.status in {"truncated", "timeout", "network_error"}:
                reason = attempt.status
                attempt, response = self._attempt(current, record_type, profile, "tcp", interface)
                attempt.fallback_reason = reason
                lookup.attempts.append(attempt)
            lookup.status = attempt.status
            if attempt.status != "answered" or response is None:
                break
            try:
                # Use only records reached from the question, while retaining all observed answers.
                chain = response.resolve_chaining()
            except dns.exception.DNSException:
                lookup.status = "invalid_response"
                break
            if chain.answer:
                addresses = [record.address for record in chain.answer]
                lookup.addresses = list(dict.fromkeys(address for address in addresses if not address_issue(address)))
                lookup.status = "resolved" if lookup.addresses else "anomalous_answer"
                break
            current = chain.canonical_name.to_text()
            lookup.status = "no_data"
            if not chain.cnames:
                if any(record["type"] == record_type for record in attempt.records):
                    attempt.issues.append("unrelated_address_answer")
                    lookup.status = "anomalous_answer"
                break
        else:
            lookup.status = "cname_limit"
        lookup.elapsed_ms = sum(attempt.elapsed_ms for attempt in lookup.attempts)
        return lookup


def answer_changes(rounds: list[dict]) -> dict:
    series, shared = {}, []
    for round_ in rounds:
        edges = {}
        for lookup in round_["dns"]:
            profile = lookup["profile"]
            profile_id = f"{profile['resolver']}/{profile['transport']}/{ip_address(profile['address']).version}"
            host, record_type = lookup["name"], lookup["record_type"]
            addresses = sorted(lookup["addresses"])
            key = (round_.get("group"), host, record_type, profile_id)
            if lookup["status"] == "resolved":
                series.setdefault(key, {}).setdefault(tuple(addresses), []).append(round_["number"])
            for address in addresses:
                edges.setdefault((host, record_type, address), set()).add(profile_id)
        shared.extend({"round": round_["number"], "group": round_.get("group"), "hostname": host,
                       "record_type": record_type, "edge_ip": address, "profiles": sorted(owners)}
                      for (host, record_type, address), owners in sorted(edges.items()) if len(owners) > 1)
    changes = [{"group": group, "hostname": host, "record_type": kind, "profile": profile,
                "answer_sets": [{"addresses": list(addresses), "rounds": observations}
                                for addresses, observations in sets.items()]}
               for (group, host, kind, profile), sets in series.items() if len(sets) > 1]
    return {"shared_nodes": shared, "address_set_changes": changes}
