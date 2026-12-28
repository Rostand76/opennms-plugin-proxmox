"""Builds grafana/proxmox-cluster.json (OpenNMS Plugin for Grafana: Performance + Entities datasources).

Usage: python3 grafana/make_dashboard.py grafana/proxmox-cluster.json
"""
import json, sys

PERF = {"type": "opennms-performance-datasource", "uid": "${ds_perf}"}
ENT = {"type": "opennms-entity-datasource", "uid": "${ds_entity}"}
_id = [0]

def nid():
    _id[0] += 1
    return _id[0]

# Pollerd writes one RRD file per check, response/<ip>/pve_<check>.rrd, holding the response time (data source
# pve_<check>) and every measurement of the check. OpenNMS exposes each file as ONE attribute named after the
# file; the other data sources of the file are read with the "sub-attribute" (datasource of the Measurements API).
FILE_OF = {
    "vms_total": "guests", "vms_running": "guests", "vms_down": "guests",
    "lxc_total": "guests", "lxc_running": "guests", "lxc_down": "guests",
    "nodes_online": "quorum", "nodes_total": "quorum",
    "ha_errors": "ha", "ha_services": "ha",
    "storage_max_pct": "storage",
    "backups_ok": "backup", "backups_failed": "backup",
    "replication_jobs": "replication", "replication_failed": "replication",
    "ceph_health": "ceph",
    "cpu_pct": "node", "mem_pct": "node", "uptime": "node",
    "zfs_max_pct": "zfs",
}

def perf(ref, node, measure, label, resource="responseTime[*]"):
    if measure.startswith("pve_"):
        attr, sub = measure, ""
    else:
        attr, sub = "pve_" + FILE_OF[measure], measure
    return {"refId": ref, "datasource": PERF,
            "performanceType": {"label": "Attribute", "value": 1},
            "attribute": {"node": {"id": node, "label": node},
                          "resource": {"id": resource, "label": resource},
                          "attribute": {"name": attr, "label": attr},
                          "subAttribute": sub,
                          "aggregation": {"label": "AVERAGE"},
                          "label": label}}

def entity(kind, attribute, ref="A"):
    return {"refId": ref, "datasource": ENT, "selectType": {"label": kind},
            "filter": {"limit": 1000, "orderBy": [],
                       "clauses": [{"restriction": {"attribute": attribute, "comparator": {"id": 1, "label": "EQ"},
                                                    "value": "$fs"},
                                    "operator": {"id": 1, "label": "AND"}}]}}

def combine(alias):
    """The cluster node has one interface per hypervisor: one series each. Keep the highest value of each moment
    (a hypervisor that is down has no value and is ignored)."""
    return [{"id": "joinByField", "options": {"mode": "outer"}},
            {"id": "calculateField", "options": {"mode": "reduceRow", "reduce": {"reducer": "max"},
                                                 "replaceFields": True, "alias": alias}}]

def tidy():
    """With a sub-attribute, the plugin returns the values in a series named
    "<label>-node[...].responseTime[<ip>]-pve_<check>", next to an empty series named "<label>".
    Keep the series with values and give it back its label."""
    return [{"id": "joinByField", "options": {"mode": "outer"}},
            {"id": "filterFieldsByName", "options": {"include": {"pattern": "^(Time|.*-node\\[.*)$"}}},
            {"id": "renameByRegex", "options": {"regex": "^(.*?)-node\\[.*$", "renamePattern": "$1"}}]

def thresholds(*steps):
    s = [{"color": "green", "value": None}]
    for color, v in steps:
        s.append({"color": color, "value": v})
    return {"mode": "absolute", "steps": s}

def stat(title, targets, pos, unit="none", th=None, mappings=None, desc="", decimals=None, cluster=False,
         novalue=None):
    d = {"defaults": {"unit": unit, "thresholds": th or thresholds(), "mappings": mappings or [],
                      "color": {"mode": "thresholds"}}, "overrides": []}
    if novalue:
        d["defaults"]["noValue"] = novalue
    if decimals is not None:
        d["defaults"]["decimals"] = decimals
    return {"id": nid(), "type": "stat", "title": title, "description": desc, "datasource": PERF,
            "gridPos": pos, "targets": targets, "fieldConfig": d,
            "transformations": combine(title) if cluster else tidy(),
            "options": {"reduceOptions": {"calcs": ["lastNotNull"], "fields": "", "values": False},
                        "colorMode": "background", "graphMode": "none", "textMode": "value_and_name",
                        "justifyMode": "center", "orientation": "auto"}}

