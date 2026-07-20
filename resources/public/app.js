const state = {
  graph: null,
  ranks: [],
  classColors: new Map(),
  layoutFrame: null,
  orientation: 'horizontal',
  positions: new Map(),
  sceneWidth: 1,
  sceneHeight: 1,
  viewport: { x: 0, y: 0, scale: 1 },
  autoFit: false,
  viewportInitialized: false,
  pan: null,
  parameters: null,
  solvedParameters: null,
  dirty: false,
  editingNodeId: null,
  lastData: null
};
const $ = (selector) => document.querySelector(selector);
const palette = ['#166a52', '#b77a29', '#526d89', '#8b5b91', '#b84d42'];

const iconPaths = {
  cpu: '<rect x="3" y="3" width="18" height="18" rx="3"/><rect x="8" y="8" width="8" height="8" rx="1"/><path d="M9 1v2m6-2v2M9 21v2m6-2v2M1 9h2m-2 6h2m18-6h2m-2 6h2"/>',
  database: '<ellipse cx="12" cy="5" rx="8" ry="3"/><path d="M4 5v7c0 1.7 3.6 3 8 3s8-1.3 8-3V5M4 12v7c0 1.7 3.6 3 8 3s8-1.3 8-3v-7"/>',
  storage: '<path d="M3 7h18l-2-4H5L3 7Zm0 0v12a2 2 0 0 0 2 2h14a2 2 0 0 0 2-2V7M9 12h6"/>',
  network: '<circle cx="12" cy="12" r="3"/><circle cx="5" cy="5" r="2"/><circle cx="19" cy="5" r="2"/><circle cx="5" cy="19" r="2"/><circle cx="19" cy="19" r="2"/><path d="m7 7 3 3m4 0 3-3m-7 7-3 3m7-3 3 3"/>',
  delay: '<circle cx="12" cy="12" r="9"/><path d="M12 7v5l3 2"/>',
  cluster: '<rect x="3" y="4" width="7" height="7" rx="2"/><rect x="14" y="4" width="7" height="7" rx="2"/><rect x="8.5" y="14" width="7" height="7" rx="2"/><path d="M7 11v2h10v-2M12 13v1"/>',
  open: '<path d="M3 12h13m-4-4 4 4-4 4"/><path d="M19 5v14"/>',
  closed: '<circle cx="9" cy="8" r="3"/><circle cx="17" cy="9" r="2.5"/><path d="M3 20c.5-4 2.5-6 6-6s5.5 2 6 6m0-5c3 0 5 1.7 5.5 5"/>',
  service: '<path d="M12 2 4 6v12l8 4 8-4V6l-8-4Z"/><path d="m4 6 8 4 8-4m-8 4v12"/>'
};

function icon(type) {
  return `<span class="node-icon"><svg viewBox="0 0 24 24" aria-hidden="true">${iconPaths[type] || iconPaths.service}</svg></span>`;
}

function metric(value, digits = 3) {
  if (value === null || value === undefined) return '—';
  if (Math.abs(value) >= 1000 || (Math.abs(value) > 0 && Math.abs(value) < .001)) return value.toExponential(2);
  return value.toFixed(digits).replace(/\.0+$|(?<=\.[0-9]*?)0+$/g, '');
}

function utilization(value, servers) {
  if (value === null || value === undefined) return '—';
  return `${metric((value / Math.max(servers, 1)) * 100, 1)}%`;
}

function duration(value) {
  if (value === null || value === undefined) return '—';
  if (value < 1) return `${metric(value * 1000)} ms`;
  return `${metric(value)} s`;
}

function title(value) { return value.replaceAll('-', ' ').replaceAll('_', ' '); }

function deepClone(value) { return JSON.parse(JSON.stringify(value)); }

function encodeEdn(value) {
  if (value === null || value === undefined) return 'nil';
  if (typeof value === 'number' || typeof value === 'boolean') return String(value);
  if (typeof value === 'string') return JSON.stringify(value);
  if (Array.isArray(value)) return `[${value.map(encodeEdn).join(' ')}]`;
  return `{${Object.entries(value).map(([key, item]) => `:${key} ${encodeEdn(item)}`).join(' ')}}`;
}

function inputValue(value) { return value === null || value === undefined ? '' : String(value); }

function numberField(label, value, attributes) {
  return `<label class="parameter-field"><span>${label}</span><input type="number" value="${inputValue(value)}" ${attributes}></label>`;
}

function inlineNumberField(label, value, attributes) {
  return `<label class="inline-field"><span>${label}</span><input type="number" value="${inputValue(value)}" ${attributes}></label>`;
}

