/*
 * seccomp-exec: Drops all Linux capabilities, installs a default-deny
 * seccomp BPF filter (only OpenJDK 17/21 syscalls permitted), then execs
 * argv[1] with remaining arguments.  Unknown syscalls return EPERM.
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
#include <linux/capability.h>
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

#define DENY_ERRNO  (SECCOMP_RET_ERRNO | (EPERM  & SECCOMP_RET_DATA))
#define DENY_ENOSYS (SECCOMP_RET_ERRNO | (ENOSYS & SECCOMP_RET_DATA))

/*
 * ALLOW_SYSCALL(nr): if syscall == nr, return ALLOW; else fall through.
 * Each entry is 2 BPF instructions.  Conditional inclusion via #ifdef
 * keeps the filter correct on aarch64 where legacy syscalls don't exist.
 */
#define ALLOW_SYSCALL(nr) \
    BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, nr, 0, 1), \
    BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW)

/*
 * Mask of all clone namespace flags.  If any of these are set in clone's
 * first argument, the call is denied — preventing namespace creation
 * via clone(2).  (unshare(2) and setns(2) are separately blocked by
 * the default-deny policy.)
 *
 *   CLONE_NEWTIME    0x00000080
 *   CLONE_NEWNS      0x00020000
 *   CLONE_NEWCGROUP  0x02000000
 *   CLONE_NEWUTS     0x04000000
 *   CLONE_NEWIPC     0x08000000
 *   CLONE_NEWUSER    0x10000000
 *   CLONE_NEWPID     0x20000000
 *   CLONE_NEWNET     0x40000000
 */
#define CLONE_NS_FLAGS_MASK 0x7E020080U

/*
 * ALLOW_CLONE_NO_NS: allow clone(2) for normal thread creation but deny
 * if any namespace flag is set.  After the check the BPF accumulator is
 * restored to the syscall number so subsequent ALLOW_SYSCALL entries work.
 * Total: 7 BPF instructions.
 */
#define ALLOW_CLONE_NO_NS                                                   \
    BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_clone, 0, 5),                \
    BPF_STMT(BPF_LD  | BPF_W   | BPF_ABS,                                  \
             offsetof(struct seccomp_data, args[0])),                       \
    BPF_STMT(BPF_ALU | BPF_AND | BPF_K, CLONE_NS_FLAGS_MASK),              \
    BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, 0, 1, 0),                         \
    BPF_STMT(BPF_RET | BPF_K, DENY_ERRNO),                                 \
    BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),                          \
    BPF_STMT(BPF_LD  | BPF_W   | BPF_ABS,                                  \
             offsetof(struct seccomp_data, nr))

/*
 * DENY_CLONE3_ENOSYS: return ENOSYS for clone3 so that glibc falls back
 * to clone(2) where we can inspect the flags argument.  (clone3 passes
 * flags inside a struct pointed to by arg0, which BPF cannot dereference.)
 */
#define DENY_CLONE3_ENOSYS                                                  \
    BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_clone3, 0, 1),               \
    BPF_STMT(BPF_RET | BPF_K, DENY_ENOSYS)

/*
 * Read the highest capability number from the kernel.
 * Falls back to 40 (covers all caps up to Linux 6.x).
 */
static int get_last_cap(void) {
    int last_cap = 40;
    FILE *f = fopen("/proc/sys/kernel/cap_last_cap", "r");
    if (f) {
        if (fscanf(f, "%d", &last_cap) != 1)
            last_cap = 40;
        fclose(f);
    }
    return last_cap;
}

/*
 * Drop all Linux capabilities:
 *  1. Clear ambient capabilities
 *  2. Drop every capability from the bounding set
 *  3. Zero effective/permitted/inheritable sets via capset()
 */
