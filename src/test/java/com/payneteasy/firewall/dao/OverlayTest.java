package com.payneteasy.firewall.dao;

import com.payneteasy.firewall.dao.model.THost;
import com.payneteasy.firewall.dao.model.TInterface;
import com.payneteasy.firewall.testing.TestFixtures;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.file.Files;
import java.util.*;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

/**
 * overlays/<name>/ replaces files of the description - the office stand of bgp-network changes only
 * the routers' WAN. Compared as loaded models here; the generated rules of both environments are
 * compared once routed hosts can be generated (step 3 of the plan).
 */
public class OverlayTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @After
    public void clearProperty() {
        System.clearProperty(ConfigDaoYaml.OVERLAY_PROPERTY);
    }

    @Test
    public void theOfficeOverlayReplacesTheRoutersWan() throws Exception {
        ConfigDaoYaml office = new ConfigDaoYaml(TestFixtures.bgpNetworkDir(), "office");

        TInterface wan = office.getHostByName("pfw-1").interfaces.get(0);
        assertThat(wan.name, is("eno2"));
        assertThat(wan.ip, is("10.200.5.157"));
        assertThat(wan.vips.get(0).ip, is("10.200.0.173"));
        assertThat(office.getHostByName("pfw-1").gw, is("10.200.0.1"));
    }

    /** gw by VIP name: the external hosts follow the overlay without being copied into it. */
    @Test
    public void gwNamesResolveToTheVipOfTheEnvironment() throws Exception {
        ConfigDaoYaml dc = new ConfigDaoYaml(TestFixtures.bgpNetworkDir(), null);
        ConfigDaoYaml office = new ConfigDaoYaml(TestFixtures.bgpNetworkDir(), "office");

        assertThat(dc.getHostByName("partner-api").gw, is("203.0.113.4"));
        assertThat(office.getHostByName("partner-api").gw, is("10.200.0.173"));
        assertThat(office.getHostByName("internet").gw, is("10.200.0.173"));
    }

    /** Everything but the two routers and the hosts whose gw is the VIP loads identically. */
    @Test
    public void nothingElseDiffers() throws Exception {
        ConfigDaoYaml dc = new ConfigDaoYaml(TestFixtures.bgpNetworkDir(), null);
        ConfigDaoYaml office = new ConfigDaoYaml(TestFixtures.bgpNetworkDir(), "office");

        Set<String> differing = new TreeSet<>();
        for (THost host : dc.listHosts()) {
            if (!dc.theYaml.dump(host).equals(office.theYaml.dump(office.getHostByName(host.name)))) {
                differing.add(host.name);
            }
        }
        assertThat(differing, contains("internet", "partner-api", "pfw-1", "pfw-2"));
    }

    @Test
    public void theSystemPropertySelectsTheOverlay() throws Exception {
        System.setProperty(ConfigDaoYaml.OVERLAY_PROPERTY, "office");

        assertThat(new ConfigDaoYaml(TestFixtures.bgpNetworkDir()).getHostByName("pfw-2").interfaces.get(0).ip, is("10.200.5.227"));
    }

    @Test
    public void anUnknownOverlayFails() throws Exception {
        try {
            new ConfigDaoYaml(TestFixtures.bgpNetworkDir(), "lab");
            throw new AssertionError("expected an IllegalStateException");
        } catch (IllegalStateException e) {
            assertThat(e.getMessage(), containsString("Overlay 'lab' not found"));
        }
    }

    @Test
    public void anOverlayFileWithoutABaseFileFails() throws Exception {
        File dir = copy();
        File extra = new File(dir, "overlays/office/hosts/internal/pfw-3.yml");
        Files.copy(new File(dir, "overlays/office/hosts/internal/pfw-1.yml").toPath(), extra.toPath());

        assertFails(dir, "replaces nothing: there is no hosts/internal/pfw-3.yml");
    }

    @Test
    public void anOverlayWithOtherInterfacesFails() throws Exception {
        File dir = copy();
        TestFixtures.replaceOnce(new File(dir, "overlays/office/hosts/internal/pfw-1.yml"),
                "- name: eno1.220\n  ip:   10.117.20.2\n  vlan: 220\n", "");

        assertFails(dir, "Overlay of host pfw-1 has other interfaces than");
        assertFails(dir, "missing in the overlay: [eno1.220]");
    }

    @Test
    public void anUnresolvableGwNameFails() throws Exception {
        File dir = copy();
        TestFixtures.replaceOnce(new File(dir, "hosts/external/partner-api.yml"), "gw: vip.bgp.example", "gw: vip.nowhere.example");

        try {
            new ConfigDaoYaml(dir, null);
            throw new AssertionError("expected an IllegalStateException");
        } catch (IllegalStateException e) {
            assertThat(e.getMessage(), containsString("Could not resolve gw 'vip.nowhere.example' of host partner-api"));
        }
    }

    private void assertFails(File aDir, String aMessage) throws Exception {
        try {
            new ConfigDaoYaml(aDir, "office");
            throw new AssertionError("expected an IllegalStateException with " + aMessage);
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
