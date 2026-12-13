package com.payneteasy.firewall;

import com.payneteasy.firewall.dao.ConfigDaoYaml;
import com.payneteasy.firewall.testing.TestFixtures;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.*;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

/**
 * The routing rules of bgp-network against an expected set built here, independently of the generator,
 * from the fixture's addresses: every session, both directions, raw and filter - and nothing more.
 *
 * "Nothing more" is the point: a rule that lost its --dport or the peer's /32 still looks like a BGP rule
 * and would pass a per-line check. The mutation tests prove the comparison notices exactly that.
 *
 * Ports and TTL are measured on the stand (PLAN.md, step 0): BGP and BFD come from ephemeral ports
 * 32768-60999 with TTL 255, conntrackd from ephemeral ports with TTL 64.
 */
public class RoutingSessionsTest {

    private static final String EPH = "32768:60999";

    /** name -> zone, y: the servers of bgp-network. */
    private static final Map<String, int[]> SERVERS = new TreeMap<>();
    static {
        SERVERS.put("srv-pub-1", new int[]{1, 21});
        SERVERS.put("srv-out-1", new int[]{2, 21});
        SERVERS.put("srv-ui-1",  new int[]{3, 21});
        SERVERS.put("srv-pro-1", new int[]{20, 21});
        SERVERS.put("srv-pro-2", new int[]{20, 22});
    }

    /** link interface of a server and of a router per network A/B, network prefix */
    private static final String[][] NETS = {{"eth0", "eno1", "10.117"}, {"eth1", "enp1s0f3", "10.118"}};

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void aServerHasExactlyItsSessions() throws Exception {
        Map<String, String> generated = generate();
        for (String server : SERVERS.keySet()) {
            assertThat(server, routingLines(generated.get(server)), is(expectedForServer(server)));
        }
    }

    @Test
    public void aRouterHasExactlyItsSessions() throws Exception {
        Map<String, String> generated = generate();
        assertThat(routingLines(generated.get("pfw-1")), is(expectedForRouter(2, "10.117.0.1", "10.117.0.2", "203.0.113.2", "203.0.113.3")));
        assertThat(routingLines(generated.get("pfw-2")), is(expectedForRouter(3, "10.117.0.2", "10.117.0.1", "203.0.113.3", "203.0.113.2")));
    }

    /** The router never opens BGP towards a server - it is passive; both routers open iBGP. */
    @Test
    public void theRouterIsPassiveTowardsServers() throws Exception {
        String pfw1 = generate().get("pfw-1");
        for (String line : pfw1.split("\n")) {
            if (line.startsWith("-A OUTPUT -o eno1.") || line.startsWith("-A OUTPUT -o enp1s0f3.")) {
                assertThat(line, not(containsString("--dport 179")));
            }
        }
        assertThat(pfw1, containsString("-A OUTPUT -o enp1s0f1 -s 10.117.0.1/32 -d 10.117.0.2/32 -p tcp --sport " + EPH + " --dport 179"));
    }

    // ------------------------------------------------------------------ mutations

    @Test
    public void droppingARuleIsNoticed() throws Exception {
        assertMutationNoticed(text -> text.replaceFirst("(?m)^-A INPUT -i eth0 -s 10\\.117\\.20\\.2/32 .*\\n", ""));
    }

    @Test
    public void droppingADestinationPortIsNoticed() throws Exception {
        assertMutationNoticed(text -> text.replaceFirst("--sport 179 --dport " + EPH + " -m ttl", "--sport 179 -m ttl"));
    }

    @Test
    public void wideningThePortRangeIsNoticed() throws Exception {
        assertMutationNoticed(text -> text.replaceFirst("--sport " + EPH + " --dport 3784", "--sport 1024:65535 --dport 3784"));
    }

    @Test
    public void droppingThePeerAddressIsNoticed() throws Exception {
        assertMutationNoticed(text -> text.replaceFirst("-A INPUT -i eth0 -s 10\\.117\\.20\\.2/32 ", "-A INPUT -i eth0 "));
    }

    @Test
    public void droppingTheTtlCheckIsNoticed() throws Exception {
        assertMutationNoticed(text -> text.replaceFirst(" -m ttl --ttl-eq 255", ""));
    }

