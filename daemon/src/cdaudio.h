/* Audio CDs (#707): the CD_* requests of pc-sharesd (cdaudio.c). */
#ifndef PC_SHARESD_CDAUDIO_H
#define PC_SHARESD_CDAUDIO_H

#include "protocol.h"

/* 1 when the request was one of the audio CD's, answered on [sock]. */
int serve_cd_request(int sock, const struct request *r);

#endif
