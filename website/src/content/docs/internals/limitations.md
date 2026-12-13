---
title: Limitations
description: The hard-coded assumptions, sharp edges and known gaps, collected in one place.
sidebar:
  order: 3
---

Honest inventory of where the tool leaks. None of it is a blocker in practice — the estates it was
written for run on it — but every item here has surprised somebody.

## Configuration model

### Only `/24` and `/16` netmasks - outside the routed model

For descriptions with static gateways, and for `MainUbuntuBaseSetup`, the network of an address is
still its `/24`. A [routed (BGP) description](/firewall-config/configuration/bgp-routing/) is different:
its rules and BIRD use the exact prefix of every interface (`/32` for `dummy0`, `/30` for a sync link,
`/29` for a WAN), and link networks that overlap without being equal are rejected at load time.

Where the old rule applies, `netmask:` is converted to a long mask only for `MainUbuntuBaseSetup`, and
there it accepts nothing except absent (meaning `/24`) and the literal `16`. Anything else throws:

```
Netmask not supported yet: 25. Please add support to TInterface.getLongNetmask() method
```

Worse, the `/24` assumption is not confined to that one method: `networks.yml` is keyed by `/24`, the
L3 diagram groups by `/24`, and the "same network" suppression filter compares address strings up to
the last dot. A `/25` or `/23` allocation cannot be described faithfully — split it into `/24`s, or
accept that two hosts in different halves of a `/24` are treated as adjacent.

Note that the *supported* `/24` case is the absent one: writing `netmask: 24` explicitly throws too.
Both behaviours are pinned by `ModelBeansTest.onlyAnAbsentNetmaskMeansSlash24` /
`anExplicitSlash24NetmaskThrows`, and the string comparison by `NetworksTest`, so a fix has to
update those tests deliberately rather than trip over them.

### SNAT to a private peer is a per-host flag

The SNAT decision is `isPublicAddress(destination)` **or** `external_peer: true` on the destination
host:

```java
if (isPublicAddress(destinationHost.getDefaultIp()) || destinationHost.external_peer) {
```

`external_peer` exists for partner networks reached over tunnels, where traffic must be translated
even though both ends are RFC 1918. Those destinations used to be a literal list of real addresses
inside `PacketServiceImpl`, marked `// todo hot fix for SNAT`, so adding one meant editing Java and
rebuilding the jar. What is left is the granularity:

- **The flag is per host, not per network.** A whole partner `/24` cannot be declared in one line;
  every host in it needs its own `external_peer: true`. Forgetting one is silent — the flow is still
  derived, it just comes out as a plain `FORWARD` with no translation.
- **It only affects the destination side.** A packet whose *source* is an `external_peer` is not
  treated as public, so it produces no DNAT. That asymmetry is deliberate: making it symmetric would
  turn today's untranslated inbound flows into DNAT, and flows that are already SNAT-ed into the
  `Trying to config both SNAT and DNAT with …` error.

### `findAddress` is not a routing lookup

For a multi-homed source, the address used in the rule is the one sharing the longest **binary prefix**
with the destination. That ignores netmasks and the actual route table, so it is right whenever the
source has a leg in or near the destination's network and can be wrong otherwise.

Concretely: a host with legs in `10.20.20.0/24` and `10.20.6.0/24`, reaching `10.20.2.21`, gets
`10.20.6.31` in the rule — because `6` and `2` share more leading bits than `20` and `2` do — while
Linux will actually send from `10.20.20.31` via the default gateway. The rule then never matches.

The "binary prefix" is in fact computed on the *decimal* rendering of
`Integer.toBinaryString()`, which drops leading zeros, so the comparison is not even a true prefix
length — see `PacketServiceImplTest.testFindAddress`, which pins the current answer for an
out-of-network destination.

Until this is fixed, pin the service to an explicit address (`url: postgres://10.20.20.21`) or keep
multi-homed hosts' extra legs inside networks they genuinely talk to directly.

### Two outputs depend on filesystem listing order

