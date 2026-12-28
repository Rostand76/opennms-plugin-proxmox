package cm.third.opennms.proxmox;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;
import java.util.regex.Pattern;

import org.opennms.integration.api.v1.config.requisition.Requisition;
import org.opennms.integration.api.v1.config.requisition.RequisitionNode;
import org.opennms.integration.api.v1.config.requisition.SnmpPrimaryType;
import org.opennms.integration.api.v1.config.requisition.immutables.ImmutableRequisition;
import org.opennms.integration.api.v1.config.requisition.immutables.ImmutableRequisitionInterface;
import org.opennms.integration.api.v1.config.requisition.immutables.ImmutableRequisitionMetaData;
import org.opennms.integration.api.v1.config.requisition.immutables.ImmutableRequisitionNode;

/**
 * Builds an OpenNMS requisition from the Proxmox VE inventory.
 * Pure logic on top of {@link ProxmoxApi}, so it can be tested with a fake API.
 */
public class ProxmoxInventory {

    private static final Logger LOG = Logger.getLogger(ProxmoxInventory.class.getName());

    public static final String META_CONTEXT = "requisition";
    public static final String DEFAULT_EXCLUDES = "lo,docker*,veth*,br-*,cni*,flannel*,cali*,virbr*,tun*,tap*";

    private final ProxmoxApi api;
    private final Map<String, String> p;
    private final Map<String, String> previousIps;

    // options
    private final String foreignSource;
    private final String location;
    private final String requireTag;
    private final boolean onlyRunning;
    private final boolean includeLxc;
    private final boolean includeHosts;
    private final boolean clusterNode;
    private final boolean addServices;
    /** "auto" (default: only when Ceph answers), "true" or "false". */
    private final String ceph;
    private final boolean verifyServices;
    private final int serviceCheckTimeout;
    private final boolean allIps;
    private final boolean tagsAsCategories;
    private final List<String> categories;
    private final List<Cidr> networks;
    private final List<Pattern> excludes;
    private final String labelSuffix;
    private final String scvAlias;
    private final boolean discoverOs;
    private final boolean osCategories;
    private final String serviceTagPrefix;
    private final boolean inventoryMode;
    /** Services of the deployed requisition, by foreign ID: kept when they cannot be checked again. */
    private Map<String, Set<String>> previousServices = Collections.emptyMap();
    /** TCP check used for the services declared with tags (replaced in tests). */
    private PortProbe probe = ProxmoxInventory::tcpOpen;

    /** Statistics of the last build, for logs and tests. */
    public int seen, kept, skippedTag, skippedState, noIp, fromCache;

    public ProxmoxInventory(ProxmoxApi api, Map<String, String> params, Map<String, String> previousIps) {
        this(api, params, previousIps, false);
    }

    /**
     * @param inventoryMode also query running VMs that are not imported (agent, IP, OS), for the report;
     *                      the import never queries them
     */
    public ProxmoxInventory(ProxmoxApi api, Map<String, String> params, Map<String, String> previousIps, boolean inventoryMode) {
        this.api = api;
        this.inventoryMode = inventoryMode;
        this.p = params;
        this.previousIps = previousIps == null ? Collections.emptyMap() : previousIps;
        this.foreignSource = ProxmoxSettings.blankToNull(params.get("foreign-source"));
        if (foreignSource == null) {
            throw new IllegalArgumentException("Missing parameter: foreign-source");
        }
        this.location = ProxmoxSettings.blankToNull(params.get("location"));
        String tag = params.containsKey("require-tag") ? params.get("require-tag") : "opennms";
        this.requireTag = tag == null ? "" : tag.trim().toLowerCase(Locale.ROOT);
        this.onlyRunning = ProxmoxSettings.boolParam(params, "only-running", true);
        this.includeLxc = ProxmoxSettings.boolParam(params, "include-lxc", true);
        this.includeHosts = ProxmoxSettings.boolParam(params, "include-hosts", true);
        this.clusterNode = ProxmoxSettings.boolParam(params, "cluster-node", true);
        this.addServices = ProxmoxSettings.boolParam(params, "monitor-services", true);
        String c = ProxmoxSettings.blankToNull(params.get("ceph"));
        this.ceph = c == null ? "auto" : c.trim().toLowerCase(Locale.ROOT);
        this.verifyServices = ProxmoxSettings.boolParam(params, "verify-services", true);
        this.serviceCheckTimeout = ProxmoxSettings.intParam(params, "service-check-timeout", 2000);
        this.allIps = ProxmoxSettings.boolParam(params, "all-ips", false);
        this.tagsAsCategories = ProxmoxSettings.boolParam(params, "tags-as-categories", true);
        this.categories = csv(params.getOrDefault("categories", "Proxmox"));
        this.networks = new ArrayList<>();
        for (String n : csv(params.get("networks"))) {
            networks.add(Cidr.parse(n));
        }
        this.excludes = new ArrayList<>();
        for (String g : csv(params.getOrDefault("exclude-ifaces", DEFAULT_EXCLUDES))) {
            excludes.add(glob(g));
        }
        this.labelSuffix = params.getOrDefault("label-suffix", "");
        this.scvAlias = ProxmoxSettings.blankToNull(params.get("scv-alias"));
        this.discoverOs = ProxmoxSettings.boolParam(params, "discover-os", true);
        this.osCategories = ProxmoxSettings.boolParam(params, "os-categories", true);
        this.serviceTagPrefix = params.containsKey("service-tag-prefix")
                ? (params.get("service-tag-prefix") == null ? "" : params.get("service-tag-prefix").trim()) : "svc-";
    }

