/* SPDX-License-Identifier: Apache-2.0 */
/*
 * Runs the VRF verifier inside a released cardano-node executable: the machine code the node ships, not a build of
 * the same source. The release executables are static, at fixed addresses, and keep their symbols, so there is no
 * library to load. This program starts the executable under ptrace, stops it at `main`, and there makes it call its
 * own `crypto_vrf_ietfdraft03_verify` on each case: a `call *%rax; int3` is written over the entry of `main`, whose
 * own code never runs, and the arguments go in a page the process maps for them. Nothing of the node starts: no
 * configuration, key, socket or network.
 *
 * It reads rows of id, public key, proof and alpha (hex, tab separated, as ../vectors.tsv) on standard input and
 * writes the id and VALID:<64-byte output> or INVALID, as ../expected.tsv. Two kinds of row are not run and give no
 * line: a key or proof of another size, which the reference's deserialisers refuse before the C function, and a row
 * with a NULL field, a null argument of the Scala function that has no counterpart here.
 *
 * Refused as a harness fault, before any row (exit 2): an executable that is not static x86-64 at fixed addresses, a
 * verifier defined other than once, any function of the VRF code cardano-crypto-praos bundles in `cbits` (its
 * `cardano_ge25519_*`, `cardano_crypto_vrf_*` and `cardano_core_h2c_*`), a verifier the node does not call as below,
 * and a wrong answer to the known cases: draft-03 example 10 verifies to its output, and with L added to s, or with
 * another alpha, it is refused.
 *
 * That the node uses the function run here is checked by a byte match, not by decoding. The four bytes at every offset
 * of the executable sections are read as an address and as a displacement from the next instruction: exactly one may
 * name the verifier, a displacement after the opcode byte of a direct call. The nearest symbol before it in its section
 * must be `$wverify` of `Cardano.Crypto.VRF.Praos` in cardano-crypto-praos (`..._zdwverify_slow` or `_info`). That is
 * an attribution and not an extent: the call is in local code, which GHC leaves without a symbol, past the size of the
 * symbol. A call through a stored pointer would not be seen. ../shipped-verifier.json records for each executable the
 * disassembly from the worker's entry that reaches the call. `--call` prints the match and runs nothing.
 *
 * Usage: shipped_verify EXECUTABLE < cases.tsv > verdicts.tsv
 *        shipped_verify --call EXECUTABLE
 */
#define _GNU_SOURCE
#include <elf.h>
#include <fcntl.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/ptrace.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/user.h>
#include <sys/wait.h>
#include <unistd.h>

enum { ALPHA_MAX = 1 << 20, AREA = ALPHA_MAX + 8192, KEY = 0, PROOF = 64, OUTPUT = 256, ALPHA = 4096 };

static pid_t child;
static int memory;
static uint64_t entry, area;
static struct user_regs_struct atMain;

static void fail(const char *what) {
    fprintf(stderr, "shipped_verify: %s\n", what);
    if (child > 0) kill(child, SIGKILL);
    exit(2);
}
static void poke(uint64_t at, const void *b, size_t n) {
    if (pwrite(memory, b, n, (off_t) at) != (ssize_t) n) fail("write to the process");
}
static void peek(uint64_t at, void *b, size_t n) {
    if (pread(memory, b, n, (off_t) at) != (ssize_t) n) fail("read of the process");
}
static void stopped(uint64_t at) {
    int status;
    struct user_regs_struct r;
    if (waitpid(child, &status, 0) != child || !WIFSTOPPED(status) || WSTOPSIG(status) != SIGTRAP)
        fail("the process did not stop at the breakpoint");
    if (at && (ptrace(PTRACE_GETREGS, child, 0, &r) != 0 || r.rip != at)) fail("stopped elsewhere");
}
/* call the function by a `call *%rax; int3` at `main`; its rax */
static uint64_t call(uint64_t function, const uint64_t a[6]) {
    struct user_regs_struct r = atMain;
    poke(entry, "\xff\xd0\xcc", 3);
    r.rip = entry;
    r.orig_rax = (uint64_t) -1;
    r.rax = function;
    r.rdi = a[0]; r.rsi = a[1]; r.rdx = a[2]; r.rcx = a[3]; r.r8 = a[4]; r.r9 = a[5];
    r.rsp = (atMain.rsp - 1024) & ~(uint64_t) 15; /* past the red zone; aligned as before a call */
    if (ptrace(PTRACE_SETREGS, child, 0, &r) != 0 || ptrace(PTRACE_CONT, child, 0, 0) != 0) fail("continue");
    stopped(entry + 3);
    if (ptrace(PTRACE_GETREGS, child, 0, &r) != 0) fail("registers");
    return r.rax;
}

