// SPDX-License-Identifier: Apache-2.0
// ScarabVerifyBench: verification time of the native witness schemes in the JVM verifiers Scarab's
// feat/pq-native-crypto uses (e519af4bb; crypto unchanged since): Signatures.verifyObject (Bouncy Castle 1.86
// ML-DSA and SLH-DSA, Scarab's FnDsa512), and its Ed25519 witness verifier StrictEd25519.
//
//   java -cp <classes> ScarabVerifyBench.java VECTORS PROC WARMUP_S ROUNDS SAMPLE_MS OUT
//
// The design is pricebench's (the Go side): the same vectors file; WARMUP_S seconds of warm-up, then ROUNDS rounds,
// each taking every (scheme, mode) once in an order rotated every round and timing one sample of k whole passes
// over that scheme's vectors (k fixed in warm-up so that a sample lasts about SAMPLE_MS ms). Every call must verify.
// Modes: verify = the call the witness rule makes (Signatures.verifyObject; StrictEd25519.verify);
// witness = the rule's whole check of one witness: Verdicts.PostQuantum.witness (both objects parsed, then
// JvmVerifier.verifyObject) or Verdicts.Direct.witness, and the Blake2b-224 key hash (Verdicts.keyHash).
import java.io.*;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import scala.util.Either;
import xyz.kd5ujc.scarab.codec.Bytes;
import xyz.kd5ujc.scarab.crypto.pq.PqCrypto;
import xyz.kd5ujc.scarab.crypto.pq.PqKesScheme;
import xyz.kd5ujc.scarab.crypto.pq.PqOpCerts;
import xyz.kd5ujc.scarab.crypto.pq.jvm.JvmVerifier;
import xyz.kd5ujc.scarab.crypto.pq.jvm.Signatures;
import xyz.kd5ujc.scarab.crypto.witness.StrictEd25519;
import xyz.kd5ujc.scarab.crypto.witness.VerificationResult;
import xyz.kd5ujc.scarab.ledger.Verdicts;

public class ScarabVerifyBench {
  record Vec(Bytes pk, Bytes msg, Bytes sig) {}

  record Job(String alg, String mode) {}

  static Verdicts direct;
  static Verdicts postQuantum;
  static long sink = 0;
  static final VerificationResult VERIFIED = VerificationResult.valueOf("SignatureVerified");

  static byte[] hex(String s) {
    byte[] b = new byte[s.length() / 2];
    for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    return b;
  }

  @SuppressWarnings("unchecked")
  static boolean right(Object e) {
    Either<Object, Object> x = (Either<Object, Object>) e;
    return x.isRight();
  }

  static Object get(Object e) {
    return ((Either<?, ?>) e).toOption().get();
  }

  static boolean call(String alg, String mode, Vec v) {
    if (alg.equals("ed25519")) {
      if (mode.equals("witness")) {
        Object r = direct.witness(v.pk(), v.sig(), v.msg());
        Bytes h = direct.keyHash(v.pk());
        sink += h.size();
        return right(r) && Boolean.TRUE.equals(get(r));
      }
      Object r = StrictEd25519.verify(v.pk(), v.sig(), v.msg());
      return right(r) && get(r) == VERIFIED;
    }
    if (mode.equals("witness")) {
      Object r = postQuantum.witness(v.pk(), v.sig(), v.msg());
      Bytes h = postQuantum.keyHash(v.pk());
      sink += h.size();
      return right(r) && Boolean.TRUE.equals(get(r));
    }
    Object r = Signatures.verifyObject(v.pk(), v.msg(), v.sig());
    return right(r) && Boolean.TRUE.equals(get(r));
  }

  static long sample(Job j, List<Vec> vs, int passes) {
    long t0 = System.nanoTime();
    for (int p = 0; p < passes; p++)
      for (Vec v : vs)
        if (!call(j.alg(), j.mode(), v)) throw new IllegalStateException(j + ": a vector did not verify");
    return System.nanoTime() - t0;
  }

  public static void main(String[] a) throws Exception {
    Path vecPath = Path.of(a[0]);
    String proc = a[1];
    double warm = Double.parseDouble(a[2]);
    int rounds = Integer.parseInt(a[3]);
    double ms = Double.parseDouble(a[4]);
    Path out = Path.of(a[5]);
    Map<String, List<Vec>> vs = new LinkedHashMap<>();
    for (String line : Files.readAllLines(vecPath)) {
      String[] p = line.split("\t");
      if (p.length != 4) continue;
      vs.computeIfAbsent(p[0], k -> new ArrayList<>())
          .add(new Vec(Bytes.fromArray(hex(p[1])), Bytes.fromArray(hex(p[2])), Bytes.fromArray(hex(p[3]))));
    }
    Bytes seed = Bytes.fromArray(new byte[32]);
    JvmVerifier verifier = JvmVerifier.apply(seed);
    // an enum case with parameters, made by its companion's apply (javac refuses `new` on an enum class)
    PqCrypto.Enabled setting = PqCrypto.Enabled$.MODULE$.apply(
        seed, PqKesScheme.valueOf("HashedCompactSum6FnDsa512"), PqOpCerts.valueOf("Reused"));
    postQuantum = new Verdicts.PostQuantum(verifier, setting);
    direct = Verdicts.Direct$.MODULE$;
    String[] algs = {"ed25519", "mldsa44", "mldsa65", "mldsa87", "slhdsa128s", "fndsa512"};
    List<Job> jobs = new ArrayList<>();
    for (String alg : algs) {
      if (!vs.containsKey(alg)) throw new IllegalStateException("no vectors for " + alg);
      for (String m : new String[] {"verify", "witness"}) jobs.add(new Job(alg, m));
    }
    Map<Job, List<Double>> per = new HashMap<>();
    long end = System.nanoTime() + (long) (warm * 1e9);
    for (int r = 0; System.nanoTime() < end || r < 3; r++)
      for (int i = 0; i < jobs.size(); i++) {
        Job j = jobs.get((i + r) % jobs.size());
        long ns = sample(j, vs.get(j.alg()), 1);
        per.computeIfAbsent(j, k -> new ArrayList<>()).add((double) ns / vs.get(j.alg()).size());
      }
    Map<Job, Integer> passes = new HashMap<>();
    for (Job j : jobs) {
      List<Double> xs = per.get(j);
      Collections.sort(xs);
      double med = xs.get(xs.size() / 2);
      passes.put(j, Math.max(1, (int) (ms * 1e6 / (med * vs.get(j.alg()).size()))));
    }
    Runtime rt = Runtime.getRuntime();
    System.err.printf(
        "java %s %s processors %d maxMemory %d start %s%n",
        System.getProperty("java.vm.name"),
        System.getProperty("java.vm.version"),
        rt.availableProcessors(),
        rt.maxMemory(),
        Instant.now());
    StringBuilder sb = new StringBuilder();
    for (int r = 0; r < rounds; r++)
      for (int i = 0; i < jobs.size(); i++) {
        Job j = jobs.get((i + r) % jobs.size());
        int n = passes.get(j) * vs.get(j.alg()).size();
        long ns = sample(j, vs.get(j.alg()), passes.get(j));
        sb.append(String.format(
            Locale.ROOT, "scarab-jvm\t%s\t%d\t%s\t%s\t%d\t%d\t%.3f%n", proc, r, j.alg(), j.mode(), n, ns, ns / (double) n / 1000));
      }
    Files.writeString(out, sb.toString(), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    System.err.printf("done proc %s rounds %d sink %d end %s%n", proc, rounds, sink, Instant.now());
  }
}