    /** Checks that a TCP port answers. */
    @FunctionalInterface
    public interface PortProbe {
        boolean open(String ip, int port, int timeoutMs);
    }

    static boolean tcpOpen(String ip, int port, int timeoutMs) {
        try (java.net.Socket sock = new java.net.Socket()) {
            sock.connect(new java.net.InetSocketAddress(ip, port), timeoutMs);
            return true;
        } catch (java.io.IOException e) {
            return false;
        }
    }

    public ProxmoxInventory withPreviousServices(Map<String, Set<String>> services) {
        this.previousServices = services == null ? Collections.emptyMap() : services;
        return this;
    }

    public ProxmoxInventory withPortProbe(PortProbe probe) {
        this.probe = probe;
        return this;
    }

    /** One VM or container and what was decided for it (also used by the inventory report). */
    public static final class Record {
        public long vmid;
        public String name, type, node, status, fid;
        public List<String> tags = new ArrayList<>();
        public List<String> services = new ArrayList<>();
        /** Services declared with tags but not added, with the reason. */
        public List<String> skippedServices = new ArrayList<>();
        public String agent = "";
        public String os = "", osFamily, hostname = "";
        public List<String[]> candidates = new ArrayList<>();
        public List<String[]> ips = new ArrayList<>();
        public String ipSource = "";
        public boolean imported;
        public String reason = "";

        public String primaryIp() {
            return ips.isEmpty() ? "" : ips.get(0)[1];
        }
    }

    /** One hypervisor of the cluster, as reported by /cluster/status. */
    public static final class Host {
        public final String name, ip;
        public final boolean online;

        Host(String name, String ip, boolean online) {
            this.name = name;
            this.ip = ip;
            this.online = online;
        }
    }

    /** Filled by {@link #build()}. */
    public final List<Record> records = new ArrayList<>();
    public final List<Host> hosts = new ArrayList<>();
    public String clusterName;
    /** Proxmox-* services not added, and why ("cluster-C1: Proxmox-HA (no HA resource)"). */
    public final List<String> skippedHealth = new ArrayList<>();

