package com.payneteasy.firewall.dao.model;

import com.google.common.collect.Lists;
import com.payneteasy.firewall.util.Networks;

import java.util.ArrayList;
import java.util.List;
import java.util.StringJoiner;
import java.util.stream.Collectors;

/**
 *
 */
public class THost {

    public String name;

    public String description;
    public String justification;

    public String gw;

    public String group;

    public List<TInterface> interfaces;

    public List<TService> services = Lists.newArrayList();

    public String color;

    public List<TBlockedIpAddress> blockedIpAddresses;

    /**
     * The host is outside our address space, even though its address is private -
     * a partner reached over a tunnel. Traffic towards it is SNAT-ed to the nat:
     * address of the service, exactly as for a public destination.
     */
    public boolean external_peer;

    /**
     * Hosts that route for this host by BGP (SPB-1), instead of a static {@code gw}. A host with
     * routers is "routed": its rules are derived without interfaces and its default address is the
     * interface with {@code role: service}. Mutually exclusive with {@code gw}.
     */
    public List<String> routers;

    public boolean isRouted() {
        return routers != null && !routers.isEmpty();
    }

    /** The interface with {@code role: service}, or null. */
    public TInterface getServiceInterface() {
        for (TInterface iface : interfaces) {
            if (iface.isService()) {
                return iface;
            }
        }
        return null;
    }

    public String getDefaultIp() {
        TInterface service = getServiceInterface();
        if(service != null) {
            return service.ip;
        }

        String ip = interfaces.get(0).ip;
        if(Networks.isIpAddress(ip)) {
            return ip;
        }

        for (TInterface iface : interfaces) {
            if(Networks.isIpAddress(iface.ip)) {
                return iface.ip;
            }
        }
        throw new IllegalStateException("There no default ip address for host "+name);
    }

    public List<String> getAllIpAddresses() {
        List<String> ips = new ArrayList<>();
        for (TInterface iface : interfaces) {
            ips.addAll(iface.getAllIpAddresses());
        }
        return ips;
    }

    public String services_links;

    public List<TInterface> getL2Interfaces() {
        return interfaces.stream()
                .filter(it -> !it.name.startsWith("bond"))
                .collect(Collectors.toList());
    }

    public List<TCustomRule> customRules;

    @Override
    public String toString() {
        return "THost{" +
                "name='" + name + '\'' +
                ", description='" + description + '\'' +
                ", justification='" + justification + '\'' +
                ", gw='" + gw + '\'' +
                ", group='" + group + '\'' +
                ", interfaces=" + interfaces +
                ", services=" + services +
                ", color='" + color + '\'' +
                ", blockedIpAddresses=" + blockedIpAddresses +
                ", external_peer=" + external_peer +
                (routers != null ? ", routers=" + routers : "") +
                ", services_links='" + services_links + '\'' +
                ", customRules=" + customRules +
                '}';
    }
}
