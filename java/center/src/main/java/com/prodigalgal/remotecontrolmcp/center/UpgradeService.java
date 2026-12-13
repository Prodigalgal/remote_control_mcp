package com.prodigalgal.remotecontrolmcp.center;

import com.prodigalgal.remotecontrolmcp.protocol.JsonCodec;
import com.prodigalgal.remotecontrolmcp.protocol.PollRequest;
import com.prodigalgal.remotecontrolmcp.protocol.UpgradeArtifact;
import com.prodigalgal.remotecontrolmcp.protocol.UpgradePlan;
import com.prodigalgal.remotecontrolmcp.protocol.UpgradeComponentPlan;
import com.prodigalgal.remotecontrolmcp.protocol.UpgradeStatusRequest;
import com.prodigalgal.remotecontrolmcp.protocol.SensitiveValueRedactor;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Center-owned, canary-first Agent release orchestration. The process selects
 * one adapter: memory keeps protocol tests self-contained, while PostgreSQL
 * stores campaign/target rows transactionally in production. There is no
 * dual-write path.
 */
@Service
public final class UpgradeService {
    public static final String RUNNING = "running";
    public static final String PAUSED = "paused";
    public static final String COMPLETED = "completed";
    public static final String CANCELED = "canceled";
    public static final String PENDING = "pending";
    public static final String OFFERED = "offered";
    public static final String DOWNLOADING = "downloading";
    public static final String INSTALLING = "installing";
    public static final String FAILED = "failed";
    public static final String RETRYING = "retrying";
    public static final String VERIFYING = "verifying";
    public static final String DEFERRED = "deferred";
    static final int MAX_AUTO_ATTEMPTS = 3;

    private static final Pattern VERSION = Pattern.compile("v[0-9A-Za-z][0-9A-Za-z._+-]{0,127}");
    private static final Pattern ORDERED_VERSION = Pattern.compile("^v(\\d+)\\.(\\d+)\\.(\\d+)(?:-([0-9A-Za-z.-]+))?(?:\\+[0-9A-Za-z.-]+)?$");
    private static final Pattern SHA256 = Pattern.compile("(?i)[0-9a-f]{64}");
    private static final Pattern SAFE_COMPONENT = Pattern.compile("[A-Za-z0-9._-]{1,180}");
    private static final Duration ONLINE_WINDOW = Duration.ofSeconds(45);
    // A Native Image helper has to stop the current service, swap the bundle,
    // and start the replacement before the next heartbeat.  Thirty seconds is
    // short enough for a normal poll to re-offer the same campaign while the
    // first helper is still restarting, which can launch two helpers and race
    // the service manager.  Keep the lease bounded, but long enough to cover a
    // slow disk/network restart; a failed target can still be resumed from the
    // console after the lease expires.
    private static final Duration OFFER_LEASE = Duration.ofMinutes(5);
    private static final Duration STATUS_LEASE = Duration.ofMinutes(20);
    private static final Duration DOWNLOAD_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration VERIFICATION_LEASE = Duration.ofMinutes(2);

