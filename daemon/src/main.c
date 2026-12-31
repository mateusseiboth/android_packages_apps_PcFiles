/*
 * pc-sharesd: the root service behind the network shares of Files (PcFiles). It mounts a share at
 * /data/media/<user>/mnt/<name>, which apps see as <storage>/mnt/<name> (the user's own storage), and
 * unmounts it again. Files talks to it over a Unix socket with the line protocol in README.md.
 *
 *   pc-sharesd                              serve on init's socket (/dev/socket/pc_sharesd)
 *   pc-sharesd --socket PATH [--media DIR] [--smb DIR]
 *                                           serve on PATH; DIR replaces /data/media and /data/misc/pc_smb (host trials,
 *                                           no mounts, no file server)
 *
 * SMB (cifs) and NFS are mounted by the kernel. For the shares Files serves itself (SFTP, FTP, WebDAV) the
 * service opens /dev/fuse, mounts it and relays the kernel's requests and Files' replies between /dev/fuse and one end
 * of a SOCK_SEQPACKET socket pair, whose other end it hands to Files (one message per request or reply, as on
 * /dev/fuse). SELinux keeps platform apps away from /dev/fuse itself (platform_app_all.te neverallow).
 *
 * It is also the file server's side that needs root: the folders a user shares over SMB (SERVER_* requests), served by
 * the kernel's ksmbd through ksmbd-tools' ksmbd.mountd, which it configures, starts and stops.
 */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <ctype.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <poll.h>
#include <signal.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <sys/mount.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <unistd.h>

#define SOCKET_NAME "pc_sharesd"
#define ANDROID_SOCKET_ENV "ANDROID_SOCKET_" SOCKET_NAME
#define PACKAGES_LIST "/data/system/packages.list"
#define FILES_PACKAGE "org.lineageos.pcfiles"
#define AID_USER_OFFSET 100000u
#define AID_MEDIA_RW 1023u
#define MNT_DIR "mnt"
#define LINE_MAX_LEN 4096
#define ROOT_CAP 512
#define PATH_CAP 1024
#define FIELD_MAX 1024
#define MAX_FIELDS 24
#define MAX_NAME 100
#define SWEEP_MS 5000
#define MEDIA_CONTEXT "u:object_r:media_rw_data_file:s0"

struct field {
	char key[24];
	char value[FIELD_MAX];
};

struct request {
	char word[16];
	struct field fields[MAX_FIELDS];
	int count;
};

struct env {
	const char *media; /* /data/media */
	const char *smb; /* the file server's state: /data/misc/pc_smb */
	const char *run; /* ksmbd-tools' run folder (its lock), and the file server's owner: /mnt/pc_smb */
	unsigned peer_uid;
	int trust_self; /* host trials */
};

static int is_user_running(unsigned user);

/* ---- the line protocol ---------------------------------------------------------------- */

static int hex_value(char c)
{
	const char *p = c ? strchr("0123456789abcdef", tolower((unsigned char)c)) : NULL;
	return p ? (int)(p - "0123456789abcdef") : -1;
}

static int decode(const char *in, char *out, size_t cap)
{
	size_t n = 0;
	for (size_t i = 0; in[i]; i++, n++) {
		if (n + 1 >= cap)
			return -1;
		if (in[i] != '%') {
			out[n] = in[i];
			continue;
		}
		int hi = in[i + 1] ? hex_value(in[i + 1]) : -1;
		int lo = hi >= 0 && in[i + 2] ? hex_value(in[i + 2]) : -1;
		if (lo < 0)
			return -1;
		out[n] = (char)(hi << 4 | lo);
		i += 2;
	}
	out[n] = 0;
	return 0;
}

static int parse_request(char *line, struct request *r)
{
	memset(r, 0, sizeof *r);
	char *save = NULL;
	char *tok = strtok_r(line, " \r\n", &save);
	if (!tok || strlen(tok) >= sizeof r->word)
		return -1;
	strcpy(r->word, tok);
	while ((tok = strtok_r(NULL, " \r\n", &save))) {
		char *eq = strchr(tok, '=');
		if (!eq || eq == tok || (size_t)(eq - tok) >= sizeof r->fields[0].key || r->count == MAX_FIELDS)
			return -1;
		struct field *f = &r->fields[r->count++];
		memcpy(f->key, tok, (size_t)(eq - tok));
		if (decode(eq + 1, f->value, sizeof f->value))
			return -1;
	}
	return 0;
}

static const char *get(const struct request *r, const char *key)
{
	for (int i = 0; i < r->count; i++)
		if (!strcmp(r->fields[i].key, key))
			return r->fields[i].value;
	return "";
}

/* Percent-codes the bytes the line protocol keeps apart: anything outside [A-Za-z0-9._/:+-]. */
static void encode_value(const char *in, char *out, size_t cap)
{
	size_t n = 0;
	for (const unsigned char *p = (const unsigned char *)in; *p && n + 4 < cap; p++) {
		if (isalnum(*p) || strchr("._/:+-", *p))
			out[n++] = (char)*p;
		else
			n += (size_t)snprintf(out + n, cap - n, "%%%02X", *p);
	}
	out[n] = 0;
}

static void reply(int fd, const char *line)
{
	ssize_t ignored = send(fd, line, strlen(line), MSG_NOSIGNAL);
	(void)ignored;
}

static void reply_error(int fd, const char *code, int err)
{
	char line[128];
	snprintf(line, sizeof line, "ERR code=%s errno=%d\n", code, err);
	reply(fd, line);
}

/* ---- who may ask ---------------------------------------------------------------------- */

static unsigned find_files_app_id(void)
{
	FILE *f = fopen(PACKAGES_LIST, "r");
	char line[1024];
	unsigned app_id = 0;
	size_t n = strlen(FILES_PACKAGE);
	while (f && !app_id && fgets(line, sizeof line, f))
		if (!strncmp(line, FILES_PACKAGE, n) && line[n] == ' ')
			app_id = (unsigned)strtoul(line + n + 1, NULL, 10);
	if (f)
		fclose(f);
	return app_id;
}

/* Only Files of some user, and root (host trials: the daemon's own user). */
static int is_trusted(const struct env *env)
{
	if (env->peer_uid == 0 || (env->trust_self && env->peer_uid == getuid()))
		return 1;
	unsigned app_id = find_files_app_id();
	return app_id && env->peer_uid % AID_USER_OFFSET == app_id % AID_USER_OFFSET;
}

/* ---- names and paths ------------------------------------------------------------------ */

static int is_valid_name(const char *name)
{
	size_t n = strlen(name);
	if (!n || n > MAX_NAME || name[0] == '.')
		return 0;
	for (size_t i = 0; i < n; i++)
		if ((unsigned char)name[i] < ' ' || name[i] == '/' || name[i] == 0x7f)
			return 0;
	return 1;
}

static int has_forbidden(const char *s, int allow_comma)
{
	for (; *s; s++)
		if ((unsigned char)*s < ' ' || (!allow_comma && *s == ','))
			return 1;
	return 0;
}

static void build_root(const struct env *env, char *out, size_t cap)
{
	snprintf(out, cap, "%s/%u/" MNT_DIR, env->media, env->peer_uid / AID_USER_OFFSET);
}

static void build_path(const struct env *env, const char *name, char *out, size_t cap)
{
	char root[ROOT_CAP];
	build_root(env, root, sizeof root);
	snprintf(out, cap, "%s/%s", root, name);
}

static int make_dir(const char *path, mode_t mode)
{
	if (mkdir(path, mode) && errno != EEXIST)
		return -1;
	if (chown(path, AID_MEDIA_RW, AID_MEDIA_RW) && getuid() == 0)
		return -1;
	return chmod(path, mode & 07777);
}

/* <media>/<user>/mnt with a .nomedia file, so the media scanner never crawls a network share. The user's own
 * folder is vold's: it has to exist already (the user is unlocked). */
