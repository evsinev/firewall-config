---
title: BGP-routed hosts
description: Describing hosts that get their routes by BGP instead of a static gateway - service address on dummy0, two networks, a router pair - and what the generator derives from it.
sidebar:
  order: 6
---

Some estates have no static gateways. Every server has a **service address** on `dummy0` (a `/32`),
two links into two independent networks (A and B, each with its own switch) and BGP sessions with a
pair of routers over both links. Inside a zone servers talk directly; between zones and to the
internet they go through the routers. Which router and which network a packet takes is decided by
BGP and BFD at run time.

None of that fits `gw:`. Such a host is described with **`routers:`**, and the generator derives
everything else - the rules of the flows, the BGP/BFD/VRRP/conntrackd sessions, anti-spoofing on the
routers and the BIRD configuration.

```mermaid
graph TD
  wan["WAN, VIP on vrrp.17"]
  r1["router-1"] ---|sync: iBGP, BFD, conntrackd| r2["router-2"]
  wan --- r1
  wan --- r2
  r1 ---|VLAN 2xx, network A| s1["server zone x<br/>eth0 10.117.x.y"]
  r1 ---|VLAN 2xx, network B| s1b["eth1 10.118.x.y"]
  r2 --- s1
  r2 --- s1b
  s1 -.- d["dummy0 10.116.x.y/32<br/>service address"]
  s1b -.- d
```

The examples below use the documentation ranges of `src/test/resources/bgp-network`, the fixture this
page is tested against.

## A routed host

```yaml title="hosts/internal/srv-pro-1.yml"
routers: [pfw-1, pfw-2]      # instead of gw: who routes for this host by BGP

interfaces:
- name:    dummy0
  ip:      10.116.20.21
  netmask: 32
  role:    service           # the service address: other hosts connect to it, the host sends from it
- name: eth0                 # network A - the first link is network A
  ip:   10.117.20.21
- name: eth1                 # network B
  ip:   10.118.20.21

services:
- url:    http 8020
  name:   proc
  access: [srv-ui-*, srv-pro-*]
```

- `role: service` makes `dummy0` the host's default address whatever its position, so services and
  the rules of other hosts use it.
- Every link must share a network with **one** interface of each router - that is where the BGP
  session runs. A router with no interface, or with two, in that network is a load error.
- The **zone** is the third octet of the service address (`10.116.20.21` → zone 20). It names the BFD
  key of the zone and decides who are neighbours.

## A router

```yaml title="hosts/internal/pfw-1.yml (abridged)"
gw: 203.0.113.1              # routers keep a static gateway

interfaces:
- name:    eno2
  ip:      203.0.113.2
  netmask: 29
  vmac:    vrrp.17           # keepalived use_vmac: packets to the VIP arrive on vrrp.17
  vips:
  - ip:    203.0.113.4
    names: vip.bgp.example
- name:    enp1s0f1
  ip:      10.117.0.1
  netmask: 30
  role:    sync              # the direct link to the other router
- name: eno1.220             # zone 20, network A
  ip:   10.117.20.2
- name: enp1s0f3.220         # zone 20, network B
  ip:   10.118.20.2
```

A host is a router when another host lists it in `routers:`. Routers of one host are a pair: each
needs an interface with `role: sync`, and the two sync interfaces share a network.

## `routing.yml`

Required as soon as one host has `routers:`.

```yaml title="routing.yml"
as_routers:      65001
as_hosts:        65002
internal_nets:   [10.116.0.0/16, 10.117.0.0/16, 10.118.0.0/16]
service_net:     10.116.0.0/16
install_server:  pfw-1            # DHCP, TFTP and HTTP of the network installation
bfd_interval:    100 ms
bfd_multiplier:  3
error_wait_time: 1, 60
preferences:                      # per router, per link of the host (A, B)
  pfw-1: [140, 130]
  pfw-2: [120, 110]
```

## What is derived

| What | Where | Rules |
|---|---|---|
| Flows between zones | both routers | `FORWARD` by addresses, **without** `-i/-o` - A, B or the sync link |
| Flows inside a zone | — | none on the routers: the hosts share a link network |
| Flows with the outside | both routers | the external side keeps its interface: out of the WAN, in over the vmac; DNAT only `-i <vmac>` and only for packets whose original destination was the published address |
| A routed host's `INPUT` | the host | by `-d <service address>`, no `-i dummy0` |
| A router as a client | the host | every address it may send from: its address in network A and B of the destination and its sync address |
| BGP, BFD | routers, hosts | per session: interface, both `/32`, direction (the host connects, the router is `passive`), ports, `--ttl-eq 255`, `CT --notrack` in `*raw` and `--ctstate UNTRACKED` in `*filter` |
| BFD inside a zone | hosts | over every shared network |
| iBGP, BFD, conntrackd | routers | over the sync link only |
| VRRP | routers | from the real address of the pair's interface to `224.0.0.18`, TTL 255 |
| Anti-spoofing | routers | a `*raw` chain per zone VLAN: its network and the service addresses linked into it, then `DROP`; the WAN and its vmac drop the internal networks |
| Installation | install server | DHCP (discover, request, rebinding), TFTP via the conntrack helper, HTTP - on network A of every zone |
| `INVALID` in `FORWARD` | routers | dropped quietly, before the tcp-reset tail |

Nothing of this is declared per host, and a description without `routers:` gets none of it - the
MSK-style estates generate byte for byte as before.

## What stays with ansible

The generator writes iptables (IPv4) and BIRD. `dummy0`, `rp_filter`, the permanent `unreachable`
routes, keepalived (it enables `default_out`), conntrackd and `ip6tables` stay with ansible - see
[Limitations](/firewall-config/internals/limitations/#bgp-routed-descriptions).

## The office stand: overlays

`overlays/<name>/` holds files that replace the files with the same path - only `hosts/**.yml` and
`routing.yml`. An overlaid host must keep the interface names of its base file.

```sh
java -Dfirewall.overlay=office -jar firewall-config.jar . group-internal gen-office
java -cp firewall-config.jar com.payneteasy.firewall.MainBird . bird-office --overlay office
```

External hosts can name the VIP in `gw:` (`gw: vip.bgp.example`), so an overlay that moves the VIP
does not need a copy of every external host.

## Next

- [BIRD](/firewall-config/generators/bird/) - the BIRD configuration of the same description.
- [Rule derivation](/firewall-config/internals/packet-derivation/#routed-bgp-hosts) - the algorithm.
- [Limitations](/firewall-config/internals/limitations/#bgp-routed-descriptions) - what it does not cover.
