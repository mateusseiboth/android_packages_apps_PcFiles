/*
 * Audio CDs (#707): pc-sharesd reads the optical drives for Files, which shows an audio CD's tracks as WAV files and
 * rips them. An audio CD has no file system, so vold never mounts it. Its table of contents comes from the kernel's
 * CD-ROM ioctls, the tracks are read as raw CD-DA sectors (CDROMREADAUDIO: 2352 bytes, 588 stereo frames of 16-bit
 * little-endian PCM at 44.1 kHz), and the CD-Text (album and track titles, when the disc has them) with SG_IO.
 *
 *   CD_LIST                             DRIVE name= state= per drive; DISC, TRACK and TEXT lines per disc; then OK
 *   CD_READ drive= lba= count= [lenient=1]
 *                                       OK bytes=N, then N bytes of PCM; a strict read stops at a sector that
 *                                       does not read, a lenient one (playback) gives silence for it
 *   CD_EJECT drive=                     opens the tray
 *
 * The drives are /dev/block/sr* (ueventd's nodes), or /dev/sr* on a host trial.
 */
#define _GNU_SOURCE
#include <ctype.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <linux/cdrom.h>
#include <scsi/sg.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <unistd.h>

#include "cdaudio.h"

#define SECTOR_BYTES 2352
/* Sectors per CDROMREADAUDIO: the kernel takes up to 75 (one second). */
#define CHUNK_SECTORS 24
#define READ_TRIES 3
/* The longest disc: 99 minutes of sectors, 75 a second. */
#define MAX_SECTORS (99L * 60 * 75)
#define MAX_TRACKS 99
#define MAX_DRIVES 16
#define DRIVE_NAME_CAP 8
/* The lead-out, lead-in and pre-gap between the audio session and the data session of a CD-Extra. */
#define SESSION_GAP 11400
#define TEXT_PACK_BYTES 18
#define TEXT_CAP 160
#define TEXT_BUFFER (4 + 8 * 256 * TEXT_PACK_BYTES)
#define SCSI_TIMEOUT_MS 10000

struct track {
	int number;
	int start; /* LBA */
	int sectors;
	int is_audio;
};

struct toc {
	int count;
	int leadout;
	struct track tracks[MAX_TRACKS];
};

/* CD-Text of block 0 (the disc's first language): index 0 is the disc, then each track by number. */
struct cd_text {
	char title[MAX_TRACKS + 1][TEXT_CAP];
	char performer[MAX_TRACKS + 1][TEXT_CAP];
};

static void reply_line(int sock, const char *fmt, ...) __attribute__((format(printf, 2, 3)));

static void reply_line(int sock, const char *fmt, ...)
{
	char line[2048];
	va_list args;
	va_start(args, fmt);
	vsnprintf(line, sizeof line, fmt, args);
	va_end(args);
	reply(sock, line);
}

/* ---- drives -------------------------------------------------------------------------- */

static int is_drive_name(const char *name)
{
	size_t n = strlen(name);
	if (n < 3 || n >= DRIVE_NAME_CAP || strncmp(name, "sr", 2))
		return 0;
	for (size_t i = 2; i < n; i++)
		if (!isdigit((unsigned char)name[i]))
			return 0;
	return 1;
}

static const char *const DEVICE_DIRS[] = { "/dev/block", "/dev" };

static int open_drive(const char *name)
{
	char path[64];
	int fd = -1;
	for (size_t i = 0; fd < 0 && i < sizeof DEVICE_DIRS / sizeof *DEVICE_DIRS; i++) {
		snprintf(path, sizeof path, "%s/%s", DEVICE_DIRS[i], name);
		/* O_NONBLOCK: the kernel opens a drive without a disc, and never waits for the tray. */
		fd = open(path, O_RDONLY | O_NONBLOCK | O_CLOEXEC);
	}
	return fd;
}

static int compare_names(const void *a, const void *b)
{
	return strcmp((const char *)a, (const char *)b);
}