static int prepare_root(const struct env *env)
{
	char root[ROOT_CAP], marker[PATH_CAP];
	build_root(env, root, sizeof root);
	if (make_dir(root, 0770))
		return -1;
	snprintf(marker, sizeof marker, "%s/.nomedia", root);
	int fd = open(marker, O_WRONLY | O_CREAT | O_CLOEXEC, 0660);
	if (fd < 0)
		return 0;
	if (fchown(fd, AID_MEDIA_RW, AID_MEDIA_RW))
		errno = 0;
	close(fd);
	return 0;
}

/* ---- the kernel mounts ---------------------------------------------------------------- */

static const char *classify(int err)
{
	switch (err) {
	case ENODEV:
		return "unsupported";
	case EACCES:
	case EPERM:
	case EKEYREJECTED:
	case EKEYREVOKED:
	case EKEYEXPIRED:
		return "denied";
	case ENOENT:
	case ENOTDIR:
		return "not_found";
	case ETIMEDOUT:
	case EHOSTDOWN:
	case EHOSTUNREACH:
	case ENETUNREACH:
	case ECONNREFUSED:
	case ECONNRESET:
	case EAGAIN:
		return "unreachable";
	default:
		return "mount_failed";
	}
}

/* With the media label first, so the storage service reads the files; a policy that refuses it gets the mount without. */
static int mount_labeled(const char *source, const char *path, const char *fs, unsigned long flags, const char *data)
{
	char with_context[2048];
	snprintf(with_context, sizeof with_context, "%s,context=" MEDIA_CONTEXT, data);
	if (!mount(source, path, fs, flags, with_context))
		return 0;
	return mount(source, path, fs, flags, data);
}

static void append_password(char *out, size_t cap, const char *password)
{
	size_t n = strlen(out);
	for (; *password && n + 3 < cap; password++) {
		out[n++] = *password;
		if (*password == ',')
			out[n++] = ',';
	}
	out[n] = 0;
}

/* //host/share[/dir]: the share and what is below it, with backslashes as the kernel's unc= wants. */
static void build_unc(char *out, size_t cap, const char *host, const char *share)
{
	size_t n = (size_t)snprintf(out, cap, "\\\\%s\\", host);
	for (const char *p = share; *p && n + 1 < cap; p++)
		out[n++] = *p == '/' ? '\\' : *p;
	out[n] = 0;
}

static int mount_cifs(const struct request *r, const char *path, unsigned long flags)
{
	const char *host = get(r, "host"), *share = get(r, "share");
	char unc[512], source[512], data[1536];
	build_unc(unc, sizeof unc, host, share);
	snprintf(source, sizeof source, "//%s/%s", host, share);
	snprintf(data, sizeof data, "unc=%s,ip=%s,uid=%u,gid=%u,file_mode=0660,dir_mode=0770,noperm,iocharset=utf8,nobrl",
		 unc, host, AID_MEDIA_RW, AID_MEDIA_RW);
	if (*get(r, "port"))
		snprintf(data + strlen(data), sizeof data - strlen(data), ",port=%s", get(r, "port"));
	if (*get(r, "vers"))
		snprintf(data + strlen(data), sizeof data - strlen(data), ",vers=%s", get(r, "vers"));
	if (!strcmp(get(r, "guest"), "1")) {
		strncat(data, ",guest", sizeof data - strlen(data) - 1);
	} else {
		snprintf(data + strlen(data), sizeof data - strlen(data), ",username=%s", get(r, "user"));
		if (*get(r, "domain"))
			snprintf(data + strlen(data), sizeof data - strlen(data), ",domain=%s", get(r, "domain"));
		strncat(data, ",password=", sizeof data - strlen(data) - 1);
		append_password(data, sizeof data, get(r, "pass"));
	}
	int failed = mount_labeled(source, path, "cifs", flags, data);
	memset(data, 0, sizeof data);
	return failed ? errno : 0;
}

/* NFS 4.2 first, then 3: servers that are only v3 answer the second try. */
static int mount_nfs(const struct request *r, const char *path, unsigned long flags)
{
	static const char *const VERSIONS[] = { "4.2", "3" };
	const char *host = get(r, "host"), *share = get(r, "share");
	const char *asked = get(r, "vers");
	char source[512], data[512];
	int err = 0;
	snprintf(source, sizeof source, "%s:%s", host, share);
	for (size_t i = 0; i < sizeof VERSIONS / sizeof *VERSIONS; i++) {
		const char *vers = *asked ? asked : VERSIONS[i];
		int is_v3 = !strcmp(vers, "3");
		snprintf(data, sizeof data, "addr=%s,vers=%s,proto=tcp,soft,timeo=100,retrans=3,noacl%s", host, vers,
			 is_v3 ? ",nolock,mountaddr=" : "");
		if (is_v3)
			strncat(data, host, sizeof data - strlen(data) - 1);
		if (*get(r, "port"))
			snprintf(data + strlen(data), sizeof data - strlen(data), ",port=%s", get(r, "port"));
		if (!mount_labeled(source, path, "nfs", flags, data))
			return 0;
		err = errno;
		if (*asked || err != EINVAL)
			break;
	}
	return err;
}

static int mount_fuse(const struct request *r, const char *path, unsigned long flags, int *fd_out)
{
	char data[256], source[PATH_CAP];
	int fd = open("/dev/fuse", O_RDWR | O_CLOEXEC);
	if (fd < 0)
		return errno;
	snprintf(data, sizeof data, "fd=%d,rootmode=40000,user_id=%u,group_id=%u,allow_other,max_read=1048576", fd,
		 AID_MEDIA_RW, AID_MEDIA_RW);
	snprintf(source, sizeof source, "pcshare:%s", get(r, "name"));
	if (mount_labeled(source, path, "fuse", flags, data)) {
		int err = errno;
		close(fd);
		return err;
	}
	*fd_out = fd;
	return 0;
}

static int has_mount_fs(const char *proto)
{
	return !strcmp(proto, "cifs") || !strcmp(proto, "nfs") || !strcmp(proto, "fuse");
}

static int check_mount_request(const struct request *r)
{
	const char *proto = get(r, "proto");
	if (!has_mount_fs(proto) || !is_valid_name(get(r, "name")))
		return -1;
	if (!strcmp(proto, "fuse"))
		return 0;
	struct in_addr v4;
	struct in6_addr v6;
	const char *host = get(r, "host");
	if (!inet_pton(AF_INET, host, &v4) && !inet_pton(AF_INET6, host, &v6))
		return -1;
	if (!*get(r, "share") || has_forbidden(get(r, "share"), 0) || has_forbidden(get(r, "user"), 0) ||
	    has_forbidden(get(r, "domain"), 0) || has_forbidden(get(r, "vers"), 0) || has_forbidden(get(r, "port"), 0) ||
	    has_forbidden(get(r, "pass"), 1))
		return -1;
	return 0;
}

static void send_fuse_reply(int sock, const char *line, int fuse_fd)
{
	char control[CMSG_SPACE(sizeof(int))] = { 0 };
	struct iovec iov = { (void *)line, strlen(line) };
	struct msghdr mh = { .msg_iov = &iov, .msg_iovlen = 1, .msg_control = control, .msg_controllen = sizeof control };
	struct cmsghdr *c = CMSG_FIRSTHDR(&mh);
	c->cmsg_level = SOL_SOCKET;
	c->cmsg_type = SCM_RIGHTS;
	c->cmsg_len = CMSG_LEN(sizeof(int));
	memcpy(CMSG_DATA(c), &fuse_fd, sizeof(int));
	ssize_t ignored = sendmsg(sock, &mh, MSG_NOSIGNAL);
	(void)ignored;
}

/* The largest FUSE message either way: a READ reply of max_read (mount_fuse) or a WRITE request, plus headers. */
#define FUSE_RELAY_BYTES (1048576 + 65536)

/* Copies one message from one descriptor to the other: 1 while the relay goes on, 0 when it is over (unmounted, or
 * Files closed its end). A reply the kernel refuses (ENOENT for a request it already dropped, EINVAL) only fails that
 * reply, as when Files wrote /dev/fuse itself. */
