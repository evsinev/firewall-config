package com.payneteasy.firewall.dao;

import com.google.common.base.Charsets;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.io.Files;
import com.payneteasy.firewall.dao.model.*;
import com.payneteasy.firewall.service.ConfigurationException;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileReader;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.util.*;

import com.payneteasy.firewall.util.Ipv4;
import com.payneteasy.firewall.util.Networks;
import com.payneteasy.firewall.util.Strings;
import com.payneteasy.firewall.util.Yamls;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;

import static java.lang.String.format;

/**
 *
 */
public class ConfigDaoYaml implements IConfigDao {

    /** The overlay comes from -Dfirewall.overlay=<name>, so every generator honours it without a new argument. */
    public ConfigDaoYaml(File aDir) throws IOException {
        this(aDir, System.getProperty(OVERLAY_PROPERTY));
    }

    /**
     * @param aOverlay null, or the name of a directory under overlays/: its files replace the files with
     *                 the same relative path (the office stand replaces the routers' WAN this way)
     */
    public ConfigDaoYaml(File aDir, String aOverlay) throws IOException {
        if(!aDir.exists()) {
            throw new IllegalStateException("Config dir " + aDir.getAbsolutePath() + " is not exists");
        }
        theOverlayDir = Strings.isEmpty(aOverlay) ? null : new File(new File(aDir, "overlays"), aOverlay);
        if(theOverlayDir != null && !theOverlayDir.isDirectory()) {
            throw new IllegalStateException("Overlay '" + aOverlay + "' not found: " + theOverlayDir.getAbsolutePath()
                    + " is not a directory.\nOverlays live under overlays/<name>/ of the config dir.");
        }

        final DumperOptions dumperOptions = new DumperOptions();
        dumperOptions.setPrettyFlow(true);
        theYaml = Yamls.newYaml(dumperOptions);
        theDir = aDir;

        theHosts = new ArrayList<THost>();
        checkOverlayReplacesOnlyExistingFiles(aDir);
        loadHosts(theHosts, new File(aDir, "hosts"));
        resolveGatewayNames(theHosts);
        processServicesLinks(theHosts);

        theMap = createMap(theHosts);

        thePagesHistoryMap = Maps.newHashMap();
        loadPagesHistory(new File(aDir, "pages_history.yml"));
        
        theProtocolsMap = new HashMap<String, TProtocol>();
        theProtocols = loadProtocols(overlaid(new File(aDir, "protocols.yml")));

        theRouting = loadRouting(overlaid(new File(aDir, "routing.yml")));
        RoutingValidator.validate(theHosts, theMap, theRouting);
    }

    /** The file of the overlay with the same path relative to the config dir, if there is one. */
    private File overlaid(File aFile) {
        if(theOverlayDir == null) {
            return aFile;
        }
        String relative = theDir.toPath().relativize(aFile.toPath()).toString();
        File replacement = new File(theOverlayDir, relative);
        return replacement.isFile() ? replacement : aFile;
    }

    /**
     * An overlay replaces host files and routing.yml only. protocols.yml or networks.yml in an overlay would
     * change every rule of the stand unnoticed, and pages_history.yml is the wiki cache of the base. An
     * overlay file without a base file would add a host only on one stand - a typo in a path, most likely.
     */
    private void checkOverlayReplacesOnlyExistingFiles(File aDir) throws IOException {
        if(theOverlayDir == null) {
            return;
        }
        java.nio.file.Path overlayRoot = theOverlayDir.toPath();
        try (java.util.stream.Stream<java.nio.file.Path> paths = java.nio.file.Files.walk(overlayRoot)) {
            for (java.nio.file.Path path : (Iterable<java.nio.file.Path>) paths.sorted()::iterator) {
                if(!java.nio.file.Files.isRegularFile(path)) {
                    continue;
                }
                String relative = overlayRoot.relativize(path).toString();
                if(!relative.startsWith("hosts" + File.separator) && !relative.equals("routing.yml")) {
                    throw new IllegalStateException("Overlay file " + path + " is not allowed: an overlay replaces only"
                            + " hosts/**.yml and routing.yml.");
                }
                if(!new File(aDir, relative).isFile()) {
                    throw new IllegalStateException("Overlay file " + path + " replaces nothing: there is no "
                            + relative + " in " + aDir.getAbsolutePath()
                            + ".\nAn overlay only replaces files of the description; add the file to the description first.");
                }
            }
        }
    }

