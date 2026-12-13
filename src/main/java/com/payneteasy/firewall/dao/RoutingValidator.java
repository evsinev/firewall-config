package com.payneteasy.firewall.dao;

import com.payneteasy.firewall.dao.model.THost;
import com.payneteasy.firewall.dao.model.TInterface;
import com.payneteasy.firewall.dao.model.TRouting;
import com.payneteasy.firewall.util.Ipv4;
import com.payneteasy.firewall.util.Networks;

import java.util.*;

import static java.lang.String.format;

/**
 * Load-time checks of the routed (BGP) part of a description: {@code routers:} on hosts,
 * {@code role:} and {@code vmac:} on interfaces, routing.yml.
 *
 * A description without any of these passes untouched - the checks exist so that a routed
 * description cannot silently produce wrong rules (a host the routers cannot reach, two hosts with
 * one service address, a router pair without a sync link).
 */
public class RoutingValidator {

    /** aHostList - in load order (sorted by path), so the first error is the same on every filesystem. */
    public static void validate(List<THost> aHostList, Map<String, THost> aHosts, TRouting aRouting) {
        for (THost host : aHostList) {
            checkInterfaceAttributes(host);
        }

        List<THost> routed = new ArrayList<>();
        Set<String> routerNames = new TreeSet<>();
        for (THost host : aHostList) {
            if (host.isRouted()) {
                routed.add(host);
                routerNames.addAll(host.routers);
            }
        }

        checkSyncOnlyOnRouters(aHostList, routerNames);

        if (routed.isEmpty()) {
            return;
        }

        if (aRouting == null) {
            throw new IllegalStateException(format("Host %s declares routers %s, but there is no routing.yml."
                    + "\nA description with routed hosts needs routing.yml next to protocols.yml:"
                    + "\n    as_routers: 65001\n    as_hosts: 65002\n    internal_nets: [10.116.0.0/16]\n    service_net: 10.116.0.0/16"
                    , routed.get(0).name, routed.get(0).routers));
        }
        checkRouting(aRouting, aHosts);

        for (THost host : routed) {
            checkRoutedHost(host, aHosts, aRouting);
        }

        checkServiceAddressesAreUnique(aHostList);
        checkZones(routed);

        for (String routerName : routerNames) {
            checkSyncPair(aHosts.get(routerName), aHosts, routerNames);
        }
    }

    private static void checkInterfaceAttributes(THost aHost) {
        int syncs = 0;
        for (TInterface iface : aHost.interfaces) {
            if (iface.role != null && !iface.isService() && !iface.isSync()) {
                throw new IllegalStateException(format("Interface %s of host %s has unknown role '%s'."
                        + "\nAllowed: '%s' (the service address, dummy0) or '%s' (the direct link between two routers)."
                        , iface.name, aHost.name, iface.role, TInterface.ROLE_SERVICE, TInterface.ROLE_SYNC));
            }
            if (iface.role != null && !Networks.isIpAddress(iface.ip)) {
                throw new IllegalStateException(format("Interface %s of host %s has role '%s' but no address (ip: %s)."
                        , iface.name, aHost.name, iface.role, iface.ip));
            }
            if (iface.vmac != null && !Networks.isIpAddress(iface.vip) && (iface.vips == null || iface.vips.isEmpty())) {
                throw new IllegalStateException(format("Interface %s of host %s has vmac '%s' but neither vip nor vips."
                        + "\nvmac names the macvlan keepalived creates for the virtual addresses of this interface."
                        , iface.name, aHost.name, iface.vmac));
            }
            if (iface.isSync()) {
                syncs++;
            }
            if (iface.isService() && !aHost.isRouted()) {
                throw new IllegalStateException(format("Interface %s of host %s has role 'service', but %s has no routers."
                        + "\nThe service address (dummy0) belongs to a routed host; on a host with gw it would silently change the address of its services."
                        , iface.name, aHost.name, aHost.name));
            }
        }
        if (syncs > 1) {
            throw new IllegalStateException(format("Host %s has %d interfaces with role 'sync'; a router has at most one direct link to its pair."
                    , aHost.name, syncs));
        }
    }

    private static void checkSyncOnlyOnRouters(List<THost> aHosts, Set<String> aRouterNames) {
        for (THost host : aHosts) {
            for (TInterface iface : host.interfaces) {
                if (iface.isSync() && !aRouterNames.contains(host.name)) {
                    throw new IllegalStateException(format("Interface %s of host %s has role 'sync', but %s is not a router of any host."
                            + "\nrole 'sync' marks the direct link between two routers listed in some host's routers:."
                            , iface.name, host.name, host.name));
                }
            }
        }
    }

