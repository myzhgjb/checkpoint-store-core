/* 检查点存储与崩溃恢复 · 工作台前端
 * 纯原生 JS，无构建、无 CDN 依赖，离线可跑。
 */

const STATE_META = {
    CREATED: ['gray', '已创建'],
    RUNNING: ['blue', '执行中'],
    PAUSED: ['amber', '已暂停'],
    COMPLETED: ['green', '已完成'],
    FAILED: ['red', '已失败']
};

const STATE_FLOW = [
    { key: 'CREATED', label: '已创建' },
    { key: 'RUNNING', label: '执行中' },
    { key: 'PAUSED', label: '已暂停' },
    { key: 'COMPLETED', label: '已完成' }
];

const state = {
    selectedId: null,
    runs: [],
    dashboard: null,
    detail: null,
    expanded: new Set()
};

/* ---------------- 基础工具 ---------------- */

async function api(path, options = {}) {
    const opts = Object.assign({ headers: { 'Content-Type': 'application/json' } }, options);
    const res = await fetch(path, opts);
    const text = await res.text();
    let data = null;
    try { data = text ? JSON.parse(text) : null; } catch (e) { data = { message: text }; }
    if (!res.ok) throw new Error((data && data.message) || ('请求失败 ' + res.status));
    return data;
}

function toast(msg, isErr = false) {
    const el = document.getElementById('toast');
    el.textContent = msg;
    el.className = 'toast show' + (isErr ? ' err' : '');
    clearTimeout(el._timer);
    el._timer = setTimeout(() => { el.className = 'toast'; }, 3400);
}

function esc(s) {
    if (s === null || s === undefined) return '';
    return String(s).replace(/[&<>"']/g, c => ({
        '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'
    })[c]);
}

function badge(text, color) {
    return `<span class="badge ${color}">${esc(text)}</span>`;
}

function clock(iso) {
    if (!iso) return '--';
    const d = new Date(iso);
    if (isNaN(d.getTime())) return String(iso).replace('T', ' ').slice(11, 23);
    const p = n => String(n).padStart(2, '0');
    return `${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}.${String(d.getMilliseconds()).padStart(3, '0')}`;
}

/* ---------------- 数据加载 ---------------- */

async function reload(keep = true) {
    const [dashboard, runs] = await Promise.all([api('/api/dashboard'), api('/api/runs')]);
    state.dashboard = dashboard;
    state.runs = runs;

    if (!keep || !state.selectedId || !runs.some(r => r.runId === state.selectedId)) {
        const unfinished = runs.find(r => r.state !== 'COMPLETED' && r.state !== 'FAILED');
        state.selectedId = unfinished ? unfinished.runId : (runs.length ? runs[0].runId : null);
    }
    if (state.selectedId) {
        state.detail = await api('/api/runs/' + encodeURIComponent(state.selectedId));
    } else {
        state.detail = null;
    }
    render();
}

/* ---------------- 渲染 ---------------- */

function render() {
    renderKpis();
    renderList();
    renderDetail();
    const d = state.dashboard || {};
    document.getElementById('modeBadge').textContent = '落盘 ' + (d.durabilityMode || '--');
    document.getElementById('cpBadge').textContent = '检查点 ' + (d.checkpointCount || 0);
    document.getElementById('recBadge').textContent = '恢复 ' + (d.recoveryCount || 0) + ' 次';
    document.getElementById('listHint').textContent =
        (d.corruptedLines ? '坏行 ' + d.corruptedLines + ' · ' : '') + '内存优先';
    // 落盘对比结果跟着主渲染一起画，避免刷新后出现"面板晚一拍才填充"的观感
    if (d.lastBench) {
        renderBench(d.lastBench);
    }
}

function renderKpis() {
    const d = state.dashboard || {};
    const items = [
        { label: 'Run 总数', value: d.runCount || 0, foot: '每个 run 一个 JSONL 文件' },
        { label: '检查点总数', value: d.checkpointCount || 0, foot: 'append-only，只追加不修改' },
        { label: '未完结 Run', value: d.unfinishedCount || 0, foot: '启动扫描会从检查点捞回' },
        { label: '平均步耗时', value: (d.avgStepMs || 0) + ' <small>ms</small>', foot: '单步执行 + 落盘' },
        { label: '恢复次数', value: d.recoveryCount || 0, foot: '崩溃后从检查点续跑' }
    ];
    document.getElementById('kpis').innerHTML = items.map(i => `
        <div class="kpi">
            <div class="label">${esc(i.label)}</div>
            <div class="value">${i.value}</div>
            <div class="foot">${esc(i.foot)}</div>
        </div>`).join('');
}

