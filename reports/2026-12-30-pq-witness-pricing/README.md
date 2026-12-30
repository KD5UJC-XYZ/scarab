# Native post-quantum witnesses on quantum-dingo: fee per microsecond of verification

**Status: complete.** Verification was timed on 2026-12-29 and 30 (UTC) in the two implementations of quantum-dingo's native witness rule, Dingo's Go libraries and Scarab's JVM ones, on two machines, then on two more and on GitHub-hosted runners to see how far the times depend on the hardware. Six transactions, a funding transaction and one payment per post-quantum (PQ) scheme, were sent on quantum-dingo (magic 165, Dijkstra era, protocol 12), after the same shapes had run on a local network through both implementations. This is an unaudited prototype, run with test funds.

A review of CIP PR #1346 asked for a price model per signature scheme: fees charge by size, while verification time differs by scheme. This report measures the two and joins them. It proposes no price model.

| Scheme | Witness (B) | Witness fee (lovelace) | Dingo: verify µs (× Ed25519) | Dingo: lovelace per µs (× Ed25519's) | Scarab: verify µs (× Ed25519) | Scarab: lovelace per µs (× Ed25519's) |
|---|---:|---:|---:|---:|---:|---:|
| Ed25519 | 101 (computed) | 4,444 | 48.5 (1.00) | 92 (1.0) | 111.0 (1.00) | 40 (1.0) |
| ML-DSA-44 | 3,747 | 164,868 | 85.7 (1.77) | 1,923 (21.0) | 73.5 (0.66) | 2,243 (56.0) |
| ML-DSA-65 | 5,276 | 232,144 | 135.8 (2.80) | 1,710 (18.7) | 115.6 (1.04) | 2,008 (50.0) |
| ML-DSA-87 | 7,234 | 318,296 | 219.1 (4.48) | 1,453 (16.0) | 186.9 (1.69) | 1,703 (42.3) |
| SLH-DSA-SHA2-128s | 7,902 | 347,688 | 241.4 (4.98) | 1,440 (15.7) | 558.3 (5.05) | 623 (15.5) |
| FN-DSA-512 | 1,578 | 69,432 | 31.0 (0.63) | 2,243 (24.8) | 35.9 (0.32) | 1,934 (48.3) |

- **Witness** is one `[key object, signature object]` item as the witness set encodes it; the PQ objects carry a 4-byte header each. Relative to an empty witness map, a transaction's first item also adds five bytes of framing (220 lovelace); the table prices the item alone. The PQ sizes are read from the public transactions (`transactions/`); Ed25519's, a 32-byte key and a 64-byte signature, is computed (quantum-dingo accepts no Ed25519 key witness). **Witness fee** is minFeeA (44 lovelace a byte) times the witness (computed).
- **Verify µs** is the median over processes of each process's median time for one verification of a valid signature over a 32-byte message, on machine A, described below (run). The ratio in parentheses is taken in each process over that process's own Ed25519 witness verifier, then the median.
- **Lovelace per µs** divides the item's contribution to the minimum fee by the elapsed library verification time; its ratio in parentheses is the scheme's fee ratio to Ed25519 over its time ratio (computed). The byte charge also pays for bandwidth, block space and storage, which this figure leaves out.
- **The denominator.** Scarab's Ed25519 verifier is slower than Dingo's (111.0 against 48.5 µs), which lowers Scarab's PQ-to-Ed25519 time ratios and raises its fee-per-µs multiples of Ed25519's.
- **For comparison (computed):** a Plutus V3 script's CPU costs 72.1 lovelace per notional µs on quantum-dingo (priceSteps 721/10^7 lovelace a step; a step is notionally one picosecond of CPU on the cost model's benchmarking machine, read). The `verifyEd25519Signature` builtin on a 32-byte message costs 53,441,443 steps, 3,853 lovelace for its CPU. The last column of `joined.tsv` gives each row as a multiple of the 72.1.