`ConfigDaoYaml` loads hosts in `File.listFiles()` order and never sorts them. Almost everything
downstream sorts before rendering — the packet lists end in `Collections.sort`, access lists go
through a `TreeSet`, the bind forward and reverse zones through a `TreeSet`/`TreeMap` — but two
outputs render hosts in load order directly:

- **`static.zone`** — `MainBind.createServiceZone` collects records into an `ArrayList`.
- **the `<group>_group.wiki` pages** — `WikiServiceImpl.createServersPage` walks `listHosts()`.

Regenerating the same description on macOS (APFS) and Linux (ext4) therefore produces the same
records in a different order in those two files, which shows up as noise in the review diff. The
tests compare them as sets for this reason (`MainBindTest`, `MainWikiTest`). Sorting them in the
generator would be a one-line change, but it rewrites those two files for every existing estate at
once, so it is deliberately left alone.

### Shared named services collide in `static.zone`

`services_links` copies a *named* definition onto many hosts, and `MainBind`'s `static.zone` emits one
`A` record per service `name` per host. Shared base services therefore produce duplicates:

```text
ssh       IN A 10.20.20.11
ssh       IN A 10.20.20.12
ssh       IN A 10.20.2.21
```

Valid DNS, almost certainly not intended. Serve `static.zone` selectively.

### Fields that do nothing