def series(title, targets, pos, unit="none", th=None, maxv=None, desc="", cluster=False, novalue=None):
    d = {"defaults": {"unit": unit, "custom": {"lineWidth": 2, "fillOpacity": 10, "spanNulls": True,
                                               "thresholdsStyle": {"mode": "line" if th else "off"}},
                      "thresholds": th or thresholds(), "color": {"mode": "palette-classic"}}, "overrides": []}
    if novalue:
        d["defaults"]["noValue"] = novalue
    if maxv is not None:
        d["defaults"]["max"] = maxv
        d["defaults"]["min"] = 0
    return {"id": nid(), "type": "timeseries", "title": title, "description": desc, "datasource": PERF,
            "gridPos": pos, "targets": targets, "fieldConfig": d,
            "transformations": combine(targets[0]["attribute"]["label"]) if cluster else tidy(),
            "options": {"legend": {"displayMode": "list", "placement": "bottom", "showLegend": True},
                        "tooltip": {"mode": "multi", "sort": "none"}}}

def fixed_colors(panel, colors):
    """Same color for a measurement on every hypervisor (the order of the series varies from one to the next)."""
    panel["fieldConfig"]["overrides"] = [
        {"matcher": {"id": "byName", "options": name},
         "properties": [{"id": "color", "value": {"mode": "fixed", "fixedColor": color}}]}
        for name, color in colors.items()]
    return panel

def row(title, y, repeat=None):
    r = {"id": nid(), "type": "row", "title": title, "collapsed": False, "gridPos": {"h": 1, "w": 24, "x": 0, "y": y},
         "panels": []}
    if repeat:
        r["repeat"] = repeat
    return r

def P(x, y, w, h):
    return {"x": x, "y": y, "w": w, "h": h}

C = "$cluster"
H = "$host"
pct = thresholds(("orange", 75), ("red", 85))
one_bad = thresholds(("red", 1))
panels = []

panels.append(row("Cluster health", 0))
panels += [
    stat("Nodes online", [perf("A", C, "nodes_online", "online")], P(0, 1, 4, 4), cluster=True,
         desc="Hypervisors online in the cluster (Proxmox-Quorum)."),
    stat("Busiest storage", [perf("A", C, "storage_max_pct", "used")], P(4, 1, 4, 4), unit="percent", th=pct,
         desc="Fill level of the fullest storage (Proxmox-Storage).", decimals=1, cluster=True),
    stat("HA resources in error", [perf("A", C, "ha_errors", "errors")], P(8, 1, 4, 4), th=one_bad, cluster=True,
         novalue="no HA",
         desc="\"no HA\" when the cluster has no HA resource (no Proxmox-HA service)."),
    stat("Failed backups", [perf("A", C, "backups_failed", "failed")], P(12, 1, 4, 4), th=one_bad, cluster=True,
         novalue="no backup job",
         desc="vzdump tasks failed in the backup window (Proxmox-Backup). \"no backup job\" when none is scheduled."),
    stat("Replication failures", [perf("A", C, "replication_failed", "failed")], P(16, 1, 4, 4), th=one_bad,
         cluster=True, novalue="no replication", desc="\"no replication\" when no replication job exists."),
    stat("Ceph", [perf("A", C, "ceph_health", "health")], P(20, 1, 4, 4), cluster=True,
         th=thresholds(("orange", 1), ("red", 2)),
         mappings=[{"type": "value", "options": {"0": {"text": "HEALTH_OK", "color": "green"},
                                                  "1": {"text": "HEALTH_WARN", "color": "orange"},
                                                  "2": {"text": "HEALTH_ERR", "color": "red"}}}],
         novalue="not used", desc="\"not used\" when Ceph is not used (no Proxmox-Ceph service)."),
    series("Busiest storage over time", [perf("A", C, "storage_max_pct", "busiest storage")], P(0, 5, 12, 8),
           unit="percent", th=pct, maxv=100, cluster=True),
    series("Proxmox API response time", [perf("A", C, "pve_api", "API (slowest entry point)")], P(12, 5, 12, 8),
           unit="ms", cluster=True,
           desc="Response time of the cluster API, measured by Proxmox-API through each hypervisor; slowest shown."),
]