static int drop_all_caps(void) {
    int last_cap = get_last_cap();

    /* Clear ambient capabilities (ignore EINVAL on older kernels) */
    prctl(PR_CAP_AMBIENT, PR_CAP_AMBIENT_CLEAR_ALL, 0, 0, 0);

    /* Drop each capability from the bounding set */
    for (int cap = 0; cap <= last_cap; cap++) {
        if (prctl(PR_CAPBSET_DROP, cap, 0, 0, 0) != 0 && errno != EINVAL) {
            fprintf(stderr, "prctl(PR_CAPBSET_DROP, %d): %s\n", cap, strerror(errno));
            return -1;
        }
    }

    /* Zero effective/permitted/inheritable sets */
    struct __user_cap_header_struct hdr = {
        .version = _LINUX_CAPABILITY_VERSION_3,
        .pid = 0,
    };
    struct __user_cap_data_struct data[2] = {{0}, {0}};

    if (syscall(SYS_capset, &hdr, data) != 0) {
        perror("capset");
        return -1;
    }

    return 0;
}

int main(int argc, char **argv) {
    if (argc < 2) {
        fprintf(stderr, "usage: seccomp-exec program [args...]\n");
        return 1;
    }

    /* Step 1: Drop all capabilities */
    if (drop_all_caps() != 0) {
        fprintf(stderr, "Failed to drop capabilities\n");
        return 1;
    }

    /* Step 2: Install seccomp filter */
    struct sock_filter filter[] = {
        /* --- Architecture check --- */
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS,
                 offsetof(struct seccomp_data, arch)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, ARCH_NR, 1, 0),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_KILL_PROCESS),

        /* --- Load syscall number --- */
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS,
                 offsetof(struct seccomp_data, nr)),

        /* --- Memory management --- */
        ALLOW_SYSCALL(__NR_brk),
        ALLOW_SYSCALL(__NR_mmap),
        ALLOW_SYSCALL(__NR_mprotect),
        ALLOW_SYSCALL(__NR_munmap),
        ALLOW_SYSCALL(__NR_mremap),
        ALLOW_SYSCALL(__NR_madvise),
        ALLOW_SYSCALL(__NR_msync),
#ifdef __NR_mincore
        ALLOW_SYSCALL(__NR_mincore),
#endif

        /* --- File I/O --- */
        ALLOW_SYSCALL(__NR_read),
        ALLOW_SYSCALL(__NR_write),
        ALLOW_SYSCALL(__NR_openat),
        ALLOW_SYSCALL(__NR_close),
        ALLOW_SYSCALL(__NR_fstat),
        ALLOW_SYSCALL(__NR_newfstatat),
        ALLOW_SYSCALL(__NR_lseek),
        ALLOW_SYSCALL(__NR_pread64),
        ALLOW_SYSCALL(__NR_pwrite64),
        ALLOW_SYSCALL(__NR_readv),
        ALLOW_SYSCALL(__NR_writev),
        ALLOW_SYSCALL(__NR_faccessat),
        ALLOW_SYSCALL(__NR_readlinkat),
        ALLOW_SYSCALL(__NR_getcwd),
        ALLOW_SYSCALL(__NR_dup3),
        ALLOW_SYSCALL(__NR_ftruncate),
        ALLOW_SYSCALL(__NR_getdents64),
        ALLOW_SYSCALL(__NR_renameat2),
        ALLOW_SYSCALL(__NR_mkdirat),
        ALLOW_SYSCALL(__NR_unlinkat),
        ALLOW_SYSCALL(__NR_statfs),
        ALLOW_SYSCALL(__NR_fstatfs),
        ALLOW_SYSCALL(__NR_fallocate),
        ALLOW_SYSCALL(__NR_utimensat),
#ifdef __NR_fchmod
        ALLOW_SYSCALL(__NR_fchmod),
#endif
        ALLOW_SYSCALL(__NR_fchmodat),
#ifdef __NR_copy_file_range
        ALLOW_SYSCALL(__NR_copy_file_range),
#endif
#ifdef __NR_statx
        ALLOW_SYSCALL(__NR_statx),