function renderList() {
    const box = document.getElementById('runList');
    if (!state.runs.length) {
        box.innerHTML = '<div class="empty">还没有运行记录</div>';
        return;
    }
    box.innerHTML = state.runs.map(r => {
        const meta = STATE_META[r.state] || ['gray', r.state];
        const active = r.runId === state.selectedId ? ' active' : '';
        const mem = r.inMemory ? '<span class="mem">内存中</span>' : '<span class="mem disk">仅磁盘</span>';
        const bad = r.corruption && r.corruption.corruptedLines
            ? `<span style="color:#dc2626">坏行 ${r.corruption.corruptedLines}</span>` : '';
        return `
        <div class="run-item${active}" data-id="${esc(r.runId)}">
            <div class="row1">
                <span class="name">${esc(r.title)}</span>
                ${badge(meta[1], meta[0])}
            </div>
            <div class="meta">
                <span>${esc(r.runId)}</span>
                <span>${r.completedCount}/6 步</span>
                <span>检查点 ${r.checkpointCount}</span>
                ${mem}${bad}
            </div>
        </div>`;
    }).join('');

    box.querySelectorAll('.run-item').forEach(el => {
        el.addEventListener('click', async () => {
            state.selectedId = el.dataset.id;
            state.expanded.clear();
            state.detail = await api('/api/runs/' + encodeURIComponent(state.selectedId));
            render();
        });
    });
}

function renderFlow(current) {
    const idx = STATE_FLOW.findIndex(f => f.key === current);
    const failed = current === 'FAILED';
    return `<div class="flow">` + STATE_FLOW.map((f, i) => {
        let cls = 'flow-step';
        if (idx >= 0 && i < idx) cls += ' done';
        if (i === idx) cls += (failed && i === 0 ? ' failed' : ' current');
        if (current === 'COMPLETED' && i === STATE_FLOW.length - 1) cls = 'flow-step done current';
        return `<div class="${cls}">
            <div class="dot">${i + 1}</div>
            <div class="lbl">${esc(f.label)}</div>
            <div class="flow-line"></div>
        </div>`;
    }).join('') + `</div>` + (failed ? `<div style="margin-top:8px">${badge('已失败（终态）', 'red')}</div>` : '');
}

function renderCompare(cmp) {
    if (!cmp) return '';
    const naive = cmp.naive || {};
    const resumed = cmp.resume || {};
    return `<div class="compare-grid">
        <div class="compare-card bad">
            <div class="cc-title"><span>不读检查点 · 从头重跑</span>${badge('推算', 'red')}</div>
            <div class="cc-num">${naive.executedSteps} 步</div>
            <div class="cc-foot">重复执行 <b>${naive.duplicateExecutions}</b> 次 · ${esc(naive.note || '')}</div>
        </div>
        <div class="compare-card good">
            <div class="cc-title"><span>从检查点恢复</span>${badge(cmp.resumed ? '已恢复' : '待恢复', cmp.resumed ? 'green' : 'amber')}</div>
            <div class="cc-num">${resumed.executedSteps} 步</div>
            <div class="cc-foot">重复执行 <b>${resumed.duplicateExecutions}</b> 次 · ${esc(resumed.note || '')}</div>
        </div>
    </div>`;
}

function renderCheckpoints(cps) {
    if (!cps || !cps.length) return '<div class="empty">暂无检查点</div>';
    const rows = cps.map(c => {
        const open = state.expanded.has(c.seq);
        const meta = STATE_META[c.state] || ['gray', c.state];
        return `<tr class="cp-row" data-seq="${c.seq}">
                <td class="seq">#${c.seq}</td>
                <td class="step">${esc(c.step)}</td>
                <td>${badge(meta[1], meta[0])}</td>
                <td class="dur">${c.durationMs ? c.durationMs + ' ms' : '—'}</td>
                <td class="time">${esc(clock(c.createdAt))}</td>
                <td class="expand-hint">${open ? '收起 ▾' : '快照 ▸'}</td>
            </tr>
            <tr class="payload-row ${open ? '' : 'hidden'}" data-payload="${c.seq}">
                <td colspan="6"><pre>${esc(c.payload)}</pre></td>
            </tr>`;
    }).join('');
    return `<table class="cp-table">
        <thead><tr>
            <th style="width:64px">序号</th><th>步骤</th><th>状态</th><th>耗时</th><th>落盘时间</th><th>快照</th>
        </tr></thead>
        <tbody>${rows}</tbody>
    </table>`;
}

