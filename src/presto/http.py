import http.client
import re
import socket
import ssl
import time
from dataclasses import asdict, dataclass, field
from datetime import datetime, timezone
from hashlib import sha256
from queue import Empty, Queue
from threading import Event, Lock, Thread, Timer

from presto import __version__
from presto.model import Budget, ByteRange, PrestoError, address_issue, https_url
from presto.windows import Interface, RouteEvidence, connect

_CONTENT_RANGE = re.compile(r"bytes (\d+)-(\d+)/(\d+|\*)")
_OBSERVED_HEADERS = frozenset({
    "content-length", "content-range", "content-type", "age", "via", "x-cache", "x-cache-hits",
    "x-served-by", "cf-cache-status", "server", "accept-ranges", "cache-control",
})
_PRIVATE_HEADER_TEXT = re.compile(r"(?i)\b(?:https?://\S+|\S+\?\S+|(?:bearer|basic)\s+[\w./+=-]+)")
_SYSTEM_DNS_SLOT = Lock()


@dataclass
class Transfer:
    hostname: str
    route: RouteEvidence = field(default_factory=RouteEvidence)
    status: str = "network_error"
    detail: str | None = None
    http_status: int | None = None
    tls_verified: bool = False
    tls_version: str | None = None
    tcp_s: float | None = None
    tls_s: float | None = None
    ttfb_s: float | None = None
    total_s: float = 0.0
    bytes_received: int = 0
    expected_bytes: int | None = None
    headers: dict[str, str] = field(default_factory=dict)
    started_utc: str | None = None
    sha256: str | None = None

    def record(self) -> dict:
        result = asdict(self)
        result["end_to_end_mbps"] = goodput(self.bytes_received, self.total_s)
        result["payload_mbps"] = (goodput(self.bytes_received, self.total_s - self.ttfb_s)
                                  if self.ttfb_s is not None else None)
        return result


def goodput(size: int, seconds: float) -> float | None:
    return size * 8 / (seconds * 1_000_000) if size and seconds > 0 else None


def response_length(status: int, headers: dict[str, str], span: ByteRange | None) -> int | None:
    value = headers.get("content-length")
    length = None if value is None else int(value)
    if length is not None and length < 0:
        raise ValueError("Invalid Content-Length.")
    if span is None:
        if status != 200:
            raise ValueError("A complete response requires HTTP 200.")
        return length
    match = _CONTENT_RANGE.fullmatch(headers.get("content-range", ""))
    if status != 206 or not match:
        raise ValueError("The server did not honour the requested byte range.")
    start, end = int(match[1]), int(match[2])
    if (start, end) != (span.start, span.end) or (match[3] != "*" and int(match[3]) <= end):
        raise ValueError("Content-Range does not match the requested byte range.")
    if length is not None and length != span.length:
        raise ValueError("Content-Length does not match the requested byte range.")
    return span.length


def _connect_system(host: str, port: int, deadline: float, evidence: RouteEvidence) -> socket.socket:
    peers = _system_peers(host, port, deadline)
    for peer in dict.fromkeys(peer[4][0] for peer in peers):
        if address_issue(peer) == "non_public_address":
            continue
        timeout = min(4, _remaining(deadline))
        try:
            return connect(peer, port, socket.SOCK_STREAM, timeout, None, evidence)
        except OSError:
            continue
    raise PrestoError("No usable system-route connection to the discovery host.")


def _system_peers(host: str, port: int, deadline: float) -> list:
    if not _SYSTEM_DNS_SLOT.acquire(timeout=_remaining(deadline)):
        raise TimeoutError
    result = Queue(maxsize=1)

    def resolve():
        try:
            result.put(socket.getaddrinfo(host, port, type=socket.SOCK_STREAM))
        except OSError as error:
            result.put(error)
        finally:
            _SYSTEM_DNS_SLOT.release()

    try:
        Thread(target=resolve, daemon=True).start()
    except RuntimeError:
        _SYSTEM_DNS_SLOT.release()
        raise
    try:
        peers = result.get(timeout=_remaining(deadline))
    except Empty:
        raise TimeoutError from None
    if isinstance(peers, OSError):
        raise peers
    return peers


def _remaining(deadline: float) -> float:
    remaining = deadline - time.monotonic()
    if remaining <= 0:
        raise TimeoutError
    return remaining


