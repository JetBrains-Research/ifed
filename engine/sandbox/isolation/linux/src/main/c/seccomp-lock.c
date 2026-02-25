/*
 * seccomp-lock: JNI native method that installs a seccomp BPF filter
 * denying execve(2) and execveat(2) after JVM startup.  This prevents
 * the sandbox worker from spawning any child processes once the gRPC
 * server is running.
 *
 * Compile: cc -O2 -shared -fPIC -I${JAVA_HOME}/include -I${JAVA_HOME}/include/linux \
 *          -o libseccomp_lock.so seccomp-lock.c
 */
#include <errno.h>
#include <stddef.h>
#include <stdio.h>
#include <string.h>

#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <sys/prctl.h>
#include <sys/syscall.h>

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

    if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) != 0) {
        char buf[256];
        snprintf(buf, sizeof(buf), "prctl(PR_SET_NO_NEW_PRIVS): %s", strerror(errno));
        (*env)->ThrowNew(env,
            (*env)->FindClass(env, "java/lang/RuntimeException"), buf);
        return;
    }

    if (prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &prog) != 0) {
        char buf[256];
        snprintf(buf, sizeof(buf), "prctl(PR_SET_SECCOMP): %s", strerror(errno));
        (*env)->ThrowNew(env,
            (*env)->FindClass(env, "java/lang/RuntimeException"), buf);
        return;
    }
}
