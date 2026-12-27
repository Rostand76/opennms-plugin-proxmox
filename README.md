# opennms-plugin-proxmox — native OpenNMS plugin for Proxmox VE (v0.3.0)

![opennms-plugin-proxmox: native OpenNMS plugin for Proxmox VE](docs/images/opennms-plugin-proxmox-social.png)

Java plugin for OpenNMS Horizon 37 (OpenNMS Integration API 2.0.1):

- **`requisition://proxmox`**: automatic import of Proxmox VE virtual machines, LXC containers
  and hypervisor nodes, scheduled by Provisiond, running on the Core or on a Minion;
- **health monitors**: `Proxmox-API`, `-Quorum`, `-HA`, `-Storage`, `-Backup`, `-Replication`,
  `-Ceph`, `-Node`, `-ZFS`, shipped with their own poller package, each added **only when the cluster
  really uses the feature**;
- **cluster discovery**: failover between the cluster nodes for the import and the monitors;
- **OS and service discovery**: `operatingSystem` asset, `Linux`/`Windows` categories, services declared
  with Proxmox tags `svc-…`, added only if their port answers;
- **`proxmox:inventory`** Karaf command: every VM/CT with the import decision and its reason;
- the Proxmox API token is stored in the OpenNMS Secure Credentials Vault (SCV).

> Looking for a script instead of a plugin (cron/systemd, no Java)? See
> [opennms-proxmox](https://github.com/Rostand76/opennms-proxmox), the Python tool this plugin grew out of.
> Both use the same foreign IDs (`qemu-<vmid>`, `host-<node>`), so you can move from one to the other
> without losing the nodes' history.

| Document | Content |
|---|---|
| [docs/USER-GUIDE.md](docs/USER-GUIDE.md) | Step-by-step installation and production rollout |
| [docs/REFERENCE.md](docs/REFERENCE.md) | Parameters, discovery, monitors, settings, limitations |
| [docs/TROUBLESHOOTING.md](docs/TROUBLESHOOTING.md) | Symptoms, causes and fixes |

## Quick start

```bash
# Proxmox: read-only token + tag the guests to monitor
scripts/pve-create-token.sh
scripts/pve-tag-vms.sh 101 102

# OpenNMS Core
cp opennms-proxmox-plugin-0.3.0.kar /opt/opennms/deploy/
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
scripts/          Proxmox helpers: read-only API token, tagging of the guests
docs/images/      banner (GitHub social preview) and avatar (GitLab project)
```

## License

MIT, see [LICENSE](LICENSE).