/* The drives' names (sr0, sr1...) of the first device folder that has any. */
static int find_drives(char names[][DRIVE_NAME_CAP], int max)
{
	int count = 0;
	for (size_t i = 0; !count && i < sizeof DEVICE_DIRS / sizeof *DEVICE_DIRS; i++) {
		DIR *dir = opendir(DEVICE_DIRS[i]);
		struct dirent *entry;
		while (dir && count < max && (entry = readdir(dir)))
			if (is_drive_name(entry->d_name))
				snprintf(names[count++], DRIVE_NAME_CAP, "%s", entry->d_name);
		if (dir)
			closedir(dir);
	}
	qsort(names, (size_t)count, DRIVE_NAME_CAP, compare_names);
	return count;
}

static const char *drive_state(int fd)
{
	switch (ioctl(fd, CDROM_DRIVE_STATUS, CDSL_CURRENT)) {
	case CDS_DISC_OK:
		return "disc";
	case CDS_NO_DISC:
		return "empty";
	case CDS_TRAY_OPEN:
		return "open";
	case CDS_DRIVE_NOT_READY:
		return "busy";
	default:
		return "unknown";
	}
}

/* ---- the table of contents ----------------------------------------------------------- */

static int read_entry(int fd, int track, int *lba, int *is_audio)
{
	struct cdrom_tocentry entry;
	memset(&entry, 0, sizeof entry);
	entry.cdte_track = (unsigned char)track;
	entry.cdte_format = CDROM_LBA;
	if (ioctl(fd, CDROMREADTOCENTRY, &entry))
		return -1;
	*lba = entry.cdte_addr.lba;
	*is_audio = !(entry.cdte_ctrl & CDROM_DATA_TRACK);
	return 0;
}

static int read_toc(int fd, struct toc *toc)
{
	struct cdrom_tochdr header;
	int unused;
	memset(toc, 0, sizeof *toc);
	if (ioctl(fd, CDROMREADTOCHDR, &header))
		return -1;
	if (header.cdth_trk0 < 1 || header.cdth_trk1 < header.cdth_trk0 || header.cdth_trk1 > MAX_TRACKS)
		return -1;
	for (int n = header.cdth_trk0; n <= header.cdth_trk1; n++) {
		struct track *t = &toc->tracks[toc->count++];
		t->number = n;
		if (read_entry(fd, n, &t->start, &t->is_audio))
			return -1;
	}
	if (read_entry(fd, CDROM_LEADOUT, &toc->leadout, &unused))
		return -1;
	for (int i = 0; i < toc->count; i++) {
		struct track *t = &toc->tracks[i];
		const struct track *next = i + 1 < toc->count ? &toc->tracks[i + 1] : NULL;
		int end = next ? next->start : toc->leadout;
		/* The last audio track of a CD-Extra ends its session: the gap before the data session is not audio. */
		if (t->is_audio && next && !next->is_audio && end - SESSION_GAP > t->start)
			end -= SESSION_GAP;
		t->sectors = end > t->start ? end - t->start : 0;
	}
	return 0;
}

/* ---- CD-Text --------------------------------------------------------------------------- */

/* READ TOC/PMA/ATIP, format 5 (CD-Text); the whole answer's length as the drive reports it, or -1 (most discs have
 * none). */
static int scsi_read_text(int fd, unsigned char *buf, int cap)
{
	unsigned char cdb[10] = { GPCMD_READ_TOC_PMA_ATIP, 0, 5, 0, 0, 0, 0, (unsigned char)(cap >> 8),
				  (unsigned char)cap, 0 };
	unsigned char sense[32];
	struct sg_io_hdr io;
	memset(&io, 0, sizeof io);
	io.interface_id = 'S';
	io.dxfer_direction = SG_DXFER_FROM_DEV;
	io.cmd_len = sizeof cdb;
	io.cmdp = cdb;
	io.mx_sb_len = sizeof sense;
	io.sbp = sense;
	io.dxferp = buf;
	io.dxfer_len = (unsigned)cap;
	io.timeout = SCSI_TIMEOUT_MS;
	if (ioctl(fd, SG_IO, &io) || (io.info & SG_INFO_OK_MASK) != SG_INFO_OK)
		return -1;
	return (buf[0] << 8 | buf[1]) + 2;
}

