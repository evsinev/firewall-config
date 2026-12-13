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
            assertThat(line, not(containsString("-j DROP")));
            assertThat(line, not(containsString("-j REJECT")));
            assertThat(line, not(matchesPattern("^:\\S+\\s+DROP.*")));
            if (!line.equals(normal[i])) {
                rewritten++;
                assertThat(normal[i], anyOf(containsString("-j DROP"), containsString("-j REJECT"), matchesPattern("^:\\S+\\s+DROP.*")));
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