    /** The same rule in the wrong table: CT --notrack moved from *raw to *filter. */
    @Test
    public void aRuleInTheWrongTableIsNoticed() throws Exception {
        assertMutationNoticed(text -> {
            String line = "-A OUTPUT -o eth0 -s 10.117.20.21/32 -d 10.117.20.2/32 -p tcp --sport " + EPH + " --dport 179 -j CT --notrack\n";
            return text.replace(line, "").replace("*filter\n", "*filter\n" + line);
        });
    }

    @Test
    public void aDuplicatedRuleIsNoticed() throws Exception {
        assertMutationNoticed(text -> {
            String line = "-A INPUT -i eth0 -s 10.117.20.2/32 -d 10.117.20.21/32 -p tcp --sport 179 --dport " + EPH
                    + " -m ttl --ttl-eq 255 -m conntrack --ctstate UNTRACKED -j ACCEPT\n";
            return text.replace(line, line + line);
        });
    }

    @Test
    public void anExtraLooseRuleIsNoticed() throws Exception {
        assertMutationNoticed(text -> text.replaceFirst("(?m)^COMMIT", "-A INPUT -p tcp --sport 179 -j ACCEPT\nCOMMIT"));
    }

    private void assertMutationNoticed(Mutation aMutation) throws Exception {
        String original = generate().get("srv-pro-1");
        String mutated = aMutation.apply(original);
        assertThat("the mutation changed nothing", mutated, not(is(original)));
        assertThat(routingLines(mutated), not(is(expectedForServer("srv-pro-1"))));
    }

    private interface Mutation {
        String apply(String aText);
    }

    // ------------------------------------------------------------------ expected

    /** CT targets live in *raw, ACCEPT rules in *filter - a CT rule in filter does not even load. */
    private static List<String> withTables(Set<String> aLines) {
        List<String> lines = new ArrayList<>();
        for (String line : aLines) {
            lines.add((line.contains("-j CT ") ? "raw" : "filter") + ": " + line);
        }
        Collections.sort(lines);
        return lines;
    }

    private static List<String> expectedForServer(String aName) {
        return withTables(expectedForServerLines(aName));
    }

    private static Set<String> expectedForServerLines(String aName) {
        Set<String> lines = new TreeSet<>();
        int zone = SERVERS.get(aName)[0];
        int y = SERVERS.get(aName)[1];
        for (String[] net : NETS) {
            String me = net[2] + "." + zone + "." + y;
            for (int router : new int[]{2, 3}) {
                bgp(lines, net[0], me, net[2] + "." + zone + "." + router, true);
                bfd(lines, net[0], me, net[2] + "." + zone + "." + router);
            }
            for (Map.Entry<String, int[]> other : SERVERS.entrySet()) {
                if (!other.getKey().equals(aName) && other.getValue()[0] == zone) {
                    bfd(lines, net[0], me, net[2] + "." + zone + "." + other.getValue()[1]);
                }
            }
        }
        return lines;
    }

    private static List<String> expectedForRouter(int aOctet, String aSync, String aPeerSync, String aWan, String aPeerWan) {
        return withTables(expectedForRouterLines(aOctet, aSync, aPeerSync, aWan, aPeerWan));
    }

    private static Set<String> expectedForRouterLines(int aOctet, String aSync, String aPeerSync, String aWan, String aPeerWan) {
        Set<String> lines = new TreeSet<>();
        for (int[] server : SERVERS.values()) {
            for (String[] net : NETS) {
                String iface = net[1] + "." + (200 + server[0]);
                String me = net[2] + "." + server[0] + "." + aOctet;
                bgp(lines, iface, me, net[2] + "." + server[0] + "." + server[1], false);
                bfd(lines, iface, me, net[2] + "." + server[0] + "." + server[1]);
            }
        }
        bgp(lines, "enp1s0f1", aSync, aPeerSync, true);
        bgp(lines, "enp1s0f1", aSync, aPeerSync, false);
        bfd(lines, "enp1s0f1", aSync, aPeerSync);
        lines.add("-A OUTPUT -o enp1s0f1 -s " + aSync + "/32 -d " + aPeerSync + "/32 -p udp --sport " + EPH + " --dport 3780 -j ACCEPT");
        lines.add("-A INPUT -i enp1s0f1 -s " + aPeerSync + "/32 -d " + aSync + "/32 -p udp --sport " + EPH + " --dport 3780 -j ACCEPT");
        lines.add("-A OUTPUT -o eno2 -s " + aWan + "/32 -d 224.0.0.18/32 -p vrrp -j ACCEPT");
        lines.add("-A INPUT -i eno2 -s " + aPeerWan + "/32 -d 224.0.0.18/32 -p vrrp -m ttl --ttl-eq 255 -j ACCEPT");
        return lines;
    }

