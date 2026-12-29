const state = {
  graph: null,
  ranks: [],
  classColors: new Map(),
  layoutFrame: null,
  orientation: matchMedia('(max-width: 700px)').matches ? 'vertical' : 'horizontal',
  positions: new Map(),
  sceneWidth: 1,
  sceneHeight: 1,
  viewport: { x: 0, y: 0, scale: 1 },
  autoFit: true,
  overview: false,
  pan: null,
  parameters: null,
  solvedParameters: null,
  dirty: false,
  editingNodeId: null,
  lastData: null,
  simulation: newSimulation()
};

function newSimulation() {
  return { jobId: null, result: null, range: null, hoverTime: null,
    frame: null, running: false, initialized: false, model: null, pendingModel: null,
    playhead: 0, playing: false, playbackFrame: null, lastPlaybackAt: null,
    hidden: new Map(), drag: null, pollTimer: null };
}

const $ = (selector) => document.querySelector(selector);
const palette = ['#147660', '#3165aa', '#b26714', '#8b5b91', '#b84d42', '#087d91', '#a42b64'];
const unitSymbols = {milliseconds: 'ms', seconds: 's', minutes: 'min', hours: 'h'};
function modelUnit() { return unitSymbols[state.lastData.simulation.timeUnit] || 's'; }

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

function utilization(value) {
  if (value === null || value === undefined) return '—';
  return `${metric(value * 100, 1)}%`;
}

function duration(value) {
  if (value === null || value === undefined) return '—';
  if (modelUnit() !== 's') return `${metric(value)} ${modelUnit()}`;
  if (value < 1) return `${metric(value * 1000)} ms`;
  return `${metric(value)} s`;
}

function title(value) {
  return value.replaceAll('-', ' ').replaceAll('_', ' ')
    .replace(/\b(api|cpu|db|sla|http|mva|msc)\b/gi, match => match.toUpperCase());
}

function escapeHtml(value) {
  return String(value).replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('"', '&quot;');
}

function htmlTitle(value) { return escapeHtml(title(value)); }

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

function renderParameterEditor() {
  if (!state.parameters) return;
  const resources = state.parameters.resources.map(resource => `<div class="capacity-row">
    ${numberField(htmlTitle(resource.id), resource.servers, `min="1" step="1" required data-scope="resource" data-id="${escapeHtml(resource.id)}" data-field="servers"`)}
  </div>`).join('');
  const classes = state.parameters.classes.map(workload => {
    const demands = workload.demands.map(demand => `<div class="demand-row">
      <span class="demand-name" title="${htmlTitle(demand.resourceId)}">${htmlTitle(demand.resourceId)}</span>
      ${numberField('Visits', demand.visits, `min="0" step="any" required data-scope="demand" data-class-id="${escapeHtml(workload.id)}" data-resource-id="${escapeHtml(demand.resourceId)}" data-field="visits"`)}
      ${numberField(`Service time (${modelUnit()})`, demand.serviceTime, `min="0" step="any" required data-scope="demand" data-class-id="${escapeHtml(workload.id)}" data-resource-id="${escapeHtml(demand.resourceId)}" data-field="serviceTime"`)}
    </div>`).join('');
    return `<section class="parameter-group">
      <h3>${htmlTitle(workload.id)} <span class="muted">${workload.type} workload</span></h3>
      <div class="parameter-grid">${workloadFields(workload)}</div>
      ${demands}
    </section>`;
  }).join('');
  $('#parameter-fields').innerHTML = `<h3>Servers per station</h3>${resources}${classes}`;
}

function serverCount(node, count) {
  if (node.kind === 'delay') return 'Delay';
  const name = node.kind === 'task' ? 'handler' : 'server';
  return `${count ?? '—'} ${name}${count === 1 ? '' : 's'}`;
}

function fact(label, value) {
  return `<div class="fact"><span>${label}</span><strong>${value}</strong></div>`;
}

function stationFacts(node, values, simulated = false) {
  if (!values) {
    const demands = state.parameters.classes.flatMap(workload => {
      const d = workload.demands.find(item => item.resourceId === node.id);
      return d ? [fact(state.parameters.classes.length === 1 ? 'Service demand' : htmlTitle(workload.id),
        d.visits == null || d.serviceTime == null ? '—' : duration(d.visits * d.serviceTime))] : [];
    });
    return demands.join('');
  }
  const unavailable = !simulated && node.saturated ? '∞' : '—';
  const perServer = values.utilizationPerServer;
  const level = perServer >= 1 ? 'error' : perServer >= .8 ? 'warning' : '';
  const label = node.kind === 'task' ? 'Utilization / handler' : 'Utilization / server';
  const meter = node.kind === 'delay' || perServer == null ? '' :
    `<div class="load ${level}">${fact(label, utilization(perServer))}
      <div class="track"><div style="width:${Math.min(100, perServer * 100)}%"></div></div></div>`;
  return meter + fact(node.kind === 'task' ? 'Busy handlers' : 'Busy servers', metric(values.utilization)) +
    fact(simulated ? 'Population' : 'Queue length', values.queueLength == null ? unavailable : metric(values.queueLength)) +
    fact('Residence time', values.residenceTime == null ? unavailable : (simulated ? simulationDuration : duration)(values.residenceTime));
}