    public Requisition build() throws ProxmoxException {
        ImmutableRequisition.Builder req = ImmutableRequisition.newBuilder().setForeignSource(foreignSource);
        seen = kept = skippedTag = skippedState = noIp = fromCache = 0;
        records.clear();
        hosts.clear();
        skippedHealth.clear();
        configCache.clear();

        List<Map<String, Object>> status = Json.list(api.get("/cluster/status"));
        clusterName = null;
        List<Map<String, Object>> pveNodes = new ArrayList<>();
        for (Map<String, Object> e : status) {
            if ("cluster".equals(Json.str(e, "type"))) {
                clusterName = Json.str(e, "name");
            } else if ("node".equals(Json.str(e, "type"))) {
                pveNodes.add(e);
                hosts.add(new Host(Json.str(e, "name"), Json.str(e, "ip"), Json.truthy(e, "online")));
            }
        }
        boolean standalone = clusterName == null;
        // Every node of the cluster is an entry point for the monitors (failover)
        List<String> apiHosts = new ArrayList<>();
        for (Host h : hosts) {
            if (h.ip != null && !h.ip.isEmpty()) {
                apiHosts.add(h.ip);
            }
        }
        String apiHostsMeta = String.join(",", apiHosts);

        // --- cluster node: carries the cluster-wide health services.
        // One interface per hypervisor, each with the cluster checks: when a hypervisor goes down,
        // only its interface is lost (Pollerd stops polling an interface whose ICMP is down); the cluster
        // node stays up and its checks keep running through the other hypervisors.
        if (clusterNode && !standalone) {
            List<String[]> ifs = clusterInterfaces(ProxmoxSettings.splitHosts(p.get(ProxmoxSettings.HOST)), pveNodes);
            if (!ifs.isEmpty()) {
                ImmutableRequisitionNode.Builder n = node("cluster-" + clusterName, clusterName + labelSuffix);
                List<String> services = clusterServices("cluster-" + clusterName, false);
                boolean first = true;
                for (String[] i : ifs) {
                    n.addInterface(iface(resolve(i[1]), i[0], first, services));
                    first = false;
                }
                addCategories(n, "Proxmox-Cluster");
                n.addAsset("description", "Proxmox VE cluster " + clusterName);
                n.addAsset("vendor", "Proxmox");
                meta(n, "pve-type", "cluster");
                meta(n, "pve-cluster", clusterName);
                meta(n, "pve-api-hosts", apiHostsMeta);
                req.addNode(n.build());
            }
        }

        // --- hypervisors
        if (includeHosts) {
            for (Map<String, Object> e : pveNodes) {
                String name = Json.str(e, "name");
                InetAddress ip = resolve(Json.str(e, "ip"));
                if (name == null || ip == null) {
                    continue;
                }
                List<String> services = new ArrayList<>();
                if (addServices) {
                    services.add("Proxmox-Node");
                    if (present("host-" + name, "Proxmox-ZFS", hasZfs(name, Json.truthy(e, "online")), "no ZFS pool")) {
                        services.add("Proxmox-ZFS");
                    }
                    if (standalone) {
                        services.addAll(clusterServices("host-" + name, true)); // no cluster node: the host carries everything
                    }
                }
                ImmutableRequisitionNode.Builder n = node("host-" + name, name + labelSuffix);
                n.addInterface(iface(ip, "mgmt", true, services));
                addCategories(n, "Proxmox-Host");
                n.addAsset("description", "Proxmox VE hypervisor");
                n.addAsset("vendor", "Proxmox");
                n.addAsset("operatingSystem", "Proxmox VE");
                meta(n, "pve-type", "host");
                meta(n, "pve-node", name);
                meta(n, "pve-api-hosts", apiHostsMeta);
                if (clusterName != null) {
                    meta(n, "pve-cluster", clusterName);
                }
                req.addNode(n.build());
            }
        }

        // --- VMs and containers
        List<Map<String, Object>> vms = new ArrayList<>(Json.list(api.get("/cluster/resources?type=vm")));
        vms.sort((x, y) -> Double.compare(Json.num(x, "vmid", 0), Json.num(y, "vmid", 0)));
        for (Map<String, Object> r : vms) {
            seen++;
            Record rec = new Record();
            records.add(rec);
            rec.type = Json.str(r, "type");
            rec.vmid = (long) Json.num(r, "vmid", -1);
            rec.node = Json.str(r, "node");
            rec.name = Json.str(r, "name");
            if (rec.name == null || rec.name.isEmpty()) {
                rec.name = "vm" + rec.vmid;
            }
            rec.status = Json.str(r, "status") == null ? "" : Json.str(r, "status");
            rec.tags = tags(Json.str(r, "tags"));
            rec.services = new ArrayList<>(tagServices(rec.tags, serviceTagPrefix).keySet());
            rec.agent = "lxc".equals(rec.type) ? "n/a" : "";
            rec.fid = rec.type + "-" + rec.vmid;
            boolean running = "running".equals(rec.status);

            if (Json.truthy(r, "template")) {
                rec.reason = "template";
                continue;
            }
            if ("lxc".equals(rec.type) && !includeLxc) {
                rec.reason = "LXC container excluded (include-lxc)";
            } else if (!requireTag.isEmpty() && !containsIgnoreCase(rec.tags, requireTag)) {
                rec.reason = "no '" + requireTag + "' tag";
                skippedTag++;
            } else if (onlyRunning && !running) {
                rec.reason = "stopped (only-running)";
                skippedState++;
            }
            if (!rec.reason.isEmpty() && !(inventoryMode && running)) {
                continue; // the import does not query skipped VMs
            }

            List<String[]> ips = new ArrayList<>();
            if (running || !onlyRunning) {
                rec.ipSource = "qemu".equals(rec.type)
                        ? qemuIps(rec)
                        : lxcIps(rec.node, rec.vmid, rec.candidates);
                if (discoverOs) {
                    discoverOs(rec);
                }
                ips = selectIps(rec.candidates);
            }
            if (!rec.reason.isEmpty()) {
                rec.ips = ips; // skipped VM: queried for the report only
                continue;
            }
            if (ips.isEmpty() && previousIps.containsKey(rec.fid)) {
                ips = new ArrayList<>(Collections.singletonList(new String[]{"cached", previousIps.get(rec.fid)}));
                rec.ipSource = "cache";
                fromCache++;
                LOG.warning(rec.fid + " (" + rec.name + "): no IP right now, keeping last known " + previousIps.get(rec.fid));
            }
            if (ips.isEmpty()) {
                noIp++;
                rec.reason = !rec.candidates.isEmpty() && !networks.isEmpty()
                        ? "IP outside the allowed networks (networks)"
                        : "no usable IP (agent: " + (rec.agent.isEmpty() ? "n/a" : rec.agent) + ")";
                LOG.warning(rec.fid + " (" + rec.name + "): " + rec.reason + " (source=" + rec.ipSource + ")");
                continue;
            }
            rec.ips = ips;
            verifyTagServices(rec, r);
            req.addNode(vmNode(rec, r));
            rec.imported = true;
            kept++;
        }
        Requisition result = req.build();
        String used = api.currentHost();
        List<String> configured = ProxmoxSettings.splitHosts(p.get(ProxmoxSettings.HOST));
        if (used != null && !configured.isEmpty() && !configured.contains(used)) {
            LOG.warning("[" + foreignSource + "] configured node(s) " + String.join(", ", configured)
                    + " unreachable: synced through " + used);
        }
        LOG.info("[" + foreignSource + "] VMs/CTs seen=" + seen + " imported=" + kept + " skipped(tag)=" + skippedTag
                + " skipped(state)=" + skippedState + " noIp=" + noIp + " fromCache=" + fromCache
                + " | nodes in requisition=" + result.getNodes().size());
        return result;
    }

