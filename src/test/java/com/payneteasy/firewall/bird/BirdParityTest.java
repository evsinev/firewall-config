package com.payneteasy.firewall.bird;

import com.payneteasy.firewall.MainBird;
import com.payneteasy.firewall.dao.ConfigDaoYaml;
import com.payneteasy.firewall.testing.TestFixtures;
import org.junit.After;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import picocli.CommandLine;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

/**
 * Parity of the generated BIRD configuration with bird.conf.j2 of ansible-spb-1, which it replaces.
 *
 * bgp-network/bird-reference holds that template rendered by ansible from an inventory of the same
 * network with a fake master key. The generated .conf.j2 is rendered here the way ansible renders it -
 * the macro definition vanishes, {{ ansible_managed }} and {{ key(label, n) }} are substituted (the
 * equivalence with a real ansible render was checked by hand, see PLAN.md step 6) - and must equal the
 * reference with exactly the intended changes of decisions 4 and 14, each listed below by name.
 */
public class BirdParityTest {

    /** The fake key of bird-reference/ansible/inventory.yml - not a secret. */
    private static final String MASTER_KEY = "reference-master-key-not-a-secret-0123456789";

    private static final String[] HOSTS = {"pfw-1", "pfw-2", "srv-out-1", "srv-pro-1", "srv-pro-2", "srv-pub-1", "srv-ui-1"};

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @After
    public void clearOverlay() {
        System.clearProperty(ConfigDaoYaml.OVERLAY_PROPERTY);
    }

    @Test
    public void everyHostMatchesTheReferenceWithTheIntendedChanges() throws Exception {
        File out = generate();
        assertThat(out.list(), arrayContainingInAnyOrder(
                "pfw-1.conf.j2", "pfw-2.conf.j2", "srv-out-1.conf.j2", "srv-pro-1.conf.j2",
                "srv-pro-2.conf.j2", "srv-pub-1.conf.j2", "srv-ui-1.conf.j2", "topology.json"));
        for (String host : HOSTS) {
            String reference = TestFixtures.readFile(TestFixtures.resource("/bgp-network/bird-reference/" + host + ".conf"));
            String expected = host.startsWith("pfw-") ? intendedForRouter(reference) : intendedForServer(reference);
            assertThat(host, render(TestFixtures.readFile(new File(out, host + ".conf.j2"))), is(expected));
        }
    }

    /** The parity test notices a lost detail of the old template. */
    @Test
    public void aLostTtlSecurityIsNoticed() throws Exception {
        File out = generate();
        String reference = TestFixtures.readFile(TestFixtures.resource("/bgp-network/bird-reference/srv-pro-1.conf"));
        String generated = render(TestFixtures.readFile(new File(out, "srv-pro-1.conf.j2")));

        assertThat(generated.replaceFirst("  ttl security on;\n", ""), not(is(intendedForServer(reference))));
    }

    /**
     * The render below drops the macro and computes the keys itself, so the macro must be exactly the one
     * of the old template: a typo in routing_master_key or another separator would pass the emulation
     * and break every session against a host still on the old configuration.
     */
    @Test
    public void theKeyMacroIsTheOldOne() throws Exception {
        String template = TestFixtures.readFile(new File(generate(), "srv-pro-1.conf.j2"));

        assertThat(template, containsString("\n{%- macro key(label, len) -%}{{ ((routing_master_key ~ '|' ~ label) | hash('sha256'))[:len] }}{%- endmacro %}\n\nlog syslog all;\n"));
    }

    /**
     * Where ansible is installed, the generated files are rendered by it for real and must equal the
     * emulation - the emulation is what the parity test relies on. Skipped without ansible-playbook.
     */
    @Test
    public void ansibleRendersLikeTheEmulation() throws Exception {
        Assume.assumeTrue("ansible-playbook not installed", onPath("ansible-playbook"));
        File out = generate();
        File rendered = tmp.newFolder("rendered");
        File playbook = new File(tmp.getRoot(), "render.yml");
        java.nio.file.Files.write(playbook.toPath(), ("- hosts: localhost\n  gather_facts: false\n  connection: local\n  tasks:\n"
                + "    - ansible.builtin.template:\n        src: \"" + out.getPath() + "/{{ item }}.conf.j2\"\n        dest: \"" + rendered.getPath() + "/{{ item }}.conf\"\n"
                + "      loop: [" + String.join(", ", HOSTS) + "]\n").getBytes(StandardCharsets.UTF_8));
        ProcessBuilder pb = new ProcessBuilder("ansible-playbook", "-i", "localhost,", playbook.getPath(),
                "-e", "{\"routing_master_key\": \"" + MASTER_KEY + "\"}")
                .directory(out).redirectErrorStream(true);
        Process process = pb.start();
        String log = new String(readAll(process.getInputStream()), StandardCharsets.UTF_8);
        assertThat(log, process.waitFor(), is(0));
        for (String host : HOSTS) {
            assertThat(host, TestFixtures.readFile(new File(rendered, host + ".conf")),
                    is(render(TestFixtures.readFile(new File(out, host + ".conf.j2")))));
        }
    }