static int bundled(const char *name) {
    static const char *const prefixes[] = {"cardano_ge25519_", "cardano_crypto_vrf_", "cardano_core_h2c_"};
    for (size_t i = 0; i < sizeof prefixes / sizeof *prefixes; i++)
        if (strncmp(name, prefixes[i], strlen(prefixes[i])) == 0) return 1;
    return 0;
}
/* the one match of a direct call of `verify`, by bytes, and the symbol before it (see above) */
static void called(const unsigned char *b, const Elf64_Ehdr *e, uint64_t verify, int print) {
    static const char package[] = "cardanozmcryptozmpraoszm", worker[] = "_CardanoziCryptoziVRFziPraos_zdwverify_";
    const Elf64_Shdr *s = (const void *) (b + e->e_shoff);
    uint64_t site = 0, start = 0;
    int uses = 0, direct = 0, section = 0;
    const char *caller = NULL;
    for (int i = 0; i < e->e_shnum; i++) {
        if (s[i].sh_type != SHT_PROGBITS || !(s[i].sh_flags & SHF_EXECINSTR)) continue;
        const unsigned char *code = b + s[i].sh_offset;
        for (uint64_t j = 0; j + 4 <= s[i].sh_size; j++) {
            uint32_t word;
            memcpy(&word, code + j, 4);
            uint64_t next = s[i].sh_addr + j + 4;
            int relative = next + (uint64_t) (int64_t) (int32_t) word == verify;
            if (!relative && word != verify) continue;
            uses++;
            direct = relative && j > 0 && code[j - 1] == 0xe8;
            site = next - 5;
            section = i;
        }
    }
    if (uses != 1 || !direct) fail("not one match of the verifier's address, as a direct call");
    for (int i = 0; i < e->e_shnum; i++) {
        if (s[i].sh_type != SHT_SYMTAB) continue;
        const Elf64_Sym *y = (const void *) (b + s[i].sh_offset);
        const char *names = (const char *) b + s[s[i].sh_link].sh_offset;
        for (size_t j = 0; j < s[i].sh_size / sizeof *y; j++) {
            int kind = ELF64_ST_TYPE(y[j].st_info);
            if (y[j].st_shndx != section || kind == STT_SECTION || kind == STT_FILE || y[j].st_value > site ||
                (caller && y[j].st_value <= start))
                continue;
            start = y[j].st_value;
            caller = names + y[j].st_name;
        }
    }
    const char *name = caller && strncmp(caller, package, sizeof package - 1) == 0 ? strstr(caller, worker) : NULL;
    if (!name || (strcmp(name + sizeof worker - 1, "slow") != 0 && strcmp(name + sizeof worker - 1, "info") != 0))
        fail("the symbol before the call is not the worker of Cardano.Crypto.VRF.Praos.verify");
    if (print)
        printf("call at 0x%llx, after %s+0x%llx, of crypto_vrf_ietfdraft03_verify at 0x%llx\n",
               (unsigned long long) site, caller, (unsigned long long) (site - start), (unsigned long long) verify);
}
static void symbols(const char *path, int print, uint64_t *mainAt, uint64_t *init, uint64_t *verify) {
    int fd = open(path, O_RDONLY);
    struct stat st;
    if (fd < 0 || fstat(fd, &st) != 0) fail("open the executable");
    const unsigned char *b = mmap(NULL, (size_t) st.st_size, PROT_READ, MAP_PRIVATE, fd, 0);
    if (b == MAP_FAILED) fail("map the executable");
    const Elf64_Ehdr *e = (const void *) b;
    if (memcmp(e->e_ident, ELFMAG, SELFMAG) != 0 || e->e_machine != EM_X86_64 || e->e_type != ET_EXEC)
        fail("not an x86-64 executable at fixed addresses");
    const Elf64_Phdr *p = (const void *) (b + e->e_phoff);
    for (int i = 0; i < e->e_phnum; i++)
        if (p[i].p_type == PT_INTERP) fail("not static: its VRF may come from a shared library");
    const Elf64_Shdr *s = (const void *) (b + e->e_shoff);
    int found[3] = {0}, copies = 0;
    for (int i = 0; i < e->e_shnum; i++) {
        if (s[i].sh_type != SHT_SYMTAB) continue;
        const Elf64_Sym *y = (const void *) (b + s[i].sh_offset);
        const char *names = (const char *) b + s[s[i].sh_link].sh_offset;
        for (size_t j = 0; j < s[i].sh_size / sizeof *y; j++) {
            const char *n = names + y[j].st_name;
            if (y[j].st_shndx == SHN_UNDEF) continue;
            if (strcmp(n, "main") == 0) *mainAt = y[j].st_value, found[0]++;
            if (strcmp(n, "sodium_init") == 0) *init = y[j].st_value, found[1]++;
            if (strcmp(n, "crypto_vrf_ietfdraft03_verify") == 0) *verify = y[j].st_value, found[2]++;
            copies += bundled(n);
        }
    }
    if (found[0] != 1 || found[1] != 1 || found[2] != 1) fail("main, sodium_init or the verifier not defined once");
    if (copies) fail("the VRF code bundled in cardano-crypto-praos is linked");
    called(b, e, *verify, print);
    munmap((void *) b, (size_t) st.st_size);
    close(fd);
}
/* the bytes of a hex field, or -1 */
static long hex(const char *text, unsigned char *out, size_t max) {
    size_t n = strlen(text);
    if (n % 2 || n / 2 > max) return -1;
    for (size_t i = 0; i < n / 2; i++) {
        unsigned v;
        if (strspn(text + 2 * i, "0123456789abcdefABCDEF") < 2 || sscanf(text + 2 * i, "%2x", &v) != 1) return -1;
        out[i] = (unsigned char) v;
    }
    return (long) (n / 2);
}
static int verify(uint64_t function, const unsigned char *pk, const unsigned char *pi, const unsigned char *alpha,
                  size_t length, unsigned char beta[64]) {
    unsigned char zero[64] = {0};
    poke(area + KEY, pk, 32);
    poke(area + PROOF, pi, 80);
    poke(area + OUTPUT, zero, 64);
    if (length) poke(area + ALPHA, alpha, length);
    int status = (int) call(function, (uint64_t[6]){area + OUTPUT, area + KEY, area + PROOF, area + ALPHA, length, 0});
    if (status != 0 && status != -1) fail("the verifier returned neither 0 nor -1");
    peek(area + OUTPUT, beta, 64);
    return status == 0;
}
static void known(uint64_t function) {
    /* fixtures/vrf-cardano-base/vrf_ver03_standard_10: the RFC 8032 test-1 key and an empty alpha */
    unsigned char pk[32], pi[80], want[64], beta[64], one = 1;
    if (hex("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a", pk, 32) != 32 ||
        hex("b6b4699f87d56126c9117a7da55bd0085246f4c56dbc95d20172612e9d38e8d7ca65e573a126ed88d4e30a46f80a6668"
            "54d675cf3ba81de0de043c3774f061560f55edc256a787afe701677c0f602900", pi, 80) != 80 ||
        hex("5b49b554d05c0cd5a5325376b3387de59d924fd1e13ded44648ab33c21349a603f25b84ec5ed887995b33da5e3bfcb87"
            "cd2f64521c4c62cf825cffabbe5d31cc", want, 64) != 64)
        fail("the known case");
    if (!verify(function, pk, pi, NULL, 0, beta) || memcmp(beta, want, 64) != 0) fail("example 10 does not verify");
    if (verify(function, pk, pi, &one, 1, beta)) fail("example 10 verifies with another alpha");
    static const unsigned char order[32] = {0xed, 0xd3, 0xf5, 0x5c, 0x1a, 0x63, 0x12, 0x58, 0xd6, 0x9c, 0xf7,
                                            0xa2, 0xde, 0xf9, 0xde, 0x14, [31] = 0x10};
    for (unsigned i = 0, carry = 0; i < 32; i++) {
        carry += pi[48 + i] + order[i];
        pi[48 + i] = (unsigned char) carry;
        carry >>= 8;
    }
    if (verify(function, pk, pi, NULL, 0, beta)) fail("example 10 verifies with s + L");
}