    private RequisitionNode vmNode(Record rec, Map<String, Object> r) {
        ImmutableRequisitionNode.Builder n = node(rec.fid, rec.name + labelSuffix);
        boolean first = true;
        for (String[] ip : rec.ips) {
            InetAddress a = resolve(ip[1]);
            if (a != null) {
                // services declared with svc-... tags go on the primary interface
                n.addInterface(iface(a, ip[0], first, first ? rec.services : Collections.emptyList()));
                first = false;
            }
        }
        List<String> cats = new ArrayList<>();
        cats.add("qemu".equals(rec.type) ? "Proxmox-VM" : "Proxmox-LXC");
        if (osCategories && rec.osFamily != null) {
            cats.add(rec.osFamily);
        }
        if (tagsAsCategories) {
            for (String t : rec.tags) {
                if (!t.equalsIgnoreCase(requireTag) && !isServiceTag(t, serviceTagPrefix)) {
                    cats.add(t);
                }
            }
        }
        addCategories(n, cats.toArray(new String[0]));
        n.addAsset("description", "Proxmox " + rec.type.toUpperCase(Locale.ROOT) + " " + rec.vmid + " on " + rec.node);
        n.addAsset("vendor", "Proxmox");
        if (!rec.os.isEmpty()) {
            n.addAsset("operatingSystem", rec.os);
        }
        if (r.get("maxcpu") != null) {
            n.addAsset("cpu", String.valueOf((long) Json.num(r, "maxcpu", 0)));
        }
        if (r.get("maxmem") != null) {
            n.addAsset("ram", ((long) Json.num(r, "maxmem", 0) / (1024 * 1024)) + " MB");
        }
        if (!rec.tags.isEmpty()) {
            n.addAsset("comment", String.join(";", rec.tags));
        }
        meta(n, "pve-vmid", String.valueOf(rec.vmid));
        meta(n, "pve-node", rec.node);
        meta(n, "pve-type", rec.type);
        meta(n, "pve-pool", Json.str(r, "pool"));
        meta(n, "pve-tags", String.join(";", rec.tags));
        meta(n, "pve-ip-source", rec.ipSource);
        meta(n, "pve-agent", rec.agent);
        meta(n, "pve-hostname", rec.hostname);
        if (clusterName != null) {
            meta(n, "pve-cluster", clusterName);
        }
        return n.build();
    }

    // ------------------------------------------------------------------ IP, agent and OS discovery

    private final Map<String, Map<String, Object>> configCache = new HashMap<>();

    /** VM/CT configuration, read once per build (empty map when unavailable). */
    private Map<String, Object> config(String type, String node, long vmid) {
        String path = "/nodes/" + node + "/" + type + "/" + vmid + "/config";
        Map<String, Object> cfg = configCache.get(path);
        if (cfg == null) {
            try {
                cfg = Json.map(api.get(path));
            } catch (ProxmoxException | RuntimeException e) {
                LOG.fine(type + " " + vmid + ": config unavailable: " + e.getMessage());
                cfg = Collections.emptyMap();
            }
            configCache.put(path, cfg);
        }
        return cfg;
    }

    /** Turns the API error about the guest agent into a readable state. */
    static String agentState(ProxmoxException e) {
        if (e == null) {
            return "ok";
        }
        String m = String.valueOf(e.getMessage()).toLowerCase(Locale.ROOT);
        if (m.contains("no qemu guest agent configured") || m.contains("not configured")) {
            return "disabled";
        }
        if (m.contains("not running") || m.contains("timeout")) {
            return "not responding";
        }
        if (e.getStatus() == 403 || m.contains("permission")) {
            return "insufficient rights";
        }
        return "error";
    }

    private String qemuIps(Record rec) {
        String base = "/nodes/" + rec.node + "/qemu/" + rec.vmid;
        try {
            Map<String, Object> data = Json.map(api.get(base + "/agent/network-get-interfaces"));
            rec.agent = "ok";
            for (Map<String, Object> ifc : Json.list(data.get("result"))) {
                for (Map<String, Object> a : Json.list(ifc.get("ip-addresses"))) {
                    if ("ipv4".equals(Json.str(a, "ip-address-type"))) {
                        rec.candidates.add(new String[]{Json.str(ifc, "name"), Json.str(a, "ip-address")});
                    }
                }
            }
        } catch (ProxmoxException e) {
            rec.agent = agentState(e);
            LOG.fine("qemu " + rec.vmid + ": guest agent " + rec.agent + ": " + e.getMessage());
        }
        if (!rec.candidates.isEmpty()) {
            return "guest-agent";
        }
        Map<String, Object> cfg = config("qemu", rec.node, rec.vmid);
        for (String k : new java.util.TreeSet<>(cfg.keySet())) {
            if (k.startsWith("ipconfig")) {
                String ip = cidrIp(kv(String.valueOf(cfg.get(k))).get("ip"));
                if (ip != null) {
                    rec.candidates.add(new String[]{"net" + k.substring("ipconfig".length()), ip});
                }
            }
        }
        return rec.candidates.isEmpty() ? "none" : "cloud-init";
    }

