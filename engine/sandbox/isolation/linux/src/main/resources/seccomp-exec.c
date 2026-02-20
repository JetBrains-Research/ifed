/*
 * seccomp-exec: Installs a BPF seccomp filter that blocks link creation
 * syscalls (symlink, symlinkat, link, linkat — returning EPERM),
 * then execs argv[1] with remaining arguments.
 *
 * Compile: cc -O2 -o seccomp-exec seccomp-exec.c
 */
#include <errno.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <sys/prctl.h>
#include <sys/syscall.h>

#if defined(__x86_64__)
  #define ARCH_NR AUDIT_ARCH_X86_64
#elif defined(__aarch64__)
  #define ARCH_NR AUDIT_ARCH_AARCH64
#else
  #error "Unsupported architecture"
#endif

/* Fallback for older kernel headers (pre-4.14) */
#ifndef SECCOMP_RET_KILL_PROCESS
  #define SECCOMP_RET_KILL_PROCESS 0x80000000U
#endif

#define DENY_ERRNO (SECCOMP_RET_ERRNO | (EPERM & SECCOMP_RET_DATA))

int main(int argc, char **argv) {
    if (argc < 2) {
        fprintf(stderr, "usage: seccomp-exec program [args...]\n");
        return 1;
    }

    struct sock_filter filter[] = {
        /* [0] Load architecture */
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS,
                 offsetof(struct seccomp_data, arch)),
        /* [1] Verify architecture */
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, ARCH_NR, 1, 0),
        /* [2] Wrong arch: kill */
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_KILL_PROCESS),

        /* [3] Load syscall number */
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS,
                 offsetof(struct seccomp_data, nr)),

#ifdef __NR_symlink
        /* [4] Check symlink */
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_symlink, 0, 1),
        /* [5] Block symlink */
        BPF_STMT(BPF_RET | BPF_K, DENY_ERRNO),
#endif

        /* Check symlinkat */
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_symlinkat, 0, 1),
        /* Block symlinkat */
        BPF_STMT(BPF_RET | BPF_K, DENY_ERRNO),

#ifdef __NR_link
        /* Check link */
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_link, 0, 1),
        /* Block link */
        BPF_STMT(BPF_RET | BPF_K, DENY_ERRNO),
#endif

        /* Check linkat */
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_linkat, 0, 1),
        /* Block linkat */
        BPF_STMT(BPF_RET | BPF_K, DENY_ERRNO),

        /* Default: allow */
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
    };

    struct sock_fprog prog = {
        .len = (unsigned short)(sizeof(filter) / sizeof(filter[0])),
        .filter = filter,
    };

    if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) != 0) {
        perror("prctl(PR_SET_NO_NEW_PRIVS)");
        return 1;
    }

    if (prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &prog) != 0) {
        perror("prctl(PR_SET_SECCOMP)");
        return 1;
    }

    execvp(argv[1], &argv[1]);
    perror("execvp");
    return 1;
}