function renderParameterEditor() {
  if (!state.parameters) return;
  const resources = state.parameters.resources.map(resource => `<section class="parameter-group">
    <h3>${title(resource.id)}</h3><p class="parameter-group-kind">Service station</p>
    <div class="parameter-grid">${numberField('Servers', resource.servers, `min="1" step="1" required data-scope="resource" data-id="${resource.id}" data-field="servers"`)}</div>
  </section>`).join('');
  const classes = state.parameters.classes.map(workload => {
    const workloadFields = workload.type === 'open'
      ? numberField('Arrival rate / sec', workload.arrivalRate, `min="0" step="any" required data-scope="class" data-id="${workload.id}" data-field="arrivalRate"`)
      : numberField('Customers', workload.customers, `min="0" step="1" required data-scope="class" data-id="${workload.id}" data-field="customers"`) +
        numberField('Think time (sec)', workload.thinkTime, `min="0" step="any" required data-scope="class" data-id="${workload.id}" data-field="thinkTime"`);
    const demands = workload.demands.map(demand => `<div class="demand-row">
      <span class="demand-name" title="${title(demand.resourceId)}">${title(demand.resourceId)}</span>
      ${numberField('Visits', demand.visits, `min="0" step="any" required data-scope="demand" data-class-id="${workload.id}" data-resource-id="${demand.resourceId}" data-field="visits"`)}
      ${numberField('Service (sec)', demand.serviceTime, `min="0" step="any" required data-scope="demand" data-class-id="${workload.id}" data-resource-id="${demand.resourceId}" data-field="serviceTime"`)}
    </div>`).join('');
    return `<section class="parameter-group">
      <h3>${title(workload.id)}</h3><p class="parameter-group-kind">${workload.type} workload</p>
      <div class="parameter-grid">${workloadFields}${numberField('Response SLA (sec)', workload.responseTimeSla, `min="0.000001" step="any" placeholder="Optional" data-scope="class" data-id="${workload.id}" data-field="responseTimeSla"`)}</div>
      <div class="demand-list"><div class="demand-list-title">Service demand</div>${demands}</div>
    </section>`;
  }).join('');
  $('#parameter-fields').innerHTML = `<p class="parameter-group-kind">Station capacity</p>${resources}<p class="parameter-group-kind">Workloads and demand</p>${classes}`;
}

function renderNode(node) {
  const unavailable = node.saturated ? '∞' : '—';
  const metrics = node.metrics ? `
    <div class="metrics">
      <div class="metric"><span>Utilization</span><strong>${utilization(node.metrics.utilization, node.servers)}</strong></div>
      <div class="metric"><span>Queue length</span><strong>${node.metrics.queueLength == null ? unavailable : metric(node.metrics.queueLength)}</strong></div>
      <div class="metric"><span>Residence</span><strong>${node.metrics.residenceTime == null ? unavailable : duration(node.metrics.residenceTime)}</strong></div>
      <div class="metric"><span>Per server</span><strong>${utilization(node.metrics.utilizationPerServer, 1)}</strong></div>
    </div>` : '<p class="empty-metrics">Run the solver to populate<br>station metrics.</p>';
  return `<article class="node ${node.saturated ? 'saturated' : ''}" data-node-id="${node.id}" tabindex="0" title="Click to edit parameters">
    <div class="node-top"><div class="node-identity">${icon(node.serviceType)}<div><h3>${title(node.label)}</h3><div class="node-type">${node.serviceType} · ${node.kind}</div></div></div><div class="node-badges"><span class="server-badge">${node.servers}×</span></div></div>
    ${node.saturated ? '<div class="node-alert">Over capacity</div>' : ''}
    ${metrics}</article>`;
}

