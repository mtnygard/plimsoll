const state = { revision: 0, payload: null };
const token = window.PLIMSOLL_STUDY_TOKEN;
const byId = id => document.getElementById(id);

function status(message, tone = "") {
  byId("study-status").textContent = message;
  byId("study-status").className = tone;
}

function escapeHtml(value) {
  return String(value).replaceAll("&", "&amp;").replaceAll("<", "&lt;").replaceAll('"', "&quot;");
}

async function api(path, options = {}) {
  const response = await fetch(path, {
    ...options,
    headers: {
      "Content-Type": "application/json",
      "X-Plimsoll-Study-Token": token,
      ...(options.headers || {})
    }
  });
  const body = await response.json();
  if (!response.ok) {
    const error = new Error(body.error || `HTTP ${response.status}`);
    error.body = body;
    throw error;
  }
  return body;
}

function fieldTarget(target) {
  if (target.id === "*") return `Include at least one ${target.entity}.`;
  if (target.field === "included") return `Decide whether to include ${target.id}.`;
  const field = target.field.replaceAll("-", " ");
  return [target.id, target.resource, field].filter(Boolean).join(" · ");
}

function input(card, name) {
  return card.querySelector(`[data-field="${name}"]`);
}

function resourceCard(resource, decisions) {
  const card = document.createElement("article");
  card.className = "resource";
  card.dataset.id = resource.id;
  const capacity = resource.capacity || {};
  const observed = capacity["constant?"] ? `${capacity.value ?? capacity.median} (constant)`
    : capacity.min != null ? `${capacity.min}–${capacity.max} (median ${capacity.median})` : "Unavailable";
  card.innerHTML = `
    <label class="include">
      <input data-field="included" type="checkbox">
      <span>${escapeHtml(resource.id)}<small>${escapeHtml(resource["candidate-type"] || "service")}</small></span>
    </label>
    <label>Kind
      <select data-field="kind"><option value="queue">Queue</option><option value="delay">Delay</option><option value="msc">MSC</option></select>
    </label>
    <label>Servers
      <input data-field="servers" type="number" min="1" step="1" value="${resource.servers || capacity.median || resource.instances || 1}">
    </label>
    <p class="capacity"><span>Observed servers</span>${escapeHtml(observed)}</p>`;
  hydrate(card, "resource", resource.id, decisions);
  return card;
}

function workloadCard(workload, decisions) {
  const card = document.createElement("article");
  card.className = "workload";
  card.dataset.id = workload.id;
  const demands = Object.entries(workload.demands || {}).map(([resource, demand]) => `
    <div class="demand" data-resource="${escapeHtml(resource)}">
      <strong>${escapeHtml(resource)}</strong>
      <label>Visits<input data-field="visits" type="number" min="0" step="any" value="${demand.visits ?? ""}"></label>
      <label>Service time (s)<input data-field="service-time" type="number" min="0" step="any" value="${demand["service-time"] ?? ""}"></label>
    </div>`).join("");
  card.innerHTML = `
    <label class="include">
      <input data-field="included" type="checkbox">
      <span>${escapeHtml(workload.id)}<small>Open workload${workload.operation ? " · " + escapeHtml(workload.operation) : ""}</small></span>
    </label>
    <div class="workload-fields">
      <label>Arrival rate (/s)<input data-field="arrival-rate" type="number" min="0" step="any" value="${workload["arrival-rate"] ?? ""}"></label>
      <label>Route (comma-separated)<input data-field="route" value="${escapeHtml((workload.route || []).join(", "))}"></label>
      ${demands}
    </div>`;
  hydrate(card, "workload", workload.id, decisions);
  return card;
}

function hydrate(card, entity, id, decisions) {
  const relevant = decisions.filter(d => d.target.entity === entity && d.target.id === id && !d.target.resource);
  relevant.forEach(decision => {
    const control = input(card, decision.target.field);
    if (!control) return;
    if (decision.target.field === "included") control.checked = decision.value === true;
    else if (decision.target.field === "route" && Array.isArray(decision.value)) control.value = decision.value.join(", ");
    else if (decision.value != null) control.value = decision.value;
  });
  decisions.filter(d => d.target.entity === entity && d.target.id === id && d.target.resource)
    .forEach(decision => {
      const row = card.querySelector(`[data-resource="${CSS.escape(decision.target.resource)}"]`);
      const control = row && input(row, decision.target.field);
      if (control && decision.value != null) control.value = decision.value;
    });
}

function decision(target, value) {
  return { target, disposition: "accepted", value, rationale: "Analyst review" };
}