/* Appends a Latin-1 byte as UTF-8 (CD-Text's single-byte text is ISO 8859-1 or ASCII). */
static void append_latin1(char *out, unsigned char c)
{
	size_t n = strlen(out);
	if (c < 0x80 && n + 1 < TEXT_CAP) {
		out[n] = (char)c;
		out[n + 1] = 0;
	} else if (c >= 0x80 && n + 2 < TEXT_CAP) {
		out[n] = (char)(0xC0 | c >> 6);
		out[n + 1] = (char)(0x80 | (c & 0x3F));
		out[n + 2] = 0;
	}
}

/*
 * Titles (pack 0x80) and performers (0x81): each pack holds 12 bytes of text that start with the string of the track
 * it names; a NUL ends a string and the next one is the next track's. A lone TAB means "the same as the track before".
 */
static void parse_text(const unsigned char *buf, int length, struct cd_text *text)
{
	memset(text, 0, sizeof *text);
	for (int p = 4; p + TEXT_PACK_BYTES <= length; p += TEXT_PACK_BYTES) {
		const unsigned char *pack = buf + p;
		int is_double_byte = pack[3] & 0x80;
		int block = (pack[3] >> 4) & 7;
		char (*target)[TEXT_CAP] = pack[0] == 0x80 ? text->title : pack[0] == 0x81 ? text->performer : NULL;
		if (!target || block || is_double_byte)
			continue;
		int track = pack[1] & 0x7F;
		for (int i = 4; i < 16 && track <= MAX_TRACKS; i++) {
			if (pack[i])
				append_latin1(target[track], pack[i]);
			else
				track++;
		}
	}
	for (int i = 1; i <= MAX_TRACKS; i++) {
		if (!strcmp(text->title[i], "\t"))
			strcpy(text->title[i], text->title[i - 1]);
		if (!strcmp(text->performer[i], "\t"))
			strcpy(text->performer[i], text->performer[i - 1]);
	}
}

/* 0 when the disc has CD-Text; asks for the length first, as some drives refuse a longer answer than they have. */
static int read_text(int fd, struct cd_text *text)
{
	static unsigned char buf[TEXT_BUFFER];
	int total = scsi_read_text(fd, buf, 4);
	if (total <= 4)
		return -1;
	int cap = total < TEXT_BUFFER ? total : TEXT_BUFFER;
	total = scsi_read_text(fd, buf, cap);
	if (total <= 4)
		return -1;
	parse_text(buf, total < cap ? total : cap, text);
	return 0;
}

/* ---- CD_LIST --------------------------------------------------------------------------- */

static void reply_text(int sock, const char *drive, int index, const struct cd_text *text)
{
	char title[3 * TEXT_CAP + 4], performer[3 * TEXT_CAP + 4];
	if (!text->title[index][0] && !text->performer[index][0])
		return;
	encode_value(text->title[index], title, sizeof title);
	encode_value(text->performer[index], performer, sizeof performer);
	reply_line(sock, "TEXT drive=%s track=%d title=%s performer=%s\n", drive, index, title, performer);
}

static void reply_disc(int sock, int fd, const char *drive)
{
	static struct toc toc;
	static struct cd_text text;
	if (read_toc(fd, &toc))
		return;
	reply_line(sock, "DISC drive=%s leadout=%d\n", drive, toc.leadout);
	for (int i = 0; i < toc.count; i++) {
		const struct track *t = &toc.tracks[i];
		reply_line(sock, "TRACK drive=%s number=%d start=%d sectors=%d audio=%d\n", drive, t->number, t->start,
			   t->sectors, t->is_audio);
	}
	if (read_text(fd, &text))
		return;
	for (int i = 0; i <= MAX_TRACKS; i++)
		reply_text(sock, drive, i, &text);
}

static void do_cd_list(int sock, const struct request *r)
{
	char names[MAX_DRIVES][DRIVE_NAME_CAP];
	int count = find_drives(names, MAX_DRIVES);
	(void)r;
	for (int i = 0; i < count; i++) {
		int fd = open_drive(names[i]);
		const char *state = fd >= 0 ? drive_state(fd) : "unknown";
		reply_line(sock, "DRIVE name=%s state=%s\n", names[i], state);
		if (fd >= 0 && !strcmp(state, "disc"))
			reply_disc(sock, fd, names[i]);
		if (fd >= 0)
			close(fd);
	}
	reply(sock, "OK\n");
}