function renderWorkload(workload) {
  const parameters = state.parameters?.classes.find(item => item.id === workload.classId);
  const color = state.classColors.get(workload.classId) || palette[0];
  const sla = parameters ? parameters.responseTimeSla : workload.responseTimeSla;
  const slaClass = state.dirty ? 'pending' : workload.slaMet === true ? 'met' : workload.slaMet === false ? 'missed' : '';
  const slaLabel = sla == null ? 'No SLA' : state.dirty ? 'Awaiting solve' : workload.slaMet === true ? 'SLA met' : workload.slaMet === false ? 'SLA missed' : 'Not solved';
  const slaDetail = sla == null ? '' : state.dirty ? duration(sla) : `${duration(workload.responseTime)} / ${duration(sla)}`;
  const workloadFacts = workload.workloadType === 'open'
    ? `<div><span>Arrival rate</span><strong class="workload-primary">${metric(parameters?.arrivalRate ?? workload.arrivalRate)} / sec</strong></div>
       <div><span>Response</span><strong>${duration(workload.responseTime)}</strong></div>`
    : `<div><span>Population</span><strong class="workload-primary">${parameters?.customers ?? workload.customers} users</strong></div>
       <div><span>Think time</span><strong class="workload-secondary">${duration(parameters?.thinkTime ?? workload.thinkTime)}</strong></div>`;
  return `<article class="node workload-node workload-${workload.workloadType} sla-${slaClass}" data-node-id="${workload.id}" data-class-id="${workload.classId}" tabindex="0" title="Click to edit parameters" style="--workload-color:${color}">
    <div class="node-top"><div class="node-identity">${icon(workload.workloadType)}<div><h3>${title(workload.label)}</h3><div class="node-type">${workload.workloadType === 'open' ? 'Inbound arrivals' : 'Circulating population'}</div></div></div><span class="source-badge">Source</span></div>
    <div class="workload-facts">${workloadFacts}</div>
    <div class="workload-sla"><strong>${slaLabel}</strong><span>${slaDetail}</span></div>
  </article>`;
}

function workloadEditor(workload) {
  const parameters = state.parameters.classes.find(item => item.id === workload.classId);
  const fields = parameters.type === 'open'
    ? inlineNumberField('Arrival / sec', parameters.arrivalRate, `min="0" step="any" required data-scope="class" data-id="${parameters.id}" data-field="arrivalRate"`)
    : inlineNumberField('Customers', parameters.customers, `min="0" step="1" required data-scope="class" data-id="${parameters.id}" data-field="customers"`) +
      inlineNumberField('Think time (sec)', parameters.thinkTime, `min="0" step="any" required data-scope="class" data-id="${parameters.id}" data-field="thinkTime"`);
  return `${fields}${inlineNumberField('Response SLA (sec)', parameters.responseTimeSla, `min="0.000001" step="any" placeholder="Optional" data-scope="class" data-id="${parameters.id}" data-field="responseTimeSla"`)}`;
}

function stationEditor(resourceId) {
  const resource = state.parameters.resources.find(item => item.id === resourceId);
  const demands = state.parameters.classes.flatMap(workload => {
    const demand = workload.demands.find(item => item.resourceId === resourceId);
    if (!demand) return [];
    const color = state.classColors.get(workload.id) || palette[0];
    return [`<div class="inline-demand-row">
      <div class="inline-demand-name"><i style="background:${color}"></i>${title(workload.id)}</div>
      ${inlineNumberField('Visits', demand.visits, `min="0" step="any" required data-scope="demand" data-class-id="${workload.id}" data-resource-id="${resourceId}" data-field="visits"`)}
      ${inlineNumberField('Service (sec)', demand.serviceTime, `min="0" step="any" required data-scope="demand" data-class-id="${workload.id}" data-resource-id="${resourceId}" data-field="serviceTime"`)}
    </div>`];
  });
  const demandEditor = demands.length
    ? `<details class="inline-demands"><summary>Workload demands <span>${demands.length}</span></summary><div>${demands.join('')}</div></details>`
    : '<p class="inline-empty">No workload demands at this station.</p>';
  return `${inlineNumberField('Servers', resource.servers, `min="1" step="1" required data-scope="resource" data-id="${resource.id}" data-field="servers"`)}${demandEditor}`;
}

function inlineEditorMarkup(nodeId) {
  const workload = state.lastData.workloads.find(item => item.id === nodeId);
  const fields = workload ? workloadEditor(workload) : stationEditor(nodeId);
  return `<div class="inline-node-editor" role="group" aria-label="Edit ${title(workload?.label || nodeId)} parameters">
    <div class="inline-editor-heading"><strong>Parameters</strong><button type="button" class="inline-editor-close" aria-label="Finish editing">Done</button></div>
    <div class="inline-editor-fields">${fields}</div>
    <p class="inline-editor-note">Changes apply on the next solve.</p>
  </div>`;
}

function closeInlineEditor({focus = false} = {}) {
  const nodeId = state.editingNodeId;
  if (!nodeId) return;
  const card = document.querySelector(`[data-node-id="${CSS.escape(nodeId)}"]`);
  card?.querySelector('.inline-node-editor')?.remove();
  card?.classList.remove('editing');
  card?.setAttribute('aria-expanded', 'false');
  state.editingNodeId = null;
  if (focus) card?.focus();
}

