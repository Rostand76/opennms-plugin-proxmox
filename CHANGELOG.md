# Changelog

## Unreleased

- Moved to its own repository (`opennms-plugin-proxmox`), with its history. The Python script stays in
  [opennms-proxmox](https://github.com/Rostand76/opennms-proxmox).
- Release tags are now `vX.Y.Z` (were `plugin-vX.Y.Z`).

### Fixed
- Grafana: the alarms panel is now a standard table fed by the OpenNMS Entities datasource. The
  plugin's alarm table panel failed with `Cannot read properties of undefined (reading 'alarmTableAlarms')`.
- Grafana: the measurements are read as sub-attributes of their check file (`pve_quorum` / `nodes_online`).
  As plain attributes they returned HTTP 204 and every panel but the API one showed "No data".
- Grafana: hypervisor panels keep one series per measurement, with its short name (no empty duplicate), and
  the panels of features the cluster does not use say so ("no backup job", "not used"...) instead of "No data".
- Grafana: CPU (blue) and memory (purple) keep the same color on every hypervisor.
- Grafana: the alarm and node tables keep only the useful columns.

## 0.6.0 - 2026-12-28
- New service `Proxmox-Guests` on the cluster node (always added, never Down): counts the VMs and LXC
  containers of the whole cluster, templates excluded, tagged or not. Stored as `vms_total`, `vms_running`,
  `vms_down`, `lxc_total`, `lxc_running`, `lxc_down` in `pve_guests` ("down" = not running).
- Grafana: new "Virtual machines and containers" row with these six counts and their history.
- Run an import after the upgrade to add the service.
- Grafana: the VM and container counts are shown without decimals (RRD averaging gives values such as
  0.100 for the first, partial interval).
- Grafana: the dashboard is in the "Export for sharing externally" format (`__inputs`): the import asks for
  the two OpenNMS datasources, and grafana.com accepts it.
- Grafana: published on grafana.com as dashboard 26305 (Import → `26305`).

## 0.5.2 - 2026-12-28
- Pollerd no longer deletes `Proxmox-*` services that are down. Horizon 37 maps the begin/end of a plugin's
  downtime periods with `Duration.getSeconds()` while Pollerd reads milliseconds, so "delete after 5 days"
  became "delete after 7 min 12 s". The package now has one period from the first failure, at the normal
  interval, with no deletion: the requisition alone decides which services exist.
- `offlineNodeDown` and `cephWarnDown` settings in `cm.third.opennms.proxmox.cfg`: before, `offline-node-down`
  and `ceph-warn-down` could not reach the checks (they run in Pollerd, not at import time).
- Docs: an upgrade always ends with an import.

## 0.5.1 - 2026-12-28
- `Proxmox-Storage` skips the storages of offline nodes (`pv01/local unknown`): that node is already reported by
  `Proxmox-Quorum` and `Proxmox-Node`. A shared storage is judged through the online nodes.
- Docs: `opennms:poll -P proxmox` does not work (plugin package); read the outage reason in the database instead.

## 0.5.0 - 2026-12-28
The cluster node no longer goes down with one hypervisor.
- `cluster-<name>` gets one interface per hypervisor, each with the cluster checks. Before, it had only the
  first host's address: when that hypervisor stopped, ICMP went down and Pollerd declared every cluster check
  lost, reporting the whole cluster down while the other nodes kept quorum.
- Hypervisors named in `host` come first; addresses that are not hypervisors of the cluster get no interface.
- Grafana dashboard: the cluster panels keep the highest value across the hypervisors.

## 0.4.0 - 2026-12-27
Grafana dashboard.
- The poller package stores the response time and the measurements of every check (`rrdRepository` setting, default `/opt/opennms/share/rrd/response`): `<ip>/pve_<check>.rrd`. Before, they were computed but not stored.
- Measurements renamed to valid RRD data source names: `nodes_online`, `storage_max_pct`, `cpu_pct`… (were `nodes-online`…).
- `grafana/proxmox-cluster.json`: cluster health, one row per hypervisor, alarms and imported nodes, on the OpenNMS Plugin for Grafana (Performance + Entities datasources). See `docs/GRAFANA.md`.

## 0.3.0 - 2026-12-27
Only services that really exist are added.
- `Proxmox-HA`, `-Backup`, `-Replication`, `-Ceph` and `-ZFS` only when the cluster uses the feature (HA resources, backup jobs or vzdump tasks, replication jobs, Ceph status, ZFS pools); `Proxmox-Quorum` only in a cluster. `ceph` now defaults to `auto`.
- Services declared with `svc-…` tags are checked with a TCP connection from the Core/Minion before being added (`verify-services`, `service-check-timeout`); `svc-<name>-<port>` for a non-default port.
- A service already in the deployed requisition is kept when it cannot be checked (API error) or is down, so a temporary failure never removes a service or its history.
- `proxmox:inventory` lists the services left out and why (`skipped_services` column in CSV/JSON).

## 0.2.0 - 2026-12-22
Same discovery as the script v1.1.0, natively in OpenNMS.
- Failover between cluster nodes: `host` accepts a list; the hypervisors of the deployed requisition are added as entry points (`discover-nodes`); failover on network errors only (`timeout`). The monitors fail over too, through the new `requisition:pve-api-hosts` metadata.
- OS discovery (guest agent, then `ostype`): `operatingSystem` asset, `Linux`/`Windows` category, `pve-hostname` metadata (`discover-os`, `os-categories`). Hypervisors get `operatingSystem = Proxmox VE`.
- Services declared with Proxmox `svc-…` tags (`service-tag-prefix`); these tags are no longer turned into categories.
- `pve-agent` metadata (`ok`, `disabled`, `not responding`, `insufficient rights`).
- `proxmox:inventory` Karaf command (table, CSV, JSON): every VM/CT with the import decision and its reason.
- Documentation in English: `docs/USER-GUIDE.md`, `docs/TROUBLESHOOTING.md`, `docs/REFERENCE.md`.

## 0.1.1 - 2026-12-16
Fixes from the first real test (Horizon 37, Proxmox VE 8.4).
- SCV: plugins only read aliases prefixed with `_oia_`; explicit error message with the command to type.
- Storage monitor: no visible storage = Down (missing `Datastore.Audit` privilege) instead of a false Up at 0 %.
- Build: a single `.kar` (`opennms-proxmox-plugin-x.y.z.kar`).
- CI: plugin workflow runs on branch pushes.
- Plugin documentation grouped in `opennms-plugin/docs/`.

## 0.1.0 - 2026-12-16
- Native OpenNMS plugin (`opennms-plugin/`, OIA 2.0.1, Horizon 37): `requisition://proxmox` provider, runs on Minion, token read from the SCV.
- Safeguards in the plugin: an API error, an empty result or a sudden drop fail the import instead of deleting nodes; last known IP taken from the deployed requisition.
- Health monitors: Proxmox-API, -Quorum, -HA, -Storage, -Backup, -Replication, -Ceph, -Node, -ZFS, with their built-in poller package.
- `pve-create-token.sh`: `Datastore.Audit` privilege added (storage monitor).
- CI: `.kar` build on GitHub Actions and GitLab CI.