function renderDetail() {
    const box = document.getElementById('detail');
    if (!state.detail) {
        box.innerHTML = `<div class="empty big"><div class="empty-icon">◷</div><p>选择左侧运行查看检查点时间线</p></div>`;
        return;
    }
    const d = state.detail;
    const run = d.run;
    const meta = STATE_META[run.state] || ['gray', run.state];
    const cps = d.checkpoints || [];
    const replay = d.replay || {};
    const corr = d.corruption || {};
    const dup = Math.max(0, (run.executedSteps || 0) - (run.completedCount || 0));

    box.innerHTML = `
        <div class="detail-head">
            <div class="detail-title">
                <h3>${esc(run.title)}</h3>
                <div class="sub">
                    <span>${esc(run.runId)}</span>
                    <span>创建于 ${esc(clock(new Date(run.createdAt).toISOString()))}</span>
                    <span>${d.inMemory ? '上下文在内存' : '上下文已丢弃（崩溃）'}</span>
                </div>
            </div>
            <div class="detail-actions">
                ${badge(meta[1], meta[0])}
                <button class="btn blue" id="btnAdvance">一键跑完</button>
                <button class="btn small" id="btnStep">推进一步</button>
                <button class="btn red" id="btnCrash">模拟强杀</button>
                <button class="btn green" id="btnResume">从检查点恢复</button>
            </div>
        </div>

        <div class="section">
            <div class="section-title">状态流转 <span class="tag">CREATED → RUNNING → COMPLETED</span></div>
            ${renderFlow(run.state)}
            <div class="meta-strip" style="margin-top:14px">
                <span class="chip">已完成 ${run.completedCount}/6 步</span>
                <span class="chip">物理执行 ${run.executedSteps} 次</span>
                <span class="chip ${dup > 0 ? 'danger' : 'ok'}">重复执行 ${dup} 次</span>
                <span class="chip">恢复 ${run.recoveryCount || 0} 次</span>
                <span class="chip">最后检查点 #${run.checkpointSeq || 0}</span>
                <span class="chip ${corr.corruptedLines ? 'danger' : 'ok'}">坏行 ${corr.corruptedLines || 0}</span>
                <span class="chip ${d.firstGap ? 'warn' : 'ok'}">缺口 ${d.firstGap ? '#' + d.firstGap : '无'}</span>
                <button class="btn small" id="btnCorrupt" style="padding:3px 10px">注入半行损坏</button>
            </div>
        </div>

        <div class="section">
            <div class="section-title">崩溃恢复对比 <span class="tag">崩溃前已完成 ${d.compare ? d.compare.stepsBeforeCrash : 0} 步</span></div>
            ${renderCompare(d.compare)}
        </div>

        <div class="section">
            <div class="section-title">检查点时间线 <span class="tag">${cps.length} 条 · 点行展开快照</span></div>
            ${renderCheckpoints(cps)}
            <div style="margin-top:10px;font-size:11.5px;color:#64748b">
                回放校验：重放 ${replay.replayedCount || 0} 条、重复 ${replay.duplicates || 0} 次、seq 连续
                ${replay.monotonic ? '✔' : '✘'}、终态 ${esc(replay.finalState || '--')}
            </div>
        </div>
    `;

    bindActions(run);
}