static int relay_message(int from, int to, char *buf, int to_socket)
{
	ssize_t n = read(from, buf, FUSE_RELAY_BYTES);
	if (n < 0)
		return errno == EINTR || errno == EAGAIN;
	if (n == 0)
		return 0;
	ssize_t sent = to_socket ? send(to, buf, (size_t)n, MSG_NOSIGNAL) : write(to, buf, (size_t)n);
	if (sent >= 0)
		return 1;
	return to_socket ? errno == EINTR : errno != ENODEV;
}

/* The relay process of one FUSE mount, until it is unmounted (ENODEV) or Files' end closes. Closing /dev/fuse when
 * Files goes away aborts the connection, as Files closing it did. */
static void __attribute__((noreturn)) run_fuse_relay(int fuse_fd, int sock)
{
	for (int fd = 3; fd < 1024; fd++)
		if (fd != fuse_fd && fd != sock)
			close(fd);
	char *buf = malloc(FUSE_RELAY_BYTES);
	struct pollfd fds[2] = { { fuse_fd, POLLIN, 0 }, { sock, POLLIN, 0 } };
	while (buf) {
		if (poll(fds, 2, -1) < 0) {
			if (errno == EINTR)
				continue;
			break;
		}
		if ((fds[0].revents & (POLLERR | POLLHUP | POLLNVAL)) || (fds[1].revents & (POLLERR | POLLNVAL)))
			break;
		if ((fds[0].revents & POLLIN) && !relay_message(fuse_fd, sock, buf, 1))
			break;
		if ((fds[1].revents & (POLLIN | POLLHUP)) && !relay_message(sock, fuse_fd, buf, 0))
			break;
	}
	_exit(0);
}

/* Files' end of the relay for a FUSE mount, or -1 (then Files gets /dev/fuse itself, as before). Room for a whole
 * message in the socket buffers: SO_SNDBUFFORCE and SO_RCVBUFFORCE go past wmem_max with CAP_NET_ADMIN. */
static int start_fuse_relay(int client, int fuse_fd)
{
	int pair[2], size = 4 * FUSE_RELAY_BYTES;
	if (socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, pair))
		return -1;
	for (int i = 0; i < 2; i++) {
		if (setsockopt(pair[i], SOL_SOCKET, SO_SNDBUFFORCE, &size, sizeof size))
			setsockopt(pair[i], SOL_SOCKET, SO_SNDBUF, &size, sizeof size);
		if (setsockopt(pair[i], SOL_SOCKET, SO_RCVBUFFORCE, &size, sizeof size))
			setsockopt(pair[i], SOL_SOCKET, SO_RCVBUF, &size, sizeof size);
	}
	pid_t pid = fork();
	if (pid == 0) {
		close(client);
		close(pair[1]);
		run_fuse_relay(fuse_fd, pair[0]);
	}
	close(pair[0]);
	if (pid < 0) {
		close(pair[1]);
		return -1;
	}
	return pair[1];
}

static void do_mount(int sock, const struct env *env, const struct request *r)
{
	char path[PATH_CAP], line[PATH_CAP + 32];
	const char *proto = get(r, "proto");
	unsigned long flags = MS_NOSUID | MS_NODEV | MS_NOEXEC | MS_NOATIME | (!strcmp(get(r, "ro"), "1") ? MS_RDONLY : 0);
	int fuse_fd = -1;
	if (check_mount_request(r))
		return reply_error(sock, "bad_request", 0);
	if (prepare_root(env))
		return reply_error(sock, "mount_failed", errno);
	build_path(env, get(r, "name"), path, sizeof path);
	umount2(path, MNT_DETACH); /* a share of the same name that was left behind, even a dead FUSE one */
	rmdir(path);
	if (make_dir(path, 0770))
		return reply_error(sock, "mount_failed", errno);
	int err = !strcmp(proto, "cifs") ? mount_cifs(r, path, flags)
		  : !strcmp(proto, "nfs") ? mount_nfs(r, path, flags)
					  : mount_fuse(r, path, flags, &fuse_fd);
	if (err) {
		rmdir(path);
		return reply_error(sock, classify(err), err);
	}
	snprintf(line, sizeof line, "OK path=%s\n", path);
	int relay_fd = fuse_fd >= 0 ? start_fuse_relay(sock, fuse_fd) : -1;
	if (fuse_fd >= 0)
		send_fuse_reply(sock, line, relay_fd >= 0 ? relay_fd : fuse_fd);
	else
		reply(sock, line);
	if (relay_fd >= 0)
		close(relay_fd);
	if (fuse_fd >= 0)
		close(fuse_fd);
}

static void do_unmount(int sock, const struct env *env, const struct request *r)
{
	char path[PATH_CAP];
	if (!is_valid_name(get(r, "name")))
		return reply_error(sock, "bad_request", 0);
	build_path(env, get(r, "name"), path, sizeof path);
	if (umount2(path, !strcmp(get(r, "force"), "1") ? MNT_DETACH : 0) && errno != EINVAL && errno != ENOENT)
		return reply_error(sock, errno == EBUSY ? "busy" : "unmount_failed", errno);
	rmdir(path);
	reply(sock, "OK\n");
}

/* mountinfo writes space, tab, newline and backslash in a mount point as \ooo. */
static void unescape_mount_point(char *p)
{
	char *out = p;
	while (*p) {
		if (p[0] == '\\' && p[1] >= '0' && p[1] <= '3' && p[2] >= '0' && p[2] <= '7' && p[3] >= '0' && p[3] <= '7') {
			*out++ = (char)((p[1] - '0') * 64 + (p[2] - '0') * 8 + (p[3] - '0'));
			p += 4;
		} else {
			*out++ = *p++;
		}
	}
	*out = 0;
}

/* Every share mounted under this user's mnt folder, from this process' own mountinfo. */
static void do_list(int sock, const struct env *env)
{
	char root[ROOT_CAP], line[LINE_MAX_LEN * 2], text[LINE_MAX_LEN];
	FILE *f = fopen("/proc/self/mountinfo", "r");
	build_root(env, root, sizeof root);
	size_t root_len = strlen(root);
	while (f && fgets(text, sizeof text, f)) {
		char *p = text;
		for (int i = 0; i < 4 && p; i++) {
			p = strchr(p, ' ');
			p = p ? p + 1 : NULL;
		}
		char *end = p ? strchr(p, ' ') : NULL;
		char *fs = end ? strstr(end + 1, " - ") : NULL;
		if (!end || !fs)
			continue;
		*end = 0;
		unescape_mount_point(p);
		if (strncmp(p, root, root_len) || p[root_len] != '/')
			continue;
		char kind[24] = "";
		sscanf(fs + 3, "%23s", kind);
		char name[LINE_MAX_LEN];
		encode_value(p + root_len + 1, name, sizeof name);
		snprintf(line, sizeof line, "SHARE name=%s kind=%s\n", name, kind);
		reply(sock, line);
	}
	if (f)
		fclose(f);
	reply(sock, "OK\n");
}

/* ---- the file server: folders of the user shared over SMB --------------------------------- */

/*
 * The kernel's SMB3 server (ksmbd) serves the folders; ksmbd-tools' ksmbd.mountd hands it the configuration and
 * the logins. Both binaries are one, /vendor/bin/ksmbd.tools, which acts by the name it is started as (argv[0]).
 * This service keeps what each user shares in <smb>/users/<user>.exports and the share account's NT hash in
 * <smb>/users/<user>.account, writes ksmbd.conf and ksmbdpwd.db from them when the server starts, and starts and
 * stops ksmbd.mountd. Files decides when (sharing on, a trusted network); <run>/owner says whose folders run now.
 */

