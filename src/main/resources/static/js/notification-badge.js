(() => {
    let sequence = 0;
    async function refresh() {
        const token = ++sequence;
        try {
            const res = await fetch('/api/notifications/unread-count');
            if (!res.ok) return;
            const {unread} = await res.json();
            if (sequence !== token) return;
            for (const badge of document.querySelectorAll('[data-unread-badge], #bellBadge')) {
                badge.hidden = !unread;
                badge.style.display = unread ? 'inline-flex' : 'none';
                badge.textContent = unread > 99 ? '99+' : String(unread);
                badge.setAttribute('aria-label', 'Непрочитанных уведомлений ' + unread);
            }
        } catch {}
    }
    refresh();
    document.addEventListener('notifications-updated', refresh);
    document.addEventListener('visibilitychange', () => { if (!document.hidden) refresh(); });
    setInterval(() => { if (!document.hidden) refresh(); }, 60000);
})();