function renderNode(node) {
  const editable = node.kind !== 'task' ? 'tabindex="0" role="button" aria-expanded="false"' : '';
  const kind = {queue: 'Queue', task: 'Task', msc: 'MSC', delay: ''}[node.kind];
  return `<article class="node ${node.saturated ? 'saturated' : ''}" data-node-id="${escapeHtml(node.id)}" ${editable}>
    <div class="node-top">${icon(node.serviceType)}<div><h3>${htmlTitle(node.label)}</h3>
      <div class="node-type">${kind ? kind + ' · ' : ''}<span class="capacity">${serverCount(node, node.servers)}</span></div>
    </div></div>
    ${node.saturated ? '<strong class="node-alert">Saturated</strong>' : ''}
    <div class="facts">${stationFacts(node, node.metrics)}</div></article>`;
}

function slaResult(sla, met, format = duration) {
  if (sla == null) return '—';
  if (met == null) return format(sla);
  return `<span class="${met ? 'success' : 'error'}">${met ? 'Met' : 'Missed'} · ${format(sla)}</span>`;
}

function workloadFacts(workload, values) {
  if (values) {
    const load = workload.workloadType === 'open'
      ? fact('Throughput', `${metric(values.throughput)} / ${unitSymbols[simulationTimeline().timeUnit]}`)
      : fact('At resources', metric(values.queueLength));
    return load +
      fact('Response time', simulationDuration(values.responseTime)) +
      (values.responseTimeSla == null ? '' : fact('SLA', slaResult(values.responseTimeSla, values.slaMet, simulationDuration)));
  }
  const input = state.parameters.classes.find(item => item.id === workload.classId);
  const load = input.type === 'open'
    ? fact('Arrival rate', `${metric(input.arrivalRate)} / ${modelUnit()}`)
    : fact('Customers', input.customers ?? '—') + fact('Think time', duration(input.thinkTime));
  return load + (state.lastData.model.method ? fact('Response time', duration(workload.responseTime)) : '') +
    (input.responseTimeSla == null ? '' : fact('SLA', slaResult(input.responseTimeSla, state.dirty ? null : workload.slaMet)));
}

function renderWorkload(workload) {
  const color = state.classColors.get(workload.classId);
  return `<article class="node workload-node" data-node-id="${escapeHtml(workload.id)}" tabindex="0" role="button" aria-expanded="false" style="--workload-color:${color}">
    <div class="node-top">${icon(workload.workloadType)}<div><h3>${htmlTitle(workload.label)}</h3>
      <div class="node-type">${workload.workloadType === 'open' ? 'Open' : 'Closed'} workload</div>
    </div></div>
    <div class="facts">${workloadFacts(workload)}</div>
  </article>`;
}

function workloadFields(parameters) {
  const fields = parameters.type === 'open'
    ? numberField(`Arrival rate (/${modelUnit()})`, parameters.arrivalRate, `min="0" step="any" required data-scope="class" data-id="${escapeHtml(parameters.id)}" data-field="arrivalRate"`)
    : numberField('Customers', parameters.customers, `min="0" step="1" required data-scope="class" data-id="${escapeHtml(parameters.id)}" data-field="customers"`) +
      numberField(`Think time (${modelUnit()})`, parameters.thinkTime, `min="0" step="any" required data-scope="class" data-id="${escapeHtml(parameters.id)}" data-field="thinkTime"`);
  return `${fields}${numberField(`Response SLA (${modelUnit()})`, parameters.responseTimeSla, `min="0.000001" step="any" placeholder="Optional" data-scope="class" data-id="${escapeHtml(parameters.id)}" data-field="responseTimeSla"`)}`;
}

function stationEditor(resourceId) {
  const resource = state.parameters.resources.find(item => item.id === resourceId);
  const demands = state.parameters.classes.flatMap(workload => {
    const demand = workload.demands.find(item => item.resourceId === resourceId);
    if (!demand) return [];
    const color = state.classColors.get(workload.id) || palette[0];
    return [`<div class="inline-demand-row">
      <div class="inline-demand-name"><i style="background:${color}"></i>${htmlTitle(workload.id)}</div>
      ${numberField('Visits', demand.visits, `min="0" step="any" required data-scope="demand" data-class-id="${escapeHtml(workload.id)}" data-resource-id="${escapeHtml(resourceId)}" data-field="visits"`)}
      ${numberField(`Service time (${modelUnit()})`, demand.serviceTime, `min="0" step="any" required data-scope="demand" data-class-id="${escapeHtml(workload.id)}" data-resource-id="${escapeHtml(resourceId)}" data-field="serviceTime"`)}
    </div>`];
  });
  const demandEditor = demands.length
    ? `<details class="inline-demands"><summary>Workload demands <span>${demands.length}</span></summary><div>${demands.join('')}</div></details>`
    : '<p class="inline-empty">No workload demands at this station.</p>';
  return `${numberField('Servers', resource.servers, `min="1" step="1" required data-scope="resource" data-id="${escapeHtml(resource.id)}" data-field="servers"`)}${demandEditor}`;
}