    private String lxcIps(String node, long vmid, List<String[]> out) {
        try {
            for (Map<String, Object> ifc : Json.list(api.get("/nodes/" + node + "/lxc/" + vmid + "/interfaces"))) {
                String ip = cidrIp(Json.str(ifc, "inet"));
                if (ip != null) {
                    out.add(new String[]{Json.str(ifc, "name"), ip});
                }
            }
        } catch (ProxmoxException e) {
            LOG.fine("lxc " + vmid + ": interfaces unavailable: " + e.getMessage());
        }
        if (!out.isEmpty()) {
            return "lxc-interfaces";
        }
        Map<String, Object> cfg = config("lxc", node, vmid);
        for (String k : new java.util.TreeSet<>(cfg.keySet())) {
            if (k.matches("net\\d+")) {
                Map<String, String> kv = kv(String.valueOf(cfg.get(k)));
                String ip = cidrIp(kv.get("ip"));
                if (ip != null) {
                    out.add(new String[]{kv.getOrDefault("name", k), ip});
                }
            }
        }
        return out.isEmpty() ? "none" : "lxc-config";
    }

    /** OS name, family and host name: guest agent first, then the OS type declared in Proxmox. */
    private void discoverOs(Record rec) {
        if ("qemu".equals(rec.type)) {
            String base = "/nodes/" + rec.node + "/qemu/" + rec.vmid + "/agent/";
            if ("ok".equals(rec.agent)) {
                Map<String, Object> info = agentResult(base + "get-osinfo");
                Map<String, Object> host = agentResult(base + "get-host-name");
                String hn = Json.str(host, "host-name");
                rec.hostname = hn == null ? "" : hn;
                if (!info.isEmpty()) {
                    String name = Json.str(info, "pretty-name");
                    if (name == null || name.isEmpty()) {
                        name = joinNonBlank(Json.str(info, "name"), Json.str(info, "version"));
                    }
                    rec.os = name;
                    rec.osFamily = "mswindows".equals(Json.str(info, "id")) ? "Windows"
                            : Json.str(info, "kernel-release") != null ? "Linux" : null;
                    return;
                }
            }
            String ostype = Json.str(config("qemu", rec.node, rec.vmid), "ostype");
            ostype = ostype == null ? "" : ostype;
            if (ostype.startsWith("w")) {
                rec.os = "Windows (" + ostype + ")";
                rec.osFamily = "Windows";
            } else if (ostype.equals("l24") || ostype.equals("l26")) {
                rec.os = "Linux (" + ostype + ")";
                rec.osFamily = "Linux";
            } else if (ostype.equals("solaris")) {
                rec.os = "Solaris (solaris)";
                rec.osFamily = "Solaris";
            }
            return;
        }
        Map<String, Object> cfg = config("lxc", rec.node, rec.vmid);
        String ostype = Json.str(cfg, "ostype");
        if (ostype != null && !ostype.isEmpty()) {
            rec.os = Character.toUpperCase(ostype.charAt(0)) + ostype.substring(1);
            rec.osFamily = "Linux";
        }
        String hn = Json.str(cfg, "hostname");
        rec.hostname = hn == null ? "" : hn;
    }

    private Map<String, Object> agentResult(String path) {
        try {
            return Json.map(Json.map(api.get(path)).get("result"));
        } catch (ProxmoxException | RuntimeException e) {
            LOG.fine(path + ": " + e.getMessage());
            return Collections.emptyMap();
        }
    }

    private static String joinNonBlank(String... parts) {
        StringBuilder b = new StringBuilder();
        for (String s : parts) {
            if (s != null && !s.isEmpty()) {
                if (b.length() > 0) {
                    b.append(' ');
                }
                b.append(s);
            }
        }
        return b.toString();
    }

    // ------------------------------------------------------------------ services declared with tags

    /** "svc-xxx" tag -> OpenNMS service declared on the primary interface. */
    static final Map<String, String> SERVICE_ALIASES = new LinkedHashMap<>();

    static {
        String[] kv = {"http", "HTTP", "https", "HTTPS", "ssh", "SSH", "icmp", "ICMP", "snmp", "SNMP", "dns", "DNS",
            "smtp", "SMTP", "imap", "IMAP", "pop3", "POP3", "ftp", "FTP", "ntp", "NTP", "ldap", "LDAP",
            "rdp", "MS-RDP", "mysql", "MySQL", "mariadb", "MySQL", "postgres", "PostgreSQL",
            "postgresql", "PostgreSQL", "oracle", "Oracle", "mssql", "MSSQL", "redis", "Redis"};
        for (int i = 0; i < kv.length; i += 2) {
            SERVICE_ALIASES.put(kv[i], kv[i + 1]);
        }
    }

