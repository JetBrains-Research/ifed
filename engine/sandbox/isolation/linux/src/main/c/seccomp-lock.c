/*
 * seccomp-lock: JNI native method that installs a seccomp BPF filter
 * denying execve(2) and execveat(2) after JVM startup.  This prevents
 * the sandbox worker from spawning any child processes once the gRPC
 * server is running.
 *
 * Compiled with -nostdlib: uses raw syscalls only, no libc dependency.
 * The resulting .so works on any Linux (glibc, musl, etc.).
 *
 * Compile: cc -O2 -shared -fPIC -nostdlib \
 *          -I${JAVA_HOME}/include -I${JAVA_HOME}/include/linux \
 *          -o libseccomp_lock.so seccomp-lock.c
 */

#include <stddef.h>            /* compiler builtin: offsetof */

#include <asm/unistd.h>        /* __NR_prctl, __NR_execve, __NR_execveat */
#include <linux/audit.h>       /* AUDIT_ARCH_* */
#include <linux/errno.h>       /* EPERM */
#include <linux/filter.h>      /* struct sock_filter, BPF_* */
#include <linux/prctl.h>       /* PR_SET_NO_NEW_PRIVS, PR_SET_SECCOMP */
#include <linux/seccomp.h>     /* SECCOMP_MODE_FILTER, seccomp_data */

#include <jni.h>

#if defined(__x86_64__)
  #define ARCH_NR AUDIT_ARCH_X86_64
#elif defined(__aarch64__)
  #define ARCH_NR AUDIT_ARCH_AARCH64
#else
  #error "Unsupported architecture"
#endif

#ifndef SECCOMP_RET_KILL_PROCESS
  #define SECCOMP_RET_KILL_PROCESS 0x80000000U
#endif

#define DENY_EPERM (SECCOMP_RET_ERRNO | (EPERM & SECCOMP_RET_DATA))

/* ---- Raw prctl syscall — no libc dependency ---- */

#if defined(__x86_64__)
static long raw_prctl(long op, long a2, long a3, long a4, long a5) {
    long ret;
    register long r10 __asm__("r10") = a4;
    register long r8  __asm__("r8")  = a5;
    __asm__ volatile (
        "syscall"
        : "=a"(ret)
        : "a"((long)__NR_prctl), "D"(op), "S"(a2), "d"(a3), "r"(r10), "r"(r8)
        : "rcx", "r11", "memory"
    );
    return ret;
}
#elif defined(__aarch64__)
static long raw_prctl(long op, long a2, long a3, long a4, long a5) {
    register long x8 __asm__("x8") = __NR_prctl;
    register long x0 __asm__("x0") = op;
    register long x1 __asm__("x1") = a2;
    register long x2 __asm__("x2") = a3;
    register long x3 __asm__("x3") = a4;
    register long x4 __asm__("x4") = a5;
    __asm__ volatile (
        "svc #0"
        : "+r"(x0)
        : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4)
        : "memory"
    );
    return x0;
}
#endif

/*
 * Class:     org_jetbrains_ifed_engine_sandbox_isolation_linux_SeccompLock
 * Method:    installExecveLock
 * Signature: ()V
 *
 * Installs a BPF filter that denies execve and execveat with EPERM.
 * All other syscalls are allowed (the base seccomp-exec filter already
 * restricts them).  Seccomp filters are cumulative — this filter is
 * checked in addition to any previously installed filter.
 */
JNIEXPORT void JNICALL
Java_org_jetbrains_ifed_engine_sandbox_isolation_linux_SeccompLock_installExecveLock(
    JNIEnv *env, jclass cls)
{
    struct sock_filter filter[] = {
        /* Load architecture */
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS,
                 offsetof(struct seccomp_data, arch)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, ARCH_NR, 1, 0),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_KILL_PROCESS),

        /* Load syscall number */
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS,
                 offsetof(struct seccomp_data, nr)),

        /* Deny execve */
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_execve, 0, 1),
        BPF_STMT(BPF_RET | BPF_K, DENY_EPERM),

        /* Deny execveat */
#ifdef __NR_execveat
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_execveat, 0, 1),
        BPF_STMT(BPF_RET | BPF_K, DENY_EPERM),
#endif

        /* Allow everything else */
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
    };

    struct sock_fprog prog = {
        .len = (unsigned short)(sizeof(filter) / sizeof(filter[0])),
        .filter = filter,
    };

    if (raw_prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) != 0) {
        (*env)->ThrowNew(env,
            (*env)->FindClass(env, "java/lang/RuntimeException"),
            "prctl(PR_SET_NO_NEW_PRIVS) failed");
        return;
    }

    if (raw_prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, (long)&prog, 0, 0) != 0) {
        (*env)->ThrowNew(env,
            (*env)->FindClass(env, "java/lang/RuntimeException"),
            "prctl(PR_SET_SECCOMP) failed");
        return;
    }
}
