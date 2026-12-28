# opennms-plugin-proxmox — native OpenNMS plugin for Proxmox VE (v0.6.0)

![opennms-plugin-proxmox: native OpenNMS plugin for Proxmox VE](docs/images/opennms-plugin-proxmox-social.png)

Java plugin for OpenNMS Horizon 37 (OpenNMS Integration API 2.0.1):

- **`requisition://proxmox`**: automatic import of Proxmox VE virtual machines, LXC containers
  and hypervisor nodes, scheduled by Provisiond, running on the Core or on a Minion;
- **health monitors**: `Proxmox-API`, `-Guests` (VM and container counts), `-Quorum`, `-HA`, `-Storage`, `-Backup`, `-Replication`,
  `-Ceph`, `-Node`, `-ZFS`, shipped with their own poller package, each added **only when the cluster
  really uses the feature**;
- **cluster discovery**: failover between the cluster nodes for the import and the monitors;
- **OS and service discovery**: `operatingSystem` asset, `Linux`/`Windows` categories, services declared
  with Proxmox tags `svc-…`, added only if their port answers;
- **`proxmox:inventory`** Karaf command: every VM/CT with the import decision and its reason;
- **Grafana dashboard**, published on grafana.com as
  [**26305**](https://grafana.com/grafana/dashboards/26305/) (import it by its ID) and in
  [grafana/proxmox-cluster.json](grafana/proxmox-cluster.json): quorum, storage, HA, backups, replication,
  Ceph, VM and container counts, CPU/RAM and ZFS of each hypervisor, alarms and imported nodes;
- the Proxmox API token is stored in the OpenNMS Secure Credentials Vault (SCV).

> Looking for a script instead of a plugin (cron/systemd, no Java)? See
> [opennms-proxmox](https://github.com/Rostand76/opennms-proxmox), the Python tool this plugin grew out of.
> Both use the same foreign IDs (`qemu-<vmid>`, `host-<node>`), so you can move from one to the other
> without losing the nodes' history.

## Script or native plugin?

The same project exists in two forms. Both import the same VMs, containers and hypervisors with the
same foreign IDs, so you can switch from one to the other without losing the nodes' history, but use
only one of them for a given cluster.

| | Python script ([opennms-proxmox](https://github.com/Rostand76/opennms-proxmox)) | Native plugin (this repository) |
|---|---|---|
| What it is | Standalone script next to OpenNMS | Java plugin inside OpenNMS (Integration API) |
| Scheduling | systemd timer or cron | Provisiond (`requisition://proxmox`, `cron-schedule`) |
| Installation | `install.sh`, Python 3 | `.kar` dropped in `deploy/`, `feature:install` |
| Remote sites | the script must reach every Proxmox cluster | runs on the **Minion** of the site (`location=`) |
| API token | in clear text in an `.ini` file | in the OpenNMS **Secure Credentials Vault** |
| Import of VMs / LXC / hypervisors | ✅ | ✅ |
| Failover between cluster nodes | ✅ import | ✅ import **and** monitors |
| OS discovery, `svc-…` services | ✅ declared as tagged | ✅ **checked** (TCP) before being added |
| Inventory report | `--inventory` | `proxmox:inventory` in the Karaf shell |
| Grafana dashboard | ❌ | ✅ from the data OpenNMS stores (no exporter) |
| Cluster health monitoring | ❌ | ✅ quorum, HA, storage, backups, replication, Ceph, nodes, ZFS |
| Only services that exist | — | ✅ added only when the cluster uses the feature |
| Safeguards (empty result, sudden drop) | ✅ | ✅ |
| Best for | quick start, no Java, a single site | production, several sites, health monitoring |

### What the native plugin adds

- **Health of the cluster, not only of the VMs.** Ten monitors count the VMs and containers and watch what a ping cannot see: lost
  quorum, HA resources in error, full or unavailable storage, failed backups, broken replication, Ceph
  health, offline hypervisors and degraded ZFS pools. They come with their own poller package: no edit
  of `poller-configuration.xml`.
- **Only real services.** `Proxmox-HA`, `-Backup`, `-Replication`, `-Ceph` and `-ZFS` are added only
  when the cluster uses the feature, and a `svc-https` tag becomes a service only if port 443 answers.
  No service stays Down forever for something you do not have.
- **Remote sites through the Minion.** With `location=<site>`, the API is read and the nodes are polled
  from the Minion of the site: no network path is needed from the Core to every Proxmox cluster.
- **No secret in a file.** The API token lives in the OpenNMS Secure Credentials Vault; the
  requisition and the poller configuration only carry its alias.
- **Fully managed by OpenNMS.** Imports follow the Provisiond schedule, show up in OpenNMS events and
  can be tested in the Karaf shell (`show-import`, `poll`, `proxmox:inventory`); there is no timer,
  cron job or Python runtime to maintain beside OpenNMS.
- **Resilient monitors.** Each health check knows every node of the cluster: if the node it targets
  goes down, it asks another one instead of reporting a false API outage.

## Documentation

| Document | Content |
|---|---|
| [docs/USER-GUIDE.md](docs/USER-GUIDE.md) | Step-by-step installation and production rollout |
| [docs/REFERENCE.md](docs/REFERENCE.md) | Parameters, discovery, monitors, settings, limitations |
| [docs/TROUBLESHOOTING.md](docs/TROUBLESHOOTING.md) | Symptoms, causes and fixes |
| [docs/GRAFANA.md](docs/GRAFANA.md) | Grafana dashboard: stored measurements, import, variables |

## Quick start

```bash
# Proxmox: read-only token + tag the guests to monitor
scripts/pve-create-token.sh
scripts/pve-tag-vms.sh 101 102

# OpenNMS Core
cp opennms-proxmox-plugin-0.6.0.kar /opt/opennms/deploy/
echo "verifyTls = false" > /opt/opennms/etc/cm.third.opennms.proxmox.cfg   # self-signed Proxmox certificate
ssh -p 8101 admin@localhost
```

```
feature:install opennms-plugins-proxmox
opennms:scv-set _oia_proxmox "opennms@pve!import" <TOKEN_SECRET>
proxmox:inventory "host=<PVE_HOST>&scv-alias=proxmox&verify-tls=false"
opennms:show-import -x proxmox foreign-source=Proxmox host=<PVE_HOST> scv-alias=proxmox verify-tls=false
```

The SCV alias **must** start with `_oia_` (plugins can only read such aliases); elsewhere use it
without the prefix (`scv-alias=proxmox`). Then schedule the import in
`provisiond-configuration.xml`, see [docs/REFERENCE.md](docs/REFERENCE.md).

## Build

```bash
mvn -B verify
ls assembly/kar/target/opennms-proxmox-plugin-*.kar
```

CI (GitHub Actions and GitLab CI) builds and tests the `.kar` on every push; tags `vX.Y.Z` attach it to a GitHub release.

## Layout

```
plugin/           Java code (OSGi bundle) and tests
karaf-features/   Karaf feature "opennms-plugins-proxmox"
assembly/kar/     .kar archive to drop into $OPENNMS_HOME/deploy
docs/             plugin documentation
grafana/          Grafana dashboard (OpenNMS Plugin for Grafana)
scripts/          Proxmox helpers: read-only API token, tagging of the guests
docs/images/      banner (GitHub social preview) and avatar (GitLab project)
```

## License

MIT, see [LICENSE](LICENSE).