function openInlineEditor(nodeId) {
  if (state.editingNodeId === nodeId) return;
  closeInlineEditor();
  if ($('#parameter-panel').classList.contains('open')) closeParameterPanel(false);
  const card = document.querySelector(`[data-node-id="${CSS.escape(nodeId)}"]`);
  if (!card) return;
  state.editingNodeId = nodeId;
  card.classList.add('editing');
  card.setAttribute('aria-expanded', 'true');
  card.insertAdjacentHTML('beforeend', inlineEditorMarkup(nodeId));
}

function toggleInlineEditor(nodeId) {
  if (state.editingNodeId === nodeId) closeInlineEditor({focus: true});
  else openInlineEditor(nodeId);
}

function renderClasses(classes) {
  $('#class-cards').innerHTML = classes.map(item => {
    const parameterClass = state.parameters?.classes.find(workload => workload.id === item.id);
    const sla = parameterClass ? parameterClass.responseTimeSla : item.responseTimeSla;
    const slaClass = state.dirty ? '' : item.slaMet === true ? 'sla-met' : item.slaMet === false ? 'sla-missed' : '';
    const slaLabel = sla == null ? 'No SLA set' : state.dirty ? 'SLA awaiting solve' : item.slaMet === true ? 'SLA met' : item.slaMet === false ? 'SLA missed' : 'SLA awaiting solve';
    const slaDetail = sla == null ? 'Add one in parameters' : `${duration(item.responseTime)} / ${duration(sla)}`;
    return `<article class="class-card ${slaClass}">
    <div class="class-title"><h3>${title(item.id)}</h3><span class="class-type">${item.type}</span></div>
    <div class="class-metrics"><div><span>Throughput</span><strong>${metric(item.throughput)}</strong></div><div><span>Response</span><strong>${duration(item.responseTime)}</strong></div><div><span>Queue</span><strong>${metric(item.queueLength)}</strong></div></div>
    <div class="sla-result"><strong>${slaLabel}</strong><span>${slaDetail}</span></div>
  </article>`;
  }).join('');
}

function buildRanks(nodes, edges) {
  const ids = nodes.map(node => node.id);
  const known = new Set(ids);
  const outgoing = new Map(ids.map(id => [id, []]));
  const indegree = new Map(ids.map(id => [id, 0]));
  edges.forEach(edge => {
    if (edge.closed || !known.has(edge.source) || !known.has(edge.target) || edge.source === edge.target) return;
    outgoing.get(edge.source).push(edge.target);
    indegree.set(edge.target, indegree.get(edge.target) + 1);
  });
  const queue = ids.filter(id => indegree.get(id) === 0);
  const rank = new Map(ids.map(id => [id, 0]));
  const processed = [];
  while (queue.length) {
    const id = queue.shift();
    processed.push(id);
    outgoing.get(id).forEach(target => {
      rank.set(target, Math.max(rank.get(target), rank.get(id) + 1));
      indegree.set(target, indegree.get(target) - 1);
      if (indegree.get(target) === 0) queue.push(target);
    });
  }
  if (processed.length !== ids.length) {
    ids.filter(id => !processed.includes(id)).forEach((id, index) => rank.set(id, index));
  }
  const values = [...new Set(ids.map(id => rank.get(id)))].sort((a, b) => a - b);
  return values.map(value => ids.filter(id => rank.get(id) === value));
}

function layoutNodes() {
  if (!state.graph) return;
  const cards = [...document.querySelectorAll('.node')];
  state.ranks = buildRanks(state.graph.nodes, state.graph.edges);
  const rankCount = Math.max(state.ranks.length, 1);
  const pad = 48;
  const nodeWidth = 230;
  const crossGap = 24;
  const rankGap = 118;
  cards.forEach(card => { card.style.width = `${nodeWidth}px`; });
  const nodeHeight = Math.max(196, ...cards.map(card => card.offsetHeight));
  const maxAcross = Math.max(1, ...state.ranks.map(group => group.length));
  if (state.orientation === 'horizontal') {
    state.sceneWidth = (pad * 2) + (rankCount * nodeWidth) + ((rankCount - 1) * rankGap);
    state.sceneHeight = (pad * 2) + (maxAcross * nodeHeight) + ((maxAcross - 1) * crossGap);
  } else {
    state.sceneWidth = (pad * 2) + (maxAcross * nodeWidth) + ((maxAcross - 1) * crossGap);
    state.sceneHeight = (pad * 2) + (rankCount * nodeHeight) + ((rankCount - 1) * rankGap);
  }
  const scene = $('#scene');
  scene.style.width = `${state.sceneWidth}px`;
  scene.style.height = `${state.sceneHeight}px`;
  state.positions = new Map();
  state.ranks.forEach((group, rank) => {
    const crossSize = (group.length * (state.orientation === 'horizontal' ? nodeHeight : nodeWidth)) + ((group.length - 1) * crossGap);
    const crossLimit = state.orientation === 'horizontal' ? state.sceneHeight : state.sceneWidth;
    const crossStart = (crossLimit - crossSize) / 2;
    group.forEach((id, index) => {
      const card = document.querySelector(`[data-node-id="${CSS.escape(id)}"]`);
      const x = state.orientation === 'horizontal'
        ? pad + (rank * (nodeWidth + rankGap))
        : crossStart + (index * (nodeWidth + crossGap));
      const y = state.orientation === 'horizontal'
        ? crossStart + (index * (nodeHeight + crossGap))
        : pad + (rank * (nodeHeight + rankGap));
      card.style.transform = `translate(${x}px, ${y}px)`;
      state.positions.set(id, { x, y, width: nodeWidth, height: card.offsetHeight });
    });
  });
}

