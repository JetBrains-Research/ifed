# October 2026 cost optimization

[IFED](../../README.md) / [Docs](../README.md) / [Deploy](README.md) / Cost optimization

The pre-rollout inventory in `jetbrains-fed-compute` implied roughly **USD 3,700/month** at public prices. Reducing excess GKE capacity and retiring obsolete disks could save about **USD 1,780/month**. The two additional opportunities are idle Cloud Run capacity, about **USD 107/month**, and selective SQL auditing, roughly **USD 80–120/month** before discounts.

These are usage and resource estimates, not reconciled invoices. Billing account access and an existing billing export were unavailable. Contract discounts, credits, commitments, invoice adjustments and some networking charges remain unverified. October data ends on 12 October 2026 at 00:00 UTC; full-month projections assume the observed usage continues.

## Comparison with previous months

| Month | GKE compute model | Production CPU mean | Staging CPU mean | Approximate logging volume | Logging model |
|---|---:|---:|---:|---:|---:|
| July | USD 2,195 | 2.9% | 5.5% | 314 GiB | USD 132 |
| August | USD 2,195 | 3.3% | 5.9% | 317 GiB | USD 134 |
| September | USD 2,125 | 3.6% | 6.6% | 307 GiB | USD 129 |
| October projected | USD 2,195 | 3.9% | 6.9% | 313 GiB | USD 132 |

The compute comparison models today's six production `e2-standard-8` nodes and eight staging `e2-standard-4` nodes at current public prices. Historical metrics show broadly stable capacity. October has 744 hours compared with September's 720, explaining a 3.3% increase at the same capacity. October logging is approximately 108 GiB month to date, costing roughly USD 29 after the 50 GiB monthly allowance.

Production non-evictable memory utilization averages 7.7% of allocatable memory; staging averages 10.7%. Current regular-container requests total approximately 12.85 vCPU and 37.5 GiB in production, and 8.37 vCPU and 23.8 GiB in staging. These totals exclude some init-container constraints and do not prove that peak workloads fit a smaller pool.

Managed Prometheus ingestion was approximately 1.499 billion samples in August, 1.466 billion in September and 1.523 billion projected for October, costing about USD 90, USD 88 and USD 91 respectively. Both clusters also run self-hosted Prometheus.

## October recurring cost model

| Resource | Approximate monthly cost |
|---|---:|
| GKE node CPU and RAM | USD 2,195 |
| GKE SSD boot disks, 2,000 GiB | USD 374 |
| Stopped or abandoned VM SSD disks, 1,300 GiB | USD 243 |
| Three unused external IPv4 reservations | USD 22 |
| Active Cloud SQL CPU and RAM | USD 276 |
| Two GKE management fees before account credits | USD 149 |
| Logging and managed Prometheus | USD 223 |
| Two Cloud Run minimum instances | USD 134 |
| Other identified storage, CA and network fees | USD 100+ |

This excludes some SQL storage, backups, IP charges, data transfer, certificate issuance and variable Cloud Run request costs. The GKE free-tier credit is billing-account scoped and may be allocated elsewhere.

## Authorized rollout

Selective SQL auditing, staged GKE reductions and Cloud Run scale-to-zero are deployed. The user confirmed retirement of the legacy Cloud Run computation API on 12 October 2026. Asset retirement and boot-disk migration retain their separate validation and data-preservation conditions.

### Selective SQL auditing

Cloud SQL generates approximately 87% of October's logged bytes. Both active instances use `pgaudit.log=all`, including routine application reads and transaction chatter. A sample of 30 entries contained 23 READ, four MISC and three WRITE records.

Keep the instance default `all`, pgAudit enabled, and project `ADMIN_READ`, `DATA_READ` and `DATA_WRITE` audit configuration. Set only the Temporal application IAM roles to `write,ddl,role`. This retains auditing for application data changes, schema changes and privilege changes, while human and administrator connections keep full auditing. Routine reads by the application role will no longer be audited; this is the explicit policy change.

The policy is configured in [`infra/main.tf`](../../infra/main.tf) and implemented by the [PostgreSQL module](../../infra/modules/postgres/main.tf). Policy changes trigger the existing grants job. Extension creation is idempotent so the job can run again safely. The module defaults to `all` for other consumers.