function inlineEditorMarkup(nodeId) {
  const workload = state.lastData.workloads.find(item => item.id === nodeId);
  const fields = workload
    ? workloadFields(state.parameters.classes.find(item => item.id === workload.classId))
    : stationEditor(nodeId);
  return `<div class="inline-node-editor" role="group" aria-label="Edit ${htmlTitle(workload?.label || nodeId)} parameters">
    <div class="inline-editor-heading"><strong>${htmlTitle(workload?.label || nodeId)}</strong><button type="button" class="inline-editor-close" aria-label="Finish editing">Done</button></div>
    <div class="inline-editor-fields">${fields}</div>
    <p class="inline-editor-note">Changes apply on the next solve.</p>
  </div>`;
}

function closeInlineEditor({focus = false} = {}) {
  const nodeId = state.editingNodeId;
  if (!nodeId) return;
  const card = document.querySelector(`[data-node-id="${CSS.escape(nodeId)}"]`);
  $('.inline-node-editor')?.remove();
  card?.classList.remove('editing');
  card?.setAttribute('aria-expanded', 'false');
  state.editingNodeId = null;
  if (focus) card?.focus();
}

function openInlineEditor(nodeId) {
  if (state.editingNodeId === nodeId) return;
  closeInlineEditor();
  const card = document.querySelector(`[data-node-id="${CSS.escape(nodeId)}"]`);
  if (!card?.matches('[role=button]')) return;
  showModel();
  state.editingNodeId = nodeId;
  card.classList.add('editing');
  card.setAttribute('aria-expanded', 'true');
  graphElement.insertAdjacentHTML('beforeend', inlineEditorMarkup(nodeId));
  const editor = $('.inline-node-editor');
  positionEditor();
  editor.querySelector('input').focus({preventScroll: true});
}

function positionEditor() {
  const editor = $('.inline-node-editor');
  const card = $('.node.editing');
  if (!editor || !card) return;
  const rect = card.getBoundingClientRect();
  const graph = graphElement.getBoundingClientRect();
  const left = Math.min(rect.left - graph.left, graphElement.clientWidth - editor.offsetWidth - 8);
  const top = Math.min(rect.top - graph.top, graphElement.clientHeight - editor.offsetHeight - 8);
  editor.style.left = `${Math.max(8, left)}px`;
  editor.style.top = `${Math.max(8, top)}px`;
}

function toggleInlineEditor(nodeId) {
  if (state.editingNodeId === nodeId) closeInlineEditor({focus: true});
  else openInlineEditor(nodeId);
}

function renderClasses(classes) {
  $('#results').hidden = !state.lastData.model.method;
  $('#class-results').innerHTML = classes.map(item => `<tr>
    <th scope="row"><i class="legend-line" style="background:${state.classColors.get(item.id)}"></i>${htmlTitle(item.id)} <span class="muted">${item.type}</span></th>
    <td data-label="Throughput">${metric(item.throughput)} / ${modelUnit()}</td>
    <td data-label="Response time">${duration(item.responseTime)}</td>
    <td data-label="Queue length">${metric(item.queueLength)}</td>
    <td data-label="Response SLA">${slaResult(item.responseTimeSla, item.slaMet)}</td>
  </tr>`).join('');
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
  const pad = state.graph.edges.some(edge => edge.closed) ? 48 : 22;
  const nodeWidth = 230;
  const crossGap = 16;
  const rankGap = state.orientation === 'horizontal'
    ? Math.max(50, ...state.graph.edges.map(edge => (edge.label?.length || 0) * 7 + 18))
    : 44;
  cards.forEach(card => { card.style.width = `${nodeWidth}px`; });
  const nodeHeight = Math.max(108, ...cards.map(card => card.offsetHeight));
  const maxAcross = Math.max(1, ...state.ranks.map(group => group.length));
  if (state.orientation === 'horizontal') {
    state.sceneWidth = (pad * 2) + (rankCount * nodeWidth) + ((rankCount - 1) * rankGap);
    state.sceneHeight = (pad * 2) + (maxAcross * nodeHeight) + ((maxAcross - 1) * crossGap);
  } else {
    state.sceneWidth = (pad * 2) + (maxAcross * nodeWidth) + ((maxAcross - 1) * crossGap);
    state.sceneHeight = (pad * 2) + (rankCount * nodeHeight) + ((rankCount - 1) * rankGap);
  }
  $('#graph').style.setProperty('--scene-height', `${state.sceneHeight + 56}px`);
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
        ? crossStart + (index * (nodeHeight + crossGap)) + (nodeHeight - card.offsetHeight) / 2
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
      const bend = (tx - sx) * .5;
      path = `M ${sx} ${sy} C ${sx + bend} ${sy}, ${tx - bend} ${ty}, ${tx} ${ty}`;
      labelX = (sx + tx) / 2; labelY = ((sy + ty) / 2) - 8;
    } else if (forward) {
      const sx = source.x + source.width / 2;
      const sy = source.y + source.height;
      const tx = target.x + target.width / 2;
      const ty = target.y;
      const bend = (ty - sy) * .5;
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
    const label = edge.label ? `<text class="edge-label" x="${labelX}" y="${labelY}">${escapeHtml(edge.label)}</text>` : '';
    return `<path class="edge-path" style="stroke:${color}" d="${path}" marker-end="url(#${marker})"><title>${escapeHtml(description)}</title></path>${label}`;
  }).join('');
}

