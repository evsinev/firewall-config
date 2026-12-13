package com.payneteasy.firewall.service.impl;

import com.google.common.base.Preconditions;
import com.google.common.net.InetAddresses;
import com.payneteasy.firewall.dao.IConfigDao;
import com.payneteasy.firewall.dao.model.*;
import com.payneteasy.firewall.service.ConfigurationException;
import com.payneteasy.firewall.service.IPacketService;
import com.payneteasy.firewall.service.model.*;
import com.payneteasy.firewall.dao.RoutingValidator;
import com.payneteasy.firewall.util.Ipv4;
import com.payneteasy.firewall.util.Networks;
import com.payneteasy.firewall.util.Strings;
import com.payneteasy.firewall.util.Yamls;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.*;
import java.util.stream.Collectors;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.payneteasy.firewall.util.Strings.first;
import static com.payneteasy.firewall.util.Strings.hasText;
import static java.lang.String.format;

/**
 *
 */
public class PacketServiceImpl implements IPacketService {

    public PacketServiceImpl(IConfigDao aConfigDao) {
        theConfigDao = aConfigDao;
        DumperOptions dumperOptions = new DumperOptions();
        dumperOptions.setIndent(4);
        dumperOptions.setPrettyFlow(true);
        yaml = Yamls.newYaml(dumperOptions);
    }

    @Override
    public List<Packet> getForwardPackets(String aHostname) throws ConfigurationException {
        List<Packet> ret = new ArrayList<Packet>();
        THost middleHost = theConfigDao.getHostByName(aHostname);

        // find all connected hosts by gw, and the routed (BGP) hosts that list me as their router
        List<THost> destinations = theConfigDao.findHostByGw(middleHost.interfaces);
        destinations.addAll(findRoutedHostsOf(middleHost));
        for (THost destinationHost : destinations) {
            // list services
            for (TService serviceConfig : destinationHost.services) {

                ServiceInfo service;
                try {
                    service = getServiceInfo(serviceConfig, destinationHost.interfaces, destinationHost.getDefaultIp());
                } catch (Exception e) {
                    throw new ConfigurationException("Error creating forward packets for host " + aHostname
                            +": could't create serviceConfig service for destination host '" + destinationHost.name
                            + "' and serviceConfig " + serviceConfig.url, e);
                }

                for (Access access : service.access) {

                    THost sourceHost = access.host;

                    // a router reaches a routed host directly - unless it lost the link and goes through me,
                    // its pair, over the sync link: then I forward it, from its sync address
                    TInterface viaSync = findSyncPathThrough(sourceHost, middleHost, destinationHost);
                    if (viaSync != null && !service.address.equals(destinationHost.getDefaultIp())) {
                        continue; // iBGP carries the service /32 only: a link address is never reached through the pair
                    }
                    if (viaSync == null && filterHosts(sourceHost, middleHost, destinationHost, service)) {
                        continue;
                    }

                    Packet packet = new Packet();
                    packet.source_address = viaSync != null ? RoutingValidator.findSync(sourceHost).ip : sourceHost.getDefaultIp();
                    packet.source_address_name = sourceHost.name;
                    packet.routed = sourceHost.isRouted() || destinationHost.isRouted();
                    try {
                        // a routed side has no single interface: A, B or the sync link
                        packet.input_interface = sourceHost.isRouted() || viaSync != null ? null : findInterface(middleHost, sourceHost);
                    } catch (Exception e) {
                        throw new ConfigurationException("Error creating forward packets for host " + aHostname
                                + ": couldn't find input interface for service '"
                                + service.appProtocol + "' at destination host '" + destinationHost.name
                                + "' which accesses from '" + access + "'"
                                + "\n Packet flow is: " + access + " --> " + middleHost.name + " --> " + destinationHost.name
                                , e);
                    }

                    packet.destination_address = service.address;
                    packet.destination_address_name = destinationHost.name;
                    packet.destination_port = service.port;
                    packet.output_interface = destinationHost.isRouted() ? null : findInterface(middleHost, destinationHost);
                    packet.serviceJustification = service.justification;
                    packet.serviceDescription = service.description;

                    packet.protocol = service.protocol;

//                    packet.type = "FORWARD";

                    packet.app_protocol = service.appProtocol;
                    packet.program = service.program;

                    if(packet.routed) {
                        setRoutedInterfaces(packet, middleHost, sourceHost, destinationHost, viaSync);
                    }

                    // SNAT
                    if(viaSync == null && (isPublicAddress(destinationHost.getDefaultIp()) || destinationHost.external_peer)) {

                        checkNotNull(service.nat, "Direction %s -> %s:%s wants to use NAT address but no NAT address was found."
                                        + "\n\n    Source host     : %s"
                                        + "\n\n    Target service  : %s"
                                        + "\n\n    Destination host: %s"
                                , sourceHost.name, service.address, service.port
                                , yaml.dump(sourceHost), yaml.dump(service), yaml.dump(destinationHost));

                        packet.source_nat_address = service.nat.address;
                        packet.type = "SNAT";
                    }

                    // DNAT
                    if(viaSync == null && isPublicAddress(sourceHost.getDefaultIp())) {
                        if(packet.type!=null) {
                            throw new ConfigurationException(format("Trying to config both SNAT and DNAT with %s(%s) -> %s(%s)", sourceHost.name, sourceHost.getDefaultIp(), destinationHost.name, destinationHost.getDefaultIp()));
                        }
                        if(service.nat == null) {
                            throw new ConfigurationException("No nat for service "+service.appProtocol + " at host "+destinationHost.name);
                        }
                        packet.type = "DNAT";
                        packet.dnat_interface = packet.routed ? " -i " + inboundInterface(findInterfaceObject(middleHost, sourceHost)) : "";
                        packet.destination_nat_address = service.nat.address;
                        packet.destination_nat_port    = service.nat.port;
                        if(packet.routed) {
                            packet.dnat_origin = " -m conntrack --ctorigdst " + service.nat.address
                                    + (service.port > 0 ? " --ctorigdstport " + service.nat.port : "");
                        }

                    }


                    // checks
                    // not same interface
                    if(!packet.routed && packet.input_interface.equals(packet.output_interface)) continue;

                    packet.source_service = access.serviceName;
                    packet.destination_service = serviceConfig.name;

                    ret.add(packet);
                }

            }
        }

        Collections.sort(ret, new Comparator<Packet>() {
            @Override
            public int compare(Packet aLeft, Packet aRight) {
                int ret = aLeft.destination_address_name.compareTo(aRight.destination_address_name);
                if(ret==0) {
                    ret = aLeft.source_address_name.compareTo(aRight.source_address_name);
                }
                return ret;
            }
        });
        return ret;
    }