function collectDecisions() {
  const decisions = [];
  document.querySelectorAll(".resource").forEach(card => {
    const id = card.dataset.id;
    const included = input(card, "included").checked;
    decisions.push(decision({ entity: "resource", id, field: "included" }, included));
    if (included) {
      decisions.push(decision({ entity: "resource", id, field: "kind" }, input(card, "kind").value));
      decisions.push(decision({ entity: "resource", id, field: "servers" }, Number(input(card, "servers").value)));
    }
  });
  document.querySelectorAll(".workload").forEach(card => {
    const id = card.dataset.id;
    const included = input(card, "included").checked;
    decisions.push(decision({ entity: "workload", id, field: "included" }, included));
    if (!included) return;
    const route = input(card, "route").value.split(",").map(x => x.trim()).filter(Boolean);
    decisions.push(decision({ entity: "workload", id, field: "type" }, "open"));
    decisions.push(decision({ entity: "workload", id, field: "arrival-rate" }, Number(input(card, "arrival-rate").value)));
    decisions.push(decision({ entity: "workload", id, field: "route" }, route));
    card.querySelectorAll(".demand").forEach(row => {
      const resource = row.dataset.resource;
      decisions.push(decision({ entity: "workload", id, resource, field: "visits" }, Number(input(row, "visits").value)));
      decisions.push(decision({ entity: "workload", id, resource, field: "service-time" }, Number(input(row, "service-time").value)));
    });
  });
  return decisions;
}

function updateActions() {
  const ready = state.payload?.readiness.ready && !state.dirty;
  byId("accept-baseline").disabled = !ready || state.busy;
  byId("save-review").disabled = !state.payload || state.busy;
  byId("accept-baseline").classList.toggle("primary", !!ready);
  byId("save-review").classList.toggle("primary", !ready);
  byId("resources").inert = byId("workloads").inert = !!state.busy;
}

function render(payload) {
  state.payload = payload;
  state.revision = payload.revision;
  state.dirty = false;
  byId("study-title").textContent = payload.study;
  const count = payload.evidence?.observations?.length || 0;
  byId("study-info").textContent = `Revision ${payload.revision} · ${count} observations`;
  status(payload.readiness.ready
    ? "Review saved. You can accept this revision as a baseline."
    : "Check the resources and workloads to include, then save your review.");
  const decisions = payload.assumptions?.decisions || [];
  byId("resource-section").hidden = byId("workload-section").hidden = false;
  byId("resources").replaceChildren(...payload.discovery.resources.map(r => resourceCard(r, decisions)));
  byId("workloads").replaceChildren(...payload.discovery.workloads.map(w => workloadCard(w, decisions)));
  const unresolved = payload.readiness.blocking || [];
  byId("pending").hidden = !unresolved.length;
  byId("blocking-count").textContent = `${unresolved.length} pending decision${unresolved.length === 1 ? "" : "s"} in revision ${payload.revision}`;
  byId("unresolved").innerHTML = unresolved.map(t => `<li>${escapeHtml(fieldTarget(t))}</li>`).join("");
  const proposals = payload.agentProposals?.proposals || [];
  byId("proposal-section").hidden = !proposals.length;
  byId("proposals").innerHTML = proposals.map(p =>
    `<li><strong>${escapeHtml(fieldTarget(p.target))}</strong> ${escapeHtml(p.rationale)}</li>`).join("");
  updateActions();
}

document.querySelector("main").addEventListener("input", () => {
  state.dirty = true;
  status("Save your changes before accepting a baseline.", "warning");
  updateActions();
});

function orderedRun(result) {
  const run = result.result || {};
  return {
    valid: run.valid,
    solved: run.solved !== false,
    stable: run.stable,
    approximate: run.approximate,
    checks: run.checks,
    warnings: run.warnings,
    bottleneck: run.bottleneck,
    classes: run.classes,
    resources: run.nodes,
    observedComparisons: result.comparisons
  };
}

async function load() {
  render(await api("/api/study/discovery"));
}

async function submitReview(accept) {
  if (!accept) {
    for (const field of document.querySelectorAll("article input:not([type=checkbox])")) {
      if (!input(field.closest("article"), "included").checked) continue;
      field.required = true;
      if (!field.reportValidity()) return;
    }
  }
  state.busy = true;
  updateActions();
  status(accept ? "Solving baseline…" : "Saving review…");
  try {
    const body = {expectedRevision: state.revision};
    if (!accept) body.decisions = collectDecisions();
    const result = await api(accept ? "/api/study/baselines" : "/api/study/reviews", {
      method: "POST", body: JSON.stringify(body)
    });
    await load();
    if (accept) {
      const run = result.result;
      const summary = [];
      if (!run.valid || run.solved === false) summary.push("Solve failed");
      else {
        summary.push(run.stable ? "Stable" : "Unstable");
        if (run.approximate) summary.push("Approximate");
        if (run.checks?.passed === false) summary.push("Checks failed");
        if (run.warnings?.length) summary.push(`Warnings (${run.warnings.length})`);
        if (run.bottleneck) summary.push(`Highest utilization at ${run.bottleneck.resource}`);
      }
      byId("run-section").hidden = false;
      byId("baseline-name").textContent = result.model;
      byId("run-summary").textContent = summary.join(" · ");
      byId("run-result").textContent = JSON.stringify(orderedRun(result), null, 2);
      status("Baseline accepted.");
    } else if (!state.payload.readiness.ready) {
      status("Review saved. Resolve the pending decisions to accept a baseline.", "warning");
      byId("pending").open = true;
    }
  } catch (error) {
    status(error.message, "error");
  } finally {
    state.busy = false;
    updateActions();
  }
}

byId("save-review").addEventListener("click", () => submitReview(false));
byId("accept-baseline").addEventListener("click", () => submitReview(true));
load().catch(error => {
  byId("study-title").textContent = "Study unavailable";
  status(error.body?.code === "discovery-not-found" ? "Import telemetry before reviewing this study." : error.message, "error");
});