class Https:
    def __init__(self, budget: Budget, timeout: float):
        self.budget = budget
        self.timeout = timeout
        self.context = ssl.create_default_context()

    def request(self, url: str, kind: str, cap: int, *, interface: Interface | None = None,
                peer: str | None = None, span: ByteRange | None = None, keep_body: bool = False,
                post: bytes | None = None, headers: dict[str, str] | None = None,
                timeout_s: float | None = None, hash_body: bool = False) -> tuple[Transfer, bytes, str | None]:
        target = https_url(url)
        if peer is not None and (interface is None or address_issue(peer)):
            raise PrestoError("A pinned HTTPS request requires a physical interface and a public peer.")
        with self.budget.http(kind, cap) as limit:
            return self._request(target, limit, cap, interface, peer, span, keep_body, post, headers,
                                 timeout_s, hash_body)

    def _request(self, target, limit, cap, interface, peer, span, keep_body, post, headers, timeout_s, hash_body):
        host, port = target.hostname, target.port or 443
        result = Transfer(host, started_utc=datetime.now(timezone.utc).isoformat())
        body = bytearray()
        digest = sha256() if hash_body else None
        location = None
        started = time.monotonic()
        deadline = started + (self.timeout if timeout_s is None else timeout_s)
        expired = Event()

        try:
            plain = (connect(peer, port, socket.SOCK_STREAM, _remaining(deadline), interface, result.route)
                     if peer else _connect_system(host, port, deadline, result.route))
            with plain:
                result.tcp_s = time.monotonic() - started
                plain.settimeout(_remaining(deadline))
                with self.context.wrap_socket(plain, server_hostname=host) as secured:
                    result.tls_s = time.monotonic() - started
                    result.tls_verified = True
                    result.tls_version = secured.version()

                    def interrupt() -> None:
                        expired.set()
                        try:
                            secured.shutdown(socket.SHUT_RDWR)
                        except OSError:
                            pass

                    secured.settimeout(_remaining(deadline))
                    timer = Timer(_remaining(deadline), interrupt)
                    timer.daemon = True
                    timer.start()
                    try:
                        request_path = target.path or "/"
                        if target.query:
                            request_path += "?" + target.query
                        host_header = f"[{host}]" if ":" in host else host
                        if port != 443:
                            host_header += f":{port}"
                        request_headers = {"Host": host_header, "User-Agent": f"Presto/{__version__}",
                                           "Accept-Encoding": "identity", "Connection": "close"}
                        request_headers.update(headers or {})
                        if span:
                            request_headers["Range"] = f"bytes={span.start}-{span.end}"
                        connection = http.client.HTTPConnection(host, port)
                        connection.sock = secured
                        connection.request("GET" if post is None else "POST", request_path, post, request_headers)
                        with http.client.HTTPResponse(secured) as response:
                            if response.fp.peek(1):
                                result.ttfb_s = time.monotonic() - started
                            response.begin()
                            location = response.getheader("Location")
                            self._receive(response, result, body if keep_body else None, span, limit, deadline,
                                          digest=digest, budget_bound=limit < cap)
                    finally:
                        timer.cancel()
        except TimeoutError:
            result.status, result.detail = "timeout", "The request deadline expired."
        except ssl.SSLError:
            result.status, result.detail = "tls_error", "The TLS connection or certificate check failed."
        except (OSError, http.client.HTTPException):
            result.status = "incomplete" if result.http_status else "network_error"
            result.detail = "The connection ended before the response was complete."
        except PrestoError as error:
            result.detail = str(error)
        except KeyboardInterrupt:
            result.status, result.detail = "interrupted", "The request was interrupted."
        finally:
            result.total_s = time.monotonic() - started
        if expired.is_set() and result.status != "interrupted":
            result.status, result.detail = "timeout", "The request deadline expired."
        if result.status == "complete" and digest is not None:
            result.sha256 = digest.hexdigest()
        return result, bytes(body), location

    def _receive(self, response: http.client.HTTPResponse, result: Transfer, body: bytearray | None,
                 span: ByteRange | None, limit: int, deadline: float, *, digest=None, budget_bound=None) -> None:
        result.http_status = response.status
        response_headers = {key.lower(): value for key, value in response.getheaders()}
        result.headers = {key: _PRIVATE_HEADER_TEXT.sub("[redacted]", value)
                          for key, value in response_headers.items() if key in _OBSERVED_HEADERS}
        if not 200 <= response.status < 300:
            result.status, result.detail = "http_error", f"HTTP {response.status}."
            return
        if response_headers.get("content-encoding", "identity").lower() != "identity":
            result.status, result.detail = "invalid_response", "The server used an unexpected content encoding."
            return
        content_lengths = response.headers.get_all("Content-Length", [])
        if len(set(content_lengths)) > 1 or (content_lengths and "transfer-encoding" in response_headers):
            result.status, result.detail = "invalid_response", "The response supplied conflicting length information."
            return
        if span and not content_lengths and response.chunked:
            result.status, result.detail = "invalid_range", "A bounded range requires an explicit length or EOF."
            return
        try:
            result.expected_bytes = response_length(response.status, response_headers, span)
        except ValueError:
            result.status = "invalid_range" if span else "invalid_response"
            result.detail = "The status or framing did not match the requested resource."
            return
        while result.bytes_received < limit and (result.expected_bytes is None
                                                 or result.bytes_received < result.expected_bytes):
            _remaining(deadline)
            remaining = min(limit - result.bytes_received,
                            (result.expected_bytes or limit) - result.bytes_received)
            chunk = response.read1(min(65_536, remaining))
            if not chunk:
                break
            self.budget.receive(len(chunk))
            result.bytes_received += len(chunk)
            if body is not None:
                body.extend(chunk)
            if digest is not None:
                digest.update(chunk)
        if result.bytes_received and (result.bytes_received == result.expected_bytes
                                      or (result.expected_bytes is None and response.isclosed())):
            result.status = "complete"
        elif result.bytes_received == limit:
            limited = self.budget.remaining == 0 if budget_bound is None else budget_bound
            result.status = "budget_limited" if limited else "payload_limit"
            result.detail = "The payload limit was reached before completion."
        else:
            result.status, result.detail = "incomplete", "The response ended before the expected payload arrived."
