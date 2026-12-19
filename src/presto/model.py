from contextlib import contextmanager
from dataclasses import dataclass, field
from ipaddress import ip_address, ip_network
from urllib.parse import urlsplit


class PrestoError(Exception):
    """An expected operational error with a publishable message."""


class BudgetExhausted(PrestoError):
    pass


_FAKE_RANGES = tuple(map(ip_network, ("198.18.0.0/15", "2001:2::/48")))


def address_issue(value: str) -> str | None:
    address = ip_address(value.split("%", 1)[0])
    address = getattr(address, "ipv4_mapped", None) or address
    if any(address in network for network in _FAKE_RANGES):
        return "possible_fake_ip"
    if not address.is_global or address.is_multicast or address.is_reserved:
        return "non_public_address"
    return None


def https_url(value: str):
    try:
        url = urlsplit(value)
        if url.scheme != "https" or not url.hostname or url.username is not None or url.password is not None:
            raise ValueError
        if url.port == 0 or not value.isascii() or any(ord(char) <= 32 or ord(char) == 127 for char in value):
            raise ValueError
        return url
    except ValueError:
        raise PrestoError("Expected a public HTTPS URL without credentials.") from None


@dataclass(frozen=True)
class ByteRange:
    start: int
    length: int

    @property
    def end(self) -> int:
        return self.start + self.length - 1


@dataclass
class Budget:
    max_bytes: int
    max_requests: int
    bytes_received: int = 0
    requests: dict[str, int] = field(default_factory=dict)

    @property
    def remaining(self) -> int:
        return self.max_bytes - self.bytes_received

    @property
    def remaining_requests(self) -> int:
        return self.max_requests - sum(self.requests.values())

    def fits(self, size: int, requests: int) -> bool:
        return size <= self.remaining and requests <= self.remaining_requests

    def begin(self, kind: str) -> None:
        if self.remaining_requests <= 0:
            raise BudgetExhausted("The request limit has been reached.")
        self.requests[kind] = self.requests.get(kind, 0) + 1

    def receive(self, length: int) -> None:
        if not 0 <= length <= self.remaining:
            raise ValueError("Payload exceeds the remaining budget.")
        self.bytes_received += length

    @contextmanager
    def http(self, kind: str, cap: int):
        if self.remaining <= 0:
            raise BudgetExhausted("The payload limit has been reached.")
        self.begin(kind)
        yield min(self.remaining, cap)

    def public_record(self) -> dict:
        return {"max_bytes": self.max_bytes, "max_requests": self.max_requests,
                "bytes_received": self.bytes_received, "requests": dict(self.requests)}