#endif
#ifdef __NR_faccessat2
        ALLOW_SYSCALL(__NR_faccessat2),
#endif
#ifdef __NR_close_range
        ALLOW_SYSCALL(__NR_close_range),
#endif
#ifdef __NR_fadvise64
        ALLOW_SYSCALL(__NR_fadvise64),
#endif
        /* x86_64 legacy syscalls (not present on aarch64) */
#ifdef __NR_open
        ALLOW_SYSCALL(__NR_open),
#endif
#ifdef __NR_stat
        ALLOW_SYSCALL(__NR_stat),
#endif
#ifdef __NR_lstat
        ALLOW_SYSCALL(__NR_lstat),
#endif
#ifdef __NR_access
        ALLOW_SYSCALL(__NR_access),
#endif
#ifdef __NR_readlink
        ALLOW_SYSCALL(__NR_readlink),
#endif
#ifdef __NR_dup2
        ALLOW_SYSCALL(__NR_dup2),
#endif
#ifdef __NR_dup
        ALLOW_SYSCALL(__NR_dup),
#endif
#ifdef __NR_rename
        ALLOW_SYSCALL(__NR_rename),
#endif
#ifdef __NR_renameat
        ALLOW_SYSCALL(__NR_renameat),
#endif
#ifdef __NR_mkdir
        ALLOW_SYSCALL(__NR_mkdir),
#endif
#ifdef __NR_unlink
        ALLOW_SYSCALL(__NR_unlink),
#endif
#ifdef __NR_rmdir
        ALLOW_SYSCALL(__NR_rmdir),
#endif
#ifdef __NR_chmod
        ALLOW_SYSCALL(__NR_chmod),
#endif

        /* --- Process/thread management --- */
        /* clone: allow thread creation but block namespace flags */
        ALLOW_CLONE_NO_NS,
        /* clone3: return ENOSYS → glibc falls back to clone */
#ifdef __NR_clone3
        DENY_CLONE3_ENOSYS,
#endif
        ALLOW_SYSCALL(__NR_futex),
        ALLOW_SYSCALL(__NR_exit),
        ALLOW_SYSCALL(__NR_exit_group),
        ALLOW_SYSCALL(__NR_getpid),
        ALLOW_SYSCALL(__NR_gettid),
        ALLOW_SYSCALL(__NR_getppid),
        ALLOW_SYSCALL(__NR_tgkill),
        ALLOW_SYSCALL(__NR_rt_sigaction),
        ALLOW_SYSCALL(__NR_rt_sigprocmask),
        ALLOW_SYSCALL(__NR_rt_sigreturn),
        ALLOW_SYSCALL(__NR_rt_sigpending),
        ALLOW_SYSCALL(__NR_sigaltstack),
        ALLOW_SYSCALL(__NR_sched_yield),
        ALLOW_SYSCALL(__NR_sched_getaffinity),
        ALLOW_SYSCALL(__NR_nanosleep),
        ALLOW_SYSCALL(__NR_clock_nanosleep),
        ALLOW_SYSCALL(__NR_clock_gettime),
        ALLOW_SYSCALL(__NR_clock_getres),
        ALLOW_SYSCALL(__NR_getuid),
        ALLOW_SYSCALL(__NR_getgid),
        ALLOW_SYSCALL(__NR_geteuid),
        ALLOW_SYSCALL(__NR_getegid),
        ALLOW_SYSCALL(__NR_getgroups),
        ALLOW_SYSCALL(__NR_getresuid),
        ALLOW_SYSCALL(__NR_getresgid),
        ALLOW_SYSCALL(__NR_capget),
#ifdef __NR_gettimeofday
        ALLOW_SYSCALL(__NR_gettimeofday),
#endif
#ifdef __NR_set_tid_address
        ALLOW_SYSCALL(__NR_set_tid_address),
#endif
#ifdef __NR_set_robust_list
        ALLOW_SYSCALL(__NR_set_robust_list),
