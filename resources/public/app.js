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
  lastData: null,
  simulation: { jobId: null, result: null, range: null, hoverTime: null,
    playhead: 0, playing: false, playbackFrame: null, lastPlaybackAt: null,
    hidden: new Map(), drag: null, pollTimer: null }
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
  const values = node.metrics || {};
  const metrics = `
    <div class="metrics">
      <div class="metric"><span>Utilization</span><strong>${utilization(values.utilization, node.servers)}</strong></div>
      <div class="metric"><span>Queue length</span><strong>${values.queueLength == null ? unavailable : metric(values.queueLength)}</strong></div>
      <div class="metric"><span>Residence</span><strong>${values.residenceTime == null ? unavailable : duration(values.residenceTime)}</strong></div>
      <div class="metric"><span>Per server</span><strong>${utilization(values.utilizationPerServer, 1)}</strong></div>
    </div>`;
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
    ? `<div><span class="workload-primary-label">Arrival rate</span><strong class="workload-primary">${metric(parameters?.arrivalRate ?? workload.arrivalRate)} / sec</strong></div>
       <div><span class="workload-secondary-label">Response</span><strong class="workload-secondary">${duration(workload.responseTime)}</strong></div>`
    : `<div><span class="workload-primary-label">Population</span><strong class="workload-primary">${parameters?.customers ?? workload.customers} users</strong></div>
       <div><span class="workload-secondary-label">Think time</span><strong class="workload-secondary">${duration(parameters?.thinkTime ?? workload.thinkTime)}</strong></div>`;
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
  if (!state.simulation.result && data.simulation) {
    $('#sim-duration').value = data.simulation.duration;
    $('#sim-period').value = data.simulation.samplePeriod;
    $('#sim-warmup').value = data.simulation.warmUp;
    $('#sim-seed').value = data.simulation.seed || '';
    $('#sim-start-time').value = data.simulation.startTime || '';
    $('#sim-time-zone').value = data.simulation.displayTimeZone || '';
    $('#sim-time-unit').value = data.simulation.timeUnit || 'seconds';
  }
  $('#nodes').innerHTML = data.workloads.map(renderWorkload).join('') + data.nodes.map(renderNode).join('');
  $('#legend').innerHTML = data.classes.map(item => `<span class="legend-item"><i class="legend-line" style="background:${state.classColors.get(item.id)}"></i>${title(item.id)}</span>`).join('');
  renderParameterEditor();
  renderClasses(data.classes);
  updateDirtyState();
  scheduleLayout();
  if (state.simulation.result) requestAnimationFrame(() => renderTopologySimulationFrame(state.simulation.playhead));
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

const simulationCanvases = [...document.querySelectorAll('.simulation-panel canvas')];
const simulationPalette = ['#166a52', '#2563eb', '#d97706', '#be185d', '#7c3aed', '#0891b2', '#b84d42'];

function setSimulationStatus(kind, label) {
  $('#simulation-dot').className = `status-dot ${kind}`;
  $('#simulation-status').textContent = label;
}

function simulationTimeline() {
  return state.simulation.result?.timeline || {timeUnit: 'seconds', secondsPerUnit: 1};
}

function relativeTimeLabel(time) {
  const unit = simulationTimeline().timeUnit || 'seconds';
  return `t+${metric(time)} ${unit}`;
}

function simulationUnitSingular() {
  return ({milliseconds: 'millisecond', seconds: 'second', minutes: 'minute', hours: 'hour'})[simulationTimeline().timeUnit] || 'second';
}

function simulationDuration(value) {
  if (value === null || value === undefined) return '—';
  const seconds = value * (simulationTimeline().secondsPerUnit || 1);
  if (seconds < 1) return `${metric(seconds * 1000)} ms`;
  if (seconds < 60) return `${metric(seconds)} s`;
  if (seconds < 3600) return `${metric(seconds / 60)} min`;
  return `${metric(seconds / 3600)} hr`;
}

function absoluteSimulationDate(time) {
  const timeline = simulationTimeline();
  if (!timeline.startTime) return null;
  return new Date(Date.parse(timeline.startTime) + time * (timeline.secondsPerUnit || 1) * 1000);
}

