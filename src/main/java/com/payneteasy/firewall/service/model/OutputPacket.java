package com.payneteasy.firewall.service.model;

/**
 *
 */
public class OutputPacket extends AbstractPacket {

    public String destination_address_name;
    public String serviceName;

    /** Set only for routed packets: the address the host sends from (service address or a link). */
    public String source_address;

    public String getSource_address() {
        return source_address;
    }

    public String getDestination_address_name() {
        return destination_address_name;
    }


}
