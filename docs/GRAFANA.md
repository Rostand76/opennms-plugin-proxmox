# Grafana dashboard — Proxmox VE cluster

`grafana/proxmox-cluster.json` shows the health of a Proxmox VE cluster imported by the plugin, with
the data OpenNMS already holds: no exporter, no extra database.

| Row | Panels | Data |
|---|---|---|
| Cluster health | nodes online, busiest storage, HA resources in error, failed backups, replication failures, Ceph; storage and API response time over time | measurements of the `Proxmox-*` checks on the `cluster-<name>` node |
| Virtual machines and containers | VMs, VMs running, VMs down, containers, containers running, containers down; running over time | `Proxmox-Guests` (0.6.0+) on the cluster node: every guest of the cluster, tagged or not |
| Hypervisor (one row per hypervisor) | CPU and memory, busiest ZFS pool, uptime | `Proxmox-Node` and `Proxmox-ZFS` on each `host-<node>` |
| Alarms and inventory | alarm table, imported nodes (VMs, containers, hypervisors) | OpenNMS alarms and nodes of the requisition |

The cluster node has one interface per hypervisor (0.5.0+), so each cluster measurement exists once per
hypervisor; the cluster panels show the highest value at each moment, and a hypervisor that is down is
ignored.

A panel stays empty when the cluster does not use the feature (no HA resource, no Ceph, no ZFS pool):
since 0.3.0 the plugin does not add those services, so nothing is measured.

## Requirements

- opennms-plugin-proxmox **0.4.0** or later: earlier versions computed the measurements but OpenNMS
  did not store them.
- Grafana with the [OpenNMS Plugin for Grafana](https://grafana.com/grafana/plugins/opennms-opennms-app/)
  (9.x or later), its **OpenNMS Performance** and **OpenNMS Entities** datasources pointing at your
  OpenNMS Core.

## 1. Check that the measurements are stored

The plugin's poller package stores, for each check, its response time and its measurements in
`/opt/opennms/share/rrd/response/<ip>/pve_<check>.rrd` (or in your time series storage). The location
is the `rrdRepository` setting of `/opt/opennms/etc/cm.third.opennms.proxmox.cfg`:

```properties
# default (Horizon 35+); empty = nothing stored
rrdRepository = /opt/opennms/share/rrd/response
```

On an older layout, use the directory that already holds the `icmp.rrd` files:
`ls -d /opt/opennms/share/rrd/response /var/lib/opennms/rrd/response 2>/dev/null`.

After one poll interval (5 minutes by default):

```bash
ls /opt/opennms/share/rrd/response/<cluster IP>/pve_*
# pve_api.rrd  pve_quorum.rrd  pve_storage.rrd  pve_backup.rrd ...
```

| Check | File / response time | Measurements |
|---|---|---|
| Proxmox-API | `pve_api` | — |
| Proxmox-Guests | `pve_guests` | `vms_total`, `vms_running`, `vms_down`, `lxc_total`, `lxc_running`, `lxc_down` |
| Proxmox-Quorum | `pve_quorum` | `nodes_online`, `nodes_total` |
| Proxmox-HA | `pve_ha` | `ha_services`, `ha_errors` |
| Proxmox-Storage | `pve_storage` | `storage_max_pct` |
| Proxmox-Backup | `pve_backup` | `backups_ok`, `backups_failed` |
| Proxmox-Replication | `pve_replication` | `replication_jobs`, `replication_failed` |
| Proxmox-Ceph | `pve_ceph` | `ceph_health` (0 OK, 1 WARN, 2 ERR) |
| Proxmox-Node | `pve_node` | `cpu_pct`, `mem_pct`, `uptime` (seconds) |
| Proxmox-ZFS | `pve_zfs` | `zfs_max_pct` |

They also show in the OpenNMS web UI: node page → *Resource Graphs* → *Response Time*.

OpenNMS exposes each file as **one attribute named after the file** (`pve_quorum`). The measurements are the
other data sources of that file: in a Grafana query, set *Attribute* to the file and *Sub-attribute* to the
measurement (`pve_quorum` / `nodes_online`). With the Measurements API, it is the `datasource` of the source.
An *Attribute* `nodes_online` alone returns nothing (HTTP 204).

## 2. Import the dashboard

The dashboard is published on grafana.com as
[**26305**](https://grafana.com/grafana/dashboards/26305/): Grafana → *Dashboards* → *New* → *Import* →
type `26305` → *Load*, then pick your *OpenNMS Performance* and *OpenNMS Entities* datasources.

Or from the file: Grafana → *Dashboards* → *New* → *Import* → upload `grafana/proxmox-cluster.json`, then pick your
*OpenNMS Performance* and *OpenNMS Entities* datasources when asked.
Or with the API (`/api/dashboards/import` fills in the two datasources):

```bash
curl -s -u admin -H 'Content-Type: application/json' -X POST http://<grafana>:3000/api/dashboards/import \
  -d "{\"overwrite\":true,\"dashboard\":$(cat grafana/proxmox-cluster.json),\"inputs\":[
       {\"name\":\"DS_OPENNMS_PERFORMANCE\",\"type\":\"datasource\",\"pluginId\":\"opennms-performance-datasource\",\"value\":\"<name of your performance datasource>\"},
       {\"name\":\"DS_OPENNMS_ENTITIES\",\"type\":\"datasource\",\"pluginId\":\"opennms-entity-datasource\",\"value\":\"<name of your entities datasource>\"}]}"
```

The file is in the "Export for sharing externally" format, so it can also be published on grafana.com.

## 3. Variables

| Variable | Default | Meaning |
|---|---|---|
| Performance datasource / Entities datasource | the ones picked at import | your OpenNMS datasources |
| Requisition | `Proxmox-DLA` | the foreign source of the plugin's requisition: type yours |
| Cluster | first `cluster-*` node | `nodeFilter((foreignSource == '$fs') & (foreignId like 'cluster-%'))` |
| Hypervisor | all `host-*` nodes | same filter on `host-%`; one row per hypervisor |

Test a filter in the Karaf shell: `opennms:filter "(foreignSource == 'Proxmox-DLA') & (foreignId like 'host-%')"`.

**Standalone Proxmox (no cluster):** there is no `cluster-*` node; the hypervisor carries the cluster
checks. Edit the *Cluster* variable and use `host-%` instead of `cluster-%`.

## Troubleshooting

| Symptom | Cause | Fix |
|---|---|---|
| Every performance panel says "No data" | Plugin older than 0.4.0, or `rrdRepository` empty | Install 0.4.0, wait one poll interval, check §1 |
| No `pve_*.rrd` file after 10 minutes | Wrong directory, or Pollerd cannot write there | Use the directory that holds `icmp.rrd`; check `pollerd.log` |
| The Cluster or Hypervisor list is empty | Wrong requisition name in *Requisition*, or the filter does not match | Type the foreign source exactly; test the filter with `opennms:filter` |
| Some cluster panels empty, others fine | The cluster does not use that feature (HA, Ceph, replication, ZFS) | Expected; `proxmox:inventory` lists the services left out |
| Alarm table empty | No alarm in the time range of the dashboard | Widen the time range |