    /** aActive - this side opens the TCP connection to the peer's 179. */
    private static void bgp(Set<String> aLines, String aIface, String aMe, String aPeer, boolean aActive) {
        String me = aMe + "/32";
        String peer = aPeer + "/32";
        if (aActive) {
            aLines.add("-A OUTPUT -o " + aIface + " -s " + me + " -d " + peer + " -p tcp --sport " + EPH + " --dport 179 -j CT --notrack");
            aLines.add("-A PREROUTING -i " + aIface + " -s " + peer + " -d " + me + " -p tcp --sport 179 --dport " + EPH + " -j CT --notrack");
            aLines.add("-A OUTPUT -o " + aIface + " -s " + me + " -d " + peer + " -p tcp --sport " + EPH + " --dport 179 -m conntrack --ctstate UNTRACKED -j ACCEPT");
            aLines.add("-A INPUT -i " + aIface + " -s " + peer + " -d " + me + " -p tcp --sport 179 --dport " + EPH + " -m ttl --ttl-eq 255 -m conntrack --ctstate UNTRACKED -j ACCEPT");
        } else {
            aLines.add("-A PREROUTING -i " + aIface + " -s " + peer + " -d " + me + " -p tcp --sport " + EPH + " --dport 179 -j CT --notrack");
            aLines.add("-A OUTPUT -o " + aIface + " -s " + me + " -d " + peer + " -p tcp --sport 179 --dport " + EPH + " -j CT --notrack");
            aLines.add("-A INPUT -i " + aIface + " -s " + peer + " -d " + me + " -p tcp --sport " + EPH + " --dport 179 -m ttl --ttl-eq 255 -m conntrack --ctstate UNTRACKED -j ACCEPT");
            aLines.add("-A OUTPUT -o " + aIface + " -s " + me + " -d " + peer + " -p tcp --sport 179 --dport " + EPH + " -m conntrack --ctstate UNTRACKED -j ACCEPT");
        }
    }

    private static void bfd(Set<String> aLines, String aIface, String aMe, String aPeer) {
        String me = aMe + "/32";
        String peer = aPeer + "/32";
        aLines.add("-A OUTPUT -o " + aIface + " -s " + me + " -d " + peer + " -p udp --sport " + EPH + " --dport 3784 -j CT --notrack");
        aLines.add("-A PREROUTING -i " + aIface + " -s " + peer + " -d " + me + " -p udp --sport " + EPH + " --dport 3784 -j CT --notrack");
        aLines.add("-A OUTPUT -o " + aIface + " -s " + me + " -d " + peer + " -p udp --sport " + EPH + " --dport 3784 -m conntrack --ctstate UNTRACKED -j ACCEPT");
        aLines.add("-A INPUT -i " + aIface + " -s " + peer + " -d " + me + " -p udp --sport " + EPH + " --dport 3784 -m ttl --ttl-eq 255 -m conntrack --ctstate UNTRACKED -j ACCEPT");
    }

    // ------------------------------------------------------------------ generated

    /** Every rule that mentions a routing port or VRRP - wherever it is and however it is written. */
    /** Sorted, duplicates kept: a rule printed twice is a difference too. */
    private static List<String> routingLines(String aText) {
        List<String> lines = new ArrayList<>();
        String table = "?";
        for (String line : aText.split("\n")) {
            if (line.startsWith("*")) {
                table = line.substring(1);
            } else if (line.equals("COMMIT")) {
                table = "?";
            } else if (line.startsWith("-A") && (line.matches(".*\\b(179|3784|3780)\\b.*") || line.contains("-p vrrp"))) {
                lines.add(table + ": " + line);
            }
        }
        Collections.sort(lines);
        return lines;
    }

    private Map<String, String> generate() throws Exception {
        System.clearProperty(ConfigDaoYaml.OVERLAY_PROPERTY);
        File out = tmp.newFolder();
        Main.main(new String[]{TestFixtures.bgpNetworkDir().getPath(), "group-internal", out.getPath()});
        Map<String, String> result = new TreeMap<>();
        for (File file : out.listFiles()) {
            result.put(file.getName(), TestFixtures.readFile(file));
        }
        return result;
    }
}
