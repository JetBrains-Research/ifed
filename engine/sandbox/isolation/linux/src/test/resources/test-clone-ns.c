/*
 * test-clone-ns: Attempts to create a user namespace via clone(2) with
 * CLONE_NEWUSER.  If the seccomp filter is working correctly, this should
 * fail with EPERM.  Used by LinuxProcessIsolationTest to verify that
 * namespace escape via clone is blocked.
 *
 * Compile: cc -O2 -o test-clone-ns test-clone-ns.c
 */
#define _GNU_SOURCE
#include <errno.h>
#include <sched.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/wait.h>
#include <unistd.h>

static int child_fn(void *arg) {
    _exit(0);
}

int main(void) {
    /* Attempt to clone with CLONE_NEWUSER — should be blocked by seccomp */
    char stack[65536];
    pid_t pid = clone(child_fn, stack + sizeof(stack), CLONE_NEWUSER | SIGCHLD, NULL);
    if (pid == -1) {
        if (errno == EPERM || errno == ENOSYS) {
            printf("NAMESPACE_BLOCKED\n");
        } else {
            printf("UNEXPECTED_ERROR: %s\n", strerror(errno));
        }
        return 0;
    }
    waitpid(pid, NULL, 0);
    printf("NAMESPACE_ESCAPE\n");
    return 1;
}