function edgeColor(edge) {
  return state.classColors.get(edge.classId) || palette[0];
}

function drawEdges() {
  if (!state.graph) return;
  const svg = $('#edges');
  svg.setAttribute('viewBox', `0 0 ${state.sceneWidth} ${state.sceneHeight}`);
  const definitions = [...state.classColors.entries()].map(([classId, color], index) => `<marker id="arrow-${index}" markerWidth="7" markerHeight="7" refX="5.5" refY="3.5" orient="auto"><path d="M0,0 L7,3.5 L0,7 Z" fill="${color}" opacity=".8"/></marker>`).join('');
  svg.innerHTML = `<defs>${definitions}<marker id="arrow-default" markerWidth="7" markerHeight="7" refX="5.5" refY="3.5" orient="auto"><path d="M0,0 L7,3.5 L0,7 Z" fill="${palette[0]}" opacity=".8"/></marker></defs>` + state.graph.edges.map(edge => {
    const source = state.positions.get(edge.source);
    const target = state.positions.get(edge.target);
    if (!source || !target) return '';
    const forward = state.orientation === 'horizontal'
      ? target.x >= source.x + source.width - 4
      : target.y >= source.y + source.height - 4;
    let path, labelX, labelY;
    if (forward && state.orientation === 'horizontal') {
      const sx = source.x + source.width;
      const sy = source.y + source.height / 2;
      const tx = target.x;
      const ty = target.y + target.height / 2;
      const bend = Math.max(42, (tx - sx) * .5);
      path = `M ${sx} ${sy} C ${sx + bend} ${sy}, ${tx - bend} ${ty}, ${tx} ${ty}`;
      labelX = (sx + tx) / 2; labelY = ((sy + ty) / 2) - 8;
    } else if (forward) {
      const sx = source.x + source.width / 2;
      const sy = source.y + source.height;
      const tx = target.x + target.width / 2;
      const ty = target.y;
      const bend = Math.max(42, (ty - sy) * .5);
      path = `M ${sx} ${sy} C ${sx} ${sy + bend}, ${tx} ${ty - bend}, ${tx} ${ty}`;
      labelX = ((sx + tx) / 2) + 10; labelY = (sy + ty) / 2;
    } else if (state.orientation === 'horizontal') {
      const sx = source.x + source.width / 2;
      const sy = source.y + source.height;
      const tx = target.x + target.width / 2;
      const ty = target.y + target.height;
      const gutter = state.sceneHeight - 18;
      path = `M ${sx} ${sy} C ${sx} ${gutter}, ${tx} ${gutter}, ${tx} ${ty}`;
      labelX = (sx + tx) / 2; labelY = gutter - 8;
    } else {
      const sx = source.x + source.width;
      const sy = source.y + source.height / 2;
      const tx = target.x + target.width;
      const ty = target.y + target.height / 2;
      const gutter = state.sceneWidth - 18;
      path = `M ${sx} ${sy} C ${gutter} ${sy}, ${gutter} ${ty}, ${tx} ${ty}`;
      labelX = gutter - 8; labelY = (sy + ty) / 2;
    }
    const color = edgeColor(edge);
    const markerIndex = [...state.classColors.keys()].indexOf(edge.classId);
    const marker = markerIndex >= 0 ? `arrow-${markerIndex}` : 'arrow-default';
    const description = [edge.classId, `${edge.source} to ${edge.target}`, edge.label].filter(Boolean).join(' · ');
    const label = edge.label ? `<text class="edge-label" x="${labelX}" y="${labelY}">${edge.label}</text>` : '';
    return `<path class="edge-path" style="stroke:${color}" d="${path}" marker-end="url(#${marker})"><title>${description}</title></path>${label}`;
  }).join('');
}