    /**
     * aSource is a router of the routed aDestination and aMiddle is its pair: with its own VLAN lost, the
     * router reaches the /32 learnt over iBGP through aMiddle, from its sync address. Returns aMiddle's
     * sync interface, or null when this is not such a flow.
     */
    private TInterface findSyncPathThrough(THost aSource, THost aMiddle, THost aDestination) {
        if(!aDestination.isRouted() || !aDestination.routers.contains(aSource.name) || !aDestination.routers.contains(aMiddle.name)) {
            return null;
        }
        THost peer = findSyncPeer(aSource);
        if(peer == null || !peer.name.equals(aMiddle.name)) {
            return null;
        }
        return RoutingValidator.findSync(aMiddle);
    }

    /**
     * Interfaces of a routed packet: none for a routed side, the WAN for an external one (out of the WAN
     * interface, in over its vmac - the VIP lives there), the sync link for a router's flow through its pair.
     * Without them "srv -> 0.0.0.0/0:443" would admit every internal :443 as well.
     */
    private void setRoutedInterfaces(Packet aPacket, THost aMiddle, THost aSource, THost aDestination, TInterface aViaSync) throws ConfigurationException {
        StringBuilder forward = new StringBuilder();
        StringBuilder reply = new StringBuilder();
        if(aViaSync != null) {
            forward.append(" -i ").append(aViaSync.name);
            reply.append(" -o ").append(aViaSync.name);
        } else if(!aSource.isRouted()) {
            TInterface outside = findInterfaceObject(aMiddle, aSource);
            forward.append(" -i ").append(inboundInterface(outside));
            reply.append(" -o ").append(outside.name);
        }
        if(!aDestination.isRouted()) {
            TInterface outside = findInterfaceObject(aMiddle, aDestination);
            forward.append(" -o ").append(outside.name);
            reply.insert(0, " -i " + inboundInterface(outside));
        }
        aPacket.forward_interfaces = forward.toString();
        aPacket.reply_interfaces = reply.toString();
    }

    /** Packets to the virtual addresses of an interface with use_vmac arrive on the vmac, not on it. */
    private static String inboundInterface(TInterface aInterface) {
        return aInterface.vmac != null ? aInterface.vmac : aInterface.name;
    }

    private TInterface findInterfaceObject(THost aMiddle, THost aConnected) throws ConfigurationException {
        String name = findInterface(aMiddle, aConnected);
        for (TInterface iface : aMiddle.interfaces) {
            if(iface.name.equals(name)) {
                return iface;
            }
        }
        throw new ConfigurationException("Interface " + name + " not found at host " + aMiddle.name);
    }

    private boolean filterHosts(THost sourceHost, THost middleHost, THost destinationHost, ServiceInfo aDestinationService) {
        if(sourceHost.isRouted() || destinationHost.isRouted()) {
            return filterRoutedHosts(sourceHost, middleHost, destinationHost);
        }

        // skip access for the same host
        if(middleHost.name.equals(sourceHost.name)) {
            return true;
        }

        if(sourceHost.name.equals(destinationHost.name)) {
            return true;
        }

        // same vip address
        if (hasSameVipAddress(sourceHost, middleHost, destinationHost.gw)) {
            return true;
        }

        // source and destination have addresses in the same network
        if ( Networks.isInSameNetwork(sourceHost, aDestinationService)) {
            return true;
        }

        if(Networks.hasCommonGateway(sourceHost, destinationHost)) {
            return true;
        }

        return false;
    }

    /**
     * Which flows with a routed (BGP) side do not cross this router. Explicit, instead of the "same /24
     * as the service address" string test: two routed hosts are neighbours when they share a link
     * network, whatever their service addresses look like.
     */
    private boolean filterRoutedHosts(THost aSource, THost aMiddle, THost aDestination) {
        if(aMiddle.name.equals(aSource.name) || aSource.name.equals(aDestination.name)) {
            return true;
        }
        // a routed host reaches everything through its own routers only
        if(aSource.isRouted() && !aSource.routers.contains(aMiddle.name)) {
            return true;
        }
        if(aDestination.isRouted() && !aDestination.routers.contains(aMiddle.name)) {
            return true;
        }
        // a router talks to the hosts it routes for directly, over the shared link network
        if(aDestination.isRouted() && aDestination.routers.contains(aSource.name)) {
            return true;
        }
        if(aSource.isRouted() && aSource.routers.contains(aDestination.name)) {
            return true;
        }
        // neighbours in one zone: static routes and BFD between them, the router is not in the path
        return aSource.isRouted() && aDestination.isRouted() && shareLinkNetwork(aSource, aDestination);
    }

