package cm.third.opennms.proxmox;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.opennms.integration.api.v1.config.poller.AddressRange;
import org.opennms.integration.api.v1.config.poller.Downtime;
import org.opennms.integration.api.v1.config.poller.Monitor;
import org.opennms.integration.api.v1.config.poller.Package;
import org.opennms.integration.api.v1.config.poller.Parameter;
import org.opennms.integration.api.v1.config.poller.PollerConfigurationExtension;
import org.opennms.integration.api.v1.config.poller.Rrd;
import org.opennms.integration.api.v1.config.poller.Service;

/**
 * Ships the "proxmox" poller package: every Proxmox-* service added by the requisition provider
 * is polled by {@link ProxmoxMonitor} without editing poller-configuration.xml.
 * Settings come from $OPENNMS_HOME/etc/cm.third.opennms.proxmox.cfg.
 */
public class ProxmoxPollerConfiguration implements PollerConfigurationExtension {

    /**
     * One downtime period from the first failure on, polled at the normal interval, and NO deletion.
     *
     * Horizon 37 maps the begin/end of a plugin's downtimes with Duration.getSeconds() while Pollerd reads them
     * as milliseconds (PollerConfExtensionManager.map): "delete after 5 days" became "delete after 7 min 12 s",
     * and Pollerd deleted every Proxmox-* service down for a few minutes. A single period starting at 0 reads
     * the same in both units, and the services belong to the requisition: an import decides which ones exist.
     */
    static final List<Downtime> DOWNTIMES = Collections.singletonList(downtime(0, null, 300_000L, null));

    /** Default response-time repository of Horizon 35+ (installed in /opt/opennms). */
    public static final String DEFAULT_RRD_REPOSITORY = "/opt/opennms/share/rrd/response";

    private final long intervalMs;
    private final List<Parameter> common;
    private final String rrdRepository;

    public ProxmoxPollerConfiguration(long intervalMs, boolean verifyTls, double storageThreshold,
                                      double zfsThreshold, double backupWindowHours) {
        this(intervalMs, verifyTls, storageThreshold, zfsThreshold, backupWindowHours, DEFAULT_RRD_REPOSITORY);
    }

    /**
     * @param rrdRepository where Pollerd stores the response time and the measurements of each check
     *                      (empty = nothing stored)
     */
    public ProxmoxPollerConfiguration(long intervalMs, boolean verifyTls, double storageThreshold,
                                      double zfsThreshold, double backupWindowHours, String rrdRepository) {
        this(intervalMs, verifyTls, storageThreshold, zfsThreshold, backupWindowHours, rrdRepository, true, false);
    }

    /**
     * @param offlineNodeDown Proxmox-Quorum goes Down when a node is offline even if the cluster keeps quorum
     * @param cephWarnDown    Proxmox-Ceph goes Down on HEALTH_WARN (not only HEALTH_ERR)
     */
    public ProxmoxPollerConfiguration(long intervalMs, boolean verifyTls, double storageThreshold,
                                      double zfsThreshold, double backupWindowHours, String rrdRepository,
                                      boolean offlineNodeDown, boolean cephWarnDown) {
        this.intervalMs = intervalMs;
        this.rrdRepository = rrdRepository == null ? "" : rrdRepository.trim();
        this.common = Arrays.asList(
                param(ProxmoxSettings.VERIFY_TLS, String.valueOf(verifyTls)),
                param("storage-threshold", String.valueOf(storageThreshold)),
                param("zfs-threshold", String.valueOf(zfsThreshold)),
                param("backup-window-hours", String.valueOf(backupWindowHours)),
                param("offline-node-down", String.valueOf(offlineNodeDown)),
                param("ceph-warn-down", String.valueOf(cephWarnDown)));
    }

    @Override
    public List<Package> getPackages() {
        List<Service> services = new ArrayList<>();
        for (Map.Entry<String, String> e : ProxmoxChecks.allServices().entrySet()) {
            List<Parameter> params = new ArrayList<>(common);
            params.add(param(ProxmoxChecks.CHECK, e.getValue()));
            if (!rrdRepository.isEmpty()) {
                // response/<ip>/pve_<check>.rrd: response time as pve_<check>, plus every measurement of the check
                params.add(param("rrd-repository", rrdRepository));
                params.add(param("rrd-base-name", dsName(e.getValue())));
                params.add(param("ds-name", dsName(e.getValue())));
            }
            services.add(service(e.getKey(), intervalMs, params));
        }
        return Collections.singletonList(new Package() {
            @Override public String getName() { return "proxmox"; }
            @Override public String getFilter() { return "IPADDR != '0.0.0.0'"; }
            @Override public List<String> getSpecifics() { return Collections.emptyList(); }
            @Override public List<AddressRange> getIncludeRanges() {
                return Arrays.asList(range("1.1.1.1", "254.254.254.254"),
                        range("::1", "ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff"));
            }
            @Override public List<AddressRange> getExcludeRanges() { return Collections.emptyList(); }
            @Override public Rrd getRrd() {
                return new Rrd() {
                    @Override public int getStep() { return 300; }
                    @Override public List<String> getRras() {
                        return Arrays.asList("RRA:AVERAGE:0.5:1:2016", "RRA:AVERAGE:0.5:12:1488",
                                "RRA:AVERAGE:0.5:288:366", "RRA:MAX:0.5:288:366", "RRA:MIN:0.5:288:366");
                    }
                };
            }
            @Override public List<Service> getServices() { return services; }
            @Override public List<String> getOutageCalendars() { return Collections.emptyList(); }
            @Override public List<Downtime> getDowntimes() {
                return DOWNTIMES;
            }
        });
    }

    @Override
    public List<Monitor> getMonitors() {
        List<Monitor> monitors = new ArrayList<>();
        for (String name : ProxmoxChecks.allServices().keySet()) {
            monitors.add(new Monitor() {
                @Override public String getService() { return name; }
                @Override public String getClassName() { return ProxmoxMonitor.class.getCanonicalName(); }
                @Override public List<Parameter> getParameters() { return Collections.emptyList(); }
            });
        }
        return monitors;
    }

    /** RRD file and response-time data source of a check: "pve_quorum", "pve_storage"... */
    public static String dsName(String check) {
        return "pve_" + check;
    }

    // ------------------------------------------------------------------ small model implementations

    static Parameter param(String k, String v) {
        return new Parameter() {
            @Override public String getKey() { return k; }
            @Override public String getValue() { return v; }
        };
    }

    private static Service service(String name, long interval, List<Parameter> params) {
        return new Service() {
            @Override public String getName() { return name; }
            @Override public long getInterval() { return interval; }
            @Override public List<Parameter> getParameters() { return params; }
        };
    }

    private static AddressRange range(String begin, String end) {
        return new AddressRange() {
            @Override public String getBegin() { return begin; }
            @Override public String getEnd() { return end; }
        };
    }

    private static Downtime downtime(long beginMs, Long endMs, Long intervalMs, Downtime.DeletingMode delete) {
        return new Downtime() {
            @Override public Duration getBegin() { return Duration.ofMillis(beginMs); }
            @Override public Optional<Duration> getEnd() {
                return endMs == null ? Optional.empty() : Optional.of(Duration.ofMillis(endMs));
            }
            @Override public Optional<DeletingMode> getDelete() { return Optional.ofNullable(delete); }
            @Override public Optional<Long> getInterval() { return Optional.ofNullable(intervalMs); }
        };
    }
}