Roll out in staging, verify new IAM connections and emitted WRITE, DDL and ROLE audit records, and verify administrator READ records. Refresh Temporal connections through sequential rolling restarts, then check cluster health and pod readiness. Repeat in production after staging passes. No database restart or instance resizing is required. [Operations](operations.md#temporal-sql-audit-policy) describes validation and rollback.

The **USD 80–120/month** saving remains a target until post-change ingestion is measured. Role targeting and retained writes can produce a smaller saving. Compare complete days before and after rollout, excluding test probes, using `logging.googleapis.com/billing/log_bucket_monthly_bytes_ingested` and `logging.googleapis.com/byte_count` grouped by resource. Lower retention alone does not avoid ingestion charges.

Deployed to staging and production on **12 October 2026**. Both grants jobs succeeded, and both targeted Terraform plans now report no changes. Temporary-table probes in each environment emitted two WRITE, two DDL and one ROLE record, omitted the application SELECT probe, and retained administrator READ records in both databases. All four Temporal server deployments were rolled sequentially in each cluster; health checks returned `SERVING` after each rollout, and all application deployments were ready afterward. Database connections were refreshed without restarting either SQL instance.

Early staging telemetry fell from roughly 3.21 MB/minute of SQL audit ingestion before the change to 0.11–0.12 MB/minute in the first two settled samples. This short observation confirms a reduction but is insufficient to establish monthly savings. Measure at least 24 hours after both rollouts before updating the cost forecast.

### GKE capacity

On **12 October 2026**, Terraform enabled in-place node-pool autoscaling at **3–8 staging nodes** and initially **6–6 production nodes**. Both applies changed one pool with no resource creation or destruction. Machine types, SSD boot disks and cluster security settings were preserved. Following the concurrent workload tests below, a saved Terraform plan updated production's bounds to **3–6** and its initial seed to three. This second production apply also changed only the existing node pool in place.

Staging API gateway, assigner, driver, executor, meter, three OAuth services and four Temporal server components now have two replicas. Both clusters have the independent `ifed-disruption-budgets` Helm release: 13 budgets, each allowing at most one unavailable replica. Both hive templates require separate hostnames. Existing hive pods use `OnDelete`, so the placement change takes effect upon recreation. Source values persist these changes without changing application images. [Operations](operations.md#gke-capacity-and-disruption-safety) covers installing the safety release, eviction-based drains and restoring capacity.

Including native init sidecars and per-node DaemonSets, the replicated staging services request approximately **7.88 vCPU and 24.92 GiB** on three nodes, against **11.76 vCPU and 38.89 GiB** allocatable. Each hive requests 1 vCPU and 5 GiB. Seven-day observed hive peaks were approximately 0.41 vCPU and 1.29 GiB; these are observed workloads, not upper bounds on future tasks. Only Prometheus uses a persistent volume, and the pools share one zone.

Before node reduction, a three-iteration Kotlin counter and five-iteration PyTorch Iris task both completed with four agents. A 20-iteration four-agent training task then completed across a controlled staging drain and the first automatic hive relocation. A second three-iteration Kotlin counter passed afterward. These are functional smoke tests; they do not establish representative peak demand or a statistically meaningful phase p95 baseline.

The initial controlled drain interrupted an Aggregate activity. Temporal recovered it on another executor at attempt two, about **ten minutes later**. Investigation confirmed three shutdown issues: the Temporal connection closed before results could be reported; the executor closed its engine and storage before activities finished; and starting SDK shutdown deliberately stopped activity heartbeats. Waiting for SDK termination alone did not preserve long-running activities.

The corrected worker stops polling, rejects newly delivered activities with a retryable failure, and waits for active activities while their heartbeats and Temporal connection remain available. Executors allow 120 seconds for this drain, inside a 150-second Kubernetes termination allowance. Engine and storage cleanup follows worker termination. Execution activities heartbeat at most every five seconds; new workflows use a 30-second heartbeat timeout and a two-second initial retry interval. The existing overall attempt timeout and retry limit are retained. A workflow version marker preserves replay of histories created with the old timeout; already scheduled legacy activities retain their recorded settings.

The final staging drain test explicitly evicted the executor while it was aggregating, respecting its disruption budget, then drained the node. The 45-second aggregation completed on **attempt one in 45.7 seconds**, with eviction beginning about 1.5 seconds after aggregation started. The task completed, the drain succeeded, and the node was uncordoned. A process-crash test on the final build recovered on another executor after **30.5 seconds**, at attempt two, and completed successfully. The five-iteration, four-agent PyTorch smoke test also passed. The original recorded workflow history replays successfully, and local regression tests cover shutdown both with and without heartbeats, prompt cancellation, healthy work exceeding the heartbeat timeout, and lost-activity retry timing. Activity execution histograms omit timeout and retry waiting; use workflow phase elapsed time when assessing recovery.

The tested executor and driver images were promoted to **both staging and production on 12 October**. Their tags are `main-dd1445d7-drain-3c089841a9` and `main-cc8bd591-drain-3c089841a9`. These hotfix images retain the exact deployed base-image digests, runtimes, native libraries and dependencies, replacing only the worker lifecycle and executor heartbeat/timeout classes. Source hashes, class-change verification and build digests are recorded in the private audit directory. Staging retains two executor and two driver replicas; production retains three executor and two driver replicas. All other runtime settings and images remain as before. Production retained six nodes until the concurrent capacity tests.

The pool subsequently reached **five nodes at 10:30 UTC**, and a further five-iteration four-agent PyTorch task completed at that capacity. Two finite scheduling probes then requested 3 vCPU and 512 MiB each, slept for 120 seconds, and triggered automatic growth from five to seven nodes. Both completed with exit code zero, and the test Job was deleted. No OOMs were observed. Prometheus recovered after its persistent disk reattached during an automatic drain.

Post-test scale-down completed: staging reached **three Ready nodes at 10:48 UTC**, with all surplus VMs removed. Three attached 100 GiB SSD boot disks remain, with no leftover disks from removed nodes. A final five-iteration four-agent PyTorch test and three-iteration four-agent Kotlin test passed on the three schedulable nodes. Both hives run on separate hosts. All controllers reached target readiness, all 13 budgets allowed one disruption, no OOM events appeared, Temporal returned `SERVING`, and gateway health returned HTTP 200. The final targeted staging Terraform plan reported no changes; production's targeted plan also converged. The initial node-pool rollout retained application images; the separately tested executor recovery fix was applied afterward.

#### Concurrent capacity acceptance

The requested production target is **5–10 simultaneously running tasks**. On 12 October, finite example workloads replaced the proposed 48-hour staging gate. Each task trained an Iris model with a `5–128–128–3` network, AdamW, 100 local epochs, four participating agents and eight federated iterations. A two-iteration staging pilot first verified the workload. Production then ran five- and ten-task batches at six nodes, followed by the same batches on three schedulable nodes and a second ten-task batch. Staging also ran ten concurrent tasks on its three smaller nodes.

The production capacity trial cordoned three nodes and drained them sequentially through the eviction API, preserving all disruption budgets. Replacement controllers became ready after each drain, and Temporal health returned `SERVING`. The three executor replicas occupied separate nodes; both hives remained on separate hosts. Extra physical nodes carried only their per-node services during the trial. The saved Terraform plan was applied after all batches completed successfully.

| Environment and available nodes | Concurrent tasks | Task p95 | Aggregate p95 | Peak node CPU | Peak node memory |
|---|---:|---:|---:|---:|---:|
| Production, six | 5 | 138 s | 0.49 s | 26% | 13% |
| Production, three | 5 | 131 s | 0.51 s | 43% | 19% |
| Production, six | 10 | 201 s | 0.46 s | 21% | 14% |
| Production, three | 10 | 255 s | 0.42 s | 17% | 20% |
| Production, three, repeat | 10 | 226 s | 0.41 s | 17% | 21% |
| Staging, three | 10 | 276 s | 0.80 s | 65% | 59% |

All **40 production and ten staging batch tasks** completed with finite model parameters, zero agent failure reports, zero activity retries, no new container restarts or OOMs, and no sampled pending pods. Workflow histories confirmed five or ten tasks overlapping in federation in each corresponding batch. Kubernetes metrics were sampled every ten seconds and compared with allocatable node resources; Prometheus supplied supporting CPU throttling and Temporal telemetry. Production SQL peaked at approximately 35% CPU and 55% memory during the test window; staging SQL peaked at 63% CPU and 34% memory.

Task times include model startup, agent assignment, computation and waiting for contributions. In both ten-task production trials at three nodes, all executor phase p95 values improved against the six-node baseline: prepare was 0.42–0.45 seconds, aggregate 0.41–0.42 seconds and finalize 0.40–0.42 seconds. Executor schedule-to-start p95 stayed below 0.08 seconds. The five-task batches included initial Python worker startup, producing prepare p95 values of 16–18 seconds.

The ten-task total-task p95 was **12–27% higher** in the three-node samples; the longer waits occurred in federation. These short batches establish successful concurrent execution and node headroom for this example workload, but do not establish a total-task latency guarantee within 10% of the baseline. The shared agent workers queue computations, so ten active workflows do not imply ten independent CPU workers. Track federation waiting separately if tighter task completion times are required. Node autoscaling adds capacity for unschedulable pods; it does not increase the fixed executor or hive replica counts in response to workflow queues. Larger models and datasets need their own capacity measurements.

Production settled at **three Ready nodes at 13:59 UTC on 12 October**, with live autoscaling bounds **3–6**. GKE removed exactly the three drained surplus hosts. Three running `e2-standard-8` VMs and three attached 200 GiB SSD boot disks remain; no surplus boot disks were left behind. A final two-iteration, four-agent Kotlin counter completed on the settled pool and returned the expected total of **180**. Both environments finished with all controllers ready, all 13 budgets permitting one disruption, separate hive hosts, no pending pods, Temporal `SERVING` and gateway HTTP 200. The targeted production Terraform plan reported no changes. The operational rollback remains fixed bounds `6–6` followed by an explicit resize to six if immediate recovery is required. Continue normal monitoring of memory, scheduling and executor phase latency without a mandatory 48-hour rollout delay.

GKE temporarily prevents removal of nodes hosting certain recently created system pods; these protections were retained. The existing balanced autoscaling profile can retain capacity above the minimum because of requests and placement. Reconcile subsequent node-hours with the saving rather than assuming a `3` minimum guarantees three nodes throughout the month.

The staging target saves approximately **USD 642/month** at three nodes, including removed SSD boot disks. Five nodes save approximately **USD 385/month** and four save **USD 514/month** against the original eight. Production's deployed three-node baseline adds approximately **USD 771/month**, for combined estimated GKE savings of **USD 1,413/month** at the current baseline. Surplus production nodes and disks have been removed. If either autoscaler grows for work or retains extra capacity, actual savings will be lower; reconcile subsequent node-hours and discounts with the estimate.

### Idle Cloud Run capacity

Before rollout, `jbr-fed-backend` retained a two-vCPU, two-GiB instance with CPU throttling disabled. Both service and revision minimums were one. No HTTP requests were recorded during the checked July–October period, while September and October billable instance time indicated continuous operation. Removing idle capacity is estimated to save approximately **USD 107/month**.

Inspection of the exact deployed image found that `RunComputation` returns an operation and launches an asynchronous computation. Task state and artifacts are held in memory and local files. The configured polling deadline is 600 seconds. There are no startup computation workers, and no computation request logs appeared after the latest observed startup, but this code still supports work continuing after an HTTP response. The user confirmed this API is retired on **12 October 2026**, resolving the usage condition for scale-to-zero. Reintroducing asynchronous computation clients would require restoring minimum capacity or making execution and state durable first.

Both minima were changed to zero with the existing deployed image digest:

```bash
gcloud run services update jbr-fed-backend \
  --project=jetbrains-fed-compute --region=europe-west4 \
  --account=iurii.akatov@jetbrains.com \
  --image=europe-west4-docker.pkg.dev/jetbrains-fed-compute/ghcr-remote/jetbrains-research/federated-compute-backend@sha256:707a95cbf7961e963edf8af4b2e92419dcfc6afcab28e02b70b51251cf971e97 \
  --min=0 --min-instances=0
```

Revision `jbr-fed-backend-00009-qf8` became Ready at **14:19:53 UTC on 12 October** and receives 100% of traffic. Both minimum-instance settings are zero. Authenticated `/v1/health:alive` and `/v1/health:ready` checks returned HTTP 200. The deployed image digest, CPU billing mode, resources, environment, service identity and traffic allocation were preserved. A before/after snapshot confirmed the active `fedback` service is unchanged. Deployment and health probes briefly consumed capacity; the settled idle shutdown was subsequently verified below.

The owning configuration is `terraform/main.tf` in [JetBrains Research federated compute](https://github.com/JetBrains-Research/federated-compute), checked out locally as the sibling `jetbrains-federated` repository. Both minima are now zero there, with `cpu_idle = false` explicitly preserving instance-based CPU billing. `terraform validate` passed using a private copy initialized without the remote backend. The selected account cannot read that repository's `jbr-fed-terraform` state bucket, so a state-backed Terraform plan remains unavailable; deployment used the Cloud Run API. Roll back by restoring both minima to one in the service and owning source; [Operations](operations.md#retired-cloud-run-backend) has the command.

The **14:38 UTC** Monitoring sample confirms zero active instances, zero idle instances and zero billable instance time for the new revision. The previous revision had already reached zero instances and billable time at 14:21 UTC. The last successful health request was at 14:21:02 UTC; the new revision's final partial billing interval ended at 14:37 UTC, followed by a complete zero-billing interval. Idle shutdown is now verified. Monthly savings remain a public-price estimate until reconciled against actual billing; future requests can briefly start billable capacity again.

## Rollout and remaining optimization phases

| Sequence | Change | Estimated monthly saving | Acceptance condition |
|---|---|---:|---|
| 1 | Reconcile the project-filtered billing export for July through October | Establish actual baseline | Gross costs, credits and net costs separated; equal-day comparison |
| 2 | Retire 1,300 GiB of old SSDs and three unused IPv4 reservations | USD 265 | Ownership, external dependencies and required data preservation confirmed |
| 3 | Staging autoscaling three to eight, applied | Up to USD 642 | Three nodes; ten concurrent training tasks and drain/recovery tests passed |
| 4 | Production reduced to three nodes; autoscaling three to six, applied | Up to USD 771 | Five- and ten-task capacity tests passed; PDB-respecting drains, settled VMs/disks and final task verified |
| 5 | Retired `jbr-fed-backend` minimums set to zero, applied | USD 107 | Retirement confirmed; health checks passed; zero instances and zero idle billable time verified |
| 6 | Selective Temporal SQL auditing, applied | USD 80–120 target | Retained audit classes verified; complete post-change ingestion days still needed |
| 7 | Six remaining node boot disks to 100 GiB `pd-balanced` | USD 102 additional | Replacement pools; adequate image-cache space and training I/O |
| 8 | Reduce duplicate managed cAdvisor and kubelet metrics | Remeasure after node reductions | Required dashboards and alerts retain coverage |

The obsolete disks are `yvm` (1,000 GiB), `ssd` (100 GiB attached to stopped `u24`), `packer-697f44eb-525a-25be-5121-c7730bcb1a8b` (100 GiB attached to a stopped VM), and unattached `packer-697f41e0-b312-d250-18d0-5b04e956b55c` (100 GiB). The IPv4 reservations are `lb-ipv4-vip-1-gyryrueqjuzt`, `yuraaka-ip` and `gvm-ip`. Keep their data and reservations until retirement checks pass. The stopped `fedb` SQL instance is another candidate after ownership and backup checks.

Before shrinking pools, account for init containers, PVC placement, quotas, scheduling constraints and burst capacity. Both clusters now have disruption budgets for essential services and hives. Run five- and ten-task batches, require no new OOMs or persistently unschedulable pods, and compare executor phase p95 after worker startup against the pre-change baseline. Restore capacity for persistent executor phase regressions above 10% or resource pressure. Record total-task and federation waiting times separately; the observed total-task tail difference remains a performance follow-up. Keep old pools during migration. Terraform ignores autoscaler-owned node counts. Three nodes in a single zone do not provide regional failure tolerance.

The deployed GKE and Cloud Run changes represent approximately **USD 1,520/month** in recurring savings at the three-node baselines, before discounts. Selective SQL auditing could raise this to **USD 1,600–1,640/month** once measured. The full proposed package, including disk/IP retirement and boot-disk migration still awaiting validation, totals roughly **USD 1,967–2,007/month**. Snapshot storage and existing commitments can reduce net savings. A 50% reduction in today's paid monitoring samples would save about USD 45/month, but overlaps with node reductions and must not be added without remeasuring.

Keep production SQL HA and RAM initially: CPU averages about 9.5%, but memory about 49%. Staging SQL CPU and memory average roughly 20% and 30%. Consider out-of-hours staging shutdown only when task and availability requirements permit it. Use Spot only for interruption-tolerant burst workers. Review existing commitments after the smaller baseline has been stable for several weeks, before purchasing CUDs.

CA pools cost roughly USD 40/month before issuance, with 90-day certificate lifetimes. Artifact Registry holds about 78 GB with existing cleanup policies. GCS live data is about 14 GB, and task artifacts already expire after 30 days. These are lower priorities. Set budget alerts once actual billing access, targets and recipients are available.

## Evidence and prices

The audit used `iurii.akatov@jetbrains.com`. Raw resource snapshots, Monitoring results, before and after deployment evidence, and targeted Terraform plans are in `/private/tmp/ifed-cost-audit/`; plans and state-derived files contain sensitive data and must not be committed.

Public Netherlands E2 prices used here are USD 0.02401338/vCPU-hour and USD 0.00321816/GiB-hour. SSD storage is USD 0.187/GiB-month; balanced storage is USD 0.110/GiB-month.

- [Compute pricing](https://cloud.google.com/products/compute/pricing/general-purpose)
- [Disk pricing](https://cloud.google.com/compute/disks-image-pricing)
- [Cloud SQL pricing](https://cloud.google.com/sql/pricing)
- [Observability pricing](https://cloud.google.com/products/observability/pricing)
- [Cloud Run pricing](https://cloud.google.com/run/pricing)
- [Cloud SQL pgAudit](https://docs.cloud.google.com/sql/docs/postgres/pg-audit)
- [Billing reports](https://docs.cloud.google.com/billing/docs/how-to/reports)