    private static void checkRouting(TRouting aRouting, Map<String, THost> aHosts) {
        if (aRouting.as_routers <= 0 || aRouting.as_hosts <= 0) {
            throw new IllegalStateException(format("routing.yml: as_routers (%d) and as_hosts (%d) must both be set."
                    , aRouting.as_routers, aRouting.as_hosts));
        }
        if (aRouting.service_net == null) {
            throw new IllegalStateException("routing.yml: service_net is not set - the network of the service addresses, e.g. 10.116.0.0/16.");
        }
        cidr("routing.yml service_net", aRouting.service_net);
        if (aRouting.internal_nets == null || aRouting.internal_nets.isEmpty()) {
            throw new IllegalStateException("routing.yml: internal_nets is empty - the networks the routers give every routed host.");
        }
        for (String net : aRouting.internal_nets) {
            cidr("routing.yml internal_nets", net);
        }
        if (aRouting.bfd_interval == null || !aRouting.bfd_interval.matches("\\d+ ms")) {
            throw new IllegalStateException(format("routing.yml: bfd_interval '%s' must be like '100 ms'.", aRouting.bfd_interval));
        }
        if (aRouting.bfd_multiplier <= 0) {
            throw new IllegalStateException(format("routing.yml: bfd_multiplier (%d) must be set.", aRouting.bfd_multiplier));
        }
        if (aRouting.error_wait_time == null || !aRouting.error_wait_time.matches("\\d+, *\\d+")) {
            throw new IllegalStateException(format("routing.yml: error_wait_time '%s' must be like '1, 60'.", aRouting.error_wait_time));
        }
        if (aRouting.install_server != null) {
            THost server = aHosts.get(aRouting.install_server);
            if (server == null) {
                throw new IllegalStateException(format("routing.yml: install_server '%s' is not a host.", aRouting.install_server));
            }
        }
    }

    private static void cidr(String aWhere, String aValue) {
        try {
            Ipv4.parse(aValue);
            Ipv4.prefixLengthOfCidr(aValue);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(aWhere + ": '" + aValue + "' is not an IPv4 network: " + e.getMessage(), e);
        }
    }

