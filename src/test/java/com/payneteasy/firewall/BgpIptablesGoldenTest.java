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
            if (line.startsWith("-A FORWARD -s 10.116.")) {
                assertThat(line, not(containsString(" -i ")));
                assertThat(line, not(containsString(" -o ")));
            }
        }
    }

    /** Neighbours in one zone talk directly; the routers have no rule for them. */
    @Test
    public void noForwardInsideAZone() throws Exception {
        String pfw1 = generate(null).get("pfw-1");

        assertThat(pfw1, not(containsString("-s 10.116.20.22 -d 10.116.20.21")));
        assertThat(pfw1, not(containsString("-s 10.116.20.21 -d 10.116.20.22")));
    }

    /** A router's own traffic to a routed host is direct, never FORWARD on the other router. */
    @Test
    public void noForwardFromARouterToItsHosts() throws Exception {
        for (String router : new String[]{"pfw-1", "pfw-2"}) {
            String rules = generate(null).get(router);
            assertThat(rules, not(containsString("-A FORWARD -s 10.117.0.")));
            assertThat(rules, not(containsString("-A FORWARD -s 203.0.113.2 ")));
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
        assertThat(pfw1, containsString("-A PREROUTING -d 203.0.113.4 -p tcp -m tcp --dport 443 -j DNAT --to-destination 10.116.1.21:443"));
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