function formatSimulationTime(time, compact = false) {
  const date = absoluteSimulationDate(time);
  if (!date) return compact ? `${metric(time)} ${simulationTimeline().timeUnit || 'seconds'}` : relativeTimeLabel(time);
  const timeline = simulationTimeline();
  try {
    const formatted = new Intl.DateTimeFormat(undefined, compact
      ? {timeZone: timeline.displayTimeZone || 'UTC', hour: 'numeric', minute: '2-digit', second: '2-digit'}
      : {timeZone: timeline.displayTimeZone || 'UTC', dateStyle: 'medium', timeStyle: 'medium'}).format(date);
    return compact ? formatted : `${formatted} · ${relativeTimeLabel(time)}`;
  } catch (_) {
    return `${date.toISOString()} · ${relativeTimeLabel(time)}`;
  }
}

function selectedSimulationBucket(time = state.simulation.playhead) {
  const series = state.simulation.result?.series || [];
  if (!series.length) return null;
  return series.find(bucket => time >= bucket.start && time < bucket.end) || series.at(-1);
}

function renderTopologySimulationFrame(time = state.simulation.playhead) {
  const bucket = selectedSimulationBucket(time);
  if (!bucket || !state.lastData) return;
  const classValues = Object.values(bucket.classes || {}).map(value => value.throughput || 0);
  const maximumThroughput = Math.max(1e-12, ...classValues);

  state.lastData.nodes.forEach(node => {
    const card = document.querySelector(`.node[data-node-id="${CSS.escape(node.id)}"]`);
    const values = bucket.nodes?.[node.id] || bucket.tasks?.[node.id];
    if (!card || !values) return;
    const fields = card.querySelectorAll('.metrics strong');
    const labels = card.querySelectorAll('.metrics span');
    if (fields.length >= 4) {
      labels[0].textContent = 'Busy servers';
      labels[1].textContent = 'Population';
      labels[2].textContent = 'Residence';
      labels[3].textContent = 'Capacity util.';
      fields[0].textContent = metric(values.utilization);
      fields[1].textContent = metric(values.queueLength);
      fields[2].textContent = simulationDuration(values.residenceTime);
      fields[3].textContent = utilization(values.utilizationPerServer, 1);
    }
    const heat = Math.min(.22, Math.max(0, values.utilizationPerServer || 0) * .22);
    card.style.setProperty('--simulation-heat', heat);
    card.classList.add('simulation-frame-active');
  });

  state.lastData.workloads.forEach(workload => {
    const card = document.querySelector(`.node[data-node-id="${CSS.escape(workload.id)}"]`);
    const values = bucket.classes?.[workload.classId];
    if (!card || !values) return;
    card.querySelector('.workload-primary-label').textContent = workload.workloadType === 'open' ? 'Throughput' : 'At resources';
    card.querySelector('.workload-primary').textContent = workload.workloadType === 'open'
      ? `${metric(values.throughput)} / ${simulationUnitSingular()}`
      : metric(values.queueLength);
    card.querySelector('.workload-secondary-label').textContent = 'Response';
    card.querySelector('.workload-secondary').textContent = simulationDuration(values.responseTime);
    const sla = card.querySelector('.workload-sla');
    if (sla) {
      sla.querySelector('strong').textContent = values.responseTimeSla == null ? 'No SLA' : values.slaMet ? 'SLA met' : 'SLA missed';
      sla.querySelector('span').textContent = values.responseTimeSla == null ? '' : `${simulationDuration(values.responseTime)} / ${simulationDuration(values.responseTimeSla)}`;
    }
    const heat = Math.min(.18, Math.max(0, values.throughput || 0) / maximumThroughput * .18);
    card.style.setProperty('--simulation-heat', heat);
    card.classList.add('simulation-frame-active');
  });
}

function setSimulationPlayhead(time, {render = true} = {}) {
  const result = state.simulation.result;
  if (!result) return;
  state.simulation.playhead = Math.max(0, Math.min(result.duration, Number(time) || 0));
  $('#simulation-scrubber').value = state.simulation.playhead;
  $('#simulation-playback-time').textContent = formatSimulationTime(state.simulation.playhead);
  if (render) {
    renderSimulationCharts();
    renderTopologySimulationFrame(state.simulation.playhead);
  }
}