function applyViewport() {
  $('#scene').style.transform = `translate(${state.viewport.x}px, ${state.viewport.y}px) scale(${state.viewport.scale})`;
  if (state.editingNodeId) positionEditor();
  $('#zoom-level').textContent = `${Math.round(state.viewport.scale * 100)}%`;
}

function fitGraph(overview = true) {
  const graph = $('#graph');
  const fit = Math.min(graph.clientWidth / state.sceneWidth, graph.clientHeight / state.sceneHeight, 1);
  // Open large networks at a legible scale, starting at the workload end.
  const scale = overview || fit >= .64 ? fit : 1;
  state.viewport.scale = scale;
  state.viewport.x = (graph.clientWidth - state.sceneWidth * scale) / 2;
  state.viewport.y = (graph.clientHeight - state.sceneHeight * scale) / 2;
  if (state.orientation === 'horizontal') state.viewport.x = Math.max(0, state.viewport.x);
  else state.viewport.y = Math.max(0, state.viewport.y);
  state.autoFit = true;
  state.overview = overview;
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
    if (state.autoFit) fitGraph(state.overview);
    else applyViewport();
  });
}

function setSolvedStatus() {
  const {model, nodes} = state.lastData;
  const solved = !!model.method;
  const peak = nodes.filter(node => node.kind !== 'delay' && node.metrics?.utilizationPerServer != null)
    .sort((a, b) => b.metrics.utilizationPerServer - a.metrics.utilizationPerServer)[0];
  $('#method').textContent = solved ? title(model.method).replace(/ approx$/, '').replace('MSC fesc', 'MSC/FESC') : '';
  $('#peak').textContent = peak
    ? `Highest utilization · ${title(peak.label)} ${utilization(peak.metrics.utilizationPerServer)} per ${peak.kind === 'task' ? 'handler' : 'server'}`
    : '';
  if (state.dirty) setStatus('warning', solved ? 'Parameters changed. Showing previous results.' : 'Parameters changed');
  else if (!solved) setStatus('', '');
  else if (model.converged === false) setStatus('error', 'Solver did not converge');
  else setStatus(model.stable ? 'success' : 'error',
    (model.stable ? 'Stable' : 'Unstable') + (model.approximate ? ' · Approximate' : ''));
}

function syncParameterPreview() {
  state.lastData.nodes.forEach(node => {
    const card = document.querySelector(`[data-node-id="${CSS.escape(node.id)}"]`);
    const resource = state.parameters.resources.find(item => item.id === node.id);
    if (resource) card.querySelector('.capacity').textContent = serverCount(node, resource.servers);
    if (!node.metrics) card.querySelector('.facts').innerHTML = stationFacts(node);
  });
  state.lastData.workloads.forEach(workload => {
    const card = document.querySelector(`[data-node-id="${CSS.escape(workload.id)}"]`);
    card.querySelector('.facts').innerHTML = workloadFacts(workload);
  });
  scheduleLayout();
}

function updateDirtyState() {
  state.dirty = JSON.stringify(state.parameters) !== JSON.stringify(state.solvedParameters);
  const solved = !!state.lastData.model.method;
  $('#stale-banner').hidden = !state.dirty;
  syncSimulationControls();
  $('#reset-parameters').disabled = !state.dirty;
  $('#parameter-state').textContent = state.dirty ? 'Unsolved changes' : solved ? 'Matches last solve' : 'Original inputs';
  $('#parameter-state').className = state.dirty ? 'warning' : 'muted';
  $('#solve-button').textContent = $('#solve-parameters').textContent = state.dirty ? 'Run updated solve' : 'Run solve';
  setSolvedStatus();
  syncParameterPreview();
}

