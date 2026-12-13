package com.payneteasy.firewall.service.model;

import java.util.ArrayList;
import java.util.List;

/**
 * Anti-spoofing chain of a router in *raw PREROUTING, derived from the description.
 *
 * On a zone VLAN only the network of the VLAN and the service addresses of the hosts linked into it may
 * appear as a source - everything else is dropped, so a host of one zone cannot pretend to be a host of
 * another (rp_filter is loose on purpose: replies may come back over the other network). On the other
 * interfaces (WAN and its vmac) the internal networks are dropped. The sync link is not filtered: the
 * other router forwards any source over it.
 */
public class SourceFilter {

    public String       name;
    public List<String> interfaces = new ArrayList<>();
    public List<String> allowed    = new ArrayList<>();
    public List<String> denied     = new ArrayList<>();
    /** DHCP discovery from 0.0.0.0 on a VLAN of the installation server. */
    public boolean      dhcp;

    public String getName() {
        return name;
    }

    public List<String> getInterfaces() {
        return interfaces;
    }

    public List<String> getAllowed() {
        return allowed;
    }

    public List<String> getDenied() {
        return denied;
    }

    public boolean getDhcp() {
        return dhcp;
    }

    /** An allow-list ends in DROP; a deny-list returns everything it did not name. */
    public boolean getDefault_drop() {
        return !allowed.isEmpty();
    }
}