    private static boolean onPath(String aCommand) {
        for (String dir : System.getenv("PATH").split(File.pathSeparator)) {
            if (new File(dir, aCommand).canExecute()) {
                return true;
            }
        }
        return false;
    }

    private static byte[] readAll(java.io.InputStream aIn) throws java.io.IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = aIn.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    /** No secret in the generated file: only labels of keys, computed by ansible. */
    @Test
    public void theTemplateHoldsLabelsNotKeys() throws Exception {
        String template = TestFixtures.readFile(new File(generate(), "pfw-1.conf.j2"));

        assertThat(template, containsString("password \"{{ key('bgp-srv|srv-pro-1', 40) }}\";"));
        assertThat(template, containsString("password \"{{ key('bgp-ibgp', 40) }}\";"));
        assertThat(template, not(containsString(MASTER_KEY)));
        assertThat(template, not(containsString(sha256Prefix("bgp-ibgp", 40))));
    }

    @Test
    public void topologyListsTheRoutedHostsForAnsibleToCheck() throws Exception {
        String topology = TestFixtures.readFile(new File(generate(), "topology.json"));

        assertThat(topology, containsString("\"name\": \"srv-pro-1\",\n    \"as\": 65002,\n    \"zone\": 20,\n    \"service\": \"10.116.20.21\",\n    \"routers\": [\n      \"pfw-1\",\n      \"pfw-2\"\n    ],"));
        assertThat(topology, containsString("\"interface\": \"eth1\",\n        \"address\": \"10.118.20.21\",\n        \"prefix\": 24"));
        assertThat(topology, containsString("\"name\": \"pfw-1\",\n    \"as\": 65001,\n    \"router\": true,\n    \"wan\": {\n      \"interface\": \"eno2\",\n      \"address\": \"203.0.113.2\",\n      \"prefix\": 29,\n      \"vmac\": \"vrrp.17\"\n    },\n    \"vip\": \"203.0.113.4\",\n    \"gw\": \"203.0.113.1\",\n    \"sync\": {\n      \"interface\": \"enp1s0f1\",\n      \"address\": \"10.117.0.1\",\n      \"prefix\": 30\n    },"));
    }

    @Test
    public void aDescriptionWithoutRoutingHasNoBird() throws Exception {
        File out = tmp.newFolder();
        int exit = new CommandLine(new MainBird()).execute(TestFixtures.demoNetworkDir().getPath(), out.getPath());

        assertThat(exit, is(0));
        assertThat(out.list(), arrayContaining("topology.json"));
        try {
            new BirdConfigService(new ConfigDaoYaml(TestFixtures.demoNetworkDir())).createConfig("fw-1");
            throw new AssertionError("expected an IllegalStateException");
        } catch (IllegalStateException e) {
            assertThat(e.getMessage(), containsString("There is no routing.yml in the description"));
        }
    }

    @Test
    public void anOutputDirectoryMustExist() throws Exception {
        MainBird command = new MainBird();
        new CommandLine(command).parseArgs(TestFixtures.bgpNetworkDir().getPath(), new File(tmp.getRoot(), "nope").getPath());
        try {
            command.call();
            throw new AssertionError("expected an IllegalStateException");
        } catch (IllegalStateException e) {
            assertThat(e.getMessage(), containsString("does not exist - create it first"));
        }
    }

    // ------------------------------------------------------------------ intended changes

    /** Decision 14: the router is passive. Decision 4: it gives the hosts the /32 it learnt from a host directly. */
    private static String intendedForRouter(String aReference) {
        String text = replaceOnce(aReference,
                "  if proto = \"default_out\" && net = 0.0.0.0/0 then accept;\n",
                "  if proto = \"default_out\" && net = 0.0.0.0/0 then accept;\n"
                        + "  # /32 серверов, выученные напрямую от сервера, не через pfw_peer: без своей связи с зоной этот pfw её\n"
                        + "  # не отдаёт, и путь между зонами в обе стороны идёт через соседа (асимметрии нет)\n"
                        + "  if source = RTS_BGP && net ~ [ 10.116.0.0/16{32,32} ] && proto != \"pfw_peer\" then accept;\n");
        return replaceOnce(text,
                "  authentication md5;\n  ipv4 {\n    export filter to_servers;",
                "  authentication md5;\n"
                        + "  # соединение открывает сервер: firewall только принимает (правила iptables — только вход на :179)\n"
                        + "  passive on;\n"
                        + "  ipv4 {\n    export filter to_servers;");
    }