#define SMB_DIR "/data/misc/pc_smb"
#define SMB_RUN_DIR "/mnt/pc_smb" /* ksmbd-tools' rundir (BoardConfig.mk): tmpfs, so no lock outlives a restart */
#define KSMBD_TOOLS "/vendor/bin/ksmbd.tools"
#define KSMBD_CONTROL_CLASS "/sys/class/ksmbd-control"
#define MAX_EXPORTS 32
#define MAX_SHARE_NAME 63 /* bytes; ksmbd allows [1, 64) */
#define MAX_ACCOUNT 47 /* bytes; ksmbd allows [1, 48) */
#define MAX_PASSWORD 128 /* bytes of UTF-8; ksmbd allows [0, 129) */
#define MAX_HOST 15 /* a NetBIOS name */
#define MAX_IFACE 15 /* IFNAMSIZ - 1 */
#define MAX_IFACES 63 /* a list of them, comma separated */
#define CONF_CAP 32768
#define TOOL_WAIT_MS 15000

struct export {
	char name[MAX_SHARE_NAME + 1];
	char path[PATH_CAP]; /* relative to the user's storage; empty is all of it */
	int ro, guest;
};

struct owner {
	unsigned user;
	char host[MAX_HOST + 1];
	char iface[MAX_IFACES + 1];
};

static void build_smb_path(const struct env *env, const char *rest, char *out, size_t cap)
{
	snprintf(out, cap, "%s/%s", env->smb, rest);
}

static void build_user_file(const struct env *env, unsigned user, const char *suffix, char *out, size_t cap)
{
	snprintf(out, cap, "%s/users/%u.%s", env->smb, user, suffix);
}

static int prepare_server_dirs(const struct env *env)
{
	static const char *const SUBDIRS[] = { "", "/ksmbd", "/users" };
	char path[PATH_CAP];
	for (size_t i = 0; i < sizeof SUBDIRS / sizeof *SUBDIRS; i++) {
		snprintf(path, sizeof path, "%s%s", env->smb, SUBDIRS[i]);
		if (mkdir(path, 0700) && errno != EEXIST)
			return -1;
	}
	return mkdir(env->run, 0700) && errno != EEXIST ? -1 : 0;
}

/* The whole file in buf (NUL terminated); its length, or -1. */
static ssize_t read_file(const char *path, char *buf, size_t cap)
{
	int fd = open(path, O_RDONLY | O_CLOEXEC);
	size_t n = 0;
	if (fd < 0)
		return -1;
	for (;;) {
		ssize_t got = read(fd, buf + n, cap - 1 - n);
		if (got < 0 && errno == EINTR)
			continue;
		if (got <= 0)
			break;
		n += (size_t)got;
		if (n == cap - 1)
			break;
	}
	close(fd);
	buf[n] = 0;
	return (ssize_t)n;
}

