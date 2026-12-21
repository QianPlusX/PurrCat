/*
 * Linux N-API guard for one disposable, jitless Node process. Loaded by the
 * dynamic loader and then by the trusted bootstrap, before reading plugin code.
 * No target sysroot is needed
 * when cross-building: Node supplies N-API and its C runtime at dlopen time.
 * The structures and syscall numbers below use the Linux LP64 UAPI.
 */
#if defined(__aarch64__) && defined(__AARCH64EL__)
#define ARCH 0xc00000b7U
#define NR(arm64, x64) arm64
#elif defined(__x86_64__) && defined(__LP64__)
#define ARCH 0xc000003eU
#define NR(arm64, x64) x64
#else
#error Unsupported Linux ABI
#endif

typedef unsigned int u32;
struct insn { unsigned short code; unsigned char yes, no; u32 value; };
struct program { unsigned short length; const struct insn *instructions; };
struct limit { unsigned long current, maximum; };
extern long syscall(long, ...);
extern int prctl(int, ...);
extern u32 getuid(void), geteuid(void), getgid(void), getegid(void), getppid(void);
extern int setgroups(unsigned long, const u32 *);
extern int setresuid(u32, u32, u32), setresgid(u32, u32, u32);
extern int getrlimit(int, struct limit *), setrlimit(int, const struct limit *);
extern int napi_throw_error(void *, const char *, const char *);
extern int napi_get_boolean(void *, _Bool, void **);

/* Classic seccomp BPF on struct seccomp_data. Deny unknown syscalls with EPERM.
 * Reject all executable mappings, including changes to existing mappings. */
#define LOAD(offset) {0x20, 0, 0, offset}
#define EQ(value, yes, no) {0x15, yes, no, value}
#define DENY {0x06, 0, 0, 0x00050001U}
#define ALLOW {0x06, 0, 0, 0x7fff0000U}
#define PERMIT(arm, x86) EQ(NR(arm, x86), 0, 1), ALLOW
#define DATA_ONLY(arm, x86) EQ(NR(arm, x86), 0, 4), LOAD(32), \
    {0x45, 0, 1, 4}, DENY, ALLOW

/* Recent libuv versions create an io_uring for epoll batching even when
 * UV_USE_IO_URING=0. Install this restriction in the dynamic loader, before
 * Node creates any event loops. The full filter below still denies all three.
 * The bootstrap clears LD_PRELOAD before dlopen to reject a late constructor. */
extern char *getenv(const char *);
static int early_guard;
__attribute__((constructor))
static void block_ring_setup(void) {
    static const struct insn startup[] = {
        LOAD(4), EQ(ARCH, 1, 0), DENY, LOAD(0),
        EQ(425, 2, 0), EQ(426, 1, 0), EQ(427, 0, 1), DENY, ALLOW
    };
    const struct program prog = {sizeof(startup) / sizeof(startup[0]), startup};
    if (!getenv("LD_PRELOAD") || prctl(38, 1UL, 0UL, 0UL, 0UL)) return;
    if (syscall(NR(277, 317), 1, 1, &prog) == 0) early_guard = 1;
}

static const struct insn filter[] = {
    LOAD(4), EQ(ARCH, 1, 0), DENY, LOAD(0),
    /* Only inherited stdio pipes and Node's internal event descriptors exist.
     * No open, socket, connect, clone, exec, ptrace, signals or io_uring. */
    PERMIT(63, 0), PERMIT(64, 1),         /* read, write */
    PERMIT(65, 19), PERMIT(66, 20),       /* readv, writev */
    PERMIT(57, 3), PERMIT(80, 5),         /* close, fstat */
    PERMIT(21, 233), PERMIT(22, 281),     /* epoll_ctl, epoll_pwait */
    PERMIT(441, 441), PERMIT(73, 271),    /* epoll_pwait2, ppoll */
#if defined(__x86_64__)
    PERMIT(0, 232), PERMIT(0, 7),         /* epoll_wait, poll */
#endif
    PERMIT(98, 202), PERMIT(124, 24),     /* futex, sched_yield */
    PERMIT(101, 35), PERMIT(115, 230),    /* nanosleep, clock_nanosleep */
    PERMIT(113, 228), PERMIT(114, 229),   /* clock_gettime, clock_getres */
    PERMIT(165, 98), PERMIT(169, 96),     /* getrusage, gettimeofday */
    PERMIT(128, 219), PERMIT(132, 131),   /* restart_syscall, sigaltstack */
    PERMIT(134, 13), PERMIT(135, 14),     /* rt_sigaction, rt_sigprocmask */
    PERMIT(139, 15), PERMIT(278, 318),    /* rt_sigreturn, getrandom */
    PERMIT(172, 39), PERMIT(178, 186),    /* getpid, gettid */
    PERMIT(174, 102), PERMIT(175, 107),   /* getuid, geteuid */
    PERMIT(176, 104), PERMIT(177, 108),   /* getgid, getegid */
    PERMIT(214, 12), PERMIT(215, 11),     /* brk, munmap */
    PERMIT(216, 25), PERMIT(233, 28),     /* mremap, madvise */
    DATA_ONLY(222, 9), DATA_ONLY(226, 10), /* mmap, mprotect */
    PERMIT(93, 60), PERMIT(94, 231),      /* exit, exit_group */
    /* Node restores the non-blocking flag on stdio during shutdown. */
    EQ(NR(25, 72), 0, 4), LOAD(24), EQ(3, 1, 0), EQ(4, 0, 1), ALLOW,
    DENY
};

static int cap_limit(int resource, unsigned long value) {
    struct limit lim;
    if (getrlimit(resource, &lim)) return -1;
    if (lim.current > value) lim.current = value;
    lim.maximum = lim.current;
    return setrlimit(resource, &lim);
}

static const char *install(void) {
    if (!early_guard) return "io_uring startup guard";
    /* Use libc's process-wide credential wrappers, not per-thread syscalls. */
    if (!getuid() || !geteuid()) {
        if (setgroups(0, 0) || setresgid(65534, 65534, 65534) ||
            setresuid(65534, 65534, 65534)) return "setresuid";
    }
    if (!getuid() || !geteuid() || !getgid() || !getegid()) return "privileged uid/gid";
    const u32 header[2] = {0x20080522U, 0};  /* _LINUX_CAPABILITY_VERSION_3 */
    const u32 empty[6] = {0};
    if (syscall(NR(91, 126), header, empty)) return "capset";
    if (prctl(4, 0UL, 0UL, 0UL, 0UL)) return "PR_SET_DUMPABLE";
    if (prctl(1, 9UL, 0UL, 0UL, 0UL)) return "PR_SET_PDEATHSIG";
    if (getppid() <= 1) return "parent exited";
    if (cap_limit(0, 120) || cap_limit(4, 0) || cap_limit(7, 64) || cap_limit(9, 1536UL << 20))
        return "RLIMIT_CPU/CORE/NOFILE/AS";
    const struct program prog = {sizeof(filter) / sizeof(filter[0]), filter};
    /* TSYNC can return a *positive* thread id on failure. Never continue then. */
    if (syscall(NR(277, 317), 1, 1, &prog) != 0) return "seccomp TSYNC";
    return 0;
}

__attribute__((visibility("default")))
void *napi_register_module_v1(void *env, void *exports) {
    (void)exports;
    const char *error = install();
    if (error) {
        napi_throw_error(env, "ERR_PLUGIN_SANDBOX", error);
        return 0;
    }
    void *ok = 0;
    if (napi_get_boolean(env, 1, &ok)) return 0;
    return ok;
}