function pauseSimulationPlayback() {
  state.simulation.playing = false;
  state.simulation.lastPlaybackAt = null;
  if (state.simulation.playbackFrame) cancelAnimationFrame(state.simulation.playbackFrame);
  state.simulation.playbackFrame = null;
  $('#simulation-play').textContent = 'Play';
}

function playbackUnitsPerSecond() {
  const selected = $('#simulation-playback-rate').value;
  if (selected === 'fit') return state.simulation.result.duration / 30;
  return Number(selected) / (simulationTimeline().secondsPerUnit || 1);
}

function playbackTick(timestamp) {
  if (!state.simulation.playing) return;
  if (state.simulation.lastPlaybackAt == null) state.simulation.lastPlaybackAt = timestamp;
  const elapsed = Math.max(0, timestamp - state.simulation.lastPlaybackAt) / 1000;
  state.simulation.lastPlaybackAt = timestamp;
  const next = state.simulation.playhead + elapsed * playbackUnitsPerSecond();
  if (next >= state.simulation.result.duration) {
    setSimulationPlayhead(state.simulation.result.duration);
    pauseSimulationPlayback();
    return;
  }
  setSimulationPlayhead(next);
  state.simulation.playbackFrame = requestAnimationFrame(playbackTick);
}

function startSimulationPlayback() {
  if (!state.simulation.result) return;
  if (state.simulation.playhead >= state.simulation.result.duration) setSimulationPlayhead(0);
  state.simulation.playing = true;
  state.simulation.lastPlaybackAt = null;
  $('#simulation-play').textContent = 'Pause';
  state.simulation.playbackFrame = requestAnimationFrame(playbackTick);
}

function simulationSeries(scope, metric) {
  const result = state.simulation.result;
  if (!result) return new Map();
  const ids = [...new Set(result.series.flatMap(bucket => Object.keys(bucket[scope] || {})))];
  return new Map(ids.map(id => [id, result.series.map(bucket => ({
    time: (bucket.start + bucket.end) / 2,
    value: bucket[scope]?.[id]?.[metric]
  }))]));
}

function hiddenSeries(scope, metric) {
  const key = `${scope}:${metric}`;
  if (!state.simulation.hidden.has(key)) state.simulation.hidden.set(key, new Set());
  return state.simulation.hidden.get(key);
}

function chartGeometry(canvas) {
  const dpr = window.devicePixelRatio || 1;
  const width = Math.max(320, canvas.clientWidth);
  const height = Math.max(180, canvas.clientHeight);
  if (canvas.width !== Math.round(width * dpr) || canvas.height !== Math.round(height * dpr)) {
    canvas.width = Math.round(width * dpr);
    canvas.height = Math.round(height * dpr);
  }
  const context = canvas.getContext('2d');
  context.setTransform(dpr, 0, 0, dpr, 0, 0);
  return {context, width, height, left: 48, right: width - 14, top: 12, bottom: height - 29};
}