/* ---- CD_READ --------------------------------------------------------------------------- */

static int parse_number(const char *text, long max, long *out)
{
	char *end = NULL;
	errno = 0;
	long value = strtol(text, &end, 10);
	if (!*text || *end || errno || value < 0 || value > max)
		return -1;
	*out = value;
	return 0;
}

static int read_audio(int fd, int lba, int count, unsigned char *buf)
{
	struct cdrom_read_audio request;
	memset(&request, 0, sizeof request);
	request.addr.lba = lba;
	request.addr_format = CDROM_LBA;
	request.nframes = count;
	request.buf = buf;
	for (int i = 0; i < READ_TRIES; i++)
		if (!ioctl(fd, CDROMREADAUDIO, &request))
			return 0;
	return -1;
}

/* A chunk that fails is read again sector by sector; a sector that never reads is silence when [lenient]. */
static int read_chunk(int fd, int lba, int count, unsigned char *buf, int lenient)
{
	if (!read_audio(fd, lba, count, buf))
		return 0;
	for (int i = 0; i < count; i++) {
		unsigned char *sector = buf + (size_t)i * SECTOR_BYTES;
		if (!read_audio(fd, lba + i, 1, sector))
			continue;
		if (!lenient)
			return -1;
		memset(sector, 0, SECTOR_BYTES);
	}
	return 0;
}

static int send_all(int sock, const unsigned char *buf, size_t length)
{
	while (length) {
		ssize_t sent = send(sock, buf, length, MSG_NOSIGNAL);
		if (sent < 0 && errno == EINTR)
			continue;
		if (sent <= 0)
			return -1;
		buf += sent;
		length -= (size_t)sent;
	}
	return 0;
}

static void do_cd_read(int sock, const struct request *r)
{
	static unsigned char buf[CHUNK_SECTORS * SECTOR_BYTES];
	const char *drive = get(r, "drive");
	long lba, count;
	int lenient = !strcmp(get(r, "lenient"), "1");
	if (!is_drive_name(drive) || parse_number(get(r, "lba"), MAX_SECTORS, &lba) ||
	    parse_number(get(r, "count"), MAX_SECTORS, &count) || !count)
		return reply_error(sock, "bad_request", 0);
	int fd = open_drive(drive);
	if (fd < 0)
		return reply_error(sock, "not_found", errno);
	reply_line(sock, "OK bytes=%ld\n", count * SECTOR_BYTES);
	for (long done = 0; done < count;) {
		int n = count - done < CHUNK_SECTORS ? (int)(count - done) : CHUNK_SECTORS;
		if (read_chunk(fd, (int)(lba + done), n, buf, lenient) || send_all(sock, buf, (size_t)n * SECTOR_BYTES))
			break;
		done += n;
	}
	close(fd);
}

/* ---- CD_EJECT -------------------------------------------------------------------------- */

static void do_cd_eject(int sock, const struct request *r)
{
	const char *drive = get(r, "drive");
	if (!is_drive_name(drive))
		return reply_error(sock, "bad_request", 0);
	int fd = open_drive(drive);
	if (fd < 0)
		return reply_error(sock, "not_found", errno);
	/* A door left locked by a program that ended keeps the tray shut. */
	int ignored = ioctl(fd, CDROM_LOCKDOOR, 0);
	(void)ignored;
	if (ioctl(fd, CDROMEJECT, 0))
		reply_error(sock, errno == EBUSY ? "busy" : "failed", errno);
	else
		reply(sock, "OK\n");
	close(fd);
}

static const struct {
	const char *word;
	void (*handle)(int sock, const struct request *r);
} CD_REQUESTS[] = {
	{ "CD_LIST", do_cd_list },
	{ "CD_READ", do_cd_read },
	{ "CD_EJECT", do_cd_eject },
};

int serve_cd_request(int sock, const struct request *r)
{
	for (size_t i = 0; i < sizeof CD_REQUESTS / sizeof *CD_REQUESTS; i++) {
		if (strcmp(r->word, CD_REQUESTS[i].word))
			continue;
		CD_REQUESTS[i].handle(sock, r);
		return 1;
	}
	return 0;
}