/* Through a temporary file and rename, so a reader never sees half of it; only root reads it. */
static int write_file(const char *path, const char *text)
{
	char tmp[PATH_CAP + 8];
	size_t n = strlen(text), done = 0;
	snprintf(tmp, sizeof tmp, "%s.new", path);
	int fd = open(tmp, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
	if (fd < 0)
		return -1;
	while (done < n) {
		ssize_t put = write(fd, text + done, n - done);
		if (put < 0 && errno == EINTR)
			continue;
		if (put <= 0)
			break;
		done += (size_t)put;
	}
	int failed = done != n || fsync(fd);
	close(fd);
	if (failed || rename(tmp, path)) {
		unlink(tmp);
		return -1;
	}
	return 0;
}

/* Appends to a text being built; -1 once it no longer fits. */
static int append(char *out, size_t cap, size_t *n, const char *fmt, ...) __attribute__((format(printf, 4, 5)));

static int append(char *out, size_t cap, size_t *n, const char *fmt, ...)
{
	va_list args;
	if (*n >= cap)
		return -1;
	va_start(args, fmt);
	int put = vsnprintf(out + *n, cap - *n, fmt, args);
	va_end(args);
	if (put < 0 || (size_t)put >= cap - *n) {
		*n = cap;
		return -1;
	}
	*n += (size_t)put;
	return 0;
}

/* ---- names ---- */

/* A share's name: what clients type after \\server\. No character Windows refuses in one, nothing ksmbd.conf reads
 * as syntax ([ ] = ; #), and none of the names it keeps for itself. */
static int is_valid_share_name(const char *name)
{
	static const char *const RESERVED[] = { "global", "ipc$", "homes", "printers", "print$" };
	size_t n = strlen(name);
	if (!n || n > MAX_SHARE_NAME || name[0] == '.' || name[0] == ' ' || name[n - 1] == ' ')
		return 0;
	for (size_t i = 0; i < n; i++)
		if ((unsigned char)name[i] < ' ' || name[i] == 0x7f || strchr("\\/:*?\"<>|[]=;,+#%", name[i]))
			return 0;
	for (size_t i = 0; i < sizeof RESERVED / sizeof *RESERVED; i++)
		if (!strcasecmp(name, RESERVED[i]))
			return 0;
	return 1;
}

static int is_valid_account(const char *user)
{
	size_t n = strlen(user);
	if (!n || n > MAX_ACCOUNT || user[0] == '.' || user[0] == '-' || !strcmp(user, "nobody"))
		return 0;
	for (size_t i = 0; i < n; i++)
		if (!isalnum((unsigned char)user[i]) && !strchr("._-", user[i]))
			return 0;
	return 1;
}

/* The computer's name on the network: a NetBIOS name, letters, digits and hyphens. */
static int is_valid_host(const char *host)
{
	size_t n = strlen(host);
	if (!n || n > MAX_HOST || host[0] == '-')
		return 0;
	for (size_t i = 0; i < n; i++)
		if (!isalnum((unsigned char)host[i]) && host[i] != '-')
			return 0;
	return 1;
}

/* "eth0" or "eth0,wlan0": the interfaces of the private networks, each a valid interface name. */
static int is_valid_ifaces(const char *ifaces)
{
	size_t n = strlen(ifaces), len = 0;
	if (!n || n > MAX_IFACES || ifaces[0] == ',' || ifaces[n - 1] == ',')
		return 0;
	for (size_t i = 0; i < n; i++) {
		len = ifaces[i] == ',' ? 0 : len + 1;
		if (len > MAX_IFACE || (ifaces[i] == ',' && i > 0 && ifaces[i - 1] == ','))
			return 0;
		if (!isalnum((unsigned char)ifaces[i]) && !strchr("._-,", ifaces[i]))
			return 0;
	}
	return 1;
}

/* "Music" or "Documents/Work": no "." or ".." parts, no empty ones, nothing ksmbd.conf reads as a comment (; #). */
static int is_valid_relative_path(const char *path)
{
	size_t n = strlen(path);
	if (n >= PATH_CAP - ROOT_CAP || path[0] == '/' || (n && (path[n - 1] == '/' || path[n - 1] == ' ')))
		return 0;
	for (size_t i = 0; i < n; i++)
		if ((unsigned char)path[i] < ' ' || path[i] == 0x7f || path[i] == ';' || path[i] == '#')
			return 0;
	for (const char *part = path; *part;) {
		const char *end = strchr(part, '/');
		size_t len = end ? (size_t)(end - part) : strlen(part);
		if (!len || (len == 1 && part[0] == '.') || (len == 2 && part[0] == '.' && part[1] == '.'))
			return 0;
		part += len + (end ? 1 : 0);
	}
	return 1;
}

/* Android/data and Android/obb hold other apps' private files. */
static int is_private_app_dir(const char *tail)
{
	static const char *const PRIVATE[] = { "/Android/data", "/Android/obb" };
	for (size_t i = 0; i < sizeof PRIVATE / sizeof *PRIVATE; i++) {
		size_t n = strlen(PRIVATE[i]);
		if (!strncasecmp(tail, PRIVATE[i], n) && (!tail[n] || tail[n] == '/'))
			return 1;
	}
	return 0;
}

/* The folder on the lower file system (<media>/<user>/<path>), with every link resolved and still inside the
 * user's storage. The kernel serves it from there: ksmbd has no view of /storage. */
static int resolve_export_path(const struct env *env, unsigned user, const char *rel, char *out, size_t cap)
{
	char base[ROOT_CAP], joined[PATH_CAP], real_base[PATH_MAX], real[PATH_MAX];
	struct stat st;
	snprintf(base, sizeof base, "%s/%u", env->media, user);
	snprintf(joined, sizeof joined, "%s%s%s", base, *rel ? "/" : "", rel);
	if (!realpath(base, real_base) || !realpath(joined, real))
		return -1;
	size_t n = strlen(real_base);
	if (strncmp(real, real_base, n) || (real[n] && real[n] != '/') || is_private_app_dir(real + n))
		return -1;
	if (stat(real, &st) || !S_ISDIR(st.st_mode) || strchr(real, ';') || strchr(real, '#'))
		return -1;
	snprintf(out, cap, "%s", real);
	return 0;
}

/* ---- what a user shares ---- */

static int read_exports(const struct env *env, unsigned user, struct export *out, int max)
{
	static char text[MAX_EXPORTS * (PATH_CAP * 3 + 256)];
	static struct request r;
	char path[PATH_CAP];
	int count = 0;
	build_user_file(env, user, "exports", path, sizeof path);
	if (read_file(path, text, sizeof text) < 0)
		return 0;
	char *save = NULL;
	for (char *line = strtok_r(text, "\n", &save); line && count < max; line = strtok_r(NULL, "\n", &save)) {
		if (parse_request(line, &r) || strcmp(r.word, "EXPORT") || !is_valid_share_name(get(&r, "name")) ||
		    !is_valid_relative_path(get(&r, "path")))
			continue;
		struct export *e = &out[count++];
		snprintf(e->name, sizeof e->name, "%s", get(&r, "name"));
		snprintf(e->path, sizeof e->path, "%s", get(&r, "path"));
		e->ro = !strcmp(get(&r, "ro"), "1");
		e->guest = !strcmp(get(&r, "guest"), "1");
	}
	return count;
}

/* "EXPORT name=... path=... ro=... guest=..." with a newline: the file's lines and SERVER_STATUS' are the same. */
static void build_export_line(const struct export *e, char *out, size_t cap)
{
	char name[MAX_SHARE_NAME * 3 + 1], path[PATH_CAP * 3];
	encode_value(e->name, name, sizeof name);
	encode_value(e->path, path, sizeof path);
	snprintf(out, cap, "EXPORT name=%s path=%s ro=%d guest=%d\n", name, path, e->ro, e->guest);
}

static int write_exports(const struct env *env, unsigned user, const struct export *exports, int count)
{
	static char text[MAX_EXPORTS * (PATH_CAP * 3 + 256)];
	char path[PATH_CAP], line[PATH_CAP * 3 + 256];
	size_t n = 0;
	text[0] = 0;
	for (int i = 0; i < count; i++) {
		build_export_line(&exports[i], line, sizeof line);
		if (append(text, sizeof text, &n, "%s", line))
			return -1;
	}
	build_user_file(env, user, "exports", path, sizeof path);
	return write_file(path, text);
}

static int find_export(const struct export *exports, int count, const char *name)
{
	for (int i = 0; i < count; i++)
		if (!strcasecmp(exports[i].name, name))
			return i;
	return -1;
}

/* The share account's name, from "<user>:<hash>" in <user>.account; empty when there is none. */
static void read_account(const struct env *env, unsigned user, char *line, size_t cap, char *name, size_t name_cap)
{
	char path[PATH_CAP];
	build_user_file(env, user, "account", path, sizeof path);
	name[0] = 0;
	if (read_file(path, line, cap) <= 0) {
		line[0] = 0;
		return;
	}
	char *colon = strchr(line, ':');
	if (!colon || (size_t)(colon - line) >= name_cap) {
		line[0] = 0;
		return;
	}
	memcpy(name, line, (size_t)(colon - line));
	name[colon - line] = 0;
}

/* ---- the NT hash ksmbdpwd.db holds: MD4 of the password in UTF-16LE (RFC 1320, MS-NLMP) ---- */

static uint32_t rotl32(uint32_t v, int s)
{
	return v << s | v >> (32 - s);
}

static void md4_block(uint32_t h[4], const unsigned char *p)
{
	static const int ORDER[3][16] = {
		{ 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15 },
		{ 0, 4, 8, 12, 1, 5, 9, 13, 2, 6, 10, 14, 3, 7, 11, 15 },
		{ 0, 8, 4, 12, 2, 10, 6, 14, 1, 9, 5, 13, 3, 11, 7, 15 },
	};
	static const int SHIFTS[3][4] = { { 3, 7, 11, 19 }, { 3, 5, 9, 13 }, { 3, 9, 11, 15 } };
	static const uint32_t ADD[3] = { 0, 0x5A827999u, 0x6ED9EBA1u };
	uint32_t x[16], v[4] = { h[0], h[1], h[2], h[3] };
	for (int i = 0; i < 16; i++)
		x[i] = (uint32_t)p[4 * i] | (uint32_t)p[4 * i + 1] << 8 | (uint32_t)p[4 * i + 2] << 16 |
		       (uint32_t)p[4 * i + 3] << 24;
	for (int round = 0; round < 3; round++)
		for (int i = 0; i < 16; i++) {
			/* Steps go a, d, c, b: the one changed is v[t], the other three follow it in order. */
			int t = (4 - i % 4) % 4;
			uint32_t b = v[(t + 1) % 4], c = v[(t + 2) % 4], d = v[(t + 3) % 4];
			uint32_t f = round == 0 ? (b & c) | (~b & d) : round == 1 ? (b & c) | (b & d) | (c & d) : b ^ c ^ d;
			v[t] = rotl32(v[t] + f + x[ORDER[round][i]] + ADD[round], SHIFTS[round][i % 4]);
		}
	for (int i = 0; i < 4; i++)
		h[i] += v[i];
}

static void md4(const unsigned char *data, size_t len, unsigned char out[16])
{
	uint32_t h[4] = { 0x67452301u, 0xefcdab89u, 0x98badcfeu, 0x10325476u };
	unsigned char tail[128] = { 0 };
	size_t full = len - len % 64, rest = len % 64;
	uint64_t bits = (uint64_t)len * 8;
	for (size_t i = 0; i < full; i += 64)
		md4_block(h, data + i);
	memcpy(tail, data + full, rest);
	tail[rest] = 0x80;
	size_t tail_len = rest < 56 ? 64 : 128;
	for (int i = 0; i < 8; i++)
		tail[tail_len - 8 + i] = (unsigned char)(bits >> (8 * i));
	for (size_t i = 0; i < tail_len; i += 64)
		md4_block(h, tail + i);
	for (int i = 0; i < 16; i++)
		out[i] = (unsigned char)(h[i / 4] >> (8 * (i % 4)));
}

/* One UTF-8 character: its length and code point, or 0 for bytes that are not UTF-8. */
static int decode_utf8(const unsigned char *p, uint32_t *cp)
{
	static const uint32_t MIN[4] = { 0, 0x80, 0x800, 0x10000 };
	int len = p[0] < 0x80 ? 1 : (p[0] & 0xE0) == 0xC0 ? 2 : (p[0] & 0xF0) == 0xE0 ? 3 : (p[0] & 0xF8) == 0xF0 ? 4 : 0;
	if (!len)
		return 0;
	uint32_t value = len == 1 ? p[0] : (uint32_t)(p[0] & (0x7F >> len));
	for (int i = 1; i < len; i++) {
		if ((p[i] & 0xC0) != 0x80)
			return 0;
		value = value << 6 | (p[i] & 0x3F);
	}
	if (value < MIN[len - 1] || value > 0x10FFFF || (value >= 0xD800 && value <= 0xDFFF))
		return 0;
	*cp = value;
	return len;
}

static int build_nt_hash(const char *password, unsigned char hash[16])
{
	unsigned char utf16[MAX_PASSWORD * 4];
	size_t n = 0;
	if (strlen(password) > MAX_PASSWORD)
		return -1;
	for (const unsigned char *p = (const unsigned char *)password; *p;) {
		uint32_t cp = 0;
		int len = decode_utf8(p, &cp);
		if (!len || n + 4 > sizeof utf16)
			return -1;
		p += len;
		uint32_t units[2] = { cp, 0 };
		int count = 1;
		if (cp >= 0x10000) {
			units[0] = 0xD800 | ((cp - 0x10000) >> 10);
			units[1] = 0xDC00 | ((cp - 0x10000) & 0x3FF);
			count = 2;
		}
		for (int i = 0; i < count; i++) {
			utf16[n++] = (unsigned char)(units[i] & 0xFF);
			utf16[n++] = (unsigned char)(units[i] >> 8);
		}
	}
	md4(utf16, n, hash);
	memset(utf16, 0, sizeof utf16);
	return 0;
}

static void encode_base64(const unsigned char *in, size_t len, char *out)
{
	static const char ALPHABET[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
	size_t o = 0;
	for (size_t i = 0; i < len; i += 3) {
		uint32_t v = (uint32_t)in[i] << 16 | (i + 1 < len ? (uint32_t)in[i + 1] << 8 : 0) | (i + 2 < len ? (uint32_t)in[i + 2] : 0);
		out[o++] = ALPHABET[v >> 18 & 63];
		out[o++] = ALPHABET[v >> 12 & 63];
		out[o++] = i + 1 < len ? ALPHABET[v >> 6 & 63] : '=';
		out[o++] = i + 2 < len ? ALPHABET[v & 63] : '=';
	}
	out[o] = 0;
}

/* ---- ksmbd.conf ---- */

static int has_guest_export(const struct export *exports, int count)
{
	for (int i = 0; i < count; i++)
		if (exports[i].guest)
			return 1;
	return 0;
}

/* Without a guest share nobody gets in without the account: no guest mapping, no anonymous IPC$. */
static int build_conf_global(const struct owner *o, int has_guest, char *out, size_t cap, size_t *n)
{
	return append(out, cap, n,
		      "[global]\n"
		      "\tnetbios name = %s\n"
		      "\tserver string = %s\n"
		      "\tworkgroup = WORKGROUP\n"
		      "\tmap to guest = %s\n"
		      "\trestrict anonymous = %d\n"
		      "\tserver min protocol = SMB2_10\n"
		      "\tbind interfaces only = yes\n"
		      "\tinterfaces = %s\n"
		      "\tsmb2 leases = yes\n"
		      "\tdeadtime = 15\n",
		      o->host, o->host, has_guest ? "bad user" : "never", has_guest ? 0 : 2, o->iface);
}

/*
 * Everyone who connects reads and writes as media_rw, like the storage service: files get media_rw's group and
 * 0660 (0770 for folders), which MediaProvider's FUSE daemon (in the media_rw group) reads and writes. No DOS
 * attributes in xattrs, no crossing into other mounts (the shares Files mounts in ~/mnt), no symlinks followed.
 */
static int build_conf_share(const struct env *env, unsigned user, const struct export *e, const char *account,
			    char *out, size_t cap, size_t *n)
{
	char real[PATH_MAX];
	if (resolve_export_path(env, user, e->path, real, sizeof real))
		return 0; /* a folder that is gone is left out; the others still start */
	int failed = append(out, cap, n,
			    "\n[%s]\n"
			    "\tpath = %s\n"
			    "\tread only = %s\n"
			    "\tguest ok = %s\n"
			    "\tbrowseable = yes\n"
			    "\tforce user = media_rw\n"
			    "\tforce group = media_rw\n"
			    "\tcreate mask = 0660\n"
			    "\tdirectory mask = 0770\n"
			    "\tstore dos attributes = no\n"
			    "\tcrossmnt = no\n"
			    "\tfollow symlinks = no\n",
			    e->name, real, e->ro || e->guest ? "yes" : "no", e->guest ? "yes" : "no");
	if (!failed && !e->guest)
		failed = append(out, cap, n, "\tvalid users = %s\n", account);
	return failed;
}

static int build_conf(const struct env *env, const struct owner *o, const struct export *exports, int count,
		      const char *account, char *out, size_t cap)
{
	size_t n = 0;
	out[0] = 0;
	if (build_conf_global(o, has_guest_export(exports, count), out, cap, &n))
		return -1;
	for (int i = 0; i < count; i++) {
		if (!exports[i].guest && !*account)
			continue;
		if (build_conf_share(env, o->user, &exports[i], account, out, cap, &n))
			return -1;
	}
	return 0;
}

/* ---- ksmbd.mountd and ksmbd.control ---- */

/* ksmbd.tools started as argv0 (ksmbd.mountd detaches once its manager runs, so this returns then). */
static int run_tool(const char *argv0, const char *arg)
{
	char *argv[] = { (char *)argv0, (char *)arg, NULL };
	signal(SIGCHLD, SIG_DFL);
	pid_t pid = fork();
	if (pid < 0)
		return -1;
	if (pid == 0) {
		execv(KSMBD_TOOLS, argv);
		_exit(127);
	}
	int status = 0;
	for (int waited = 0; waited < TOOL_WAIT_MS; waited += 100) {
		pid_t done = waitpid(pid, &status, WNOHANG);
		if (done == pid)
			return WIFEXITED(status) && WEXITSTATUS(status) == 0 ? 0 : -1;
		if (done < 0 && errno != EINTR)
			return -1;
		usleep(100 * 1000);
	}
	kill(pid, SIGKILL);
	waitpid(pid, &status, 0);
	return -1;
}

/* The manager of ksmbd.mountd, from its lock: 0 when none runs. */
static pid_t find_mountd(const struct env *env)
{
	char path[PATH_CAP], text[32], cmdline[64];
	snprintf(path, sizeof path, "%s/ksmbd.lock", env->run);
	if (read_file(path, text, sizeof text) <= 0)
		return 0;
	pid_t pid = (pid_t)strtol(text, NULL, 10);
	if (pid <= 1 || kill(pid, 0))
		return 0;
	snprintf(path, sizeof path, "/proc/%d/cmdline", (int)pid);
	return read_file(path, cmdline, sizeof cmdline) > 0 && !strcmp(cmdline, "ksmbd.mountd") ? pid : 0;
}

static int is_server_supported(void)
{
	return !access(KSMBD_TOOLS, X_OK) && !access(KSMBD_CONTROL_CLASS, F_OK);
}

static void build_owner_path(const struct env *env, char *out, size_t cap)
{
	snprintf(out, cap, "%s/owner", env->run);
}

/* "<user> <host> <iface>": whose folders the running server shares, under which name, on which interface. */
static int read_owner(const struct env *env, struct owner *o)
{
	char path[PATH_CAP], text[160];
	build_owner_path(env, path, sizeof path);
	memset(o, 0, sizeof *o);
	if (read_file(path, text, sizeof text) <= 0)
		return -1;
	return sscanf(text, "%u %15s %63s", &o->user, o->host, o->iface) == 3 ? 0 : -1;
}

static int write_owner(const struct env *env, const struct owner *o)
{
	char path[PATH_CAP], text[160];
	build_owner_path(env, path, sizeof path);
	snprintf(text, sizeof text, "%u %s %s\n", o->user, o->host, o->iface);
	return write_file(path, text);
}

/*
 * Stops ksmbd.mountd and the kernel's server (ksmbd.control -s writes kill_server even when mountd is gone), and
 * waits until the old manager is gone: while it lives, its lock keeps a new ksmbd.mountd from starting.
 */
static void stop_server(const struct env *env)
{
	char path[PATH_CAP];
	run_tool("ksmbd.control", "-s");
	for (int waited = 0; waited < TOOL_WAIT_MS && find_mountd(env); waited += 100)
		usleep(100 * 1000);
	build_owner_path(env, path, sizeof path);
	unlink(path);
}

/*
 * Writes the configuration of o's folders and makes the server run it: started when it is not running, restarted
 * when anything changed (a share removed or made read only must stop working at once, and ksmbd reads its global
 * options only when it starts), left alone when nothing did.
 */
static const char *apply_server(const struct env *env, const struct owner *o)
{
	static struct export exports[MAX_EXPORTS];
	static char conf[CONF_CAP], old_conf[CONF_CAP];
	char account_line[256], account[MAX_ACCOUNT + 1], conf_path[PATH_CAP], pwddb_path[PATH_CAP], old_pwddb[256];
	struct owner running;
	if (!is_server_supported())
		return "unsupported";
	if (prepare_server_dirs(env))
		return "start_failed";
	int count = read_exports(env, o->user, exports, MAX_EXPORTS);
	read_account(env, o->user, account_line, sizeof account_line, account, sizeof account);
	if (!count)
		return "no_shares";
	if (!*account && count > 0 && !has_guest_export(exports, count))
		return "no_account";
	if (build_conf(env, o, exports, count, account, conf, sizeof conf))
		return "too_many";
	build_smb_path(env, "ksmbd/ksmbd.conf", conf_path, sizeof conf_path);
	build_smb_path(env, "ksmbd/ksmbdpwd.db", pwddb_path, sizeof pwddb_path);
	int had_conf = read_file(conf_path, old_conf, sizeof old_conf) >= 0;
	int had_pwddb = read_file(pwddb_path, old_pwddb, sizeof old_pwddb) >= 0;
	int is_running = find_mountd(env) != 0 && !read_owner(env, &running);
	int is_same = is_running && had_conf && had_pwddb && running.user == o->user && !strcmp(old_conf, conf) &&
		      !strcmp(old_pwddb, account_line);
	if (is_same)
		return NULL;
	if (write_file(conf_path, conf) || write_file(pwddb_path, account_line))
		return "start_failed";
	if (is_running || find_mountd(env))
		stop_server(env);
	if (run_tool("ksmbd.mountd", NULL) || write_owner(env, o)) {
		stop_server(env);
		return "start_failed";
	}
	return NULL;
}

/* After a user's folders or account changed: a running server of theirs picks it up. */
static const char *refresh_server(const struct env *env, unsigned user)
{
	struct owner o;
	if (read_owner(env, &o) || o.user != user || !find_mountd(env))
		return NULL;
	const char *err = apply_server(env, &o);
	/* No folder left: the server has nothing to share and stops. */
	if (err && !strcmp(err, "no_shares")) {
		stop_server(env);
		return NULL;
	}
	return err;
}

static unsigned peer_user(const struct env *env)
{
	return env->peer_uid / AID_USER_OFFSET;
}

static void reply_server_result(int sock, const char *err)
{
	if (err)
		return reply_error(sock, err, 0);
	reply(sock, "OK\n");
}

/* ---- the requests ---- */

static void do_server_status(int sock, const struct env *env, const struct request *r)
{
	(void)r;
	static struct export exports[MAX_EXPORTS];
	char line[PATH_CAP * 3 + 256], account_line[256], account[MAX_ACCOUNT + 1];
	struct owner o;
	unsigned user = peer_user(env);
	int count = read_exports(env, user, exports, MAX_EXPORTS);
	for (int i = 0; i < count; i++) {
		build_export_line(&exports[i], line, sizeof line);
		reply(sock, line);
	}
	read_account(env, user, account_line, sizeof account_line, account, sizeof account);
	memset(account_line, 0, sizeof account_line);
	if (*account) {
		snprintf(line, sizeof line, "ACCOUNT user=%s\n", account);
		reply(sock, line);
	}
	int is_running = find_mountd(env) != 0 && !read_owner(env, &o);
	snprintf(line, sizeof line, "OK running=%d mine=%d supported=%d\n", is_running, is_running && o.user == user,
		 is_server_supported());
	reply(sock, line);
}

/* SERVER_ACCOUNT user=<name> pass=<password>: the one account of the password shares. */
static void do_server_account(int sock, const struct env *env, const struct request *r)
{
	unsigned char hash[16];
	char b64[32], line[128], path[PATH_CAP];
	if (!is_valid_account(get(r, "user")) || !*get(r, "pass") || build_nt_hash(get(r, "pass"), hash))
		return reply_error(sock, "bad_request", 0);
	if (prepare_server_dirs(env))
		return reply_error(sock, "failed", errno);
	encode_base64(hash, sizeof hash, b64);
	memset(hash, 0, sizeof hash);
	snprintf(line, sizeof line, "%s:%s\n", get(r, "user"), b64);
	build_user_file(env, peer_user(env), "account", path, sizeof path);
	int failed = write_file(path, line);
	memset(line, 0, sizeof line);
	memset(b64, 0, sizeof b64);
	if (failed)
		return reply_error(sock, "failed", errno);
	reply_server_result(sock, refresh_server(env, peer_user(env)));
}

/* SERVER_EXPORT name= path= ro= guest= [old=]: adds a share, or replaces the one called old (or name). */
static void do_server_export(int sock, const struct env *env, const struct request *r)
{
	static struct export exports[MAX_EXPORTS];
	char real[PATH_MAX];
	unsigned user = peer_user(env);
	const char *name = get(r, "name"), *path = get(r, "path"), *old = *get(r, "old") ? get(r, "old") : name;
	if (!is_valid_share_name(name) || !is_valid_relative_path(path))
		return reply_error(sock, "bad_request", 0);
	if (resolve_export_path(env, user, path, real, sizeof real))
		return reply_error(sock, "bad_path", errno);
	if (prepare_server_dirs(env))
		return reply_error(sock, "failed", errno);
	int count = read_exports(env, user, exports, MAX_EXPORTS);
	int at = find_export(exports, count, old);
	int clash = find_export(exports, count, name);
	if (clash >= 0 && clash != at)
		return reply_error(sock, "name_taken", 0);
	if (at < 0 && count == MAX_EXPORTS)
		return reply_error(sock, "too_many", 0);
	struct export *e = &exports[at >= 0 ? at : count++];
	snprintf(e->name, sizeof e->name, "%s", name);
	snprintf(e->path, sizeof e->path, "%s", path);
	e->guest = !strcmp(get(r, "guest"), "1");
	e->ro = e->guest || !strcmp(get(r, "ro"), "1");
	if (write_exports(env, user, exports, count))
		return reply_error(sock, "failed", errno);
	reply_server_result(sock, refresh_server(env, user));
}

static void do_server_unexport(int sock, const struct env *env, const struct request *r)
{
	static struct export exports[MAX_EXPORTS];
	unsigned user = peer_user(env);
	int count = read_exports(env, user, exports, MAX_EXPORTS);
	int at = find_export(exports, count, get(r, "name"));
	if (at < 0)
		return reply(sock, "OK\n");
	memmove(&exports[at], &exports[at + 1], sizeof *exports * (size_t)(count - at - 1));
	if (write_exports(env, user, exports, count - 1))
		return reply_error(sock, "failed", errno);
	reply_server_result(sock, refresh_server(env, user));
}

/* SERVER_START host=<name> iface=<interfaces>: serve the caller's folders on those network interfaces only. */
static void do_server_start(int sock, const struct env *env, const struct request *r)
{
	struct owner o = { .user = peer_user(env) };
	if (!is_valid_host(get(r, "host")) || !is_valid_ifaces(get(r, "iface")))
		return reply_error(sock, "bad_request", 0);
	snprintf(o.host, sizeof o.host, "%s", get(r, "host"));
	snprintf(o.iface, sizeof o.iface, "%s", get(r, "iface"));
	for (char *p = o.host; *p; p++)
		*p = (char)toupper((unsigned char)*p);
	reply_server_result(sock, apply_server(env, &o));
}

/* SERVER_STOP: only the user whose folders run (or root) stops them. */
static void do_server_stop(int sock, const struct env *env, const struct request *r)
{
	(void)r;
	struct owner o;
	if (!read_owner(env, &o) && o.user != peer_user(env) && env->peer_uid != 0)
		return reply_error(sock, "denied", 0);
	stop_server(env);
	reply(sock, "OK\n");
}

/* A user that stopped (logged out) shares nothing: its storage is locked again. Runs in the main loop. */
static void sweep_server(const struct env *env)
{
	struct owner o;
	char path[PATH_CAP];
	if (read_owner(env, &o) || is_user_running(o.user))
		return;
	build_owner_path(env, path, sizeof path);
	unlink(path);
	/* SIGCHLD is ignored here: the child needs no wait. */
	if (fork() == 0) {
		char *argv[] = { "ksmbd.control", "-s", NULL };
		execv(KSMBD_TOOLS, argv);
		_exit(127);
	}
}

static const struct {
	const char *word;
	void (*handle)(int sock, const struct env *env, const struct request *r);
} SERVER_REQUESTS[] = {
	{ "SERVER_STATUS", do_server_status },
	{ "SERVER_ACCOUNT", do_server_account },
	{ "SERVER_EXPORT", do_server_export },
	{ "SERVER_UNEXPORT", do_server_unexport },
	{ "SERVER_START", do_server_start },
	{ "SERVER_STOP", do_server_stop },
};

/* 1 when the request was one of the file server's. */
static int serve_server_request(int sock, const struct env *env, const struct request *r)
{
	for (size_t i = 0; i < sizeof SERVER_REQUESTS / sizeof *SERVER_REQUESTS; i++) {
		if (strcmp(r->word, SERVER_REQUESTS[i].word))
			continue;
		SERVER_REQUESTS[i].handle(sock, env, r);
		return 1;
	}
	return 0;
}

static void serve_client(int sock, const struct env *env)
{
	char line[LINE_MAX_LEN];
	struct request r;
	ssize_t n = recv(sock, line, sizeof line - 1, 0);
	if (n <= 0)
		return;
	line[n] = 0;
	if (!is_trusted(env))
		return reply_error(sock, "denied", 0);
	if (parse_request(line, &r))
		return reply_error(sock, "bad_request", 0);
	if (!strcmp(r.word, "PING"))
		return reply(sock, "OK version=2\n");
	if (!strcmp(r.word, "MOUNT"))
		return do_mount(sock, env, &r);
	if (!strcmp(r.word, "UNMOUNT"))
		return do_unmount(sock, env, &r);
	if (!strcmp(r.word, "LIST"))
		return do_list(sock, env);
	if (serve_server_request(sock, env, &r))
		return;
	reply_error(sock, "bad_request", 0);
	memset(line, 0, sizeof line);
	memset(&r, 0, sizeof r);
}

/* ---- a user that stopped keeps no shares ---------------------------------------------- */

/* The mount point field of a mountinfo line, unescaped in place; NULL for a line without one. */
static char *cut_mount_point(char *text)
{
	char *p = text;
	for (int i = 0; i < 4 && p; i++) {
		p = strchr(p, ' ');
		p = p ? p + 1 : NULL;
	}
	char *end = p ? strchr(p, ' ') : NULL;
	if (!end)
		return NULL;
	*end = 0;
	unescape_mount_point(p);
	return p;
}

/* vold mounts a user's emulated storage (/mnt/user/<user>/emulated) when the user starts and unmounts it when the
 * user stops. sys.user.<id>.ce_available cannot tell: the system sets it for user 0 only, so with HSUM (user 10)
 * every share was unmounted again a moment after it was mounted (#388). */
static int is_user_running(unsigned user)
{
#ifdef __ANDROID__
	char wanted[64], text[LINE_MAX_LEN];
	int found = 0;
	snprintf(wanted, sizeof wanted, "/mnt/user/%u/emulated", user);
	FILE *f = fopen("/proc/self/mountinfo", "r");
	while (f && !found && fgets(text, sizeof text, f)) {
		const char *mount_point = cut_mount_point(text);
		found = mount_point && !strcmp(mount_point, wanted);
	}
	if (f)
		fclose(f);
	return found;
#else
	(void)user;
	return 1;
#endif
}

/* "<media>/<user>/mnt/<name>" in a mountinfo mount point field: the user, or -1. */
static long read_share_user(const char *media, const char *mount_point)
{
	size_t n = strlen(media);
	unsigned user;
	int used = 0;
	if (strncmp(mount_point, media, n) || mount_point[n] != '/')
		return -1;
	if (sscanf(mount_point + n + 1, "%u/" MNT_DIR "/%n", &user, &used) < 1 || !used)
		return -1;
	return (long)user;
}

static void sweep_stopped_users(const struct env *env)
{
	char text[LINE_MAX_LEN];
	FILE *f = fopen("/proc/self/mountinfo", "r");
	while (f && fgets(text, sizeof text, f)) {
		char *p = cut_mount_point(text);
		long user = p ? read_share_user(env->media, p) : -1;
		if (user < 0 || is_user_running((unsigned)user))
			continue;
		if (!umount2(p, MNT_DETACH))
			rmdir(p);
	}
	if (f)
		fclose(f);
}

/* ---- the socket ----------------------------------------------------------------------- */

static int listen_on(const char *path)
{
	const char *inherited = getenv(ANDROID_SOCKET_ENV);
	/* init only binds a service's socket; without listen() select() kept reporting it ready, accept() failed and
	 * the loop spun a CPU core with nothing to do. */
	if (inherited && !path)
		return listen(atoi(inherited), 8) ? -1 : atoi(inherited);
	struct sockaddr_un addr = { .sun_family = AF_UNIX };
	int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
	if (fd < 0 || !path || strlen(path) >= sizeof addr.sun_path)
		return -1;
	strcpy(addr.sun_path, path);
	unlink(path);
	if (bind(fd, (struct sockaddr *)&addr, sizeof addr) || listen(fd, 8))
		return -1;
	return fd;
}

static int wait_client(int server)
{
	fd_set set;
	struct timeval tv = { SWEEP_MS / 1000, 0 };
	FD_ZERO(&set);
	FD_SET(server, &set);
	int ready = select(server + 1, &set, NULL, NULL, &tv);
	int client = ready > 0 ? accept4(server, NULL, NULL, SOCK_CLOEXEC) : -1;
	/* A socket that keeps failing waits instead of spinning. */
	if (ready < 0 || (ready > 0 && client < 0 && errno != EINTR && errno != EAGAIN))
		sleep(1);
	return client;
}

int main(int argc, char **argv)
{
	struct env env = { .media = "/data/media", .smb = SMB_DIR, .run = SMB_RUN_DIR };
	char host_run[PATH_CAP];
	const char *socket_path = NULL;
	for (int i = 1; i < argc; i++) {
		if (!strcmp(argv[i], "--socket") && i + 1 < argc)
			socket_path = argv[++i];
		else if (!strcmp(argv[i], "--media") && i + 1 < argc)
			env.media = argv[++i];
		else if (!strcmp(argv[i], "--trust-self"))
			env.trust_self = 1;
		else if (!strcmp(argv[i], "--smb") && i + 1 < argc) {
			env.smb = argv[++i];
			snprintf(host_run, sizeof host_run, "%s/run", env.smb);
			env.run = host_run;
		}
	}
	signal(SIGCHLD, SIG_IGN);
	int server = listen_on(socket_path);
	if (server < 0) {
		perror("pc-sharesd: socket");
		return 1;
	}
	for (;;) {
		int client = wait_client(server);
		sweep_stopped_users(&env);
		sweep_server(&env);
		if (client < 0)
			continue;
		struct ucred cred;
		socklen_t len = sizeof cred;
		if (getsockopt(client, SOL_SOCKET, SO_PEERCRED, &cred, &len)) {
			close(client);
			continue;
		}
		pid_t pid = fork();
		if (pid == 0) {
			struct env mine = env;
			mine.peer_uid = cred.uid;
			close(server);
			serve_client(client, &mine);
			_exit(0);
		}
		close(client);
	}
}
