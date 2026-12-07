#ifndef P1002_SI_TRACE_H
#define P1002_SI_TRACE_H

#include <stdint.h>

enum p1002_si_event {
    P1002_SI_STATE,
    P1002_SI_ACTIVATE,
    P1002_SI_CONNECT,
    P1002_SI_CONNECTOR,
    P1002_SI_PREPARE,
    P1002_SI_CLEANUP,
    P1002_SI_DIO_GATE,
    P1002_SI_DIO_SPAWN,
    P1002_SI_CHILD_EVENT
};

void p1002_si_record(enum p1002_si_event event, int32_t first, int32_t second, int32_t third);
void p1002_si_dump(int fd);

#endif