    /**
     * gw may name a virtual address (vips names) instead of the address itself, so external hosts need no
     * copy in an overlay that changes the VIP. Resolved once, at load time: everything downstream compares
     * gw with interface addresses.
     */
    private void resolveGatewayNames(List<THost> aHosts) {
        for (THost host : aHosts) {
            if(Strings.isEmpty(host.gw) || Ipv4.isAddress(host.gw)) {
                continue;
            }
            try {
                host.gw = resolveDns(host.gw);
            } catch (ConfigurationException e) {
                throw new IllegalStateException("Could not resolve gw '" + host.gw + "' of host " + host.name + ": " + e.getMessage(), e);
            }
        }
    }

    /** routing.yml is optional: only a description with routed (BGP) hosts needs it. */
    private TRouting loadRouting(File aFile) throws IOException {
        if (!aFile.exists()) {
            return null;
        }
        try (Reader in = Files.newReader(aFile, Charsets.UTF_8)) {
            TRouting routing = theYaml.loadAs(in, TRouting.class);
            if (routing == null) {
                throw new IllegalStateException("routing.yml is empty: " + aFile.getAbsolutePath());
            }
            return routing;
        }
    }

    @Override
    public TRouting getRouting() {
        return theRouting;
    }

    @Override
    public List<String> listGroups() {
        return Arrays.asList(new File(theDir, "hosts").list( (dir, name) -> dir.isDirectory() && !name.startsWith(".")));
    }

    private void processServicesLinks(List<THost> aHosts) {
        Map<String, TService> serviceMap = new HashMap<>();
        for (THost host : aHosts) {
            if(host.services == null) {
                continue;
            }
            for (TService service : host.services) {
                String name = service.name;

                if(Strings.isEmpty(name)) {
                    continue;
                }

                if(serviceMap.get(name) != null) {
                    throw new IllegalStateException("Service '"+name+"' already exists");
                }
                serviceMap.put(name, service);
            }
        }

        for (THost host : aHosts) {
            if(Strings.isEmpty(host.services_links)) {
                continue;
            }

            StringTokenizer st = new StringTokenizer(host.services_links, " \t;,");
            while(st.hasMoreTokens()) {
                String name = st.nextToken();
                TService service = serviceMap.get(name);
                if(service == null) {
                    throw new IllegalStateException("There are no service '"+name+"' in any host. Check config at host "+host.name);
                }
                checkServiceAlreadyExist(service, host);

                if(host.services == null) {
                    host.services = new ArrayList<>();
                }
                host.services.add(service);
            }
        }
    }

    private void checkServiceAlreadyExist(TService aService, THost aHost) {
        String name = aService.name;
        if(aHost.services == null) {
            return;
        }

        for (TService service : aHost.services) {
            if (name.equals(service.name)) {
                throw new IllegalStateException("Service '" + name + "' is already in the host '" + aHost.name + "'");
            }

            if(aService.url.equals(service.url)) {
                throw new IllegalStateException("Service url '" + aService.url + "' is already in the host '" + aHost.name + "'");
            }
        }
    }

    private void loadPagesHistory(File aFile) throws IOException {
        TPagesHistory pagesHistory;
        if (aFile.exists()) {
            try (Reader in = Files.newReader(aFile, Charsets.UTF_8)) {
                pagesHistory = theYaml.loadAs(in, TPagesHistory.class);
                if (pagesHistory != null) {
                    for (TPageHistory pageHistory : pagesHistory.pageHistories) {
                        if (pageHistory.pageHash == 0) {
                            throw new IllegalStateException("page hash is empty for " + pageHistory.pageName);
                        }
                        thePagesHistoryMap.put(pageHistory.pageName, pageHistory);
                    }
                }
            }
        }
    }
    
    private TProtocols loadProtocols(File aFile) throws IOException {
        FileReader in = new FileReader(aFile);
        TProtocols protocols; 
        try {
            protocols = theYaml.loadAs(in, TProtocols.class);

            for (TProtocol protocol : protocols.protocols) {
                if(protocol.protocol==null) throw new IllegalStateException("protocol is null for "+protocol.name);
                if(protocol.port==0) throw new IllegalStateException("Port is empty for "+protocol.name);
                theProtocolsMap.put(protocol.name, protocol);
            }
        } finally {
            in.close();
        }
        return protocols;
    }

    @Override public TPageHistory findPageHistory(String aPageName) {
        TPageHistory pageHistory = thePagesHistoryMap.get(aPageName);
        if (pageHistory == null) {
            pageHistory = new TPageHistory();
            pageHistory.pageName = aPageName;
            thePagesHistoryMap.put(aPageName, pageHistory);
        }
        return pageHistory;
    }

    @Override
    public TProtocol findProtocol(String aName) {
        TProtocol protocol = theProtocolsMap.get(aName);
        if(protocol==null) throw new IllegalStateException("Protocol "+aName+" not found in protocols.yml");
        return protocol;
    }