int main(int argc, char **argv) {
    uint64_t init = 0, function = 0;
    int print = argc == 3 && strcmp(argv[1], "--call") == 0;
    if (argc != 2 && !print) fail("usage: shipped_verify [--call] EXECUTABLE");
    symbols(argv[argc - 1], print, &entry, &init, &function);
    if (print) return fclose(stdout) == 0 ? 0 : 2;
    child = fork();
    if (child < 0) fail("fork");
    if (child == 0) {
        ptrace(PTRACE_TRACEME, 0, 0, 0);
        execl(argv[1], argv[1], "--version", (char *) NULL);
        _exit(127);
    }
    stopped(0);
    if (ptrace(PTRACE_SETOPTIONS, child, 0, PTRACE_O_EXITKILL) != 0) fail("options");
    char path[64];
    snprintf(path, sizeof path, "/proc/%d/mem", (int) child);
    if ((memory = open(path, O_RDWR)) < 0) fail("open the process's memory");
    poke(entry, "\xcc", 1);
    if (ptrace(PTRACE_CONT, child, 0, 0) != 0) fail("continue");
    stopped(entry + 1);
    if (ptrace(PTRACE_GETREGS, child, 0, &atMain) != 0) fail("registers");
    /* mmap(NULL, AREA, read and write, private and anonymous, -1, 0), by the syscall instruction */
    {
        struct user_regs_struct r = atMain;
        unsigned char patch[3] = {0x0f, 0x05, 0xcc};
        poke(entry, patch, 3);
        r.rip = entry; r.orig_rax = (uint64_t) -1; r.rax = SYS_mmap;
        r.rdi = 0; r.rsi = AREA; r.rdx = PROT_READ | PROT_WRITE; r.r10 = MAP_PRIVATE | MAP_ANONYMOUS;
        r.r8 = (uint64_t) -1; r.r9 = 0;
        if (ptrace(PTRACE_SETREGS, child, 0, &r) != 0 || ptrace(PTRACE_CONT, child, 0, 0) != 0) fail("mmap");
        stopped(entry + 3);
        if (ptrace(PTRACE_GETREGS, child, 0, &r) != 0 || (int64_t) r.rax < 0) fail("mmap");
        area = r.rax;
    }
    if ((int) call(init, (uint64_t[6]){0}) < 0) fail("sodium_init"); /* as the node's sodiumInit, before any use */
    known(function);

    static unsigned char pk[64], pi[128], alpha[ALPHA_MAX], beta[64];
    char *line = NULL;
    size_t capacity = 0;
    int verified = 0, refused = 0, sized = 0, null = 0;
    while (getline(&line, &capacity, stdin) > 0) {
        line[strcspn(line, "\r\n")] = 0;
        char *rest = line, *id = strsep(&rest, "\t"), *k = strsep(&rest, "\t"), *p = strsep(&rest, "\t"),
             *m = strsep(&rest, "\t");
        if (!m || rest) fail("a row without four fields");
        if (strcmp(k, "NULL") == 0 || strcmp(p, "NULL") == 0 || strcmp(m, "NULL") == 0) {
            null++;
            continue;
        }
        if (strlen(k) != 64 || strlen(p) != 160) {
            sized++;
            continue;
        }
        long n = hex(m, alpha, sizeof alpha);
        if (hex(k, pk, 32) != 32 || hex(p, pi, 80) != 80 || n < 0) fail("bad hex");
        if (verify(function, pk, pi, alpha, (size_t) n, beta)) {
            verified++;
            printf("%s\tVALID:", id);
            for (int i = 0; i < 64; i++) printf("%02x", beta[i]);
            printf("\n");
        } else {
            refused++;
            printf("%s\tINVALID\n", id);
        }
    }
    kill(child, SIGKILL);
    if (ferror(stdin) || fclose(stdout) != 0) fail("input or output");
    fprintf(stderr, "%d verified, %d refused; not run: %d of another size, %d with a NULL\n", verified, refused, sized,
            null);
    return 0;
}