function bindActions(run) {
    const id = encodeURIComponent(run.runId);

    document.getElementById('btnAdvance').addEventListener('click', async () => {
        try {
            await api(`/api/runs/${id}/advance`, { method: 'POST' });
            await reload();
            toast('已推进到终态，检查点写在每一步之后');
        } catch (e) { toast(e.message, true); }
    });

    document.getElementById('btnStep').addEventListener('click', async () => {
        try {
            await api(`/api/runs/${id}/step`, { method: 'POST' });
            await reload();
            toast('推进一步并落检查点');
        } catch (e) { toast(e.message, true); }
    });

    document.getElementById('btnCrash').addEventListener('click', async () => {
        try {
            const r = await api(`/api/runs/${id}/crash?after=3`, { method: 'POST' });
            await reload();
            if (r.crashed) {
                toast(`已模拟强杀：完成 ${r.stepsBeforeCrash} 步后内存上下文被丢弃，检查点保留 ${r.lastCheckpointSeq} 条`);
            } else {
                toast('未触发崩溃：' + (r.reason || ''));
            }
        } catch (e) { toast(e.message, true); }
    });

    document.getElementById('btnResume').addEventListener('click', async () => {
        try {
            const r = await api(`/api/runs/${id}/resume`, { method: 'POST' });
            await reload();
            toast(`已从检查点恢复：执行 ${r.compare.resume.executedSteps} 步，重复 ${r.compare.resume.duplicateExecutions} 次`);
        } catch (e) { toast(e.message, true); }
    });

    const btnCorrupt = document.getElementById('btnCorrupt');
    if (btnCorrupt) {
        btnCorrupt.addEventListener('click', async () => {
            try {
                const r = await api(`/api/runs/${id}/corrupt-line`, { method: 'POST' });
                await reload();
                toast(`已写入半行 JSON：读到 ${r.corruption.validLines} 条完好记录，跳过 ${r.corruption.corruptedLines} 行`);
            } catch (e) { toast(e.message, true); }
        });
    }

    document.querySelectorAll('.cp-row').forEach(row => {
        row.addEventListener('click', () => {
            const seq = Number(row.dataset.seq);
            if (state.expanded.has(seq)) state.expanded.delete(seq); else state.expanded.add(seq);
            renderDetail();
        });
    });
}

/* ---------------- 落盘对比 ---------------- */

function renderBench(r) {
        const max = Math.max(r.sync.elapsedMs, r.batch.elapsedMs, 1);
        document.getElementById('benchBody').innerHTML = `
            <div class="bench-row">
                <div class="bl">SYNC<small>逐条落盘</small></div>
                <div class="bar-wrap"><div class="bar amber" style="width:${Math.max(3, r.sync.elapsedMs / max * 100)}%"></div></div>
                <div class="bv"><b>${r.sync.elapsedMs}</b> ms · ${r.sync.perItemUs} µs/条</div>
            </div>
            <div class="bench-row">
                <div class="bl">BATCH<small>批量缓冲</small></div>
                <div class="bar-wrap"><div class="bar" style="width:${Math.max(3, r.batch.elapsedMs / max * 100)}%"></div></div>
                <div class="bv"><b>${r.batch.elapsedMs}</b> ms · ${r.batch.perItemUs} µs/条</div>
            </div>
            <div class="bench-note">
                写入 ${r.count} 条检查点：SYNC ${r.sync.elapsedMs} ms，BATCH ${r.batch.elapsedMs} ms，
                快 <b>${r.speedup}×</b>；两边 flush 后读回均为
                ${r.sync.readBack} / ${r.batch.readBack} 条。${esc(r.note)}
            </div>`;
}

async function runBench(count) {
    const btn = document.getElementById('btnBench');
    btn.disabled = true;
    btn.textContent = '写入中…';
    try {
        const r = await api(`/api/durability/benchmark?count=${count}`, { method: 'POST' });
        renderBench(r);
        toast(`对比完成：BATCH 比 SYNC 快 ${r.speedup}×`);
    } catch (e) {
        toast(e.message, true);
    } finally {
        btn.disabled = false;
        btn.textContent = '运行对比';
    }
}

document.getElementById('btnBench').addEventListener('click', () => {
    runBench(Number(document.getElementById('benchCount').value || 300));
});

/* ---------------- 顶栏动作 ---------------- */

document.getElementById('btnNew').addEventListener('click', async () => {
    try {
        const titles = ['季度库存盘点 Agent', '发票核对 Agent', '合规条款抽取 Agent'];
        const title = titles[Math.floor(Math.random() * titles.length)];
        const r = await api('/api/runs', { method: 'POST', body: JSON.stringify({ title }) });
        state.selectedId = r.run.runId;
        await reload();
        toast('已创建任务 ' + r.run.runId);
    } catch (e) { toast(e.message, true); }
});

document.getElementById('btnReset').addEventListener('click', async () => {
    try {
        await api('/api/reset', { method: 'POST' });
        state.selectedId = null;
        state.expanded.clear();
        await reload(false);
        toast('演示数据已重置');
    } catch (e) { toast(e.message, true); }
});

/* ---------------- 启动 ---------------- */

(async function boot() {
    try {
        const hashId = decodeURIComponent((location.hash || '').replace('#', ''));
        if (hashId) state.selectedId = hashId;
        await reload(true);
        // 首次启动还没有对比结果时，先跑一次填上
        if (!(state.dashboard && state.dashboard.lastBench)) {
            await runBench(300);
        }
    } catch (e) {
        toast('初始化失败：' + e.message, true);
    }
})();