    @Override
    public Collection<? extends THost> findHostsByGroup(String aGroupName) {
        List<THost> ret = new ArrayList<THost>();
        for (THost host : theHosts) {
            if(aGroupName.equals(host.group)) {
                ret.add(host);
            }
        }
        return ret;
    }

    @Override
    public Collection<? extends THost> findHostsByGroups(String... aGroups) {
        Set<String> groups = new HashSet<>();
        groups.addAll(Arrays.asList(aGroups));

        List<THost> ret = new ArrayList<THost>();
        for (THost host : theHosts) {
            if(groups.contains(host.group)) {
                ret.add(host);
            }
        }
        return ret;
    }

    @Override public void persistPagesHistory() throws IOException {
        File file = new File(theDir, "pages_history.yml");
        try (Writer writer = Files.newWriter(file, Charsets.UTF_8)) {
            TPagesHistory history = new TPagesHistory();
            history.pageHistories = Lists.newArrayList(thePagesHistoryMap.values());
            history.lastUpdateDate = new Date();
            theYaml.dump(history, writer);
        }
    }

    private Map<String, THost> createMap(List<THost> aHosts) {
        Map<String, THost> map = new HashMap<String, THost>();
        for (THost host : aHosts) {
            map.put(host.name, host);
        }
        return map;
    }

    private void loadHosts(List<THost> aList, File aDir) throws IOException {
        if(aDir==null) throw new IllegalStateException("aDir is null");
        File[] entries = aDir.listFiles();
        if(entries==null) return;
        // listFiles() order is filesystem-dependent; sort so generated output is reproducible
        Arrays.sort(entries);

        for (File entry : entries) {
            if(entry.isDirectory()) {
                loadHosts(aList, entry);
            } else if(entry.isFile()) {
                THost host = loadHost(entry);
                if(overlaid(entry) != entry) {
                    checkOverlayKeepsInterfaces(entry, host);
                }
                aList.add(host);
            }
        }
    }

    private THost loadHost(File aFile) throws IOException {
        File source = overlaid(aFile);
        FileReader in = new FileReader(source);
        try {

            THost host = theYaml.loadAs(in, THost.class);
            host.name = aFile.getName().replaceAll(".yml", "");
            host.group = aFile.getParentFile().getName();

            return host;
        } catch (Exception e) {
            throw new IOException("Could not read file " + aFile.getName() + ": " + e.getMessage(), e);
        } finally {
            in.close();
        }
    }

    /**
     * An overlaid host keeps the interface names of its base file: a VLAN added to the description and
     * forgotten in the overlay would silently vanish from the stand.
     */
    private void checkOverlayKeepsInterfaces(File aBaseFile, THost aOverlaid) throws IOException {
        THost base;
        try (FileReader in = new FileReader(aBaseFile)) {
            base = theYaml.loadAs(in, THost.class);
        }
        Set<String> baseNames = interfaceNames(base);
        Set<String> overlayNames = interfaceNames(aOverlaid);
        if(!baseNames.equals(overlayNames)) {
            Set<String> missing = new TreeSet<>(baseNames);
            missing.removeAll(overlayNames);
            Set<String> extra = new TreeSet<>(overlayNames);
            extra.removeAll(baseNames);
            throw new IllegalStateException("Overlay of host " + aOverlaid.name + " has other interfaces than "
                    + aBaseFile + ".\n    missing in the overlay: " + missing + "\n    only in the overlay   : " + extra
                    + "\nAn overlay may change addresses, not the set of interfaces.");
        }
    }

    private static Set<String> interfaceNames(THost aHost) {
        Set<String> names = new TreeSet<>();
        if(aHost.interfaces != null) {
            for (TInterface iface : aHost.interfaces) {
                names.add(iface.name);
            }
        }
        return names;
    }

    @Override
    public THost getHostByName(String aHostname) {
        THost host = theMap.get(aHostname);
        if(host==null) throw new IllegalStateException("Host "+aHostname+" not found");
        return host;
    }

    @Override
    public Collection<THost> getHostByPattern(String aPattern) {
        String hostPrefix = aPattern.replace("-*", "");

        List<THost> hosts = new ArrayList<>();
        for (THost host : theHosts) {
            if(host.name.startsWith(hostPrefix)) {
                hosts.add(host);
            }
        }
        return hosts;
    }

    @Override
    public Collection<THost> listHostsByFilter(String ... aArguments) {
        List<THost> hosts = new ArrayList<>();
        for (String group : aArguments) {
            hosts.addAll(findHostsByGroup(group));
        }

        for (String host : aArguments) {
            hosts.addAll(getHostByPattern(host));
        }

        return hosts;
    }

    @Override
    public boolean isHostExist(String aHostname) {
        return theMap.get(aHostname) != null;
    }