What the table supports:
- **The byte fee charges post-quantum witnesses far more per unit of verification than Ed25519 (computed from run figures).** On machine A each PQ witness pays 15.7 to 24.8 times Ed25519's fee per µs of Dingo's verification, and 15.5 to 56.0 times per µs of Scarab's. The fee is 15.6 (FN-DSA-512) to 78.2 (SLH-DSA) times Ed25519's; the verification time is 0.3 to 5.0 times, across both implementations.
- **The time ratios are not constants of the schemes (run).** They change with the Ed25519 verifier and with the machine. ML-DSA-44 takes 1.77 times Ed25519 in Dingo and 0.66 times in Scarab, whose Ed25519 verifier takes 2.3 times as long as Dingo's. SLH-DSA-SHA2-128s takes 4.98 times Ed25519 in Dingo on machine A and 10.5 times on machine B; machine B has no SHA extensions, and Go's SHA-256, which circl's SLH-DSA calls, uses them where present (read). Turning Go's SHA-256 instructions off on the x86-64 machines that have them gave 10.3 to 12.6 times ([Hardware dependence](#hardware-dependence)).
- **The conclusion holds on the other hardware; the figures do not (run, computed).** Across machines A to D and the completed jobs on GitHub's x86-64, Arm, Apple silicon and Windows runners, 13 platform and processor combinations covering 11 processor models, a scheme's verification took 2.1 to 2.6 times as long on the slowest as on the fastest (Dingo's SLH-DSA 5.6 times), and lovelace per µs moved with it. Every post-quantum witness paid at least 7.4 times Ed25519's fee per µs on every one of them ([Hardware dependence](#hardware-dependence)).
- **The whole witness check costs little more than the verification (run).** Checking both objects' kinds, the key hash (Blake2b-224) and the signature against verification alone: across schemes on machine A, the largest increase from verify-mode median to witness-mode median was 2.3% in Dingo and 5.2% in Scarab; on machine B the maxima were 2.6% and 6.2%.

## Machines and software

Both machines ran the same container images, each process in its own container with 2 CPUs, 2 GB and no network.
- **Machine A**, where the summary's times are from: an Intel Core Ultra 5 135H laptop (18 logical CPUs, performance and efficiency cores, SHA extensions), Linux under WSL2. It also runs quantum-dingo nodes; its load average was 0.4 to 2.0 during the run (23:32Z to 23:42Z on 2026-12-29). The containers were limited in CPU time, not pinned to cores.
- **Machine B**: an Intel Core i7-10875H laptop (16 logical CPUs, no SHA extensions), Linux, with other work running: load average 5.6 to 8.0 (23:58Z on 2026-12-29 to 00:06Z on 2026-12-30).
- **Dingo** (`bench/pricebench/`): Go 1.27.4; gouroboros 30c41160, as Dingo pq-prototype 14accd2 pins it. `pqcrypto.VerifyObject` calls Go's `crypto/mldsa` for ML-DSA, cloudflare circl v1.6.5 for SLH-DSA-SHA2-128s and pornin/go-fn-dsa v0.3.0 for FN-DSA-512; the Ed25519 witness check is gouroboros's `VerifyVKeySignature` (its strict verifier on filippo.io/edwards25519 v1.2.0). Go's `crypto/ed25519` was timed beside it: 38.6 µs on machine A, 0.79 times the node's verifier.
- **Scarab** (`bench/ScarabVerifyBench.java`): OpenJDK 25.0.4.1 (Temurin), Scarab's classes at e519af4bb (crypto, codec and the witness rule unchanged on this branch since). `Signatures.verifyObject` calls Bouncy Castle 1.86 for ML-DSA and SLH-DSA and Scarab's own FN-DSA-512; the Ed25519 witness check is `StrictEd25519`. The JVM ran with G1 and Scarab's JIT workaround flags.

Two more machines, C and D, and GitHub-hosted runners are described under [Hardware dependence](#hardware-dependence).

Constant time and hardening were not goals of this measurement and were not checked. Nothing was tuned for this run.

## Verification time

Method (run): 64 keys per scheme, each signing one random 32-byte message (the size of a transaction body hash); one vectors file served both implementations (3.3 MB, not published; `pricebench gen` makes a new one). In each process: 30 seconds of warm-up, then 40 rounds. Each round takes every (scheme, mode) once, in an order rotated every round, and times one sample of k whole passes over the scheme's 64 vectors, k fixed in warm-up targeting 20 ms, with a minimum of one full pass. Every call must verify. A process's figure is the median of its 40 samples; Go and JVM processes alternated, 7 of each on machine A and 5 on machine B. **verify** is the call the witness rule makes; **witness** is the rule's whole check of one witness: both objects' kind checks, the verification and the Blake2b-224 key hash.

Machine A, µs per witness, median over 7 processes [least and greatest process]; ratio to the same process's Ed25519 (run; `timing-summary.tsv`):

| Scheme | Dingo, verify | Dingo, witness | Scarab, verify | Scarab, witness |
|---|---:|---:|---:|---:|
| Ed25519 | 48.5 [47.9–50.1]; 1.000 | 49.2 [47.6–50.0]; 1.000 | 111.0 [108.9–120.8]; 1.000 | 110.5 [109.0–122.0]; 1.000 |
| Ed25519, Go's crypto/ed25519 | 38.6 [37.4–39.7]; 0.785 | 38.5 [37.3–39.0]; 0.783 |  |  |
| ML-DSA-44 | 85.7 [84.3–89.4]; 1.771 | 87.8 [85.0–90.6]; 1.792 | 73.5 [71.9–81.7]; 0.662 | 76.6 [75.2–85.0]; 0.687 |
| ML-DSA-65 | 135.8 [133.7–139.6]; 2.795 | 137.0 [136.4–139.4]; 2.801 | 115.6 [114.5–128.0]; 1.044 | 121.6 [116.9–130.1]; 1.080 |
| ML-DSA-87 | 219.1 [213.4–222.3]; 4.481 | 222.7 [218.6–227.7]; 4.548 | 186.9 [180.6–204.3]; 1.693 | 193.0 [190.7–212.3]; 1.752 |
| SLH-DSA-SHA2-128s | 241.4 [236.7–245.3]; 4.983 | 240.3 [236.9–244.6]; 4.950 | 558.3 [548.4–631.1]; 5.046 | 554.3 [545.5–639.8]; 5.009 |
| FN-DSA-512 | 31.0 [29.9–31.4]; 0.630 | 31.6 [31.1–32.1]; 0.649 | 35.9 [34.3–39.5]; 0.324 | 37.7 [36.6–41.1]; 0.340 |

Machine B, the same, over 5 processes (run):

| Scheme | Dingo, verify | Dingo, witness | Scarab, verify | Scarab, witness |
|---|---:|---:|---:|---:|
| Ed25519 | 89.1 [88.0–89.4]; 1.000 | 89.4 [88.3–89.7]; 1.000 | 183.0 [180.2–184.4]; 1.000 | 184.3 [182.4–185.9]; 1.000 |
| Ed25519, Go's crypto/ed25519 | 69.1 [68.4–69.5]; 0.776 | 69.8 [68.5–70.0]; 0.781 |  |  |
| ML-DSA-44 | 145.8 [144.8–147.0]; 1.636 | 147.9 [146.4–148.9]; 1.664 | 119.7 [116.7–120.6]; 0.654 | 125.3 [123.3–128.3]; 0.680 |
| ML-DSA-65 | 229.2 [226.6–230.6]; 2.576 | 231.9 [230.4–232.1]; 2.597 | 190.7 [187.5–191.8]; 1.041 | 197.3 [194.7–202.0]; 1.070 |
| ML-DSA-87 | 370.2 [366.9–372.5]; 4.156 | 374.6 [369.4–375.0]; 4.192 | 308.3 [304.9–314.2]; 1.692 | 317.0 [315.1–325.0]; 1.734 |
| SLH-DSA-SHA2-128s | 929.4 [919.1–946.0]; 10.537 | 939.5 [923.4–944.0]; 10.509 | 1001.8 [982.8–1035.4]; 5.454 | 1000.4 [976.2–1035.1]; 5.427 |
| FN-DSA-512 | 48.1 [47.9–48.5]; 0.544 | 49.4 [49.3–50.0]; 0.555 | 56.7 [56.3–57.2]; 0.310 | 60.2 [60.1–60.9]; 0.329 |

On machine B, Scarab's Ed25519 takes 2.05 times as long as Dingo's, and SLH-DSA 10.5 times Ed25519 in Dingo against 5.5 times in Scarab. Bouncy Castle's SLH-DSA hashes with Bouncy Castle's own `SHA256Digest`, Java code, not the JDK's SHA-256 (read from its class references); that fits its smaller change between the machines, though it was not tested.

## Hardware dependence

The same benchmark ran on two more machines of ours, C and D, and on GitHub-hosted runners on 2026-12-30, to show how far the times depend on the hardware (run). Each row below is one of our machines, or one runner label and processor model: GitHub chooses the processor, and the jobs of one label landed on different models.

- **Runners.** `.github/workflows/pq-witness-bench.yml`, at commit 32db752, requested four jobs on each of `ubuntu-24.04` (x86-64), `ubuntu-24.04-arm`, `macos-15` (Apple silicon) and `windows-2025`. One job compiled Scarab's ledger module and its dependencies at 32db752 (the crypto and codec sources and the witness rule as at e519af4bb); each bench job then built `pricebench` with Go 1.27.4, made its own vectors (64 keys per scheme, as above) and ran its processes one at a time (`bench/runner-job.sh`). Four jobs completed on each Linux label and on Windows, and three on macOS, all on Apple M1 (Virtual): GitHub cancelled two macOS jobs while they waited for a runner ("not acquired by Runner of type hosted", with a notice of capacity constraints on macOS arm64); one of them completed when re-run, the other was cancelled again. Each completed job ran three default Go and three JVM processes, and on Linux and macOS also three Go processes with Go's SHA-256 instructions turned off (below); on Windows only the short SHA-256 probe ran with that option set. Warm-up, rounds and sample target were as above. The JDK there was Azul Zulu 25.0.5.1 from setup-java, not the Temurin 25.0.4.1 of our machines. The runtimes were configured for two processors (`GOMAXPROCS=2`, `-XX:ActiveProcessorCount=2`) on a virtual machine of 3 or 4 logical CPUs; that sets what each runtime uses and enforces no quota, unlike the containers on our machines.
- **Our machines.** C ran five processes of each kind, the Go SHA-off one included, in containers with 2 CPUs and 2 GB, as A and B did (`bench/runbench.sh`), with other work running on it. D, an AMD Ryzen 5 9600X machine running Linux (Ubuntu 26.04) on bare metal, ran five processes of each kind the same way, each at niceness 10 (`NICE=10`), with other services running on it: its load average, read before each process, was 0.0 at the start and rose to 1.1, with one benchmark process running at a time. B ran again the same way, the Go SHA-off processes included, after about an hour of waiting for a quieter moment in which the one-minute load average, read every minute, stayed between 4.0 and 5.3. B's load average was 4.5–6.3 during the repeat, compared with 5.6–8.0 during the first run. Its default verify-mode medians were within 2.5% of the first run's, and B's rows below take the two runs as two jobs. C, D and all the runners have SHA-256 instructions; B has none. A's row is the run above.
- **Extensions** are those the timed code can use, as the CPU reports them to Go (`pricebench cpuinfo`): on x86-64 the SHA extensions, AVX2 and AVX-512F, with SHA512 where present; on Arm the SHA2, SHA512 and SHA3 instructions and Advanced SIMD. A's were read from `/proc/cpuinfo`. The last column is Go's time for one SHA-256 of 64 bytes by default, and in parentheses with the option that turns its SHA-256 instructions off set (Go on Windows ignores it).

| Platform | Processor, as reported | Logical CPUs | Extensions | OS; machine, as its firmware names it | Jobs; default Go + JVM processes | Load average | Go SHA-256 of 64 B, ns: default (option set) |
|---|---|---:|---|---|---|---|---|
| A | Intel(R) Core(TM) Ultra 5 135H | 18 | SHA AVX2 | Linux under WSL2, in Docker; WSL2 (Hyper-V) | 1; 7 + 7 | 0.4–2.0 | not measured |
| B | Intel(R) Core(TM) i7-10875H CPU @ 2.30GHz | 16 | AVX2 | Linux (Fedora), in Docker; none | 2; 10 + 10 | 5.6–8.0; 4.5–6.3 | 457 (421) |
| C | Intel(R) Core(TM) Ultra 9 285K | 24 | SHA SHA512 AVX2 | Linux under WSL2, in Docker; WSL2 (Hyper-V) | 1; 5 + 5 | 4.3–9.9 | 67 (216) |
| D | AMD Ryzen 5 9600X 6-Core Processor | 12 | SHA AVX2 AVX-512F | Linux (Ubuntu 26.04), in Docker; none | 1; 5 + 5 | 0.0–1.1 | 90 (178) |
| ubuntu-24.04 | AMD EPYC 7763 64-Core Processor | 4 | SHA AVX2 | Ubuntu 24.04.5 LTS; Microsoft Corporation Virtual Machine | 1; 3 + 3 | 1.0–1.6 | 133 (361) |
| ubuntu-24.04 | AMD EPYC 9V74 80-Core Processor | 4 | SHA AVX2 AVX-512F | Ubuntu 24.04.5 LTS; Microsoft Corporation Virtual Machine | 2; 6 + 6 | 1.1–2.6 | 118 (310–312) |
| ubuntu-24.04 | Intel(R) Xeon(R) 6975P-C | 4 | SHA AVX2 AVX-512F | Ubuntu 24.04.5 LTS; Amazon EC2 m8id.xlarge | 1; 3 + 3 | 1.0–1.6 | 109 (298) |
| ubuntu-24.04-arm | Neoverse-N2 | 4 | SHA2 SHA512 SHA3 ASIMD | Ubuntu 24.04.5 LTS; Microsoft Corporation Virtual Machine | 2; 6 + 6 | 1.1–2.0 | 98 (537–538) |
| ubuntu-24.04-arm | Neoverse-V3 | 4 | SHA2 SHA512 SHA3 ASIMD | Ubuntu 24.04.5 LTS; Microsoft Corporation Virtual Machine | 2; 6 + 6 | 1.0–1.5 | 96 (416–417) |
| macos-15 | Apple M1 (Virtual) | 3 | SHA2 SHA512 SHA3 ASIMD | macOS 15.8.3 (24H241); VirtualMac2,1, hypervisor present | 3; 9 + 9 | 7.1–37.2 | 81–122 (457–678) |
| windows-2025 | AMD EPYC 7763 64-Core Processor | 4 | SHA AVX2 | Microsoft Windows Server 2025 Datacenter 10.0.26100; Microsoft Corporation Virtual Machine | 2; 6 + 6 | not read | 146–151 (143–144) |
| windows-2025 | AMD EPYC 9V74 80-Core Processor | 4 | SHA AVX2 AVX-512F | Microsoft Windows Server 2025 Datacenter 10.0.26100; Microsoft Corporation Virtual Machine | 1; 3 + 3 | not read | 120 (118) |
| windows-2025 | INTEL(R) XEON(R) PLATINUM 8573C | 4 | SHA AVX2 AVX-512F | Microsoft Windows Server 2025 Datacenter 10.0.26100; Microsoft Corporation Virtual Machine | 1; 3 + 3 | not read | 139 (141) |

Dingo's verify time, µs: the median over jobs of each job's median over its processes [least and greatest job, where there are two or more]; then the median ratio to the same process's Ed25519 (run; `hardware-summary.tsv`):

| Platform | Processor | Jobs | Ed25519 | ML-DSA-44 | ML-DSA-65 | ML-DSA-87 | SLH-DSA-SHA2-128s | FN-DSA-512 |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| A | Intel(R) Core(TM) Ultra 5 135H | 1 | 48.5; 1.00 | 85.7; 1.77 | 135.8; 2.80 | 219.1; 4.48 | 241.4; 4.98 | 31.0; 0.63 |
| B | Intel(R) Core(TM) i7-10875H CPU @ 2.30GHz | 2 | 89.7 [89.1–90.3]; 1.00 | 146.9 [145.8–147.9]; 1.64 | 231.5 [229.2–233.7]; 2.59 | 373.2 [370.2–376.1]; 4.17 | 937.0 [929.4–944.5]; 10.52 | 48.4 [48.1–48.7]; 0.54 |
| C | Intel(R) Core(TM) Ultra 9 285K | 1 | 41.3; 1.00 | 71.0; 1.72 | 111.3; 2.70 | 176.6; 4.28 | 167.3; 4.05 | 24.0; 0.58 |
| D | AMD Ryzen 5 9600X 6-Core Processor | 1 | 35.1; 1.00 | 71.3; 2.03 | 113.5; 3.23 | 184.6; 5.25 | 189.7; 5.40 | 23.7; 0.67 |
| ubuntu-24.04 | AMD EPYC 7763 64-Core Processor | 1 | 79.8; 1.00 | 135.8; 1.70 | 214.7; 2.69 | 346.3; 4.34 | 327.0; 4.09 | 47.2; 0.59 |
| ubuntu-24.04 | AMD EPYC 9V74 80-Core Processor | 2 | 66.8 [66.8–66.8]; 1.00 | 116.2 [116.1–116.2]; 1.74 | 182.6 [182.6–182.6]; 2.74 | 292.8 [292.8–292.8]; 4.39 | 284.7 [284.6–284.8]; 4.26 | 39.3 [39.3–39.4]; 0.59 |
| ubuntu-24.04 | Intel(R) Xeon(R) 6975P-C | 1 | 51.6; 1.00 | 90.9; 1.77 | 142.9; 2.78 | 230.5; 4.47 | 259.3; 5.03 | 31.9; 0.62 |
| ubuntu-24.04-arm | Neoverse-N2 | 2 | 67.2 [67.2–67.3]; 1.00 | 108.0 [107.8–108.2]; 1.61 | 170.9 [170.6–171.1]; 2.54 | 275.3 [275.1–275.6]; 4.10 | 271.0 [270.6–271.3]; 4.03 | 33.4 [33.3–33.4]; 0.50 |
| ubuntu-24.04-arm | Neoverse-V3 | 2 | 61.6 [61.6–61.6]; 1.00 | 77.6 [77.5–77.6]; 1.26 | 122.2 [122.1–122.3]; 1.98 | 197.8 [197.6–197.9]; 3.21 | 221.3 [220.7–221.9]; 3.59 | 26.9 [26.8–27.0]; 0.44 |
| macos-15 | Apple M1 (Virtual) | 3 | 68.9 [68.3–79.7]; 1.00 | 90.4 [87.9–104.1]; 1.30 | 140.9 [137.7–163.2]; 2.05 | 222.1 [214.4–266.9]; 3.19 | 202.8 [191.1–222.8]; 2.80 | 32.3 [31.9–35.8]; 0.46 |
| windows-2025 | AMD EPYC 7763 64-Core Processor | 2 | 81.4 [81.3–81.4]; 1.00 | 138.3 [138.3–138.3]; 1.70 | 217.6 [217.3–218.0]; 2.67 | 350.6 [350.4–350.8]; 4.31 | 330.0 [329.4–330.5]; 4.06 | 49.7 [49.5–49.8]; 0.61 |
| windows-2025 | AMD EPYC 9V74 80-Core Processor | 1 | 68.0; 1.00 | 117.9; 1.72 | 186.7; 2.74 | 297.5; 4.39 | 288.5; 4.24 | 40.0; 0.59 |
| windows-2025 | INTEL(R) XEON(R) PLATINUM 8573C | 1 | 66.8; 1.00 | 118.5; 1.76 | 184.5; 2.76 | 299.9; 4.51 | 329.9; 4.94 | 41.7; 0.62 |

Scarab's, the same (run):

| Platform | Processor | Jobs | Ed25519 | ML-DSA-44 | ML-DSA-65 | ML-DSA-87 | SLH-DSA-SHA2-128s | FN-DSA-512 |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| A | Intel(R) Core(TM) Ultra 5 135H | 1 | 111.0; 1.00 | 73.5; 0.66 | 115.6; 1.04 | 186.9; 1.69 | 558.3; 5.05 | 35.9; 0.32 |
| B | Intel(R) Core(TM) i7-10875H CPU @ 2.30GHz | 2 | 184.3 [183.0–185.5]; 1.00 | 120.9 [119.7–122.1]; 0.66 | 192.1 [190.7–193.4]; 1.04 | 311.2 [308.3–314.0]; 1.69 | 1014.2 [1001.8–1026.7]; 5.48 | 57.3 [56.7–57.9]; 0.31 |
| C | Intel(R) Core(TM) Ultra 9 285K | 1 | 82.0; 1.00 | 64.1; 0.77 | 100.9; 1.23 | 167.6; 1.97 | 446.8; 5.30 | 32.6; 0.38 |
| D | AMD Ryzen 5 9600X 6-Core Processor | 1 | 80.0; 1.00 | 52.4; 0.65 | 83.8; 1.05 | 138.1; 1.73 | 411.0; 5.14 | 25.9; 0.32 |
| ubuntu-24.04 | AMD EPYC 7763 64-Core Processor | 1 | 169.2; 1.00 | 114.7; 0.68 | 183.0; 1.08 | 299.5; 1.77 | 937.1; 5.54 | 53.0; 0.31 |
| ubuntu-24.04 | AMD EPYC 9V74 80-Core Processor | 2 | 149.7 [149.7–149.8]; 1.00 | 93.8 [93.5–94.1]; 0.63 | 150.6 [150.3–151.0]; 1.01 | 248.0 [247.7–248.3]; 1.66 | 743.6 [742.4–744.9]; 4.97 | 45.2 [45.0–45.4]; 0.30 |
| ubuntu-24.04 | Intel(R) Xeon(R) 6975P-C | 1 | 120.6; 1.00 | 74.2; 0.62 | 117.7; 0.98 | 191.8; 1.59 | 590.3; 4.90 | 35.4; 0.29 |
| ubuntu-24.04-arm | Neoverse-N2 | 2 | 110.8 [110.7–110.8]; 1.00 | 81.2 [80.8–81.5]; 0.73 | 130.3 [129.8–130.7]; 1.18 | 211.8 [211.0–212.7]; 1.91 | 761.1 [743.2–778.9]; 6.88 | 44.7 [44.7–44.7]; 0.40 |
| ubuntu-24.04-arm | Neoverse-V3 | 2 | 81.5 [81.4–81.6]; 1.00 | 61.8 [61.3–62.3]; 0.76 | 97.9 [97.2–98.6]; 1.20 | 157.5 [156.3–158.8]; 1.93 | 579.6 [578.5–580.7]; 7.11 | 33.5 [33.3–33.6]; 0.41 |
| macos-15 | Apple M1 (Virtual) | 3 | 129.2 [124.6–146.7]; 1.00 | 77.7 [76.3–104.8]; 0.62 | 123.2 [116.7–162.7]; 0.96 | 199.5 [190.0–268.8]; 1.54 | 775.4 [754.2–877.5]; 5.99 | 44.5 [42.5–57.4]; 0.35 |
| windows-2025 | AMD EPYC 7763 64-Core Processor | 2 | 168.3 [167.8–168.8]; 1.00 | 115.8 [115.4–116.2]; 0.69 | 185.1 [184.5–185.6]; 1.10 | 302.5 [301.5–303.4]; 1.80 | 1019.5 [1018.6–1020.5]; 6.06 | 53.2 [53.2–53.2]; 0.32 |
| windows-2025 | AMD EPYC 9V74 80-Core Processor | 1 | 148.5; 1.00 | 95.1; 0.64 | 152.1; 1.02 | 250.8; 1.69 | 811.4; 5.46 | 45.5; 0.31 |
| windows-2025 | INTEL(R) XEON(R) PLATINUM 8573C | 1 | 155.7; 1.00 | 94.9; 0.61 | 150.2; 0.96 | 245.4; 1.58 | 768.4; 4.93 | 47.2; 0.30 |

Lovelace per µs of verification, Dingo / Scarab, from the median times (computed). At a fixed witness fee, lovelace per µs is inversely proportional to verification time:

| Platform | Processor | Ed25519 | ML-DSA-44 | ML-DSA-65 | ML-DSA-87 | SLH-DSA-SHA2-128s | FN-DSA-512 |
|---|---|---:|---:|---:|---:|---:|---:|
| A | Intel(R) Core(TM) Ultra 5 135H | 92 / 40 | 1,923 / 2,243 | 1,710 / 2,008 | 1,453 / 1,703 | 1,440 / 623 | 2,243 / 1,934 |
| B | Intel(R) Core(TM) i7-10875H CPU @ 2.30GHz | 50 / 24 | 1,123 / 1,364 | 1,003 / 1,209 | 853 / 1,023 | 371 / 343 | 1,434 / 1,212 |
| C | Intel(R) Core(TM) Ultra 9 285K | 108 / 54 | 2,321 / 2,574 | 2,085 / 2,300 | 1,802 / 1,900 | 2,078 / 778 | 2,897 / 2,132 |
| D | AMD Ryzen 5 9600X 6-Core Processor | 127 / 56 | 2,311 / 3,149 | 2,045 / 2,769 | 1,725 / 2,305 | 1,833 / 846 | 2,934 / 2,682 |
| ubuntu-24.04 | AMD EPYC 7763 64-Core Processor | 56 / 26 | 1,214 / 1,437 | 1,081 / 1,269 | 919 / 1,063 | 1,063 / 371 | 1,472 / 1,311 |
| ubuntu-24.04 | AMD EPYC 9V74 80-Core Processor | 67 / 30 | 1,419 / 1,757 | 1,271 / 1,541 | 1,087 / 1,283 | 1,221 / 468 | 1,766 / 1,536 |
| ubuntu-24.04 | Intel(R) Xeon(R) 6975P-C | 86 / 37 | 1,813 / 2,221 | 1,624 / 1,973 | 1,381 / 1,659 | 1,341 / 589 | 2,180 / 1,959 |
| ubuntu-24.04-arm | Neoverse-N2 | 66 / 40 | 1,526 / 2,031 | 1,359 / 1,782 | 1,156 / 1,503 | 1,283 / 457 | 2,080 / 1,553 |
| ubuntu-24.04-arm | Neoverse-V3 | 72 / 55 | 2,125 / 2,668 | 1,899 / 2,371 | 1,609 / 2,021 | 1,571 / 600 | 2,583 / 2,075 |
| macos-15 | Apple M1 (Virtual) | 65 / 34 | 1,824 / 2,122 | 1,647 / 1,884 | 1,433 / 1,595 | 1,714 / 448 | 2,148 / 1,559 |
| windows-2025 | AMD EPYC 7763 64-Core Processor | 55 / 26 | 1,192 / 1,424 | 1,067 / 1,254 | 908 / 1,052 | 1,054 / 341 | 1,398 / 1,305 |
| windows-2025 | AMD EPYC 9V74 80-Core Processor | 65 / 30 | 1,399 / 1,734 | 1,244 / 1,526 | 1,070 / 1,269 | 1,205 / 428 | 1,734 / 1,525 |
| windows-2025 | INTEL(R) XEON(R) PLATINUM 8573C | 67 / 29 | 1,391 / 1,737 | 1,258 / 1,546 | 1,061 / 1,297 | 1,054 / 452 | 1,663 / 1,471 |

Across all the rows above, least to greatest (computed): the verify time, its ratio to Ed25519, lovelace per µs, and that as a multiple of Ed25519's:

| Scheme | Dingo µs | × Ed25519 | Lovelace per µs | × Ed25519's | Scarab µs | × Ed25519 | Lovelace per µs | × Ed25519's |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| Ed25519 | 35.1–89.7 | 1.00 | 50–127 | 1.0 | 80.0–184.3 | 1.00 | 24–56 | 1.0 |
| ML-DSA-44 | 71.0–146.9 | 1.26–2.03 | 1,123–2,321 | 18.3–29.5 | 52.4–120.9 | 0.61–0.77 | 1,364–3,149 | 48.3–60.9 |
| ML-DSA-65 | 111.3–231.5 | 1.98–3.23 | 1,003–2,085 | 16.2–26.3 | 83.8–192.1 | 0.96–1.23 | 1,209–2,769 | 42.5–54.3 |
| ML-DSA-87 | 176.6–373.2 | 3.19–5.25 | 853–1,802 | 13.6–22.5 | 138.1–311.2 | 1.54–1.97 | 1,023–2,305 | 36.4–46.5 |
| SLH-DSA-SHA2-128s | 167.3–937.0 | 2.80–10.52 | 371–2,078 | 7.4–27.9 | 411.0–1019.5 | 4.90–7.11 | 341–846 | 11.0–16.0 |
| FN-DSA-512 | 23.7–49.7 | 0.44–0.67 | 1,398–2,934 | 23.2–35.8 | 25.9–57.3 | 0.29–0.41 | 1,212–2,682 | 38.1–53.2 |

Go's SHA-256 instructions turned off (`GODEBUG=cpu.sha=off` on x86-64, `cpu.sha2=off` on Arm; Go's `internal/cpu` options, which its SHA-256 consults before using the instructions). Medians over the jobs that ran Go both ways (on B, only its second run), so that each side of a row comes from the same jobs (run):

| Platform | Processor | Jobs | Go SHA-256 of 64 B, ns: on / off | Dingo SLH-DSA µs: on / off | Off over on | SLH-DSA × Ed25519: on / off | Largest change in any other scheme |
|---|---|---:|---:|---:|---:|---:|---:|
| B | Intel(R) Core(TM) i7-10875H CPU @ 2.30GHz | 1 | 457 / 421 | 944.5 / 948.9 | 1.00 | 10.50 / 10.44 | 0.9% |
| C | Intel(R) Core(TM) Ultra 9 285K | 1 | 67 / 216 | 167.3 / 452.5 | 2.70 | 4.05 / 11.25 | 2.5% |
| D | AMD Ryzen 5 9600X 6-Core Processor | 1 | 90 / 178 | 189.7 / 387.2 | 2.04 | 5.40 / 11.02 | 0.1% |
| ubuntu-24.04 | AMD EPYC 7763 64-Core Processor | 1 | 133 / 361 | 327.0 / 819.4 | 2.51 | 4.09 / 10.26 | 0.2% |
| ubuntu-24.04 | AMD EPYC 9V74 80-Core Processor | 2 | 118 / 311 | 284.7 / 696.1 | 2.45 | 4.26 / 10.42 | 0.0% |
| ubuntu-24.04 | Intel(R) Xeon(R) 6975P-C | 1 | 109 / 298 | 259.3 / 648.4 | 2.50 | 5.03 / 12.58 | 0.5% |
| ubuntu-24.04-arm | Neoverse-N2 | 2 | 98 / 537 | 271.0 / 1193.8 | 4.41 | 4.03 / 17.75 | 0.1% |
| ubuntu-24.04-arm | Neoverse-V3 | 2 | 96 / 417 | 221.3 / 927.5 | 4.19 | 3.59 / 15.06 | 0.1% |
| macos-15 | Apple M1 (Virtual) | 3 | 87 / 521 | 202.8 / 1168.6 | 5.76 | 2.80 / 17.47 | 2.0% |

What the data supports:
- **The times depend on the processor model, and a runner label does not fix the model (run).** The four `ubuntu-24.04` jobs ran on three models, the four `windows-2025` jobs on three and the `ubuntu-24.04-arm` jobs on two. Between the jobs of one label, one scheme's verify time differed by up to 1.55 times in Dingo and 1.59 times in Scarab (`ubuntu-24.04`). On the Linux and Windows runners, jobs on the same model agreed within 0.7% in Dingo and 4.8% in Scarab. The macOS virtual machines (3 logical CPUs, load averages of 7 to 37) were noisier: one of their three jobs was up to 24.5% (Dingo) and 41.4% (Scarab) slower than another. Across all rows, each scheme's verification took 2.1 to 2.6 times as long on the slowest platform as on the fastest, except Dingo's SLH-DSA, 5.6 times (machine B, next points).
- **The ratios to Ed25519 vary less than the times, but they vary (run).** Dingo's ML-DSA-44 took 1.26 (Neoverse-V3) to 2.03 (D) times Ed25519 and Scarab's 0.61 to 0.77. Dingo's SLH-DSA took 2.80 (the Apple M1 virtual machines) to 10.52 (B) times, Scarab's 4.90 to 7.11. Scarab's highest SLH-DSA ratios were on the Arm processors. Dingo's lowest ML-DSA ratios were on Neoverse-V3 and Apple M1, and its highest on D, whose Ed25519 verification was the fastest here (35.1 µs). These are observed associations; their causes were not tested.
- **Go's SLH-DSA and the SHA extensions, tested by turning the instructions off (run).** On the processors that have SHA-256 instructions, turning off Go's use of them made one SHA-256 of 64 bytes 2.0 to 6.0 times slower, Dingo's SLH-DSA verification 2.04 to 5.76 times slower and its ratio to Ed25519 rise from 2.80–5.40 to 10.26–17.75. Among the other schemes, the largest change in a platform/model verify-time median was 2.5% (Ed25519 hashes with SHA-512, ML-DSA and FN-DSA with SHAKE). Disabling Go's SHA instructions on the tested SHA-capable x86-64 systems raised SLH-DSA to 10.26–12.58× Ed25519, a range containing B's 10.52×. On B, which lacks those instructions, setting the option changed the matched job's median by 0.47%. This supports SHA-256 without the instructions as the cause of Dingo's SLH-DSA outlier on B, without showing that the whole difference between machines comes from that one feature. On the Arm processors the instructions matter more (4.19 to 5.76 times against 2.04 to 2.70 on x86-64). Go applies these options only where it reads `GODEBUG` before start-up, which on Windows it does not (Go 1.27.4 `src/runtime/proc.go`, `getGodebugEarly`, read): there the SHA-256 time was the same with the option set (the last column of the first table), so no SHA-off processes ran on Windows.
- **Scarab's SLH-DSA: association only (read, run).** Bouncy Castle's SLH-DSA hashes with Bouncy Castle's own `SHA256Digest`, Java code (read from its class references). Its ratio to Ed25519 was 5.05 on A, with SHA extensions, and 5.48 on B, without; nothing was turned off in the JVM, so the small difference is not shown to come from the instructions.
- **The fee per µs follows the machine, and the post-quantum multiples of Ed25519's stay large (computed).** A witness's fee is fixed, so its lovelace per µs falls as its verification slows: from 341 (Scarab's SLH-DSA, `windows-2025` on AMD EPYC 7763) to 3,149 (Scarab's ML-DSA-44 on D) across the post-quantum rows. As multiples of Ed25519's on the same platform, each post-quantum witness paid 7.4 (Dingo's SLH-DSA on B) to 35.8 times in Dingo and 11.0 to 60.9 times in Scarab: at least 7.4 times Ed25519's fee per µs on every platform here.

## Witness bytes and fees

Read from the transactions (`witness-fees.tsv`). quantum-dingo's parameters, read from a follower node at 23:51Z on 2026-12-29: minFeeA 44, minFeeB 155,381, maxTxSize 65,536, priceSteps 721/10^7, priceMem 577/10^4, max transaction units 16.5M memory and 10B steps.

| Scheme | Key object | Signature object | Witness | Witness fee | Payment on quantum-dingo: size, fee |
|---|---:|---:|---:|---:|---|
| Ed25519 | 32 | 64 | 101 | 4,444 | none (computed) |
| ML-DSA-44 | 1,316 | 2,424 | 3,747 | 164,868 | 3,911 B, 327,465 |
| ML-DSA-65 | 1,956 | 3,313 | 5,276 | 232,144 | 5,440 B, 394,741 |
| ML-DSA-87 | 2,596 | 4,631 | 7,234 | 318,296 | 7,398 B, 480,893 |
| SLH-DSA-SHA2-128s | 36 | 7,860 | 7,902 | 347,688 | 8,066 B, 510,285 |
| FN-DSA-512 | 901 | 670 | 1,578 | 69,432 | 1,742 B, 232,029 |

- Every transaction here, on the local network and on quantum-dingo, paid exactly 44 × size + 155,381, its minimum (computed by `recompute.py`). Each payment holds 164 ledger bytes outside its witness item, so the item is 90.6% (FN-DSA-512) to 98.0% (SLH-DSA) of the payment's size and 30% to 68% of its fee. Relative to an empty witness map, the first item also adds five bytes of framing (220 lovelace): the vkey-witness key, tag 258 and the array header.
- A second witness on a transaction adds its item and nothing else unless the array header grows; the five framing bytes are paid once per transaction.
- **Size** is the ledger's fee size, `sizeTxF`. Each file in `transactions/` is one byte longer: the wire encoding also holds the validity flag.

## The join and the script comparator

`joined.tsv` (computed) holds, per machine, implementation and scheme: the verify time, its ratio to Ed25519, the witness fee, lovelace per µs, that as a multiple of Ed25519's, and as a multiple of the script CPU price. On machine B, where the times are longer, the lovelace per µs is lower; its multiples of Ed25519's are 7.4 to 28.7 in Dingo (SLH-DSA lowest) and 14.3 to 56.7 in Scarab.

The script comparator rests on the step's definition (read, plutus 1.71.0.0): `plutus-core/plutus-core/src/PlutusCore/Evaluation/Machine/ExMemory.hs:112-114`, "Counts CPU units in picoseconds", and `doc/cost-model-overview/cost-model-overview.tex:79-81`, "one ExCPU unit is notionally equivalent to one picosecond of CPU time on a dedicated benchmarking machine". The builtin's cost is from quantum-dingo's PlutusV3 cost model (`verifyEd25519Signature`: intercept 53,384,111, slope 14,333 per word of the message, 4 words for 32 bytes). Our machines are not the benchmarking machine, so a multiple of the script price compares measured µs with notional ones: it shows the order of the gap, not a calibration. By that measure, on machine A the native Ed25519 witness pays 1.3 (Dingo) or 0.6 (Scarab) times the script CPU price, and each PQ witness 20.0 to 31.1 (Dingo) or 8.6 to 31.1 (Scarab) times it.

## In-script verifiers, for contrast

Three earlier reports verified PQ signatures inside Plutus V3 scripts on quantum-dingo. From their published units (`measurements/in-script.tsv`; `in-script-join.tsv`, computed), with notional µs = steps / 10^6. The table prices units used. Priced at declared units, execution was about 6%, 5% and 3% higher, respectively; the spends paid for their declared units:

| Spend (report) | Memory / steps used | Notional µs | Step fee + memory fee | Execution lovelace per notional µs | At declared units | Transaction size, fee |
|---|---:|---:|---:|---:|---:|---|
| SLH-DSA-SHA2-128s, IOG's vault script in the transaction ([2026-12-23](../2026-12-23-pq-guard-migration/README.md)) | 8,425,651 / 3,685,661,755 | 3,685.7 | 265,736 + 486,160 | 204.0 | 796,898 (+6%) | 14,690 B, 1,600,640 |
| ML-DSA-44, split vault spend after the key's registration ([2026-12-25](../2026-12-25-pq-mldsa-split/README.md)) | 5,815,286 / 3,795,852,664 | 3,795.9 | 273,681 + 335,542 | 160.5 | 640,370 (+5%) | 6,590 B, 1,202,476 |
| FN-DSA-512 vault spend, script by reference ([2026-12-28](../2026-12-28-pq-fndsa-plutus/README.md)) | 12,889,083 / 7,975,159,735 | 7,975.2 | 575,009 + 743,700 | 165.4 | 1,358,630 (+3%) | 4,750 B, 1,937,711 |

The script's execution is priced at 160 to 204 lovelace per notional µs once memory is counted, against the 72.1 for CPU alone. The native witnesses' 620 to 2,240 lovelace per measured µs on machine A (347 to 1,443 on machine B) are not on the same scale: notional µs are the cost model's, measured µs ours. In each spend the script's execution is about half the fee or more. Total fees also include the linear fee (which covers the ML-DSA-44 key witness that gives the collateral), the reference-script charge for the two vaults, and a builder margin of 2,000 or 2,001 lovelace (`in-script-join.tsv` gives each part).

## Local network

Five nodes (three Dingo, two Scarab) with quantum-dingo's protocol parameters, k = 5, 600-slot epochs (run; `measurements/lab-transactions.tsv`). Two independent sets of five fresh keys each ran the public sequence: a funding transaction, then one payment per scheme. Set A's six transactions were submitted to a Dingo pool, set B's to the Scarab pool. All twelve were accepted, paid their minimum, and after a two-minute follow were in blocks held by all five nodes. So each implementation admitted every scheme at submission. The Scarab pool forged two of the blocks (set A's FN-DSA-512 payment and set B's ML-DSA-87 one) and the Dingo pools the other ten: the Scarab nodes validated Dingo blocks holding every scheme, and the Dingo nodes the two Scarab blocks besides each other's. At the end the five tips were equal (`measurements/lab-final-tips.tsv`). The Scarab pool logged one rollback of depth 1, from a block at slot 751 to slot 734; the blocks holding the run's transactions are on all five chains. Neither implementation refused a block; the Scarab nodes' only mempool refusals were later copies of transactions they already held (`AllInputsAreSpent`). There was no disagreement to keep off the network.

Before the public run, eight builds the public path must refuse were refused (`measurements/public-path-refusals.tsv`): the public profile on the lab's magic, unpinned keys, a changed or unpinned spec, the rehearsal profile on magic 165, a second funding of keys that hold outputs, a payment without its funding transaction, and a payment from a key whose funding output was spent.

## On quantum-dingo

Between 00:07Z and 00:24Z on 2026-12-30, six valid transactions ran on quantum-dingo, each submitted once through a Dingo follower node (`transactions/`, `measurements/public-transactions.tsv`). Step 1 paid 5 ada from the test wallet, an ML-DSA-44 key, to each of five new keys, one per scheme. In each later step one of those keys paid 2 ada back to the wallet and its change to itself; its witness is the transaction's only one. The builder took only specs pinned by their SHA-256 and keys pinned by their hashes.

| Step | Transaction | Size | Fee (lovelace) | Witness | Slot | Block | Issuer (tag) |
|---|---|---:|---:|---|---:|---:|---|
| 1. the wallet pays 5 ada to each of the five keys | `ffb6640ee6fe55c4e940655a12265e531c1ff1df56f896167d59981c59c9feff` | 4,067 B | 334,329 | ML-DSA-44, 3,747 B | 1005064 | 48556 | `96f50359…` (67) |
| 2. the ML-DSA-44 key pays 2 ada to the wallet | `649dcf9fbe9ee361e8b46a1a6ed3a45ef801f1a184fffaa76cf2facf7c3e0c20` | 3,911 B | 327,465 | ML-DSA-44, 3,747 B | 1005253 | 48564 | `614780f0…` (69) |
| 3. the ML-DSA-65 key pays 2 ada to the wallet | `0bfec908526f2377bc22b4c0fad9aa0a49ebd155b17ddde2a030d0397ace5e63` | 5,440 B | 394,741 | ML-DSA-65, 5,276 B | 1005491 | 48580 | `96f50359…` (67) |
| 4. the ML-DSA-87 key pays 2 ada to the wallet | `d687fac45fbda19ddfd3f494f99d39eda6f79ba423efd646b983778c8562e1c7` | 7,398 B | 480,893 | ML-DSA-87, 7,234 B | 1005685 | 48588 | `614780f0…` (69) |
| 5. the SLH-DSA-SHA2-128s key pays 2 ada to the wallet | `a9444e34a35f206c14cc9da869a5832182a43a61b2d79665c9fdca67b4e1daad` | 8,066 B | 510,285 | SLH-DSA-SHA2-128s, 7,902 B | 1005857 | 48597 | `614780f0…` (69) |
| 6. the FN-DSA-512 key pays 2 ada to the wallet | `3248ed8b37f287393dc99f9bbacb0503adb1585a85fc21ae772a66f40fdfa34d` | 1,742 B | 232,029 | FN-DSA-512, 1,578 B | 1006074 | 48602 | `614780f0…` (69) |

- **Fees (computed).** Each transaction paid its minimum, 44 × size + 155,381. The witness sizes are those of the local network's transactions; each public transaction is 24 or 28 B larger, as it pays to the wallet's base address.
- **Before each submission (observed; `measurements/public-guards.tsv`).** The follower was at most 23 slots behind the wall clock at the end of each check, and its tip advanced during it. The network's Scarab pool and a Dingo node were at the same tip, and a Bean node at the same height. Each transaction's inputs were unspent on the follower just before it was sent. No submission was within 35 minutes before or 30 minutes after an epoch boundary, or from 6 minutes before to 1 minute after a slot the network's Scarab pool was scheduled to lead: an operator observation, as the pool's schedule is not published.
- **Follow (observed; `measurements/public-observers.tsv`, keyed by block hash).** Three nodes' logs were followed for two minutes after each inclusion: the network's Scarab pool, a Dingo node and a Bean node. For every block, the Scarab and Dingo nodes logged extending their chains with the block of that hash; the Bean node reported a tip height at or above the block's number, a height and not a hash. None of them logged a rollback or refused a block. The Scarab pool admitted each transaction to its mempool once and refused one or two later copies of each with `AllInputsAreSpent`. At 00:28:43Z the Scarab pool and the Dingo node were at the same tip, slot 1,006,294, and the Bean node at the same height (`measurements/public-final-tips.tsv`).
- **Who forged (operator observation).** None of the blocks was forged by the network's Scarab pool, which was scheduled to lead none of these slots. It validated and extended each of them.
- **Value (read from `transactions/`).** The wallet paid 25 ada and the funding fee, 0.334329 ada, and received 10 ada back; 13.054587 ada remain at the five test keys. The six fees total 2.279742 ada.

## Reproduce

```
python3 recompute.py           # recomputes the tables from measurements/ and transactions/, and compares them with the published TSVs
```

`recompute.py` (Python 3.10+, standard library only) takes each process's median from `measurements/timing-samples.tsv` (and, for the hardware section, from `measurements/hardware-processes.tsv`), re-reads each public transaction's size, fee and witness from its CBOR, checks every fee against minFeeA × size + minFeeB, and rebuilds `timing-summary.tsv`, `witness-fees.tsv`, `joined.tsv`, `in-script-join.tsv`, `hardware-summary.tsv` and the README's tables from the raw rows, rounding each figure once where it is shown; it exits non-zero on any difference (run). `--markdown` prints the README's tables. The timing programs are in `bench/`: `pricebench` builds with Go 1.27.4 from its `go.mod` and `go.sum`; `ScarabVerifyBench.java` runs as a single-file Java program on Scarab's compiled classes and their dependencies, with Scarab's JVM flags. `bench/runbench.sh` runs both on one of our machines in containers; `bench/runner-job.sh` runs them in one GitHub-hosted runner job, on the classpath `bench/pack-jvm-harness.sh` packs, as `.github/workflows/pq-witness-bench.yml` does on demand. The transaction builder, the keys, the lab's logs, the vectors and the samples behind `hardware-processes.tsv` are not published.

## What this does not show

- **The Haskell node's verifiers.** The times are of two implementations' libraries on four of our machines, all with other work running, and on GitHub-hosted runners. The Haskell node, its libraries and the cost model's benchmarking machine were not run. Another verifier can change the ratios to Ed25519 by a factor of two or more, as the two here do.
- **Broad or steady hardware coverage.** The sampled jobs ran in virtual machines: a job's load average shows only its own machine's work, not its neighbours', and the macOS ones ran at load averages of 7 to 37 on 3 logical CPUs, with jobs up to 41% apart. A runner label does not fix the processor model, and the jobs were few: four completed a label, three on macOS (all on Apple M1 (Virtual)), at most two on any other processor model, each one machine at one time. The runners used Azul Zulu 25.0.5.1 and Scarab's classes as the workflow compiled them at 32db752, our machines Temurin 25.0.4.1 and the e519af4bb build; on the runners the runtimes were configured for two processors by `GOMAXPROCS` and `-XX:ActiveProcessorCount`, which enforce no quota, on our machines a container's CPU quota limited them. Only Go's SHA-256 instructions were turned off; the JVM's use of the extensions, AVX2, AVX-512 and the other Arm extensions were not, and B was the only processor without SHA-256 instructions.
- **Constant-time or hardened verifiers.** Constant time and side-channel resistance were not goals and were not checked; a hardened verifier could be slower.
- **Cold or invalid cases.** Repeated valid vectors establish warmed steady-state timings only. Cold keys and caches, invalid signatures and tail latency were outside the measurement.
- **The whole cost of a witness.** Verification is one part of validating a transaction. Bytes also cost bandwidth, block space and storage on every node, for good; the fee per µs leaves all of that out. Decoding the transaction, the ledger rules and propagation were not timed.
- **Many transactions.** One public transaction per scheme, and on the local network one per scheme through each implementation's pool. The fees are exact; the public runs show that each shape is accepted, not its rate. No batch verification, caching or parallel verification was timed.
- **FIPS 206.** go-fn-dsa v0.3.0 is not an implementation of a published FIPS 206; Scarab's FN-DSA-512 verifies the same signatures (quantum-dingo's algorithm 0xF001). A published standard could differ in its encodings or checks, and so in size and time.
- **A price model.** This report proposes none, and the comparator is not one: the script step price and the byte fee were set for other things.
- **Not reviewed or audited.** Nothing here is audited, and everything ran with test funds.

## Files and provenance

- `measurements/timing-samples.tsv`: every timed sample: machine (A or B), implementation, process, round, scheme, mode, calls in the sample and nanoseconds.
- `timing-summary.tsv`: per machine, implementation, mode and scheme: processes, samples, the median and range of process medians, and the ratio to Ed25519 (median and range).
- `measurements/lab-transactions.tsv`: the twelve local-network transactions: key set, the node submitted to, txid, size, fee and minimum, minFeeA and minFeeB, witness scheme and bytes, key and signature object bytes, inputs, outputs, submission time, slot, block number and hash, issuer prefix and tag, the implementation that forged the block, seconds to the block, and how many of the five chains held it.
- `measurements/public-path-refusals.tsv`: the eight refused builds and the builder's message.
- `transactions/`: the six public transactions as sent, `STEP.cbor`.
- `measurements/public-transactions.tsv`: per public transaction: txid, size, fee and minimum, minFeeA and minFeeB, witness scheme and bytes, key and signature object bytes, inputs, outputs, submission time, slot, block number, hash and time, issuer prefix and tag, seconds to inclusion.
- `measurements/lab-final-tips.tsv`: the five lab nodes' tips at the end.
- `measurements/public-guards.tsv`, `public-observers.tsv` and `public-final-tips.tsv`: the readings before each submission, after each block (keyed by block hash), and at the end.
- `witness-fees.tsv`, `joined.tsv`: the fee per witness and the join (computed).
- `measurements/in-script.tsv`: used and declared units, reference-script bytes, size and fee of three in-script spends as the earlier reports published them; `in-script-join.tsv` (computed): the execution fee at used and at declared units, and the fee's parts.
- `measurements/hardware-processes.tsv`: per process on machines B (second run), C and D and on the runners: platform, job, variant (`sha-off`: Go's SHA-256 instructions turned off), implementation, process, scheme, mode, samples and the median per-call time in ns.
- `measurements/hardware-jobs.tsv`: each job's machine as it saw it: processor as reported, logical CPUs, how the process was limited, extensions, OS, the machine as its firmware names it, Go and Java, load average, the Go SHA-256 time with and without its instructions, start time and JVM processes.
- `hardware-summary.tsv` (computed): per platform and processor, implementation, variant, mode and scheme: jobs, processes, the median and range of job medians, the ratio to Ed25519 (median and range) and lovelace per µs.
- `bench/pricebench/` and `bench/ScarabVerifyBench.java`: the timing programs (ours); `pricebench cpuinfo` (`cpuinfo.go`) prints the processor features as the CPU reports them.
- `bench/runbench.sh`, `bench/runner-job.sh`, `bench/pack-jvm-harness.sh` and `.github/workflows/pq-witness-bench.yml`: how the programs were run (ours).
- `recompute.py`: rebuilds the computed tables (ours).
