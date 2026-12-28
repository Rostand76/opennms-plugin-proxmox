# Troubleshooting — OpenNMS Proxmox VE plugin

Most rows come from problems actually met during the first deployments (OpenNMS Horizon 37,
Proxmox VE 8.4). Always start with:

```
log:display | grep -i proxmox
proxmox:inventory "host=<PVE_HOST>&scv-alias=<ALIAS>&verify-tls=false"
```

(Karaf's `grep` does not accept `-E`: search for one word at a time.)

## Vault (SCV) and token

| Symptom | Cause | Fix |
|---|---|---|
| `No credentials for scv-alias 'proxmox-dla'` while `scv-list` shows `proxmox-dla` | A plugin can only read aliases prefixed with `_oia_` | `opennms:scv-set _oia_proxmox-dla "opennms@pve!import" <SECRET>` and keep `scv-alias=proxmox-dla` in the URL |
| The alias does not show in `scv-list` after the command | `set …` typed instead of `opennms:scv-set …`: `set` is a built-in Karaf command, with no error | Type `opennms:scv-set` in full |
| `Command not found: pennms:…` | Typo (the `o` of `opennms`) | Type the command again |
| `-bash: !import=…: event not found` | The `!` of the token inside double quotes in bash | **Single** quotes: `'…opennms@pve!import=…'` |
| HTTP 401 in the logs | Wrong secret or deleted token | Check with `curl` (USER-GUIDE §1), then `opennms:scv-set` again |

## Proxmox privileges

| Symptom | Cause | Fix |
|---|---|---|
| `invalid privilege 'VM.GuestAgent.Audit'` when creating the role | Proxmox VE 7/8: this privilege only exists in 9 | Use `VM.Monitor` (`pve-create-token.sh` picks the right one) |
| `Proxmox-Storage` Down: "no storage visible to the API token" | The role lacks `Datastore.Audit`: Proxmox returns an empty list | `pveum role modify OpenNMS-Import -privs "VM.Audit,Sys.Audit,Datastore.Audit,VM.Monitor"` |
| HTTP 403 `Permission check failed (/, Sys.Audit)` | No ACL on `/` | `pveum acl modify / -user opennms@pve -role OpenNMS-Import` |
| `AGENT = insufficient rights` in the inventory | Missing `VM.Monitor` (PVE 7/8) / `VM.GuestAgent.Audit` (PVE 9) | `scripts/pve-create-token.sh` |

## VM import

| Symptom | Cause | Fix |
|---|---|---|
| VM missing from the import | — | `proxmox:inventory …`: the `DECISION` column gives the reason |
| `- no 'opennms' tag` | VM not tagged | `scripts/pve-tag-vms.sh <vmid>` or empty `require-tag=` |
| `- stopped (only-running)` | `only-running=true` by default | Start it, or `only-running=false` |
| `AGENT = disabled`, log "no usable IP" | Agent option disabled on the VM | `qm set <vmid> --agent enabled=1`, then Shutdown/Start from Proxmox |
| `AGENT = not responding` | Agent not installed or stopped in the VM | `apt/dnf install qemu-guest-agent`, `systemctl enable --now qemu-guest-agent` |
| Only `127.0.0.1` (`lo`) is seen | The agent answered before the network was up, or the interface went down | `ip -br a` in the VM, `systemctl restart qemu-guest-agent`; the plugin keeps the last known IP |
| `- IP outside the allowed networks (networks)` | IP outside `networks=` | Adjust `networks=` |
| Empty OS | Agent inactive and no OS type set in Proxmox | Enable the agent, or set the OS type of the VM in Proxmox |
| `svc-…` service declared but never polled | The service is not in any poller package | Add it to `poller-configuration.xml` (standard services already are) |
| `svc-…` service not added: `port N closed on <ip>` | The port does not answer from the Core/Minion (service stopped, firewall, other port) | Check with `nc -zv <ip> <port>` from the Core/Minion; for another port, tag `svc-<name>-<port>` |
| `svc-…` service not added: `cannot be checked` | UDP service (NTP, SNMP), ICMP, or unknown name without a port | Tag `svc-<name>-<port>`, let the detectors find it, or `verify-services=false` |
| A service went Down but stays on the node | Intended: a verified service stays while its tag is there | Remove the tag to remove the service |
| Import refused: "returned 0 node" or "more than 50% fewer" | Safeguards (API error, tags removed, wrong cluster) | Check the tags/VMs; if intended, one import with `force=true` |
| Duplicated nodes (same IPs) | The Python script and the plugin manage the same VMs | USER-GUIDE §9: one tool per infrastructure |
| `opennms:poll` prints "several IP interface objects associated with the IP address" | Consequence of the duplicates above | Harmless; goes away once the duplicates are deleted |

## Cluster nodes and failover

| Symptom | Cause | Fix |
|---|---|---|
| `Proxmox: <host> unreachable, failing over to <ip>` in the log | The node in `host` does not answer | Expected during maintenance; otherwise check the node |
| `configured node(s) … unreachable: synced through <ip>` | Same, seen at the end of an import | Same |
| The cluster node is reported down when one hypervisor stops (0.4.x and earlier) | Its only interface was that hypervisor's address: ICMP down took all its checks with it | Upgrade to 0.5.0 and run an import: the cluster node gets one interface per hypervisor |
| `Proxmox-Storage` Down: `pv01/local unknown` while pv01 is off (0.5.0 and earlier) | The local storages of an offline node have no status | Upgrade to 0.5.1: they are skipped |
| `Proxmox-Quorum` Down: `quorate but node(s) offline` | A hypervisor is off; the cluster keeps quorum | Expected; `offlineNodeDown = false` in `/opt/opennms/etc/cm.third.opennms.proxmox.cfg` (0.5.2+) to go Down only on a real loss of quorum |
| `opennms:poll -P proxmox …`: `Package proxmox doesn't exist` | That command only knows the packages of `poller-configuration.xml` | Read the reason of the outage in the database (USER-GUIDE §8) |
| `Proxmox-*` services disappear a few minutes after going down (0.5.1 and earlier); events `deleteService` from `OpenNMS.Poller.DefaultPollContext` | Horizon 37 reads the begin/end of a plugin's downtimes in seconds instead of milliseconds: "delete after 5 days" became "after 7 min 12 s" | Upgrade to 0.5.2 (no deletion any more), then run an import to restore the services |
| An interface of the cluster node is down | The hypervisor with that address is down or unreachable | Expected: the cluster checks keep running on the other interfaces |
| `No reachable Proxmox node (…)` | Every known node is unreachable, or the corosync network is not routed to OpenNMS | Check the network; list the management IPs of the nodes in `host` |
| No failover on HTTP 401/403 or TLS errors | Intended: the node answered, the others would give the same answer | Fix the token, the rights or `verify-tls` |
| A monitor does not fail over after the upgrade to 0.2 | The node lacks the `requisition:pve-api-hosts` metadata | Run one import |
| `Proxmox-HA`, `-Backup`, `-Replication`, `-Ceph` or `-ZFS` disappeared after the upgrade to 0.3 | The cluster does not use that feature (no HA resource, no job, no Ceph, no ZFS pool) | Intended; `proxmox:inventory` lists them under "not added"; force Ceph with `ceph=true` |
| A health service missing on a new cluster | The API check failed during the first import (`cannot be checked right now`) | Run the import again once the API answers |

## Monitors

| Symptom | Cause | Fix |
|---|---|---|
| Every `Proxmox-*` Down: "TLS error … Set verify-tls=false" | Self-signed Proxmox certificate | `verifyTls = false` in `/opt/opennms/etc/cm.third.opennms.proxmox.cfg` |
| `opennms:poll` prints "Package: verify-tls=false" then "Missing Proxmox API token" | `-P` selects a poller **package**, not a parameter | Parameters after the IP: `opennms:poll -c … 192.168.4.254 check=quorum 'token-id=…' token-secret=…` |
| `Proxmox-Node` / `Proxmox-ZFS` Down: "Missing parameter pve-node" | Node not imported by the plugin (no `requisition:pve-node` metadata) | Import the hypervisor with the plugin, or pass `pve-node=<name>` |
| `Proxmox-Storage` Down: "storage above 85%" | Real alert | Free some space (`pvesm status`, `pvesm list <storage>`) or raise `storageThreshold` |

## Installation and build

| Symptom | Cause | Fix |
|---|---|---|
| `feature:install`: feature not found | The `.kar` was not read from `deploy/` | `kar:list`; check the file rights, `log:display` |
| `Command not found: proxmox:inventory` | Plugin older than 0.2, or bundle not started | `bundle:list | grep -i proxmox`; install the 0.2.0 `.kar` |
| The plugin is no longer active after restarting OpenNMS | No boot file | `echo opennms-plugins-proxmox > /opt/opennms/etc/featuresBoot.d/proxmox.boot` |
