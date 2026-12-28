package cm.third.opennms.proxmox;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.HashMap;
import java.util.Set;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.junit.Test;
import org.opennms.integration.api.v1.config.requisition.Requisition;
import org.opennms.integration.api.v1.config.requisition.RequisitionNode;
import org.opennms.integration.api.v1.config.requisition.SnmpPrimaryType;

public class ProxmoxInventoryTest {

    private static Map<String, String> params(String... kv) {
        Map<String, String> m = new HashMap<>();
        m.put("foreign-source", "Proxmox-DLA");
        m.put("host", "10.20.4.254");
        for (int i = 0; i < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return m;
    }

    private static RequisitionNode node(Requisition r, String fid) {
        return r.getNodes().stream().filter(n -> n.getForeignId().equals(fid)).findFirst().orElse(null);
    }

    private static String ip(RequisitionNode n) {
        return n.getInterfaces().get(0).getIpAddress().getHostAddress();
    }

    private static String meta(RequisitionNode n, String key) {
        return n.getMetaData().stream().filter(m -> m.getKey().equals(key)).map(m -> m.getValue()).findFirst().orElse(null);
    }

    @Test
    public void buildsClusterHostsAndTaggedRunningGuests() throws Exception {
        ProxmoxInventory inv = new ProxmoxInventory(FakeProxmoxApi.lab(), params("location", "DLA", "scv-alias", "proxmox-dla"), null);
        Requisition r = inv.build();
        List<String> fids = r.getNodes().stream().map(RequisitionNode::getForeignId).collect(Collectors.toList());
        assertEquals(List.of("cluster-THIRD-DLA", "host-pve01", "qemu-107", "qemu-114", "lxc-200"), fids);
        assertEquals("Proxmox-DLA", r.getForeignSource());
        assertEquals(1, inv.skippedTag);   // GLPI has no tag
        assertEquals(1, inv.skippedState); // cs-mgmt01 stopped
        for (RequisitionNode n : r.getNodes()) {
            assertEquals("DLA", n.getLocation());
            assertEquals("proxmox-dla", meta(n, "pve-scv-alias"));
        }
    }

    @Test
    public void ipSourcesAndFiltering() throws Exception {
        Requisition r = new ProxmoxInventory(FakeProxmoxApi.lab(), params(), null).build();
        RequisitionNode gns3 = node(r, "qemu-107");
        assertEquals("10.20.4.95", ip(gns3));                    // lo and virbr0 ignored
        assertEquals("ens18", gns3.getInterfaces().get(0).getDescription());
        assertEquals(SnmpPrimaryType.PRIMARY, gns3.getInterfaces().get(0).getSnmpPrimary());
        assertEquals("guest-agent", meta(gns3, "pve-ip-source"));
        assertEquals("10.20.4.114", ip(node(r, "qemu-114")));      // cloud-init fallback
        assertEquals("cloud-init", meta(node(r, "qemu-114"), "pve-ip-source"));
        assertEquals("10.20.4.53", ip(node(r, "lxc-200")));
        assertTrue(gns3.getCategories().containsAll(List.of("Proxmox", "Proxmox-VM", "lab")));
        assertFalse(gns3.getCategories().contains("opennms"));
        assertEquals("8192 MB", gns3.getAssets().stream().filter(a -> a.getName().equals("ram")).findFirst().get().getValue());
    }

    @Test
    public void clusterAndHostCarryHealthServices() throws Exception {
        // every feature present on the cluster: all the services are added
        FakeProxmoxApi api = FakeProxmoxApi.lab()
                .on("/cluster/ha/resources", "[{\"sid\":\"vm:107\"}]")
                .on("/cluster/backup", "[{\"id\":\"backup-1\"}]")
                .on("/cluster/replication", "[{\"id\":\"107-0\"}]")
                .on("/cluster/ceph/status", "{\"health\":{\"status\":\"HEALTH_OK\"}}")
                .on("/nodes/pve01/disks/zfs", "[{\"name\":\"rpool\"}]");
        Requisition r = new ProxmoxInventory(api, params(), null).build();
        List<String> cluster = services(node(r, "cluster-THIRD-DLA"));
        assertTrue(cluster.toString(), cluster.containsAll(ProxmoxChecks.CLUSTER_SERVICES.keySet()));
        assertTrue(cluster.contains("Proxmox-Ceph"));
        assertEquals(List.copyOf(ProxmoxChecks.HOST_SERVICES.keySet()), services(node(r, "host-pve01")));
        assertEquals("pve01", meta(node(r, "host-pve01"), "pve-node"));
        assertTrue(node(r, "qemu-107").getInterfaces().get(0).getMonitoredServices().isEmpty());
    }

    @Test
    public void healthServicesOnlyWhenTheFeatureExists() throws Exception {
        // no HA resource, no backup job or vzdump task, no replication, no Ceph, no ZFS
        FakeProxmoxApi api = FakeProxmoxApi.lab()
                .on("/cluster/ha/resources", "[]")
                .on("/cluster/backup", "[]")
                .on("/cluster/tasks", "[{\"type\":\"qmstart\"}]")
                .on("/cluster/replication", "[]")
                .failWith("/cluster/ceph/status", 500, "binary not installed: /usr/bin/ceph-mon")
                .on("/nodes/pve01/disks/zfs", "[]");
        ProxmoxInventory inv = new ProxmoxInventory(api, params(), null);
        Requisition r = inv.build();
        assertEquals(List.of("Proxmox-API", "Proxmox-Guests", "Proxmox-Quorum", "Proxmox-Storage"), services(node(r, "cluster-THIRD-DLA")));
        assertEquals(List.of("Proxmox-Node"), services(node(r, "host-pve01")));
        assertTrue(inv.skippedHealth.toString(), inv.skippedHealth.contains("cluster-THIRD-DLA: Proxmox-HA (no HA resource)"));
        assertTrue(inv.skippedHealth.contains("cluster-THIRD-DLA: Proxmox-Ceph (Ceph not installed)"));
        assertTrue(inv.skippedHealth.contains("host-pve01: Proxmox-ZFS (no ZFS pool)"));

        // backups made without a job (vzdump task in the log) still count
        Requisition r2 = new ProxmoxInventory(api.on("/cluster/tasks", "[{\"type\":\"vzdump\"}]"), params(), null).build();
        assertTrue(services(node(r2, "cluster-THIRD-DLA")).contains("Proxmox-Backup"));
        // ceph=false never adds it, ceph=true always does
        Requisition r3 = new ProxmoxInventory(api, params("ceph", "true"), null).build();
        assertTrue(services(node(r3, "cluster-THIRD-DLA")).contains("Proxmox-Ceph"));
    }

    @Test
    public void apiErrorKeepsTheServicesAlreadyDeployed() throws Exception {
        // HA status cannot be read right now (500): keep the service only if it was there before
        FakeProxmoxApi api = FakeProxmoxApi.lab().fail("/cluster/ha/resources", 500).fail("/nodes/pve01/disks/zfs", 500);
        Requisition fresh = new ProxmoxInventory(api, params(), null).build();
        assertFalse(services(node(fresh, "cluster-THIRD-DLA")).contains("Proxmox-HA"));
        Map<String, Set<String>> before = Map.of("cluster-THIRD-DLA", Set.of("Proxmox-HA"), "host-pve01", Set.of("Proxmox-ZFS"));
        Requisition kept = new ProxmoxInventory(api, params(), null).withPreviousServices(before).build();
        assertTrue(services(node(kept, "cluster-THIRD-DLA")).contains("Proxmox-HA"));
        assertTrue(services(node(kept, "host-pve01")).contains("Proxmox-ZFS"));
    }

    static List<String> services(RequisitionNode n) {
        return n.getInterfaces().get(0).getMonitoredServices().stream().map(x -> x.getName()).collect(Collectors.toList());
    }

    @Test
    public void standaloneHostCarriesClusterServices() throws Exception {
        FakeProxmoxApi api = FakeProxmoxApi.lab()
                .on("/cluster/status", "[{\"type\":\"node\",\"name\":\"pve01\",\"ip\":\"10.20.4.254\",\"online\":1}]");
        ProxmoxInventory inv = new ProxmoxInventory(api, params(), null);
        Requisition r = inv.build();
        assertNull(node(r, "cluster-THIRD-DLA"));
        List<String> host = services(node(r, "host-pve01"));
        assertTrue(host.toString(), host.contains("Proxmox-API") && host.contains("Proxmox-Node") && host.contains("Proxmox-Storage"));
        assertFalse(host.contains("Proxmox-Quorum")); // no quorum without a cluster
        assertTrue(inv.skippedHealth.contains("host-pve01: Proxmox-Quorum (standalone node, no cluster)"));
    }

    @Test
    public void networksTagAndOptions() throws Exception {
        Requisition r = new ProxmoxInventory(FakeProxmoxApi.lab(),
                params("networks", "192.168.0.0/16", "include-hosts", "false", "cluster-node", "false"), null).build();
        assertTrue(r.getNodes().isEmpty());

        r = new ProxmoxInventory(FakeProxmoxApi.lab().on("/nodes/pve01/qemu/104/config", "{\"ipconfig0\":\"ip=10.20.4.104/24\"}"),
                params("require-tag", "", "only-running", "false", "include-lxc", "false"), null).build();
        assertTrue(node(r, "qemu-104") != null);
        assertNull(node(r, "lxc-200"));
        assertNull(node(r, "qemu-9000")); // templates never imported
    }

    @Test
    public void lastKnownIpKeepsVmWhenAgentLosesIt() throws Exception {
        FakeProxmoxApi api = FakeProxmoxApi.lab().on("/nodes/pve01/qemu/107/agent/network-get-interfaces",
                "{\"result\":[{\"name\":\"lo\",\"ip-addresses\":[{\"ip-address\":\"127.0.0.1\",\"ip-address-type\":\"ipv4\"}]}]}")
                .on("/nodes/pve01/qemu/107/config", "{}");
        Map<String, String> prev = Map.of("qemu-107", "10.20.4.95");
        ProxmoxInventory inv = new ProxmoxInventory(api, params(), prev);
        Requisition r = inv.build();
        assertEquals("10.20.4.95", ip(node(r, "qemu-107")));
        assertEquals("cache", meta(node(r, "qemu-107"), "pve-ip-source"));
        assertEquals(1, inv.fromCache);

        inv = new ProxmoxInventory(api, params(), null);
        r = inv.build();
        assertNull(node(r, "qemu-107"));
        assertEquals(1, inv.noIp);
    }

    @Test
    public void cidrMatching() {
        assertTrue(ProxmoxInventory.Cidr.parse("10.20.0.0/16").contains(ProxmoxInventory.literal("10.20.4.95")));
        assertFalse(ProxmoxInventory.Cidr.parse("10.20.0.0/16").contains(ProxmoxInventory.literal("10.21.0.1")));
        assertTrue(ProxmoxInventory.Cidr.parse("10.20.4.0/25").contains(ProxmoxInventory.literal("10.20.4.127")));
        assertFalse(ProxmoxInventory.Cidr.parse("10.20.4.0/25").contains(ProxmoxInventory.literal("10.20.4.128")));
        assertTrue(ProxmoxInventory.Cidr.parse("2001:db8::/32").contains(ProxmoxInventory.literal("2001:db8::1")));
        assertFalse(ProxmoxInventory.Cidr.parse("2001:db8::/32").contains(ProxmoxInventory.literal("10.0.0.1")));
        assertNull(ProxmoxInventory.literal("pve01.example.org"));
    }
}