function drawSimulationChart(canvas) {
  const result = state.simulation.result;
  if (!result) return;
  const {scope, metric} = canvas.dataset;
  const allSeries = simulationSeries(scope, metric);
  const hidden = hiddenSeries(scope, metric);
  const [rangeStart, rangeEnd] = state.simulation.range || [0, result.duration];
  const {context: ctx, width, height, left, right, top, bottom} = chartGeometry(canvas);
  ctx.clearRect(0, 0, width, height);
  ctx.fillStyle = '#fff'; ctx.fillRect(0, 0, width, height);
  const visibleValues = [...allSeries.entries()]
    .filter(([id]) => !hidden.has(id))
    .flatMap(([, points]) => points.filter(p => p.time >= rangeStart && p.time <= rangeEnd && Number.isFinite(p.value)).map(p => p.value));
  const maximum = Math.max(1e-12, ...visibleValues);
  ctx.strokeStyle = '#dce2df'; ctx.lineWidth = 1;
  ctx.fillStyle = '#64748b'; ctx.font = '10px ui-monospace, monospace';
  for (let index = 0; index < 5; index += 1) {
    const y = top + (index / 4) * (bottom - top);
    ctx.beginPath(); ctx.moveTo(left, y); ctx.lineTo(right, y); ctx.stroke();
    const value = maximum * (1 - index / 4);
    ctx.fillText(metric === 'utilizationPerServer' ? `${metricFormat(value * 100, 1)}%` : metricFormat(value), 3, y + 3);
  }
  ctx.fillText(formatSimulationTime(rangeStart, true), left, height - 8);
  const endLabel = formatSimulationTime(rangeEnd, true);
  ctx.fillText(endLabel, right - ctx.measureText(endLabel).width, height - 8);
  const xFor = time => left + ((time - rangeStart) / Math.max(rangeEnd - rangeStart, 1e-12)) * (right - left);
  const yFor = value => bottom - (value / maximum) * (bottom - top);
  [...allSeries.entries()].forEach(([id, points], index) => {
    if (hidden.has(id)) return;
    ctx.strokeStyle = simulationPalette[index % simulationPalette.length];
    ctx.lineWidth = 2; ctx.beginPath();
    let started = false;
    points.forEach(point => {
      if (point.time < rangeStart || point.time > rangeEnd || !Number.isFinite(point.value)) return;
      const x = xFor(point.time), y = yFor(point.value);
      if (!started) { ctx.moveTo(x, y); started = true; } else ctx.lineTo(x, y);
    });
    if (started) ctx.stroke();
  });
  const cursor = state.simulation.hoverTime ?? state.simulation.playhead;
  if (cursor != null && cursor >= rangeStart && cursor <= rangeEnd) {
    const x = xFor(cursor);
    ctx.strokeStyle = '#334155'; ctx.lineWidth = 1; ctx.setLineDash([4, 3]);
    ctx.beginPath(); ctx.moveTo(x, top); ctx.lineTo(x, bottom); ctx.stroke(); ctx.setLineDash([]);
  }
  const legend = canvas.parentElement.querySelector('.chart-legend');
  legend.innerHTML = [...allSeries.keys()].map((id, index) =>
    `<button type="button" data-series-id="${id}" data-scope="${scope}" data-metric="${metric}" class="${hidden.has(id) ? 'hidden-series' : ''}" style="--series-color:${simulationPalette[index % simulationPalette.length]}">${title(id)}</button>`
  ).join('');
}

function renderSimulationCharts() {
  simulationCanvases.forEach(drawSimulationChart);
}

function nearestSimulationBucket(time) {
  const series = state.simulation.result?.series || [];
  return series.reduce((best, bucket) => {
    const center = (bucket.start + bucket.end) / 2;
    return !best || Math.abs(center - time) < Math.abs((best.start + best.end) / 2 - time) ? bucket : best;
  }, null);
}

function showSimulationTooltip(canvas, event, time) {
  const bucket = nearestSimulationBucket(time);
  if (!bucket) return;
  const {scope, metric} = canvas.dataset;
  const hidden = hiddenSeries(scope, metric);
  const rows = Object.entries(bucket[scope] || {})
    .filter(([id]) => !hidden.has(id))
    .map(([id, values]) => `<div>${title(id)}: ${values[metric] == null ? '—' : metricFormat(values[metric])}</div>`)
    .join('');
  const tooltip = $('#simulation-tooltip');
  tooltip.innerHTML = `<strong>${formatSimulationTime(bucket.start)} – ${formatSimulationTime(bucket.end)}</strong>${rows}`;
  tooltip.style.left = `${Math.min(event.clientX + 14, window.innerWidth - 310)}px`;
  tooltip.style.top = `${Math.min(event.clientY + 14, window.innerHeight - 170)}px`;
  tooltip.hidden = false;
}

function chartTimeAt(canvas, clientX) {
  const rect = canvas.getBoundingClientRect();
  const left = 48, right = rect.width - 14;
  const fraction = Math.max(0, Math.min(1, (clientX - rect.left - left) / (right - left)));
  const [start, end] = state.simulation.range;
  return start + fraction * (end - start);
}

