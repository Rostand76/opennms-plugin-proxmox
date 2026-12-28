package cm.third.opennms.proxmox;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.Test;
import org.opennms.integration.api.v1.config.poller.Parameter;
import org.opennms.integration.api.v1.config.poller.Service;

/** v0.4: Pollerd stores the response time and the measurements of each check (Grafana dashboard). */
public class PollerStorageTest {

    private static final Pattern RRD_NAME = Pattern.compile("[A-Za-z0-9_]{1,19}");

    static Map<String, String> params(Service s) {
        Map<String, String> m = new HashMap<>();
        for (Parameter p : s.getParameters()) {
            m.put(p.getKey(), p.getValue());
        }
        return m;
    }

    @Test
    public void everyServiceIsStored() {
        ProxmoxPollerConfiguration c = new ProxmoxPollerConfiguration(300_000, false, 85, 85, 24);
        assertEquals(ProxmoxChecks.allServices().size(), c.getPackages().get(0).getServices().size());
        for (Service s : c.getPackages().get(0).getServices()) {
            Map<String, String> p = params(s);
            assertEquals("/opt/opennms/share/rrd/response", p.get("rrd-repository"));
            String check = p.get(ProxmoxChecks.CHECK);
            assertEquals("pve_" + check, p.get("rrd-base-name"));
            assertEquals("pve_" + check, p.get("ds-name"));
            assertTrue(p.get("ds-name"), RRD_NAME.matcher(p.get("ds-name")).matches());
        }
        // empty repository = nothing stored
        ProxmoxPollerConfiguration off = new ProxmoxPollerConfiguration(300_000, false, 85, 85, 24, "");
        assertFalse(params(off.getPackages().get(0).getServices().get(0)).containsKey("rrd-repository"));
    }

    /** Every measurement name becomes an RRD data source: it must be a valid one. */
    @Test
    public void measurementNamesAreValidRrdDataSources() throws Exception {
        // Maven runs the tests from the plugin module directory
        String src = new String(Files.readAllBytes(Paths.get("src/main/java/cm/third/opennms/proxmox/ProxmoxHealth.java")));
        Matcher m = Pattern.compile("\\.with\\(\"([^\"]+)\"").matcher(src);
        int n = 0;
        while (m.find()) {
            n++;
            assertTrue("invalid RRD data source name: " + m.group(1), RRD_NAME.matcher(m.group(1)).matches());
        }
        assertTrue("no measurement found", n >= 10);
    }

    /** Horizon 37 reads plugin downtimes in the wrong unit: no period may depend on it, and nothing is deleted. */
    @Test
    public void downtimeNeverDeletesServices() {
        java.util.List<org.opennms.integration.api.v1.config.poller.Downtime> d =
                new ProxmoxPollerConfiguration(300_000, false, 85, 85, 24).getPackages().get(0).getDowntimes();
        assertEquals(1, d.size());
        assertEquals(java.time.Duration.ZERO, d.get(0).getBegin());
        assertFalse(d.get(0).getEnd().isPresent());
        assertFalse(d.get(0).getDelete().isPresent());
        assertEquals(Long.valueOf(300_000L), d.get(0).getInterval().get());
    }

    /** offline-node-down and ceph-warn-down reach the checks through the poller package (cfg file). */
    @Test
    public void quorumAndCephSettingsReachTheChecks() {
        Map<String, String> def = params(new ProxmoxPollerConfiguration(300_000, false, 85, 85, 24)
                .getPackages().get(0).getServices().get(0));
        assertEquals("true", def.get("offline-node-down"));
        assertEquals("false", def.get("ceph-warn-down"));
        Map<String, String> set = params(new ProxmoxPollerConfiguration(300_000, false, 85, 85, 24,
                "/opt/opennms/share/rrd/response", false, true).getPackages().get(0).getServices().get(0));
        assertEquals("false", set.get("offline-node-down"));
        assertEquals("true", set.get("ceph-warn-down"));
    }
}