    private final AgentRegistry agents;
    private final TaskService tasks;
    private final UpgradeConfig config;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final TaskChangeRegistry changes;
    private final AgentWakeRegistry wakes;
    private final AuditService audit;
    private final ReleaseManifestService manifests;
    private final Map<String, Campaign> memory = new ConcurrentHashMap<>();
    private final ReentrantLock memoryLock = new ReentrantLock();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL).build();

    @Autowired
    public UpgradeService(AgentRegistry agents, TaskService tasks, UpgradeConfig config,
                           ObjectProvider<JdbcTemplate> jdbcProvider,
                           ObjectProvider<TransactionTemplate> transactionProvider,
                           ObjectProvider<TaskChangeRegistry> changeProvider,
                           ObjectProvider<AgentWakeRegistry> wakeProvider,
                           ObjectProvider<AuditService> auditProvider,
                           ObjectProvider<ReleaseManifestService> manifestProvider) {
        this.agents = agents;
        this.tasks = tasks;
        this.config = config;
        this.jdbc = jdbcProvider.getIfAvailable();
        this.transactions = transactionProvider.getIfAvailable();
        this.changes = changeProvider == null ? null : changeProvider.getIfAvailable();
        this.wakes = wakeProvider == null ? null : wakeProvider.getIfAvailable();
        this.audit = auditProvider == null ? null : auditProvider.getIfAvailable();
        this.manifests = manifestProvider == null ? null : manifestProvider.getIfAvailable();
        if (jdbc != null && transactions == null) {
            throw new IllegalStateException("TransactionTemplate is required when PostgreSQL persistence is enabled");
        }
    }

    UpgradeService(AgentRegistry agents, TaskService tasks, UpgradeConfig config) {
        this.agents = agents;
        this.tasks = tasks;
        this.config = config;
        this.jdbc = null;
        this.transactions = null;
        this.changes = null;
        this.wakes = null;
        this.audit = null;
        this.manifests = null;
    }

    public UpgradeCampaignView create(CreateUpgradeCampaignRequest request) {
        if (!config.enabled()) throw new IllegalStateException("Agent upgrades are disabled");
        var version = normalizeVersion(request == null ? null : request.version());
        var machines = agents.listAllMachines(Instant.now());
        var selected = selectMachines(request == null ? List.of() : request.machineIds(), machines,
                request == null || request.includeOffline());
        if (selected.isEmpty()) throw new IllegalArgumentException("at least one machine is required");
        var artifacts = resolveArtifacts(version, selected, request == null ? Map.of() : request.artifacts());
        var componentPlans = resolveComponentPlans(version, selected,
                request == null ? Map.of() : request.componentPlans());
        var knownProof = completedComponents(version);
        // Offline registrations remain visible, but cannot occupy a canary or a batch slot.
        selected = selected.stream().sorted(Comparator.comparingInt(machine -> !machine.online() ? 2
                : version.equals(machine.version()) && componentsForMachine(componentPlans, machine).isEmpty() ? 1 : 0)).toList();
        var canary = normalizePositive(request == null ? null : request.canaryCount(), 1, selected.size());
        var batch = normalizePositive(request == null ? null : request.batchSize(), 3, 200);
        var now = Instant.now();
        var campaign = new Campaign("upgrade_" + UUID.randomUUID().toString().replace("-", ""), version,
                RUNNING, canary, batch, Math.min(canary, selected.size()), artifacts, componentPlans,
                new ArrayList<>(), now, now, null);
        for (var machine : selected) {
            var applicable = componentsForMachine(componentPlans, machine);
            var proved = applicable.stream().filter(plan -> knownProof.getOrDefault(machine.id(), List.of()).contains(plan)).toList();
            var hasComponentWork = proved.size() != applicable.size();
            var status = !machine.online() ? DEFERRED
                    : version.equals(machine.version()) && !hasComponentWork ? COMPLETED : PENDING;
            var finished = COMPLETED.equals(status) ? now : null;
            var proof = new LinkedHashMap<String, String>();
            proved.forEach(plan -> proof.put(plan.component(), COMPLETED));
            campaign.targets.add(new Target(machine.id(), status, "", 0, now, finished, null, proof));
        }
        if (jdbc != null) {
            var result = createJdbc(campaign);
            signalChange();
            signalTargets(result.targets());
            audit("upgrade.created", "admin", null, result.status(), "campaign=" + result.id() + ",targets=" + result.targets().size());
            return result;
        }
        memoryLock.lock();
        try {
            ensureNoActiveMemory();
            reconcile(campaign, machinesById(machines), now);
            memory.put(campaign.id, campaign);
            var result = view(campaign);
            signalChange();
            signalTargets(result.targets());
            audit("upgrade.created", "admin", null, result.status(), "campaign=" + result.id() + ",targets=" + result.targets().size());
            return result;
        } finally {
            memoryLock.unlock();
        }
    }

    public List<UpgradeCampaignView> list(int offset, int limit) {
        if (offset < 0) throw new IllegalArgumentException("offset must be non-negative");
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("limit must be between 1 and 100");
        if (jdbc != null) {
            return jdbc.query("SELECT campaign_id FROM rcm_upgrade_campaign ORDER BY created_at DESC, campaign_id DESC OFFSET ? LIMIT ?",
                    ps -> { ps.setInt(1, offset); ps.setInt(2, limit); },
                    (rs, row) -> loadJdbc(rs.getString("campaign_id"))).stream().filter(Objects::nonNull).map(UpgradeService::view).toList();
        }
        memoryLock.lock();
        try {
            return memory.values().stream().sorted(Comparator.comparing((Campaign value) -> value.createdAt).reversed())
                    .skip(offset).limit(limit).map(UpgradeService::view).toList();
        } finally {
            memoryLock.unlock();
        }
    }

    /** Latest install proof per machine for a release, used by automatic reconciliation. */
    Map<String, List<UpgradeComponentPlan>> completedComponents(String version) {
        List<UpgradeCampaignView> campaigns;
        if (jdbc != null) {
            campaigns = jdbc.query("SELECT campaign_id FROM rcm_upgrade_campaign WHERE version = ? ORDER BY created_at DESC, campaign_id DESC LIMIT 100",
                    ps -> ps.setString(1, version), (rs, row) -> loadJdbc(rs.getString("campaign_id")))
                    .stream().filter(Objects::nonNull).map(UpgradeService::view).toList();
        } else {
            memoryLock.lock();
            try {
                campaigns = memory.values().stream().filter(value -> version.equals(value.version))
                        .sorted(Comparator.comparing((Campaign value) -> value.createdAt).reversed())
                        .limit(100).map(UpgradeService::view).toList();
            } finally {
                memoryLock.unlock();
            }
        }
        var result = new LinkedHashMap<String, List<UpgradeComponentPlan>>();
        var seen = new java.util.HashSet<String>();
        for (var campaign : campaigns) {
            for (var target : campaign.targets()) {
                if (!seen.add(target.machineId()) || !COMPLETED.equals(target.status())) continue;
                var statuses = target.componentStatuses();
                result.put(target.machineId(), campaign.componentPlans().values().stream().flatMap(List::stream)
                        .filter(plan -> COMPLETED.equals(statuses.get(plan.component()))
                                || "already-current".equals(statuses.get(plan.component()))).toList());
            }
        }
        return Map.copyOf(result);
    }

    /** Exhausted or unsafe failures stay blocked for this release across later campaigns. */
    java.util.Set<String> failedMachines(String version) {
        if (jdbc != null) {
            return java.util.Set.copyOf(jdbc.query("""
                    SELECT agent_id FROM (
                        SELECT DISTINCT ON (t.agent_id) t.agent_id, t.status
                        FROM rcm_upgrade_target t JOIN rcm_upgrade_campaign c ON c.campaign_id=t.campaign_id
                        WHERE c.version=? ORDER BY t.agent_id, c.created_at DESC, c.campaign_id DESC
                    ) latest WHERE status=?
                    """, ps -> { ps.setString(1, version); ps.setString(2, FAILED); },
                    (rs, row) -> rs.getString("agent_id")));
        }
        memoryLock.lock();
        try {
            var latest = new LinkedHashMap<String, String>();
            memory.values().stream().filter(campaign -> version.equals(campaign.version))
                    .sorted(Comparator.comparing((Campaign campaign) -> campaign.createdAt).reversed())
                    .forEach(campaign -> campaign.targets.forEach(target -> latest.putIfAbsent(target.machineId, target.status)));
            return latest.entrySet().stream().filter(entry -> FAILED.equals(entry.getValue()))
                    .map(Map.Entry::getKey).collect(java.util.stream.Collectors.toUnmodifiableSet());
        } finally {
            memoryLock.unlock();
        }
    }

    /** Total campaign count for the paginated operations view. */
    public int count() {
        if (jdbc != null) {
            var value = jdbc.queryForObject("SELECT COUNT(*) FROM rcm_upgrade_campaign", Long.class);
            return value == null ? 0 : Math.toIntExact(value);
        }
        memoryLock.lock();
        try {
            return memory.size();
        } finally {
            memoryLock.unlock();
        }
    }

    /** Return campaign status counters without exposing versions or artifacts. */
    public Map<String, Long> statusCounts() {
        if (jdbc != null) {
            var counts = new java.util.TreeMap<String, Long>();
            jdbc.query("SELECT status, COUNT(*) AS count FROM rcm_upgrade_campaign GROUP BY status ORDER BY status",
                    (rs, rowNum) -> {
                        counts.put(rs.getString("status"), rs.getLong("count"));
                        return null;
                    });
            return Map.copyOf(counts);
        }
        memoryLock.lock();
        try {
            var counts = new java.util.TreeMap<String, Long>();
            memory.values().forEach(campaign -> counts.merge(campaign.status, 1L, Long::sum));
            return Map.copyOf(counts);
        } finally {
            memoryLock.unlock();
        }
    }

    public UpgradeCampaignView control(String campaignId, String action) {
        var id = requiredId(campaignId);
        var normalizedAction = action == null ? "" : action.trim().toLowerCase();
        if (jdbc != null) {
            var result = transactions.execute(status -> controlJdbc(id, normalizedAction));
            signalChange();
            signalTargets(result.targets());
            audit("upgrade.control", "admin", null, result.status(), "campaign=" + result.id() + ",action=" + normalizedAction);
            return result;
        }
        memoryLock.lock();
        try {
            var campaign = requiredMemory(id);
            var now = Instant.now();
            if ("resume".equals(normalizedAction)) {
                ensureNoOtherActiveMemory(campaign.id);
                if (COMPLETED.equals(campaign.status) || CANCELED.equals(campaign.status)) {
                    throw new IllegalArgumentException("upgrade campaign is already terminal");
                }
                for (var target : campaign.targets) {
                    if (FAILED.equals(target.status)) {
                        target.status = PENDING;
                        target.error = "";
                        target.leaseUntil = null;
                        target.finishedAt = null;
                        target.updatedAt = now;
                    }
                }
                campaign.status = RUNNING;
                campaign.finishedAt = null;
                reconcile(campaign, machinesById(agents.listAllMachines(now)), now);
            } else if ("cancel".equals(normalizedAction)) {
                if (!COMPLETED.equals(campaign.status)) {
                    campaign.status = CANCELED;
                    campaign.finishedAt = now;
                }
            } else {
                throw new IllegalArgumentException("unsupported upgrade action: " + normalizedAction);
            }
            campaign.updatedAt = now;
            var result = view(campaign);
            signalChange();
            signalTargets(result.targets());
            audit("upgrade.control", "admin", null, result.status(), "campaign=" + result.id() + ",action=" + normalizedAction);
            return result;
        } finally {
            memoryLock.unlock();
        }
    }

    /**
     * Re-queue one failed target without resetting successful targets. This
     * keeps a paused campaign auditable and avoids making an operator replay a
     * healthy canary merely because one machine had a transient failure.
     */
    public UpgradeCampaignView retryTarget(String campaignId, String machineId) {
        var id = requiredId(campaignId);
        var targetId = machineId == null ? "" : machineId.trim();
        if (targetId.isBlank() || !SAFE_COMPONENT.matcher(targetId).matches()) {
            throw new IllegalArgumentException("machine id is invalid");
        }
        if (jdbc != null) {
            var result = transactions.execute(tx -> retryTargetJdbc(id, targetId));
            signalChange();
            signalTargets(result.targets());
            audit("upgrade.target.retry", "admin", targetId, result.status(),
                    "campaign=" + result.id());
            return result;
        }
        memoryLock.lock();
        try {
            var campaign = requiredMemory(id);
            if (COMPLETED.equals(campaign.status) || CANCELED.equals(campaign.status)) {
                throw new IllegalArgumentException("upgrade campaign is already terminal");
            }
            var target = target(campaign, targetId);
            if (target == null) throw new IllegalArgumentException("machine is not part of the upgrade campaign");
            if (!FAILED.equals(target.status)) throw new IllegalArgumentException("only a failed target can be requeued");
            var now = Instant.now();
            ensureNoOtherActiveMemory(campaign.id);
            target.status = PENDING;
            target.error = "";
            target.leaseUntil = null;
            target.finishedAt = null;
            target.updatedAt = now;
            campaign.status = RUNNING;
            campaign.finishedAt = null;
            campaign.updatedAt = now;
            reconcile(campaign, machinesById(agents.listAllMachines(now)), now);
            var result = view(campaign);
            signalChange();
            signalTargets(result.targets());
            audit("upgrade.target.retry", "admin", targetId, result.status(), "campaign=" + result.id());
            return result;
        } finally {
            memoryLock.unlock();
        }
    }

    private UpgradeCampaignView retryTargetJdbc(String campaignId, String machineId) {
        ensureNoOtherActiveJdbc(campaignId);
        var campaign = requiredJdbc(campaignId, true);
        if (COMPLETED.equals(campaign.status) || CANCELED.equals(campaign.status)) {
            throw new IllegalArgumentException("upgrade campaign is already terminal");
        }
        var target = target(campaign, machineId);
        if (target == null) throw new IllegalArgumentException("machine is not part of the upgrade campaign");
        if (!FAILED.equals(target.status)) throw new IllegalArgumentException("only a failed target can be requeued");
        var now = Instant.now();
        target.status = PENDING;
        target.error = "";
        target.leaseUntil = null;
        target.finishedAt = null;
        target.updatedAt = now;
        campaign.status = RUNNING;
        campaign.finishedAt = null;
        campaign.updatedAt = now;
        reconcileJdbc(campaign, now);
        return view(campaign);
    }

    public UpgradeCampaignView updateStatus(String machineId, UpgradeStatusRequest request) {
        if (request == null) throw new IllegalArgumentException("upgrade status body is required");
        var id = requiredId(request.campaignId());
        var status = request.status() == null ? "" : request.status().trim().toLowerCase();
        if (!(DOWNLOADING.equals(status) || INSTALLING.equals(status) || FAILED.equals(status) || COMPLETED.equals(status))) {
            throw new IllegalArgumentException("invalid upgrade status: " + status);
        }
        if (jdbc != null) {
            var result = transactions.execute(tx -> updateStatusJdbc(machineId, id, status, request.error(), request.attempt(), request.componentStatuses()));
            signalChange();
            signalTargets(result.targets());
            audit("upgrade.status", "agent", machineId, status, "campaign=" + id);
            return result;
        }
        memoryLock.lock();
        try {
            var campaign = requiredMemory(id);
            if (CANCELED.equals(campaign.status)) return view(campaign);
        var target = campaign.targets.stream().filter(value -> value.machineId.equals(machineId)).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("machine is not part of the upgrade campaign"));
            if (request.attempt() == null || request.attempt() != target.attempts) {
                // A helper from an expired offer may report after a newer offer
                // has already been issued. Treat the report as a stale
                // observation and leave the newer attempt authoritative.
                return view(campaign);
            }
            var now = Instant.now();
            if (!statusMayAdvance(target, status, now)) return view(campaign);
            applyStatus(campaign, target, status, request.error(), now, request.componentStatuses());
            reconcile(campaign, machinesById(agents.listAllMachines(now)), now);
            var result = view(campaign);
            signalChange();
            signalTargets(result.targets());
            audit("upgrade.status", "agent", machineId, status, "campaign=" + id);
            return result;
        } finally {
            memoryLock.unlock();
        }
    }

    /** Return one offer, or null, without holding an HTTP request thread. */
    public UpgradePlan offer(String machineId, PollRequest request) {
        if (!config.enabled() || request == null || request.availableSlots() == null || request.availableSlots() <= 0) return null;
        if (!hasRunningCampaign()) return null;
        var machine = agents.findMachine(machineId, Instant.now()).orElse(null);
        if (machine == null || !safeForUpgrade(machine, request)) return null;
        if (jdbc != null) {
            var result = transactions.execute(tx -> offerJdbc(machine, request));
            if (result != null) signalChange();
            return result;
        }
        memoryLock.lock();
        try {
            var now = Instant.now();
            var byId = machinesById(agents.listAllMachines(now));
            for (var campaign : memory.values().stream().sorted(Comparator.comparing((Campaign value) -> value.createdAt)).toList()) {
                if (!RUNNING.equals(campaign.status)) continue;
                reconcile(campaign, byId, now);
                if (!RUNNING.equals(campaign.status)) continue;
                var plan = offerFromCampaign(campaign, machine, now);
                if (plan != null) {
                    signalChange();
                    return plan;
                }
            }
            return null;
        } finally {
            memoryLock.unlock();
        }
    }

    private UpgradePlan offerJdbc(MachineView machine, PollRequest request) {
        var now = Instant.now();
        // Serialize offer allocation at the campaign row. Without this
        // lock two Agent polls can observe the same pending target and both
        // increment its attempt counter, launching two helpers for one host.
        var campaign = loadActiveJdbc(true);
        if (campaign == null) return null;
        reconcileJdbc(campaign, now);
        if (!RUNNING.equals(campaign.status)) return null;
        var target = target(campaign, machine.id());
        if (target == null) return null;
        if (COMPLETED.equals(target.status)) return null;
        var componentWork = componentsForMachine(campaign.componentPlans, machine);
        if (machine.version() != null && machine.version().equals(campaign.version)
                && componentWork.isEmpty()) {
            applyStatus(campaign, target, COMPLETED, "", now);
            reconcileJdbc(campaign, now);
            return null;
        }
        var plan = offerFromCampaign(campaign, machine, now);
        // Persist both a normal offer and a terminal reconciliation/failure
        // (for example, an unavailable platform artifact) so a poll cannot
        // repeatedly rediscover the same stale campaign state.
        persistJdbc(campaign, target);
        return plan;
    }

    private UpgradePlan offerFromCampaign(Campaign campaign, MachineView machine, Instant now) {
        var index = campaign.targets.indexOf(campaign.targets.stream().filter(value -> value.machineId.equals(machine.id())).findFirst().orElse(null));
        if (index < 0 || index >= campaign.activeLimit) return null;
        var eligible = campaign.targets.stream().filter(value -> !DEFERRED.equals(value.status)).toList();
        var canaries = eligible.subList(0, Math.min(campaign.canaryCount, eligible.size()));
        if (canaries.stream().anyMatch(value -> !COMPLETED.equals(value.status)) && !canaries.contains(campaign.targets.get(index))) return null;
        var target = campaign.targets.get(index);
        if (!PENDING.equals(target.status)) return null;
        var artifact = campaign.artifacts.get(platform(machine.os(), machine.arch()));
        if (artifact == null) {
            target.status = FAILED;
            target.error = "artifact is unavailable for " + platform(machine.os(), machine.arch());
            target.finishedAt = now;
            target.leaseUntil = null;
            campaign.updatedAt = now;
            reconcile(campaign, machinesById(agents.listAllMachines(now)), now);
            return null;
        }
        target.status = OFFERED;
        target.attempts++;
        target.updatedAt = now;
        target.leaseUntil = now.plus(OFFER_LEASE);
        campaign.updatedAt = now;
        var components = componentsForMachine(campaign.componentPlans, machine).stream()
                .filter(component -> !installed(target.componentStatuses.get(component.component()))).toList();
        var proof = new LinkedHashMap<>(target.componentStatuses);
        components.forEach(component -> proof.put(component.component(), PENDING));
        target.componentStatuses = Map.copyOf(proof);
        return new UpgradePlan(campaign.id, campaign.version, artifact.url(), artifact.sha256(), target.attempts, components);
    }

    private boolean safeForUpgrade(MachineView machine, PollRequest request) {
        var running = request.runningTaskIds() == null ? List.<String>of() : request.runningTaskIds();
        if (running.isEmpty()) return true;
        if (!machine.capabilities().contains("durable_tasks")) return false;
        for (var taskId : running) {
            if (!tasks.isDurableTask(machine.id(), taskId)) return false;
        }
        return true;
    }

    private UpgradeCampaignView createJdbc(Campaign campaign) {
        return transactions.execute(status -> {
            ensureNoActiveJdbc();
            reconcile(campaign, machinesById(agents.listAllMachines(campaign.createdAt)), campaign.createdAt);
            var artifacts = new String(JsonCodec.write(campaign.artifacts.values()), StandardCharsets.UTF_8);
            var componentPlans = new String(JsonCodec.write(campaign.componentPlans), StandardCharsets.UTF_8);
            jdbc.update("""
                    INSERT INTO rcm_upgrade_campaign(campaign_id, version, status, canary_count, batch_size, active_limit,
                        artifacts, component_plans, created_at, updated_at, finished_at)
                    VALUES (?, ?, ?, ?, ?, ?, CAST(? AS jsonb), CAST(? AS jsonb), ?, ?, ?)
                    """, campaign.id, campaign.version, campaign.status, campaign.canaryCount, campaign.batchSize,
                    campaign.activeLimit, artifacts, componentPlans, timestamp(campaign.createdAt), timestamp(campaign.updatedAt), timestamp(campaign.finishedAt));
            for (int index = 0; index < campaign.targets.size(); index++) {
                var target = campaign.targets.get(index);
                jdbc.update("""
                        INSERT INTO rcm_upgrade_target(campaign_id, target_index, agent_id, status, error_text, attempts,
                            updated_at, finished_at, lease_until, component_statuses)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb))
                        """, campaign.id, index, target.machineId, target.status, target.error, target.attempts,
                        timestamp(target.updatedAt), timestamp(target.finishedAt), timestamp(target.leaseUntil),
                        new String(JsonCodec.write(target.componentStatuses), StandardCharsets.UTF_8));
            }
            return view(campaign);
        });
    }

    private UpgradeCampaignView controlJdbc(String id, String action) {
        if ("resume".equals(action)) ensureNoOtherActiveJdbc(id);
        var campaign = requiredJdbc(id, true);
        var now = Instant.now();
        if ("resume".equals(action)) {
            if (COMPLETED.equals(campaign.status) || CANCELED.equals(campaign.status)) throw new IllegalArgumentException("upgrade campaign is already terminal");
            for (var target : campaign.targets) {
                if (FAILED.equals(target.status)) {
                    target.status = PENDING; target.error = ""; target.leaseUntil = null; target.finishedAt = null; target.updatedAt = now;
                    updateTargetJdbc(campaign.id, target);
                }
            }
            campaign.status = RUNNING; campaign.finishedAt = null;
            reconcileJdbc(campaign, now);
        } else if ("cancel".equals(action)) {
            if (!COMPLETED.equals(campaign.status)) { campaign.status = CANCELED; campaign.finishedAt = now; }
        } else throw new IllegalArgumentException("unsupported upgrade action: " + action);
        campaign.updatedAt = now;
        updateCampaignJdbc(campaign);
        return view(campaign);
    }

    private UpgradeCampaignView updateStatusJdbc(String machineId, String id, String status, String error, Integer attempt,
                                                 Map<String, String> componentStatuses) {
        var campaign = requiredJdbc(id, true);
        // A late status report from an Agent that was already offered an
        // upgrade must not mutate a campaign the operator canceled while the
        // helper was restarting.  Return the authoritative terminal snapshot;
        // the conditional SQL below also protects against a stale transaction
        // that loaded the campaign before the cancel committed.
        if (CANCELED.equals(campaign.status)) return view(campaign);
        var target = target(campaign, machineId);
        if (target == null) throw new IllegalArgumentException("machine is not part of the upgrade campaign");
        if (attempt == null || attempt != target.attempts) {
            return view(campaign);
        }
        var now = Instant.now();
        if (!statusMayAdvance(target, status, now)) return view(campaign);
        applyStatus(campaign, target, status, error, now, componentStatuses);
        updateTargetJdbc(campaign.id, target);
        reconcileJdbc(campaign, now);
        updateCampaignJdbc(campaign);
        return view(campaign);
    }

    private void reconcileJdbc(Campaign campaign, Instant now) {
        var machines = machinesById(agents.listAllMachines(now));
        reconcile(campaign, machines, now);
        for (var target : campaign.targets) updateTargetJdbc(campaign.id, target);
        updateCampaignJdbc(campaign);
    }

    private void persistJdbc(Campaign campaign, Target target) {
        updateTargetJdbc(campaign.id, target);
        updateCampaignJdbc(campaign);
    }

    private void updateTargetJdbc(String campaignId, Target target) {
        jdbc.update("""
                 UPDATE rcm_upgrade_target SET status = ?, error_text = ?, attempts = ?, updated_at = ?, finished_at = ?, lease_until = ?, component_statuses = CAST(? AS jsonb)
                 WHERE campaign_id = ? AND agent_id = ?
                   AND EXISTS (
                       SELECT 1 FROM rcm_upgrade_campaign c
                        WHERE c.campaign_id = ? AND c.status <> ?
                   )
                """, target.status, target.error, target.attempts, timestamp(target.updatedAt), timestamp(target.finishedAt),
                timestamp(target.leaseUntil), new String(JsonCodec.write(target.componentStatuses), StandardCharsets.UTF_8),
                campaignId, target.machineId, campaignId, CANCELED);
    }

    private void updateCampaignJdbc(Campaign campaign) {
        // Do not let a stale poll/status transaction revive a terminal
        // campaign after an operator action.  The incoming terminal state is
        // still allowed to win (for example, the transaction that completes a
        // campaign), while running/paused snapshots cannot overwrite either
        // completed or canceled rows.
        jdbc.update("""
                UPDATE rcm_upgrade_campaign
                   SET status = ?, active_limit = ?, updated_at = ?, finished_at = ?
                 WHERE campaign_id = ?
                   AND (status NOT IN (?, ?) OR ? IN (?, ?))
                """, campaign.status, campaign.activeLimit, timestamp(campaign.updatedAt), timestamp(campaign.finishedAt), campaign.id,
                COMPLETED, CANCELED, campaign.status, COMPLETED, CANCELED);
    }

    private Campaign loadActiveJdbc(boolean forUpdate) {
        // Agent heartbeats arrive concurrently.  A poll that cannot acquire
        // the campaign allocation lock must not consume a JDBC connection
        // while waiting behind the current allocator; the next event/heartbeat
        // will retry after the short transaction completes.
        var lockClause = forUpdate ? " FOR UPDATE SKIP LOCKED" : "";
        var ids = jdbc.query("SELECT campaign_id FROM rcm_upgrade_campaign WHERE status = ? ORDER BY created_at LIMIT 1" + lockClause,
                ps -> ps.setString(1, RUNNING), (rs, row) -> rs.getString(1));
        return ids.isEmpty() ? null : loadJdbc(ids.get(0), forUpdate);
    }

    private Campaign requiredJdbc(String id) {
        return requiredJdbc(id, false);
    }

    private Campaign requiredJdbc(String id, boolean forUpdate) {
        var value = loadJdbc(id, forUpdate);
        if (value == null) throw new IllegalArgumentException("upgrade campaign not found: " + id);
        return value;
    }

    private Campaign loadJdbc(String id) {
        return loadJdbc(id, false);
    }

    private Campaign loadJdbc(String id, boolean forUpdate) {
        var lock = forUpdate ? " FOR UPDATE" : "";
        var rows = jdbc.query("SELECT campaign_id, version, status, canary_count, batch_size, active_limit, artifacts, component_plans, created_at, updated_at, finished_at FROM rcm_upgrade_campaign WHERE campaign_id = ?" + lock,
                ps -> ps.setString(1, id), (rs, row) -> {
                    var artifacts = readArtifacts(rs.getString("artifacts"));
                    var componentPlans = readComponentPlans(rs.getString("component_plans"));
                    return new Campaign(rs.getString("campaign_id"), rs.getString("version"), rs.getString("status"),
                            rs.getInt("canary_count"), rs.getInt("batch_size"), rs.getInt("active_limit"), artifacts,
                            componentPlans, new ArrayList<>(), instant(rs, "created_at"), instant(rs, "updated_at"), instant(rs, "finished_at"));
                });
        if (rows.isEmpty()) return null;
        var campaign = rows.get(0);
            campaign.targets.addAll(jdbc.query("SELECT agent_id, status, error_text, attempts, updated_at, finished_at, lease_until, component_statuses FROM rcm_upgrade_target WHERE campaign_id = ? ORDER BY target_index" + lock,
                ps -> ps.setString(1, id), (rs, row) -> new Target(rs.getString("agent_id"), rs.getString("status"),
                        rs.getString("error_text"), rs.getInt("attempts"), instant(rs, "updated_at"), instant(rs, "finished_at"), instant(rs, "lease_until"),
                        readStringMap(rs.getString("component_statuses")))));
        return campaign;
    }

    private void ensureNoActiveJdbc() {
        ensureNoOtherActiveJdbc("");
    }

    private void ensureNoOtherActiveJdbc(String campaignId) {
        // Creation and an explicit retry of an older campaign share one allocation lock.
        jdbc.execute("SELECT pg_advisory_xact_lock(1380142401)");
        var count = jdbc.queryForObject("SELECT COUNT(*) FROM rcm_upgrade_campaign WHERE status IN (?, ?) AND campaign_id <> ?",
                Integer.class, RUNNING, PAUSED, campaignId);
        if (count != null && count > 0) throw new IllegalArgumentException("another upgrade campaign is still active");
    }

    private void ensureNoActiveMemory() {
        ensureNoOtherActiveMemory("");
    }

    private void ensureNoOtherActiveMemory(String campaignId) {
        if (memory.values().stream().anyMatch(value -> !value.id.equals(campaignId)
                && (RUNNING.equals(value.status) || PAUSED.equals(value.status)))) {
            throw new IllegalArgumentException("another upgrade campaign is still active");
        }
    }

    public boolean hasActiveCampaign() {
        if (jdbc != null) {
            var count = jdbc.queryForObject("SELECT COUNT(*) FROM rcm_upgrade_campaign WHERE status IN (?, ?)",
                    Long.class, RUNNING, PAUSED);
            return count != null && count > 0;
        }
        memoryLock.lock();
        try {
            return memory.values().stream().anyMatch(value -> RUNNING.equals(value.status) || PAUSED.equals(value.status));
        } finally {
            memoryLock.unlock();
        }
    }

    /** Fast existence check used on every Agent poll to skip upgrade transactions while idle. */
    public boolean hasRunningCampaign() {
        if (!config.enabled()) return false;
        if (jdbc != null) {
            var exists = jdbc.queryForObject(
                    "SELECT EXISTS(SELECT 1 FROM rcm_upgrade_campaign WHERE status = ?)",
                    Boolean.class, RUNNING);
            return Boolean.TRUE.equals(exists);
        }
        memoryLock.lock();
        try {
            return memory.values().stream().anyMatch(value -> RUNNING.equals(value.status));
        } finally {
            memoryLock.unlock();
        }
    }

    private void applyStatus(Campaign campaign, Target target, String status, String error, Instant now) {
        applyStatus(campaign, target, status, error, now, Map.of());
    }

    /** Settle expired offers even when the target no longer polls the Center. */
    @Scheduled(initialDelay = 60_000, fixedDelay = 60_000)
    public void reconcileActive() {
        reconcileActive(Instant.now());
    }

    void reconcileActive(Instant now) {
        if (!config.enabled()) return;
        UpgradeCampaignView changed;
        if (jdbc != null) {
            changed = transactions.execute(tx -> {
                var ids = jdbc.query("""
                        SELECT c.campaign_id FROM rcm_upgrade_campaign c
                         WHERE c.status IN (?, ?) OR (c.status = ? AND EXISTS (
                             SELECT 1 FROM rcm_upgrade_target t WHERE t.campaign_id = c.campaign_id AND t.status = ?))
                         ORDER BY c.created_at LIMIT 1 FOR UPDATE SKIP LOCKED
                        """,
                        ps -> { ps.setString(1, RUNNING); ps.setString(2, PAUSED); ps.setString(3, FAILED); ps.setString(4, VERIFYING); },
                        (rs, row) -> rs.getString(1));
                if (ids.isEmpty()) return null;
                var campaign = loadJdbc(ids.getFirst(), true);
                var before = view(campaign);
                reconcile(campaign, machinesById(agents.listAllMachines(now)), now);
                if (before.equals(view(campaign))) return null;
                for (var target : campaign.targets) updateTargetJdbc(campaign.id, target);
                updateCampaignJdbc(campaign);
                return view(campaign);
            });
        } else {
            memoryLock.lock();
            try {
                changed = null;
                for (var campaign : memory.values().stream()
                        .filter(value -> RUNNING.equals(value.status) || PAUSED.equals(value.status)
                                || FAILED.equals(value.status) && value.targets.stream().anyMatch(target -> VERIFYING.equals(target.status)))
                        .sorted(Comparator.comparing(value -> value.createdAt)).toList()) {
                    var before = view(campaign);
                    reconcile(campaign, machinesById(agents.listAllMachines(now)), now);
                    if (!before.equals(view(campaign))) changed = view(campaign);
                }
            } finally {
                memoryLock.unlock();
            }
        }
        if (changed != null) {
            signalChange();
            signalTargets(changed.targets());
        }
    }

    private void applyStatus(Campaign campaign, Target target, String status, String error, Instant now,
                             Map<String, String> componentStatuses) {
        if (componentStatuses != null && !componentStatuses.isEmpty()) {
            var proof = new LinkedHashMap<>(target.componentStatuses);
            componentStatuses.entrySet().stream()
                    .filter(entry -> entry.getKey() != null && proof.containsKey(entry.getKey())
                            && entry.getValue() != null)
                    .limit(16)
                    .forEach(entry -> proof.put(entry.getKey(), compactComponentStatus(entry.getValue())));
            target.componentStatuses = Map.copyOf(proof);
        }
        if (DOWNLOADING.equals(status) || INSTALLING.equals(status)) {
            target.status = status; target.error = ""; target.leaseUntil = now.plus(STATUS_LEASE);
        } else if (FAILED.equals(status)) {
            var previous = target.status;
            target.error = compactError(error);
            if ((OFFERED.equals(previous) || DOWNLOADING.equals(previous))
                    && target.attempts < MAX_AUTO_ATTEMPTS && retryableDownloadError(target.error)) {
                target.status = RETRYING;
                target.leaseUntil = now.plusSeconds(target.attempts <= 1 ? 30 : 120);
                target.finishedAt = null;
            } else {
                target.status = FAILED; target.leaseUntil = null; target.finishedAt = now;
            }
        } else {
            // Installation acknowledgement alone is not proof that the replacement Agent is alive.
            if (!VERIFYING.equals(target.status)) target.leaseUntil = now.plus(VERIFICATION_LEASE);
            target.status = VERIFYING; target.error = ""; target.finishedAt = null;
        }
        target.updatedAt = now;
        campaign.updatedAt = now;
    }

    private static String compactComponentStatus(String value) {
        var normalized = value == null ? "" : value.trim().toLowerCase(java.util.Locale.ROOT);
        return normalized.length() <= 32 ? normalized : normalized.substring(0, 32);
    }

    private static boolean installed(String status) {
        return COMPLETED.equals(status) || "already-current".equals(status);
    }

    static boolean retryableDownloadError(String error) {
        var value = error == null ? "" : error.toLowerCase(java.util.Locale.ROOT);
        if (value.contains("sha256") || value.contains("sha-256") || value.contains("checksum") || value.contains("signature")
                || value.contains("permission") || value.contains("401") || value.contains("403")
                || value.contains("404") || value.contains("invalid")) return false;
        return value.contains("timed out") || value.contains("timeout") || value.contains("connection reset")
                || value.contains("connection refused") || value.contains("network down")
                || value.contains("network is unreachable") || value.contains("unknownhost")
                || value.contains("could not resolve") || value.contains("temporary failure")
                || value.contains("temporarily unavailable")
                || value.contains("stalled") || value.contains("429") || value.contains("502")
                || value.contains("503") || value.contains("504");
    }

    /**
     * Reject out-of-order helper reports. A completed target is immutable for
     * the current attempt, and an expired offer cannot be resurrected by a
     * delayed progress response. Expiry requires an explicit operator retry;
     * a late completion can still be accepted with current runtime proof.
     */
    private static boolean statusMayAdvance(Target target, String status, Instant now) {
        if (target == null || status == null || now == null) return false;
        if (COMPLETED.equals(target.status)) return false;
        if (FAILED.equals(target.status)) return target.error.startsWith("upgrade status lease expired") && COMPLETED.equals(status);
        if (target.leaseUntil != null && !now.isBefore(target.leaseUntil)) return false;
        if (Objects.equals(target.status, status)) return true;
        return switch (target.status) {
            case OFFERED -> DOWNLOADING.equals(status) || INSTALLING.equals(status)
                    || COMPLETED.equals(status) || FAILED.equals(status);
            case DOWNLOADING -> INSTALLING.equals(status) || COMPLETED.equals(status) || FAILED.equals(status);
            case INSTALLING -> COMPLETED.equals(status) || FAILED.equals(status);
            case VERIFYING -> COMPLETED.equals(status) || FAILED.equals(status);
            case PENDING -> false;
            default -> false;
        };
    }

    private void reconcile(Campaign campaign, Map<String, MachineView> machines, Instant now) {
        if (CANCELED.equals(campaign.status) || COMPLETED.equals(campaign.status) || DEFERRED.equals(campaign.status)) return;
        var alreadyFailed = FAILED.equals(campaign.status);
        for (var target : campaign.targets) {
            var machine = machines.get(target.machineId);
            if (COMPLETED.equals(target.status)) continue;
            if (verified(campaign, target, machine)) {
                settle(target, COMPLETED, "", now);
                continue;
            }
            if (!alreadyFailed && (PENDING.equals(target.status) || RETRYING.equals(target.status))) {
                if (machine == null || !machine.online()) {
                    // A machine that disappears before dispatch uses no attempt or batch slot.
                    target.status = DEFERRED; target.leaseUntil = null; target.updatedAt = now;
                } else if (RETRYING.equals(target.status) && target.leaseUntil != null && !now.isBefore(target.leaseUntil)) {
                    target.status = PENDING; target.leaseUntil = null; target.updatedAt = now;
                }
            } else if (!alreadyFailed && DEFERRED.equals(target.status) && machine != null && machine.online()) {
                target.status = PENDING; target.updatedAt = now;
            }
            if ((OFFERED.equals(target.status) || DOWNLOADING.equals(target.status) || INSTALLING.equals(target.status))
                    && target.leaseUntil != null && !now.isBefore(target.leaseUntil)) {
                // An absent receipt does not prove the helper has stopped. Never launch a duplicate.
                settle(target, FAILED, "upgrade status lease expired during " + target.status
                        + "; check machine state before retry", now);
            } else if (VERIFYING.equals(target.status) && target.leaseUntil != null && !now.isBefore(target.leaseUntil)) {
                var missing = target.componentStatuses.entrySet().stream()
                        .filter(entry -> !installed(entry.getValue())).map(Map.Entry::getKey).sorted().toList();
                settle(target, FAILED, "upgrade verification timed out: "
                        + (machine == null || !machine.online() ? "Agent is offline"
                        : !campaign.version.equals(machine.version()) ? "Agent version does not match " + campaign.version
                        : "missing component completion proof " + String.join(",", missing)), now);
            }
        }

        if (campaign.targets.stream().anyMatch(target -> now.equals(target.updatedAt))) campaign.updatedAt = now;

        var eligible = campaign.targets.stream().filter(target -> !DEFERRED.equals(target.status)).toList();
        if (eligible.isEmpty()) {
            campaign.status = DEFERRED; campaign.activeLimit = 0; campaign.finishedAt = now; campaign.updatedAt = now;
            return;
        }
        var canaries = eligible.subList(0, Math.min(campaign.canaryCount, eligible.size()));
        if (!alreadyFailed && canaries.stream().anyMatch(target -> FAILED.equals(target.status))) {
            if (!PAUSED.equals(campaign.status)) campaign.updatedAt = now;
            campaign.status = PAUSED; campaign.finishedAt = null;
            return;
        }
        if (eligible.stream().allMatch(target -> COMPLETED.equals(target.status) || FAILED.equals(target.status))) {
            campaign.status = eligible.stream().anyMatch(target -> FAILED.equals(target.status)) ? FAILED : COMPLETED;
            campaign.finishedAt = now; campaign.updatedAt = now;
            return;
        }
        if (alreadyFailed) return; // Only settle a delayed receipt; never redispatch a terminal campaign.
        campaign.status = RUNNING;
        campaign.finishedAt = null;
        var canaryEnd = campaign.targets.indexOf(canaries.getLast()) + 1;
        if (campaign.activeLimit < canaryEnd) {
            campaign.activeLimit = canaryEnd; campaign.updatedAt = now;
        }
        if (canaries.stream().anyMatch(target -> !COMPLETED.equals(target.status))) return;

        // Batches count available machines, not deferred registrations or already settled targets.
        while (campaign.activeLimit < campaign.targets.size()) {
            var wavePending = campaign.targets.subList(0, campaign.activeLimit).stream()
                    .anyMatch(target -> !DEFERRED.equals(target.status) && !COMPLETED.equals(target.status) && !FAILED.equals(target.status));
            if (wavePending) break;
            var admitted = 0;
            while (campaign.activeLimit < campaign.targets.size() && admitted < campaign.batchSize) {
                var next = campaign.targets.get(campaign.activeLimit++);
                if (!DEFERRED.equals(next.status) && !COMPLETED.equals(next.status) && !FAILED.equals(next.status)) admitted++;
            }
            campaign.updatedAt = now;
        }
    }

    private static void settle(Target target, String status, String error, Instant now) {
        target.status = status; target.error = error; target.leaseUntil = null; target.updatedAt = now; target.finishedAt = now;
    }

    private static boolean verified(Campaign campaign, Target target, MachineView machine) {
        if (machine == null || !machine.online() || !campaign.version.equals(machine.version())) return false;
        if (target.componentStatuses.values().stream().anyMatch(status -> !installed(status))) return false;
        return VERIFYING.equals(target.status) || !target.componentStatuses.isEmpty()
                || componentsForMachine(campaign.componentPlans, machine).isEmpty();
    }

    private Map<String, UpgradeArtifact> resolveArtifacts(String version, List<MachineView> machines, Map<String, UpgradeArtifact> supplied) {
        var result = new LinkedHashMap<String, UpgradeArtifact>();
        var platforms = machines.stream().map(value -> platform(value.os(), value.arch())).distinct().toList();
        for (var key : platforms) {
            var artifact = supplied.get(key);
            if (artifact == null) artifact = supplied.get(key.toLowerCase());
            if (artifact == null) artifact = resolveReleaseArtifact(version, key);
            validateArtifact(key, artifact);
            result.put(key, new UpgradeArtifact(key.substring(0, key.indexOf('/')), key.substring(key.indexOf('/') + 1), artifact.url().trim(), artifact.sha256().trim().toLowerCase()));
        }
        return result;
    }

    private UpgradeArtifact resolveReleaseArtifact(String version, String key) {
        if (config.releaseBaseUrl().isBlank()) throw new IllegalArgumentException("artifact for " + key + " is required");
        var parts = key.split("/", 2);
        var releaseTag = config.releaseTagPrefix() + version;
        var stem = "remote-control-mcp-agent-" + version + "-" + parts[0] + "-" + parts[1];
        var name = stem + ".zip";
        var url = config.releaseBaseUrl() + "/" + releaseTag + "/" + name;
        try {
            String checksum;
            try {
                checksum = fetchChecksum(url + ".sha256");
            } catch (java.io.FileNotFoundException missingCurrentAsset) {
                url = config.releaseBaseUrl() + "/" + releaseTag + "/" + name.replace("remote-control-mcp-", "remote-connect-mcp-");
                checksum = fetchChecksum(url + ".sha256");
            }
            return new UpgradeArtifact(parts[0], parts[1], url, checksum);
        } catch (Exception exception) {
            throw new IllegalArgumentException("cannot resolve release artifact for " + key + ": "
                    + compactError(exception.getMessage()), exception);
        }
    }

    private String fetchChecksum(String url) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create(url)).timeout(DOWNLOAD_TIMEOUT).header("Accept", "text/plain").GET().build();
        var future = http.sendAsync(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.US_ASCII));
        HttpResponse<String> response;
        try { response = future.get(DOWNLOAD_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS); }
        catch (TimeoutException exception) { future.cancel(true); throw new IOException("checksum request timed out", exception); }
        catch (ExecutionException exception) { throw new IOException("checksum request failed", exception.getCause()); }
        if (response.statusCode() == 404) throw new java.io.FileNotFoundException("checksum endpoint returned HTTP 404");
        if (response.statusCode() != 200) throw new IOException("checksum endpoint returned HTTP " + response.statusCode());
        if (!"https".equalsIgnoreCase(response.uri().getScheme())) throw new IOException("checksum endpoint redirected to a non-HTTPS URL");
        var value = response.body().trim().split("\\s+", 2)[0].toLowerCase();
        if (!SHA256.matcher(value).matches()) throw new IOException("checksum endpoint returned an invalid SHA-256");
        return value;
    }

    private static void validateArtifact(String key, UpgradeArtifact artifact) {
        if (artifact == null || artifact.url() == null || artifact.sha256() == null) throw new IllegalArgumentException("artifact for " + key + " is incomplete");
        var uri = URI.create(artifact.url().trim());
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null) throw new IllegalArgumentException("artifact URL for " + key + " must use HTTPS");
        if (!SHA256.matcher(artifact.sha256().trim()).matches()) throw new IllegalArgumentException("artifact SHA-256 for " + key + " is invalid");
    }

    private static List<MachineView> selectMachines(List<String> requested, List<MachineView> machines,
                                                    boolean includeOffline) {
        if (requested == null || requested.isEmpty()) {
            // Offline Agents are deliberately included in the durable target
            // set by default.  They cannot receive an offer until their next
            // heartbeat. The deferred target remains visible in this round;
            // automatic discovery creates a catch-up round after reconnect.
            return includeOffline ? List.copyOf(machines)
                    : machines.stream().filter(MachineView::online).toList();
        }
        var byId = machines.stream().collect(java.util.stream.Collectors.toMap(MachineView::id, value -> value));
        var result = new ArrayList<MachineView>();
        for (var raw : requested) {
            var id = raw == null ? "" : raw.trim();
            if (id.isBlank()) continue;
            var machine = byId.get(id);
            if (machine == null) throw new IllegalArgumentException("machine not found: " + id);
            if (!includeOffline && !machine.online()) continue;
            if (result.stream().noneMatch(value -> value.id().equals(id))) result.add(machine);
        }
        return result;
    }

    private static int normalizePositive(Integer value, int defaultValue, int maximum) {
        var result = value == null || value <= 0 ? defaultValue : value;
        if (result > maximum) result = maximum;
        return result;
    }

    private static String normalizeVersion(String value) {
        var result = value == null ? "" : value.trim();
        if (!VERSION.matcher(result).matches()) throw new IllegalArgumentException("version must be a release tag such as v1.3.0");
        return result;
    }

    private static String platform(String os, String arch) {
        var normalizedOs = os == null ? "" : os.trim().toLowerCase();
        var normalizedArch = arch == null ? "" : arch.trim().toLowerCase();
        if (!("linux".equals(normalizedOs) || "windows".equals(normalizedOs)) || !("amd64".equals(normalizedArch) || "arm64".equals(normalizedArch))) {
            throw new IllegalArgumentException("unsupported Agent platform: " + normalizedOs + "/" + normalizedArch);
        }
        return normalizedOs + "/" + normalizedArch;
    }

    /** Optional companions follow the machine's installed capabilities, not just its platform. */
    static List<UpgradeComponentPlan> componentsForMachine(
            Map<String, List<UpgradeComponentPlan>> plans, MachineView machine) {
        return plans.getOrDefault(platform(machine.os(), machine.arch()), List.of()).stream()
                .filter(plan -> meetsMinimumAgentVersion(machine.version(), plan.minAgentVersion()))
                .filter(plan -> switch (plan.component()) {
                    case "desktop-companion", "desktop" -> machine.capabilities().contains("desktop");
                    case "browser-agent", "browser" -> machine.capabilities().contains("browser");
                    default -> true;
                }).toList();
    }

    private static boolean meetsMinimumAgentVersion(String currentVersion, String minimumVersion) {
        if (minimumVersion == null || minimumVersion.isBlank()) return true;
        var current = parseOrderedVersion(currentVersion);
        var minimum = parseOrderedVersion(minimumVersion);
        if (current == null || minimum == null) return false;
        for (int index = 0; index < current.parts().length; index++) {
            if (current.parts()[index] != minimum.parts()[index]) {
                return current.parts()[index] > minimum.parts()[index];
            }
        }
        return !current.prerelease() || minimum.prerelease();
    }

    private static OrderedVersion parseOrderedVersion(String value) {
        var matcher = ORDERED_VERSION.matcher(value == null ? "" : value.trim());
        if (!matcher.matches()) return null;
        try {
            return new OrderedVersion(new int[]{Integer.parseInt(matcher.group(1)),
                    Integer.parseInt(matcher.group(2)), Integer.parseInt(matcher.group(3))},
                    matcher.group(4) != null);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private record OrderedVersion(int[] parts, boolean prerelease) { }

    private static Map<String, MachineView> machinesById(List<MachineView> values) {
        return values.stream().collect(java.util.stream.Collectors.toMap(MachineView::id, value -> value));
    }

    private static Target target(Campaign campaign, String machineId) {
        return campaign.targets.stream().filter(value -> value.machineId.equals(machineId)).findFirst().orElse(null);
    }

    private Campaign requiredMemory(String id) {
        var value = memory.get(id);
        if (value == null) throw new IllegalArgumentException("upgrade campaign not found: " + id);
        return value;
    }

    private static String requiredId(String id) {
        var value = id == null ? "" : id.trim();
        if (value.isBlank() || !SAFE_COMPONENT.matcher(value).matches()) throw new IllegalArgumentException("campaign id is invalid");
        return value;
    }

    private static UpgradeCampaignView view(Campaign campaign) {
        var targets = campaign.targets.stream().map(value -> new UpgradeTargetView(value.machineId, value.status,
                value.error == null || value.error.isBlank() ? null : value.error, value.attempts, value.updatedAt,
                value.finishedAt, value.leaseUntil, value.componentStatuses)).toList();
        return new UpgradeCampaignView(campaign.id, campaign.version, campaign.status, campaign.canaryCount, campaign.batchSize,
                campaign.activeLimit, campaign.artifacts, campaign.componentPlans, targets, campaign.createdAt,
                campaign.updatedAt, campaign.finishedAt);
    }

    private static Map<String, UpgradeArtifact> readArtifacts(String value) {
        if (value == null || value.isBlank()) return Map.of();
        var records = JsonCodec.read(value.getBytes(StandardCharsets.UTF_8), UpgradeArtifact[].class);
        var result = new LinkedHashMap<String, UpgradeArtifact>();
        for (var artifact : records) if (artifact != null && artifact.os() != null && artifact.arch() != null) result.put(platform(artifact.os(), artifact.arch()), artifact);
        return result;
    }

    /**
     * Resolve optional desktop/browser plans once at campaign creation. The
     * resulting JSON is immutable, so a later GitHub release change cannot
     * mutate an in-flight campaign or make two machines receive different
     * bytes. Explicit request plans win over the published manifest.
     */
    private Map<String, List<UpgradeComponentPlan>> resolveComponentPlans(
            String version, List<MachineView> machines,
            Map<String, List<UpgradeComponentPlan>> supplied) {
        var result = new LinkedHashMap<String, List<UpgradeComponentPlan>>();
        var platforms = machines.stream().map(value -> platform(value.os(), value.arch())).distinct().toList();
        for (var key : platforms) {
            var plans = supplied == null ? null : supplied.get(key);
            if (plans == null && supplied != null) plans = supplied.get(key.toLowerCase(java.util.Locale.ROOT));
            if (plans == null && manifests != null) {
                var parts = key.split("/", 2);
                plans = manifests.components(version, parts[0], parts[1]);
            }
            if (plans == null || plans.isEmpty()) continue;
            var normalized = new ArrayList<UpgradeComponentPlan>();
            var names = new java.util.HashSet<String>();
            for (var plan : plans) {
                validateComponentPlan(key, plan);
                if (!names.add(plan.component())) throw new IllegalArgumentException("duplicate component plan: " + plan.component());
                normalized.add(plan);
            }
            result.put(key, List.copyOf(normalized));
        }
        return Map.copyOf(result);
    }

    private static void validateComponentPlan(String platform, UpgradeComponentPlan plan) {
        if (plan == null || !platform.equals(plan.os() + "/" + plan.arch())) {
            throw new IllegalArgumentException("component plan platform does not match " + platform);
        }
        if (plan.version().isBlank() || !VERSION.matcher(plan.version()).matches()) {
            throw new IllegalArgumentException("component version is invalid");
        }
        if (plan.minAgentVersion() != null && !plan.minAgentVersion().isBlank()
                && !VERSION.matcher(plan.minAgentVersion()).matches()) {
            throw new IllegalArgumentException("minimum Agent version is invalid");
        }
        if (plan.url().isBlank() || plan.url().length() > 4096
                || !SHA256.matcher(plan.sha256()).matches()) {
            throw new IllegalArgumentException("component artifact is incomplete");
        }
        var uri = URI.create(plan.url());
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                || uri.getUserInfo() != null || uri.getFragment() != null) {
            throw new IllegalArgumentException("component artifact URL must use HTTPS");
        }
        var path = uri.getPath() == null ? "" : uri.getPath().toLowerCase(java.util.Locale.ROOT);
        if (!path.endsWith(".zip")) throw new IllegalArgumentException("component artifact must be a ZIP bundle");
        var policy = plan.restartPolicy().toLowerCase(java.util.Locale.ROOT);
        if (!("drain-and-restart".equals(policy) || "restart".equals(policy) || "manual".equals(policy))) {
            throw new IllegalArgumentException("unsupported component restart policy");
        }
        if ("agent-updater".equals(plan.component()) && !"manual".equals(policy)) {
            throw new IllegalArgumentException("Agent updater must use the manual restart policy");
        }
        if (plan.bytes() != null && (plan.bytes() < 0 || plan.bytes() > 256L * 1024 * 1024)) {
            throw new IllegalArgumentException("component artifact exceeds 256 MiB");
        }
    }

    private static Map<String, List<UpgradeComponentPlan>> readComponentPlans(String value) {
        if (value == null || value.isBlank()) return Map.of();
        try {
            var raw = JsonCodec.read(value.getBytes(StandardCharsets.UTF_8), Map.class);
            if (raw == null || raw.isEmpty()) return Map.of();
            var result = new LinkedHashMap<String, List<UpgradeComponentPlan>>();
            raw.forEach((key, entry) -> {
                if (!(entry instanceof List<?> values)) return;
                var plans = values.stream()
                        .map(item -> JsonCodec.write(item))
                        .map(bytes -> JsonCodec.read(bytes, UpgradeComponentPlan.class))
                        .toList();
                result.put(String.valueOf(key).toLowerCase(java.util.Locale.ROOT), List.copyOf(plans));
            });
            return Map.copyOf(result);
        } catch (RuntimeException ignored) {
            return Map.of();
        }
    }

    private static Map<String, String> readStringMap(String value) {
        if (value == null || value.isBlank()) return Map.of();
        try {
            var raw = JsonCodec.read(value.getBytes(StandardCharsets.UTF_8), Map.class);
            if (raw == null || raw.isEmpty()) return Map.of();
            var result = new LinkedHashMap<String, String>();
            raw.forEach((key, entry) -> {
                if (key != null && entry != null) result.put(String.valueOf(key), String.valueOf(entry));
            });
            return Map.copyOf(result);
        } catch (RuntimeException ignored) {
            return Map.of();
        }
    }

    private static Instant instant(java.sql.ResultSet rs, String name) throws java.sql.SQLException {
        var value = rs.getTimestamp(name);
        return value == null ? null : value.toInstant();
    }

    private static java.sql.Timestamp timestamp(Instant value) { return value == null ? null : java.sql.Timestamp.from(value); }

    private static String compactError(String value) {
        var result = value == null || value.isBlank() ? "upgrade failed" : SensitiveValueRedactor.redact(value.trim());
        return result.length() <= 4096 ? result : result.substring(0, 4096);
    }

    private void signalChange() {
        if (changes != null) changes.signalGlobal();
    }

    private void audit(String eventType, String actor, String agentId, String outcome, String detail) {
        if (audit != null) audit.record(eventType, actor, agentId, null, null, outcome, detail);
    }

    /** Wake only Agents participating in a campaign; no fleet-wide timer is needed. */
    private void signalTargets(List<UpgradeTargetView> targets) {
        if (wakes == null || targets == null) return;
        targets.stream().map(UpgradeTargetView::machineId).filter(Objects::nonNull)
                .filter(value -> !value.isBlank()).distinct().forEach(wakes::signal);
    }

    private static final class Campaign {
        private final String id;
        private final String version;
        private String status;
        private final int canaryCount;
        private final int batchSize;
        private int activeLimit;
        private final Map<String, UpgradeArtifact> artifacts;
        private final Map<String, List<UpgradeComponentPlan>> componentPlans;
        private final List<Target> targets;
        private final Instant createdAt;
        private Instant updatedAt;
        private Instant finishedAt;

        private Campaign(String id, String version, String status, int canaryCount, int batchSize, int activeLimit,
                         Map<String, UpgradeArtifact> artifacts, Map<String, List<UpgradeComponentPlan>> componentPlans,
                         List<Target> targets, Instant createdAt,
                         Instant updatedAt, Instant finishedAt) {
            this.id = id; this.version = version; this.status = status; this.canaryCount = canaryCount; this.batchSize = batchSize;
            this.activeLimit = activeLimit; this.artifacts = new LinkedHashMap<>(artifacts);
            this.componentPlans = componentPlans == null ? Map.of() : componentPlans.entrySet().stream()
                    .collect(java.util.stream.Collectors.toUnmodifiableMap(Map.Entry::getKey,
                            entry -> entry.getValue() == null ? List.of() : List.copyOf(entry.getValue())));
            this.targets = targets;
            this.createdAt = createdAt; this.updatedAt = updatedAt; this.finishedAt = finishedAt;
        }
    }

    private static final class Target {
        private final String machineId;
        private String status;
        private String error;
        private int attempts;
        private Instant updatedAt;
        private Instant finishedAt;
        private Instant leaseUntil;
        private Map<String, String> componentStatuses;

        private Target(String machineId, String status, String error, int attempts, Instant updatedAt, Instant finishedAt, Instant leaseUntil) {
            this(machineId, status, error, attempts, updatedAt, finishedAt, leaseUntil, Map.of());
        }

        private Target(String machineId, String status, String error, int attempts, Instant updatedAt, Instant finishedAt, Instant leaseUntil,
                       Map<String, String> componentStatuses) {
            this.machineId = machineId; this.status = status; this.error = error == null ? "" : error; this.attempts = attempts;
            this.updatedAt = updatedAt; this.finishedAt = finishedAt; this.leaseUntil = leaseUntil;
            this.componentStatuses = componentStatuses == null ? Map.of() : Map.copyOf(componentStatuses);
        }
    }
}
