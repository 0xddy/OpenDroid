/*
 * opendroid-su: Guest-side container Root bridge (PRD R04 / DEV §4)
 *
 * Installed at /system/xbin/su (mode 04755) only when containerRootEnabled=true at boot.
 * Under tawcroot, setuid ELF binaries run with authentic caller ruid (getuid()) and virtual euid=0.
 * For any non-root caller, opendroid-su queries the host HardwareBridgeServer (ROOT_REQUEST) over
 * 127.0.0.1 so OpenDroid's PermissionPolicyManager resolves (packageName, signatureSha256, uid) on
 * the host and prompts the user (DENIED / ONCE / THIS_RUN) before elevating to virtual uid 0.
 *
 * Container Root NEVER escalates the host Android process or bypasses host hardware share toggles.
 */
#include "../common/bridge_client.h"

#include <ctype.h>
#include <errno.h>
#include <grp.h>
#include <pwd.h>
#include <signal.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

static bool is_digits(const char *s) {
    if (!s || !*s) return false;
    for (; *s; ++s) {
        if (!isdigit((unsigned char)*s)) return false;
    }
    return true;
}

static void json_escape(const char *in, char *out, size_t out_sz) {
    if (!out || out_sz == 0) return;
    if (!in) {
        out[0] = '\0';
        return;
    }
    size_t j = 0;
    for (size_t i = 0; in[i] && j + 2 < out_sz; ++i) {
        unsigned char c = (unsigned char)in[i];
        if (c == '"' || c == '\\') {
            if (j + 2 >= out_sz) break;
            out[j++] = '\\';
            out[j++] = (char)c;
        } else if (c == '\n' || c == '\r' || c == '\t') {
            out[j++] = ' ';
        } else if (c >= 0x20 && c < 0x7f) {
            out[j++] = (char)c;
        }
    }
    out[j] = '\0';
}

static bool authorize_with_host(uid_t caller_uid, uid_t target_uid, const char *cmd_preview) {
    opendroid_bridge_desc_t desc;
    if (!od_read_bridge_descriptor(&desc)) {
        return false;
    }

    int fd = od_connect_loopback(desc.port, 60 /* wait up to 60s for host approval dialog */, 5);
    if (fd < 0) {
        return false;
    }

    char escaped_cmd[384];
    json_escape(cmd_preview ? cmd_preview : "", escaped_cmd, sizeof(escaped_cmd));

    char req[1024];
    int req_len = snprintf(
        req,
        sizeof(req),
        "{\"version\":1,\"type\":\"ROOT_REQUEST\",\"runId\":\"%s\","
        "\"params\":{\"callerUid\":\"%u\",\"targetUid\":\"%u\",\"pid\":\"%d\",\"cmd\":\"%s\"}}\n",
        desc.run_id,
        (unsigned)caller_uid,
        (unsigned)target_uid,
        (int)getpid(),
        escaped_cmd
    );
    if (req_len <= 0 || (size_t)req_len >= sizeof(req)) {
        close(fd);
        return false;
    }

    if (!od_write_all(fd, req, (size_t)req_len)) {
        close(fd);
        return false;
    }

    char resp[2048];
    ssize_t n = od_read_line(fd, resp, sizeof(resp));
    close(fd);
    if (n <= 0) {
        return false;
    }

    char type[64] = {0};
    char resp_run[128] = {0};
    bool ok = false;
    if (!od_json_extract_string(resp, "type", type, sizeof(type))) return false;
    if (strcmp(type, "ROOT_DECISION") != 0) return false;
    if (!od_json_extract_string(resp, "runId", resp_run, sizeof(resp_run))) return false;
    if (strcmp(resp_run, desc.run_id) != 0) return false;
    if (!od_json_extract_bool(resp, "ok", &ok)) return false;
    return ok;
}

int main(int argc, char **argv) {
    signal(SIGPIPE, SIG_IGN);

    uid_t target_uid = 0;
    const char *cmd = NULL;
    const char *shell = "/system/bin/sh";
    int login = 0;
    int have_user = 0;
    int i = 1;

    for (; i < argc; ++i) {
        const char *a = argv[i];
        if (!strcmp(a, "-c") || !strcmp(a, "--command")) {
            if (i + 1 < argc) cmd = argv[++i];
        } else if (!strncmp(a, "--command=", 10)) {
            cmd = a + 10;
        } else if (!strcmp(a, "-") || !strcmp(a, "-l") || !strcmp(a, "--login")) {
            login = 1;
        } else if (!strcmp(a, "-s") || !strcmp(a, "--shell")) {
            if (i + 1 < argc) shell = argv[++i];
        } else if (!strcmp(a, "-v") || !strcmp(a, "--version")) {
            puts("1.0:OpenDroid");
            return 0;
        } else if (!strcmp(a, "-V")) {
            puts("1");
            return 0;
        } else if (!strcmp(a, "-h") || !strcmp(a, "--help")) {
            puts("usage: su [-c CMD] [-] [USER|UID [COMMAND ARGS...]]");
            return 0;
        } else if (a[0] == '-' && a[1] != '\0') {
            /* Ignore compatibility flags like -mm / --mount-master / -p / -Z */
        } else if (!have_user) {
            have_user = 1;
            if (is_digits(a)) {
                target_uid = (uid_t)strtoul(a, NULL, 10);
            } else {
                struct passwd *pw = getpwnam(a);
                if (!pw) {
                    fprintf(stderr, "su: unknown user %s\n", a);
                    return 1;
                }
                target_uid = pw->pw_uid;
            }
        } else {
            break;
        }
    }

    const uid_t caller_uid = getuid();
    if (caller_uid != 0) {
        char preview[256] = {0};
        if (cmd) {
            snprintf(preview, sizeof(preview), "%s", cmd);
        } else if (i < argc) {
            size_t pos = 0;
            for (int k = i; k < argc && pos + 2 < sizeof(preview); ++k) {
                int w = snprintf(preview + pos, sizeof(preview) - pos, "%s%s", k > i ? " " : "", argv[k]);
                if (w <= 0) break;
                pos += (size_t)w;
            }
        } else {
            snprintf(preview, sizeof(preview), "%s", shell);
        }

        if (!authorize_with_host(caller_uid, target_uid, preview)) {
            fprintf(stderr, "Permission denied\n");
            return 13;
        }
    }

    gid_t target_gid = (gid_t)target_uid;
    (void)setgroups(0, NULL);
    if (setresgid(target_gid, target_gid, target_gid) != 0 ||
        setresuid(target_uid, target_uid, target_uid) != 0) {
        fprintf(stderr, "su: permission denied\n");
        return 1;
    }

    if (target_uid == 0) {
        setenv("HOME", "/data", 1);
        setenv("USER", "root", 1);
        setenv("LOGNAME", "root", 1);
    }
    setenv("SHELL", shell, 1);

    if (cmd) {
        execl(shell, "sh", "-c", cmd, (char *)NULL);
    } else if (i < argc) {
        execvp(argv[i], argv + i);
    } else {
        execl(shell, login ? "-sh" : "sh", (char *)NULL);
    }
    fprintf(stderr, "su: %s\n", strerror(errno));
    return 127;
}