simulationCanvases.forEach(canvas => {
  canvas.addEventListener('pointermove', event => {
    if (!state.simulation.result) return;
    const time = chartTimeAt(canvas, event.clientX);
    state.simulation.hoverTime = time;
    renderSimulationCharts();
    renderTopologySimulationFrame(time);
    showSimulationTooltip(canvas, event, time);
  });
  canvas.addEventListener('pointerleave', () => {
    if (!state.simulation.drag) state.simulation.hoverTime = null;
    $('#simulation-tooltip').hidden = true;
    renderSimulationCharts();
    renderTopologySimulationFrame(state.simulation.playhead);
  });
  canvas.addEventListener('pointerdown', event => {
    if (!state.simulation.result || event.button !== 0) return;
    canvas.setPointerCapture(event.pointerId);
    state.simulation.drag = {canvas, pointerId: event.pointerId, startX: event.clientX,
      startTime: chartTimeAt(canvas, event.clientX), range: [...state.simulation.range], pan: event.shiftKey};
  });
  canvas.addEventListener('pointerup', event => {
    const drag = state.simulation.drag;
    if (!drag || drag.pointerId !== event.pointerId) return;
    const endTime = chartTimeAt(canvas, event.clientX);
    const duration = state.simulation.result.duration;
    if (drag.pan) {
      const delta = drag.startTime - endTime;
      const width = drag.range[1] - drag.range[0];
      const start = Math.max(0, Math.min(duration - width, drag.range[0] + delta));
      state.simulation.range = [start, start + width];
    } else if (Math.abs(event.clientX - drag.startX) > 8) {
      state.simulation.range = [Math.min(drag.startTime, endTime), Math.max(drag.startTime, endTime)];
    }
    state.simulation.drag = null;
    renderSimulationCharts();
  });
  canvas.addEventListener('wheel', event => {
    if (!state.simulation.result) return;
    event.preventDefault();
    const [start, end] = state.simulation.range;
    const anchor = chartTimeAt(canvas, event.clientX);
    const factor = Math.exp(event.deltaY * .0015);
    const width = Math.min(state.simulation.result.duration, Math.max(state.simulation.result.samplePeriod, (end - start) * factor));
    const ratio = (anchor - start) / (end - start);
    let nextStart = anchor - ratio * width;
    nextStart = Math.max(0, Math.min(state.simulation.result.duration - width, nextStart));
    state.simulation.range = [nextStart, nextStart + width];
    renderSimulationCharts();
  }, {passive: false});
});

$('#simulation-dashboard').addEventListener('click', event => {
  const button = event.target.closest('button[data-series-id]');
  if (!button) return;
  const hidden = hiddenSeries(button.dataset.scope, button.dataset.metric);
  const ids = [...simulationSeries(button.dataset.scope, button.dataset.metric).keys()];
  if (event.altKey) {
    hidden.clear(); ids.filter(id => id !== button.dataset.seriesId).forEach(id => hidden.add(id));
  } else if (hidden.has(button.dataset.seriesId)) hidden.delete(button.dataset.seriesId);
  else hidden.add(button.dataset.seriesId);
  renderSimulationCharts();
});

async function pollSimulation() {
  if (!state.simulation.jobId) return;
  try {
    const response = await fetch(`/api/simulations/${state.simulation.jobId}`);
    const job = await response.json();
    if (!response.ok) throw new Error(job.error || 'Could not read simulation status');
    $('#simulation-progress').value = job.progress || 0;
    if (job.status === 'running') {
      setSimulationStatus('running', `Simulating · ${Math.round((job.progress || 0) * 100)}%`);
      state.simulation.pollTimer = setTimeout(pollSimulation, 250);
      return;
    }
    $('#run-simulation').disabled = false;
    $('#cancel-simulation').disabled = true;
    if (job.status === 'complete') {
      pauseSimulationPlayback();
      state.simulation.result = job.result;
      state.simulation.range = [0, job.result.duration];
      state.simulation.hoverTime = null;
      state.simulation.hidden.clear();
      $('#simulation-dashboard').hidden = false;
      $('#simulation-playback').hidden = false;
      $('#simulation-scrubber').min = 0;
      $('#simulation-scrubber').max = job.result.duration;
      $('#simulation-scrubber').step = Math.max(job.result.samplePeriod / 10, 1e-9);
      $('#simulation-seed-label').textContent = `seed ${job.result.rng.seed}`;
      $('#simulation-progress').value = 1;
      $('#replay-simulation').disabled = false;
      $('#reset-time-range').disabled = false;
      setSimulationStatus('success', 'Simulation complete');
      setSimulationPlayhead(0);
    } else setSimulationStatus(job.status === 'cancelled' ? 'warning' : 'error', job.error || title(job.status));
  } catch (error) {
    $('#run-simulation').disabled = false; $('#cancel-simulation').disabled = true;
    setSimulationStatus('error', error.message);
  }
}