function render(data) {
  closeInlineEditor();
  showModel();
  state.lastData = data;
  state.parameters = deepClone(data.parameters);
  state.solvedParameters = deepClone(data.parameters);
  state.dirty = false;
  state.classColors = new Map(data.classes.map((item, index) => [item.id, palette[index % palette.length]]));
  state.graph = {...data, nodes: [...data.workloads, ...data.nodes]};
  $('#model-title').textContent = title(data.model.id);
  const count = (n, label) => `${n} ${label}${n === 1 ? '' : 's'}`;
  const tasks = data.parameters.tasks.length;
  $('#network-size').textContent = [count(data.nodes.length - tasks, 'station'),
    ...(tasks ? [count(tasks, 'task')] : []), count(data.classes.length, 'workload')].join(' · ');
  $('#orientation').value = state.orientation;
  $('#edit-parameters').disabled = $('#solve-button').disabled = false;
  $('#download-model').disabled = false;
  if (!state.simulation.initialized && data.simulation) {
    state.simulation.initialized = true;
    $('#simulation-options').open = !!(data.simulation.seed || data.simulation.startTime || data.simulation.displayTimeZone);
    $('#sim-duration').value = data.simulation.duration;
    $('#sim-period').value = data.simulation.samplePeriod;
    $('#sim-warmup').value = data.simulation.warmUp;
    $('#sim-seed').value = data.simulation.seed || '';
    $('#sim-start-time').value = data.simulation.startTime || '';
    $('#sim-time-zone').value = data.simulation.displayTimeZone || '';
    $('#sim-time-unit').value = data.simulation.timeUnit || 'seconds';
  }
  $('#nodes').innerHTML = data.workloads.map(renderWorkload).join('') + data.nodes.map(renderNode).join('');
  $('#legend').innerHTML = data.classes.length < 2 ? '' : data.classes.map(item => `<span class="legend-item"><i class="legend-line" style="background:${state.classColors.get(item.id)}"></i>${htmlTitle(item.id)}</span>`).join('');
  renderParameterEditor();
  renderClasses(data.classes);
  updateDirtyState();
}

function modelHeaders() {
  return {'Content-Type': 'application/edn; charset=utf-8', 'X-Plimsoll-Revision': state.lastData.revision};
}

function simulationEdits() {
  const original = state.lastData.simulation;
  return Object.fromEntries(Object.entries(simulationSettings()).filter(([key, value]) => value !== original[key]));
}

function syncFileActions() {
  $('#upload-model').disabled = state.simulation.running || $('#solve-button').disabled;
  $('#upload-hint').hidden = !state.simulation.running;
}

function fileMessage(message = '', error = false) {
  $('#file-message').hidden = !message;
  $('#file-message').classList.toggle('error', error);
  $('#file-message button').hidden = !error;
  $('#file-message span').textContent = message;
}

async function fileError(response) {
  const {error, errors = []} = await response.json();
  const details = errors.map(({path, message}) => path.length > 1 ? `${path.join(' → ')} · ${message}` : message);
  return new Error([error, ...details].join('\n'));
}

function replaceModel(data) {
  // A successful upload starts a new workbench, even when model IDs match.
  showModel();
  clearTimeout(state.simulation.pollTimer);
  state.simulation = newSimulation();
  $('#simulation-dashboard').hidden = $('#simulation-tooltip').hidden = true;
  $('#simulation-status').textContent = $('#simulation-seed-label').textContent = '';
  $('#simulation-playback-rate').value = '10';
  state.autoFit = true;
  state.overview = false;
  state.pan = null;
  render(data);
}

const files = $('#model-files');
function closeFiles() {
  files.open = false;
  files.querySelector('summary').focus();
}

document.addEventListener('click', event => {
  if (!files.contains(event.target)) files.open = false;
});
files.addEventListener('keydown', event => {
  if (event.key === 'Escape') closeFiles();
});
files.querySelector('a').addEventListener('click', closeFiles);
$('#file-message button').addEventListener('click', () => fileMessage());
$('#upload-model').addEventListener('click', () => {
  closeFiles();
  $('#model-file').click();
});

$('#model-file').addEventListener('change', async event => {
  const [file] = event.target.files;
  event.target.value = '';
  if (!file) return;
  const edited = state.dirty || Object.keys(simulationEdits()).length;
  if (edited && !window.confirm(`Replace the current model with ${file.name}? Your edits will be lost.`)) return;
  fileMessage(`Opening ${file.name}…`);
  $('header').inert = true;
  document.querySelectorAll('main > section').forEach(section => { section.inert = true; });
  try {
    const response = await fetch('/api/model', {method: 'PUT', headers: modelHeaders(), body: file});
    if (!response.ok) throw await fileError(response);
    replaceModel(await response.json());
    fileMessage();
  } catch (error) {
    fileMessage(`${file.name} · ${error.message}`, true);
  } finally {
    $('header').inert = false;
    document.querySelectorAll('main > section').forEach(section => { section.inert = false; });
    files.querySelector('summary').focus();
  }
});

$('#download-model').addEventListener('click', async () => {
  closeFiles();
  fileMessage();
  if (!validParameters()) return;
  const simulation = simulationEdits();
  if (Object.values(simulation).some(Number.isNaN)) {
    fileMessage('Enter numbers for duration, sample interval and warm-up before downloading.', true);
    return;
  }
  const draft = state.dirty || Object.keys(simulation).length;
  try {
    const response = await fetch('/api/model.edn', {
      method: draft ? 'POST' : 'GET',
      headers: modelHeaders(),
      body: draft ? encodeEdn({parameters: state.dirty ? state.parameters : null, simulation}) : undefined
    });
    if (!response.ok) throw await fileError(response);
    const link = document.createElement('a');
    link.href = URL.createObjectURL(await response.blob());
    link.download = response.headers.get('Content-Disposition')?.match(/filename="([^"]+)"/)?.[1] || 'model.edn';
    link.click();
    setTimeout(() => URL.revokeObjectURL(link.href), 1000);
  } catch (error) {
    fileMessage(error.message, true);
  }
});

