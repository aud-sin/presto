import http.client
import io
import json
import socket
import struct
import time

import dns.message
import dns.rrset
import pytest

from presto import windows
from presto.dns import Attempt, Dns, Profile, profiles, resolvers
from presto.http import Https, Transfer, response_length
from presto.model import Budget, BudgetExhausted, ByteRange, PrestoError, address_issue


@pytest.mark.parametrize("peer,source,byte_order", [("8.8.8.8", "10.0.0.2", "!I"),
                                                  ("2001:4860:4860::8888", "2001:db8::2", "=I")])
def test_winsock_binding_verifies_family_source_and_peer(monkeypatch, peer, source, byte_order):
    class Stub:
        def settimeout(self, elapsed):
            pass

        def setsockopt(self, level, option, value):
            assert option == 31 and value == struct.pack(byte_order, 25)

        def getsockopt(self, level, option, length):
            return struct.pack("=I", 25)

        def connect(self, endpoint):
            assert endpoint == (peer, 53)

        def getsockname(self):
            return source, 34567

        def getpeername(self):
            return peer, 53

    monkeypatch.setattr(windows.socket, "socket", lambda family, kind: Stub())
    interface = windows.Interface(25, "WLAN", "Wi-Fi", (source,), {})
    evidence = windows.RouteEvidence()
    windows.connect(peer, 53, socket.SOCK_DGRAM, 1, interface, evidence)
    assert evidence.verified_interface == 25 and evidence.source_ip == source
    assert evidence.status == "physical_socket_verified" and evidence.upstream == "unverified"


def test_adapter_selection_uses_physical_route_cost():
    data = {"physical": [{"Name": name, "InterfaceIndex": index, "InterfaceDescription": name}
                         for name, index in [("WLAN", 25), ("Ethernet", 8)]],
            "addresses": [{"IPAddress": f"10.0.0.{index}", "InterfaceIndex": index, "SkipAsSource": False}
                          for index in [25, 8]],
            "interfaces": [{"InterfaceIndex": index, "AddressFamily": 2, "InterfaceMetric": cost}
                           for index, cost in [(25, 15), (8, 20)]],
            "routes": [{"InterfaceIndex": index, "InterfaceAlias": name, "DestinationPrefix": "0.0.0.0/0",
                        "RouteMetric": 0} for index, name in [(8, "Ethernet"), (25, "WLAN"), (67, "Mihomo")]],
            "proxy_enabled": True, "pac_present": False}
    snapshot = windows.parse_inventory(json.loads(json.dumps(data)))
    assert snapshot.select(None).index == 25
    assert snapshot.select("ethernet").index == 8
    assert snapshot.virtual_routes[0]["index"] == 67


def test_unexpected_socket_source_is_rejected_and_closed(monkeypatch):
    class Stub:
        closed = False

        def settimeout(self, elapsed):
            pass

        def setsockopt(self, level, option, value):
            pass

        def getsockopt(self, level, option, length):
            return struct.pack("=I", 25)

        def connect(self, endpoint):
            pass

        def getsockname(self):
            return "198.18.0.1", 34567

        def getpeername(self):
            return "8.8.8.8", 53

        def close(self):
            self.closed = True

    stub = Stub()
    monkeypatch.setattr(windows.socket, "socket", lambda family, kind: stub)
    interface = windows.Interface(25, "WLAN", "Wi-Fi", ("10.0.0.2",), {})
    evidence = windows.RouteEvidence()
    with pytest.raises(PrestoError, match="socket source is absent"):
        windows.connect("8.8.8.8", 53, socket.SOCK_DGRAM, 1, interface, evidence)
    assert stub.closed and evidence.status == "unverified"


def test_dns_tcp_fallback_preserves_all_public_answers_and_flags_fake_ip(monkeypatch):
    def attempt(self, name, record_type, profile, transport, interface):
        if transport == "udp":
            return Attempt(transport, name, record_type, status="truncated"), None
        reply = dns.message.make_response(dns.message.make_query(name, record_type))
        reply.answer.append(dns.rrset.from_text(name, 30, "IN", "CNAME", "edge.example."))
        reply.answer.append(dns.rrset.from_text("edge.example.", 10, "IN", "A",
                                               "199.232.163.6", "17.253.117.135", "198.18.0.141"))
        return Attempt(transport, name, record_type, status="answered"), dns.message.from_wire(reply.to_wire())

    monkeypatch.setattr(Dns, "_attempt", attempt)
    lookup = Dns(None, 3, 0).lookup("example.com.", "A", Profile("test", "udp", "8.8.8.8"), None)
    assert set(lookup.addresses) == {"199.232.163.6", "17.253.117.135"}
    assert [attempt.status for attempt in lookup.attempts] == ["truncated", "answered"]
    assert address_issue("198.18.0.141") == address_issue("2001:2::1") == "possible_fake_ip"
    assert address_issue("127.0.0.1") == "non_public_address"
    assert address_issue("224.0.0.1") == "non_public_address"


def test_doh_posts_dns_wire_format_to_published_numeric_endpoint():
    class Http:
        def request(self, url, kind, cap, **kwargs):
            assert url == "https://dns.google/dns-query" and kind == "dns_doh"
            assert kwargs["peer"] == "8.8.8.8" and kwargs["timeout_s"] == 2
            assert kwargs["headers"]["Content-Type"] == "application/dns-message"
            question = dns.message.from_wire(kwargs["post"])
            reply = dns.message.make_response(question)
            reply.answer.append(dns.rrset.from_text("example.com.", 15, "IN", "AAAA", "2606:4700::1111"))
            checked = windows.RouteEvidence(status="physical_socket_verified")
            result = Transfer("dns.google", checked, status="complete", tls_verified=True,
                              headers={"content-type": "application/dns-message"})
            return result, reply.to_wire(), None

    google = profiles([resolvers()["google"]], ["doh"], [4])[0]
    result = Dns(Http(), 2, 0).lookup("example.com", "AAAA", google, None)
    assert result.addresses == ["2606:4700::1111"]
    assert result.attempts[0].records[0]["ttl"] == 15
    assert result.attempts[0].tls_verified
    assert not profiles([resolvers()["hinet"]], ["doh"], [4, 6])


@pytest.mark.parametrize("status,headers,span", [(200, {"content-length": "10"}, ByteRange(0, 10)),
                                                 (206, {"content-range": "bytes 8-17/18"}, ByteRange(0, 10)),
                                                 (206, {"content-range": "bytes 0-9/9"}, ByteRange(0, 10))])
def test_does_not_accept_incorrect_ranges(status, headers, span):
    with pytest.raises(ValueError):
        response_length(status, headers, span)


def test_keeps_a_partial_body_and_honours_budget():
    class FakeSocket:
        def makefile(self, mode):
            return io.BytesIO(b"HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\n12345")

    budget = Budget(4, 1)
    client = Https(budget, 5)
    transfer = Transfer("example.com")
    budget.begin("segment")
    body = bytearray()
    with http.client.HTTPResponse(FakeSocket()) as response:
        response.begin()
        client._receive(response, transfer, body, None, 4, time.monotonic() + 5)
    assert transfer.status == "budget_limited" and transfer.bytes_received == 4 and body == b"1234"
    with pytest.raises(BudgetExhausted):
        budget.begin("segment")
