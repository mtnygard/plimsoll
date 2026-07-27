const state = { revision: 0, payload: null };
const token = window.PLIMSOLL_STUDY_TOKEN;
const byId = id => document.getElementById(id);

function toast(message) {
  const node = byId("toast");
  node.textContent = message;
  node.classList.add("show");
  setTimeout(() => node.classList.remove("show"), 3500);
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
  return [target.entity, target.id, target.resource || "", target.field].join(" · ");
}

function input(card, name) {
  return card.querySelector(`[data-field="${name}"]`);
}

function resourceCard(resource, decisions) {
  const card = document.createElement("article");
  card.className = "card resource";
  card.dataset.id = resource.id;
  const capacity = resource.capacity || {};
  card.innerHTML = `
    <div class="card-top">
      <div><span class="badge">${resource["candidate-type"] || "service"}</span><h3>${resource.id}</h3></div>
      <label>Include <input data-field="included" type="checkbox"></label>
    </div>
    <div class="fields">
      <label>Resource kind
        <select data-field="kind"><option value="queue">queue</option><option value="delay">delay</option><option value="msc">msc</option></select>
      </label>
      <label>Servers
        <input data-field="servers" type="number" min="1" step="1" value="${resource.servers || capacity.median || resource.instances || 1}">
      </label>
      <label class="wide">Capacity evidence
        <input disabled value="${capacity["constant?"] ? "constant" : capacity.min != null ? `${capacity.min} / ${capacity.median} / ${capacity.max}` : "missing"}">
      </label>
    </div>`;
  hydrate(card, "resource", resource.id, decisions);
  return card;
}

function workloadCard(workload, decisions) {
  const card = document.createElement("article");
  card.className = "card workload";
  card.dataset.id = workload.id;
  const demands = Object.entries(workload.demands || {}).map(([resource, demand]) => `
    <div class="demand" data-resource="${resource}">
      <strong>${resource}</strong>
      <label>Visits<input data-field="visits" type="number" min="0" step="any" value="${demand.visits ?? ""}"></label>
      <label>Service time (s)<input data-field="service-time" type="number" min="0" step="any" value="${demand["service-time"] ?? ""}"></label>
    </div>`).join("");
  card.innerHTML = `
    <div class="card-top">
      <div><span class="badge">open workload</span><h3>${workload.id}</h3><small>${workload.operation || ""}</small></div>
      <label>Include <input data-field="included" type="checkbox"></label>
    </div>
    <div class="fields">
      <label>Type<select data-field="type"><option value="open">open</option></select></label>
      <label>Arrival rate (/s)<input data-field="arrival-rate" type="number" min="0" step="any" value="${workload["arrival-rate"] ?? ""}"></label>
      <label class="wide">Route<input data-field="route" value="${(workload.route || []).join(", ")}"></label>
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

function render(payload) {
  state.payload = payload;
  state.revision = payload.revision;
  byId("study-title").textContent = payload.study;
  byId("study-status").textContent = "Measured facts and analyst decisions remain separate, inspectable artifacts.";
  byId("stage").textContent = payload.readiness.ready ? "Ready for baseline" : "Review";
  byId("evidence-count").textContent = (payload.evidence?.observations || []).length;
  byId("blocking-count").textContent = payload.readiness.blockingCount;
  byId("revision").textContent = payload.revision;
  const decisions = payload.assumptions?.decisions || [];
  byId("resources").replaceChildren(...payload.discovery.resources.map(r => resourceCard(r, decisions)));
  byId("workloads").replaceChildren(...payload.discovery.workloads.map(w => workloadCard(w, decisions)));
  const unresolved = payload.readiness.blocking || [];
  byId("unresolved").innerHTML = unresolved.length
    ? unresolved.map(t => `<div class="list-item">${fieldTarget(t)}</div>`).join("")
    : `<div class="empty">All required decisions are resolved.</div>`;
  const proposals = payload.agentProposals?.proposals || [];
  byId("proposals").innerHTML = proposals.length
    ? proposals.map(p => `<div class="list-item"><strong>${fieldTarget(p.target)}</strong><br>${p.rationale}</div>`).join("")
    : "No proposal artifact imported.";
  byId("accept-baseline").disabled = !payload.readiness.ready;
}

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

byId("save-review").addEventListener("click", async () => {
  try {
    await api("/api/study/reviews", {
      method: "POST",
      body: JSON.stringify({ expectedRevision: state.revision, decisions: collectDecisions() })
    });
    await load();
    toast("Review saved as a new immutable revision.");
  } catch (error) { toast(error.message); }
});

byId("accept-baseline").addEventListener("click", async () => {
  try {
    const result = await api("/api/study/baselines", {
      method: "POST",
      body: JSON.stringify({ expectedRevision: state.revision })
    });
    byId("run-section").hidden = false;
    byId("run-result").textContent = JSON.stringify(orderedRun(result), null, 2);
    await load();
    toast("Baseline accepted and solved.");
  } catch (error) {
    toast(error.body?.blocking ? `${error.message}: ${error.body.blocking.length} blockers` : error.message);
  }
});

load().catch(error => toast(error.message));