panels.append(row("Virtual machines and containers", 13))
count = thresholds()
count["steps"][0]["color"] = "blue"
running = thresholds()
down = thresholds(("orange", 1))
GUESTS = "Proxmox-Guests: every VM / container of the cluster, templates excluded, tagged or not."
panels += [
    stat("VMs", [perf("A", C, "vms_total", "VMs")], P(0, 14, 4, 4), th=count, decimals=0, cluster=True, desc=GUESTS),
    stat("VMs running", [perf("A", C, "vms_running", "running")], P(4, 14, 4, 4), th=running, decimals=0, cluster=True,
         desc=GUESTS),
    stat("VMs down", [perf("A", C, "vms_down", "down")], P(8, 14, 4, 4), th=down, decimals=0, cluster=True,
         desc="VMs not running: stopped, paused, or on an offline hypervisor."),
    stat("Containers", [perf("A", C, "lxc_total", "containers")], P(12, 14, 4, 4), th=count, decimals=0, cluster=True,
         desc=GUESTS),
    stat("Containers running", [perf("A", C, "lxc_running", "running")], P(16, 14, 4, 4), th=running,
         decimals=0, cluster=True, desc=GUESTS),
    stat("Containers down", [perf("A", C, "lxc_down", "down")], P(20, 14, 4, 4), th=down, decimals=0, cluster=True,
         desc="Containers not running: stopped, or on an offline hypervisor."),
    series("VMs running over time", [perf("A", C, "vms_running", "VMs running")], P(0, 18, 12, 7), cluster=True),
    series("Containers running over time", [perf("A", C, "lxc_running", "containers running")], P(12, 18, 12, 7),
           cluster=True),
]

panels.append(row("Hypervisor $host", 25, repeat="host"))
panels += [
    fixed_colors(series("CPU and memory", [perf("A", H, "cpu_pct", "CPU"), perf("B", H, "mem_pct", "memory")],
                        P(0, 26, 12, 8), unit="percent", th=pct, maxv=100, desc="Proxmox-Node, every poll interval."),
                 {"CPU": "blue", "memory": "purple"}),
    series("Busiest ZFS pool", [perf("A", H, "zfs_max_pct", "ZFS")], P(12, 26, 6, 8), unit="percent", th=pct, maxv=100,
           novalue="no ZFS pool", desc="\"no ZFS pool\" when the hypervisor has none (no Proxmox-ZFS service)."),
    stat("Uptime", [perf("A", H, "uptime", "uptime")], P(18, 26, 6, 8), unit="s",
         th=thresholds(), desc="Since the last boot of the hypervisor."),
]

panels.append(row("Alarms and inventory", 34))
# A plain Grafana table: the plugin's own alarm table panel needs options that differ between
# plugin versions and fails with "reading 'alarmTableAlarms'" when they are missing.
alarm_panel = {"id": nid(), "type": "table", "title": "Alarms of the Proxmox requisition",
               "datasource": ENT, "gridPos": P(0, 35, 24, 9), "targets": [entity("Alarms", "node.foreignSource")],
               "fieldConfig": {"defaults": {}, "overrides": []},
               "options": {"showHeader": True, "cellHeight": "sm", "footer": {"show": False}},
               "description": "Current alarms of the nodes of the requisition. Empty when everything is fine."}
nodes_table = {"id": nid(), "type": "table", "title": "Imported nodes (VMs, containers, hypervisors)",
               "datasource": ENT, "gridPos": P(0, 44, 24, 10), "targets": [entity("Nodes", "foreignSource")],
               "fieldConfig": {"defaults": {}, "overrides": []},
               "options": {"showHeader": True, "cellHeight": "sm", "footer": {"show": False}},
               "description": "Categories show Proxmox-VM / Proxmox-LXC / Proxmox-Host and Linux / Windows."}
def keep_columns(panel, names):
    """The Entities datasource returns every column; keep the useful ones, in this order (missing ones are skipped)."""
    panel["transformations"] = [
        {"id": "filterFieldsByName", "options": {"include": {"names": names}}},
        {"id": "organize", "options": {"indexByName": {n: i for i, n in enumerate(names)}}}]
    return panel

