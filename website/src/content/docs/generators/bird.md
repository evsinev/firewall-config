---
title: BIRD
description: BIRD 3 configurations of the routers and the BGP-routed hosts, as Jinja templates for ansible, and topology.json for the inventory check.
sidebar:
  order: 8
---

`MainBird` writes the BIRD 3 configuration of every router and every [routed host](/firewall-config/configuration/bgp-routing/)
of a description, and a `topology.json` with what the description says about them.

```sh
mkdir -p bird-dc
java -cp firewall-config.jar com.payneteasy.firewall.MainBird . bird-dc
java -cp firewall-config.jar com.payneteasy.firewall.MainBird . bird-office --overlay office
```

## Keys stay in ansible

The output is `<host>.conf.j2`, a Jinja template: every password is a call

```text
password "{{ key('bgp-srv|srv-pro-1', 40) }}";
```

and the file defines the `key` macro - `sha256(ROUTING_MASTER_KEY | label)`, 40 characters for TCP MD5,
20 for BFD. ansible's `template` module computes the keys when it renders the file; firewall-config
never sees the master key. The labels are the ones the hand-written `bird.conf.j2` of ansible-spb-1
used, so a host on the generated configuration and a host still on the old one agree on every key.

## What is in it

The configuration reproduces the hand-written template line for line - device, BFD, the internal
networks, `default_out` (keepalived enables and disables it by that name), `error wait time`,
`ttl security`, TCP MD5, iBGP over the sync link, the kernel export with `krt_prefsrc` - with these
changes:

- **The router is passive.** The host opens the BGP connection; the firewall rules allow only the
  connection to the router's `:179`.
- **Symmetric paths between zones.** A router gives the hosts the `/32` of other zones it learnt from
  the host directly - not over iBGP. A router that lost a zone VLAN stops giving that zone, so both
  directions go through the other router and stateful filtering does not see half a connection.
  The hosts share one AS, so they accept such a route with `allow local as 1` and only with the path
  `<as_routers> <as_hosts>`; their own zone never comes from a router.

## topology.json

```json
[
  { "name": "pfw-1", "router": true, "links": [ … ] },
  { "name": "srv-pro-1", "zone": 20, "service": "10.116.20.21",
    "routers": [ "pfw-1", "pfw-2" ],
    "links": [ { "interface": "eth0", "address": "10.117.20.21" }, … ] }
]
```

ansible compares it with its own inventory before it touches a host: the description and the
inventory must not disagree on names, zones, addresses or routers.

## How it is tested

`src/test/resources/bgp-network/bird-reference` holds the hand-written template rendered by ansible
from an inventory of the same network with a fake key. `BirdParityTest` renders the generated file
the way ansible does and requires the reference plus exactly the changes above, each named in the
test. The generated files were also rendered by ansible itself and parsed by `bird -p` (BIRD 3.4.1).
