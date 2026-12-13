package com.payneteasy.firewall.dao.model;

import java.util.List;

/**
 * routing.yml - the parameters of a routed (BGP) description that belong to no single host.
 *
 * Required as soon as one host declares {@code routers:}; absent in descriptions with static gateways.
 */
public class TRouting {

    /** AS number of the routers (pfw-1, pfw-2): iBGP between them. */
    public int as_routers;

    /** AS number of every routed host: eBGP with the routers. */
    public int as_hosts;

    /** Networks the routers always give the hosts and keep unreachable in their kernel: 10.116.0.0/16 … */
    public List<String> internal_nets;

    /** The network of the service addresses (dummy0 /32): 10.116.0.0/16. */
    public String service_net;

    /** The router that serves network installation (DHCP, TFTP, HTTP) on the zone VLANs; null - none. */
    public String install_server;

    @Override
    public String toString() {
        return "TRouting{" +
                "as_routers=" + as_routers +
                ", as_hosts=" + as_hosts +
                ", internal_nets=" + internal_nets +
                ", service_net='" + service_net + '\'' +
                ", install_server='" + install_server + '\'' +
                '}';
    }
}
