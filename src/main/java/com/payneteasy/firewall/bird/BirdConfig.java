package com.payneteasy.firewall.bird;

import java.util.ArrayList;
import java.util.List;

/**
 * The model bird.mustache renders: one BIRD 3 configuration, of a router or of a routed host.
 *
 * Keys are not here - only their labels. The template writes {{ key('label', length) }} and ansible
 * computes the key from ROUTING_MASTER_KEY when it renders the file; firewall-config never sees a secret.
 */
public class BirdConfig {

    public String  hostname;
    public String  routerId;
    public boolean router;
    public boolean server;

    /** min rx/tx interval, multiplier and authentication - the common part of every BFD session. */
    public String  bfdTimers;
    public int     asRouters;
    public int     asHosts;
    public String  errorWaitTime;

    // ------------------------------------------------------------------ router
    public List<String>        internalNets = new ArrayList<>();
    public String              vip;
    public String              gateway;
    /** "10.116.0.0/16{32,32}": the /32 of the service addresses. */
    public String              serviceHosts;
    public List<RouterSession> sessions = new ArrayList<>();
    public Peer                peer;

    // ------------------------------------------------------------------ routed host
    public int                 zone;
    public String              dummy;
    public List<BfdInterface>  bfdInterfaces = new ArrayList<>();
    public List<ZoneStatic>    zoneStatics = new ArrayList<>();
    public List<FwSession>     fwSessions = new ArrayList<>();
    /** "10.116.0.0/16, 10.117.0.0/16, 10.118.0.0/16, 0.0.0.0/0" */
    public String              importNets;
    /** "10.116.20.0/24{32,32}": the service addresses of the own zone - never through a router. */
    public String              ownZoneHosts;
    public int                 receiveLimit;

    public boolean getHasZoneNeighbours() {
        return !zoneStatics.isEmpty();
    }

    /** eBGP session of a router with one link of a routed host. */
    public static class RouterSession {
        public String protocol;
        public String hostname;
        public String net;
        public String local;
        public String neighbor;
        public String iface;
        public String bgpKey;
        public String bfdKey;
        public String service;
    }

    /** iBGP with the other router over the sync link. */
    public static class Peer {
        public String name;
        public String local;
        public String neighbor;
        public String iface;
    }

    /** BFD of the static routes to the neighbours in the zone, one key per network of the zone. */
    public static class BfdInterface {
        public String net;
        public String iface;
        public String key;
    }

    /** Static /32 routes to the neighbours in the zone over one network, guarded by BFD. */
    public static class ZoneStatic {
        public String id;
        public int    preference;
        public List<ZoneRoute> routes = new ArrayList<>();
    }

    public static class ZoneRoute {
        public String service;
        public String via;
        public String hostname;
    }

    /** eBGP session of a routed host with one router over one of its links. */
    public static class FwSession {
        public String protocol;
        public String router;
        public String net;
        public String local;
        public String neighbor;
        public String iface;
        public int    preference;
    }
}
