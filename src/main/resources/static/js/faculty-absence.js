(() => {
    function todayIso() {
        const date = new Date();
        return [date.getFullYear(), String(date.getMonth() + 1).padStart(2, '0'), String(date.getDate()).padStart(2, '0')].join('-');
    }
    function escapeHtml(text) {
        const node = document.createElement('span');
        node.textContent = text || '';
        return node.innerHTML;
    }
    var absenceBtn = document.getElementById('absenceSubmit');
    if (absenceBtn) {
        var todayStr = todayIso();
        document.getElementById('absenceStart').value = todayStr;
        document.getElementById('absenceEnd').value = todayStr;
        loadAbsences();
        absenceBtn.addEventListener('click', function () {
            var start = document.getElementById('absenceStart').value;
            var end = document.getElementById('absenceEnd').value;
            var reason = document.getElementById('absenceReason').value;
            var out = document.getElementById('absenceResult');
            if (!start || !end) { showToast('Укажите даты', 'danger'); return; }
            if (end < start) { showToast('Дата окончания раньше начала', 'danger'); return; }
            absenceBtn.disabled = true;
            out.innerHTML = '<p class="text-muted" style="margin:0;">Оформляем отсутствие…</p>';
            fetch('/api/sick-leaves', {
                method: 'POST',
                headers: {'Content-Type': 'application/json'},
                body: JSON.stringify({startDate: start, endDate: end, reason: reason})
            }).then(function (r) { return r.json().then(function (b) { return {ok: r.ok, body: b}; }); })
              .then(function (res) {
                  if (!res.ok) {
                      out.innerHTML = '<p class="text-danger" style="margin:0;">' + escapeHtml((res.body && res.body.error) || 'Не удалось сохранить') + '</p>';
                      return;
                  }
                  var r = res.body.result || {};
                  var subs = r.listedLessons || 0, moved = (r.moved || []).length, left = (r.unresolved || []).length;
                  out.innerHTML = '<p style="margin:0;">Пар затронуто: <b>' + (r.affectedLessons || 0) + '</b>, заявок на бирже замен: <b>' + subs
                      + '</b>, перенесено: <b>' + moved + '</b>' + (left ? ', ждут решения администратора: <b>' + left + '</b>' : '') + '</p>';
                  showToast('Отсутствие сохранено', 'success');
                  loadAbsences();
                  document.dispatchEvent(new Event('notifications-updated'));
              })
              .catch(function () { out.innerHTML = '<p class="text-danger" style="margin:0;">Ошибка сети</p>'; })
              .finally(function () { absenceBtn.disabled = false; });
        });
    }

    function loadAbsences() {
        var list = document.getElementById('absenceList');
        if (!list) return;
        fetch('/api/sick-leaves').then(function (r) { return r.ok ? r.json() : []; }).then(function (items) {
            var upcoming = (items || []).filter(function (s) { return s.endDate >= todayIso(); })
                .sort(function (a, b) { return a.startDate.localeCompare(b.startDate); });
            if (!upcoming.length) { list.innerHTML = ''; return; }
            list.innerHTML = upcoming.map(function (s) {
                return '<div class="notif-item" style="align-items:center;"><div class="notif-text" style="flex:1;">'
                    + escapeHtml(s.reason || 'больничный') + ': ' + s.startDate + (s.endDate !== s.startDate ? ' по ' + s.endDate : '')
                    + '</div><button type="button" class="btn btn-sm btn-secondary" data-id="' + s.id + '">Отменить</button></div>';
            }).join('');
            list.querySelectorAll('button[data-id]').forEach(function (b) {
                b.addEventListener('click', function () {
                    if (!confirm('Отменить отсутствие? Пары вернутся на место.')) return;
                    fetch('/api/sick-leaves/' + b.dataset.id, {method: 'DELETE'}).then(function (r) {
                        if (r.ok) { showToast('Отменено', 'success'); loadAbsences(); window.location.reload(); }
                        else showToast('Не удалось отменить', 'danger');
                    });
                });
            });
        }).catch(function () {});
    }

})();