    private static boolean shareLinkNetwork(THost aLeft, THost aRight) {
        for (TInterface link : linkInterfaces(aLeft)) {
            for (TInterface other : linkInterfaces(aRight)) {
                if(RoutingValidator.sameLinkNetwork(link, other)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Interfaces with a real address that are neither the service address nor the sync link. */
    private static List<TInterface> linkInterfaces(THost aHost) {
        List<TInterface> links = new ArrayList<>();
        for (TInterface iface : aHost.interfaces) {
            if(Networks.isIpAddress(iface.ip) && !iface.isService() && !iface.isSync()) {
                links.add(iface);
            }
        }
        return links;
    }

    private List<THost> findRoutedHostsOf(THost aRouter) {
        List<THost> hosts = new ArrayList<>();
        for (THost host : theConfigDao.listHosts()) {
            if(host.isRouted() && host.routers.contains(aRouter.name)) {
                hosts.add(host);
            }
        }
        return hosts;
    }

    private boolean isRouter(THost aHost) {
        for (THost host : theConfigDao.listHosts()) {
            if(host.isRouted() && host.routers.contains(aHost.name)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The addresses aSource sends from to reach aAddress of aDestination, chosen as the kernel would, or
     * null when neither side is routed - then the old findAddress heuristic applies, unchanged.
     *
     * A routed host: the link address when aAddress is in one of its link networks (a connected route,
     * krt_prefsrc does not apply), otherwise its service address (BIRD installs every route with
     * krt_prefsrc = dummy0). A router towards a routed host: the connected address if there is one,
     * otherwise its addresses in the networks of the destination's links - the /32 is learnt over A or B -
     * and its sync address, for the path through the other router.
     */
    private List<String> findRoutedSourceAddresses(THost aSource, THost aDestination, String aAddress) {
        if(aSource.isRouted()) {
            for (TInterface link : linkInterfaces(aSource)) {
                if(Ipv4.inInterfaceNetwork(aAddress, link)) {
                    return Collections.singletonList(link.ip);
                }
            }
            return Collections.singletonList(aSource.getDefaultIp());
        }
        if(aDestination == null || !aDestination.isRouted() || !isRouter(aSource)) {
            return null;
        }
        for (TInterface iface : aSource.interfaces) {
            if(Networks.isIpAddress(iface.ip) && !iface.isService() && Ipv4.inInterfaceNetwork(aAddress, iface)) {
                return Collections.singletonList(iface.ip);
            }
        }
        Set<String> addresses = new TreeSet<>(new Comparator<String>() {
            @Override
            public int compare(String aLeft, String aRight) {
                return Long.compare(Ipv4.parse(aLeft), Ipv4.parse(aRight));
            }
        });
        for (TInterface link : linkInterfaces(aDestination)) {
            TInterface mine = RoutingValidator.findInterfaceInNetwork(aSource, link);
            if(mine != null) {
                addresses.add(mine.ip);
            }
        }
        TInterface sync = RoutingValidator.findSync(aSource);
        if(sync != null) {
            addresses.add(sync.ip);
        }
        return new ArrayList<>(addresses);
    }

    @Override
    public boolean isRouterOfRoutedHosts(String aHostname) {
        return isRouter(theConfigDao.getHostByName(aHostname));
    }

    @Override
    public List<RoutingRule> getRoutingRules(String aHostname) {
        List<RoutingRule> rules = new ArrayList<>();
        TRouting routing = theConfigDao.getRouting();
        if(routing == null) {
            return rules;
        }
        THost host = theConfigDao.getHostByName(aHostname);

        if(host.isRouted()) {
            // eBGP with each router over every link: the host opens the connection, the router is passive
            for (String routerName : host.routers) {
                THost router = theConfigDao.getHostByName(routerName);
                for (TInterface link : linkInterfaces(host)) {
                    TInterface theirs = RoutingValidator.findInterfaceInNetwork(router, link);
                    addBgpClient(rules, "bgp " + router.name, link.name, link.ip, theirs.ip);
                    addBfd(rules, "bfd " + router.name, link.name, link.ip, theirs.ip);
                }
            }
            // neighbours in the zone: static routes guarded by BFD over every shared network
            for (THost other : theConfigDao.listHosts()) {
                if(!other.isRouted() || other.name.equals(host.name)) {
                    continue;
                }
                for (TInterface link : linkInterfaces(host)) {
                    TInterface theirs = RoutingValidator.findInterfaceInNetwork(other, link);
                    if(theirs != null) {
                        addBfd(rules, "bfd " + other.name, link.name, link.ip, theirs.ip);
                    }
                }
            }
        }

        for (THost routed : findRoutedHostsOf(host)) {
            for (TInterface link : linkInterfaces(routed)) {
                TInterface mine = RoutingValidator.findInterfaceInNetwork(host, link);
                addBgpServer(rules, "bgp " + routed.name, mine.name, mine.ip, link.ip);
                addBfd(rules, "bfd " + routed.name, mine.name, mine.ip, link.ip);
            }
        }

        THost peer = findSyncPeer(host);
        if(peer != null) {
            TInterface sync = RoutingValidator.findSync(host);
            TInterface peerSync = RoutingValidator.findSync(peer);
            // iBGP: both routers open the connection
            addBgpClient(rules, "ibgp " + peer.name, sync.name, sync.ip, peerSync.ip);
            addBgpServer(rules, "ibgp " + peer.name, sync.name, sync.ip, peerSync.ip);
            addBfd(rules, "bfd " + peer.name, sync.name, sync.ip, peerSync.ip);
            // conntrackd: ordinary UDP with TTL 64, tracked
            rules.add(RoutingRule.out("conntrackd " + peer.name, sync.name, sync.ip, peerSync.ip, "udp", RoutingRule.EPHEMERAL_PORTS, "3780"));
            rules.add(RoutingRule.in ("conntrackd " + peer.name, sync.name, peerSync.ip, sync.ip, "udp", RoutingRule.EPHEMERAL_PORTS, "3780"));
            if(peer.name.equals(routing.install_server)) {
                // the other router installs packages from the installation server over the sync link
                rules.add(RoutingRule.out("install http " + peer.name, sync.name, sync.ip, peerSync.ip, "tcp", null, "80").state("NEW,RELATED,ESTABLISHED"));
                rules.add(RoutingRule.in ("install http " + peer.name, sync.name, peerSync.ip, sync.ip, "tcp", "80", null).state("RELATED,ESTABLISHED"));
            }
            if(host.name.equals(routing.install_server)) {
                rules.add(RoutingRule.in ("install http " + peer.name, sync.name, peerSync.ip, sync.ip, "tcp", null, "80").state("NEW,RELATED,ESTABLISHED"));
                rules.add(RoutingRule.out("install http " + peer.name, sync.name, sync.ip, peerSync.ip, "tcp", "80", null).state("RELATED,ESTABLISHED"));
            }
        }

        if(isRouter(host)) {
            addVrrp(rules, host);
        }

        if(host.name.equals(routing.install_server)) {
            for (TInterface iface : findInstallInterfaces(host)) {
                addInstall(rules, iface);
            }
        }
        return rules;
    }

    @Override
    public List<SourceFilter> getSourceFilters(String aHostname) {
        List<SourceFilter> filters = new ArrayList<>();
        TRouting routing = theConfigDao.getRouting();
        THost host = theConfigDao.getHostByName(aHostname);
        if(routing == null || !isRouter(host)) {
            return filters;
        }
        List<TInterface> install = host.name.equals(routing.install_server) ? findInstallInterfaces(host) : Collections.<TInterface>emptyList();
        SourceFilter outside = new SourceFilter();
        outside.name = "src-outside";
        outside.denied.addAll(routing.internal_nets);

        for (TInterface iface : host.interfaces) {
            if(!Networks.isIpAddress(iface.ip) || iface.isSync() || iface.isService()) {
                continue;
            }
            Set<String> services = new TreeSet<>(new Comparator<String>() {
                @Override
                public int compare(String aLeft, String aRight) {
                    return Long.compare(Ipv4.parse(aLeft), Ipv4.parse(aRight));
                }
            });
            for (THost routed : findRoutedHostsOf(host)) {
                for (TInterface link : linkInterfaces(routed)) {
                    if(RoutingValidator.findInterfaceInNetwork(host, link) == iface) {
                        services.add(routed.getDefaultIp());
                    }
                }
            }
            if(services.isEmpty()) {
                outside.interfaces.add(iface.name);
                if(iface.vmac != null) {
                    outside.interfaces.add(iface.vmac);
                }
                continue;
            }
            SourceFilter filter = new SourceFilter();
            filter.name = "src-" + iface.name;
            filter.interfaces.add(iface.name);
            filter.allowed.add(Ipv4.networkOf(iface));
            for (String service : services) {
                filter.allowed.add(service + "/32");
            }
            filter.dhcp = install.contains(iface);
            filters.add(filter);
        }
        if(!outside.interfaces.isEmpty()) {
            filters.add(outside);
        }
        return filters;
    }

    private static void addBgpClient(List<RoutingRule> aRules, String aComment, String aInterface, String aMine, String aPeer) {
        aRules.add(RoutingRule.out(aComment, aInterface, aMine, aPeer, "tcp", RoutingRule.EPHEMERAL_PORTS, "179").notrack());
        aRules.add(RoutingRule.in (aComment, aInterface, aPeer, aMine, "tcp", "179", RoutingRule.EPHEMERAL_PORTS).notrack().ttl255());
    }

    private static void addBgpServer(List<RoutingRule> aRules, String aComment, String aInterface, String aMine, String aPeer) {
        aRules.add(RoutingRule.in (aComment, aInterface, aPeer, aMine, "tcp", RoutingRule.EPHEMERAL_PORTS, "179").notrack().ttl255());
        aRules.add(RoutingRule.out(aComment, aInterface, aMine, aPeer, "tcp", "179", RoutingRule.EPHEMERAL_PORTS).notrack());
    }

    /** BFD control packets go both ways to 3784, each side from an ephemeral port (measured on BIRD 3.4.1). */
    private static void addBfd(List<RoutingRule> aRules, String aComment, String aInterface, String aMine, String aPeer) {
        aRules.add(RoutingRule.out(aComment, aInterface, aMine, aPeer, "udp", RoutingRule.EPHEMERAL_PORTS, "3784").notrack());
        aRules.add(RoutingRule.in (aComment, aInterface, aPeer, aMine, "udp", RoutingRule.EPHEMERAL_PORTS, "3784").notrack().ttl255());
    }

    /** VRRP advertisements to 224.0.0.18 from the real address of the pair's interface, sent from the base interface. */
    private void addVrrp(List<RoutingRule> aRules, THost aHost) {
        for (TInterface iface : aHost.interfaces) {
            Set<String> peers = new TreeSet<>();
            for (String virtual : virtualAddresses(iface)) {
                for (THost other : theConfigDao.listHosts()) {
                    if(other.name.equals(aHost.name)) {
                        continue;
                    }
                    for (TInterface otherIface : other.interfaces) {
                        if(virtualAddresses(otherIface).contains(virtual)) {
                            peers.add(other.name + " " + otherIface.ip);
                        }
                    }
                }
            }
            for (String peer : peers) {
                String[] nameAndAddress = peer.split(" ");
                aRules.add(RoutingRule.out("vrrp " + nameAndAddress[0], iface.name, iface.ip, "224.0.0.18", "vrrp", null, null));
                aRules.add(RoutingRule.in ("vrrp " + nameAndAddress[0], iface.name, nameAndAddress[1], "224.0.0.18", "vrrp", null, null).ttl255());
            }
        }
    }

    private static List<String> virtualAddresses(TInterface aInterface) {
        List<String> addresses = new ArrayList<>();
        if(hasText(aInterface.vip)) {
            addresses.add(aInterface.vip);
        }
        if(aInterface.vips != null) {
            for (TVirtualIpAddress vip : aInterface.vips) {
                addresses.add(vip.ip);
            }
        }
        return addresses;
    }

    /**
     * Network installation on a VLAN of the installation server (dnsmasq DHCP+TFTP, nginx): DHCP from
     * 0.0.0.0 and from the network, TFTP through the conntrack helper - the data comes from another port
     * of the server as RELATED - and HTTP from the link addresses (the host has no dummy0 yet).
     */
    private static void addInstall(List<RoutingRule> aRules, TInterface aInterface) {
        String net = Ipv4.networkOf(aInterface);
        String me = aInterface.ip;
        String name = aInterface.name;
        aRules.add(RoutingRule.in ("install dhcp", name, "0.0.0.0", "255.255.255.255", "udp", "68", "67"));
        aRules.add(RoutingRule.in ("install dhcp", name, net, me, "udp", "68", "67"));
        // REBINDING (RFC 2131 4.3.2): a client with an address asks by broadcast
        aRules.add(RoutingRule.in ("install dhcp", name, net, "255.255.255.255", "udp", "68", "67"));
        aRules.add(RoutingRule.out("install dhcp", name, me, "255.255.255.255", "udp", "67", "68"));
        aRules.add(RoutingRule.out("install dhcp", name, me, net, "udp", "67", "68"));
        aRules.add(RoutingRule.in ("install tftp", name, net, me, "udp", null, "69").helper("tftp").state("NEW,ESTABLISHED"));
        aRules.add(RoutingRule.out("install tftp", name, me, net, "udp", null, null).state("RELATED,ESTABLISHED"));
        aRules.add(RoutingRule.in ("install tftp", name, net, me, "udp", null, null).state("RELATED,ESTABLISHED"));
        aRules.add(RoutingRule.in ("install http", name, net, me, "tcp", null, "80").state("NEW,RELATED,ESTABLISHED"));
        aRules.add(RoutingRule.out("install http", name, me, net, "tcp", "80", null).state("RELATED,ESTABLISHED"));
    }

    /** The router's interfaces in the network of the first link (network A) of each routed host. */
    private List<TInterface> findInstallInterfaces(THost aRouter) {
        List<TInterface> interfaces = new ArrayList<>();
        for (THost routed : findRoutedHostsOf(aRouter)) {
            List<TInterface> links = linkInterfaces(routed);
            TInterface mine = RoutingValidator.findInterfaceInNetwork(aRouter, links.get(0));
            if(mine != null && !interfaces.contains(mine)) {
                interfaces.add(mine);
            }
        }
        Collections.sort(interfaces, new Comparator<TInterface>() {
            @Override
            public int compare(TInterface aLeft, TInterface aRight) {
                return Long.compare(Ipv4.parse(aLeft.ip), Ipv4.parse(aRight.ip));
            }
        });
        return interfaces;
    }

    private THost findSyncPeer(THost aHost) {
        TInterface sync = RoutingValidator.findSync(aHost);
        if(sync == null) {
            return null;
        }
        for (THost other : theConfigDao.listHosts()) {
            TInterface otherSync = other.name.equals(aHost.name) ? null : RoutingValidator.findSync(other);
            if(otherSync != null && Ipv4.inInterfaceNetwork(otherSync.ip, sync)) {
                return other;
            }
        }
        return null;
    }

    private boolean hasSameVipAddress(THost aLeft, THost aRight, String aGateway) {
        boolean leftFound = false;
        for (TInterface iface : aLeft.interfaces) {
            if (aGateway.equals(iface.vip)) {
                leftFound = true;
                break;
            }
        }

        if(!leftFound) {
            return false;
        }

        for (TInterface iface : aRight.interfaces) {
            if (aGateway.equals(iface.vip)) {
                return true;
            }
        }

        return false;
    }

    @Override
    public Set<InputMssPacket> getInputMssPackets(String aHostname) throws ConfigurationException {
        Set<InputMssPacket> ret = new HashSet<>();

        // 1. find all host where aHostname in in the access list
        // 2. interface all interfaces
        for (THost sourceHost : theConfigDao.listHosts()) {
            for (TService sourceServices : sourceHost.services) {
                for (TInterface sourceInterface : sourceHost.interfaces) {
                    if(sourceInterface.mss != null) {
                        for (String destinationHost : sourceServices.access) {
                            if(destinationHost.equals(aHostname)) {
                                if(destinationHost.equals(aHostname)) {
                                    ret.add(new InputMssPacket(
                                            sourceInterface.ip
                                            , sourceInterface.mss
                                            , sourceHost.name
                                            , sourceServices.url
                                    ));
                                }
                            }
                        }
                    }
                }
            }
        }

        return ret;
    }

    @Override
    public List<TBlockedIpAddress> getBlockedIpAddresses(String aHostname) {
        THost targetHost = theConfigDao.getHostByName(aHostname);
        return targetHost.blockedIpAddresses != null ? targetHost.blockedIpAddresses : Collections.emptyList();
    }

    @Override
    public List<InputPacket> getInputPackets(String aHostname) throws ConfigurationException {
        List<InputPacket> ret = new ArrayList<InputPacket>();

        THost targetHost = theConfigDao.getHostByName(aHostname);
        for (TService serviceConfig : targetHost.services) {

            UrlInfo serviceUrl = UrlInfo.parse(serviceConfig.url, targetHost.getDefaultIp(), theConfigDao);
            String serviceInterface = findInterfaceByIp(serviceUrl.address, targetHost.interfaces, aHostname);

            if(serviceInterface.equals("ipmi_nuc")) {
                continue;
            }

            List<Access> accessList;
            try {
                accessList = createAccessList("host " + aHostname, serviceConfig.access);
            } catch (Exception e) {
                throw new ConfigurationException("Could not create INPUT access list for host "+aHostname, e);
            }

            for (Access access : accessList) {
                THost sourceHost = access.host;

                List<String> sourceAddresses = findRoutedSourceAddresses(sourceHost, targetHost, serviceUrl.address);
                if(sourceAddresses == null) {
                    sourceAddresses = Collections.singletonList(findAddress(serviceUrl.address, sourceHost));
                }

                for (String sourceAddress : sourceAddresses) {
                    InputPacket packet = new InputPacket();

                    packet.destination_port = serviceUrl.port;
                    if("skip".equals(serviceUrl.address)) {
                        throw new ConfigurationException("Service " + serviceUrl.protocol + " has skip address at host " + aHostname
                                + ". Check that default interface has no address 'skip' or "
                                + " or specify ip address for the service."
                        );
                    }

                    packet.destination_address = serviceUrl.address;
                    // a routed host receives on eth0 or eth1 whatever interface holds the address; a router
                    // receives a routed host's packet over the VLAN of its zone, A or B - not on the interface
                    // of the address
                    packet.routed = targetHost.isRouted() || sourceHost.isRouted();
                    packet.input_interface  = packet.routed ? null : serviceInterface;
                    packet.app_protocol = hasText(serviceConfig.name) ? serviceUrl.protocol + ":" + serviceConfig.name : serviceUrl.protocol;
                    packet.protocol = theConfigDao.findProtocol(serviceUrl.protocol).protocol;
                    packet.source_address = sourceAddress;
                    packet.source_address_name = hasText(access.serviceName) ? sourceHost.name + ":" + access.serviceName : sourceHost.name;
                    packet.serviceDescription = serviceConfig.description;
                    packet.serviceJustification = serviceConfig.justification;

                    ret.add(packet);
                }
            }
        }

        Collections.sort(ret, new Comparator<InputPacket>() {
            @Override
            public int compare(InputPacket aLeft, InputPacket aRight) {
                int ret = aLeft.source_address_name.compareTo(aRight.source_address_name);
                if(ret==0) {
                    ret = aLeft.app_protocol.compareTo(aRight.app_protocol);
                }
                return ret;
            }
        });
        return ret;
    }

    protected static String findAddress(String aAddress, THost aHost) throws ConfigurationException {
        List<TInterface> interfaces = aHost.interfaces;
        if(interfaces==null || interfaces.isEmpty()) throw new IllegalStateException("No interfaces for host "+aHost.name);
        if(interfaces.size()==1) return aHost.getDefaultIp();

        if(aAddress.startsWith("0.0.0.0")) {
            return aHost.getDefaultIp();
        }

        int right = parseAddress(aAddress);
        int max = -1 ;
        String maxAddress  = null;
        for (TInterface iface : interfaces) {
            if(!Networks.isIpAddress(iface.ip)) {
                continue;
            }
            int left ;
            try {
                left= parseAddress(iface.ip);
            } catch (Exception e) {
                throw new IllegalStateException("Could not parse ip address "+iface.ip+ " for host "+aHost.name+" and interface "+iface.name);
            }
            int count = calcEqualsBits(right, left);
//            System.out.println(count+" " +Integer.toBinaryString(right) + " " + Integer.toBinaryString(left)+" "+left+" "+iface.ip);
            if(count>max) {
                max = count;
                maxAddress = iface.ip;
            }
        }
        if(maxAddress==null) {
            throw new ConfigurationException("Can't find address for "+aAddress+" in "+aHost.name);
        }
        return maxAddress;
    }

    private static int calcEqualsBits(int aLeft, int aRight) {
        String left = Integer.toBinaryString(aLeft);
        String right = Integer.toBinaryString(aRight);
        for(int i=0; i<left.length() && i<right.length(); i++) {
            if(left.charAt(i)!=right.charAt(i)) {
                return i-1;
            }
        }
        return left.length()-1;
    }

    private static int parseAddress(String aIp) throws ConfigurationException {
        try {
            int pos = aIp.indexOf('/');
            if(pos > 0) {
                aIp = aIp.substring(0, pos);
            }

            InetAddress address = Inet4Address.getByName(aIp);
            byte[] bytes = new byte[8];
            System.arraycopy(address.getAddress(), 0, bytes, 4, 4);
//            return ByteBuffer.wrap(bytes).getLong();

            return InetAddresses.coerceToInteger(address);
        } catch (UnknownHostException e) {
            throw new ConfigurationException("Can't parse ip address "+aIp, e);
        }
    }

    @Override
    public List<VrrpPacket> getVrrpPackets(String aHostname) {
        THost localHost = theConfigDao.getHostByName(aHostname);
        List<VrrpPacket> packets = new ArrayList<>();

        // fills local address and interface
        for (TInterface iface : localHost.interfaces) {
            if(hasText(iface.vip)) {
                packets.add(VrrpPacket.createWithLocal(iface.ip, iface.name, iface.vip));
            }
            if(iface.vips != null) {
                for (TVirtualIpAddress vip : iface.vips) {
                    packets.add(VrrpPacket.createWithLocal(iface.ip, iface.name, vip.ip));
                }
            }
        }

        // finds paired remote address
        for (VrrpPacket packet : packets) {
            findPairedRemoteVirtualAddress(packet.virtual_address, localHost.name, packet);
        }
        return packets;
    }

    public List<LinkedVrrpPacket> getLinkedVrrpPackets(String aHostname) {
        THost localHost = theConfigDao.getHostByName(aHostname);
        List<LinkedVrrpPacket> packets = new ArrayList<>();

        // linked hosts with vrrp
        for (TInterface localInterface : localHost.interfaces) {
            HostInterface linkedHostInterface = findConnectedInterface(localInterface);

            if(linkedHostInterface == null) {
                continue;
            }

            if(hasText(linkedHostInterface.iface.vip) || linkedHostInterface.iface.vips != null) {
                LinkedVrrpPacket packet = new LinkedVrrpPacket();
                packet.local_interface  = localInterface.name;
                packet.remote_address   = linkedHostInterface.iface.ip;
                packet.remote_host      = linkedHostInterface.host.name;
                packet.virtual_address  = linkedHostInterface.iface.vip; // todo add support for vips
                packets.add(packet);
            }
        }

        return packets;
    }

    private HostInterface findConnectedInterface(TInterface aLeftInterface) {
        for (THost rightHost : theConfigDao.listHosts()) {
            if(rightHost.gw != null && hasIpaddress(rightHost.gw, aLeftInterface)) {
                for (TInterface rightInterface : rightHost.interfaces) {
                    if(Networks.isInNetwork(aLeftInterface, rightInterface)) {
                        return new HostInterface(rightHost, rightInterface);
                    }
                }
            }
        }

        return null;
    }

    private boolean hasIpaddress(String aAddress, TInterface aInterface) {
        if(aAddress.equals(aInterface.ip)) {
            return true;
        }

        if(aInterface.vip!= null && aAddress.equals(aInterface.vip)) {
            return true;
        }

        if(aInterface.vips != null) {
            for (TVirtualIpAddress vip : aInterface.vips) {
                if(aAddress.equals(vip.ip)) {
                    return true;
                }
            }
        }

        return false;
    }

    private void findPairedRemoteVirtualAddress(String aAddress, String aIgnoreHost, VrrpPacket aPacket) {
        TInterface foundInterface = null;
        THost foundHost = null;

        for (THost host : theConfigDao.listHosts()) {
            if(host.name.equals(aIgnoreHost)) {
                continue;
            }

            for (TInterface iface : host.interfaces) {
                if(aAddress.equals(iface.ip)) {
                    throw new IllegalStateException(format("Virtual ip address '%s' has pair with bare interface %s.%s", aAddress, host.name, iface.name));
                }

                if(aAddress.equals(iface.vip)) {
                    if(foundInterface != null) {
                        throw new IllegalStateException(format("There are two additional virtual addresses %s.%s and %s.%s"
                                , foundHost.name, foundInterface.name, host.name, iface.name));
                    }
                    foundInterface = iface;
                    foundHost = host;
                }

                if(iface.vips!=null) {
                    for (TVirtualIpAddress vip : iface.vips) {
                        if(aAddress.equals(vip.ip)) {
                            if(foundInterface != null) {
                                throw new IllegalStateException(format("There are two additional virtual addresses %s.%s and %s.%s"
                                        , foundHost.name, foundInterface.name, host.name, iface.name));
                            }
                            foundInterface = iface;
                            foundHost = host;

                        }
                    }
                }
            }

        }

        if(foundInterface == null) {
             throw new IllegalStateException("There no any additional virtual interface with ip address "+aAddress);
        }

        aPacket.remote_host      = foundHost.name;
        aPacket.remote_interface = foundInterface.name;
        aPacket.remote_address   = foundInterface.ip;
    }

    @Override
    public List<OutputPacket> getOutputPackets(String aHostname) throws ConfigurationException {
        List<OutputPacket> ret = new ArrayList<OutputPacket>();

//        THost sourceHost = theConfigDao.getHostByName(aHostname);

        for (THost destinationHost : theConfigDao.listHosts()) {
            for (TService serviceConfig : destinationHost.services) {
                List<Access> accesses = createAccessList("host " + destinationHost.name, serviceConfig.access);
                for (Access access : accesses) {

                    THost sourceHost = access.host;

                    if(aHostname.equals(sourceHost.name)) {
                        UrlInfo serviceUrl = UrlInfo.parse(serviceConfig.url, destinationHost.getDefaultIp(), theConfigDao);

                        List<String> sourceAddresses = findRoutedSourceAddresses(sourceHost, destinationHost, serviceUrl.address);
                        for (String sourceAddress : sourceAddresses != null ? sourceAddresses : Collections.<String>singletonList(null)) {
                            OutputPacket packet = new OutputPacket();
                            packet.routed = sourceAddress != null;
                            packet.source_address = sourceAddress;

                            packet.app_protocol = serviceUrl.protocol;
                            packet.destination_address = serviceUrl.address;
                            packet.destination_address_name = destinationHost.name;
                            packet.protocol = theConfigDao.findProtocol(serviceUrl.protocol).protocol;
                            packet.destination_port = serviceUrl.port;
                            packet.serviceDescription = serviceConfig.description;
                            packet.serviceJustification = serviceConfig.justification;
                            packet.serviceName = serviceConfig.name;

                            packet.source_service = access.serviceName;
                            packet.destination_service = serviceConfig.name;

                            ret.add(packet);
                        }
                    }
                }
            }
        }

        Collections.sort(ret, new Comparator<OutputPacket>() {
            @Override
            public int compare(OutputPacket aLeft, OutputPacket aRight) {
                int ret = aLeft.destination_address_name.compareTo(aRight.destination_address_name);
                if(ret==0) {
                    ret = aLeft.app_protocol.compareTo(aRight.app_protocol);
                }
                return ret;
            }
        });
        return ret;
    }

    @Override
    public List<TCustomRule> getCustomRules(String aHostname, ChainType aChainType) {
        THost host = theConfigDao.getHostByName(aHostname);

        if (host.customRules == null) {
            return Collections.emptyList();
        }

        return host.customRules.stream()
                .filter(it -> {
                    if(it.chain == null) {
                        throw new IllegalStateException("No chain type for host " + aHostname + " and custom rule " + it);
                    }
                    return true;
                })
                .filter(it -> it.chain == aChainType)
                .collect(Collectors.toList());
    }


    private String findInterfaceByIp(String aAddress, List<TInterface> aInterfaces, String aHostname) throws ConfigurationException {
        for (TInterface iface : aInterfaces) {
            if(aAddress.equals(iface.ip) || aAddress.equals(iface.vip) ) {
                return iface.name;
            }
        }
        throw new ConfigurationException(String.format("Can't find ip %s in interfaces for host %s", aAddress, aHostname));
    }

    private boolean isPublicAddress(String aAddress) {
        return  Networks.isIpAddress(aAddress)
                && !aAddress.startsWith("10.")
                && !aAddress.startsWith("172.16")
                && !aAddress.startsWith("192.168");
    }

    private String findInterface(THost aMiddleHost, THost aConnectedHost) throws ConfigurationException {
        for (TInterface iface : aMiddleHost.interfaces) {
            if(iface.ip == null) {
                throw new ConfigurationException("Host '" + aMiddleHost.name + "' hasn't got ip address for interface '" + iface.name + "'");
            }

            if(iface.skipIpAddress()) {
                continue;
            }

            if(iface.ip.equals(aConnectedHost.gw)) {
                return iface.name;
            }

            if(aConnectedHost.gw.equals(iface.vip)) {
                return iface.name;
            }

            String interfaceName;
            if( hasText(interfaceName = findInVirtualAddresses(aConnectedHost.gw, aMiddleHost.interfaces)) ) {
                return interfaceName;
            }
        }
        throw new ConfigurationException(
                "Can't find interface at host " + aMiddleHost.name + " which connected to " + aConnectedHost.name +"."
                        + "\nCheck gateway (" + aConnectedHost.gw + ") at host " + aConnectedHost.name + " or ip addresses at host " + aMiddleHost.name
        );
    }

    private String findInVirtualAddresses(String aAddress, List<TInterface> interfaces) {
        for (TInterface iface : interfaces) {
            if(aAddress.equals(iface.vip)) {
                return iface.name;
            }

            if(iface.vips == null) {
                continue;
            }

            for (TVirtualIpAddress vip : iface.vips) {
                if(aAddress.equals(vip.ip)) {
                    return iface.name;
                }
            }
        }
        return null;
    }

    private ServiceInfo getServiceInfo(TService service, List<TInterface> aInterfaces, String aDefaultIpAddress) throws ConfigurationException {

        UrlInfo url = UrlInfo.parse(service.url, aDefaultIpAddress, theConfigDao);

        TProtocol protocol = theConfigDao.findProtocol(url.protocol);

        ServiceInfo info = new ServiceInfo();

        info.appProtocol = url.protocol;
        info.protocol = protocol.protocol;
        info.port = url.port;
        info.address = url.address;
        info.program = protocol.program;
        info.description = first(service.description, protocol.description);
        info.justification = first(service.description, protocol.justification);
        info.access = createAccessList("service "+service.name, service.access);
        if(service.nat!=null) {
            info.nat = UrlInfo.parse(service.nat, url.address, theConfigDao);
        }

        return info;
    }

    private List<Access> createAccessList(String aSource, List<String> aAccess) {
        if (aAccess == null) throw new IllegalStateException("Access list parameter is null for source " + aSource);

        Set<Access> list = new TreeSet<>();
        for (String hostname : aAccess) {
            // group
            if (hostname.startsWith("group-")) {
                String groupName = hostname.replaceAll("group-", "");
                list.addAll(convertToAccesses(theConfigDao.findHostsByGroup(groupName)));

            // ordinary host
            } else if(theConfigDao.isHostExist(hostname)) {
                THost host = theConfigDao.getHostByName(hostname);
                list.add(new Access(host));

            // service
            } else if( isServiceRegistered(hostname) ) {
                list.addAll(findHostsWithService(hostname));

            // has pattern
            } else if(hostname.endsWith("-*")) {
                list.addAll(convertToAccesses(theConfigDao.getHostByPattern(hostname)));

            } else {
                throw new IllegalStateException("Host or service '" + hostname + "' not found in access list for "+aSource);
            }
        }
        return new ArrayList<>(list);
    }

    private boolean isServiceRegistered(String aServiceName) {
        aServiceName = aServiceName.replace(".service", "");
        for (THost host : theConfigDao.listHosts()) {
            for (TService service : host.services) {
                if(aServiceName.equals(service.name)) {
                    return true;
                }
            }
        }
        return false;
    }

    private List<Access> findHostsWithService(String aServiceName) {
        aServiceName = aServiceName.replace(".service", "");
        List<Access> accessList = new ArrayList<>();
        for (THost host : theConfigDao.listHosts()) {
            for (TService service : host.services) {
                if(aServiceName.equals(service.name)) {
                    accessList.add(new Access(host, aServiceName));
                }
            }
        }

        if(accessList.isEmpty()) {
            throw new IllegalStateException("No hosts with service " + aServiceName);
        }
        return accessList;
    }

    private Collection<Access> convertToAccesses(Collection<? extends THost> aHosts) {
        List<Access> accesses = new ArrayList<>();
        for (THost host : aHosts) {
            accesses.add(new Access(host));
        }
        return accesses;
    }

    private final IConfigDao theConfigDao;
    private final Yaml       yaml;
}