    static boolean isServiceTag(String tag, String prefix) {
        return prefix != null && !prefix.isEmpty() && tag.length() > prefix.length()
                && tag.toLowerCase(Locale.ROOT).startsWith(prefix.toLowerCase(Locale.ROOT));
    }

    /** Default TCP port of each service, used to check it before adding it (null = cannot be checked). */
    static final Map<String, Integer> SERVICE_PORTS = new HashMap<>();

    static {
        Object[] kv = {"HTTP", 80, "HTTPS", 443, "SSH", 22, "DNS", 53, "SMTP", 25, "IMAP", 143, "POP3", 110,
            "FTP", 21, "LDAP", 389, "MS-RDP", 3389, "MySQL", 3306, "PostgreSQL", 5432, "Oracle", 1521,
            "MSSQL", 1433, "Redis", 6379};
        for (int i = 0; i < kv.length; i += 2) {
            SERVICE_PORTS.put((String) kv[i], (Integer) kv[i + 1]);
        }
    }

    /**
     * "svc-https" -> HTTPS (port 443), "svc-https-8443" -> HTTPS (port 8443), "svc-custom-9000" -> CUSTOM (9000),
     * "svc-ntp" -> NTP (no TCP port: cannot be checked).
     */
    static Map<String, Integer> tagServices(List<String> tags, String prefix) {
        Map<String, Integer> out = new LinkedHashMap<>();
        for (String t : tags) {
            if (isServiceTag(t, prefix)) {
                String key = t.substring(prefix.length());
                Integer port = null;
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("^(.+)-(\\d{1,5})$").matcher(key);
                if (m.matches() && Integer.parseInt(m.group(2)) > 0 && Integer.parseInt(m.group(2)) < 65536) {
                    key = m.group(1);
                    port = Integer.parseInt(m.group(2));
                }
                String svc = SERVICE_ALIASES.getOrDefault(key.toLowerCase(Locale.ROOT), key.toUpperCase(Locale.ROOT));
                out.putIfAbsent(svc, port != null ? port : SERVICE_PORTS.get(svc));
            }
        }
        return out;
    }

    /** Filters candidate (iface, ip) pairs; the first one kept becomes the primary interface. */
    List<String[]> selectIps(List<String[]> candidates) {
        List<String[]> kept = new ArrayList<>();
        Set<String> seenIps = new LinkedHashSet<>();
        for (String[] c : candidates) {
            String ifName = c[0] == null ? "" : c[0];
            if (excludes.stream().anyMatch(pt -> pt.matcher(ifName).matches())) {
                continue;
            }
            InetAddress a = literal(c[1]);
            if (a == null || a.isLoopbackAddress() || a.isLinkLocalAddress() || a.isAnyLocalAddress()
                    || !seenIps.add(a.getHostAddress())) {
                continue;
            }
            if (!networks.isEmpty() && networks.stream().noneMatch(n -> n.contains(a))) {
                continue;
            }
            kept.add(new String[]{ifName, a.getHostAddress()});
            if (!allIps) {
                break;
            }
        }
        return kept;
    }

    // ------------------------------------------------------------------ builders

    private ImmutableRequisitionNode.Builder node(String fid, String label) {
        ImmutableRequisitionNode.Builder n = ImmutableRequisitionNode.newBuilder().setForeignId(fid).setNodeLabel(label);
        if (location != null) {
            n.setLocation(location);
        }
        if (scvAlias != null) {
            meta(n, "pve-scv-alias", scvAlias);
        }
        return n;
    }

    private static org.opennms.integration.api.v1.config.requisition.RequisitionInterface iface(
            InetAddress ip, String descr, boolean primary, List<String> services) {
        ImmutableRequisitionInterface.Builder b = ImmutableRequisitionInterface.newBuilder()
                .setIpAddress(ip)
                .setDescription(descr)
                .setSnmpPrimary(primary ? SnmpPrimaryType.PRIMARY : SnmpPrimaryType.NOT_ELIGIBLE);
        for (String s : services) {
            b.addMonitoredService(s);
        }
        return b.build();
    }

    private void addCategories(ImmutableRequisitionNode.Builder n, String... extra) {
        Set<String> all = new LinkedHashSet<>(categories);
        all.addAll(Arrays.asList(extra));
        for (String c : all) {
            n.addCategory(c);
        }
    }

    private static void meta(ImmutableRequisitionNode.Builder n, String key, String value) {
        if (value != null && !value.isEmpty()) {
            n.addMetaData(ImmutableRequisitionMetaData.newBuilder()
                    .setContext(META_CONTEXT).setKey(key).setValue(value).build());
        }
    }

