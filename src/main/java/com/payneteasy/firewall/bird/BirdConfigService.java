package com.payneteasy.firewall.bird;

import com.payneteasy.firewall.dao.IConfigDao;
import com.payneteasy.firewall.dao.RoutingValidator;
import com.payneteasy.firewall.dao.model.THost;
import com.payneteasy.firewall.dao.model.TInterface;
import com.payneteasy.firewall.dao.model.TRouting;
import com.payneteasy.firewall.dao.model.TVirtualIpAddress;
import com.payneteasy.firewall.util.Ipv4;
import com.payneteasy.firewall.util.Networks;

import java.util.*;

/**
 * Derives the BIRD configuration of a router or a routed host from the description - the equivalent of
 * bird.conf.j2 in ansible-spb-1, which it replaces (decision 1 of the BGP plan).
 *
 * Conventions taken over from ansible-spb-1, so the key labels and protocol names stay the same:
 * the zone of a routed host is the third octet of its service address (dummy0 10.16.x.y, x - the zone),
 * the networks of a host are its links in interface order - the first is network A.
 */
public class BirdConfigService {

    public BirdConfigService(IConfigDao aConfigDao) {
        theConfigDao = aConfigDao;
    }

    /** Routers and routed hosts, sorted by name: every host that gets a BIRD configuration. */
    public List<THost> listBirdHosts() {
        List<THost> hosts = new ArrayList<>();
        for (THost host : theConfigDao.listHosts()) {
            if (host.isRouted() || isRouter(host)) {
                hosts.add(host);
            }
        }
        hosts.sort(Comparator.comparing(h -> h.name));
        return hosts;
    }

    public BirdConfig createConfig(String aHostname) {
        TRouting routing = theConfigDao.getRouting();
        if (routing == null) {
            throw new IllegalStateException("There is no routing.yml in the description: no host is routed, there is no BIRD to configure.");
        }
        THost host = theConfigDao.getHostByName(aHostname);

        BirdConfig config = new BirdConfig();
        config.hostname      = host.name;
        config.asRouters     = routing.as_routers;
        config.asHosts       = routing.as_hosts;
        config.errorWaitTime = routing.error_wait_time;
        config.bfdTimers     = "min rx interval " + routing.bfd_interval + "; min tx interval " + routing.bfd_interval
                + "; multiplier " + routing.bfd_multiplier + "; authentication meticulous keyed sha1;";
        config.serviceHosts  = routing.service_net + "{32,32}";

        if (host.isRouted()) {
            fillRoutedHost(config, host, routing);
        } else if (isRouter(host)) {
            fillRouter(config, host, routing);
        } else {
            throw new IllegalStateException("Host " + host.name + " is neither a router nor a routed host: it has no BIRD.");
        }
        return config;
    }

    private void fillRouter(BirdConfig aConfig, THost aRouter, TRouting aRouting) {
        aConfig.router = true;
        TInterface sync = RoutingValidator.findSync(aRouter);
        if (sync == null) {
            throw new IllegalStateException("Router " + aRouter.name + " has no interface with role 'sync': its address is the BIRD router id.");
        }
        aConfig.routerId     = sync.ip;
        aConfig.internalNets = new ArrayList<>(aRouting.internal_nets);
        aConfig.vip          = findVip(aRouter);
        aConfig.gateway      = aRouter.gw;

        for (THost routed : routedHostsOf(aRouter)) {
            List<TInterface> links = links(routed);
            for (int i = 0; i < links.size(); i++) {
                TInterface link = links.get(i);
                TInterface mine = RoutingValidator.findInterfaceInNetwork(aRouter, link);
                BirdConfig.RouterSession session = new BirdConfig.RouterSession();
                session.protocol = protocolName(routed.name, i);
                session.hostname = routed.name;
                session.net      = netName(i);
                session.local    = mine.ip;
                session.neighbor = link.ip;
                session.iface    = mine.name;
                session.bgpKey   = "bgp-srv|" + routed.name;
                session.bfdKey   = "bfd-srv|" + routed.name;
                session.service  = routed.getDefaultIp();
                aConfig.sessions.add(session);
            }
        }

        THost peer = findSyncPeer(aRouter, sync);
        if (peer != null) {
            BirdConfig.Peer p = new BirdConfig.Peer();
            p.name     = peer.name;
            p.local    = sync.ip;
            p.neighbor = RoutingValidator.findSync(peer).ip;
            p.iface    = sync.name;
            aConfig.peer = p;
        }
    }