    private static void checkRoutedHost(THost aHost, Map<String, THost> aHosts, TRouting aRouting) {
        if (aHost.gw != null) {
            throw new IllegalStateException(format("Host %s has both gw (%s) and routers %s."
                    + "\nA routed host gets its routes by BGP from its routers; remove gw."
                    , aHost.name, aHost.gw, aHost.routers));
        }

        List<THost> routers = new ArrayList<>();
        for (String name : aHost.routers) {
            THost router = aHosts.get(name);
            if (router == null) {
                throw new IllegalStateException(format("Host %s lists router '%s', which is not a host.", aHost.name, name));
            }
            if (router.isRouted()) {
                throw new IllegalStateException(format("Host %s lists router %s, which itself has routers %s. A router has a static gw."
                        , aHost.name, name, router.routers));
            }
            if (router.name.equals(aHost.name)) {
                throw new IllegalStateException(format("Host %s lists itself as its router.", aHost.name));
            }
            routers.add(router);
        }

        List<TInterface> services = new ArrayList<>();
        List<TInterface> links = new ArrayList<>();
        for (TInterface iface : aHost.interfaces) {
            if (iface.isService()) {
                services.add(iface);
            } else if (iface.isSync()) {
                throw new IllegalStateException(format("Interface %s of routed host %s has role 'sync'; only routers have a sync link."
                        , iface.name, aHost.name));
            } else if (Networks.isIpAddress(iface.ip)) {
                links.add(iface);
            }
        }

        if (services.size() != 1) {
            throw new IllegalStateException(format("Routed host %s must have exactly one interface with role 'service' (dummy0), found %d%s."
                    + "\nThe service address is what other hosts connect to and what the host sends from."
                    , aHost.name, services.size(), services.isEmpty() ? "" : " " + names(services)));
        }
        TInterface service = services.get(0);
        if (!"32".equals(service.netmask)) {
            throw new IllegalStateException(format("Service interface %s of host %s must have netmask: 32 (it is %s)."
                    , service.name, aHost.name, service.netmask == null ? "absent, i.e. /24" : service.netmask));
        }
        if (!Ipv4.inCidr(service.ip, aRouting.service_net)) {
            throw new IllegalStateException(format("Service address %s of host %s is outside service_net %s of routing.yml."
                    , service.ip, aHost.name, aRouting.service_net));
        }

        if (links.isEmpty()) {
            throw new IllegalStateException(format("Routed host %s has no link interface with an address: its routers cannot reach it.", aHost.name));
        }
        if (routers.size() > 1) {
            for (THost router : routers) {
                if (findSync(router) == null) {
                    throw new IllegalStateException(format("Router %s of host %s has no interface with role 'sync'."
                            + "\nRouters of one host are a pair: iBGP, BFD and conntrackd run over their direct link."
                            , router.name, aHost.name));
                }
            }
        }
        for (THost router : routers) {
            List<Integer> preference = aRouting.preferences == null ? null : aRouting.preferences.get(router.name);
            if (preference == null || preference.size() != links.size()) {
                throw new IllegalStateException(format("routing.yml: preferences of router %s must list %d values - one per link of %s %s - found %s."
                        , router.name, links.size(), aHost.name, names(links), preference));
            }
        }
        for (TInterface link : links) {
            for (THost router : routers) {
                List<TInterface> inNetwork = findInterfacesInNetwork(router, link);
                if (inNetwork.size() > 1) {
                    throw new IllegalStateException(format("Router %s has %d interfaces %s in %s, the network of %s.%s (%s)."
                            + "\nThe session with the host must run over one interface: give every zone VLAN its own network."
                            , router.name, inNetwork.size(), names(inNetwork), Ipv4.networkOf(link), aHost.name, link.name, link.ip));
                }
                if (inNetwork.isEmpty()) {
                    throw new IllegalStateException(format("Router %s has no interface in %s, the network of %s.%s (%s)."
                            + "\nEvery link of a routed host must share a network with each of its routers - that is where the BGP session runs."
                            , router.name, Ipv4.networkOf(link), aHost.name, link.name, link.ip));
                }
            }
        }
    }

    /**
     * The interface of aHost in exactly the network of the link - same network and prefix, not the sync
     * link or the service address: a /16 link must not match a router's /30 sync link inside it.
     */
    public static TInterface findInterfaceInNetwork(THost aHost, TInterface aLink) {
        List<TInterface> found = findInterfacesInNetwork(aHost, aLink);
        return found.isEmpty() ? null : found.get(0);
    }

    private static List<TInterface> findInterfacesInNetwork(THost aHost, TInterface aLink) {
        String network = Ipv4.networkOf(aLink);
        List<TInterface> found = new ArrayList<>();
        for (TInterface iface : aHost.interfaces) {
            if (Networks.isIpAddress(iface.ip) && !iface.isService() && !iface.isSync() && network.equals(Ipv4.networkOf(iface))) {
                found.add(iface);
            }
        }
        return found;
    }

    /**
     * Two routed hosts are neighbours in a zone - static routes and BFD between them, no router in the
     * path - exactly when they share a link network; the BIRD generator names the zone by the third octet
     * of the service address. Both must agree, or the routes and the rules disagree. And a shared network
     * is the same link of both hosts (network A is the first link everywhere): the BFD key of the zone is
     * named after it.
     */
    private static void checkZones(List<THost> aRouted) {
        for (THost left : aRouted) {
            List<TInterface> leftLinks = links(left);
            for (THost right : aRouted) {
                if (left == right) {
                    continue;
                }
                List<TInterface> rightLinks = links(right);
                boolean sharesNetwork = false;
                for (int i = 0; i < leftLinks.size(); i++) {
                    for (int j = 0; j < rightLinks.size(); j++) {
                        if (overlapsUnequally(leftLinks.get(i), rightLinks.get(j))) {
                            throw new IllegalStateException(format("Link networks %s of %s.%s and %s of %s.%s overlap but differ."
                                    + "\nNeighbours in a zone share exactly one network per link; an overlap makes the routes and the rules disagree."
                                    , Ipv4.networkOf(leftLinks.get(i)), left.name, leftLinks.get(i).name
                                    , Ipv4.networkOf(rightLinks.get(j)), right.name, rightLinks.get(j).name));
                        }
                        if (sameLinkNetwork(leftLinks.get(i), rightLinks.get(j))) {
                            sharesNetwork = true;
                            if (i != j) {
                                throw new IllegalStateException(format("Network %s is link %d of %s (%s) but link %d of %s (%s)."
                                        + "\nThe links of routed hosts are in one order everywhere - network A first - the BFD key of the zone is named after it."
                                        , Ipv4.networkOf(leftLinks.get(i)), i + 1, left.name, leftLinks.get(i).name, j + 1, right.name, rightLinks.get(j).name));
                            }
                        }
                    }
                }
                boolean sameZone = zoneOf(left) == zoneOf(right);
                if (sharesNetwork != sameZone) {
                    throw new IllegalStateException(format("Hosts %s (%s) and %s (%s) %s a link network but %s."
                            + "\nThe zone of a routed host is the third octet of its service address; neighbours in a zone share its link networks."
                            , left.name, left.getDefaultIp(), right.name, right.getDefaultIp()
                            , sharesNetwork ? "share" : "do not share", sameZone ? "are in one zone" : "are in different zones"));
                }
            }
        }
    }