    /**
     * Interfaces of the cluster node: {description, ip}, one per hypervisor. Hypervisors named in "host" come
     * first, in that order (the first one is the primary interface); the others follow in /cluster/status order.
     * Without any usable hypervisor address, the first configured host is used alone.
     */
    static List<String[]> clusterInterfaces(List<String> configured, List<Map<String, Object>> pveNodes) {
        Map<String, String> byIp = new LinkedHashMap<>();
        for (Map<String, Object> e : pveNodes) {
            String ip = Json.str(e, "ip");
            if (ip != null && !ip.isEmpty() && resolve(ip) != null) {
                byIp.putIfAbsent(resolve(ip).getHostAddress(), "pve-api-" + Json.str(e, "name"));
            }
        }
        List<String[]> out = new ArrayList<>();
        Set<String> done = new LinkedHashSet<>();
        for (String h : configured) {
            InetAddress a = resolve(h);
            if (a != null && byIp.containsKey(a.getHostAddress()) && done.add(a.getHostAddress())) {
                out.add(new String[]{byIp.get(a.getHostAddress()), a.getHostAddress()});
            }
        }
        for (Map.Entry<String, String> e : byIp.entrySet()) {
            if (done.add(e.getKey())) {
                out.add(new String[]{e.getValue(), e.getKey()});
            }
        }
        if (out.isEmpty() && !configured.isEmpty() && resolve(configured.get(0)) != null) {
            out.add(new String[]{"pve-api", resolve(configured.get(0)).getHostAddress()});
        }
        return out;
    }

    // ------------------------------------------------------------------ which services really exist

    /**
     * Proxmox-* services of the cluster, each one only when the feature exists:
     * HA resources, replication jobs, backup jobs or vzdump tasks, Ceph. API and Storage always exist;
     * Quorum only in a cluster.
     */
    private List<String> clusterServices(String fid, boolean standaloneHost) {
        List<String> s = new ArrayList<>();
        if (!addServices) {
            return s;
        }
        s.add("Proxmox-API");
        s.add("Proxmox-Guests");
        if (!standaloneHost) {
            s.add("Proxmox-Quorum");
        } else {
            skippedHealth.add(fid + ": Proxmox-Quorum (standalone node, no cluster)");
        }
        if (present(fid, "Proxmox-HA", nonEmpty("/cluster/ha/resources"), "no HA resource")) {
            s.add("Proxmox-HA");
        }
        s.add("Proxmox-Storage");
        if (present(fid, "Proxmox-Backup", hasBackups(), "no backup job and no recent vzdump task")) {
            s.add("Proxmox-Backup");
        }
        if (present(fid, "Proxmox-Replication", nonEmpty("/cluster/replication"), "no replication job")) {
            s.add("Proxmox-Replication");
        }
        Boolean cephHere = "true".equals(ceph) ? Boolean.TRUE : "false".equals(ceph) ? Boolean.FALSE : hasCeph();
        if (present(fid, ProxmoxChecks.CEPH_SERVICE, cephHere, "false".equals(ceph) ? "ceph=false" : "Ceph not installed")) {
            s.add(ProxmoxChecks.CEPH_SERVICE);
        }
        return s;
    }

    /**
     * @param exists TRUE / FALSE from the API, null when the API could not tell (error):
     *               then the service is kept only if the deployed requisition already had it
     */
    private boolean present(String fid, String service, Boolean exists, String whyNot) {
        if (Boolean.TRUE.equals(exists)) {
            return true;
        }
        if (exists == null && previousServices.getOrDefault(fid, Collections.emptySet()).contains(service)) {
            LOG.info(fid + ": cannot check " + service + " right now, keeping it");
            return true;
        }
        skippedHealth.add(fid + ": " + service + " (" + (exists == null ? "cannot be checked right now" : whyNot) + ")");
        return false;
    }

    private Boolean nonEmpty(String path) {
        try {
            return !Json.list(api.get(path)).isEmpty();
        } catch (ProxmoxException | RuntimeException e) {
            LOG.fine(path + ": " + e.getMessage());
            return null;
        }
    }

    private Boolean hasBackups() {
        Boolean jobs = nonEmpty("/cluster/backup");
        if (Boolean.TRUE.equals(jobs)) {
            return true;
        }
        try {
            for (Map<String, Object> t : Json.list(api.get("/cluster/tasks"))) {
                if ("vzdump".equals(Json.str(t, "type"))) {
                    return true;
                }
            }
            return jobs; // false, or null when the jobs could not be read
        } catch (ProxmoxException | RuntimeException e) {
            return jobs == null ? null : Boolean.FALSE.equals(jobs) ? null : jobs;
        }
    }