function applyViewport() {
  $('#scene').style.transform = `translate(${state.viewport.x}px, ${state.viewport.y}px) scale(${state.viewport.scale})`;
  $('#zoom-level').textContent = `${Math.round(state.viewport.scale * 100)}%`;
}

function fitGraph() {
  const graph = $('#graph');
  const inset = 28;
  const scale = Math.min(
    (graph.clientWidth - inset * 2) / state.sceneWidth,
    (graph.clientHeight - inset * 2) / state.sceneHeight,
    1
  );
  state.viewport.scale = Math.max(.15, scale);
  state.viewport.x = (graph.clientWidth - state.sceneWidth * state.viewport.scale) / 2;
  state.viewport.y = (graph.clientHeight - state.sceneHeight * state.viewport.scale) / 2;
  state.autoFit = true;
  state.viewportInitialized = true;
  applyViewport();
}

function centerGraphAtReadableScale() {
  const graph = $('#graph');
  const scale = Math.min((graph.clientWidth - 56) / state.sceneWidth, 1);
  state.viewport.scale = Math.max(.25, scale);
  state.viewport.x = (graph.clientWidth - state.sceneWidth * state.viewport.scale) / 2;
  state.viewport.y = (graph.clientHeight - state.sceneHeight * state.viewport.scale) / 2;
  state.autoFit = false;
  state.viewportInitialized = true;
  applyViewport();
}

function zoomGraph(factor, clientX, clientY) {
  const graph = $('#graph');
  const rect = graph.getBoundingClientRect();
  const px = (clientX ?? (rect.left + rect.width / 2)) - rect.left;
  const py = (clientY ?? (rect.top + rect.height / 2)) - rect.top;
  const oldScale = state.viewport.scale;
  const nextScale = Math.max(.15, Math.min(2.5, oldScale * factor));
  const sceneX = (px - state.viewport.x) / oldScale;
  const sceneY = (py - state.viewport.y) / oldScale;
  state.viewport.scale = nextScale;
  state.viewport.x = px - sceneX * nextScale;
  state.viewport.y = py - sceneY * nextScale;
  state.autoFit = false;
  applyViewport();
}

function scheduleLayout() {
  cancelAnimationFrame(state.layoutFrame);
  state.layoutFrame = requestAnimationFrame(() => {
    layoutNodes();
    drawEdges();
    if (!state.viewportInitialized) centerGraphAtReadableScale();
    else if (state.autoFit) fitGraph();
    else applyViewport();
  });
}

function setSolvedStatus() {
  const model = state.lastData?.model;
  if (!model?.method) setStatus('idle', 'Ready to run');
  else setStatus(model.stable ? 'success' : 'error', model.stable ? 'Solved · stable' : 'Solved · unstable');
}

function syncParameterPreview() {
  state.parameters?.resources.forEach(resource => {
    const badge = document.querySelector(`[data-node-id="${CSS.escape(resource.id)}"] .server-badge`);
    if (badge) badge.textContent = `${resource.servers}×`;
  });
  state.lastData?.workloads.forEach(workload => {
    const parameters = state.parameters?.classes.find(item => item.id === workload.classId);
    const node = document.querySelector(`[data-node-id="${CSS.escape(workload.id)}"]`);
    if (!node || !parameters) return;
    const primary = node.querySelector('.workload-primary');
    const secondary = node.querySelector('.workload-secondary');
    if (primary) primary.textContent = workload.workloadType === 'open'
      ? `${metric(parameters.arrivalRate)} / sec`
      : `${parameters.customers} users`;
    if (secondary) secondary.textContent = duration(parameters.thinkTime);
    const sla = parameters.responseTimeSla;
    const status = node.querySelector('.workload-sla');
    node.classList.toggle('sla-met', !state.dirty && workload.slaMet === true);
    node.classList.toggle('sla-missed', !state.dirty && workload.slaMet === false);
    node.classList.toggle('sla-pending', state.dirty);
    if (status) {
      status.querySelector('strong').textContent = sla == null ? 'No SLA' : state.dirty ? 'Awaiting solve' : workload.slaMet === true ? 'SLA met' : workload.slaMet === false ? 'SLA missed' : 'Not solved';
      status.querySelector('span').textContent = sla == null ? '' : state.dirty ? duration(sla) : `${duration(workload.responseTime)} / ${duration(sla)}`;
    }
  });
}