    /** Decision 4 on the host: accept the /32 of other zones with path 65001 65002 (the shared AS needs allow local as). */
    private static String intendedForServer(String aReference) {
        String text = replaceOnce(aReference,
                "# От pfw — только три внутренние сети и default (default отдаёт только MASTER VRRP).\n"
                        + "# Предпочтение: pfw-1 над pfw-2 (держимся одного firewall), сеть A над B.\n",
                "# От pfw — внутренние сети, default (отдаёт только MASTER VRRP) и /32 серверов других зон, которые pfw\n"
                        + "# выучил напрямую от сервера. Предпочтение: pfw-1 над pfw-2 (держимся одного firewall), сеть A над B.\n");
        text = text.replaceFirst("(?m)^(  bfd \\{[^\\n]*\\};\\n)(  ipv4 \\{\\n    export where proto = \"dummy0\")",
                "$1  # /32 сервера другой зоны приходит с путём 65001 65002 — свой AS у всех серверов общий\n  allow local as 1;\n$2");
        String zone = zoneNet(text);
        Matcher m = Pattern.compile("        preference = (\\d+);\n        accept;\n      }\n      reject;\n").matcher(text);
        StringBuffer sb = new StringBuffer();
        int count = 0;
        while (m.find()) {
            count++;
            m.appendReplacement(sb, Matcher.quoteReplacement("        preference = " + m.group(1) + ";\n        accept;\n      }\n"
                    + "      # /32 сервера другой зоны — только с путём 65001 65002; своя зона — только напрямую (static + BFD)\n"
                    + "      if net ~ [ 10.116.0.0/16{32,32} ] && !(net ~ [ " + zone + "{32,32} ]) && bgp_path.len = 2 && bgp_path.first = 65001 && bgp_path.last = 65002 then {\n"
                    + "        preference = " + m.group(1) + ";\n        accept;\n      }\n      reject;\n"));
        }
        m.appendTail(sb);
        assertThat("import filters of the host", count, is(4));
        return sb.toString();
    }

    private static String zoneNet(String aText) {
        Matcher m = Pattern.compile("router id 10\\.116\\.(\\d+)\\.\\d+;").matcher(aText);
        assertThat(m.find(), is(true));
        return "10.116." + m.group(1) + ".0/24";
    }

    private static String replaceOnce(String aText, String aOld, String aNew) {
        int first = aText.indexOf(aOld);
        assertThat("exactly one '" + aOld + "'", first >= 0 && aText.indexOf(aOld, first + 1) < 0, is(true));
        return aText.replace(aOld, aNew);
    }

    // ------------------------------------------------------------------ the ansible render

    /** What ansible's template module makes of the generated file - its only Jinja is these three things. */
    static String render(String aTemplate) throws Exception {
        String text = aTemplate.replaceFirst("\\n\\{#-[^\\n]*-#\\}\\n\\{%- macro key\\(label, len\\) -%\\}[^\\n]*\\{%- endmacro %\\}\\n", "");
        text = text.replace("{{ ansible_managed }}", "Ansible managed");
        Matcher m = Pattern.compile("\\{\\{ key\\('([^']*)', (\\d+)\\) \\}\\}").matcher(text);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            m.appendReplacement(sb, sha256Prefix(m.group(1), Integer.parseInt(m.group(2))));
        }
        m.appendTail(sb);
        assertThat("Jinja left after the render", sb.toString(), not(containsString("{{")));
        assertThat("Jinja left after the render", sb.toString(), not(containsString("{%")));
        return sb.toString();
    }

    private static String sha256Prefix(String aLabel, int aLength) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest((MASTER_KEY + "|" + aLabel).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : digest) {
                hex.append(String.format("%02x", b));
            }
            return hex.substring(0, aLength);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private File generate() throws Exception {
        File out = tmp.newFolder();
        int exit = new CommandLine(new MainBird()).execute(TestFixtures.bgpNetworkDir().getPath(), out.getPath());
        assertThat(exit, is(0));
        return out;
    }
}
