# Changelog

## Unreleased
- Moved to its own repository (`opennms-plugin-proxmox`), with its history. The Python script stays in
  [opennms-proxmox](https://github.com/Rostand76/opennms-proxmox).
- Release tags are now `vX.Y.Z` (were `plugin-vX.Y.Z`).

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