#endif
#ifdef __NR_rseq
        ALLOW_SYSCALL(__NR_rseq),
#endif
#ifdef __NR_futex_waitv
        ALLOW_SYSCALL(__NR_futex_waitv),
#endif

        /* --- Socket (Unix domain — network namespace blocks TCP/IP) --- */
        ALLOW_SYSCALL(__NR_socket),
        ALLOW_SYSCALL(__NR_connect),
        ALLOW_SYSCALL(__NR_bind),
        ALLOW_SYSCALL(__NR_listen),
#ifdef __NR_accept
        ALLOW_SYSCALL(__NR_accept),
#endif
        ALLOW_SYSCALL(__NR_accept4),
        ALLOW_SYSCALL(__NR_sendto),
        ALLOW_SYSCALL(__NR_recvfrom),
        ALLOW_SYSCALL(__NR_sendmsg),
        ALLOW_SYSCALL(__NR_recvmsg),
        ALLOW_SYSCALL(__NR_shutdown),
        ALLOW_SYSCALL(__NR_getsockname),
        ALLOW_SYSCALL(__NR_getpeername),
        ALLOW_SYSCALL(__NR_getsockopt),
        ALLOW_SYSCALL(__NR_setsockopt),
        ALLOW_SYSCALL(__NR_socketpair),

        /* --- I/O multiplexing --- */
#ifdef __NR_poll
        ALLOW_SYSCALL(__NR_poll),
#endif
        ALLOW_SYSCALL(__NR_ppoll),
#ifdef __NR_select
        ALLOW_SYSCALL(__NR_select),
#endif
        ALLOW_SYSCALL(__NR_pselect6),
        ALLOW_SYSCALL(__NR_epoll_create1),
        ALLOW_SYSCALL(__NR_epoll_ctl),
#ifdef __NR_epoll_wait
        ALLOW_SYSCALL(__NR_epoll_wait),
#endif
        ALLOW_SYSCALL(__NR_epoll_pwait),
#ifdef __NR_epoll_pwait2
        ALLOW_SYSCALL(__NR_epoll_pwait2),
#endif
        ALLOW_SYSCALL(__NR_timerfd_create),
        ALLOW_SYSCALL(__NR_timerfd_settime),
        ALLOW_SYSCALL(__NR_timerfd_gettime),

        /* --- Misc --- */
        ALLOW_SYSCALL(__NR_ioctl),
        ALLOW_SYSCALL(__NR_fcntl),
        ALLOW_SYSCALL(__NR_pipe2),
#ifdef __NR_pipe
        ALLOW_SYSCALL(__NR_pipe),
#endif
        ALLOW_SYSCALL(__NR_eventfd2),
        ALLOW_SYSCALL(__NR_prctl),
#ifdef __NR_arch_prctl
        ALLOW_SYSCALL(__NR_arch_prctl),
#endif
        ALLOW_SYSCALL(__NR_getrandom),
        ALLOW_SYSCALL(__NR_prlimit64),
        ALLOW_SYSCALL(__NR_sysinfo),
        ALLOW_SYSCALL(__NR_uname),
#ifdef __NR_memfd_create
        ALLOW_SYSCALL(__NR_memfd_create),
#endif
#ifdef __NR_membarrier
        ALLOW_SYSCALL(__NR_membarrier),
#endif

        /* --- Exec (needed by seccomp-exec to launch Java) ---
         * Note: execve persists across exec, so the JVM can also call it.
         * Subprocess blocking relies on the filesystem layer (pivot_root
         * ensures only explicitly mounted paths are visible, and writable
         * mounts use noexec).  See TestSubprocessBlocked for verification. */
        ALLOW_SYSCALL(__NR_execve),
#ifdef __NR_execveat
        ALLOW_SYSCALL(__NR_execveat),
#endif

        /* --- Default: deny with EPERM --- */
        BPF_STMT(BPF_RET | BPF_K, DENY_ERRNO),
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