    private void fillRoutedHost(BirdConfig aConfig, THost aHost, TRouting aRouting) {
        aConfig.server   = true;
        aConfig.dummy    = aHost.getDefaultIp();
        aConfig.routerId = aConfig.dummy;
        aConfig.zone     = zoneOf(aHost);

        List<TInterface> links = links(aHost);
        for (int i = 0; i < links.size(); i++) {
            BirdConfig.BfdInterface bfd = new BirdConfig.BfdInterface();
            bfd.net   = netName(i);
            bfd.iface = links.get(i).name;
            bfd.key   = "bfd-zone|" + aConfig.zone + "|" + netName(i).toLowerCase();
            aConfig.bfdInterfaces.add(bfd);
        }

        List<THost> neighbours = new ArrayList<>();
        for (THost other : theConfigDao.listHosts()) {
            if (other.isRouted() && !other.name.equals(aHost.name) && zoneOf(other) == aConfig.zone) {
                neighbours.add(other);
            }
        }
        neighbours.sort(Comparator.comparing(h -> h.name));
        if (!neighbours.isEmpty()) {
            for (int i = 0; i < links.size(); i++) {
                BirdConfig.ZoneStatic zone = new BirdConfig.ZoneStatic();
                zone.id = netName(i).toLowerCase();
                zone.preference = 210 - 10 * i;
                for (THost neighbour : neighbours) {
                    TInterface theirs = RoutingValidator.findInterfaceInNetwork(neighbour, links.get(i));
                    if (theirs == null) {
                        throw new IllegalStateException("Host " + neighbour.name + " is in zone " + aConfig.zone + " of " + aHost.name
                                + " but has no link in " + Ipv4.networkOf(links.get(i)) + " (" + aHost.name + "." + links.get(i).name + ").");
                    }
                    BirdConfig.ZoneRoute route = new BirdConfig.ZoneRoute();
                    route.service  = neighbour.getDefaultIp();
                    route.via      = theirs.ip;
                    route.hostname = neighbour.name;
                    zone.routes.add(route);
                }
                aConfig.zoneStatics.add(zone);
            }
        }

        List<String> routerNames = new ArrayList<>(aHost.routers);
        Collections.sort(routerNames);
        for (String routerName : routerNames) {
            THost router = theConfigDao.getHostByName(routerName);
            List<Integer> preferences = aRouting.preferences.get(routerName);
            for (int i = 0; i < links.size(); i++) {
                TInterface link = links.get(i);
                BirdConfig.FwSession session = new BirdConfig.FwSession();
                session.protocol   = protocolName(router.name, i);
                session.router     = router.name;
                session.net        = netName(i);
                session.local      = link.ip;
                session.neighbor   = RoutingValidator.findInterfaceInNetwork(router, link).ip;
                session.iface      = link.name;
                session.preference = preferences.get(i);
                aConfig.fwSessions.add(session);
            }
        }

        List<String> imports = new ArrayList<>(aRouting.internal_nets);
        imports.add("0.0.0.0/0");
        aConfig.importNets   = String.join(", ", imports);
        aConfig.ownZoneHosts = Ipv4.format(Ipv4.parse(aConfig.dummy) & Ipv4.mask(24)) + "/24{32,32}";

        int routed = 0;
        for (THost host : theConfigDao.listHosts()) {
            if (host.isRouted()) {
                routed++;
            }
        }
        // the /32 of every routed host, the internal networks and default - never below the limit of before
        aConfig.receiveLimit = Math.max(16, routed + aRouting.internal_nets.size() + 1);
    }

    /** The zone of a routed host: the third octet of its service address (dummy0 10.16.x.y). */
    public static int zoneOf(THost aHost) {
        return (int) ((Ipv4.parse(aHost.getDefaultIp()) >> 8) & 0xFF);
    }

    /** Links of a host - addresses that are neither the service address nor the sync link - in interface order. */
    public static List<TInterface> links(THost aHost) {
        List<TInterface> links = new ArrayList<>();
        for (TInterface iface : aHost.interfaces) {
            if (Networks.isIpAddress(iface.ip) && !iface.isService() && !iface.isSync()) {
                links.add(iface);
            }
        }
        return links;
    }

    private static String netName(int aIndex) {
        return String.valueOf((char) ('A' + aIndex));
    }

    private static String protocolName(String aHostname, int aLinkIndex) {
        return aHostname.replace('-', '_') + "_" + netName(aLinkIndex).toLowerCase();
    }

    private static String findVip(THost aRouter) {
        for (TInterface iface : aRouter.interfaces) {
            if (iface.vmac != null) {
                if (iface.vips != null && !iface.vips.isEmpty()) {
                    return iface.vips.get(0).ip;
                }
                return iface.vip;
            }
        }
        for (TInterface iface : aRouter.interfaces) {
            if (iface.vips != null) {
                for (TVirtualIpAddress vip : iface.vips) {
                    return vip.ip;
                }
            }
        }
        throw new IllegalStateException("Router " + aRouter.name + " has no virtual address: default_out is given only while the VIP is here.");
    }

    private List<THost> routedHostsOf(THost aRouter) {
        List<THost> hosts = new ArrayList<>();
        for (THost host : theConfigDao.listHosts()) {
            if (host.isRouted() && host.routers.contains(aRouter.name)) {
                hosts.add(host);
            }
        }
        hosts.sort(Comparator.comparing(h -> h.name));
        return hosts;
    }

    private boolean isRouter(THost aHost) {
        for (THost host : theConfigDao.listHosts()) {
            if (host.isRouted() && host.routers.contains(aHost.name)) {
                return true;
            }
        }
        return false;
    }

    private THost findSyncPeer(THost aRouter, TInterface aSync) {
        for (THost other : theConfigDao.listHosts()) {
            TInterface otherSync = other.name.equals(aRouter.name) ? null : RoutingValidator.findSync(other);
            if (otherSync != null && Ipv4.inInterfaceNetwork(otherSync.ip, aSync)) {
                return other;
            }
        }
        return null;
    }

    private final IConfigDao theConfigDao;
}
