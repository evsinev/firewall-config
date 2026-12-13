package com.payneteasy.firewall;

import com.payneteasy.firewall.dao.ConfigDaoYaml;
import com.payneteasy.firewall.testing.TestFixtures;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.*;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

/**
 * iptables of the routed (BGP) fixture bgp-network, data centre and office overlay, against the golden
 * files in src/test/resources/golden/bgp-network/{dc,office}. Regenerate them like the demo goldens and
 * read the diff (CLAUDE.md, "Verify a change").
 *
 * Besides the byte comparison, the properties the golden files must have are asserted directly, so a
 * regenerated golden that lost one of them fails here and not only in review.
 */
public class BgpIptablesGoldenTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @After
    public void clearOverlay() {
        System.clearProperty(ConfigDaoYaml.OVERLAY_PROPERTY);
    }

    @Test
    public void theDataCentreMatchesGolden() throws Exception {
        assertGroupMatchesGolden(null, "dc");
    }

    @Test
    public void theOfficeMatchesGolden() throws Exception {
        assertGroupMatchesGolden("office", "office");
    }

    /** The overlay changes the routers' WAN and the VIP - nothing else may move. */
    @Test
    public void theOfficeDiffersOnlyInWanAddresses() throws Exception {
        Map<String, String> dc = generate(null);
        Map<String, String> office = generate("office");

        assertThat(office.keySet(), is(dc.keySet()));
        for (String host : dc.keySet()) {
            Set<String> onlyDc = new TreeSet<>(Arrays.asList(dc.get(host).split("\n")));
            Set<String> onlyOffice = new TreeSet<>(Arrays.asList(office.get(host).split("\n")));
            Set<String> common = new TreeSet<>(onlyDc);
            common.retainAll(onlyOffice);
            onlyDc.removeAll(common);
            onlyOffice.removeAll(common);
            for (String line : onlyDc) {
                assertThat(host + ": " + line, line, containsString("203.0.113."));
            }
            for (String line : onlyOffice) {
                assertThat(host + ": " + line, line, containsString("10.200."));
            }
        }
        assertThat(office.get("srv-pro-1"), is(dc.get("srv-pro-1")));
    }

    /** Between zones: by addresses, without interfaces - the packet may come over A, B or the sync link. */
    @Test
    public void forwardBetweenZonesHasNoInterfaces() throws Exception {
        String pfw1 = generate(null).get("pfw-1");

        assertThat(pfw1, containsString(
                "-A FORWARD -s 10.116.3.21 -d 10.116.20.21 -p tcp -m tcp --dport 8020 -m state --state NEW,RELATED,ESTABLISHED -j ACCEPT\n"
                + "-A FORWARD -s 10.116.20.21 -d 10.116.3.21 -p tcp -m tcp --sport 8020 -m state --state RELATED,ESTABLISHED -j ACCEPT\n"));
        for (String line : pfw1.split("\n")) {
            if (line.matches("-A FORWARD -s 10\\.116\\.\\S+ -d 10\\.116\\..*")) {
                assertThat(line, not(containsString(" -i ")));
                assertThat(line, not(containsString(" -o ")));
            }
        }
    }

    /**
     * The external side keeps its interface: "srv -> 0.0.0.0/0:443" must not admit every internal :443,
     * and only what came in from outside - over the vmac, where the VIP lives - is translated by DNAT.
     */
    @Test
    public void flowsWithTheOutsideArePinnedToTheWan() throws Exception {
        String pfw1 = generate(null).get("pfw-1");

        assertThat(pfw1, containsString(
                "-A FORWARD -s 10.116.2.21 -d 0.0.0.0/0 -o eno2 -p tcp -m tcp --dport 443 -m state --state NEW,RELATED,ESTABLISHED -j ACCEPT\n"
                + "-A FORWARD -s 0.0.0.0/0 -d 10.116.2.21 -i vrrp.17 -p tcp -m tcp --sport 443 -m state --state RELATED,ESTABLISHED -j ACCEPT\n"));
        assertThat(pfw1, containsString(
                "-A FORWARD -s 0.0.0.0/0 -d 10.116.1.21 -i vrrp.17 -p tcp -m tcp --dport 443 -m conntrack --ctorigdst 203.0.113.4 --ctorigdstport 443 -m state --state NEW,RELATED,ESTABLISHED -j ACCEPT\n"
                + "-A FORWARD -s 10.116.1.21 -d 0.0.0.0/0 -o eno2 -p tcp -m tcp --sport 443 -m state --state RELATED,ESTABLISHED -j ACCEPT\n"));
        assertThat(pfw1, containsString("-A PREROUTING -i vrrp.17 -d 203.0.113.4 -p tcp -m tcp --dport 443 -j DNAT --to-destination 10.116.1.21:443"));
        for (String line : pfw1.split("\n")) {
            if (line.startsWith("-A FORWARD") && line.contains("0.0.0.0/0")) {
                assertThat(line, anyOf(containsString(" -o eno2 "), containsString(" -i vrrp.17 ")));
            }
        }
    }

    /**
     * A published service passes FORWARD only after DNAT from the published address: a packet sent to the
     * internal address directly - over the same vmac, from the office LAN for one - is not let through.
     */
    @Test
    public void aPublishedServiceIsReachedOnlyThroughDnat() throws Exception {
        String pfw1 = generate(null).get("pfw-1");
        for (String line : pfw1.split("\n")) {
            if (line.startsWith("-A FORWARD -s 0.0.0.0/0 -d 10.116.") && line.contains("NEW")) {
                assertThat(line, containsString(" -m conntrack --ctorigdst 203.0.113.4 --ctorigdstport 443 "));
            }
        }
        assertThat(generate("office").get("pfw-1"), containsString("--ctorigdst 10.200.0.173 --ctorigdstport 443"));
    }

    /** DHCP REBINDING (RFC 2131 4.3.2): a client that has an address asks by broadcast. */
    @Test
    public void dhcpRebindingIsAccepted() throws Exception {
        assertThat(generate(null).get("pfw-1"), containsString(
                "-A INPUT -i eno1.220 -s 10.117.20.0/24 -d 255.255.255.255/32 -p udp --sport 68 --dport 67 -j ACCEPT"));
    }

    /** A service of the router itself, used by a routed host: by address - the packet comes over A or B. */
    @Test
    public void aRouterAcceptsRoutedHostsByDestinationAddress() throws Exception {
        String pfw1 = generate(null).get("pfw-1");

        assertThat(pfw1, containsString(
                "-A INPUT  -p tcp -m tcp -s 10.116.2.21 -d 203.0.113.2 --dport 9100 -m state --state NEW,RELATED,ESTABLISHED -j ACCEPT\n"
                + "-A OUTPUT -p tcp -m tcp -s 203.0.113.2 -d 10.116.2.21 --sport 9100 -m state --state RELATED,ESTABLISHED -j ACCEPT\n"));
    }

    /** Neighbours in one zone talk directly; the routers have no rule for them. */
    @Test
    public void noForwardInsideAZone() throws Exception {
        String pfw1 = generate(null).get("pfw-1");

        assertThat(pfw1, not(containsString("-s 10.116.20.22 -d 10.116.20.21")));
        assertThat(pfw1, not(containsString("-s 10.116.20.21 -d 10.116.20.22")));
    }

    /**
     * A router's own traffic to a routed host is direct - unless it lost the VLAN and goes through its pair:
     * then the pair forwards it from the sync address, over the sync link only, and to service addresses
     * only (iBGP carries nothing else).
     */
    @Test
    public void aRouterReachesItsHostsThroughThePairOverSync() throws Exception {
        Map<String, String> generated = generate(null);
        String pfw2 = generated.get("pfw-2");

        assertThat(pfw2, containsString(
                "-A FORWARD -s 10.117.0.1 -d 10.116.2.21 -i enp1s0f1 -p tcp -m tcp --dport 22 -m state --state NEW,RELATED,ESTABLISHED -j ACCEPT\n"
                + "-A FORWARD -s 10.116.2.21 -d 10.117.0.1 -o enp1s0f1 -p tcp -m tcp --sport 22 -m state --state RELATED,ESTABLISHED -j ACCEPT\n"));
        assertThat(pfw2, not(containsString("-d 10.117.20.21 -i enp1s0f1")));
        for (String router : new String[]{"pfw-1", "pfw-2"}) {
            for (String line : generated.get(router).split("\n")) {
                if (line.startsWith("-A FORWARD -s 10.117.0.")) {
                    assertThat(line, containsString(" -i enp1s0f1 "));
                }
                assertThat(line, not(startsWith("-A FORWARD -s 203.0.113.2 ")));
            }
        }
    }

    /** dummy0 is never an input interface: the address is checked with -d instead. */
    @Test
    public void aRoutedHostAcceptsByDestinationAddress() throws Exception {
        String server = generate(null).get("srv-pro-1");

        assertThat(server, not(containsString("dummy0")));
        assertThat(server, containsString(
                "-A INPUT  -p tcp -m tcp -s 10.116.3.21 -d 10.116.20.21 --dport 8020 -m state --state NEW,RELATED,ESTABLISHED -j ACCEPT\n"
                + "-A OUTPUT -p tcp -m tcp -s 10.116.20.21 -d 10.116.3.21 --sport 8020 -m state --state RELATED,ESTABLISHED -j ACCEPT\n"));
    }

    /**
     * A router reaches a service address from its address in network A or B of the destination, or - with
     * the /32 learnt from the other router - from its sync address. A connected link address is reached
     * from the router's address in that network only.
     */
    @Test
    public void aRouterIsAcceptedFromEveryAddressItMaySendFrom() throws Exception {
        String server = generate(null).get("srv-pro-1");

        for (String source : new String[]{"10.117.0.1", "10.117.20.2", "10.118.20.2"}) {
            assertThat(server, containsString("-A INPUT  -p tcp -m tcp -s " + source + " -d 10.116.20.21 --dport 22 "));
        }
        assertThat(server, containsString("-A INPUT  -p tcp -m tcp -s 10.117.20.2 -d 10.117.20.21 --dport 22 "));
        assertThat(server, not(containsString("-s 10.118.20.2 -d 10.117.20.21")));
        assertThat(server, not(containsString("-s 10.117.0.1 -d 10.117.20.21")));
    }

    /** NAT is derived as for MSK: SNAT to the VIP out of the WAN interface, DNAT on the VIP. */
    @Test
    public void natUsesTheVipAndTheWanInterface() throws Exception {
        String pfw1 = generate(null).get("pfw-1");

        assertThat(pfw1, containsString("-A POSTROUTING -s 10.116.20.21  -d 198.51.100.20 -p tcp  --dport 8500 -o eno2 -j SNAT --to-source 203.0.113.4"));
        assertThat(pfw1, containsString("-A PREROUTING -i vrrp.17 -d 203.0.113.4 -p tcp -m tcp --dport 443 -j DNAT --to-destination 10.116.1.21:443"));
    }

    /** A zone VLAN admits its network and the service addresses of the hosts linked into it - nothing else. */
    @Test
    public void aZoneVlanAdmitsOnlyItsHosts() throws Exception {
        String pfw1 = generate(null).get("pfw-1");

        assertThat(chain(pfw1, "src-eno1.220"), contains(
                "-A src-eno1.220 -s 10.117.20.0/24 -j RETURN",
                "-A src-eno1.220 -s 10.116.20.21/32 -j RETURN",
                "-A src-eno1.220 -s 10.116.20.22/32 -j RETURN",
                "-A src-eno1.220 -s 0.0.0.0/32 -d 255.255.255.255/32 -p udp --sport 68 --dport 67 -j RETURN",
                "-A src-eno1.220 -j DROP"));
        // network B: no installation, so no DHCP exception
        assertThat(chain(pfw1, "src-enp1s0f3.220"), contains(
                "-A src-enp1s0f3.220 -s 10.118.20.0/24 -j RETURN",
                "-A src-enp1s0f3.220 -s 10.116.20.21/32 -j RETURN",
                "-A src-enp1s0f3.220 -s 10.116.20.22/32 -j RETURN",
                "-A src-enp1s0f3.220 -j DROP"));
        // the other router installs nothing: no DHCP exception at all
        assertThat(generate(null).get("pfw-2"), not(containsString("--sport 68 --dport 67")));
    }

    /** WAN and its vmac drop the internal networks; the sync link is not filtered. */
    @Test
    public void theOutsideDropsInternalSources() throws Exception {
        String pfw1 = generate(null).get("pfw-1");

        assertThat(pfw1, containsString("-A PREROUTING -i eno2 -j src-outside\n-A PREROUTING -i vrrp.17 -j src-outside\n"));
        assertThat(chain(pfw1, "src-outside"), contains(
                "-A src-outside -s 10.116.0.0/16 -j DROP",
                "-A src-outside -s 10.117.0.0/16 -j DROP",
                "-A src-outside -s 10.118.0.0/16 -j DROP"));
        assertThat(pfw1, not(containsString("-A PREROUTING -i enp1s0f1 -j")));
    }

    /** Installation on network A of the installation server: DHCP, TFTP via the helper, HTTP. */
    @Test
    public void theInstallationServerServesNetworkA() throws Exception {
        Map<String, String> generated = generate(null);
        String pfw1 = generated.get("pfw-1");

        assertThat(pfw1, containsString("-A PREROUTING -i eno1.220 -s 10.117.20.0/24 -d 10.117.20.2/32 -p udp --dport 69 -j CT --helper tftp"));
        assertThat(pfw1, containsString("-A INPUT -i eno1.220 -s 0.0.0.0/32 -d 255.255.255.255/32 -p udp --sport 68 --dport 67 -j ACCEPT"));
        assertThat(pfw1, containsString("-A INPUT -i eno1.220 -s 10.117.20.0/24 -d 10.117.20.2/32 -p tcp --dport 80 -m state --state NEW,RELATED,ESTABLISHED -j ACCEPT"));
        assertThat(pfw1, not(containsString("-i enp1s0f3.220 -s 10.118.20.0/24 -d 10.118.20.2/32 -p tcp --dport 80")));
        // the other router fetches packages over the sync link
        assertThat(generated.get("pfw-2"), containsString("-A OUTPUT -o enp1s0f1 -s 10.117.0.2/32 -d 10.117.0.1/32 -p tcp --dport 80 -m state --state NEW,RELATED,ESTABLISHED -j ACCEPT"));
        assertThat(generated.get("srv-pro-1"), not(containsString("--helper")));
    }

    /** A router of routed hosts drops INVALID quietly in FORWARD - before any reset. */
    @Test
    public void aRouterDropsInvalidWithoutReset() throws Exception {
        String pfw1 = generate(null).get("pfw-1");
        int invalid = pfw1.indexOf("-A FORWARD -m state --state INVALID -j DROP");

        assertThat(invalid, greaterThan(0));
        int midStream = pfw1.indexOf("-A FORWARD -p tcp ! --syn -m state --state NEW -j DROP");
        assertThat(midStream, greaterThan(invalid));
        assertThat(midStream, lessThan(pfw1.indexOf("-A FORWARD  -p tcp -j REJECT --reject-with tcp-reset")));
        assertThat(invalid, lessThan(pfw1.indexOf("-A FORWARD  -p tcp -j REJECT --reject-with tcp-reset")));
        assertThat(generate(null).get("srv-pro-1"), not(containsString("--state INVALID")));
    }

    /** Servers get no anti-spoofing chains - only the routers do; their *raw holds the notrack rules only. */
    @Test
    public void serversHaveNoSourceChains() throws Exception {
        String server = generate(null).get("srv-pro-1");

        assertThat(server, containsString("*raw\n"));
        assertThat(server, not(containsString("src-")));
    }

    private static List<String> chain(String aText, String aChain) {
        List<String> lines = new ArrayList<>();
        for (String line : aText.split("\n")) {
            if (line.startsWith("-A " + aChain + " ")) {
                lines.add(line);
            }
        }
        return lines;
    }

    private void assertGroupMatchesGolden(String aOverlay, String aGoldenDir) throws Exception {
        Map<String, String> generated = generate(aOverlay);
        assertThat(generated.keySet(), contains("pfw-1", "pfw-2", "srv-out-1", "srv-pro-1", "srv-pro-2", "srv-pub-1", "srv-ui-1"));
        for (Map.Entry<String, String> entry : generated.entrySet()) {
            assertThat(entry.getKey(), entry.getValue(), is(TestFixtures.golden("bgp-network/" + aGoldenDir + "/" + entry.getKey())));
        }
    }

    private Map<String, String> generate(String aOverlay) throws Exception {
        if (aOverlay == null) {
            System.clearProperty(ConfigDaoYaml.OVERLAY_PROPERTY);
        } else {
            System.setProperty(ConfigDaoYaml.OVERLAY_PROPERTY, aOverlay);
        }
        File out = tmp.newFolder();
        Main.main(new String[]{TestFixtures.bgpNetworkDir().getPath(), "group-internal", out.getPath()});
        Map<String, String> result = new TreeMap<>();
        for (File file : out.listFiles()) {
            result.put(file.getName(), TestFixtures.readFile(file));
        }
        return result;
    }
}
