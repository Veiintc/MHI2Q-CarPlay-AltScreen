"""Add bounded P1002 SI tracing to the pinned ABI 2 sources."""


def stage_trace(work, tools, replace_once):
    for name in ('p1002_si_trace.c', 'p1002_si_trace.h'):
        (work / name).write_bytes((tools / name).read_bytes())

    def edit(name, replacements):
        path = work / name
        text = '#include "p1002_si_trace.h"\n' + path.read_text(encoding='utf-8')
        for before, after in replacements:
            text = replace_once(text, before, after)
        path.write_text(text, encoding='utf-8')

    edit('si_controller.c', (
        ('    if (active && state.app==-1 && !alive) {',
         '''    int flags = (state.device != 0) | ((active && active->id == state.device) << 1) |
                ((pid != 0) << 2) | ((control.wired_pending != 0) << 3);
    p1002_si_record(P1002_SI_STATE, state.app, state.state, flags);
    if (active && state.app==-1 && !alive) {'''),
        ('        pthread_mutex_lock(&lock);t->state=3;t->reply.result=result;fill(&t->reply,p);',
         '''        p1002_si_record(P1002_SI_CHILD_EVENT, r.event_kind, r.native_state, result);
        pthread_mutex_lock(&lock);t->state=3;t->reply.result=result;fill(&t->reply,p);'''),
        ('    t->reply.result=result; fill(&t->reply,p); t->state=3;',
         '''    t->reply.result=result; fill(&t->reply,p); t->state=3;
    if (r.operation == SI_ACTIVATE)
        p1002_si_record(P1002_SI_ACTIVATE, result, t->reply.app, t->reply.app_state);'''),
    ))
    edit('si_native.c', (
        ('    if (!receiver_available() || !si_control_prepare(id)) { event(h,11); return 1; }',
         '''    int available = receiver_available();
    int admitted = available && si_control_prepare(id);
    p1002_si_record(P1002_SI_PREPARE, retry, available, admitted);
    if (!admitted) { event(h,11); return 1; }'''),
        ('    reset_jobs(h,2); event(h,18);',
         '''    p1002_si_record(P1002_SI_CLEANUP, error, port_reset, 0);
    reset_jobs(h,2); event(h,18);'''),
        ('    if (r && get(r,28)==2) return app!=0 || !si_control_prepare(device);',
         '''    if (r && get(r,28)==2) {
        int blocked = app!=0 || !si_control_prepare(device);
        p1002_si_record(P1002_SI_CONNECT, app, blocked, 0);
        return blocked;
    }'''),
        ('    return r && get(r,28)==2 && si_control_prepare(device);',
         '''    if (!r || get(r,28)!=2) return 0;
    int admitted = si_control_prepare(device);
    p1002_si_record(P1002_SI_CONNECTOR, admitted, 0, 0);
    return admitted;'''),
    ))
    edit('si_adapter.c', (
        ('        int wireless_child=match && mode==1;',
         '''        int wireless_child=match && mode==1;
        if (match) p1002_si_record(P1002_SI_DIO_GATE, transport, admitted, mode);'''),
        ('            if (wireless_child && rc>0) si_control_child_started(session,(uint32_t)rc);',
         '''            if (match) p1002_si_record(P1002_SI_DIO_SPAWN, wireless_child, rc>0, rc<0 ? errno : 0);
            if (wireless_child && rc>0) si_control_child_started(session,(uint32_t)rc);'''),
        ("    buf[n] = '\\0';\n    if (strncmp(buf, \"STATUS\", 6) == 0) {",
         '''    if (n == 6 && memcmp(buf, "TRACE\\n", 6) == 0) {
        p1002_si_dump(fd);
        return;
    }
    buf[n] = '\\0';
    if (strncmp(buf, "STATUS", 6) == 0) {'''),
    ))