    private Boolean hasCeph() {
        try {
            Map<String, Object> st = Json.map(api.get("/cluster/ceph/status"));
            return st.containsKey("health");
        } catch (ProxmoxException e) {
            String m = String.valueOf(e.getMessage()).toLowerCase(Locale.ROOT);
            // "binary not installed", "not initialized", "rados_connect failed"... = no Ceph here
            return e.getStatus() >= 400 && e.getStatus() < 600 && e.getStatus() != 401 && e.getStatus() != 403
                    && (m.contains("ceph") || m.contains("rados") || m.contains("not installed") || m.contains("not initialized")
                        || e.getStatus() == 501) ? Boolean.FALSE : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private Boolean hasZfs(String node, boolean online) {
        if (!online) {
            return null; // offline node: cannot tell
        }
        return nonEmpty("/nodes/" + node + "/disks/zfs");
    }

    /** Keeps the svc-... services whose port answers (or that were already verified). */
    private void verifyTagServices(Record rec, Map<String, Object> r) {
        Map<String, Integer> declared = tagServices(rec.tags, serviceTagPrefix);
        rec.services = new ArrayList<>();
        Set<String> before = previousServices.getOrDefault(rec.fid, Collections.emptySet());
        String ip = rec.primaryIp();
        for (Map.Entry<String, Integer> d : declared.entrySet()) {
            String svc = d.getKey();
            Integer port = d.getValue();
            if (!verifyServices || before.contains(svc)) {
                rec.services.add(svc); // already verified once: a service down now must stay monitored
            } else if (port == null) {
                rec.skippedServices.add(svc + " (cannot be checked: UDP or unknown port; add the port to the tag, e.g. "
                        + serviceTagPrefix + svc.toLowerCase(Locale.ROOT) + "-8080, or let the detectors find it)");
            } else if (ip.isEmpty() || !probe.open(ip, port, serviceCheckTimeout)) {
                rec.skippedServices.add(svc + " (port " + port + " closed on " + ip + ")");
            } else {
                rec.services.add(svc);
            }
        }
        for (String sk : rec.skippedServices) {
            LOG.info(rec.fid + " (" + rec.name + "): service not added: " + sk);
        }
    }

    // ------------------------------------------------------------------ small utilities

    static List<String> csv(String s) {
        List<String> out = new ArrayList<>();
        if (s != null) {
            for (String part : s.split(",")) {
                if (!part.trim().isEmpty()) {
                    out.add(part.trim());
                }
            }
        }
        return out;
    }

    static List<String> tags(String s) {
        List<String> out = new ArrayList<>();
        if (s != null) {
            for (String t : s.split("[;,]")) {
                if (!t.trim().isEmpty()) {
                    out.add(t.trim());
                }
            }
        }
        return out;
    }

    private static boolean containsIgnoreCase(List<String> l, String v) {
        return l.stream().anyMatch(x -> x.equalsIgnoreCase(v));
    }

    static Map<String, String> kv(String s) {
        Map<String, String> m = new LinkedHashMap<>();
        for (String part : s.split(",")) {
            int eq = part.indexOf('=');
            if (eq > 0) {
                m.put(part.substring(0, eq).trim(), part.substring(eq + 1).trim());
            }
        }
        return m;
    }

    static String cidrIp(String v) {
        if (v == null || v.isEmpty() || v.equals("dhcp") || v.equals("manual") || v.equals("auto")) {
            return null;
        }
        int slash = v.indexOf('/');
        return slash >= 0 ? v.substring(0, slash) : v;
    }

    static Pattern glob(String g) {
        StringBuilder b = new StringBuilder();
        for (char c : g.toCharArray()) {
            if (c == '*') {
                b.append(".*");
            } else if (c == '?') {
                b.append('.');
            } else {
                b.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return Pattern.compile(b.toString());
    }

    /** Parses an IP literal without any DNS lookup. */
    static InetAddress literal(String ip) {
        if (ip == null || !ip.matches("[0-9a-fA-F:.]+") || (!ip.contains(".") && !ip.contains(":"))) {
            return null;
        }
        try {
            return InetAddress.getByName(ip);
        } catch (UnknownHostException e) {
            return null;
        }
    }

    /** IP literal, or a DNS name resolved once (API host). */
    static InetAddress resolve(String hostOrIp) {
        if (hostOrIp == null) {
            return null;
        }
        InetAddress a = literal(hostOrIp);
        if (a != null) {
            return a;
        }
        try {
            return InetAddress.getByName(hostOrIp);
        } catch (UnknownHostException e) {
            LOG.warning("Cannot resolve " + hostOrIp);
            return null;
        }
    }

    /** IPv4/IPv6 network in CIDR notation. */
    static final class Cidr {
        private final byte[] net;
        private final int bits;

        private Cidr(byte[] net, int bits) {
            this.net = net;
            this.bits = bits;
        }

        static Cidr parse(String s) {
            String[] parts = s.split("/");
            InetAddress a = literal(parts[0]);
            if (a == null) {
                throw new IllegalArgumentException("Invalid network: " + s);
            }
            int bits = parts.length > 1 ? Integer.parseInt(parts[1]) : a.getAddress().length * 8;
            return new Cidr(a.getAddress(), bits);
        }

        boolean contains(InetAddress a) {
            byte[] b = a.getAddress();
            if (b.length != net.length) {
                return false;
            }
            int full = bits / 8;
            int rest = bits % 8;
            for (int i = 0; i < full; i++) {
                if (b[i] != net[i]) {
                    return false;
                }
            }
            if (rest == 0) {
                return true;
            }
            int mask = (0xFF << (8 - rest)) & 0xFF;
            return (b[full] & mask) == (net[full] & mask);
        }
    }
}