- `dip` on a service is parsed and never used.
- `vrrp-packets` and `linked-vrrp-packets` are computed for every host and passed to `iptables.vm`,
  which does not reference them. VRRP advertisements are consequently **not** permitted by the
  generated rule set — allow protocol 112 to `224.0.0.18` with a
  [`customRules`](/firewall-config/configuration/hosts/#custom-rules) entry if your chain policy would
  otherwise drop them.

### `vrrpPriority` does not reach `keepalived.conf`

`keepalived.mustache` deliberately switches Mustache delimiters so that `{{vrrp_priority}}` is emitted
*literally*, as a placeholder for a downstream templating pass. The `vrrpPriority:` value from the
description is computed and then discarded by the template, and `auth_pass` is the fixed placeholder
`1111`.

There is also a `checkPairedInterface` routine that would reject a VRRP pair whose two members share a
priority — but the call to it is commented out, so that mistake is not caught.

## Command-line surface

### Two conventions, one jar

The older commands take strictly positional arguments, have no `--help`, and report a wrong argument
count as a one-line exception. The newer ones use picocli with `--help` and named options. There is no
single dispatcher: you launch a class by name.

### Nothing creates directories

Output directories must exist. Several commands write to paths fixed relative to the current working
directory — `target/network.diag`, `target/hosts.html`, `target/labels.html`, `test.svg`,
`<prefix>-l2.svg` — so the working convention is to run from inside the configuration directory after
`mkdir -p target`. In CI this is the most common first failure.

### `<prefix>` is required even when unused

Every picocli command inherits `<dir> <prefix>`, so `MainL3Diagram` and `MainExternalServices` demand a
prefix they never read. Pass `current`.

### Site-specific hard-coding

| Command | Assumption |
|---|---|
| `MainBind`, `MainPacketsGraphviz` | Only the group literally named `internal` |
| `MainUbuntuBaseSetup` | `search idea`, `nameserver 10.2.2.21`, `nameserver 10.2.2.22` |
| `MainPacketsGraphviz` | Drops `ntp`, `dns` and some site-specific host prefixes |
| `MainL2Labels` | Rewrites/shortens some host names to fit a label |
| `MainKeepalived` | `auth_pass 1111`, `router_id LVS_DEVEL` |
| `getInputPackets` | Skips an interface literally named `ipmi_nuc` |

## Security

- **`RedmineEasyClient` disables TLS verification** — for an `https://` url it installs a trust-all
  `X509TrustManager` and a hostname verifier that accepts everything. Anything pushed to Redmine
  (`MainWiki`, `CritSoftCollectorMain`, the podman issue creation) travels over a connection whose
  certificate is not checked.
- **API keys are positional arguments**, so they appear in shell history and `ps` output, and in the
  usual arrangement they live in a wrapper script committed to the description repository. Pass them
  from CI secrets and scope the Redmine key narrowly.
- `MainPodmanCheckHardningGuide --redmine-enabled` **creates issues** on every run, with no
  deduplication — re-running duplicates them.

## Build and release

- **Java 8.** `source`/`target` are `1.8`, and CI builds on a JDK 8. The dependencies are current
  but every one of them is pinned to the newest release that still targets Java 8 — `jfreesvg` 3.4.4
  is the last before 4.x requires Java 11, and Dependabot is configured to skip that major bump.
  Raising the language level is plausible (the code itself is modest — streams, `StringJoiner`), but
  it means revisiting those ceilings and the Swing/AWT rendering path.
- **The version in `pom.xml` is meaningless.** It has been `1.1-SNAPSHOT` since 2013; the release
  version comes from the git tag and is stamped into the jar by CI. Nothing is published to a Maven
  repository, so the artifact is only ever consumed as a jar file.
- **Releases are still copies in practice.** The jar is published on
  [Releases](https://github.com/evsinev/firewall-config/releases), but the convention remains that
  each description repository commits the jar it was generated with. Reproducible, but it means
  every site can be on a different version.
- **Coverage is measured over a reduced bundle.** `./mvnw clean verify` fails below 80% line
  coverage, but roughly 31% of `src/main/java` is excluded from the denominator because it cannot be
  unit tested: the Swing L2 editor, the Redmine HTTP clients, `podmancheck`, the `nwdiag`
  subprocess wrapper and thirteen CLI shims that call `System.exit`. The exclusion list lives in
  `pom.xml` with a comment per entry. The headline number is therefore not whole-tree coverage, and
  the excluded code is exercised only by the demo-network sweep, which checks exit codes and not
  output.
- **Golden files are the regression net.** The output of the iptables, wiki, bind, keepalived,
  RouterOS and nwdiag generators is compared byte for byte against
  `src/test/resources/golden/`, so a silently changed rule now fails the build. The cost is that a
  deliberate change requires regenerating those files and reviewing the diff — see the *Verify a
  change* section of `CLAUDE.md`. Bind zone files are compared by record lines only, because their
  headers carry a timestamp, the local hostname and `user.name`.

## BGP-routed descriptions

- **The generator is not the whole router.** It writes iptables and BIRD; ansible keeps the rest, and the
  scheme does not work without it: `dummy0` with the service address, `rp_filter` loose on the links,
  the permanent `unreachable` routes (the internal `/16` on the routers, the own zone `/24` on the hosts),
  keepalived - it enables `default_out`, which starts disabled - conntrackd, the `nf_conntrack_tftp`
  module on the installation server, and **IPv6**: the generated rules are IPv4 only, close `ip6tables`
  separately.

- **A zone is trusted.** Anti-spoofing on the routers separates zones, not the hosts of one zone: a
  host can send with the service address of its neighbour, and the routers cannot tell. Binding
  addresses to switch ports is outside the generator.
- **The zone is the third octet of the service address.** It names the BFD key of the zone and the
  neighbours in the BIRD configuration; a numbering that breaks this rule needs a code change.
- **VRRP rules only for routers of routed hosts.** MSK-style descriptions keep declaring VRRP as
  `vrrp://` services; the pairs are still not printed for them.
- **A router through its pair reaches service addresses only.** iBGP carries the `/32` of the service
  addresses, nothing else, so no FORWARD is derived for a link address through the pair.
- **The host "internet" (`0.0.0.0/0`) on a routed host** is accepted from any source on the host
  itself, as on any host; the boundary is the router's FORWARD, which is pinned to the WAN.
- **VIPs announced by servers** (`servers.<name>.vips` of the old ansible template) are not modelled:
  a virtual address without a VRRP pair is a configuration error.
- **The wiki cache is shared by overlays.** `pages_history.yml` belongs to the base description; MainWiki
  run with an overlay skips pages whose hash it already published for another environment.

## Next

- [Rule derivation](/firewall-config/internals/packet-derivation/) — the behaviour these caveats qualify.
- [Architecture](/firewall-config/internals/architecture/) — where in the code each item lives.