    @Override
    public List<THost> listHosts() {
        return theHosts;
    }

    @Override public TProtocols listProtocols() {
        return theProtocols;
    }

    @Override
    public List<HostInterface> findHostInterfacesByGw(List<TInterface> aInterfaces) {
        List<HostInterface> ret = new ArrayList<>();
        for (THost host : theHosts) {
            if(host.isRouted()) {
                continue; // no gw: its routers are listed by name
            }
            for (TInterface iface : aInterfaces) {
                if(host.gw.equals(iface.ip) || host.gw.equals(iface.vip)) {
                    // find interface
                    for (TInterface leftInterface : host.interfaces) {
                        if(Networks.isInNetwork(leftInterface, iface)) {
                            ret.add(new HostInterface(host, leftInterface));
                        }
                    }
                }
            }
        }
        return ret;
    }

    @Override
    public List<THost> findHostByGw(List<TInterface> aInterfaces) {
        List<THost> ret = new ArrayList<THost>();
        for (THost host : theHosts) {
            if(host.isRouted()) {
                continue; // no gw: PacketServiceImpl finds the hosts a router routes for by routers:
            }
            for (TInterface iface : aInterfaces) {
                if(Strings.isEmpty(host.gw)) {
                    throw new IllegalStateException("No gateway for host "+host.name);
                }
                if(host.gw.equals(iface.ip) || host.gw.equals(iface.vip) || findIpInVirtualInterfaces(host.gw, iface.vips)) {
                    ret.add(host);
                }
            }
        }
        return ret;
    }

    private boolean findIpInVirtualInterfaces(String aAddress, List<TVirtualIpAddress> aVips) {
        if(aVips == null) {
            return false;
        }
        for (TVirtualIpAddress vip : aVips) {
            if(aAddress.equals(vip.ip)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public String resolveDns(String aName) throws ConfigurationException {
        String found = null;
        for (THost host : theHosts) {
            for (TInterface iface : host.interfaces) {

                if(aName.equals(iface.dns)) {
                    if(found!=null) throw  new ConfigurationException(format("DNS name %s has two ip addresses %s and %s", aName, found, iface.ip));
                    found = iface.ip;
                }
                if(iface.vips!=null) {
                    for (TVirtualIpAddress vip : iface.vips) {
                        if(vip.names != null && vip.names.contains(aName)) {
                            if(found != null && !found.equals(vip.ip)) {
                                throw new ConfigurationException(format("DNS name %s has two different ip addresses %s and %s", aName, found, vip.ip));
                            }
                            found = vip.ip;
                        }
                    }
                }
            }
        }
        if(found==null) {
            throw new ConfigurationException(format("DNS name '%s' not found", aName));
        }
        return found;
    }

    @Override
    public HostInterface findLinkedInterface(THost aHost, TInterface aInterface) {
        List<HostInterface> ret = new ArrayList<>();
        String linkByName = new HostInterface(aHost, aInterface).link;
        String linkByPort = aHost.name+"/"+aInterface.port;
        for (THost leftHost : theHosts) {
            for (TInterface leftInterface : leftHost.interfaces) {
                if(linkByName.equals(leftInterface.link) || linkByPort.equals(leftInterface.link)) {
                    ret.add(new HostInterface(leftHost, leftInterface));
                }
            }
        }
        if(ret.isEmpty()) {
            return null;
        }

        if(ret.size() == 1 )  {
            return ret.get(0);
        }

        throw new IllegalStateException("There are more than one interface ("+ret+") connected to the "+linkByName + " or "+linkByPort);
    }

    @Override
    public Map<String, String> listNetworksNames() {

        final File file = overlaid(new File(theDir, "networks.yml"));
        try {
            TNetworks networks = theYaml.loadAs(new FileReader(file), TNetworks.class);
            return networks.networks;
        } catch (IOException e) {
            TNetworks networks = new TNetworks();
            networks.networks = new HashMap<>();
            networks.networks.put("10.0.1.0", "Example network 1");
            networks.networks.put("10.0.2.0", "Example network 2");
            throw new IllegalStateException("Couldn't load "+file.getAbsolutePath()+" file\nExample content is: \n" + theYaml.dump(networks), e);
        }
    }

    public final File theDir;
    public final List<THost> theHosts;
    public final Map<String, THost> theMap;
    public final Yaml theYaml;
    public final Map<String, TPageHistory> thePagesHistoryMap;
    public final TProtocols theProtocols;
    public final Map<String, TProtocol> theProtocolsMap;
    public final TRouting theRouting;
    public final File theOverlayDir;

    public static final String OVERLAY_PROPERTY = "firewall.overlay";
}
