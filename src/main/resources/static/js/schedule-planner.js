(() => {
    const root = document.getElementById('deskPlanner');
    if (!root) return;
    const grid = root.querySelector('[data-grid]'), week = root.querySelector('[data-week]'), group = root.querySelector('[data-group]');
    const impact = root.querySelector('[data-impact]'), preview = root.querySelector('[data-preview]');
    const days = ['Пн', 'Вт', 'Ср', 'Чт', 'Пт'];
    let rows = [], slots = [], selected = null, monday, loadSeq = 0, previewSeq = 0;

    function iso(d) {
        return [d.getFullYear(), String(d.getMonth() + 1).padStart(2, '0'), String(d.getDate()).padStart(2, '0')].join('-');
    }
    function atDay(offset) {
        const d = new Date(monday);
        d.setDate(d.getDate() + offset);
        return iso(d);
    }
    async function api(path, body) {
        const response = await fetch(path, body === undefined ? {} : {method: 'POST',
            headers: {'Content-Type': 'application/json'}, body: JSON.stringify(body)});
        const data = await response.json();
        if (!response.ok) throw Error(data.error || 'Операция недоступна');
        return data;
    }
    function clearSelection() {
        selected = null;
        previewSeq++;
        preview.replaceChildren();
        impact.textContent = '';
        grid.querySelectorAll('[aria-pressed="true"]').forEach(b => b.setAttribute('aria-pressed', 'false'));
        grid.querySelectorAll('.is-target,.is-blocked').forEach(td => td.classList.remove('is-target','is-blocked'));
    }
    function choose(lesson, button) {
        clearSelection();
        selected = lesson;
        button.setAttribute('aria-pressed','true');
        impact.textContent = 'Выберите время для ' + lesson.disciplineName;
    }
    function time(s) { return s.slice(0,5); }
    function minutes(s) { return Number(s.slice(0,2)) * 60 + Number(s.slice(3,5)); }
    function shifted(l, date, start, room) {
        const from = slots.find(p => time(p[0]) === time(l.startTime) && time(p[1]) === time(l.endTime));
        const to = slots.find(p => time(p[0]) === time(start));
        const endMinute = minutes(start) + minutes(l.endTime) - minutes(l.startTime);
        const end = from && to ? to[1] : String(Math.floor(endMinute / 60)).padStart(2,'0') + ':' + String(endMinute % 60).padStart(2,'0');
        return {...l, date, startTime: start, endTime: end, classroom: room};
    }
    function gaps(list, teacher) {
        let total = 0;
        for (let day = 0; day < days.length; day++) {
            const own = list.filter(l => l.date === atDay(day) && l.actualTeacherId === teacher);
            const used = slots.map(p => own.some(l => minutes(l.startTime) < minutes(p[1]) && minutes(p[0]) < minutes(l.endTime)));
            if (used.includes(true)) total += used.slice(used.indexOf(true), used.lastIndexOf(true) + 1).filter(x => !x).length;
        }
        return total;
    }
    function target(date, start, other) {
        if (!selected || other === selected) return null;
        const remaining = rows.filter(l => l !== selected && l !== other);
        const dest = shifted(selected, date, start, other ? other.classroom : selected.classroom);
        const additions = [dest];
        if (other) additions.push(shifted(other, selected.date, selected.startTime, selected.classroom));
        const people = new Map();
        for (const l of additions) {
            if (l.status !== 'PLANNED') return {error: 'Назначена замена или пара уже проведена'};
            if (remaining.some(r => r.date === l.date && minutes(r.startTime) < minutes(l.endTime) && minutes(l.startTime) < minutes(r.endTime)
                && (l.groupId === r.groupId || l.actualTeacherId === r.actualTeacherId || l.classroom.toLowerCase() === r.classroom.toLowerCase()))) {
                return {error: 'Группа, преподаватель или аудитория заняты'};
            }
            remaining.push(l);
            people.set(l.actualTeacherId, l.actualTeacherName);
        }
        return {move: {scheduleId: selected.scheduleId, from: selected.date, to: date, start, room: dest.classroom,
                swapId: other?.scheduleId ?? null},
            hint: Array.from(people, ([id, name]) => name + ' · окна ' + gaps(rows,id) + ' → ' + gaps(remaining,id)).join(' / ')};
    }
    function describe(s) { return s.date + ' ' + time(s.start) + '–' + time(s.end) + ' · ауд. ' + s.room; }
    async function inspect(t) {
        if (!t) return;
        const sequence = ++previewSeq;
        preview.replaceChildren();
        if (t.error) { impact.textContent = t.error; return; }
        try {
            const p = await api('/api/desk/moves/preview', t.move);
            if (sequence !== previewSeq) return;
            const teacherImpact = p.gaps.map(g => g.person + ' · окна ' + g.before + ' → ' + g.after);
            const groupImpact = (p.groupGaps || []).map(g => g.group + ' · ' + g.date + ' · окна ' + g.before + ' → ' + g.after);
            impact.textContent = [...groupImpact, ...teacherImpact].join(' / ');
            const title = document.createElement('h3'); title.textContent = 'Сравнение перед публикацией'; preview.append(title);
            for (const c of p.changes) {
                const line = document.createElement('p');
                line.textContent = c.before.group + ' · ' + c.before.discipline + ' · ' + c.before.teacher + ' · '
                    + describe(c.before) + ' → ' + describe(c.after);
                preview.append(line);
            }
            const reason = document.createElement('input');
            reason.maxLength = 240; reason.required = true;
            const label = document.createElement('label'); label.textContent = 'Причина изменения'; label.append(reason); preview.append(label);
            const save = document.createElement('button'); save.className = 'btn btn-primary'; save.textContent = 'Опубликовать изменения';
            save.onclick = async () => {
                if (!reason.value.trim()) { reason.reportValidity(); reason.focus(); return; }
                save.disabled = true;
                try {
                    await api('/api/desk/moves/publish?version=' + encodeURIComponent(p.version), {...t.move, reason: reason.value.trim()});
                    await refresh(); impact.textContent = 'Изменения опубликованы';
                    if (typeof loadPairs === 'function') loadPairs();
                } catch (e) { clearSelection(); impact.textContent = e.message; }
            };
            const cancel = document.createElement('button'); cancel.className = 'btn'; cancel.textContent = 'Отменить';
            cancel.onclick = clearSelection; preview.append(save, cancel);
        } catch (e) { if (sequence === previewSeq) impact.textContent = e.message; }
    }
    function render() {
        clearSelection(); grid.replaceChildren();
        const header = grid.createTHead().insertRow();
        for (const label of ['Время', ...days.map((v,i) => v + ' ' + atDay(i).slice(5))]) {
            const th = document.createElement('th'); th.textContent = label; header.append(th);
        }
        const body = grid.createTBody();
        const own = rows.filter(l => String(l.groupId) === group.value);
        const starts = [...new Set([...slots.map(p => time(p[0])), ...own.map(l => time(l.startTime))])].sort();
        for (const start of starts) {
            const tr = body.insertRow(); tr.insertCell().textContent = start;
            for (let i = 0; i < days.length; i++) {
                const td = tr.insertCell(), date = atDay(i);
                const entries = own.filter(l => l.date === date && time(l.startTime) === start);
                const other = entries[0];
                const b = document.createElement('button'); b.type = 'button'; b.className = 'btn btn-secondary';
                b.textContent = entries.length ? entries.map(l => l.disciplineName + ' · ' + l.actualTeacherName + ' · ' + l.classroom).join(' / ') : 'Свободно';
                td.append(b);
                if (entries.length > 1) { b.disabled = true; continue; }
                b.setAttribute('aria-pressed','false');
                b.draggable = !!other && other.status === 'PLANNED';
                b.ondragstart = e => { choose(other,b); e.dataTransfer.setData('text/plain', String(other.scheduleId)); e.dataTransfer.effectAllowed = 'move'; };
                const hint = () => {
                    const t = target(date, start, other);
                    if (t) { td.classList.add(t.error ? 'is-blocked' : 'is-target'); impact.textContent = t.error || t.hint; }
                };
                td.ondragover = e => { if (selected) e.preventDefault(); };
                td.ondragenter = e => { e.preventDefault(); hint(); };
                td.onmouseenter = hint;
                td.onmouseleave = td.ondragleave = () => td.classList.remove('is-target','is-blocked');
                td.ondrop = e => { e.preventDefault(); inspect(target(date,start,other)); };
                b.onclick = () => {
                    if (selected === other && selected) clearSelection();
                    else if (selected) inspect(target(date,start,other));
                    else if (b.draggable) choose(other,b);
                };
            }
        }
    }
    async function refresh() {
        const token = ++loadSeq;
        clearSelection();
        if (!week.value) return;
        monday = new Date(week.value + 'T12:00:00');
        monday.setDate(monday.getDate() - (monday.getDay()+6)%7);
        try {
            const data = await api('/api/schedule/range?from=' + atDay(0) + '&to=' + atDay(6));
            if (token !== loadSeq) return;
            rows = data.lessons.filter(l => !['CANCELLED','INDEPENDENT_WORK'].includes(l.status));
            render();
        } catch (e) { if (token === loadSeq) impact.textContent = e.message; }
    }
    week.value = iso(new Date());
    document.addEventListener('schedule-published', refresh);
    week.onchange = refresh; group.onchange = render;
    Promise.all([api('/api/groups'),api('/api/desk/slots')]).then(([groups, gridSlots]) => {
        slots = gridSlots;
        groups.forEach(g => group.add(new Option(g.name,g.id)));
        return refresh();
    }).catch(e => { impact.textContent = e.message; });
})();