    /** The one criterion of "the same link network", shared by the validator, iptables and BIRD: equal network and prefix. */
    public static boolean sameLinkNetwork(TInterface aLeft, TInterface aRight) {
        return Ipv4.networkOf(aLeft).equals(Ipv4.networkOf(aRight));
    }

    private static boolean overlapsUnequally(TInterface aLeft, TInterface aRight) {
        return !sameLinkNetwork(aLeft, aRight)
                && (Ipv4.inInterfaceNetwork(aRight.ip, aLeft) || Ipv4.inInterfaceNetwork(aLeft.ip, aRight));
    }

    /** The zone of a routed host: the third octet of its service address (dummy0 10.116.x.y). */
    public static int zoneOf(THost aHost) {
        return (int) ((Ipv4.parse(aHost.getDefaultIp()) >> 8) & 0xFF);
    }

    private static List<TInterface> links(THost aHost) {
        List<TInterface> links = new ArrayList<>();
        for (TInterface iface : aHost.interfaces) {
            if (Networks.isIpAddress(iface.ip) && !iface.isService() && !iface.isSync()) {
                links.add(iface);
            }
        }
        return links;
    }

    /** A service address belongs to one host only - VRRP addresses shared by a pair are not service addresses. */
    private static void checkServiceAddressesAreUnique(List<THost> aHosts) {
        Map<String, String> services = new HashMap<>();
        for (THost host : aHosts) {
            for (TInterface iface : host.interfaces) {
                if (iface.isService()) {
                    String previous = services.put(iface.ip, host.name + "." + iface.name);
                    if (previous != null) {
                        throw new IllegalStateException(format("Service address %s is used twice: by %s and by %s.%s."
                                , iface.ip, previous, host.name, iface.name));
                    }
                }
            }
        }
        for (THost host : aHosts) {
            for (TInterface iface : host.interfaces) {
                for (String address : iface.getAllIpAddresses()) {
                    String owner = services.get(address);
                    if (owner != null && !owner.equals(host.name + "." + iface.name)) {
                        throw new IllegalStateException(format("Service address %s of %s is also an address of %s.%s."
                                , address, owner, host.name, iface.name));
                    }
                }
            }
        }
    }

    private static void checkSyncPair(THost aRouter, Map<String, THost> aHosts, Set<String> aRouterNames) {
        TInterface sync = findSync(aRouter);
        if (sync == null) {
            return;
        }
        List<String> peers = new ArrayList<>();
        for (String name : aRouterNames) {
            THost other = aHosts.get(name);
            TInterface otherSync = other == aRouter ? null : findSync(other);
            if (otherSync != null && Ipv4.inInterfaceNetwork(otherSync.ip, sync)) {
                peers.add(name);
            }
        }
        if (peers.size() != 1) {
            throw new IllegalStateException(format("Sync link %s.%s (%s) must have exactly one peer router with a sync interface in %s, found %s."
                    , aRouter.name, sync.name, sync.ip, Ipv4.networkOf(sync), peers));
        }
    }

    public static TInterface findSync(THost aHost) {
        for (TInterface iface : aHost.interfaces) {
            if (iface.isSync()) {
                return iface;
            }
        }
        return null;
    }

    private static String names(List<TInterface> aInterfaces) {
        List<String> names = new ArrayList<>();
        for (TInterface iface : aInterfaces) {
            names.add(iface.name);
        }
        return names.toString();
    }
}
