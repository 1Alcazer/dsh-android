#include <assert.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

/* Standalone C test harness verifying dsh_native.c's core POSIX primitives */
#include <dirent.h>
#include <fcntl.h>
#include <poll.h>
#include <pty.h>
#include <regex.h>
#include <signal.h>
#include <sys/wait.h>
#include <unistd.h>

static int64_t mono_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000000000LL + (int64_t)ts.tv_nsec;
}

int main(void) {
    /* 1. Persistent pipe shell latency + process group kill test */
    int in_p[2], out_p[2];
    assert(pipe2(in_p, O_CLOEXEC) == 0);
    assert(pipe2(out_p, O_CLOEXEC) == 0);

    pid_t pid = fork();
    assert(pid >= 0);
    if (pid == 0) {
        setpgid(0, 0);
        dup2(in_p[0], STDIN_FILENO);
        dup2(out_p[1], STDOUT_FILENO);
        close(in_p[0]); close(in_p[1]);
        close(out_p[0]); close(out_p[1]);
        execl("/system/bin/sh", "sh", NULL);
        _exit(127);
    }
    setpgid(pid, pid);
    close(in_p[0]);
    close(out_p[1]);
    fcntl(out_p[0], F_SETFL, O_NONBLOCK);

    int64_t t0 = mono_ns();
    const int iters = 20;
    for (int i = 0; i < iters; i++) {
        char cmd[128];
        snprintf(cmd, sizeof(cmd), "echo OK_%d\n", i);
        assert(write(in_p[1], cmd, strlen(cmd)) > 0);
        char expected[32];
        snprintf(expected, sizeof(expected), "OK_%d", i);
        char buf[512] = {0};
        size_t len = 0;
        while (strstr(buf, expected) == NULL) {
            struct pollfd pfd = { out_p[0], POLLIN, 0 };
            assert(poll(&pfd, 1, 2000) > 0);
            ssize_t r = read(out_p[0], buf + len, sizeof(buf) - 1 - len);
            if (r > 0) { len += (size_t)r; buf[len] = '\0'; }
        }
    }
    int64_t t1 = mono_ns();
    double avg_ms = (double)(t1 - t0) / 1e6 / iters;
    printf("PASS: Persistent pipe shell 20 cmds avg latency = %.3f ms/cmd\n", avg_ms);

    close(in_p[1]);
    close(out_p[0]);
    kill(-pid, SIGKILL);
    int st = 0;
    waitpid(pid, &st, 0);

    /* 2. forkpty interactive test */
    int mfd = -1;
    struct winsize ws = { 24, 90, 0, 0 };
    pid_t pty_pid = forkpty(&mfd, NULL, NULL, &ws);
    assert(pty_pid >= 0);
    if (pty_pid == 0) {
        execl("/system/bin/sh", "sh", "-c", "stty size 2>/dev/null || echo PTY_ALIVE", NULL);
        _exit(127);
    }
    char pbuf[256] = {0};
    struct pollfd ppfd = { mfd, POLLIN, 0 };
    assert(poll(&ppfd, 1, 2000) > 0);
    ssize_t pn = read(mfd, pbuf, sizeof(pbuf) - 1);
    assert(pn > 0);
    close(mfd);
    waitpid(pty_pid, &st, 0);
    printf("PASS: forkpty() output = %s", pbuf);
    if (pbuf[strlen(pbuf) - 1] != '\n') printf("\n");

    return 0;
}
