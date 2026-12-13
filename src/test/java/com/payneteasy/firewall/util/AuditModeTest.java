package com.payneteasy.firewall.util;

import com.payneteasy.firewall.Main;
import com.payneteasy.firewall.dao.ConfigDaoYaml;
import com.payneteasy.firewall.testing.TestFixtures;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

/**
 * Audit mode drops nothing: no DROP or REJECT target and no DROP policy anywhere - *raw anti-spoofing,
 * INVALID, the early attack checks, blocked addresses, customRules - and every dropping line of the
 * normal output has its LOG twin on the same line of the audit output.
 */
public class AuditModeTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @After
    public void clearProperties() {
        System.clearProperty(AuditMode.PROPERTY);
        System.clearProperty(ConfigDaoYaml.OVERLAY_PROPERTY);
    }

    @Test
    public void aBgpRouterIsAudited() throws Exception {
        assertAudited(generate(TestFixtures.bgpNetworkDir(), "pfw-1", false), generate(TestFixtures.bgpNetworkDir(), "pfw-1", true));
    }

    /** fw-1 of the demo has blocked addresses and customRules - they are audited too. */
    @Test
    public void aDemoFirewallIsAudited() throws Exception {
        String normal = generate(TestFixtures.demoNetworkDir(), "fw-1", false);
        String audit = generate(TestFixtures.demoNetworkDir(), "fw-1", true);

        assertAudited(normal, audit);
        assertThat(audit, containsString("-A INPUT -s 203.0.113.66 -j LOG --log-prefix \"would-drop INPUT: \""));
    }

    @Test
    public void withoutThePropertyNothingChanges() throws Exception {
        assertThat(generate(TestFixtures.demoNetworkDir(), "fw-1", false), is(TestFixtures.golden("iptables/fw-1")));
    }

    /** The check itself: a DROP left in an anti-spoofing chain fails it. */
    @Test
    public void aDropLeftInAChainIsNoticed() throws Exception {
        String normal = generate(TestFixtures.bgpNetworkDir(), "pfw-1", false);
        String audit = generate(TestFixtures.bgpNetworkDir(), "pfw-1", true);
        String broken = audit.replace("-A src-eno1.220 -j LOG --log-prefix \"would-drop src-eno1.220: \"", "-A src-eno1.220 -j DROP");
        assertThat(broken, not(is(audit)));

        try {
            assertAudited(normal, broken);
            throw new IllegalStateException("the check did not notice the DROP");
        } catch (AssertionError expected) {
            // noticed
        }
    }

    /** customRules are free text: --jump and --append are the same rule as -j and -A. */
    @Test
    public void longSpellingsAreAuditedToo() {
        assertThat(AuditMode.applyToLine("-A INPUT -s 203.0.113.66 --jump DROP"),
                is("-A INPUT -s 203.0.113.66 -j LOG --log-prefix \"would-drop INPUT: \""));
        assertThat(AuditMode.applyToLine("--append FORWARD -s 203.0.113.66 --jump REJECT --reject-with icmp-host-prohibited"),
                is("--append FORWARD -s 203.0.113.66 -j LOG --log-prefix \"would-drop FORWARD: \""));
        assertThat(AuditMode.DROPPING.matcher("-A INPUT -s 1.2.3.4 --jump DROP").find(), is(true));
        assertThat(AuditMode.DROPPING.matcher("-A INPUT -s 1.2.3.4 -j LOG --log-prefix \"would-drop INPUT: \"").find(), is(false));
    }

    /** A customRule with --jump DROP in a description is audited end to end. */
    @Test
    public void aCustomRuleWithJumpIsAudited() throws Exception {
        File dir = tmp.newFolder("demo");
        TestFixtures.copyDemoNetworkInputs(dir);
        TestFixtures.replaceOnce(new File(dir, "hosts/internal/fw-1.yml"),
                "  rule:          -A INPUT -p udp -m udp --dport 33434:33534 -m limit --limit 5/min -j ACCEPT",
                "  rule:          -A INPUT -p udp -m udp --dport 33434:33534 --jump DROP");

        String audit = generate(dir, "fw-1", true);

        assertThat(audit, containsString("-A INPUT -p udp -m udp --dport 33434:33534 -j LOG --log-prefix \"would-drop INPUT: \""));
        for (String line : audit.split("\n")) {
            assertThat(line, AuditMode.DROPPING.matcher(line).find(), is(false));
        }
    }

    @Test
    public void anyWhitespaceBeforeTheTargetIsAudited() {
        assertThat(AuditMode.applyToLine("-A INPUT -s 203.0.113.66 --jump  DROP"),
                is("-A INPUT -s 203.0.113.66 -j LOG --log-prefix \"would-drop INPUT: \""));
        assertThat(AuditMode.applyToLine("-A  INPUT -s 203.0.113.66 -j\tREJECT"),
                is("-A  INPUT -s 203.0.113.66 -j LOG --log-prefix \"would-drop INPUT: \""));
    }

    /** getopt spellings: --jump=DROP, -jDROP, --append=CHAIN. */
    @Test
    public void getoptSpellingsAreAudited() {
        assertThat(AuditMode.applyToLine("-A INPUT -s 203.0.113.66 --jump=DROP"),
                is("-A INPUT -s 203.0.113.66 -j LOG --log-prefix \"would-drop INPUT: \""));
        assertThat(AuditMode.applyToLine("-A INPUT -s 203.0.113.66 -jDROP"),
                is("-A INPUT -s 203.0.113.66 -j LOG --log-prefix \"would-drop INPUT: \""));
        assertThat(AuditMode.applyToLine("--append=INPUT -s 203.0.113.66 -j REJECT"),
                is("--append=INPUT -s 203.0.113.66 -j LOG --log-prefix \"would-drop INPUT: \""));
    }

    /** The safety net is the word itself: whatever the spelling, a rule line still naming DROP stops the audit. */
    @Test
    public void theSafetyNetCatchesEveryDropWord() {
        for (String line : new String[]{"-A INPUT --jump=DROP", "-I INPUT -jDROP", "-A INPUT -g DROP", ":FORWARD DROP [0:0]"}) {
            assertThat(line, AuditMode.DROPPING.matcher(line).find(), is(true));
        }
        for (String line : new String[]{"# for REJECT we send tcp packet", "-A INPUT -j LOG --log-prefix \"Drop Sync\"", "-A INPUT -j LOG --log-prefix \"would-drop INPUT: \""}) {
            assertThat(line, AuditMode.DROPPING.matcher(line).find(), is(false));
        }
    }

    /** A dropping line the rewrite does not understand stops the audit instead of slipping through. */
    @Test
    public void anUnknownDroppingSpellingIsRefused() {
        try {
            AuditMode.apply("*filter\n-I INPUT 1 -s 203.0.113.66 -j DROP\nCOMMIT\n");
            throw new AssertionError("expected an IllegalStateException");
        } catch (IllegalStateException e) {
            assertThat(e.getMessage(), containsString("Audit mode cannot rewrite a dropping rule, line 2: -I INPUT 1"));
        }
    }

    @Test
    public void theLogPrefixFitsIptables() {
        String line = AuditMode.applyToLine("-A src-enp1s0f3.2201-long-name -j DROP");

        String prefix = line.substring(line.indexOf('"') + 1, line.lastIndexOf('"'));
        assertThat(prefix.length(), lessThanOrEqualTo(29));
        assertThat(prefix, endsWith(": "));
    }

    @Test
    public void rejectWithOptionsBecomesALog() {
        assertThat(AuditMode.applyToLine("-A FORWARD  -p tcp -j REJECT --reject-with tcp-reset"),
                is("-A FORWARD  -p tcp -j LOG --log-prefix \"would-drop FORWARD: \""));
        assertThat(AuditMode.applyToLine(":INPUT   DROP [0:0]"), is(":INPUT   ACCEPT [0:0]"));
        assertThat(AuditMode.applyToLine("-A INPUT  -i lo -j ACCEPT"), is("-A INPUT  -i lo -j ACCEPT"));
    }

    private static void assertAudited(String aNormal, String aAudit) {
        String[] normal = aNormal.split("\n", -1);
        String[] audit = aAudit.split("\n", -1);
        assertThat("line count", audit.length, is(normal.length));
        int rewritten = 0;
        for (int i = 0; i < normal.length; i++) {
            String line = audit[i];
            assertThat(line, AuditMode.DROPPING.matcher(line).find(), is(false));
            if (!line.equals(normal[i])) {
                rewritten++;
                assertThat(normal[i], AuditMode.DROPPING.matcher(normal[i]).find(), is(true));
                assertThat(line, anyOf(containsString("-j LOG --log-prefix \"would-drop "), matchesPattern("^:\\S+\\s+ACCEPT.*")));
            }
        }
        assertThat(rewritten, greaterThan(3));
    }

    private String generate(File aConfig, String aHost, boolean aAudit) throws Exception {
        if (aAudit) {
            System.setProperty(AuditMode.PROPERTY, "true");
        } else {
            System.clearProperty(AuditMode.PROPERTY);
        }
        File out = tmp.newFolder();
        Main.main(new String[]{aConfig.getPath(), aHost, out.getPath()});
        return TestFixtures.readFile(new File(out, aHost));
    }
}