function updateDirtyState() {
  state.dirty = JSON.stringify(state.parameters) !== JSON.stringify(state.solvedParameters);
  document.body.classList.toggle('parameters-dirty', state.dirty);
  $('#stale-banner').hidden = !state.dirty;
  $('#reset-parameters').disabled = !state.dirty;
  $('#parameter-state').textContent = state.dirty ? 'Changed since last solve' : 'Matches last solve';
  $('#parameter-state').classList.toggle('dirty', state.dirty);
  $('#solve-button').querySelector('span').textContent = state.dirty ? 'Run updated solve' : 'Run solve';
  $('#solve-parameters').textContent = state.dirty ? 'Run updated solve' : 'Run solve';
  if (state.dirty) setStatus('warning', 'Parameters changed · solve required');
  else setSolvedStatus();
  syncParameterPreview();
  if (state.lastData) renderClasses(state.lastData.classes);
}

function render(data) {
  state.lastData = data;
  state.editingNodeId = null;
  state.parameters = deepClone(data.parameters);
  state.solvedParameters = deepClone(data.parameters);
  state.dirty = false;
  state.classColors = new Map(data.classes.map((item, index) => [item.id, palette[index % palette.length]]));
  state.graph = {...data, nodes: [...data.workloads, ...data.nodes]};
  $('#model-title').textContent = title(data.model.id);
  $('#station-count').textContent = data.nodes.length;
  $('#class-count').textContent = data.classes.length;
  $('#method').textContent = data.model.method ? title(data.model.method) : '—';
  $('#nodes').innerHTML = data.workloads.map(renderWorkload).join('') + data.nodes.map(renderNode).join('');
  $('#legend').innerHTML = data.classes.map(item => `<span class="legend-item"><i class="legend-line" style="background:${state.classColors.get(item.id)}"></i>${title(item.id)}</span>`).join('');
  renderParameterEditor();
  renderClasses(data.classes);
  updateDirtyState();
  scheduleLayout();
}

function setStatus(kind, label) {
  $('#status-dot').className = `status-dot ${kind}`;
  $('#solver-status').textContent = label;
}

async function loadModel() {
  try {
    const response = await fetch('/api/model');
    if (!response.ok) throw new Error('Could not load model');
    const data = await response.json();
    render(data);
    if (data.model.method) setStatus(data.model.stable ? 'success' : 'error', data.model.stable ? 'Solved · stable' : 'Solved · unstable');
  } catch (error) { setStatus('error', error.message); }
}

function openParameterPanel() {
  closeInlineEditor();
  $('#parameter-backdrop').hidden = false;
  $('#parameter-panel').classList.add('open');
  $('#parameter-panel').setAttribute('aria-hidden', 'false');
  setTimeout(() => $('#parameter-panel input')?.focus(), 220);
}

function closeParameterPanel(returnFocus = true) {
  $('#parameter-panel').classList.remove('open');
  $('#parameter-panel').setAttribute('aria-hidden', 'true');
  $('#parameter-backdrop').hidden = true;
  if (returnFocus) $('#edit-parameters').focus();
}

$('#edit-parameters').addEventListener('click', openParameterPanel);
$('#close-parameters').addEventListener('click', closeParameterPanel);
$('#parameter-backdrop').addEventListener('click', closeParameterPanel);
document.addEventListener('keydown', event => {
  if (event.key !== 'Escape') return;
  if ($('#parameter-panel').classList.contains('open')) closeParameterPanel();
  else if (state.editingNodeId) closeInlineEditor({focus: true});
});

function applyParameterInput(input) {
  if (!input || !state.parameters) return;
  const value = input.value === '' ? null : input.valueAsNumber;
  if (input.dataset.scope === 'resource') {
    const resource = state.parameters.resources.find(item => item.id === input.dataset.id);
    resource[input.dataset.field] = value;
  } else if (input.dataset.scope === 'class') {
    const workload = state.parameters.classes.find(item => item.id === input.dataset.id);
    workload[input.dataset.field] = value;
  } else {
    const workload = state.parameters.classes.find(item => item.id === input.dataset.classId);
    const demand = workload.demands.find(item => item.resourceId === input.dataset.resourceId);
    demand[input.dataset.field] = value;
  }
  updateDirtyState();
}

$('#parameter-fields').addEventListener('input', event => {
  const input = event.target.closest('input[data-scope]');
  applyParameterInput(input);
});

$('#reset-parameters').addEventListener('click', () => {
  closeInlineEditor();
  state.parameters = deepClone(state.solvedParameters);
  renderParameterEditor();
  updateDirtyState();
});

