package com.payneteasy.firewall;

import com.github.mustachejava.DefaultMustacheFactory;
import com.github.mustachejava.Mustache;
import com.google.gson.GsonBuilder;
import com.payneteasy.firewall.bird.BirdConfig;
import com.payneteasy.firewall.bird.BirdConfigService;
import com.payneteasy.firewall.dao.ConfigDaoYaml;
import com.payneteasy.firewall.dao.IConfigDao;
import com.payneteasy.firewall.dao.model.THost;
import com.payneteasy.firewall.dao.model.TInterface;
import com.payneteasy.firewall.dao.model.TRouting;
import com.payneteasy.firewall.util.Ipv4;
import picocli.CommandLine;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.Callable;

/**
 * BIRD configurations of a routed (BGP) description: &lt;out-dir&gt;/&lt;host&gt;.conf.j2 for every router
 * and routed host, and &lt;out-dir&gt;/topology.json.
 *
 * The .conf.j2 files are Jinja templates for ansible: the keys are {{ key('label', length) }} calls the
 * template computes from ROUTING_MASTER_KEY. topology.json is what ansible checks its inventory against.
 */
@CommandLine.Command(
        name = "MainBird"
        , mixinStandardHelpOptions = true
        , description = "Generates BIRD 3 configurations (Jinja templates for ansible) and topology.json"
)
public class MainBird implements Callable<Integer> {

    @CommandLine.Parameters(index = "0", description = "Config directory")
    File dir;

    @CommandLine.Parameters(index = "1", description = "Output directory, must exist")
    File out;

    @CommandLine.Option(names = {"--overlay"}, description = "Overlay of the description: overlays/<name>/ replaces its files, e.g. office")
    void setOverlay(String aOverlay) {
        System.setProperty(ConfigDaoYaml.OVERLAY_PROPERTY, aOverlay);
    }

    public static void main(String[] args) {
        System.exit(new CommandLine(new MainBird()).execute(args));
    }

    @Override
    public Integer call() throws Exception {
        if (!out.isDirectory()) {
            throw new IllegalStateException("Output directory " + out.getAbsolutePath() + " does not exist - create it first.");
        }
        IConfigDao configDao = new ConfigDaoYaml(dir);
        BirdConfigService service = new BirdConfigService(configDao);
        Mustache template = new DefaultMustacheFactory().compile("bird.mustache");

        List<THost> hosts = service.listBirdHosts();
        for (THost host : hosts) {
            BirdConfig config = service.createConfig(host.name);
            try (Writer writer = new OutputStreamWriter(new FileOutputStream(new File(out, host.name + ".conf.j2")), StandardCharsets.UTF_8)) {
                template.execute(writer, config).flush();
            }
        }

        try (Writer writer = new OutputStreamWriter(new FileOutputStream(new File(out, "topology.json")), StandardCharsets.UTF_8)) {
            new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(topology(hosts, configDao.getRouting()), writer);
            writer.write("\n");
        }
        return 0;
    }

    /**
     * Everything the description says about the routed hosts that ansible-spb-1 also knows (oob.yml):
     * name, zone, service address, links, routers. ansible stops when the two disagree.
     */
    private static List<Map<String, Object>> topology(List<THost> aHosts, TRouting aRouting) {
        List<Map<String, Object>> hosts = new ArrayList<>();
        for (THost host : aHosts) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("name", host.name);
            entry.put("as", host.isRouted() ? aRouting.as_hosts : aRouting.as_routers);
            if (host.isRouted()) {
                entry.put("zone", BirdConfigService.zoneOf(host));
                entry.put("service", host.getDefaultIp());
                List<String> routers = new ArrayList<>(host.routers);
                Collections.sort(routers);
                entry.put("routers", routers);
            } else {
                entry.put("router", true);
                for (TInterface iface : host.interfaces) {
                    if (iface.vmac != null) {
                        Map<String, Object> wan = new LinkedHashMap<>();
                        wan.put("interface", iface.name);
                        wan.put("address", iface.ip);
                        wan.put("prefix", Ipv4.prefixLength(iface));
                        wan.put("vmac", iface.vmac);
                        entry.put("wan", wan);
                        entry.put("vip", iface.vips != null && !iface.vips.isEmpty() ? iface.vips.get(0).ip : iface.vip);
                        entry.put("gw", host.gw);
                    }
                }
                for (TInterface iface : host.interfaces) {
                    if (iface.isSync()) {
                        Map<String, Object> sync = new LinkedHashMap<>();
                        sync.put("interface", iface.name);
                        sync.put("address", iface.ip);
                        sync.put("prefix", Ipv4.prefixLength(iface));
                        entry.put("sync", sync);
                    }
                }
            }
            List<Map<String, Object>> links = new ArrayList<>();
            for (TInterface link : BirdConfigService.links(host)) {
                Map<String, Object> l = new LinkedHashMap<>();
                l.put("interface", link.name);
                l.put("address", link.ip);
                l.put("prefix", Ipv4.prefixLength(link));
                links.add(l);
            }
            entry.put("links", links);
            hosts.add(entry);
        }
        return hosts;
    }
}
