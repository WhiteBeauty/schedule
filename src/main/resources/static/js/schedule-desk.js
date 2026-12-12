(() => {
    function element(tag, value, className) {
        const e = document.createElement(tag);
        if (value != null) e.textContent = value;
        if (className) e.className = className;
        return e;
    }
    function button(label, action) {
        const b = element('button', label, 'btn btn-sm');
        b.type = 'button';
        b.addEventListener('click', async () => {
            b.disabled = true;
            try { await action(); }
            catch (error) { message(b.parentNode, error.message); }
            finally { b.disabled = false; }
        });
        return b;
    }
    function message(container, text) {
        let out = container.querySelector('[data-message]');
        if (!out) {
            out = element('p');
            out.dataset.message = '';
            out.setAttribute('role', 'status');
            container.append(out);
        }
        out.textContent = text;
    }
    async function request(url, data) {
        const options = data === undefined ? {} : {method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(data)};
        const response = await fetch(url, options);
        const value = await response.text();
        let result;
        try { result = value ? JSON.parse(value) : null; } catch { throw Error('Сервис временно недоступен'); }
        if (!response.ok) throw Error(result?.error || 'Операция не выполнена');
        return result;
    }
    function iso(date) {
        return [date.getFullYear(), String(date.getMonth() + 1).padStart(2, '0'), String(date.getDate()).padStart(2, '0')].join('-');
    }
    function option(value, label) { return new Option(label, value); }
    function labelled(text, input) {
        const label = element('label', text);
        label.append(input);
        return label;
    }
    async function upcoming(box) {
        const result = await request('/api/desk/next');
        const content = box.querySelector('[data-content]');
        const title = box.querySelector('h2');
        const dateLabel = value => value.split('-').reverse().join('.');
        if (result.block) {
            const b = result.block;
            title.textContent = result.phase === 'CURRENT_BLOCK' ? 'Сейчас по плану' : 'Ближайшее занятие';
            const range = dateLabel(b.startDate) + (b.startDate === b.endDate ? '' : ' – ' + dateLabel(b.endDate));
            content.replaceChildren(element('strong', b.disciplineName || b.typeLabel), element('p', b.groupName + ' · ' + range),
                element('span', 'Блок без указанного времени звонка'));
            setTimeout(() => start(upcoming, box), 60000);
            return;
        }
        if (!result.lesson) {
            title.textContent = 'Следующая пара';
            content.textContent = 'В календаре нет предстоящих пар с назначенным временем.';
            setTimeout(() => start(upcoming, box), 60000);
            return;
        }
        const l = result.lesson;
        const current = result.phase === 'CURRENT';
        title.textContent = current ? 'Сейчас идёт пара' : 'Следующая пара';
        const timer = element('span');
        content.replaceChildren(element('strong', l.disciplineName), element('p', dateLabel(l.date) + ' · ' + l.startTime.slice(0, 5)
            + '–' + l.endTime.slice(0, 5) + ' · ' + l.groupName + ' · ' + l.roomLabel), timer);
        const end = Date.now() + result.seconds * 1000;
        const refresh = Date.now() + 60000;
        function tick() {
            const seconds = Math.max(0, Math.ceil((end - Date.now()) / 1000));
            const minutes = Math.floor(seconds / 60);
            timer.textContent = (current ? 'До конца пары ' : 'До начала ') +
                (minutes >= 60 ? Math.floor(minutes / 60) + ' ч ' : '') + (minutes % 60) + ' мин ' + (seconds % 60) + ' с';
            if (seconds === 0 || Date.now() >= refresh) setTimeout(() => start(upcoming, box), 1000);
            else setTimeout(tick, 1000);
        }
        tick();
    }
    async function board(box) {
        const data = await request('/api/desk/board');
        const content = box.querySelector('[data-content]');
        content.replaceChildren(element('p', 'Вы выручили коллег ' + data.helped + ' раз · Вас заменили ' + data.received + ' раз'));
        if (!data.offers.length) content.append(element('p', 'Открытых заявок по вашему профилю нет'));
        for (const o of data.offers) {
            const row = element('div', null, 'desk-row');
            row.append(element('strong', o.discipline), element('p', o.date + ' ' + o.start.slice(0, 5) + ' · ' + o.groupName + ' · ' + o.colleague));
            for (const [action, label] of [['accept', 'Взять замену'], ['decline', 'Пропустить']]) {
                row.append(button(label, async () => {
                    await request('/api/substitutions/' + o.id + '/' + action, {});
                    await board(box);
                }));
            }
            content.append(row);
        }
        if (data.history.length) {
            const details = element('details');
            details.append(element('summary', 'История проведённых замен'));
            for (const h of data.history) details.append(element('p', h.date + ' · ' + h.discipline + ' · '
                + (h.helped ? 'Вы заменили преподавателя ' : 'Вас заменил преподаватель ') + h.colleague));
            content.append(details);
        }
        content.append(button('Обновить заявки', () => board(box)));
    }
    function feedback(box) {
        const student = box.dataset.feedback === 'student';
        const details = element('details');
        details.append(element('summary', 'Сообщить об ошибке в расписании'));
        const form = element('form');
        const date = element('input'); date.type = 'date'; date.value = iso(new Date()); date.required = true;
        const lessons = element('select'); lessons.required = true;
        const description = element('textarea'); description.maxLength = 1000; description.required = true;
        const send = element('button', 'Отправить диспетчеру', 'btn'); send.type = 'submit';
        form.append(labelled('Дата пары', date), labelled('Занятие', lessons), labelled('Что нужно исправить', description), send);
        details.append(form); box.append(details);
        const groups = document.getElementById('groupSelect');
        let rows = [], sequence = 0;
        async function refresh() {
            const token = ++sequence;
            lessons.replaceChildren(option('', 'Выберите занятие'));
            rows = [];
            if (!date.value || (student && !groups.value)) return;
            try {
                const data = student ? (await request('/api/public/schedule?' + new URLSearchParams({
                    groupId: groups.value, from: date.value, to: date.value
                }))).lessons : await request('/api/desk/my-lessons?date=' + date.value);
                if (token !== sequence) return;
                rows = data;
                rows.forEach((l, i) => lessons.append(option(i + 1, l.startTime.slice(0, 5) + ' · ' +
                    (l.disciplineName || l.discipline) + ' · ауд. ' + l.classroom)));
                if (rows.length === 1) lessons.selectedIndex = 1;
                if (!rows.length) lessons.replaceChildren(option('', 'На эту дату пар нет'));
            } catch (error) { message(form, error.message); }
        }
        details.addEventListener('toggle', () => { if (details.open) refresh(); });
        date.addEventListener('change', refresh);
        if (student) groups.addEventListener('change', refresh);
        form.addEventListener('submit', async e => {
            e.preventDefault();
            const l = rows[Number(lessons.value) - 1];
            if (!l) return;
            send.disabled = true;
            try {
                const response = await request(student ? '/api/public/tickets' : '/api/desk/tickets', {
                    scheduleId: l.scheduleId, groupId: l.groupId, date: date.value, description: description.value
                });
                description.value = '';
                message(form, 'Диспетчеру отправлено обращение № ' + response.id);
            } catch (error) { message(form, error.message); }
            finally { send.disabled = false; }
        });
    }
    async function tickets(box) {
        const [list, rooms] = await Promise.all([request('/api/desk/tickets'), request('/api/classrooms')]);
        const content = box.querySelector('[data-content]');
        content.replaceChildren();
        if (!list.length) content.append(element('p', 'Открытых обращений нет'));
        for (const t of list) {
            const row = element('div', null, 'desk-row');
            row.append(element('strong', t.discipline + ' · ' + t.groupName), element('p', t.lessonDate + ' · ауд. ' + t.classroom +
                ' · ' + t.reporter), element('p', t.description));
            const select = element('select');
            select.setAttribute('aria-label', 'Новая аудитория');
            select.append(option('', 'Выбрать аудиторию'));
            rooms.filter(r => r.name !== t.classroom).forEach(r => select.append(option(r.name, r.name)));
            let version = null, sequence = 0;
            const apply = button('Сменить аудиторию и закрыть', async () => {
                if (!version) return;
                await request('/api/desk/tickets/' + t.id + '/close', {room: select.value, version});
                await tickets(box);
            });
            apply.disabled = true;
            select.addEventListener('change', async () => {
                const token = ++sequence;
                version = null; apply.disabled = true;
                if (!select.value) return;
                try {
                    const p = await request('/api/desk/tickets/' + t.id + '/room-preview?room=' + encodeURIComponent(select.value));
                    if (token !== sequence) return;
                    version = p.version;
                    message(row, t.lessonDate + ' · ' + t.classroom + ' → ' + select.value);
                    apply.disabled = false;
                } catch (error) { if (token === sequence) message(row, error.message); }
            });
            row.append(select, apply, button('Закрыть обращение', async () => {
                await request('/api/desk/tickets/' + t.id + '/close', {});
                await tickets(box);
            }));
            content.append(row);
        }
        content.append(button('Обновить обращения', () => tickets(box)));
    }
    function start(fn, box) { fn(box).catch(error => message(box, error.message)); }
    for (const [id, fn] of [['deskUpcoming', upcoming], ['deskBoard', board], ['deskTickets', tickets]]) {
        const box = document.getElementById(id);
        if (box) start(fn, box);
    }
    document.querySelectorAll('[data-feedback]').forEach(feedback);
})();
