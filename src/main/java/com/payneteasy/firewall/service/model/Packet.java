package com.payneteasy.firewall.service.model;

/**
 *
 */
public class Packet extends AbstractPacket {
    public String type;

    public String source_address;
    public String source_address_name;
    public String destination_address_name;

    public String input_interface;
    public String output_interface;

    public String source_nat_address;

    public String destination_nat_address;
    public int destination_nat_port;
    public String program;

    /**
     * Interface options of a routed packet, per direction: the external side keeps its interface - out of
     * the WAN, in over its vmac, where the VIP lives - and a router's own flow through the other router is
     * pinned to the sync link. A routed side has none: A, B or sync. Empty strings when not set.
     */
    public String forward_interfaces = "";
    public String reply_interfaces   = "";
    /** " -i vrrp.17" for DNAT of a routed packet: only what came from outside is translated. */
    public String dnat_interface     = "";

    public String getForward_interfaces() {
        return forward_interfaces;
    }

    public String getReply_interfaces() {
        return reply_interfaces;
    }

    /**
     * " -m conntrack --ctorigdst <vip> --ctorigdstport <port>" on the forward rule of a routed DNAT packet:
     * only a packet that was really sent to the published address passes - not one sent to the internal
     * address directly over the same interface.
     */
    public String dnat_origin = "";

    public String getDnat_origin() {
        return dnat_origin;
    }

    public String getDnat_interface() {
        return dnat_interface;
    }

    public String getSource_address_name() {
        return source_address_name;
    }

    public String getDestination_address_name() {
        return destination_address_name;
    }

    public String getProgram() {
        return program;
    }

    public String getType() {
        return type;
    }

    public String getSource_address() {
        return source_address;
    }

    public String getInput_interface() {
        return input_interface;
    }

    public String getOutput_interface() {
        return output_interface;
    }

    public String getSource_nat_address() {
        return source_nat_address;
    }

    public String getDestination_nat_address() {
        return destination_nat_address;
    }

    public int getDestination_nat_port() {
        return destination_nat_port;
    }
}
