package com.payneteasy.firewall.dao;

import com.payneteasy.firewall.dao.model.THost;
import com.payneteasy.firewall.testing.TestFixtures;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

/**
 * Loading a routed (BGP) description: routers:, role:, vmac: and routing.yml.
 *
 * Each negative test copies bgp-network and breaks exactly one thing (replaceOnce fails if the
 * text to break is not there), so the description is otherwise valid - including protocols.yml -
 * and the test cannot pass for the wrong reason. Every one checks the message, which is the
 * product's error UX: it must name the host and the interface.
 */
public class RoutedModelTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void loadsTheRoutedFixture() throws Exception {
        ConfigDaoYaml dao = new ConfigDaoYaml(TestFixtures.bgpNetworkDir());

        THost server = dao.getHostByName("srv-pro-1");
        assertThat(server.isRouted(), is(true));
        assertThat(server.routers, contains("pfw-1", "pfw-2"));
        assertThat(server.gw, is(nullValue()));
        assertThat(dao.getHostByName("pfw-1").isRouted(), is(false));
        assertThat(dao.getRouting().as_routers, is(65001));
        assertThat(dao.getRouting().install_server, is("pfw-1"));
    }

    /** dummy0 is the default address even when it is not the first interface. */
    @Test
    public void theDefaultAddressOfARoutedHostIsItsServiceAddress() throws Exception {
        File dir = copy();
        File file = new File(dir, "hosts/internal/srv-pro-1.yml");
        // move dummy0 after the links
        String text = TestFixtures.readFile(file);
        String dummy = "- name:    dummy0\n  ip:      10.116.20.21\n  netmask: 32\n  role:    service\n\n";
        TestFixtures.replaceOnce(file, dummy, "");
        TestFixtures.replaceOnce(file, "- name: ipmi", dummy + "- name: ipmi");
        assertThat(TestFixtures.readFile(file), not(is(text)));

        THost host = new ConfigDaoYaml(dir).getHostByName("srv-pro-1");

        assertThat(host.interfaces.get(0).name, is("eth0"));
        assertThat(host.getDefaultIp(), is("10.116.20.21"));
    }

    /** A description without routers: needs no routing.yml - MSK and the demo network load as before. */
    @Test
    public void aDescriptionWithoutRoutedHostsNeedsNoRoutingYml() throws Exception {
        ConfigDaoYaml dao = new ConfigDaoYaml(TestFixtures.demoNetworkDir());

        assertThat(dao.getRouting(), is(nullValue()));
    }

    @Test
    public void gwAndRoutersTogetherFail() throws Exception {
        assertFails("hosts/internal/srv-pro-1.yml", "routers: [pfw-1, pfw-2]", "gw: 10.117.20.2\nrouters: [pfw-1, pfw-2]",
                "Host srv-pro-1 has both gw (10.117.20.2) and routers [pfw-1, pfw-2]");
    }

    @Test
    public void anUnknownRouterFails() throws Exception {
        assertFails("hosts/internal/srv-pro-1.yml", "routers: [pfw-1, pfw-2]", "routers: [pfw-1, pfw-9]",
                "Host srv-pro-1 lists router 'pfw-9', which is not a host");
    }

    @Test
    public void aRoutedRouterFails() throws Exception {
        assertFails("hosts/internal/srv-pro-1.yml", "routers: [pfw-1, pfw-2]", "routers: [pfw-1, srv-pro-2]",
                "Host srv-pro-1 lists router srv-pro-2, which itself has routers [pfw-1, pfw-2]");
    }

    @Test
    public void aRouterWithoutAnInterfaceInTheLinkNetworkFails() throws Exception {
        assertFails("hosts/internal/pfw-2.yml", "- name: enp1s0f3.220\n  ip:   10.118.20.3", "- name: enp1s0f3.220\n  ip:   10.119.20.3",
                "Router pfw-2 has no interface in 10.118.20.0/24, the network of srv-pro-1.eth1 (10.118.20.21)");
    }

    @Test
    public void aRoutedHostWithoutAServiceInterfaceFails() throws Exception {
        assertFails("hosts/internal/srv-pro-1.yml", "  role:    service\n", "",
                "Routed host srv-pro-1 must have exactly one interface with role 'service' (dummy0), found 0");
    }

    @Test
    public void twoServiceInterfacesFail() throws Exception {
        assertFails("hosts/internal/srv-pro-1.yml", "- name: ipmi\n  ip:   skip", "- name: dummy1\n  ip:   10.116.20.99\n  netmask: 32\n  role: service",
                "Routed host srv-pro-1 must have exactly one interface with role 'service' (dummy0), found 2 [dummy0, dummy1]");
    }

    @Test
    public void aServiceInterfaceWithoutSlash32Fails() throws Exception {
        assertFails("hosts/internal/srv-pro-1.yml", "  netmask: 32\n", "",
                "Service interface dummy0 of host srv-pro-1 must have netmask: 32 (it is absent, i.e. /24)");
    }

    @Test
    public void aServiceAddressOutsideServiceNetFails() throws Exception {
        assertFails("hosts/internal/srv-pro-1.yml", "  ip:      10.116.20.21", "  ip:      10.99.20.21",
                "Service address 10.99.20.21 of host srv-pro-1 is outside service_net 10.116.0.0/16 of routing.yml");
    }

    @Test
    public void aRepeatedServiceAddressFails() throws Exception {
        assertFails("hosts/internal/srv-pro-2.yml", "  ip:      10.116.20.22", "  ip:      10.116.20.21",
                "Service address 10.116.20.21 is used twice");
    }

    @Test
    public void aServiceAddressOnAnotherHostsInterfaceFails() throws Exception {
        assertFails("hosts/internal/pfw-2.yml", "  ip:   10.118.20.3", "  ip:   10.118.20.3\n  vip:  10.116.20.21",
                "Service address 10.116.20.21 of srv-pro-1.dummy0 is also an address of pfw-2.enp1s0f3.220");
    }

    @Test
    public void anUnknownRoleFails() throws Exception {
        assertFails("hosts/internal/srv-pro-1.yml", "  role:    service", "  role:    loopback",
                "Interface dummy0 of host srv-pro-1 has unknown role 'loopback'");
    }

    @Test
    public void aRoleWithoutAnAddressFails() throws Exception {
        assertFails("hosts/internal/srv-pro-1.yml", "- name: ipmi\n  ip:   skip", "- name: ipmi\n  ip:   skip\n  role: sync",
                "Interface ipmi of host srv-pro-1 has role 'sync' but no address (ip: skip)");
    }

    @Test
    public void vmacWithoutVirtualAddressesFails() throws Exception {
        assertFails("hosts/internal/pfw-1.yml", "- name: eno1\n  ip:   skip", "- name: eno1\n  ip:   skip\n  vmac: vrrp.9",
                "Interface eno1 of host pfw-1 has vmac 'vrrp.9' but neither vip nor vips");
    }

    @Test
    public void syncOnARoutedHostFails() throws Exception {
        assertFails("hosts/internal/srv-pro-1.yml", "- name: ipmi\n  ip:   skip", "- name: sync0\n  ip:   10.117.0.9\n  netmask: 30\n  role: sync",
                "Interface sync0 of host srv-pro-1 has role 'sync', but srv-pro-1 is not a router of any host");
    }

    @Test
    public void twoSyncInterfacesFail() throws Exception {
        assertFails("hosts/internal/pfw-1.yml", "- name: eno1\n  ip:   skip", "- name: eno1\n  ip:   10.117.0.5\n  netmask: 30\n  role: sync",
                "Host pfw-1 has 2 interfaces with role 'sync'");
    }

    @Test
    public void aSyncLinkWithoutAPeerFails() throws Exception {
        assertFails("hosts/internal/pfw-2.yml", "  ip:      10.117.0.2", "  ip:      10.117.0.6",
                "Sync link pfw-1.enp1s0f1 (10.117.0.1) must have exactly one peer router with a sync interface in 10.117.0.0/30, found []");
    }

    @Test
    public void routedHostsWithoutRoutingYmlFail() throws Exception {
        File dir = copy();
        assertThat(new File(dir, "routing.yml").delete(), is(true));

        assertFailsIn(dir, "declares routers [pfw-1, pfw-2], but there is no routing.yml");
    }

    @Test
    public void routingYmlWithoutServiceNetFails() throws Exception {
        assertFails("routing.yml", "service_net:    10.116.0.0/16\n", "",
                "routing.yml: service_net is not set");
    }

    @Test
    public void aBrokenInternalNetFails() throws Exception {
        assertFails("routing.yml", "10.118.0.0/16]", "10.118.0.0/40]",
                "routing.yml internal_nets: '10.118.0.0/40' is not an IPv4 network");
    }

    @Test
    public void anUnknownInstallServerFails() throws Exception {
        assertFails("routing.yml", "install_server: pfw-1", "install_server: pfw-9",
                "routing.yml: install_server 'pfw-9' is not a host");
    }

    @Test
    public void aMissingAsNumberFails() throws Exception {
        assertFails("routing.yml", "as_hosts:       65002\n", "", "routing.yml: as_routers (65001) and as_hosts (0) must both be set");
    }

    @Test
    public void emptyInternalNetsFail() throws Exception {
        assertFails("routing.yml", "internal_nets:  [10.116.0.0/16, 10.117.0.0/16, 10.118.0.0/16]", "internal_nets:  []",
                "routing.yml: internal_nets is empty");
    }

    @Test
    public void aBadBfdIntervalFails() throws Exception {
        assertFails("routing.yml", "bfd_interval:    100 ms", "bfd_interval:    100", "routing.yml: bfd_interval '100' must be like '100 ms'");
    }

    @Test
    public void aMissingBfdMultiplierFails() throws Exception {
        assertFails("routing.yml", "bfd_multiplier:  3\n", "", "routing.yml: bfd_multiplier (0) must be set");
    }

    @Test
    public void aBadErrorWaitTimeFails() throws Exception {
        assertFails("routing.yml", "error_wait_time: 1, 60", "error_wait_time: soon", "routing.yml: error_wait_time 'soon' must be like '1, 60'");
    }

    @Test
    public void aMissingRouterPreferenceFails() throws Exception {
        assertFails("routing.yml", "  pfw-2: [120, 110]\n", "",
                "routing.yml: preferences of router pfw-2 must list 2 values - one per link of srv-out-1 [eth0, eth1] - found null");
    }

    @Test
    public void aPreferencePerLinkIsRequired() throws Exception {
        assertFails("routing.yml", "  pfw-1: [140, 130]", "  pfw-1: [140]",
                "routing.yml: preferences of router pfw-1 must list 2 values - one per link of srv-out-1 [eth0, eth1] - found [140]");
    }

    /** On a host with gw a service role would silently move its default address - not allowed. */
    @Test
    public void aServiceRoleOnAHostWithGwFails() throws Exception {
        assertFails("hosts/internal/pfw-1.yml", "- name: eno1\n  ip:   skip", "- name: eno1\n  ip:   10.116.0.2\n  netmask: 32\n  role: service",
                "Interface eno1 of host pfw-1 has role 'service', but pfw-1 has no routers");
    }

    /**
     * A /16 link contains the routers' /30 sync link; matching by containment would pick enp1s0f1 as the
     * router's interface towards the host. The networks must be equal.
     */
    @Test
    public void aLinkWiderThanTheRoutersVlanFails() throws Exception {
        assertFails("hosts/internal/srv-pro-1.yml", "- name: eth0\n  ip:   10.117.20.21", "- name: eth0\n  ip:   10.117.20.21\n  netmask: 16",
                "Router pfw-1 has no interface in 10.117.0.0/16, the network of srv-pro-1.eth0 (10.117.20.21)");
    }

    /** Two router interfaces in one network: which carries the session would be the first one listed. */
    @Test
    public void twoRouterInterfacesInTheLinkNetworkFail() throws Exception {
        assertFails("hosts/internal/pfw-1.yml", "- name: eno1\n  ip:   skip", "- name: eno1\n  ip:   10.117.20.9",
                "Router pfw-1 has 2 interfaces [eno1, eno1.220] in 10.117.20.0/24, the network of srv-pro-1.eth0 (10.117.20.21)");
    }

    /** The BIRD zone (third octet) and the iptables neighbours (shared links) must agree. */
    @Test
    public void aServiceAddressOutsideTheZoneOfItsLinksFails() throws Exception {
        assertFails("hosts/internal/srv-pro-2.yml", "  ip:      10.116.20.22", "  ip:      10.116.21.22",
                "Hosts srv-pro-1 (10.116.20.21) and srv-pro-2 (10.116.21.22) share a link network but are in different zones");
    }

    @Test
    public void oneZoneWithoutSharedLinksFails() throws Exception {
        assertFails("hosts/internal/srv-pub-1.yml", "  ip:      10.116.1.21", "  ip:      10.116.3.22",
                "Hosts srv-pub-1 (10.116.3.22) and srv-ui-1 (10.116.3.21) do not share a link network but are in one zone");
    }

    /** Network A is the first link everywhere: the BFD key of the zone is named a/b after it. */
    @Test
    public void swappedLinksFail() throws Exception {
        assertFails("hosts/internal/srv-pro-2.yml",
                "- name: eth0\n  ip:   10.117.20.22\n\n- name: eth1\n  ip:   10.118.20.22",
                "- name: eth0\n  ip:   10.118.20.22\n\n- name: eth1\n  ip:   10.117.20.22",
                "Network 10.117.20.0/24 is link 1 of srv-pro-1 (eth0) but link 2 of srv-pro-2 (eth1)");
    }

    /**
     * A /16 link of one zone contains the /24 links of the others: iptables would call them neighbours by
     * containment while BIRD routes between them. Overlapping but different link networks are rejected.
     */
    @Test
    public void overlappingLinkNetworksFail() throws Exception {
        File dir = copy();
        TestFixtures.replaceOnce(new File(dir, "hosts/internal/srv-pub-1.yml"), "- name: eth0\n  ip:   10.117.1.21", "- name: eth0\n  ip:   10.117.1.21\n  netmask: 16");
        TestFixtures.replaceOnce(new File(dir, "hosts/internal/pfw-1.yml"), "- name: eno1.201\n  ip:   10.117.1.2", "- name: eno1.201\n  ip:   10.117.1.2\n  netmask: 16");
        TestFixtures.replaceOnce(new File(dir, "hosts/internal/pfw-2.yml"), "- name: eno1.201\n  ip:   10.117.1.3", "- name: eno1.201\n  ip:   10.117.1.3\n  netmask: 16");

        assertFailsIn(dir, "overlap but differ");
    }

    @Test
    public void routersWithoutSyncFail() throws Exception {
        File dir = copy();
        TestFixtures.replaceOnce(new File(dir, "hosts/internal/pfw-1.yml"), "  role:    sync\n", "");
        TestFixtures.replaceOnce(new File(dir, "hosts/internal/pfw-2.yml"), "  role:    sync\n", "");

        assertFailsIn(dir, "Router pfw-1 of host srv-out-1 has no interface with role 'sync'");
    }

    private void assertFails(String aFile, String aOld, String aNew, String aMessage) throws Exception {
        File dir = copy();
        TestFixtures.replaceOnce(new File(dir, aFile), aOld, aNew);
        assertFailsIn(dir, aMessage);
    }

    private void assertFailsIn(File aDir, String aMessage) throws Exception {
        try {
            new ConfigDaoYaml(aDir);
            throw new AssertionError("expected the description to be rejected with: " + aMessage);
        } catch (IllegalStateException e) {
            assertThat(e.getMessage(), containsString(aMessage));
        }
    }

    private File copy() throws Exception {
        File dir = tmp.newFolder("bgp");
        TestFixtures.copyBgpNetwork(dir);
        return dir;
    }
}
