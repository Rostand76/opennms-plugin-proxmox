package cm.third.opennms.proxmox;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;

import org.opennms.integration.api.v1.requisition.RequisitionRequest;

/**
 * Everything needed to build the requisition, possibly on a Minion:
 * the URL parameters (credentials already resolved from the SCV on the Core),
 * the last known IPs and the previous node count (for the removal safeguard).
 */
public class ProxmoxRequisitionRequest implements RequisitionRequest {

    private static final String PREV = "prev-ip.";
    private static final String PREV_SVC = "prev-svc.";
    static final String PREVIOUS_COUNT = "previous-node-count";

    private final Map<String, String> parameters;
    private final Map<String, String> previousIps;
    private final Map<String, Set<String>> previousServices;

    public ProxmoxRequisitionRequest(Map<String, String> parameters, Map<String, String> previousIps) {
        this(parameters, previousIps, Collections.emptyMap());
    }

    public ProxmoxRequisitionRequest(Map<String, String> parameters, Map<String, String> previousIps,
                                     Map<String, Set<String>> previousServices) {
        this.parameters = Collections.unmodifiableMap(new TreeMap<>(parameters));
        this.previousIps = Collections.unmodifiableMap(new TreeMap<>(previousIps));
        this.previousServices = Collections.unmodifiableMap(new TreeMap<>(previousServices));
    }

    /** Services of each node in the deployed requisition (by foreign ID). */
    public Map<String, Set<String>> getPreviousServices() {
        return previousServices;
    }

    public Map<String, String> getParameters() {
        return parameters;
    }

    public Map<String, String> getPreviousIps() {
        return previousIps;
    }

    public byte[] marshal() {
        Properties props = new Properties();
        parameters.forEach(props::setProperty);
        previousIps.forEach((k, v) -> props.setProperty(PREV + k, v));
        previousServices.forEach((k, v) -> props.setProperty(PREV_SVC + k, String.join(",", v)));
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            props.store(out, null);
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static ProxmoxRequisitionRequest unmarshal(byte[] bytes) {
        Properties props = new Properties();
        try {
            props.load(new ByteArrayInputStream(bytes));
        } catch (IOException e) {
            throw new IllegalArgumentException(e);
        }
        Map<String, String> params = new TreeMap<>();
        Map<String, String> prev = new TreeMap<>();
        Map<String, Set<String>> prevSvc = new TreeMap<>();
        for (String k : props.stringPropertyNames()) {
            if (k.startsWith(PREV_SVC)) {
                Set<String> v = new LinkedHashSet<>();
                for (String x : props.getProperty(k).split(",")) {
                    if (!x.isEmpty()) {
                        v.add(x);
                    }
                }
                prevSvc.put(k.substring(PREV_SVC.length()), v);
            } else if (k.startsWith(PREV)) {
                prev.put(k.substring(PREV.length()), props.getProperty(k));
            } else {
                params.put(k, props.getProperty(k));
            }
        }
        return new ProxmoxRequisitionRequest(params, prev, prevSvc);
    }

    @Override
    public String toString() {
        return "ProxmoxRequisitionRequest[foreign-source=" + parameters.get("foreign-source")
                + ", host=" + parameters.get(ProxmoxSettings.HOST) + "]";
    }
}
