package com.payneteasy.firewall.util;

import com.payneteasy.firewall.dao.model.TInterface;
import org.junit.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

public class Ipv4Test {

    @Test
    public void parsesAndFormats() {
        assertThat(Ipv4.format(Ipv4.parse("10.116.20.21")), is("10.116.20.21"));
        assertThat(Ipv4.parse("255.255.255.255"), is(0xFFFFFFFFL));
        assertThat(Ipv4.parse("10.116.0.0/16"), is(Ipv4.parse("10.116.0.0")));
    }

    @Test
    public void rejectsWhatIsNotAnAddress() {
        for (String bad : new String[]{"10.1.2", "10.1.2.256", "10.1.2.x", "", "1.2.3.4.5"}) {
            try {
                Ipv4.parse(bad);
                throw new AssertionError("accepted " + bad);
            } catch (IllegalArgumentException e) {
                assertThat(e.getMessage(), containsString("Not an IPv4 address"));
            }
        }
    }

    @Test
    public void matchesNetworksOfAnyLength() {
        assertThat(Ipv4.inCidr("10.116.20.21", "10.116.0.0/16"), is(true));
        assertThat(Ipv4.inCidr("10.117.20.21", "10.116.0.0/16"), is(false));
        assertThat(Ipv4.inCidr("10.117.0.2", "10.117.0.0/30"), is(true));
        assertThat(Ipv4.inCidr("10.117.0.5", "10.117.0.0/30"), is(false));
        assertThat(Ipv4.inCidr("203.0.113.7", "203.0.113.0/29"), is(true));
        assertThat(Ipv4.inCidr("1.2.3.4", "0.0.0.0/0"), is(true));
        assertThat(Ipv4.inCidr("10.116.20.21", "10.116.20.21"), is(true));
        assertThat(Ipv4.inCidr("10.116.20.22", "10.116.20.21"), is(false));
    }

    /** An absent netmask is /24 here too - but an explicit 24 works, unlike getLongNetmask(). */
    @Test
    public void anInterfaceWithoutANetmaskIsSlash24() {
        TInterface iface = new TInterface();
        iface.name = "eth0";
        iface.ip = "10.117.20.21";
        assertThat(Ipv4.prefixLength(iface), is(24));
        assertThat(Ipv4.networkOf(iface), is("10.117.20.0/24"));

        iface.netmask = "30";
        iface.ip = "10.117.0.2";
        assertThat(Ipv4.networkOf(iface), is("10.117.0.0/30"));

        iface.netmask = "24";
        assertThat(Ipv4.prefixLength(iface), is(24));
    }

    @Test
    public void rejectsABadPrefix() {
        try {
            Ipv4.prefixLengthOfCidr("10.0.0.0/33");
            throw new AssertionError("accepted /33");
        } catch (IllegalArgumentException e) {
            assertThat(e.getMessage(), containsString("outside 0..32"));
        }
    }
}
