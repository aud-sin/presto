import json
import os
import socket
import struct
import subprocess
import sys
from dataclasses import dataclass, field
from ipaddress import ip_address

from presto.model import PrestoError

_INVENTORY = r"""
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
$physical = @(Get-NetAdapter -Physical | Where-Object Status -eq Up |
    Select-Object Name, @{Name='InterfaceIndex'; Expression={$_.ifIndex}}, InterfaceDescription)
$addresses = @(Get-NetIPAddress | Where-Object AddressState -eq Preferred |
    Select-Object InterfaceIndex, IPAddress, SkipAsSource)
$interfaces = @(Get-NetIPInterface | Select-Object InterfaceIndex, InterfaceAlias,
    AddressFamily, InterfaceMetric)
$routes = @(Get-NetRoute -PolicyStore ActiveStore |
    Select-Object InterfaceIndex, InterfaceAlias, DestinationPrefix, RouteMetric)
$settings = Get-ItemProperty 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Internet Settings' `
    -ErrorAction SilentlyContinue
@{ physical = $physical; addresses = $addresses; interfaces = $interfaces; routes = $routes;
   proxy_enabled = [bool]$settings.ProxyEnable; pac_present = [bool]$settings.AutoConfigURL } |
    ConvertTo-Json -Depth 4 -Compress
"""

_DEFAULTS = {"0.0.0.0/0": 4, "::/0": 6}
_CATCH_ALL = {**_DEFAULTS, "0.0.0.0/1": 4, "128.0.0.0/1": 4, "::/1": 6, "8000::/1": 6}


@dataclass(frozen=True)
class Interface:
    index: int
    name: str
    description: str
    addresses: tuple[str, ...]
    default_metrics: dict[int, int]

    def supports(self, family: int) -> bool:
        return any(
            ip_address(value).version == family and not ip_address(value).is_link_local
            for value in self.addresses
        )


@dataclass
class RouteEvidence:
    requested_interface: int | None = None
    verified_interface: int | None = None
    source_ip: str | None = None
    target_ip: str | None = None
    target_port: int | None = None
    peer_ip: str | None = None
    peer_port: int | None = None
    status: str = "unverified"
    upstream: str = "unverified"


@dataclass
class Environment:
    interfaces: list[Interface]
    virtual_routes: list[dict]
    proxy_enabled: bool
    pac_present: bool
    proxy_environment: list[str] = field(default_factory=list)

    def select(self, selector: str | None) -> Interface:
        if selector is not None:
            matches = [i for i in self.interfaces if selector.casefold() in (str(i.index), i.name.casefold())]
            if len(matches) == 1:
                return matches[0]
            raise PrestoError("The selected active physical interface could not be identified uniquely.")
        if self.interfaces:
            return min(self.interfaces, key=lambda i: (
                not bool(i.default_metrics), min(i.default_metrics.values(), default=0), i.index,
            ))
        raise PrestoError("Windows reported no active physical interface with a preferred IP address.")


def parse_inventory(data: dict) -> Environment:
    metrics = {(row["InterfaceIndex"], row["AddressFamily"]): row["InterfaceMetric"]
               for row in data["interfaces"]}
    physical = {row["InterfaceIndex"] for row in data["physical"]}
    defaults: dict[int, dict[int, int]] = {}
    virtual = []
    for route in data["routes"]:
        index, prefix = route["InterfaceIndex"], route["DestinationPrefix"]
        if prefix in _DEFAULTS and index in physical:
            family = _DEFAULTS[prefix]
            cost = route["RouteMetric"] + metrics.get((index, 2 if family == 4 else 23), 0)
            costs = defaults.setdefault(index, {})
            costs[family] = min(costs.get(family, cost), cost)
        if prefix in _CATCH_ALL and index not in physical:
            virtual.append({"interface": route["InterfaceAlias"], "index": index, "prefix": prefix})
    interfaces = []
    for adapter in data["physical"]:
        index = adapter["InterfaceIndex"]
        addresses = tuple(row["IPAddress"].split("%", 1)[0] for row in data["addresses"]
                          if row["InterfaceIndex"] == index and not row["SkipAsSource"])
        if addresses:
            interfaces.append(Interface(index, adapter["Name"], adapter["InterfaceDescription"], addresses,
                                        defaults.get(index, {})))
    return Environment(interfaces, virtual, data["proxy_enabled"], data["pac_present"],
                       sorted(key for key in os.environ if key.lower() in {
                           "http_proxy", "https_proxy", "all_proxy", "no_proxy",
                       }))


def inventory() -> Environment:
    if sys.platform != "win32":
        raise PrestoError("Network measurements require Windows.")
    try:
        result = subprocess.run(
            ["powershell.exe", "-NoProfile", "-NonInteractive", "-Command", _INVENTORY],
            capture_output=True, check=True, timeout=20, encoding="utf-8", errors="replace",
        )
        return parse_inventory(json.loads(result.stdout))
    except (OSError, subprocess.SubprocessError, ValueError, KeyError):
        raise PrestoError("Windows network inventory is unavailable. Check access to the NetTCPIP cmdlets.") from None


def connect(peer: str, port: int, kind: int, timeout: float, interface: Interface | None,
            evidence: RouteEvidence) -> socket.socket:
    version = ip_address(peer).version
    family = socket.AF_INET if version == 4 else socket.AF_INET6
    evidence.target_ip, evidence.target_port = peer, port
    evidence.requested_interface = interface.index if interface else None
    sock = socket.socket(family, kind)
    try:
        sock.settimeout(timeout)
        if interface:
            if not interface.supports(version):
                raise PrestoError(f"The selected interface has no usable IPv{version} source address.")
            level = socket.IPPROTO_IP if version == 4 else socket.IPPROTO_IPV6
            # Winsock takes IPv4 indices in network order and IPv6 indices in host order.
            sock.setsockopt(level, 31, struct.pack("!I" if version == 4 else "=I", interface.index))
            index = struct.unpack("=I", sock.getsockopt(level, 31, 4))[0]
            if index != interface.index:
                raise PrestoError("Winsock did not confirm the requested interface index.")
            evidence.verified_interface = index
        sock.connect((peer, port))
        evidence.source_ip = sock.getsockname()[0]
        evidence.peer_ip, evidence.peer_port = sock.getpeername()[:2]
        if ip_address(evidence.peer_ip) != ip_address(peer) or evidence.peer_port != port:
            raise PrestoError("The connected peer does not match the requested address and port.")
        if interface:
            if ip_address(evidence.source_ip.split("%", 1)[0]) not in map(ip_address, interface.addresses):
                raise PrestoError("The socket source is absent from the selected physical interface.")
            evidence.status = "physical_socket_verified"
        else:
            evidence.status = "system_route_unverified"
        return sock
    except BaseException:
        sock.close()
        raise