async function solveModel() {
  const form = $('#parameter-form');
  const invalidInlineInput = document.querySelector('.inline-node-editor input:invalid');
  if (invalidInlineInput) {
    invalidInlineInput.reportValidity();
    invalidInlineInput.focus();
    return;
  }
  if (state.parameters && !form.reportValidity()) {
    openParameterPanel();
    return;
  }
  const buttons = [$('#solve-button'), $('#solve-parameters')];
  buttons.forEach(button => { button.disabled = true; });
  setStatus('running', 'Solving network…');
  try {
    const response = await fetch('/api/solve', {
      method: 'POST',
      headers: { 'Content-Type': 'application/edn; charset=utf-8' },
      body: state.parameters ? encodeEdn(state.parameters) : ''
    });
    const data = await response.json();
    if (!response.ok) throw new Error(data.error || 'Solve failed');
    render(data);
  } catch (error) { setStatus('error', error.message); }
  finally { buttons.forEach(button => { button.disabled = false; }); }
}

$('#solve-button').addEventListener('click', solveModel);
$('#solve-parameters').addEventListener('click', solveModel);

$('#orientation').addEventListener('change', event => {
  state.orientation = event.target.value;
  state.autoFit = true;
  scheduleLayout();
});

$('#zoom-in').addEventListener('click', () => zoomGraph(1.2));
$('#zoom-out').addEventListener('click', () => zoomGraph(1 / 1.2));
$('#fit-graph').addEventListener('click', fitGraph);

const graphElement = $('#graph');
const nodesElement = $('#nodes');

nodesElement.addEventListener('click', event => {
  if (event.target.closest('.inline-editor-close')) {
    closeInlineEditor({focus: true});
    return;
  }
  if (event.target.closest('.inline-node-editor')) return;
  const card = event.target.closest('.node[data-node-id]');
  if (card) toggleInlineEditor(card.dataset.nodeId);
});

nodesElement.addEventListener('keydown', event => {
  const card = event.target.closest('.node[data-node-id]');
  if (!card || event.target !== card || !['Enter', ' '].includes(event.key)) return;
  event.preventDefault();
  toggleInlineEditor(card.dataset.nodeId);
});

nodesElement.addEventListener('input', event => {
  const input = event.target.closest('.inline-node-editor input[data-scope]');
  if (!input) return;
  applyParameterInput(input);
  renderParameterEditor();
});

graphElement.addEventListener('wheel', event => {
  event.preventDefault();
  if (event.target.closest('.inline-node-editor')) return;
  zoomGraph(Math.exp(-event.deltaY * .0015), event.clientX, event.clientY);
}, { passive: false });

graphElement.addEventListener('pointerdown', event => {
  if (event.button !== 0 || event.target.closest('.node')) return;
  graphElement.setPointerCapture(event.pointerId);
  graphElement.classList.add('is-panning');
  state.pan = {
    pointerId: event.pointerId,
    startX: event.clientX,
    startY: event.clientY,
    viewportX: state.viewport.x,
    viewportY: state.viewport.y
  };
});

graphElement.addEventListener('pointermove', event => {
  if (!state.pan || state.pan.pointerId !== event.pointerId) return;
  state.viewport.x = state.pan.viewportX + event.clientX - state.pan.startX;
  state.viewport.y = state.pan.viewportY + event.clientY - state.pan.startY;
  state.autoFit = false;
  applyViewport();
});

function stopPanning(event) {
  if (!state.pan || state.pan.pointerId !== event.pointerId) return;
  state.pan = null;
  graphElement.classList.remove('is-panning');
}

graphElement.addEventListener('pointerup', stopPanning);
graphElement.addEventListener('pointercancel', stopPanning);
graphElement.addEventListener('dblclick', event => {
  if (!event.target.closest('.node')) fitGraph();
});
graphElement.addEventListener('keydown', event => {
  if (event.target.closest('input, button, summary')) return;
  if (event.key === '+' || event.key === '=') zoomGraph(1.2);
  else if (event.key === '-') zoomGraph(1 / 1.2);
  else if (event.key === '0') fitGraph();
  else if (event.key.startsWith('Arrow')) {
    event.preventDefault();
    const amount = 28;
    if (event.key === 'ArrowLeft') state.viewport.x += amount;
    if (event.key === 'ArrowRight') state.viewport.x -= amount;
    if (event.key === 'ArrowUp') state.viewport.y += amount;
    if (event.key === 'ArrowDown') state.viewport.y -= amount;
    state.autoFit = false;
    applyViewport();
  }
});

window.addEventListener('resize', scheduleLayout);
new ResizeObserver(scheduleLayout).observe($('#graph'));
loadModel();