keep_columns(alarm_panel, ["Severity", "Node Label", "Log Message", "Count", "Last Event Time", "First Event Time",
                           "Acked By", "ID"])
keep_columns(nodes_table, ["Label", "Foreign ID", "Primary IP Interface", "Categories", "Operating System",
                           "Last Poll Time", "ID"])
panels += [alarm_panel, nodes_table]

# "Export for sharing externally" format (required by grafana.com): the import screen asks for one datasource of
# each type (__inputs) and the datasource variables start on it; they can still be changed on the dashboard.
INPUTS = [
    {"name": "DS_OPENNMS_PERFORMANCE", "label": "OpenNMS Performance", "description": "", "type": "datasource",
     "pluginId": "opennms-performance-datasource", "pluginName": "OpenNMS Performance"},
    {"name": "DS_OPENNMS_ENTITIES", "label": "OpenNMS Entities", "description": "", "type": "datasource",
     "pluginId": "opennms-entity-datasource", "pluginName": "OpenNMS Entities"},
]

def ds_var(name, label, plugin, ds_input):
    ref = "${%s}" % ds_input
    return {"name": name, "label": label, "type": "datasource", "query": plugin, "hide": 0,
            "current": {"selected": False, "text": ref, "value": ref}, "options": [], "refresh": 1, "regex": ""}

def node_var(name, label, fid_like, multi):
    q = "nodeFilter((foreignSource == '$fs') & (foreignId like '%s'))" % fid_like
    return {"name": name, "label": label, "type": "query", "datasource": PERF, "query": q,
            "definition": q, "refresh": 1, "multi": multi, "includeAll": multi, "hide": 0,
            "current": {}, "options": [], "regex": "", "sort": 1}

dashboard = {
    "__inputs": INPUTS,
    "__elements": {},
    "__requires": [
        {"type": "grafana", "id": "grafana", "name": "Grafana", "version": "10.0.0"},
        {"type": "app", "id": "opennms-opennms-app", "name": "OpenNMS Plugin for Grafana", "version": "9.0.0"},
        {"type": "datasource", "id": "opennms-performance-datasource", "name": "OpenNMS Performance", "version": "9.0.0"},
        {"type": "datasource", "id": "opennms-entity-datasource", "name": "OpenNMS Entities", "version": "9.0.0"},
    ],
    "id": None,
    "gnetId": None,
    "title": "Proxmox VE cluster (OpenNMS)",
    "uid": "opennms-proxmox-cluster",
    "description": "Health of a Proxmox VE cluster imported by opennms-plugin-proxmox: quorum, storage, HA, backups, "
                   "replication, Ceph, VM and container counts, hypervisors, alarms and imported nodes.",
    "tags": ["proxmox", "opennms", "virtualization"],
    "editable": True, "graphTooltip": 1, "schemaVersion": 39, "version": 1, "refresh": "5m",
    "time": {"from": "now-24h", "to": "now"},
    "links": [{"title": "opennms-plugin-proxmox", "type": "link", "icon": "external link", "targetBlank": True,
               "url": "https://github.com/Rostand76/opennms-plugin-proxmox"}],
    "templating": {"list": [
        ds_var("ds_perf", "Performance datasource", "opennms-performance-datasource", "DS_OPENNMS_PERFORMANCE"),
        ds_var("ds_entity", "Entities datasource", "opennms-entity-datasource", "DS_OPENNMS_ENTITIES"),
        {"name": "fs", "label": "Requisition", "type": "textbox", "query": "Proxmox-DLA", "hide": 0,
         "current": {"text": "Proxmox-DLA", "value": "Proxmox-DLA"},
         "options": [{"selected": True, "text": "Proxmox-DLA", "value": "Proxmox-DLA"}]},
        node_var("cluster", "Cluster", "cluster-%", False),
        node_var("host", "Hypervisor", "host-%", True),
    ]},
    "panels": panels,
}
out = sys.argv[1]
json.dump(dashboard, open(out, "w"), indent=2, ensure_ascii=False)
open(out, "a").write("\n")
print(out, len(panels), "panels")