async function runSimulation() {
  const duration = $('#sim-duration').valueAsNumber;
  const samplePeriod = $('#sim-period').valueAsNumber;
  const warmUp = $('#sim-warmup').valueAsNumber;
  const seed = $('#sim-seed').value.trim();
  const startTime = $('#sim-start-time').value.trim();
  const displayTimeZone = $('#sim-time-zone').value.trim();
  const timeUnit = $('#sim-time-unit').value;
  let validZone = true;
  try { if (displayTimeZone) new Intl.DateTimeFormat('en', {timeZone: displayTimeZone}); }
  catch (_) { validZone = false; }
  const validStart = !startTime || (/([zZ]|[+-]\d\d:\d\d)$/.test(startTime) && Number.isFinite(Date.parse(startTime)));
  if (!(duration > 0) || !(samplePeriod > 0) || samplePeriod > duration || !(warmUp >= 0) ||
      (seed && !/^[0-9a-fA-F]{32}$/.test(seed)) || !validStart || !validZone) {
    setSimulationStatus('error', 'Check duration, bucket, warm-up, seed, start time, and time zone'); return;
  }
  pauseSimulationPlayback();
  $('#run-simulation').disabled = true; $('#cancel-simulation').disabled = false;
  $('#simulation-progress').value = 0; setSimulationStatus('running', 'Starting simulation…');
  try {
    const response = await fetch('/api/simulations', {
      method: 'POST', headers: {'Content-Type': 'application/edn; charset=utf-8'},
      body: encodeEdn({duration, samplePeriod, warmUp, seed: seed || null,
        startTime: startTime || null, displayTimeZone: displayTimeZone || null, timeUnit})
    });
    const job = await response.json();
    if (!response.ok) throw new Error(job.error || 'Could not start simulation');
    state.simulation.jobId = job.id;
    pollSimulation();
  } catch (error) {
    $('#run-simulation').disabled = false; $('#cancel-simulation').disabled = true;
    setSimulationStatus('error', error.message);
  }
}

$('#run-simulation').addEventListener('click', runSimulation);
$('#cancel-simulation').addEventListener('click', async () => {
  pauseSimulationPlayback();
  if (state.simulation.jobId) await fetch(`/api/simulations/${state.simulation.jobId}`, {method: 'DELETE'});
});
$('#replay-simulation').addEventListener('click', () => {
  $('#sim-seed').value = state.simulation.result?.rng.seed || '';
  runSimulation();
});
$('#reset-time-range').addEventListener('click', () => {
  if (!state.simulation.result) return;
  state.simulation.range = [0, state.simulation.result.duration]; renderSimulationCharts();
});

$('#simulation-scrubber').addEventListener('input', event => {
  setSimulationPlayhead(event.target.valueAsNumber);
});

$('#simulation-play').addEventListener('click', () => {
  if (state.simulation.playing) pauseSimulationPlayback();
  else startSimulationPlayback();
});

function stepSimulationBucket(direction) {
  const series = state.simulation.result?.series || [];
  if (!series.length) return;
  pauseSimulationPlayback();
  const current = selectedSimulationBucket();
  const index = Math.max(0, series.indexOf(current));
  const next = series[Math.max(0, Math.min(series.length - 1, index + direction))];
  setSimulationPlayhead(next.start);
}

$('#simulation-step-back').addEventListener('click', () => stepSimulationBucket(-1));
$('#simulation-step-forward').addEventListener('click', () => stepSimulationBucket(1));

window.addEventListener('resize', () => { scheduleLayout(); renderSimulationCharts(); });
new ResizeObserver(scheduleLayout).observe($('#graph'));
new ResizeObserver(renderSimulationCharts).observe($('#simulation-dashboard'));
loadModel();
