package com.payneteasy.firewall.service.model;

/**
 * One direction of one session of the routing machinery - BGP, BFD, VRRP, conntrackd, network
 * installation - derived from the topology, never declared as a service.
 *
 * Every rule is pinned to an interface, both addresses and both ports: these packets bypass conntrack
 * (notrack) and are accepted stateless, so a rule matching on one port only would let anything with
 * that source port in (CLAUDE.md, the "--sport 179" lesson).
 */
public class RoutingRule {

    public static final String IN  = "in";
    public static final String OUT = "out";

    /** Ephemeral ports of the kernel (net.ipv4.ip_local_port_range): BGP clients and BFD sources use them. */
    public static final String EPHEMERAL_PORTS = "32768:60999";

    public String  comment;
    public String  direction;
    public String  iface;
    public String  source;
    public String  destination;
    public String  protocol;
    public String  sport;
    public String  dport;
    /** Accept only TTL 255: the packet comes from the directly connected peer (GTSM, RFC 5881, RFC 5798). */
    public boolean ttl255;
    /** The packet is taken out of conntrack in *raw and accepted as UNTRACKED in *filter. */
    public boolean notrack;
    /** A conntrack state for a tracked rule, e.g. RELATED,ESTABLISHED; null - any. */
    public String  state;
    /** A conntrack helper assigned in *raw (tftp: the data comes back from another port as RELATED). */
    public String  helper;

    public static RoutingRule in(String aComment, String aInterface, String aSource, String aDestination, String aProtocol, String aSport, String aDport) {
        return create(IN, aComment, aInterface, aSource, aDestination, aProtocol, aSport, aDport);
    }

    public static RoutingRule out(String aComment, String aInterface, String aSource, String aDestination, String aProtocol, String aSport, String aDport) {
        return create(OUT, aComment, aInterface, aSource, aDestination, aProtocol, aSport, aDport);
    }

    private static RoutingRule create(String aDirection, String aComment, String aInterface, String aSource, String aDestination, String aProtocol, String aSport, String aDport) {
        RoutingRule rule = new RoutingRule();
        rule.direction   = aDirection;
        rule.comment     = aComment;
        rule.iface       = aInterface;
        rule.source      = aSource;
        rule.destination = aDestination;
        rule.protocol    = aProtocol;
        rule.sport       = aSport;
        rule.dport       = aDport;
        return rule;
    }

    public RoutingRule ttl255() {
        ttl255 = true;
        return this;
    }

    public RoutingRule notrack() {
        notrack = true;
        return this;
    }

    public RoutingRule helper(String aHelper) {
        helper = aHelper;
        return this;
    }

    public String getHelper() {
        return helper;
    }

    public RoutingRule state(String aState) {
        state = aState;
        return this;
    }

    public String getComment() {
        return comment;
    }

    public String getRaw_chain() {
        return IN.equals(direction) ? "PREROUTING" : "OUTPUT";
    }

    public String getFilter_chain() {
        return IN.equals(direction) ? "INPUT" : "OUTPUT";
    }

    public String getIface_option() {
        return (IN.equals(direction) ? "-i " : "-o ") + iface;
    }

    /** "-s 10.117.20.21/32 -d 10.117.20.2/32 -p tcp --sport 32768:60999 --dport 179" */
    public String getMatch() {
        StringBuilder sb = new StringBuilder();
        sb.append("-s ").append(cidr(source)).append(" -d ").append(cidr(destination)).append(" -p ").append(protocol);
        if (sport != null) {
            sb.append(" --sport ").append(sport);
        }
        if (dport != null) {
            sb.append(" --dport ").append(dport);
        }
        return sb.toString();
    }

    private static String cidr(String aAddress) {
        return aAddress.contains("/") ? aAddress : aAddress + "/32";
    }

    public boolean getTtl255() {
        return ttl255;
    }

    public boolean getNotrack() {
        return notrack;
    }

    public String getState() {
        return state;
    }

    @Override
    public String toString() {
        return direction + " " + getIface_option() + " " + getMatch() + (ttl255 ? " ttl255" : "") + (notrack ? " notrack" : "") + (state != null ? " " + state : "");
    }
}
