package com.payneteasy.firewall.service;

import com.payneteasy.firewall.dao.model.ChainType;
import com.payneteasy.firewall.dao.model.TBlockedIpAddress;
import com.payneteasy.firewall.dao.model.TCustomRule;
import com.payneteasy.firewall.service.model.*;

import java.util.List;
import java.util.Set;

/**
 *
 */
public interface IPacketService {

    List<Packet> getForwardPackets(String aHostname) throws ConfigurationException;

    List<InputPacket> getInputPackets(String aHostname) throws ConfigurationException;

    Set<InputMssPacket> getInputMssPackets(String aHostname) throws ConfigurationException;

    List<OutputPacket> getOutputPackets(String aHostname) throws ConfigurationException;

    List<VrrpPacket> getVrrpPackets(String aHostname);

    List<LinkedVrrpPacket> getLinkedVrrpPackets(String aHostname);

    List<TBlockedIpAddress> getBlockedIpAddresses(String aHostname);

    List<TCustomRule> getCustomRules(String aHost, ChainType aChainType);

    /** BGP, BFD, VRRP, conntrackd and installation rules of a routed description; empty otherwise. */
    List<RoutingRule> getRoutingRules(String aHostname);

    /** Anti-spoofing chains of a router of routed hosts; empty for any other host. */
    List<SourceFilter> getSourceFilters(String aHostname);

    /** The host routes for routed (BGP) hosts: its FORWARD drops INVALID without a reset. */
    boolean isRouterOfRoutedHosts(String aHostname);
}