function setStatus(kind, label) {
  $('#solver-status').className = kind;
  $('#solver-status').textContent = label;
}

function setSolveProgress(kind, label) {
  setStatus(kind, label);
  if ($('#parameter-panel').open) {
    $('#parameter-state').textContent = label;
    $('#parameter-state').className = kind;
  }
}

async function loadModel() {
  try {
    const response = await fetch('/api/model');
    if (!response.ok) throw new Error('Could not load model');
    const data = await response.json();
    render(data);
  } catch (error) {
    $('#model-title').textContent = 'Model unavailable';
    setStatus('error', error.message);
  }
}

function openParameterPanel() {
  closeInlineEditor();
  showModel();
  $('#parameter-panel').showModal();
  $('#parameter-form input')?.focus();
}

$('#edit-parameters').addEventListener('click', openParameterPanel);
$('#parameter-panel').addEventListener('click', event => {
  const panel = event.currentTarget;
  if (event.target === panel && event.clientX < panel.getBoundingClientRect().left) panel.close();
});
$('#close-parameters').addEventListener('click', () => $('#parameter-panel').close());
$('#parameter-form').addEventListener('submit', event => {
  event.preventDefault();
  solveModel();
});
document.addEventListener('keydown', event => {
  if (event.key === 'Escape' && state.editingNodeId) closeInlineEditor({focus: true});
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

function validParameters() {
  const form = $('#parameter-form');
  const invalidInlineInput = document.querySelector('.inline-node-editor input:invalid');
  if (invalidInlineInput) {
    invalidInlineInput.reportValidity();
    invalidInlineInput.focus();
    return false;
  }
  if (!form.checkValidity()) {
    if (!$('#parameter-panel').open) openParameterPanel();
    form.reportValidity();
    return false;
  }
  return true;
}

async function solveModel() {
  if (!validParameters()) return;
  showModel();
  const buttons = [$('#solve-button'), $('#solve-parameters')];
  buttons.forEach(button => { button.disabled = true; });
  syncFileActions();
  setSolveProgress('running', 'Solving network…');
  try {
    const response = await fetch('/api/solve', {
      method: 'POST',
      headers: modelHeaders(),
      body: state.parameters ? encodeEdn(state.parameters) : ''
    });
    const data = await response.json();
    if (!response.ok) throw new Error(data.error || 'Solve failed');
    $('#parameter-panel').close();
    render(data);
  } catch (error) { setSolveProgress('error', error.message); }
  finally {
    buttons.forEach(button => { button.disabled = false; });
    syncFileActions();
  }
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
$('#fit-graph').addEventListener('click', () => fitGraph());

const graphElement = $('#graph');
const nodesElement = $('#nodes');

graphElement.addEventListener('toggle', positionEditor, true);
nodesElement.addEventListener('focusin', event => {
  const card = event.target.closest('.node');
  if (!card || !card.matches(':focus-visible')) return;
  const rect = card.getBoundingClientRect();
  const graph = graphElement.getBoundingClientRect();
  if (rect.left >= graph.left && rect.right <= graph.right &&
      rect.top >= graph.top && rect.bottom <= graph.bottom) return;
  state.viewport.x += graph.left + graph.width / 2 - rect.left - rect.width / 2;
  state.viewport.y += graph.top + graph.height / 2 - rect.top - rect.height / 2;
  state.autoFit = false;
  applyViewport();
});

graphElement.addEventListener('click', event => {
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

graphElement.addEventListener('input', event => {
  const input = event.target.closest('.inline-node-editor input[data-scope]');
  if (!input) return;
  applyParameterInput(input);
  renderParameterEditor();
});

graphElement.addEventListener('wheel', event => {
  if (event.target.closest('.inline-node-editor')) return;
  event.preventDefault();
  zoomGraph(Math.exp(-event.deltaY * .0015), event.clientX, event.clientY);
}, { passive: false });

graphElement.addEventListener('pointerdown', event => {
  if (event.button !== 0 || event.target.closest('.node, .inline-node-editor')) return;
  closeInlineEditor();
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
  if (!event.target.closest('.node, .inline-node-editor')) fitGraph();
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
function syncSimulationControls() {
  const sim = state.simulation;
  syncFileActions();
  const stale = sim.result && sim.model !== JSON.stringify(state.parameters);
  $('#simulation-note').hidden = !state.dirty;
  $('#simulation-stale').hidden = !stale;
  $('#simulation-playback').hidden = !sim.result || stale;
  $('#run-simulation').disabled = $('#replay-simulation').disabled = sim.running || state.dirty;
  $('#cancel-simulation').hidden = $('#simulation-progress').hidden = !sim.running;
  $('#simulation-seed-label').hidden = $('#reset-time-range').hidden =
    $('#replay-simulation').hidden = $('.simulation-hint').hidden = !sim.result;
}

function setSimulationStatus(kind, label) {
  state.simulation.running = kind === 'running';
  $('#simulation-status').className = kind;
  $('#simulation-status').textContent = label;
  syncSimulationControls();
}

function simulationTimeline() {
  return state.simulation.result?.timeline || {timeUnit: 'seconds', secondsPerUnit: 1};
}

function relativeTimeLabel(time) {
  const unit = unitSymbols[simulationTimeline().timeUnit] || 's';
  return `t+${metric(time)} ${unit}`;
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
  if (!date) return compact ? `${metric(time)} ${unitSymbols[simulationTimeline().timeUnit] || 's'}` : relativeTimeLabel(time);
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

function showingSimulation() {
  return !!state.simulation.frame;
}

function showModel() {
  if (!showingSimulation()) return;
  pauseSimulationPlayback();
  state.simulation.frame = null;
  $('#toggle-frame').textContent = 'Show simulation';
  $('#graph').classList.remove('simulated');
  $('#results-title').textContent = 'Workload results';
  setSolvedStatus();
  state.lastData.nodes.forEach(node => {
    const facts = document.querySelector(`[data-node-id="${CSS.escape(node.id)}"] .facts`);
    facts.innerHTML = stationFacts(node, node.metrics);
  });
  syncParameterPreview();
}

function renderTopologySimulationFrame(time = state.simulation.playhead) {
  const bucket = selectedSimulationBucket(time);
  if (!bucket || bucket === state.simulation.frame || $('#simulation-playback').hidden) return;
  if ($('#parameter-panel').open || state.editingNodeId) return;
  if (!showingSimulation()) {
    $('#graph').classList.add('simulated');
    $('#results-title').textContent = 'Analytic workload results';
    $('#toggle-frame').textContent = 'Show model';
    $('#method').textContent = $('#peak').textContent = '';
    scheduleLayout();
  }
  state.simulation.frame = bucket;
  setStatus('', `Simulation · ${formatSimulationTime(bucket.start, true)} – ${formatSimulationTime(bucket.end, true)}`);
  state.lastData.nodes.forEach(node => {
    const facts = document.querySelector(`[data-node-id="${CSS.escape(node.id)}"] .facts`);
    const values = bucket.nodes?.[node.id] || bucket.tasks?.[node.id];
    facts.innerHTML = values ? stationFacts(node, values, true) : 'No samples';
  });
  state.lastData.workloads.forEach(workload => {
    const facts = document.querySelector(`[data-node-id="${CSS.escape(workload.id)}"] .facts`);
    const values = bucket.classes?.[workload.classId];
    facts.innerHTML = values ? workloadFacts(workload, values) : 'No samples';
  });
}

$('#toggle-frame').addEventListener('click', () => {
  if (showingSimulation()) showModel();
  else renderTopologySimulationFrame();
});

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
  $('#simulation-play').setAttribute('aria-label', 'Play simulation');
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
  renderTopologySimulationFrame();
  if (state.simulation.playhead >= state.simulation.result.duration) setSimulationPlayhead(0);
  state.simulation.playing = true;
  state.simulation.lastPlaybackAt = null;
  $('#simulation-play').textContent = 'Pause';
  $('#simulation-play').setAttribute('aria-label', 'Pause simulation');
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
  const width = canvas.clientWidth;
  const height = Math.max(180, canvas.clientHeight);
  if (canvas.width !== Math.round(width * dpr) || canvas.height !== Math.round(height * dpr)) {
    canvas.width = Math.round(width * dpr);
    canvas.height = Math.round(height * dpr);
  }
  const context = canvas.getContext('2d');
  context.setTransform(dpr, 0, 0, dpr, 0, 0);
  return {context, width, height, left: 48, right: width - 14, top: 12, bottom: height - 29};
}

function chartValue(key, value) {
  return key === 'utilizationPerServer' ? utilization(value) : metric(value);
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
  ctx.fillStyle = '#64748b'; ctx.font = '12px system-ui, sans-serif';
  for (let index = 0; index < 5; index += 1) {
    const y = top + (index / 4) * (bottom - top);
    ctx.beginPath(); ctx.moveTo(left, y); ctx.lineTo(right, y); ctx.stroke();
    const value = maximum * (1 - index / 4);
    ctx.fillText(chartValue(metric, value), 3, y + 3);
  }
  ctx.fillText(formatSimulationTime(rangeStart, true), left, height - 8);
  const endLabel = formatSimulationTime(rangeEnd, true);
  ctx.fillText(endLabel, right - ctx.measureText(endLabel).width, height - 8);
  const xFor = time => left + ((time - rangeStart) / Math.max(rangeEnd - rangeStart, 1e-12)) * (right - left);
  const yFor = value => bottom - (value / maximum) * (bottom - top);
  [...allSeries.entries()].forEach(([id, points], index) => {
    if (hidden.has(id)) return;
    ctx.strokeStyle = palette[index % palette.length];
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
  if (legend.childElementCount) return;
  legend.innerHTML = [...allSeries.keys()].map((id, index) =>
    `<button type="button" data-series-id="${escapeHtml(id)}" data-scope="${scope}" data-metric="${metric}" aria-pressed="true" style="--series-color:${palette[index % palette.length]}">${htmlTitle(id)}</button>`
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
    .map(([id, values]) => `<div>${htmlTitle(id)}: ${chartValue(metric, values[metric])}</div>`)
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
    if (showingSimulation()) renderTopologySimulationFrame(time);
    showSimulationTooltip(canvas, event, time);
  });
  canvas.addEventListener('pointerleave', () => {
    if (!state.simulation.drag) state.simulation.hoverTime = null;
    $('#simulation-tooltip').hidden = true;
    renderSimulationCharts();
    if (showingSimulation()) renderTopologySimulationFrame(state.simulation.playhead);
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
  for (const item of button.parentElement.children) {
    item.setAttribute('aria-pressed', String(!hidden.has(item.dataset.seriesId)));
  }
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
    if (job.status === 'complete') {
      pauseSimulationPlayback();
      state.simulation.result = job.result;
      state.simulation.model = state.simulation.pendingModel;
      simulationCanvases.forEach(canvas => {
        canvas.nextElementSibling.replaceChildren();
        const key = canvas.dataset.metric;
        const unit = unitSymbols[simulationTimeline().timeUnit];
        canvas.previousElementSibling.dataset.unit = key === 'throughput' ? ` (/${unit})` :
          key.endsWith('Time') ? ` (${unit})` : '';
      });
      state.simulation.range = [0, job.result.duration];
      state.simulation.hoverTime = null;
      state.simulation.hidden.clear();
      $('#simulation-dashboard').hidden = false;
      $('#simulation-scrubber').min = 0;
      $('#simulation-scrubber').max = job.result.duration;
      $('#simulation-scrubber').step = Math.max(job.result.samplePeriod / 10, 1e-9);
      $('#simulation-seed-label').textContent = `seed ${job.result.rng.seed}`;
      $('#simulation-progress').value = 1;
      setSimulationStatus('success', 'Simulation complete');
      setSimulationPlayhead(0);
    } else setSimulationStatus(job.status === 'cancelled' ? 'warning' : 'error', job.error || title(job.status));
  } catch (error) {
    setSimulationStatus('error', error.message);
  }
}

function simulationSettings() {
  return {
    duration: $('#sim-duration').valueAsNumber,
    samplePeriod: $('#sim-period').valueAsNumber,
    warmUp: $('#sim-warmup').valueAsNumber,
    seed: $('#sim-seed').value.trim() || null,
    startTime: $('#sim-start-time').value.trim() || null,
    displayTimeZone: $('#sim-time-zone').value.trim() || null,
    timeUnit: $('#sim-time-unit').value
  };
}

async function runSimulation() {
  const settings = simulationSettings();
  const {duration, samplePeriod, warmUp, seed, startTime, displayTimeZone} = settings;
  let validZone = true;
  try { if (displayTimeZone) new Intl.DateTimeFormat('en', {timeZone: displayTimeZone}); }
  catch (_) { validZone = false; }
  const validStart = !startTime || (/([zZ]|[+-]\d\d:\d\d)$/.test(startTime) && Number.isFinite(Date.parse(startTime)));
  const invalid = [
    [!(duration > 0), 'duration', 'Duration must be positive.'],
    [!(samplePeriod > 0) || samplePeriod > duration, 'period', 'Choose a positive interval no longer than the duration.'],
    [!(warmUp >= 0), 'warmup', 'Warm-up must be zero or greater.'],
    [seed && !/^[0-9a-fA-F]{32}$/.test(seed), 'seed', 'Enter 32 hexadecimal digits or leave the seed blank.'],
    [!validStart, 'start-time', 'Include a date, time and UTC offset, such as 2026-07-20T13:00:00Z.'],
    [!validZone, 'time-zone', 'Enter a time zone such as America/Chicago.']
  ].find(([failed]) => failed);
  if (invalid) {
    const field = $(`#sim-${invalid[1]}`);
    if (field.closest('details')) field.closest('details').open = true;
    field.focus();
    setSimulationStatus('error', invalid[2]);
    return;
  }
  showModel();
  closeInlineEditor();
  state.simulation.pendingModel = JSON.stringify(state.solvedParameters);
  state.simulation.jobId = null;
  $('#simulation-progress').value = 0;
  setSimulationStatus('running', 'Starting simulation…');
  try {
    const response = await fetch('/api/simulations', {
      method: 'POST', headers: modelHeaders(),
      body: encodeEdn(settings)
    });
    const job = await response.json();
    if (!response.ok) throw new Error(job.error || 'Could not start simulation');
    state.simulation.jobId = job.id;
    pollSimulation();
  } catch (error) {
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
