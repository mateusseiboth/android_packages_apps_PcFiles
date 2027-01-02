/*
 * The line protocol of pc-sharesd (README.md): a word, then key=value fields with percent-coded values. Shared by
 * main.c (shares and the file server) and cdaudio.c (audio CDs).
 */
#ifndef PC_SHARESD_PROTOCOL_H
#define PC_SHARESD_PROTOCOL_H

#include <stddef.h>

#define FIELD_MAX 1024
#define MAX_FIELDS 24

struct field {
	char key[24];
	char value[FIELD_MAX];
};

struct request {
	char word[16];
	struct field fields[MAX_FIELDS];
	int count;
};

/* The value of [key], "" when the request has none. */
const char *get(const struct request *r, const char *key);

/* Percent-codes the bytes the line protocol keeps apart: anything outside [A-Za-z0-9._/:+-]. */
void encode_value(const char *in, char *out, size_t cap);

void reply(int fd, const char *line);

/* "ERR code=<code> errno=<err>". */
void reply_error(int fd, const char *code, int err);

#endif
